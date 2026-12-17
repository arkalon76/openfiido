"""Machine-readable protocol definitions (protocol/*.yaml) and a frame codec.

The YAML file is the single source of truth shared by the docs, the scanner
and (later) the main app. See protocol/README.md for the schema.
"""

from __future__ import annotations

import re
import struct
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import yaml

from . import checksums


def hx(data: bytes) -> str:
    return data.hex(" ").upper()


def parse_hex(text: str) -> bytes:
    text = re.sub(r"0x", "", str(text), flags=re.I)
    text = re.sub(r"[\s:,_-]", "", text)
    return bytes.fromhex(text)


def norm_uuid(u: str) -> str:
    """Expand 16-bit UUIDs ("FFE1") to the full 128-bit lower-case form."""
    u = str(u).strip().lower()
    if re.fullmatch(r"[0-9a-f]{4}", u):
        return f"0000{u}-0000-1000-8000-00805f9b34fb"
    if re.fullmatch(r"[0-9a-f]{8}", u):
        return f"{u}-0000-1000-8000-00805f9b34fb"
    return u


# --------------------------------------------------------------------------
# Framing


class FrameError(ValueError):
    pass


@dataclass
class Part:
    name: str
    kind: str  # const | int | len | payload | checksum
    size: int = 0
    const: bytes = b""
    endian: str = "little"
    of: list[str] = field(default_factory=list)  # len: parts it counts
    adjust: int = 0
    algorithm: str = ""
    over: list[str] = field(default_factory=list)  # checksum: parts covered
    except_when: dict = field(default_factory=dict)  # len: frames where it isn't a length

    @staticmethod
    def from_yaml(d: dict) -> "Part":
        name = d["name"]
        if "const" in d:
            c = parse_hex(d["const"])
            return Part(name, "const", len(c), c)
        if name == "payload" or d.get("kind") == "payload":
            return Part(name, "payload")
        if "algorithm" in d:
            alg = d["algorithm"]
            return Part(
                name,
                "checksum",
                checksums.width(alg),
                algorithm=alg,
                over=list(d.get("over", [])),
                endian=d.get("endian", "little"),
            )
        if "of" in d:
            of = d["of"] if isinstance(d["of"], list) else [d["of"]]
            return Part(name, "len", int(d.get("size", 1)), of=of, adjust=int(d.get("adjust", 0)), endian=d.get("endian", "little"), except_when=d.get("except_when") or {})
        return Part(name, "int", int(d.get("size", 1)), endian=d.get("endian", "little"))


