import asyncio
from pathlib import Path

import pytest

from fiidoscan import analyze, checksums, safety
from fiidoscan.link import MockLink, SessionLog
from fiidoscan.protocol import Protocol, parse_hex

P = Path(__file__).parent / "sample_protocol.yaml"


@pytest.fixture
def proto():
    return Protocol.load(P)


def test_encode_decode_roundtrip(proto):
    _, frame = proto.build("set_assist", {"level": "3"})
    assert frame == parse_hex("3A 10 01 03 14 0D 0A")
    d = proto.framing.decode(frame)
    assert d.checksum_ok and d.values["cmd"] == 0x10 and d.payload == b"\x03"


def test_param_range(proto):
    with pytest.raises(ValueError):
        proto.build("set_assist", {"level": "9"})


def test_identify_fields(proto):
    info = proto.identify(parse_hex("3A 81 04 64 00 50 01 3A 0D 0A"))
    assert info["message"] == "status"
    assert info["fields"] == {"speed": 10.0, "battery": 80, "light": True}
    assert info["checksum_ok"]


def test_bad_checksum_flagged(proto):
    assert proto.identify(parse_hex("3A 81 04 64 00 50 01 00 0D 0A"))["checksum_ok"] is False


def test_checksum_guess_finds_sum8():
    frames = [parse_hex(h) for h in ["3A 81 04 64 00 50 01 3A 0D 0A", "3A 81 04 6E 00 50 01 44 0D 0A", "3A 10 01 03 14 0D 0A"]]
    algs = {(r["algorithm"], r["covers_from"], r["tail_bytes"]) for r in checksums.guess(frames)}
    assert ("sum8", 1, 2) in algs


def test_crc_reference_values():
    assert checksums.crc16_modbus(b"123456789") == 0x4B37
    assert checksums.crc16_ccitt_false(b"123456789") == 0x29B1
    assert checksums.crc16_xmodem(b"123456789") == 0x31C3
    assert checksums.crc8_maxim(b"123456789") == 0xA1


def test_split_stream(proto):
    a, b = parse_hex("3A 81 04 64 00 50 01 3A 0D 0A"), parse_hex("3A 10 01 03 14 0D 0A")
    frames, rest = proto.framing.split_stream(b"\x00" + a + b + a[:3])
    assert frames == [a, b] and rest == a[:3]


def test_safety_blocks(proto):
    with pytest.raises(safety.Blocked):
        safety.check_command("flash", proto)
    with pytest.raises(safety.Blocked):
        safety.check_write("fe59", "8ec90003-f315-4f60-9fb8-838830daea50", proto)
    with pytest.raises(safety.Blocked):
        safety.check_write("180a", "2a29", proto)
    safety.check_write("ffe0", "ffe1", proto)


def test_mock_send_and_analyze(proto, tmp_path):
    log_path = tmp_path / "s.jsonl"

    async def run():
        link = MockLink(proto, SessionLog(log_path))
        await link.connect()
        await link.subscribe_all()
        assert (await link.read("2a29")) == b"Sample Co"
        replies = await link.send("get_status")
        assert any(proto.identify(d).get("message") == "status" for _, d in replies)
        with pytest.raises(safety.Blocked):
            await link.write("8ec90003", b"\x01")
        await asyncio.sleep(0.25)
        link.log.write("mark", label="light off")
        await asyncio.sleep(0.25)
        await link.disconnect()
        link.log.close()

    asyncio.run(run())
    rep = analyze.report(log_path, proto)
    assert rep["groups"] and rep["markers"][0]["label"] == "light off"
    assert any(c["algorithm"] == "sum8" for c in rep["checksum_candidates"].get("0000ffe2-0000-1000-8000-00805f9b34fb", []))


