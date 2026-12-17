"""Checksum algorithms seen in e-bike BLE/UART protocols.

Every function takes bytes and returns an int. `WIDTH` gives the size in bytes
so frames can be built and checked without special cases.
"""

from __future__ import annotations

from typing import Callable


def sum8(data: bytes) -> int:
    return sum(data) & 0xFF


def sum8_inv(data: bytes) -> int:
    """Bitwise NOT of the 8-bit sum (0xFF - sum)."""
    return (~sum(data)) & 0xFF


def sum8_neg(data: bytes) -> int:
    """Two's complement of the sum, so that sum(frame) == 0."""
    return (-sum(data)) & 0xFF


def xor8(data: bytes) -> int:
    x = 0
    for b in data:
        x ^= b
    return x


def sum16le(data: bytes) -> int:
    return sum(data) & 0xFFFF


def crc8_maxim(data: bytes) -> int:
    crc = 0
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8C if crc & 1 else crc >> 1
    return crc & 0xFF


def crc8_smbus(data: bytes) -> int:
    crc = 0
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = ((crc << 1) ^ 0x07) if crc & 0x80 else crc << 1
            crc &= 0xFF
    return crc


def _crc16(data: bytes, poly: int, init: int, refin: bool, xorout: int = 0) -> int:
    crc = init
    if refin:
        rpoly = int(f"{poly:016b}"[::-1], 2)
        for b in data:
            crc ^= b
            for _ in range(8):
                crc = (crc >> 1) ^ rpoly if crc & 1 else crc >> 1
    else:
        for b in data:
            crc ^= b << 8
            for _ in range(8):
                crc = ((crc << 1) ^ poly) if crc & 0x8000 else crc << 1
                crc &= 0xFFFF
    return (crc ^ xorout) & 0xFFFF


def crc16_modbus(data: bytes) -> int:
    return _crc16(data, 0x8005, 0xFFFF, True)


def crc16_ccitt_false(data: bytes) -> int:
    return _crc16(data, 0x1021, 0xFFFF, False)


def crc16_xmodem(data: bytes) -> int:
    return _crc16(data, 0x1021, 0x0000, False)


def crc16_kermit(data: bytes) -> int:
    return _crc16(data, 0x1021, 0x0000, True)


def crc16_arc(data: bytes) -> int:
    return _crc16(data, 0x8005, 0x0000, True)


ALGORITHMS: dict[str, tuple[Callable[[bytes], int], int]] = {
    "sum8": (sum8, 1),
    "sum8_inv": (sum8_inv, 1),
    "sum8_neg": (sum8_neg, 1),
    "xor8": (xor8, 1),
    "crc8_maxim": (crc8_maxim, 1),
    "crc8_smbus": (crc8_smbus, 1),
    "sum16le": (sum16le, 2),
    "crc16_modbus": (crc16_modbus, 2),
    "crc16_ccitt_false": (crc16_ccitt_false, 2),
    "crc16_xmodem": (crc16_xmodem, 2),
    "crc16_kermit": (crc16_kermit, 2),
    "crc16_arc": (crc16_arc, 2),
}


def compute(name: str, data: bytes) -> int:
    fn, _ = ALGORITHMS[name]
    return fn(data)


def width(name: str) -> int:
    return ALGORITHMS[name][1]


def to_bytes(value: int, size: int, endian: str = "little") -> bytes:
    return value.to_bytes(size, endian)  # type: ignore[arg-type]


def guess(frames: list[bytes]) -> list[dict]:
    """Find checksum algorithm/range/position combos that fit every frame.

    Tries the checksum at the end of the frame (optionally before a 1-2 byte
    tail), covering data from a start offset (0..3) up to the checksum.
    Returns candidate descriptions, most specific first.
    """
    frames = [f for f in frames if len(f) >= 4]
    if len(frames) < 2:
        return []
    results = []
    for name, (fn, w) in ALGORITHMS.items():
        for tail in (0, 1, 2):
            for start in range(0, 4):
                for endian in (("little", "big") if w == 2 else ("little",)):
                    ok = True
                    for f in frames:
                        end = len(f) - tail - w
                        if end <= start:
                            ok = False
                            break
                        got = int.from_bytes(f[end : end + w], endian)  # type: ignore[arg-type]
                        if fn(f[start:end]) != got:
                            ok = False
                            break
                    if ok:
                        results.append(
                            {
                                "algorithm": name,
                                "covers_from": start,
                                "tail_bytes": tail,
                                "endian": endian,
                                "frames_checked": len(frames),
                            }
                        )
    # Constant frames make many sums match; prefer wider/CRC algorithms.
    results.sort(key=lambda r: (-width(r["algorithm"]), r["tail_bytes"], r["covers_from"]))
    return results