@dataclass
class Framing:
    parts: list[Part]

    @staticmethod
    def from_yaml(d: dict | None) -> "Framing | None":
        if not d or not d.get("parts"):
            return None
        return Framing([Part.from_yaml(p) for p in d["parts"]])

    def encode(self, values: dict[str, int], payload: bytes = b"") -> bytes:
        chunks: dict[str, bytes] = {}
        # First pass: everything except len and checksum.
        for p in self.parts:
            if p.kind == "const":
                chunks[p.name] = p.const
            elif p.kind == "payload":
                chunks[p.name] = payload
            elif p.kind == "int":
                if p.name not in values:
                    raise FrameError(f"missing value for frame part '{p.name}'")
                chunks[p.name] = int(values[p.name]).to_bytes(p.size, p.endian)  # type: ignore[arg-type]
        for p in self.parts:
            if p.kind == "len" and p.name in values:
                chunks[p.name] = int(values[p.name]).to_bytes(p.size, p.endian)  # type: ignore[arg-type]
            elif p.kind == "len":
                n = sum(len(chunks.get(o, b"")) if o != "frame" else 0 for o in p.of)
                if "frame" in p.of:
                    n += sum(q.size for q in self.parts if q.kind != "payload") + len(payload)
                chunks[p.name] = (n + p.adjust).to_bytes(p.size, p.endian)  # type: ignore[arg-type]
        for p in self.parts:
            if p.kind == "checksum":
                data = self._cover(p, chunks)
                chunks[p.name] = checksums.compute(p.algorithm, data).to_bytes(p.size, p.endian)  # type: ignore[arg-type]
        return b"".join(chunks[p.name] for p in self.parts)

    def _cover(self, p: Part, chunks: dict[str, bytes]) -> bytes:
        if p.over:
            return b"".join(chunks.get(o, b"") for o in p.over)
        # Default: everything before the checksum.
        out = b""
        for q in self.parts:
            if q is p:
                break
            out += chunks.get(q.name, b"")
        return out

    def decode(self, frame: bytes) -> "Decoded":
        chunks: dict[str, bytes] = {}
        values: dict[str, int] = {}
        pos = 0
        idx_payload = next((i for i, p in enumerate(self.parts) if p.kind == "payload"), None)
        fixed_after = sum(p.size for p in self.parts[(idx_payload or 0) + 1 :]) if idx_payload is not None else 0
        for i, p in enumerate(self.parts):
            if p.kind == "payload":
                size = None
                for q in self.parts:
                    if q.kind == "len" and q.name in values and q.of == ["payload"]:
                        if q.except_when and all(values.get(k) == int(v) for k, v in q.except_when.items()):
                            continue
                        size = values[q.name] - q.adjust
                if size is None:
                    size = len(frame) - pos - fixed_after
                if size < 0 or pos + size > len(frame):
                    raise FrameError("payload length out of range")
                chunks[p.name] = frame[pos : pos + size]
                pos += size
                continue
            if pos + p.size > len(frame):
                raise FrameError(f"frame too short at part '{p.name}'")
            chunk = frame[pos : pos + p.size]
            pos += p.size
            chunks[p.name] = chunk
            if p.kind == "const" and chunk != p.const:
                raise FrameError(f"part '{p.name}' is {hx(chunk)}, expected {hx(p.const)}")
            if p.kind in ("int", "len"):
                values[p.name] = int.from_bytes(chunk, p.endian)  # type: ignore[arg-type]
        checksum_ok = True
        for p in self.parts:
            if p.kind == "checksum":
                want = checksums.compute(p.algorithm, self._cover(p, chunks))
                got = int.from_bytes(chunks[p.name], p.endian)  # type: ignore[arg-type]
                checksum_ok = checksum_ok and want == got
        if pos != len(frame):
            raise FrameError(f"{len(frame) - pos} trailing bytes")
        return Decoded(frame, values, chunks.get("payload", b""), checksum_ok)

    def split_stream(self, buf: bytes) -> tuple[list[bytes], bytes]:
        """Split a byte stream into frames (for protocols that fragment)."""
        header = self.parts[0].const if self.parts and self.parts[0].kind == "const" else b""
        out: list[bytes] = []
        while buf:
            if header:
                i = buf.find(header)
                if i < 0:
                    return out, buf[-(len(header) - 1) :] if len(header) > 1 else b""
                buf = buf[i:]
            got = None
            for end in range(len(header) + 1, len(buf) + 1):
                try:
                    d = self.decode(buf[:end])
                except FrameError:
                    continue
                if d.checksum_ok:
                    got = end
                    break
            if got is None:
                return out, buf
            out.append(buf[:got])
            buf = buf[got:]
        return out, b""


@dataclass
class Decoded:
    frame: bytes
    values: dict[str, int]
    payload: bytes
    checksum_ok: bool


# --------------------------------------------------------------------------
# Field decoding

_STRUCT = {
    "u8": "<B", "i8": "<b",
    "u16le": "<H", "u16be": ">H", "i16le": "<h", "i16be": ">h",
    "u32le": "<I", "u32be": ">I", "i32le": "<i", "i32be": ">i",
}