def test_fiido_protocol_mock_registers(tmp_path):
    from fiidoscan.protocol import find_protocol
    from fiidoscan.regs import RegisterReader, describe_memory

    proto = Protocol.load(Path(__file__).parents[2] / "protocol" / "fiido.yaml")
    # documented example frames must match what the codec builds
    for name, c in proto.commands.items():
        if "example" in c:
            assert proto.build(name)[1] == parse_hex(c["example"]) if not c.get("params") else True, name
    assert proto.build("set_assist", {"level": 3})[1] == parse_hex("46 64 AA 01 26 03 AC")
    assert proto.build("read_status")[1] == parse_hex("46 64 55 26 1C 4D")
    assert proto.build("read_ride_time")[1] == parse_hex("46 64 55 0C C8 B3")

    async def run():
        link = MockLink(proto, SessionLog(tmp_path / "r.jsonl"))
        await link.connect()
        await link.subscribe_all()
        rr = RegisterReader(link, proto)
        data = await rr.read(0x1C, 0x26)
        assert data is not None and len(data) == 0x26  # reassembled from 20-byte chunks
        mem = await rr.sweep(0x1C, 0x41, block=0x26, delay=0)
        vals = {d["name"]: d["value"] for d in describe_memory(proto, mem)}
        assert vals["odometer_km"] == 7550.0 and vals["battery_pct"] == 15 and vals["speed_limit_kmh"] == 25
        await link.send("set_assist", {"level": 2})
        assert (await rr.read(0x26, 1)) == b"\x02"
        with pytest.raises(safety.Blocked):
            await link.send("speed_limit", {"kmh": 100})
        with pytest.raises(safety.Blocked):
            await link.send("bike_guard_on")
        with pytest.raises(safety.Blocked):
            await link.write("00010203-0405-0607-0809-0a0b0c0d2b12", b"\x00")
        await link.disconnect()

    asyncio.run(run())


def test_sensitive_registers_hidden():
    from fiidoscan.protocol import find_protocol
    from fiidoscan.regs import hide_sensitive

    p = find_protocol()
    # A reply covering 0xD0..0xDF with digits at 0xD4..0xD9, as the T2 sends.
    payload = bytes.fromhex("00 00 00 4E") + b"012345" + bytes([8]) + b"Fiido"
    frame = p.build_frame({"type": 0xAA, "addr": 0xD0}, payload)
    info = p.identify(frame)
    assert info["checksum_ok"] and info["redacted"]
    assert b"012345".hex() not in info["hex"].replace(" ", "").lower()
    assert info["registers"]["code_string"] == "<hidden>"
    assert info["registers"]["ride_time_s"] == 0x4E
    red = p.redact(frame)
    assert red[5:9] == frame[5:9] and red[9:15] == b"******"
    mem = {0xD3: 0x4E, **{0xD4 + i: 0x30 + i for i in range(6)}, 0xDA: 8}
    assert hide_sensitive(p, mem) == 6
    assert mem[0xD4] is None and mem[0xD3] == 0x4E and mem[0xDA] == 8


def test_t2_values_decode():
    """Bytes read from the owner's T2 decode to the values in the YAML."""
    from fiidoscan.protocol import decode_register, find_protocol

    p = find_protocol()
    r = p.registers
    assert decode_register(bytes.fromhex("00 00 09 F6"), r[0x1C]) == pytest.approx(255.0)
    assert decode_register(bytes.fromhex("01 4A"), r[0x3E]) == pytest.approx(33.0)
    assert decode_register(bytes.fromhex("00 DC"), r[0x9B]) == pytest.approx(22.0)
    assert decode_register(bytes.fromhex("02 EE"), r[0x9F]) == 750
    assert decode_register(b"Fiido_T2", r[0xDB]) == "Fiido_T2"
    st = decode_register(bytes([0xA0]), r[0x27])
    assert st["power_on"] and st["speed_limit_flag"] and not st["headlight"]


def test_rmw_keeps_speed_limit_flag():
    from fiidoscan.protocol import find_protocol

    p = find_protocol()
    _, f = p.build("light_on", {"_current": 0xA0})
    assert f == p.build_frame({"type": 0xAA, "addr": 0x27}, bytes([0xA8]))
    _, f = p.build("power_off", {"_current": 0xA8})
    assert p.framing.decode(f).payload == bytes([0x20])  # bit 5 kept
    with pytest.raises(ValueError):
        p.build("light_on", {})
    for raw in ("power_on_raw", "power_on_light_raw", "power_off_raw", "set_state"):
        with pytest.raises(safety.Blocked):
            safety.check_command(raw, p)


def test_closed_service_not_subscribed():
    from fiidoscan.protocol import find_protocol
    proto = find_protocol()
    dfu_svc = "0000fe59-0000-1000-8000-00805f9b34fb"
    dfu_chr = "8ec90003-f315-4f60-9fb8-838830daea50"
    assert safety.is_closed(dfu_svc, dfu_chr, proto)
    assert not safety.is_closed("00010203-0405-0607-0809-0a0b0c0dffe0", "00010203-0405-0607-0809-0a0b0c0dffe1", proto)
    import pytest
    with pytest.raises(safety.Blocked):
        safety.check_subscribe(dfu_svc, dfu_chr, proto)


