"""BLE link: a thin layer over bleak, plus a simulated bike for offline use.

Everything sent and received goes through `Link`, which writes it to the
session log and enforces the safety policy.
"""

from __future__ import annotations

import asyncio
import json
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

from . import safety
from .protocol import Protocol, hx, norm_uuid

NotifyCb = Callable[[str, bytes], None]


@dataclass
class CharInfo:
    uuid: str
    service: str
    properties: list[str]
    handle: int = 0
    descriptors: list[str] = field(default_factory=list)


class SessionLog:
    """Append-only JSONL log of every event in a session."""

    def __init__(self, path: Path | None):
        self.path = path
        self._f = None
        if path:
            path.parent.mkdir(parents=True, exist_ok=True)
            self._f = path.open("a")

    def write(self, event: str, **data: Any) -> None:
        if not self._f:
            return
        rec = {"t": round(time.time(), 4), "event": event, **data}
        self._f.write(json.dumps(rec, default=str) + "\n")
        self._f.flush()

    def close(self) -> None:
        if self._f:
            self._f.close()


def default_log_path(kind: str) -> Path:
    stamp = time.strftime("%Y%m%d-%H%M%S")
    return Path.cwd() / "logs" / f"{stamp}-{kind}.jsonl"


class Link:
    def __init__(self, proto: Protocol | None, log: SessionLog):
        self.proto = proto
        self.log = log
        self.chars: dict[str, CharInfo] = {}
        self._listeners: list[NotifyCb] = []
        self._buf: dict[str, bytes] = {}
        self._framed = {c.notify for c in proto.channels.values() if c.notify} if proto and proto.framing else set()

    # implemented by subclasses
    async def connect(self) -> None: ...
    async def disconnect(self) -> None: ...
    async def _read(self, uuid: str) -> bytes: ...
    async def _write(self, uuid: str, data: bytes, response: bool) -> None: ...
    async def _subscribe(self, uuid: str) -> None: ...
    async def _unsubscribe(self, uuid: str) -> None: ...
    @property
    def connected(self) -> bool: ...

    def on_notify(self, cb: NotifyCb) -> None:
        self._listeners.append(cb)

    def _emit(self, uuid: str, data: bytes) -> None:
        """Entry point for raw notifications; reassembles split frames."""
        if uuid not in self._framed or not self.proto or not self.proto.framing:
            return self._deliver(uuid, data)
        # Chunk bytes are not logged: a partial frame can't be redacted reliably.
        # The reassembled frame is logged (redacted) by _deliver.
        self.log.write("rx_chunk", char=uuid, size=len(data))
        buf = self._buf.get(uuid, b"") + data
        frames, rest = self.proto.framing.split_stream(buf)
        for f in frames:
            self._deliver(uuid, f)
        if len(rest) > 512:  # garbage that never framed: log its size only
            self.log.write("rx_dropped", char=uuid, size=len(rest))
            rest = b""
        self._buf[uuid] = rest

    def _deliver(self, uuid: str, data: bytes) -> None:
        rec: dict[str, Any] = {"char": uuid, "hex": hx(data)}
        if self.proto:
            info = self.proto.identify(data)
            rec["hex"] = info["hex"]  # sensitive registers redacted
            for k in ("message", "fields", "checksum_ok", "frame", "registers", "redacted"):
                if k in info:
                    rec[k] = info[k]
        self.log.write("rx", **rec)
        for cb in list(self._listeners):
            cb(uuid, data)

    def resolve(self, ref: str) -> CharInfo:
        """Find a characteristic by full uuid, short uuid, uuid prefix or handle."""
        ref = ref.strip().lower()
        if ref.startswith("#"):
            h = int(ref[1:], 0)
            for c in self.chars.values():
                if c.handle == h:
                    return c
        n = norm_uuid(ref)
        if n in self.chars:
            return self.chars[n]
        hits = [c for c in self.chars.values() if c.uuid.startswith(ref) or c.uuid[4:8] == ref]
        if len(hits) == 1:
            return hits[0]
        raise KeyError(f"no unique characteristic for '{ref}' ({len(hits)} matches)")

    async def read(self, ref: str) -> bytes:
        c = self.resolve(ref)
        data = await self._read(c.uuid)
        self.log.write("read", char=c.uuid, hex=hx(data))
        return data

    async def write(self, ref: str, data: bytes, *, response: bool | None = None, reason: str = "") -> None:
        c = self.resolve(ref)
        safety.check_write(c.service, c.uuid, self.proto)
        if response is None:
            response = "write-without-response" not in c.properties
        self.log.write("tx", char=c.uuid, hex=hx(data), reason=reason)
        await self._write(c.uuid, data, response)

    async def subscribe(self, ref: str) -> None:
        c = self.resolve(ref)
        # Subscribing writes the CCCD, so closed services are refused here too.
        safety.check_subscribe(c.service, c.uuid, self.proto)
        await self._subscribe(c.uuid)
        self.log.write("subscribe", char=c.uuid)

    async def subscribe_all(self) -> list[str]:
        done = []
        for c in self.chars.values():
            if {"notify", "indicate"} & set(c.properties):
                if safety.is_closed(c.service, c.uuid, self.proto):
                    self.log.write("subscribe_skipped", char=c.uuid, reason="closed service")
                    continue
                try:
                    await self._subscribe(c.uuid)
                    self.log.write("subscribe", char=c.uuid)
                    done.append(c.uuid)
                except Exception as e:  # some chars need pairing: skip them
                    self.log.write("subscribe_failed", char=c.uuid, error=str(e))
        return done

    async def send(self, cmd: str, args: dict | None = None, wait: float | None = None) -> list[tuple[str, bytes]]:
        """Send a documented command; collect notifications for `wait` seconds."""
        assert self.proto, "no protocol loaded"
        safety.check_command(cmd, self.proto)
        chan, frame = self.proto.build(cmd, args)
        if not chan.write:
            raise ValueError(f"channel {chan.name} has no write characteristic")
        replies: list[tuple[str, bytes]] = []
        got = asyncio.Event()
        resp = self.proto.expects_reply(cmd) or {}

        def cb(u: str, d: bytes) -> None:
            replies.append((u, d))
            match = resp.get("match")
            if match is not None and self.proto and self.proto._match(match, d, _try_decode(self.proto, d)):
                got.set()

        self.on_notify(cb)
        try:
            await self.write(chan.write, frame, response=chan.write_response, reason=f"cmd:{cmd}")
            timeout = wait if wait is not None else float(resp.get("timeout", 1.5))
            try:
                await asyncio.wait_for(got.wait(), timeout)
            except asyncio.TimeoutError:
                pass
        finally:
            self._listeners.remove(cb)
        return replies