def decode_field(data: bytes, f: dict) -> Any:
    off = int(f.get("offset", 0))
    t = f.get("type", "u8")
    if t in _STRUCT:
        size = struct.calcsize(_STRUCT[t])
        if off + size > len(data):
            return None
        v = struct.unpack_from(_STRUCT[t], data, off)[0]
    elif t in ("u24le", "u24be"):
        if off + 3 > len(data):
            return None
        v = int.from_bytes(data[off : off + 3], "little" if t.endswith("le") else "big")
    elif t == "bit":
        if off >= len(data):
            return None
        return bool(data[off] >> int(f.get("bit", 0)) & 1)
    elif t == "bits":
        if off >= len(data):
            return None
        v = (data[off] >> int(f.get("shift", 0))) & int(f.get("mask", 0xFF))
    elif t == "ascii":
        size = int(f.get("size", len(data) - off))
        return data[off : off + size].split(b"\0")[0].decode("ascii", "replace")
    elif t == "hex":
        size = int(f.get("size", len(data) - off))
        return hx(data[off : off + size])
    else:
        raise ValueError(f"unknown field type {t}")
    if "enum" in f:
        return f["enum"].get(v, f"unknown({v})")
    if "scale" in f or "add" in f:
        return round(v * float(f.get("scale", 1)) + float(f.get("add", 0)), 4)
    return v


_SIZES = {"u8": 1, "i8": 1, "u16le": 2, "u16be": 2, "i16le": 2, "i16be": 2, "u24le": 3, "u24be": 3,
          "u32le": 4, "u32be": 4, "i32le": 4, "i32be": 4}


def register_size(r: dict) -> int:
    return int(r.get("size", _SIZES.get(r.get("type", "u8"), 1)))


# Built-in sensitive floor, mirrored in app/Sources/FiidoKit/Safety/SafetyFloors.swift.
SENSITIVE_FLOOR = ((0x09, 6), (0xD4, 6))


def decode_register(data: bytes, r: dict) -> Any:
    """Decode a register (or run of registers) given its definition."""
    if r.get("sensitive"):
        return "<hidden>"
    if "bits" in r:
        v = data[0]
        out = {name: bool(v >> int(bit) & 1) for bit, name in r["bits"].items()}
        out["raw"] = f"0x{v:02X}"
        return out
    f = {k: v for k, v in r.items() if k not in ("offset",)}
    f["offset"] = 0
    if f.get("type") in ("hex", "ascii"):
        f["size"] = register_size(r)
    return decode_field(data, f)


def encode_param(value: Any, p: dict) -> bytes:
    t = p.get("type", "u8")
    v = value
    if isinstance(v, str) and "enum" in p:
        inv = {str(k).lower(): n for n, k in p["enum"].items()}
        v = inv[v.lower()]
    v = int(v, 0) if isinstance(v, str) else int(round(float(v) / float(p.get("scale", 1))))
    if "min" in p and v < p["min"] or "max" in p and v > p["max"]:
        raise ValueError(f"{p['name']}={value} outside {p.get('min')}..{p.get('max')}")
    if t in _STRUCT:
        return struct.pack(_STRUCT[t], v)
    raise ValueError(f"cannot encode param type {t}")


# --------------------------------------------------------------------------
# Protocol file


@dataclass
class Channel:
    name: str
    service: str
    write: str | None
    notify: str | None
    write_response: bool = False