def test_watch_not_matched_as_bike():
    from fiidoscan.protocol import find_protocol
    proto = find_protocol()
    assert proto.matches_name("Fiido_T2")
    assert proto.matches_name("FIIDO_X")
    assert not proto.matches_name("Fiido_S3")   # the Fiido watch


def test_redacted_checksum_does_not_leak():
    from fiidoscan.protocol import find_protocol
    proto = find_protocol()
    def frame(addr, data):
        b = bytes([0x46, 0x64, 0xAA, len(data), addr]) + bytes(data)
        x = 0
        for c in b:
            x ^= c
        return b + bytes([x])
    f = frame(0xD4, b"7")
    red = proto.redact(f)
    assert red[-1] == 0x2A and b"7" not in red[5:]
    # bad checksum: still masked
    bad = f[:-1] + bytes([f[-1] ^ 1])
    assert b"7" not in proto.redact(bad)[5:]
    # unrelated register untouched
    g = frame(0x26, b"\x01")
    assert proto.redact(g) == g


def test_mac_floor_and_stalled_buffer_hidden():
    from fiidoscan.protocol import find_protocol
    proto = find_protocol()
    def frame(addr, data):
        b = bytes([0x46, 0x64, 0xAA, len(data), addr]) + bytes(data)
        x = 0
        for c in b:
            x ^= c
        return b + bytes([x])
    mac = bytes([0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E])
    f = frame(0x00, bytes(9) + mac + bytes(13))
    red = proto.redact(f)
    assert mac not in red and red[-1] == 0x2A
    info = proto.identify(f)
    assert "19 1A 1B 1C" not in str(info) and "1D 1E" not in str(info)
    # a bad frame followed by a real code reply, run together
    bad = frame(0xE0, b"\x00\x00\x00\x00")[:-1] + b"\x00"
    blob = bad + frame(0xD4, b"123456") + bytes(520)
    assert b"123456" not in proto.redact(blob)


def test_wrapping_reply_masked():
    from fiidoscan.protocol import find_protocol
    proto = find_protocol()
    b = bytes([0x46, 0x64, 0xAA, 0x0A, 0xFA]) + bytes(range(0xC1, 0xCB))
    x = 0
    for c in b:
        x ^= c
    red = proto.redact(b + bytes([x]))
    assert set(red[5:]) == {0x2A}


# ---- restricted opt-in and raw frames ----

def test_allow_restricted_needs_the_environment(monkeypatch):
    from fiidoscan import safety
    monkeypatch.delenv("OPENFIIDO_RESTRICTED", raising=False)
    with pytest.raises(safety.Blocked):
        safety.set_allow_restricted(True)
    assert safety.ALLOW_RESTRICTED is False
    monkeypatch.setenv("OPENFIIDO_RESTRICTED", "1")
    safety.set_allow_restricted(True)
    assert safety.ALLOW_RESTRICTED is True
    safety.set_allow_restricted(False)


def test_raw_frames_never_touch_closed_or_limit_registers(monkeypatch):
    from fiidoscan import safety
    safety.ALLOW_RESTRICTED = False
    for addr in (0x3C, 0x27, 0x2C, 0xD4, 0x0A, 0x2B, 0x52):
        with pytest.raises(safety.Blocked):
            safety.check_raw_frame(bytes([0x46, 0x64, 0xAA, 0x01, addr, 0x00, 0x00]))
    # A multi-byte write that runs into the code string is refused too.
    with pytest.raises(safety.Blocked):
        safety.check_raw_frame(bytes([0x46, 0x64, 0xFF, 0x04, 0xD2, 0, 0, 0, 0, 0]))
    # Reads and harmless writes pass.
    safety.check_raw_frame(bytes([0x46, 0x64, 0x55, 0x26, 0x1C, 0x4D]))
    safety.check_raw_frame(bytes([0x46, 0x64, 0xAA, 0x01, 0x28, 0x01, 0x00]))
    # With the opt-in, the limit registers are allowed but closed ones never are.
    monkeypatch.setenv("OPENFIIDO_RESTRICTED", "1")
    safety.set_allow_restricted(True)
    safety.check_raw_frame(bytes([0x46, 0x64, 0xAA, 0x01, 0x3C, 0x19, 0x00]))
    with pytest.raises(safety.Blocked):
        safety.check_raw_frame(bytes([0x46, 0x64, 0xAA, 0x01, 0xD4, 0x00, 0x00]))
    safety.set_allow_restricted(False)
