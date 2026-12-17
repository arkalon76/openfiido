"""Register-space tools: read-only sweeps and change watching.

Only the protocol's documented read request is ever sent here.
"""

from __future__ import annotations

import asyncio
from typing import Any

from .link import Link
from .protocol import FrameError, Protocol, decode_register, register_size


class RegisterReader:
    def __init__(self, link: Link, proto: Protocol):
        if not proto.register_space or not proto.framing:
            raise SystemExit("protocol file has no register_space; register tools unavailable")
        self.link, self.proto = link, proto
        self.rs = proto.register_space
        self.chan = proto.primary
        self._waiters: list[tuple[int, asyncio.Future]] = []
        link.on_notify(self._on)

    def _on(self, uuid: str, data: bytes) -> None:
        try:
            dec = self.proto.framing.decode(data)
        except FrameError:
            return
        if not dec.checksum_ok:
            return
        rr = self.proto.register_reply(dec)
        if not rr:
            return
        for addr, fut in list(self._waiters):
            if addr == rr[0] and not fut.done():
                fut.set_result(rr[1])

    async def read(self, addr: int, n: int, timeout: float = 1.0) -> bytes | None:
        values = {**self.rs.get("read", {}), self.rs.get("address_field", "addr"): addr, self.rs.get("count_field", "n"): n}
        frame = self.proto.build_frame(values, b"")
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        item = (addr, fut)
        self._waiters.append(item)
        try:
            await self.link.write(self.chan.write, frame, response=self.chan.write_response, reason=f"regread {addr:#04x}+{n}")
            return await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError:
            return None
        finally:
            self._waiters.remove(item)

    async def sweep(self, start: int = 0, end: int = 0xFF, block: int = 16, delay: float = 0.1, timeout: float = 1.0) -> dict[int, int | None]:
        """Read [start, end] in blocks. Unanswered blocks are retried byte by byte."""
        mem: dict[int, int | None] = {}
        a = start
        while a <= end:
            n = min(block, end - a + 1)
            data = await self.read(a, n, timeout)
            if data is None and n > 1:
                for i in range(n):
                    d = await self.read(a + i, 1, timeout / 2)
                    mem[a + i] = d[0] if d else None
                    await asyncio.sleep(delay / 2)
            else:
                for i in range(n):
                    mem[a + i] = data[i] if data is not None and i < len(data) else None
            a += n
            await asyncio.sleep(delay)
        hide_sensitive(self.proto, mem)
        return mem


def hide_sensitive(proto: Protocol, mem: dict[int, int | None]) -> int:
    """Blank bytes of registers marked `sensitive` (codes, keys) so they are
    never printed or written to dumps. Returns how many were hidden."""
    hidden = 0
    for a, n in proto.sensitive_ranges():
        for i in range(n):
            if mem.get(a + i) is not None:
                mem[a + i] = None
                hidden += 1
    return hidden


def owner(proto: Protocol, addr: int) -> tuple[int, dict] | None:
    """Register definition that covers this address, if any."""
    for a, r in proto.registers.items():
        if a <= addr < a + register_size(r):
            return a, r
    return None


def describe_memory(proto: Protocol, mem: dict[int, int | None]) -> list[dict[str, Any]]:
    out = []
    for a, r in sorted(proto.registers.items()):
        size = register_size(r)
        vals = [mem.get(a + i) for i in range(size)]
        if any(v is None for v in vals):
            continue
        rng = r.get("range")
        value = decode_register(bytes(vals), r)
        ok = True
        if rng and isinstance(value, (int, float)):
            ok = rng[0] <= value <= rng[1]
        out.append({"addr": a, "name": r["name"], "raw": bytes(vals).hex(" ").upper(), "value": value, "unit": r.get("unit", ""), "in_range": ok})
    return out


def undocumented(proto: Protocol, mem: dict[int, int | None]) -> list[tuple[int, int]]:
    return [(a, v) for a, v in sorted(mem.items()) if v not in (None, 0) and owner(proto, a) is None]