def _try_decode(proto: Protocol, d: bytes):
    if not proto.framing:
        return None
    try:
        return proto.framing.decode(d)
    except Exception:
        return None


# --------------------------------------------------------------------------
# Real hardware


class BleakLink(Link):
    def __init__(self, device: Any, proto: Protocol | None, log: SessionLog):
        super().__init__(proto, log)
        self.device = device
        self.client = None

    async def connect(self) -> None:
        from bleak import BleakClient

        self.client = BleakClient(self.device, disconnected_callback=lambda _c: self.log.write("disconnected"))
        await self.client.connect()
        self.log.write("connected", address=getattr(self.device, "address", str(self.device)), name=getattr(self.device, "name", None))
        for s in self.client.services:
            for ch in s.characteristics:
                self.chars[norm_uuid(ch.uuid)] = CharInfo(
                    norm_uuid(ch.uuid), norm_uuid(s.uuid), list(ch.properties), ch.handle, [norm_uuid(d.uuid) for d in ch.descriptors]
                )

    @property
    def connected(self) -> bool:
        return bool(self.client and self.client.is_connected)

    async def disconnect(self) -> None:
        if self.client:
            await self.client.disconnect()

    async def _read(self, uuid: str) -> bytes:
        return bytes(await self.client.read_gatt_char(uuid))

    async def _write(self, uuid: str, data: bytes, response: bool) -> None:
        await self.client.write_gatt_char(uuid, data, response=response)

    async def _subscribe(self, uuid: str) -> None:
        await self.client.start_notify(uuid, lambda _c, d: self._emit(uuid, bytes(d)))

    async def _unsubscribe(self, uuid: str) -> None:
        await self.client.stop_notify(uuid)

    def services_tree(self) -> list[dict]:
        out = []
        for s in self.client.services:
            out.append(
                {
                    "uuid": norm_uuid(s.uuid),
                    "description": s.description,
                    "characteristics": [
                        {
                            "uuid": norm_uuid(c.uuid),
                            "handle": c.handle,
                            "description": c.description,
                            "properties": list(c.properties),
                            "descriptors": [{"uuid": norm_uuid(d.uuid), "handle": d.handle, "description": d.description} for d in c.descriptors],
                        }
                        for c in s.characteristics
                    ],
                }
            )
        return out

    async def read_descriptor(self, handle: int) -> bytes:
        return bytes(await self.client.read_gatt_descriptor(handle))


# --------------------------------------------------------------------------
# Simulated bike (driven by the `mock:` section of the protocol file)


