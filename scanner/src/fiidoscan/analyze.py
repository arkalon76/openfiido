"""Offline analysis of session logs: find fields, checksums and what changed
around user markers ("lights on", "assist 3", ...)."""

from __future__ import annotations

import json
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path

from . import checksums
from .protocol import Protocol, hx


@dataclass
class Group:
    char: str
    key: str
    frames: list[tuple[float, bytes]] = field(default_factory=list)


def load(path: str | Path) -> list[dict]:
    out = []
    for line in Path(path).read_text().splitlines():
        line = line.strip()
        if line:
            out.append(json.loads(line))
    return out


def group_frames(events: list[dict], proto: Protocol | None) -> dict[tuple[str, str], Group]:
    groups: dict[tuple[str, str], Group] = {}
    for e in events:
        if e.get("event") != "rx":
            continue
        data = bytes.fromhex(e["hex"].replace(" ", ""))
        key = proto.key(data) if proto else f"{hx(data[:2])} len={len(data)}"
        g = groups.setdefault((e["char"], key), Group(e["char"], key))
        g.frames.append((e["t"], data))
    return groups


def byte_profile(frames: list[bytes]) -> list[dict]:
    """Per byte offset: constant or not, range, distinct count, trend."""
    if not frames:
        return []
    n = max(len(f) for f in frames)
    prof = []
    for i in range(n):
        vals = [f[i] for f in frames if len(f) > i]
        distinct = sorted(set(vals))
        incr = sum(1 for a, b in zip(vals, vals[1:]) if b == (a + 1) & 0xFF)
        prof.append(
            {
                "offset": i,
                "const": len(distinct) == 1,
                "min": min(vals),
                "max": max(vals),
                "distinct": len(distinct),
                "counter": len(vals) > 4 and incr >= 0.8 * (len(vals) - 1),
                "values": distinct[:8],
            }
        )
    return prof


def u16_candidates(frames: list[bytes]) -> list[dict]:
    """Varying 16-bit little/big endian words that look like smooth signals."""
    out = []
    if len(frames) < 3:
        return out
    n = min(len(f) for f in frames)
    for i in range(n - 1):
        for endian in ("little", "big"):
            vals = [int.from_bytes(f[i : i + 2], endian) for f in frames]  # type: ignore[arg-type]
            if len(set(vals)) < 3:
                continue
            steps = [abs(b - a) for a, b in zip(vals, vals[1:])]
            span = max(vals) - min(vals)
            if span and max(steps) <= span / 2 and max(vals) < 60000:
                out.append({"offset": i, "endian": endian, "min": min(vals), "max": max(vals), "max_step": max(steps)})
    return out


def marker_diffs(events: list[dict], proto: Protocol | None, window: float = 3.0) -> list[dict]:
    """For each marker, which bytes of which frame groups changed across it."""
    out = []
    groups = group_frames(events, proto)
    for e in events:
        if e.get("event") != "mark":
            continue
        t0 = e["t"]
        changes = []
        for (char, key), g in groups.items():
            before = [d for t, d in g.frames if t0 - window <= t < t0]
            after = [d for t, d in g.frames if t0 <= t <= t0 + window]
            if not before or not after:
                continue
            b, a = before[-1], after[-1]
            diff = [i for i in range(min(len(a), len(b))) if a[i] != b[i]]
            # Ignore offsets that also change on their own before the marker.
            noisy = set()
            for x, y in zip(before, before[1:]):
                noisy |= {i for i in range(min(len(x), len(y))) if x[i] != y[i]}
            stable = [i for i in diff if i not in noisy]
            if diff or len(a) != len(b):
                changes.append(
                    {
                        "char": char,
                        "key": key,
                        "before": hx(b),
                        "after": hx(a),
                        "changed_offsets": diff,
                        "changed_offsets_not_noise": stable,
                    }
                )
        out.append({"label": e.get("label", ""), "t": t0, "changes": changes})
    return out


def report(path: str | Path, proto: Protocol | None) -> dict:
    events = load(path)
    groups = group_frames(events, proto)
    by_char: dict[str, list[bytes]] = defaultdict(list)
    out_groups = []
    for (char, key), g in sorted(groups.items()):
        frames = [d for _, d in g.frames]
        by_char[char].extend(frames)
        out_groups.append(
            {
                "char": char,
                "key": key,
                "count": len(frames),
                "lengths": sorted({len(f) for f in frames}),
                "examples": [hx(f) for f in list(dict.fromkeys(frames))[:5]],
                "bytes": byte_profile(frames),
                "u16": u16_candidates(frames),
            }
        )
    csum = {}
    for char, frames in by_char.items():
        uniq = list(dict.fromkeys(frames))
        if len(uniq) >= 3:
            csum[char] = checksums.guess(uniq)[:6]
    tx = [e for e in events if e.get("event") == "tx"]
    return {
        "file": str(path),
        "events": len(events),
        "tx": len(tx),
        "groups": out_groups,
        "checksum_candidates": csum,
        "markers": marker_diffs(events, proto),
    }
