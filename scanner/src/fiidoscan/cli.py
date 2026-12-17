"""fiidoscan: explore and verify the Fiido e-bike BLE protocol from a Mac.

Commands
  scan      list nearby BLE devices (Fiido-looking ones first)
  gatt      connect, list every service/characteristic, read open values
  monitor   subscribe to all notifications, show byte-level changes; type a
            label + Enter while you change something on the bike to mark it
  shell     interactive console (read/write/subscribe/send/mark/decode)
  send      send one documented command and show the reply
  verify    run every documented query and check replies against the docs
  regs      read-only dump of all registers, flags undocumented ones
  regwatch  poll registers, show which change when you use the bike
            (type a label + Enter to mark what you just did)
  probe     generic sweep with the protocol's read-only probe template
  analyze   offline: field/checksum/marker analysis of a session log
  checksum  offline: guess the checksum of example frames
  decode    offline: decode a frame with the protocol file
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import sys
import time
from pathlib import Path
from typing import Any

from rich.console import Console
from rich.table import Table
from rich.markup import escape
from rich.text import Text

from . import analyze as analyze_mod
from . import checksums, safety
from .regs import RegisterReader, describe_memory, owner, undocumented
from .link import BleakLink, Link, MockLink, SessionLog, default_log_path
from .protocol import FrameError, Protocol, decode_register, find_protocol, hx, norm_uuid, parse_hex, register_size

console = Console(highlight=False)

UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.I)
MAC_RE = re.compile(r"^([0-9a-f]{2}:){5}[0-9a-f]{2}$", re.I)


# --------------------------------------------------------------------------
# helpers


def load_proto(args) -> Protocol | None:
    try:
        p = find_protocol(args.protocol)
    except Exception as e:
        console.print(f"[red]could not load protocol file: {e}[/]")
        sys.exit(2)
    if p is None:
        console.print("[yellow]no protocol file found; running in raw mode[/]")
    return p


def open_log(args, kind: str) -> SessionLog:
    if args.no_log:
        return SessionLog(None)
    path = Path(args.log) if args.log else default_log_path(kind)
    console.print(f"[dim]session log: {path}[/]")
    return SessionLog(path)


def show_ascii(data: bytes) -> str:
    if data and all(32 <= b < 127 for b in data.rstrip(b"\0")):
        return repr(data.rstrip(b"\0").decode())
    return ""


async def find_device(args, proto: Protocol | None):
    from bleak import BleakScanner

    target = args.target
    if target and (UUID_RE.match(target) or MAC_RE.match(target)):
        dev = await BleakScanner.find_device_by_address(target, timeout=args.scan_time)
        if not dev:
            raise SystemExit(f"device {target} not found (is the bike on and the official app disconnected?)")
        return dev
    console.print(f"[dim]scanning {args.scan_time}s for {target or 'a Fiido bike'}…[/]")
    found = await BleakScanner.discover(timeout=args.scan_time, return_adv=True)
    cands = []
    for dev, adv in found.values():
        name = adv.local_name or dev.name or ""
        if target:
            if target.lower() in name.lower():
                cands.append((adv.rssi, dev))
        elif proto and proto.matches_name(name):
            cands.append((adv.rssi, dev))
    if not cands:
        raise SystemExit("no matching device found. Run `fiidoscan scan --all` and pass the address or a name part.")
    cands.sort(key=lambda x: -x[0])
    dev = cands[0][1]
    console.print(f"[green]using {dev.name} {dev.address}[/]")
    return dev


async def open_link(args, proto: Protocol | None, log: SessionLog) -> Link:
    if args.mock:
        link: Link = MockLink(proto, log)
    else:
        link = BleakLink(await find_device(args, proto), proto, log)
    await link.connect()
    return link


def parse_kv(items: list[str]) -> dict[str, Any]:
    out = {}
    for it in items:
        if "=" not in it:
            raise SystemExit(f"argument '{it}' should be name=value")
        k, v = it.split("=", 1)
        out[k] = v
    return out


def compact(values: dict) -> str:
    """One-line register/field summary: bit sets show only the set flags."""
    out = []
    for k, v in values.items():
        if isinstance(v, dict) and "raw" in v:
            on = [n for n, b in v.items() if b is True]
            v = f"{v['raw']}({'+'.join(on) or '-'})"
        out.append(f"{k}={v}")
    return " ".join(out)


def render_diff(data: bytes, prev: bytes | None) -> Text:
    t = Text()
    for i, b in enumerate(data):
        changed = prev is not None and (i >= len(prev) or prev[i] != b)
        t.append(f"{b:02X}", style="bold black on yellow" if changed else "")
        t.append(" ")
    return t


def describe(proto: Protocol | None, data: bytes) -> str:
    if not proto:
        return ""
    info = proto.identify(data)
    bits = []
    if info.get("registers"):
        bits.append("[cyan]" + escape(compact(info["registers"])) + "[/]")
    if "message" in info:
        fields = ", ".join(f"{k}={v}" for k, v in info["fields"].items())
        bits.append(f"[cyan]{info['message']}[/] {fields}")
    if info.get("checksum_ok") is False:
        bits.append("[red]bad checksum[/]")
    if "frame_error" in info and proto.framing:
        bits.append("[dim]unframed[/]")
    return "  ".join(bits)


# --------------------------------------------------------------------------
# scan


async def cmd_scan(args, proto):
    from bleak import BleakScanner

    log = open_log(args, "scan")
    console.print(f"scanning {args.scan_time}s…")
    found = await BleakScanner.discover(timeout=args.scan_time, return_adv=True)
    rows = []
    for dev, adv in found.values():
        name = adv.local_name or dev.name or ""
        fiido = bool(proto and proto.matches_name(name)) or "fiido" in name.lower()
        if not args.all and not fiido and not name:
            continue
        mfr = {f"{k:#06x}": hx(v) for k, v in adv.manufacturer_data.items()}
        svc_data = {norm_uuid(k): hx(v) for k, v in adv.service_data.items()}
        rows.append((fiido, adv.rssi, dev.address, name, adv.service_uuids, mfr, svc_data, adv.tx_power))
        log.write("adv", address=dev.address, name=name, rssi=adv.rssi, services=adv.service_uuids, manufacturer=mfr, service_data=svc_data, tx_power=adv.tx_power)
    rows.sort(key=lambda r: (not r[0], -r[1]))
    t = Table(title="BLE devices" + ("" if args.all else " (named; --all for everything)"))
    for c in ("", "RSSI", "address", "name", "services", "manufacturer data", "service data"):
        t.add_column(c, overflow="fold")
    for fiido, rssi, addr, name, svcs, mfr, sd, _tx in rows:
        t.add_row("★" if fiido else "", str(rssi), addr, name, "\n".join(svcs), "\n".join(f"{k}: {v}" for k, v in mfr.items()), "\n".join(f"{k[4:8]}: {v}" for k, v in sd.items()))
    console.print(t)
    console.print("[dim]★ = matches Fiido name patterns. macOS shows CoreBluetooth UUIDs, not MAC addresses.[/]")
    log.close()


# --------------------------------------------------------------------------
# gatt


async def cmd_gatt(args, proto):
    log = open_log(args, "gatt")
    link = await open_link(args, proto, log)
    try:
        tree = link.services_tree()
        documented = set()
        if proto:
            for ch in proto.channels.values():
                documented |= {ch.service, ch.write, ch.notify}
        for s in tree:
            s_doc = "[green]documented[/]" if s["uuid"] in documented else "[yellow]undocumented[/]"
            blocked = s["uuid"] in safety.DENY_SERVICES or (proto and s["uuid"] in proto.forbidden_services)
            console.print(f"\n[bold]service {s['uuid']}[/] {s['description']} {s_doc}{' [red]CLOSED (no writes)[/]' if blocked else ''}")
            for c in s["characteristics"]:
                c_doc = "✓" if c["uuid"] in documented else "?"
                line = f"  {c_doc} char {c['uuid']}  #{c['handle']}  " + escape(f"[{', '.join(c['properties'])}]") + f"  {c['description']}"
                value = None
                if args.read and "read" in c["properties"]:
                    try:
                        data = await link.read(c["uuid"])
                        value = data
                        line += f"\n      = {hx(data)} {show_ascii(data)}"
                    except Exception as e:
                        line += f"\n      [red]read failed: {e}[/] (may need pairing — not attempted)"
                c["value"] = hx(value) if value is not None else None
                console.print(line)
                for d in c["descriptors"]:
                    dline = f"      desc {d['uuid'][4:8]} #{d['handle']} {d['description']}"
                    if args.read and d["uuid"][4:8] in ("2901", "2904"):
                        try:
                            dv = await link.read_descriptor(d["handle"])
                            d["value"] = hx(dv)
                            dline += f" = {hx(dv)} {show_ascii(dv)}"
                        except Exception as e:
                            dline += f" [red]({e})[/]"
                    console.print(dline)
        log.write("gatt", services=tree)
        if args.json:
            Path(args.json).write_text(json.dumps(tree, indent=2))
            console.print(f"\nwrote {args.json}")
        if proto:
            missing = [f"{ch.name}:{u}" for ch in proto.channels.values() for u in (ch.service, ch.write, ch.notify) if u and u not in {x["uuid"] for s in tree for x in [s, *s["characteristics"]]}]
            if missing:
                console.print(f"\n[red]documented but not present on this device:[/] {', '.join(missing)}")
            else:
                console.print("\n[green]all documented channels are present[/]")
    finally:
        await link.disconnect()
        log.close()


# --------------------------------------------------------------------------
# monitor


async def cmd_monitor(args, proto):
    log = open_log(args, "monitor")
    link = await open_link(args, proto, log)
    last: dict[tuple[str, str], bytes] = {}
    repeats: dict[tuple[str, str], int] = {}
    stats = {"rx": 0}

    def on_rx(uuid: str, data: bytes) -> None:
        stats["rx"] += 1
        key = (uuid, proto.key(data) if proto else f"{hx(data[:2])} len={len(data)}")
        prev = last.get(key)
        if prev == data and not args.all_frames:
            repeats[key] = repeats.get(key, 0) + 1
            return
        last[key] = data
        r = repeats.pop(key, 0)
        line = Text(f"{time.strftime('%H:%M:%S')} {uuid[4:8]} ", style="dim")
        red = proto.redact if proto else (lambda b: b)
        line.append_text(render_diff(red(data), red(prev) if prev is not None else None))
        if r:
            line.append(f" (+{r} same)", style="dim")
        console.print(line)
        d = describe(proto, data)
        if d:
            console.print("           " + d)

    link.on_notify(on_rx)
    subs = await link.subscribe_all() if not args.chars else [await link.subscribe(c) or c for c in args.chars]
    console.print(f"[green]subscribed to {len(subs)} characteristic(s)[/]. Changed bytes are highlighted.")
    console.print("[bold]Type a label and Enter to drop a marker[/] (e.g. 'lights on'), Ctrl-C to stop.\n")

    loop = asyncio.get_running_loop()
    stop = asyncio.Event()

    def on_stdin() -> None:
        line = sys.stdin.readline()
        if not line:
            loop.remove_reader(sys.stdin.fileno())
            return
        label = line.strip()
        if label:
            log.write("mark", label=label)
            console.print(f"[magenta]── marker: {label} ──[/]")

    if sys.stdin.isatty():
        loop.add_reader(sys.stdin.fileno(), on_stdin)
    try:
        if args.duration:
            await asyncio.wait_for(stop.wait(), args.duration)
        else:
            await stop.wait()
    except (asyncio.TimeoutError, asyncio.CancelledError):
        pass
    finally:
        if sys.stdin.isatty():
            loop.remove_reader(sys.stdin.fileno())
        console.print(f"\n{stats['rx']} notifications received")
        await link.disconnect()
        log.close()


# --------------------------------------------------------------------------
# send / verify


def fmt_reg(data: bytes, r: dict) -> str:
    v = decode_register(data, r)
    return compact(v) if isinstance(v, dict) else f"{r['name']}={v}"


async def cmd_send(args, proto):
    if not proto:
        raise SystemExit("send needs a protocol file")
    log = open_log(args, "send")
    link = await open_link(args, proto, log)
    try:
        safety.check_command(args.command, proto)
        await link.subscribe_all()
        kv = parse_kv(args.args)
        c = proto.commands[args.command]
        # Writes get no ack, so read the target register before and after.
        addr = c.get("frame", {}).get("addr")
        rr = RegisterReader(link, proto) if c.get("kind") in ("set", "action") and addr is not None and proto.register_space else None
        before = await rr.read(addr, 1) if rr else None
        if rr:
            console.print(f"register {addr:#04x} before: " + (f"{before[0]:02X} {fmt_reg(before, proto.registers[addr]) if addr in proto.registers else ''}" if before else "[yellow]no answer[/]"))
        if "rmw" in c:
            if not before:
                raise SystemExit("could not read the register; not writing")
            kv["_current"] = before[0]
        chan, frame = proto.build(args.command, kv)
        if c.get("kind") in ("set", "action") and not args.yes:
            ans = await asyncio.to_thread(input, f"'{args.command}' changes the bike ({c.get('description', '')}). Send {hx(frame)}? [y/N] ")
            if ans.strip().lower() != "y":
                return
        console.print(f"→ {hx(frame)}")
        replies = await link.send(args.command, kv, wait=args.wait)
        for u, d in replies:
            console.print(f"← {u[4:8]} {hx(proto.redact(d) if proto else d)}  {describe(proto, d)}")
        if rr:
            await asyncio.sleep(0.3)
            after = await rr.read(addr, 1)
            want = proto.framing.decode(frame).payload[:1] if proto.framing else b""
            if not after:
                console.print(f"register {addr:#04x} after: [yellow]no answer[/]")
            else:
                desc = fmt_reg(after, proto.registers[addr]) if addr in proto.registers else ""
                ok = "[green]took effect[/]" if after == want else ("[yellow]unchanged[/]" if after == before else "[red]differs from what was written[/]")
                console.print(f"register {addr:#04x} after:  {after[0]:02X} {desc}  {ok}")
        elif not replies:
            console.print("[yellow]no reply[/]")
    finally:
        await link.disconnect()
        log.close()


async def cmd_verify(args, proto):
    if not proto:
        raise SystemExit("verify needs a protocol file")
    log = open_log(args, "verify")
    link = await open_link(args, proto, log)
    t = Table(title=f"verify {proto.name} ({proto.path.name})")
    for c in ("check", "result", "detail"):
        t.add_column(c, overflow="fold")
    results = []

    def add(check, ok, detail):
        style = {"PASS": "green", "FAIL": "red", "NO REPLY": "yellow", "SKIP": "dim", "INFO": "cyan"}[ok]
        t.add_row(check, f"[{style}]{ok}[/]", detail)
        results.append({"check": check, "result": ok, "detail": detail})

    try:
        present = set(link.chars) | {c.service for c in link.chars.values()}
        for ch in proto.channels.values():
            for role, u in (("service", ch.service), ("write", ch.write), ("notify", ch.notify)):
                if u:
                    add(f"gatt {ch.name}.{role}", "PASS" if u in present else "FAIL", u)
        # Passive: what does the bike send unprompted?
        passive: list[bytes] = []
        link.on_notify(lambda u, d: passive.append(d))
        await link.subscribe_all()
        await asyncio.sleep(args.listen)
        background = {proto.key(d) for d in passive}
        if passive:
            known = [d for d in passive if "message" in proto.identify(d)]
            bad = [d for d in passive if proto.identify(d).get("checksum_ok") is False]
            add("passive telemetry", "PASS" if known else "INFO", f"{len(passive)} frames, {len(known)} decoded, {len(bad)} bad checksum")
        else:
            add("passive telemetry", "INFO", f"nothing in {args.listen}s")
        for name, c in proto.commands.items():
            if c.get("kind") != "query" or c.get("closed") or c.get("verify") is False:
                add(name, "SKIP", f"kind={c.get('kind')}")
                continue
            try:
                replies = await link.send(name)
            except Exception as e:
                add(name, "FAIL", f"send error: {e}")
                continue
            resp = c.get("response") or {}
            match = resp.get("match")
            hit = None
            for _u, d in replies:
                dec = None
                if proto.framing:
                    try:
                        dec = proto.framing.decode(d)
                    except FrameError:
                        pass
                if match and proto._match(match, d, dec):
                    hit = d
                    break
            if hit is not None:
                info = proto.identify(hit)
                ok = info.get("checksum_ok", True)
                bad = []
                if info.get("registers") is not None and (rr := proto.register_reply(proto.framing.decode(hit))):
                    mem = {rr[0] + i: b for i, b in enumerate(rr[1])}
                    bad = [f"{d['name']}={d['value']}" for d in describe_memory(proto, mem) if not d["in_range"]]
                fields = compact(info.get("registers") or info.get("fields") or {})
                add(name, "PASS" if ok and not bad else "FAIL", escape(fields) + (f"\nout of range: {bad}" if bad else ""))
            elif other := [d for _u, d in replies if proto.key(d) not in background]:
                add(name, "FAIL", "unexpected reply: " + "; ".join(hx(d) for d in other[:3]))
            else:
                add(name, "NO REPLY", "")
            await asyncio.sleep(0.2)
    finally:
        await link.disconnect()
        log.write("verify", results=results)
        log.close()
    console.print(t)


# --------------------------------------------------------------------------
# probe (discovery of undocumented commands)


def _range(text: str) -> list[int]:
    out = []
    for part in text.split(","):
        if "-" in part:
            a, b = part.split("-")
            out.extend(range(int(a, 0), int(b, 0) + 1))
        else:
            out.append(int(part, 0))
    return out


async def cmd_probe(args, proto):
    if not proto or not proto.probe or not proto.framing:
        raise SystemExit(
            "probe needs a protocol file with framing and a `probe:` section that defines a READ-ONLY request template.\n"
            "Without a confirmed read opcode the scanner will not guess writes. Use `monitor` with markers instead."
        )
    if not args.yes_this_is_my_bike:
        raise SystemExit("probe sends undocumented requests. Re-run with --yes-this-is-my-bike (bike on the stand, not moving).")
    pr = proto.probe
    field = pr["field"]
    lo, hi = pr.get("range", [0, 255])
    ids = _range(args.ids) if args.ids else list(range(lo, hi + 1, int(pr.get("step", 1))))
    skip = set(_range(",".join(str(x) for x in pr.get("skip", [])))) if pr.get("skip") else set()
    known = {int(c.get("frame", {}).get(field, -1)) for c in proto.commands.values() if "frame" in c}
    if not args.include_known:
        skip |= known
    ids = [i for i in ids if i not in skip]
    base = dict(pr.get("frame", {}))
    payload = parse_hex(pr.get("payload", "")) if pr.get("payload") else b""
    chan = proto.channels[pr.get("channel", next(iter(proto.channels)))]

    console.print(f"[bold]probe[/] {len(ids)} values of '{field}' on {chan.name} with template {base} payload={hx(payload) or '-'}")
    console.print(f"skipping {len(skip)} (documented or forbidden). Delay {args.delay}s.")
    ans = await asyncio.to_thread(input, "Bike is on the stand / not moving, and you accept the risk? [y/N] ")
    if ans.strip().lower() != "y":
        return
    log = open_log(args, "probe")
    link = await open_link(args, proto, log)
    found = []
    replies: list[tuple[float, str, bytes]] = []
    link.on_notify(lambda u, d: replies.append((time.time(), u, d)))
    try:
        await link.subscribe_all()
        await asyncio.sleep(1.0)
        baseline = {proto.key(d) for _, _, d in replies}
        console.print(f"baseline: {len(baseline)} unsolicited frame kinds ignored")
        for n, i in enumerate(ids):
            if not link.connected:
                console.print("[red]link dropped — stopping[/]")
                break
            frame = proto.build_frame({**base, field: i}, payload)
            mark = len(replies)
            await link.write(chan.write, frame, response=chan.write_response, reason=f"probe:{field}={i:#04x}")
            await asyncio.sleep(args.delay)
            new = [(u, d) for _, u, d in replies[mark:] if proto.key(d) not in baseline]
            if new:
                for u, d in new:
                    console.print(f"[green]{field}={i:#04x}[/] → {hx(d)} {describe(proto, d)}")
                found.append({"id": i, "request": hx(frame), "replies": [hx(d) for _, d in new]})
                log.write("probe_hit", id=i, request=hx(frame), replies=[hx(d) for _, d in new])
            elif n % 16 == 0:
                console.print(f"[dim]… {field}={i:#04x}[/]")
    finally:
        await link.disconnect()
        log.close()
    console.print(f"\n[bold]{len(found)} responding id(s)[/]: {', '.join(f'{f['id']:#04x}' for f in found)}")
    if args.json:
        Path(args.json).write_text(json.dumps(found, indent=2))


# --------------------------------------------------------------------------
# register tools (read-only)


def _span(text: str | None) -> tuple[int, int]:
    if not text:
        return 0x00, 0xFF
    a, _, b = text.partition("-")
    return int(a, 0), int(b or a, 0)


def print_memory(proto: Protocol, mem: dict[int, int | None]) -> None:
    console.print("[bold]register map[/]  [green]documented[/]  [yellow]undocumented non-zero[/]  [dim]·· no reply[/]")
    console.print("[dim]     " + " ".join(f"{i:2X}" for i in range(16)) + "[/]")
    for r in sorted({a & 0xF0 for a in mem}):
        line = Text(f"{r:02X}:  ", style="dim")
        for i in range(16):
            a = r + i
            if a not in mem:
                line.append("   ")
                continue
            v = mem[a]
            if v is None:
                line.append("·· ", style="dim")
                continue
            style = "green" if owner(proto, a) else ("bold yellow" if v else "dim")
            line.append(f"{v:02X} ", style=style)
        console.print(line)


async def cmd_regs(args, proto):
    if not proto:
        raise SystemExit("regs needs a protocol file")
    log = open_log(args, "regs")
    link = await open_link(args, proto, log)
    try:
        await link.subscribe_all()
        rr = RegisterReader(link, proto)
        lo, hi = _span(args.range)
        console.print(f"reading registers {lo:#04x}..{hi:#04x} with the documented read request (read-only)…")
        mem = await rr.sweep(lo, hi, block=args.block, delay=args.delay)
    finally:
        await link.disconnect()
    log.write("register_dump", memory={f"{a:#04x}": v for a, v in mem.items()})
    log.close()
    print_memory(proto, mem)
    t = Table(title="documented registers")
    for c in ("addr", "name", "raw", "value", ""):
        t.add_column(c, overflow="fold")
    for d in describe_memory(proto, mem):
        t.add_row(f"{d['addr']:#04x}", d["name"], d["raw"], escape(f"{d['value']} {d['unit']}"), "" if d["in_range"] else "[red]out of range[/]")
    console.print(t)
    und = undocumented(proto, mem)
    answered = sum(1 for v in mem.values() if v is not None)
    console.print(f"{answered}/{len(mem)} addresses answered; [yellow]{len(und)} undocumented non-zero[/]: " + " ".join(f"{a:02X}={v:02X}" for a, v in und))
    if args.json:
        Path(args.json).write_text(json.dumps({f"{a:#04x}": v for a, v in mem.items()}, indent=1))
        console.print(f"wrote {args.json}")


async def cmd_regwatch(args, proto):
    if not proto:
        raise SystemExit("regwatch needs a protocol file")
    log = open_log(args, "regwatch")
    link = await open_link(args, proto, log)
    loop = asyncio.get_running_loop()
    lo, hi = _span(args.range)
    console.print(f"watching {lo:#04x}..{hi:#04x} every {args.interval}s (read-only). "
                  "[bold]Change one thing on the bike, type what you did + Enter[/]. Ctrl-C to stop.")

    def on_stdin() -> None:
        line = sys.stdin.readline()
        if not line:
            loop.remove_reader(sys.stdin.fileno())
        elif line.strip():
            log.write("mark", label=line.strip())
            console.print(f"[magenta]── marker: {line.strip()} ──[/]")

    if sys.stdin.isatty():
        loop.add_reader(sys.stdin.fileno(), on_stdin)
    try:
        await link.subscribe_all()
        rr = RegisterReader(link, proto)
        prev: dict[int, int | None] | None = None
        noisy: set[int] = set()
        n = 0
        while link.connected and (not args.count or n < args.count):
            mem = await rr.sweep(lo, hi, block=args.block, delay=0.05)
            n += 1
            log.write("register_dump", memory={f"{a:#04x}": v for a, v in mem.items()})
            if prev is None:
                console.print(f"baseline: {sum(v is not None for v in mem.values())} addresses answered")
            else:
                changes = [(a, prev.get(a), v) for a, v in mem.items() if v is not None and prev.get(a) is not None and prev.get(a) != v]
                for a, old, new in changes:
                    o = owner(proto, a)
                    if o and o[1].get("counter") and not args.show_counters:
                        continue  # still in the log, just not printed
                    name = f"{o[1]['name']}[{a - o[0]}]" if o and register_size(o[1]) > 1 else (o[1]["name"] if o else "[yellow]UNDOCUMENTED[/]")
                    bits = f" bits changed {old ^ new:08b}" if old is not None else ""
                    tag = " [dim](changes often)[/]" if a in noisy else ""
                    console.print(f"{time.strftime('%H:%M:%S')} {a:02X} {old:02X}→{new:02X}  {name}{bits}{tag}")
                    noisy.add(a)
            prev = mem
            await asyncio.sleep(args.interval)
    finally:
        if sys.stdin.isatty():
            loop.remove_reader(sys.stdin.fileno())
        await link.disconnect()
        log.close()


# --------------------------------------------------------------------------
# shell

SHELL_HELP = """\
  ls                       list characteristics
  r <char>                 read (char = full/short uuid, prefix or #handle)
  w <char> <hex>           write raw bytes (closed services refused)
  sub <char> | sub all     subscribe to notifications
  cmds                     list documented commands
  send <cmd> [k=v ...]     send documented command
  frame k=v ... [p=<hex>]  build+send a frame with the protocol framing
  mark <label>             drop a marker in the log
  decode <hex>             decode bytes with the protocol file
  quit"""


async def cmd_shell(args, proto):
    log = open_log(args, "shell")
    link = await open_link(args, proto, log)
    link.on_notify(lambda u, d: console.print(f"\n← {u[4:8]} {hx(proto.redact(d) if proto else d)}  {describe(proto, d)}"))
    console.print(f"connected, {len(link.chars)} characteristics. 'help' for commands.")
    try:
        while link.connected:
            try:
                line = (await asyncio.to_thread(input, "fiido> ")).strip()
            except EOFError:
                break
            if not line:
                continue
            parts = line.split()
            op, rest = parts[0].lower(), parts[1:]
            try:
                if op in ("q", "quit", "exit"):
                    break
                elif op == "help":
                    console.print(SHELL_HELP)
                elif op == "ls":
                    for c in link.chars.values():
                        console.print(f"#{c.handle:<4} {c.uuid}  svc {c.service[4:8]}  " + escape(f"[{', '.join(c.properties)}]"))
                elif op == "r":
                    d = await link.read(rest[0])
                    console.print(f"{hx(d)} {show_ascii(d)}")
                elif op == "w":
                    c = link.resolve(rest[0])
                    data = parse_hex("".join(rest[1:]))
                    safety.check_write(c.service, c.uuid, proto)
                    safety.check_raw_frame(data)
                    if not safety.is_documented_channel(c.uuid, proto):
                        ok = (await asyncio.to_thread(input, f"{c.uuid} is not a documented command channel. Write {hx(data)}? [y/N] ")).strip().lower()
                        if ok != "y":
                            continue
                    await link.write(c.uuid, data, reason="shell")
                elif op == "sub":
                    if rest and rest[0] == "all":
                        console.print(f"subscribed {len(await link.subscribe_all())}")
                    else:
                        await link.subscribe(rest[0])
                elif op == "cmds":
                    for n, c in (proto.commands if proto else {}).items():
                        console.print(f"{n:24} {c.get('kind', ''):8} {c.get('confidence', ''):7} {c.get('description', '')}")
                elif op == "send":
                    if not proto:
                        raise ValueError("no protocol file")
                    c = proto.commands[rest[0]]
                    kv = parse_kv(rest[1:])
                    _, frame = proto.build(rest[0], kv)
                    if c.get("kind") in ("set", "action"):
                        ok = (await asyncio.to_thread(input, f"send {hx(frame)} ({c.get('kind')})? [y/N] ")).strip().lower()
                        if ok != "y":
                            continue
                    console.print(f"→ {hx(frame)}")
                    await link.send(rest[0], kv)
                elif op == "frame":
                    if not proto or not proto.primary:
                        raise ValueError("no protocol framing")
                    kv = parse_kv(rest)
                    payload = parse_hex(kv.pop("p", "")) if "p" in kv else b""
                    frame = proto.build_frame({k: int(v, 0) for k, v in kv.items()}, payload)
                    ok = (await asyncio.to_thread(input, f"send {hx(frame)}? [y/N] ")).strip().lower()
                    if ok == "y":
                        await link.write(proto.primary.write, frame, response=proto.primary.write_response, reason="shell-frame")
                elif op == "mark":
                    log.write("mark", label=" ".join(rest))
                    console.print("[magenta]marked[/]")
                elif op == "decode":
                    d = parse_hex("".join(rest))
                    console.print(proto.identify(d) if proto else hx(d))
                else:
                    console.print("unknown command; 'help'")
            except safety.Blocked as e:
                console.print(f"[red]blocked: {e}[/]")
            except Exception as e:
                console.print(f"[red]{type(e).__name__}: {e}[/]")
    finally:
        await link.disconnect()
        log.close()


# --------------------------------------------------------------------------
# offline


def cmd_analyze(args, proto):
    rep = analyze_mod.report(args.logfile, proto)
    if args.json:
        print(json.dumps(rep, indent=2))
        return
    console.print(f"[bold]{rep['file']}[/]: {rep['events']} events, {rep['tx']} sent")
    for g in rep["groups"]:
        console.print(f"\n[bold]{g['char'][4:8]} {g['key']}[/]  ×{g['count']}  lengths {g['lengths']}")
        for ex in g["examples"]:
            console.print(f"   {ex}")
        consts = "".join("··" if b["const"] else f"{b['offset']:02d}"[-2:] for b in g["bytes"])
        console.print(f"   varying offsets: {[b['offset'] for b in g['bytes'] if not b['const']]}")
        for b in g["bytes"]:
            if b["counter"]:
                console.print(f"   offset {b['offset']}: looks like a counter")
        for u in g["u16"][:6]:
            console.print(f"   u16{u['endian'][0]}e @{u['offset']}: {u['min']}..{u['max']} (max step {u['max_step']})")
        _ = consts
    for char, cands in rep["checksum_candidates"].items():
        if cands:
            console.print(f"\nchecksum candidates for {char[4:8]}:")
            for c in cands:
                console.print(f"   {c['algorithm']} over bytes[{c['covers_from']}:-{c['tail_bytes'] + checksums.width(c['algorithm'])}] {c['endian']} ({c['frames_checked']} frames)")
    for m in rep["markers"]:
        console.print(f"\n[magenta]marker '{m['label']}'[/]")
        if not m["changes"]:
            console.print("   no frame changed around it")
        for c in m["changes"]:
            console.print(f"   {c['char'][4:8]} {c['key']}: offsets {c['changed_offsets_not_noise'] or c['changed_offsets']}")
            console.print(f"      before {c['before']}\n      after  {c['after']}")


def cmd_checksum(args, proto):
    frames = [parse_hex(h) for h in args.frames]
    res = checksums.guess(frames)
    if not res:
        console.print("no single checksum fits all frames (need ≥2 different frames)")
    for r in res[:15]:
        console.print(f"{r['algorithm']:18} covers [{r['covers_from']}:-{r['tail_bytes'] + checksums.width(r['algorithm'])}]  tail={r['tail_bytes']}  {r['endian']}")


def cmd_decode(args, proto):
    if not proto:
        raise SystemExit("decode needs a protocol file")
    console.print_json(json.dumps(proto.identify(parse_hex("".join(args.hex))), default=str))


# --------------------------------------------------------------------------


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(prog="fiidoscan", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--protocol", help="protocol YAML (default: protocol/fiido.yaml found upwards)")
    ap.add_argument("--mock", action="store_true", help="use the simulated bike from the protocol file")
    ap.add_argument("--log", help="session log path (default logs/<time>-<cmd>.jsonl)")
    ap.add_argument("--no-log", action="store_true")
    ap.add_argument("--scan-time", type=float, default=6.0)
    ap.add_argument("--allow-restricted", action="store_true", help="allow legally sensitive commands (speed limit, throttle); needs OPENFIIDO_RESTRICTED=1")
    sub = ap.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("scan")
    s.add_argument("--all", action="store_true", help="include unnamed devices")

    def target(p):
        p.add_argument("target", nargs="?", help="address/UUID or part of the name (default: first Fiido-looking device)")

    s = sub.add_parser("gatt"); target(s)
    s.add_argument("--no-read", dest="read", action="store_false", help="do not read values")
    s.add_argument("--json", help="write the GATT tree to this file")

    s = sub.add_parser("monitor"); target(s)
    s.add_argument("--chars", nargs="*", help="only these characteristics")
    s.add_argument("--duration", type=float)
    s.add_argument("--all-frames", action="store_true", help="print repeated identical frames too")

    s = sub.add_parser("shell"); target(s)

    s = sub.add_parser("send")
    s.add_argument("command")
    s.add_argument("args", nargs="*", help="name=value")
    s.add_argument("--target")
    s.add_argument("--wait", type=float)
    s.add_argument("--yes", action="store_true", help="don't confirm set/action commands")

    s = sub.add_parser("verify"); target(s)
    s.add_argument("--listen", type=float, default=4.0, help="seconds to listen passively first")

    s = sub.add_parser("probe"); target(s)
    s.add_argument("--ids", help="e.g. 0x00-0x3f,0x80")
    s.add_argument("--delay", type=float, default=0.6)
    s.add_argument("--include-known", action="store_true")
    s.add_argument("--yes-this-is-my-bike", action="store_true")
    s.add_argument("--json")

    s = sub.add_parser("regs", help="read-only dump of the register space"); target(s)
    s.add_argument("--range", help="e.g. 0x00-0xff (default)")
    s.add_argument("--block", type=int, default=16)
    s.add_argument("--delay", type=float, default=0.1)
    s.add_argument("--json")

    s = sub.add_parser("regwatch", help="poll registers and show what changes"); target(s)
    s.add_argument("--show-counters", action="store_true", help="also print registers marked counter: true (ride timer)")
    s.add_argument("--range", help="e.g. 0x1c-0x41 (default 0x00-0xff)")
    s.add_argument("--block", type=int, default=16)
    s.add_argument("--interval", type=float, default=1.0)
    s.add_argument("--count", type=int, help="stop after N sweeps")

    s = sub.add_parser("analyze")
    s.add_argument("logfile")
    s.add_argument("--json", action="store_true")

    s = sub.add_parser("checksum")
    s.add_argument("frames", nargs="+", help="hex frames")

    s = sub.add_parser("decode")
    s.add_argument("hex", nargs="+")

    args = ap.parse_args(argv)
    if not hasattr(args, "target"):
        args.target = None
    proto = load_proto(args)
    try:
        safety.set_allow_restricted(args.allow_restricted)
    except safety.Blocked as e:
        ap.error(str(e))
    offline = {"analyze": cmd_analyze, "checksum": cmd_checksum, "decode": cmd_decode}
    if args.cmd in offline:
        offline[args.cmd](args, proto)
        return
    fn = {"scan": cmd_scan, "gatt": cmd_gatt, "monitor": cmd_monitor, "shell": cmd_shell, "send": cmd_send, "verify": cmd_verify, "probe": cmd_probe, "regs": cmd_regs, "regwatch": cmd_regwatch}[args.cmd]
    try:
        asyncio.run(fn(args, proto))
    except KeyboardInterrupt:
        console.print("\nstopped")
    except safety.Blocked as e:
        console.print(f"[red]blocked: {e}[/]")
        sys.exit(3)


if __name__ == "__main__":
    main()