@dataclass
class Protocol:
    path: Path
    raw: dict
    name: str
    framing: Framing | None
    channels: dict[str, Channel]
    commands: dict[str, dict]
    messages: dict[str, dict]
    name_patterns: list[str]
    forbidden_services: set[str]
    forbidden_characteristics: set[str]
    probe: dict
    registers: dict[int, dict] = field(default_factory=dict)
    register_space: dict = field(default_factory=dict)

    @staticmethod
    def load(path: str | Path) -> "Protocol":
        path = Path(path)
        raw = yaml.safe_load(path.read_text()) or {}
        chans = {}
        for name, c in (raw.get("channels") or {}).items():
            chans[name] = Channel(
                name,
                norm_uuid(c["service"]),
                norm_uuid(c["write"]) if c.get("write") else None,
                norm_uuid(c["notify"]) if c.get("notify") else None,
                bool(c.get("write_response", False)),
            )
        safety = raw.get("safety") or {}
        return Protocol(
            path=path,
            raw=raw,
            name=raw.get("name", path.stem),
            framing=Framing.from_yaml(raw.get("framing")),
            channels=chans,
            commands=raw.get("commands") or {},
            messages=raw.get("messages") or {},
            name_patterns=(raw.get("device") or {}).get("name_patterns", []),
            forbidden_services={norm_uuid(u) for u in safety.get("forbidden_services", [])},
            forbidden_characteristics={norm_uuid(u) for u in safety.get("forbidden_characteristics", [])},
            probe=raw.get("probe") or {},
            registers={int(k): v for k, v in (raw.get("registers") or {}).items()},
            register_space=raw.get("register_space") or {},
        )

    @property
    def primary(self) -> Channel | None:
        return next(iter(self.channels.values()), None)

    def matches_name(self, name: str | None) -> bool:
        return bool(name) and any(re.search(p, name) for p in self.name_patterns)  # case-sensitive: ^FIIDO must not match Fiido_S3

    # ---- commands

    def build(self, cmd_name: str, args: dict[str, Any] | None = None) -> tuple[Channel, bytes]:
        if cmd_name not in self.commands:
            raise KeyError(f"unknown command '{cmd_name}'")
        c = self.commands[cmd_name]
        chan = self.channels[c.get("channel", next(iter(self.channels)))]
        args = dict(args or {})
        if "raw" in c:
            return chan, parse_hex(c["raw"])
        payload = parse_hex(c.get("payload", "")) if c.get("payload") else b""
        if "rmw" in c:
            # read-modify-write: caller passes the register's current byte
            if "_current" not in args:
                raise ValueError(f"command '{cmd_name}' is read-modify-write; read the register first")
            m = c["rmw"]
            payload = bytes([(int(args["_current"]) | int(m.get("set", 0))) & ~int(m.get("clear", 0)) & 0xFF])
        for p in c.get("params", []):
            if p["name"] not in args:
                if "default" in p:
                    args[p["name"]] = p["default"]
                else:
                    raise ValueError(f"command '{cmd_name}' needs {p['name']}=")
            payload += encode_param(args[p["name"]], p)
        if not self.framing:
            raise FrameError("protocol has no framing; command needs 'raw'")
        return chan, self.framing.encode(c.get("frame", {}), payload)

    def build_frame(self, values: dict[str, int], payload: bytes) -> bytes:
        if not self.framing:
            raise FrameError("protocol has no framing")
        return self.framing.encode(values, payload)

    # ---- incoming

    def _payload_offset(self) -> int:
        off = 0
        for p in self.framing.parts if self.framing else []:
            if p.kind == "payload":
                break
            off += p.size
        return off

    def sensitive_ranges(self) -> list[tuple[int, int]]:
        """(start, size) of bytes to hide: the YAML's `sensitive` registers plus
        a built-in floor (companion MAC 0x09-0x0E, code 0xD4-0xD9) that an
        edited protocol file can't remove."""
        out = [(a, register_size(r)) for a, r in self.registers.items() if r.get("sensitive")]
        return out + list(SENSITIVE_FLOOR)

    def redact(self, data: bytes) -> bytes:
        """Copy of a register reply with bytes of `sensitive` registers set to
        0x2A ('*'). Other frames come back unchanged. For display and logs
        only. When anything is masked the checksum byte is masked too: an XOR
        checksum would otherwise give the hidden bytes back."""
        sens = self.sensitive_ranges()
        if not self.framing:
            return data
        off = self._payload_offset()
        try:
            dec = self.framing.decode(data)
        except FrameError:
            # Bad checksum or truncated: the address can't be trusted, so mask
            # the whole payload of anything that looks like a reply touching
            # the sensitive range.
            if data.find(b"\x46\x64", 1) != -1:
                # Several frames run together (a stalled buffer): mask all of it.
                return data[:off] + b"\x2a" * max(len(data) - off, 0)
            if len(data) > off and data[:2] == b"\x46\x64":
                addr = data[off - 1]
                n = max(len(data) - off, 1)
                if any(addr < a + sz and a < addr + n for a, sz in sens):
                    return data[:off] + b"\x2a" * (len(data) - off)
            return data
        rr = self.register_reply(dec)
        if not rr:
            return data
        start, payload = rr
        if start + len(payload) > 0x100:
            # Wraps past 0xFF: we can't tell where the bytes land, so hide them all.
            return data[:off] + b"\x2a" * max(len(data) - off, 0)
        out = bytearray(data)
        masked = False
        for a, n in sens:
            for i in range(a, a + n):
                if 0 <= i - start < len(payload):
                    out[off + i - start] = 0x2A
                    masked = True
        if masked:
            out[-1] = 0x2A
        return bytes(out)

    def identify(self, data: bytes) -> dict:
        """Decode an incoming notification into {message, fields, ...}."""
        red = self.redact(data)
        out: dict[str, Any] = {"hex": hx(red)}
        if red != data:
            out["redacted"] = True
        dec = None
        if self.framing:
            try:
                dec = self.framing.decode(data)
                out["frame"] = dec.values
                out["checksum_ok"] = dec.checksum_ok
                off = self._payload_offset()
                out["payload"] = hx(red[off : off + len(dec.payload)])
            except FrameError as e:
                out["frame_error"] = str(e)
        regs = self.decode_registers(dec) if dec and dec.checksum_ok else None
        if regs is not None:
            out["registers"] = regs
        for mname, m in self.messages.items():
            if self._match(m.get("match", {}), data, dec):
                body = dec.payload if (dec and not m.get("absolute_offsets")) else data
                out["message"] = mname
                out["fields"] = {f["name"]: decode_field(body, f) for f in m.get("fields", [])}
                break
        return out

    def register_reply(self, dec: Decoded) -> tuple[int, bytes] | None:
        """(start address, data) if this frame is a register read reply."""
        rs = self.register_space
        if not rs or not self._match(rs.get("reply_match", {}), dec.frame, dec):
            return None
        return dec.values[rs.get("address_field", "addr")], dec.payload

    def decode_registers(self, dec: Decoded) -> dict[str, Any] | None:
        rr = self.register_reply(dec)
        if rr is None:
            return None
        start, data = rr
        hidden = bytearray(data)
        for a, n in self.sensitive_ranges():
            for i in range(a, a + n):
                if 0 <= i - start < len(hidden):
                    hidden[i - start] = 0x2A
        data = bytes(hidden)
        out: dict[str, Any] = {}
        for addr, r in self.registers.items():
            size = register_size(r)
            if start <= addr and addr + size <= start + len(data):
                out[r["name"]] = decode_register(data[addr - start : addr - start + size], r)
        return out

    @staticmethod
    def _match(match: dict, data: bytes, dec: Decoded | None) -> bool:
        if not match:
            return False
        for k, v in match.items():
            if k == "prefix":
                if not data.startswith(parse_hex(v)):
                    return False
            elif k == "length":
                if len(data) != int(v):
                    return False
            else:
                if dec is None or dec.values.get(k) != int(v):
                    return False
        return True

    def key(self, data: bytes) -> str:
        """A grouping key for diffing: frame ids if decodable, else first 2 bytes."""
        if self.framing:
            try:
                d = self.framing.decode(data)
                ints = {k: v for k, v in d.values.items() if not any(p.name == k and p.kind == "len" for p in self.framing.parts)}
                if ints:
                    return ",".join(f"{k}={v:#04x}" for k, v in ints.items())
            except FrameError:
                pass
        return f"{hx(data[:2])} len={len(data)}"

    def expects_reply(self, cmd_name: str) -> dict | None:
        return self.commands[cmd_name].get("response")


def find_protocol(explicit: str | None = None) -> Protocol | None:
    if explicit:
        return Protocol.load(explicit)
    here = Path(__file__).resolve()
    for base in [Path.cwd(), *here.parents]:
        cand = base / "protocol" / "fiido.yaml"
        if cand.exists():
            return Protocol.load(cand)
    return None