class MockLink(Link):
    """Pretends to be a bike so every command can be exercised without one.

    The protocol file's `mock:` section lists GATT layout, readable values,
    periodic notifications and canned replies (request hex prefix -> reply).
    """

    def __init__(self, proto: Protocol | None, log: SessionLog):
        super().__init__(proto, log)
        self._connected = False
        self._subs: set[str] = set()
        self._task: asyncio.Task | None = None
        self.mock = (proto.raw.get("mock") if proto else None) or {}
        self.memory = bytearray(256)
        rm = self.mock.get("register_memory") or {}
        if proto and proto.framing:
            for h in rm.get("seed", []):
                d = proto.framing.decode(bytes.fromhex(h.replace(" ", "")))
                a = d.values["addr"]
                self.memory[a : a + len(d.payload)] = d.payload[: 256 - a]

    async def connect(self) -> None:
        self._connected = True
        for s in self.mock.get("services", []):
            for c in s.get("characteristics", []):
                u = norm_uuid(c["uuid"])
                self.chars[u] = CharInfo(u, norm_uuid(s["uuid"]), c.get("properties", ["read"]), c.get("handle", 0))
        self.log.write("connected", address="mock", name=self.mock.get("name", "MOCK"))
        self._task = asyncio.create_task(self._ticker())

    @property
    def connected(self) -> bool:
        return self._connected

    async def disconnect(self) -> None:
        self._connected = False
        if self._task:
            self._task.cancel()

    async def _ticker(self) -> None:
        periodic = self.mock.get("periodic", [])
        i = 0
        while self._connected:
            await asyncio.sleep(float(self.mock.get("period", 0.5)))
            for a in (self.mock.get("register_memory") or {}).get("ticking", []):
                v = (int.from_bytes(self.memory[a : a + 2], "big") + 1) & 0xFFFF
                self.memory[a : a + 2] = v.to_bytes(2, "big")
            for p in periodic:
                u = norm_uuid(p["char"])
                frames = p["frames"]
                if u in self._subs:
                    self._emit(u, bytes.fromhex(frames[i % len(frames)].replace(" ", "")))
            i += 1

    async def _read(self, uuid: str) -> bytes:
        for s in self.mock.get("services", []):
            for c in s.get("characteristics", []):
                if norm_uuid(c["uuid"]) == uuid:
                    v = c.get("value", "")
                    return v.encode() if c.get("text") else bytes.fromhex(str(v).replace(" ", ""))
        return b""

    async def _write(self, uuid: str, data: bytes, response: bool) -> None:
        rm = self.mock.get("register_memory")
        if rm and self.proto and self.proto.framing:
            try:
                d = self.proto.framing.decode(data)
            except Exception:
                d = None
            rs = self.proto.register_space
            if d is not None and not d.payload and d.values.get("type") == rs.get("read", {}).get("type"):
                a, n = d.values["addr"], d.values["n"]
                body = bytes(self.memory[a : min(256, a + n)])
                reply = self.proto.framing.encode({"type": rs["reply_match"]["type"], "addr": a}, body)
                u = norm_uuid(rm["notify"])
                step = int(rm.get("mtu_chunk", 244))
                loop = asyncio.get_running_loop()
                for i in range(0, len(reply), step):
                    loop.call_later(0.03 + i / 10000, self._emit_if_sub, u, reply[i : i + step])
                return
            if d is not None and d.values.get("type") in rs.get("write_types", []):
                a = d.values["addr"]
                self.memory[a : a + len(d.payload)] = d.payload
                return
        h = hx(data).replace(" ", "")
        for r in self.mock.get("replies", []):
            if h.startswith(r["request"].replace(" ", "").upper()):
                u = norm_uuid(r.get("char", self.proto.primary.notify if self.proto and self.proto.primary else uuid))
                reply = bytes.fromhex(r["reply"].replace(" ", ""))
                asyncio.get_running_loop().call_later(0.05, self._emit, u, reply)
                return

    def _emit_if_sub(self, uuid: str, data: bytes) -> None:
        if uuid in self._subs and self._connected:
            self._emit(uuid, data)

    async def _subscribe(self, uuid: str) -> None:
        self._subs.add(uuid)

    async def _unsubscribe(self, uuid: str) -> None:
        self._subs.discard(uuid)

    def services_tree(self) -> list[dict]:
        out: dict[str, dict] = {}
        for c in self.chars.values():
            out.setdefault(c.service, {"uuid": c.service, "description": "mock", "characteristics": []})["characteristics"].append(
                {"uuid": c.uuid, "handle": c.handle, "description": "", "properties": c.properties, "descriptors": []}
            )
        return list(out.values())

    async def read_descriptor(self, handle: int) -> bytes:
        return b""
