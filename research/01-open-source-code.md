# 01 — Open-source code and reverse-engineering writeups (Fiido BLE)

Research date: 2026-11-05. Scope: public source code and writeups on the web that talk to
Fiido e-bikes over BLE. No APKs or binaries were downloaded or run. Everything here comes
from reading source files and READMEs on GitHub.

Confidence key:
- **High**: stated in source code that the author says was verified on a real bike, or
  confirmed by two independent projects.
- **Medium**: one source, verified on hardware other than the T2, or partly inferred.
- **Low**: owner report, synthetic test fixture, or my own inference. Marked *(inferred)*.

---

## 1. Summary for a Fiido T2 app author

1. **One protocol covers the adult Fiido line, including the T2 (2025).** Three projects
   that did not copy each other describe the same thing: an `F d` (`46 64`) framed,
   register-addressed read/write protocol with a 1-byte XOR checksum. They are RideLinkBLE
   (tested on a **T2 2025**), esphome-fiido-bms (C11 Pro, M1 Pro 2025) and fiido-open (C11).
2. **GATT (T2, C11 Pro, M1 Pro 2025):** service `00010203-0405-0607-0809-0a0b0c0dffe0`. You
   receive notifications on `...ffe1` and write to `...ffe2` (write without response). The
   Fiido Air uses a different service, `c3e6fea0-e966-1000-8000-be99c223df6a`, but sends the
   same frames.
3. **No encryption, no password, no bonding.** The libraries connect with security off.
   esphome-fiido-bms sends a single "handshake" poll (`46 64 55 0D 0D 77`) once per
   connection. RideLinkBLE sends no handshake at all and still works on the T2.
4. **The bike is silent until polled.** The official app polls `46 64 55 26 1C 4D` (38
   bytes from register 0x1C) and `46 64 55 0C C8 B3` (12 bytes from 0xC8) about every
   2.5 s. Writes are `46 64 AA 01 <reg> <value> <xor>`.
5. **Only one BLE central at a time.** The official app and your app cannot both be
   connected.
6. **Android package of the official app:** `com.fiido.meter`, per the esphome-fiido-bms
   README and the Play Store URL. The iOS app is id6451085110, "Fiido" / "Fiido Cycling",
   published by Shenzhen Fiido Technology Development Co. Ltd. The same app also pairs the
   Fiido smart watch, which advertises as "Fiido_S3".

---

## 2. Sources found

| # | Source | What it is | Models | Method | Strength |
|---|---|---|---|---|---|
| A | https://github.com/ToasterForSale/RideLinkBLE | Arduino/ESP32 (NimBLE) library, MIT, `src/RideLinkBLE.cpp` + `.h`, diagnostic console example | **Fiido T2 (2025)** only | Android BTSnoop captures of the official app, replay, comparison with the display | **Strongest for T2**. Small (7 commits) but concrete and verified on a T2 |
| B | https://github.com/dzikus/esphome-fiido-bms (`PROTOCOL.md`, `components/fiido_bms/fiido_protocol.h/.cpp`, `fiido_model.h`, `tests/test_protocol/fixtures.h`) | ESPHome external component for Home Assistant, with tests, CI and a changelog | C11 Pro, M1 Pro 2025 (tested); Air (owner report, untested) | Empirical, against the live BMS. Field names such as `statusBatteryValue`, `bicycleGear`, `openLight` and `emWheelDiameter` look like names from the official app's code *(inferred)* | **Strongest overall**: the fullest register map and the most careful notes |
| C | https://github.com/thisishakeem/fiido-open (`PROTOCOL.md`, `BleClient.kt`, `FrameDecoder.kt`), in French | Android "BLE Explorer" MVP app, Oct 2026 | C11 | "Static analysis of the APK + real HCI capture (Android bug report)" | Medium. Has real captured frames, but it reads byte 3 as the register when byte 3 is actually the length (see §8) |
| D | https://github.com/Madrasss/fiido-panel (`fiido-air-panel_final2.html`, `fiido-air-scanner8.html`), in Polish | Web Bluetooth HTML panels and a register scanner | Fiido Air | Says it was "verified on the bike 07.2026"; builds on B | Medium for the Air; useful as a Web Bluetooth example |
| E | https://github.com/beyondbeliefai/Companion-for-Fiido | Marketing site only for a closed-source third-party Android app ("Companion for Fiido": speed limits per mode, lights, live data, Rocket Mode) | not named | none published | Low. Only shows that third-party apps exist |
| F | https://github.com/solarkennedy/awesome-esphome-components | Index that lists B | — | — | index only |

Searched with nothing Fiido-BLE-specific found: GitLab, Codeberg, npm, PyPI, Gadgetbridge
(no Fiido watch support), Hackaday, Home Assistant community (only B), Reddit,
pedelecforum and endless-sphere (no protocol threads indexed), and public writeups of the
decompiled `com.fiido.meter` (none found beyond C's one-line claim). Other GitHub repos named
"fiido" (`dabadg/fiido`, `d0s1s/fiido`, `Atorcha/Fiido.Sin.Acelerador`,
`derdoktor667/Fiido_C21_Gravel`) are wired Arduino throttle/PAS hacks or wikis, with no BLE.

---

## 3. Advertising, GATT and connection

### 3.1 Advertised name
| Model | Name | Source | Confidence |
|---|---|---|---|
| C11 Pro | `Fiido_C11Pro` | B README | High |
| M1 Pro 2025 | `Fiido_M1PRO` | B README | High |
| Air | not reported. D filters Web Bluetooth with `namePrefix:'Fiido'` | B, D | Medium |
| T2 2025 | **not documented.** A connects by MAC (random address type). Probably `Fiido_T2…` *(inferred)* | A | Low |

B says other adult Fiido bikes expose "the same `Fiido_*` BLE service". The K1 / Kidz
children's line "uses a different register layout and is not covered".

### 3.2 GATT profiles
| Profile | Service | Notify (bike → phone) | Write (phone → bike) | Models | Confidence |
|---|---|---|---|---|---|
| FFE0 | `00010203-0405-0607-0809-0a0b0c0dffe0` | `00010203-0405-0607-0809-0a0b0c0dffe1` | `00010203-0405-0607-0809-0a0b0c0dffe2` | **T2 2025 (A)**, C11 Pro, M1 Pro 2025 (B), C11 (C) | **High** (3 sources) |
| FEA0 ("MIVICE" in D) | `c3e6fea0-e966-1000-8000-be99c223df6a` | `c3e6fea2-e966-1000-8000-be99c223df6a` | `c3e6fea1-e966-1000-8000-be99c223df6a` | Air | Medium (B owner report, D) |

- Write type: **write without response** (B: `ESP_GATT_WRITE_TYPE_NO_RSP`; A:
  `writeValue(..., false)`). C says `ffe2` supports both write and write-no-response.
- Notifications are enabled with the standard CCCD `0x2902` (C).
- Handles on the C11 Pro and M1 Pro 2025: notify `0x12`, write `0x10` (B). Resolve by UUID
  anyway.
- MTU: B negotiates 247. A requests an MTU exchange so that the 44-byte telemetry frame
  arrives in one notification. With the default 23-byte MTU, 44- and 59-byte frames would be
  split, so reassemble by searching for `46 64` and using the length byte. D does this.
- The Air (D) also exposes service `FE59` (Nordic Secure DFU), with the comment "never
  touch". This suggests a Nordic nRF SoC on the Air *(inferred)*. The same FEA0/FEA1/FEA2
  UUIDs appear in unrelated smartwatch code (Gadgetbridge `HamaFit6900Constants.java`, KCT
  "Fundo" watches), so FEA0 is a generic vendor UART-over-BLE service and not
  Fiido-specific *(inferred)*.
- The `00010203-0405-0607-0809-0a0b0c0d….` base looks like the Telink BLE SDK default UUID
  base, which may point to a Telink BLE chip in the FFE0 bikes' BMS/meter *(inferred, not
  verified)*.
- C mentions that the APK also contains a **CRC-16/CCITT (poly 0x1021, init 0x0514)**, used
  for DFU / firmware update and not in the normal protocol. Low–medium confidence: one
  sentence, and no code was shown.

### 3.3 Security, pairing and handshake
- **No encryption, auth, password or bonding is used by any of the open-source clients.** A
  sets `NimBLEDevice::setSecurityAuth(false,false,false)` and IO capability
  `NO_INPUT_OUTPUT`. B sends `ESP_GATT_AUTH_REQ_NONE` and "does not bond". C's README says it
  circumvents no encryption. Confidence: **High** that plain frames work on the T2, C11 and
  M1.
- **Handshake poll (B):** `46 64 55 0D 0D 77`, sent once per connection. Response captured
  from a live BMS:
  `46 64 AA 0D 0D 00 00 15 16 17 18 19 20 21 22 23 24 25 9C`. B calls the payload a
  "memory test pattern". A never sends it and still works on the T2, so it is probably
  optional *(inferred)*.
- **Only one central at a time** (B). While ESPHome is connected, the official app cannot
  connect. On the Air, the paired Fiido watch also takes the single slot (owner report).
- Fiido's own blog says "some models may prompt for a PIN code". None of the code sources
  shows a PIN, so this may refer to OS-level pairing on other models *(unverified)*.
- **Bike guard (anti-theft)** (B): bit 0x2B.6. "Its ON path is incomplete: the app performs
  an extra unlock step the component does not send." The step itself is not documented.
- **Watch / proximity-unlock pairing** (B): write J0 to register `0x09` with a 6-byte BLE MAC
  address. This is the register the app uses to pair a proximity-unlock companion.
  Experimental and unverified.

---

## 4. Frame format

High confidence: identical in A, B, C and D, and checksums were recomputed by me.

```
poll  (phone→bike):  46 64 55 <len> <addr> <xor>
write (phone→bike):  46 64 <type> <n> <addr> <data[0..n-1]> <xor>
notify(bike→phone):  46 64 AA <n> <addr> <data[0..n-1]> <xor>
```
- `46 64` = ASCII `"Fd"`, a fixed header.
- Byte 2 is the frame type: `55` = read/poll, `AA` = notify (from the bike) **or** "L0"
  write (from the phone), `FF` = "J0" write. B: some registers latch only under one write
  type. 0x39 needs `FF`, and an `AA` write to it is acknowledged but silently dropped. A and
  B both write the gear count (0x25) with `FF`.
- Byte 3 is the **payload length**. For a poll it is how many bytes you want back, and the
  bike answers with exactly that many.
- Byte 4 is the **start register address**. Reads and writes share one address space, and
  a multi-byte read returns consecutive registers.
- Last byte: **XOR of every preceding byte, header included**. There is no terminator. Total
  notify length = 5 + n + 1.
- Writes produce **no acknowledgement notify**. Confirm by polling again (B polls STATS
  again ~250 ms later in D, and immediately in B).
- Multi-byte values are **big-endian** and mostly in tenths. The one known exception is D's
  Air "EXT" field, which is little-endian.
- The XOR checksum is weak, so B range-checks values: total ≤ 200000 km, trip ≤ 1000 km,
  speed ≤ 100 km/h, SOC ≤ 100.

Verified example frames (XOR recomputed):
```
46 64 55 26 1C 4D   poll 38 B from 0x1C  (official app's main poll; A, C)
46 64 55 0C C8 B3   poll 12 B from 0xC8  (ride duration / uptime; A, C)
46 64 55 35 05 47   poll 53 B from 0x05  (B "STATS")
46 64 55 0D 0D 77   handshake (B)
46 64 55 0D 60 1A   METER  (B, C)
46 64 55 0D 7B 01   BATTERY (B, C)
46 64 55 0C AF D4   CTRL (B)
46 64 55 0C 96 ED   MOTOR (B)
46 64 55 01 3C 4A   SPEEDLIM (B, quoted in source)
46 64 55 01 52 24   BOOST    (B, quoted in source)
46 64 55 02 57 22   DISPLAY  (B, quoted in source)
46 64 55 1C 00 6B   28 B from 0x00 (C: "speed table"? meaning unknown)
46 64 55 04 53 20   4 B from 0x53  (C: "state"? meaning unknown)
46 64 55 35 FF BD   Air only: 53 B "EXT" from 0xFF (D)
```

---

## 5. Register map

The two "views" of the status registers are the same memory. B polls 53 bytes from 0x05
(covering 0x05–0x39). The official app, as captured on the T2 (A) and C11 (C), polls 38
bytes from 0x1C (covering 0x1C–0x41). `payload[i]` in A equals register `0x1C + i`. In B,
register `XX` is at STATS offset `XX − 0x05`. The two projects line up field by field, which
is strong evidence that the map is shared across models *(cross-check done by me)*.

| Reg | Width | Meaning | Encoding | Write | Sources / models | Conf. |
|---|---|---|---|---|---|---|
| 0x09 | 6 | watch / proximity companion MAC | raw | `FF` | B (experimental) | Low |
| 0x0D | 13 | handshake block | `00 00 15 16 … 25` | — | B | Medium |
| 0x1C–0x1F | 4 | **total odometer** | u32 BE, 0.1 km | — | B (C11/M1), A uses only the low 2 bytes 0x1E–0x1F (T2) | High |
| 0x20–0x21 | 2 | **trip distance** | u16 BE, 0.1 km | — | A (T2), B | High |
| 0x22–0x23 | 2 | **current speed** | u16 BE, 0.1 km/h | — | A (T2), B, D (Air) | High |
| 0x24 | 1 | **battery SOC** | percent. T2/Air values come in 10 % steps (10/30/50/70/90), matching the display bars | — | A, B, C, D | High |
| 0x25 | 1 | **gear (PAS level) count** | nibble pair: `0x30` = 3 levels, `0x50` = 5 levels (B takes max(upper, lower)) | `FF 01 25 30/50` | A (T2), B | High |
| 0x26 | 1 | **current PAS level / gear** | 0..5 (5-level) or 0..3. Air: 0/1/2 | `AA 01 26 <n>` | A, B, C, D | High |
| 0x27 | 1 | **main state flags** | bit7 controller/power on, bit6 cruise, bit5 speed-limit flag (A: "rocket" active when this bit is **clear** while powered), bit3 headlight, bit1 start mode, bit0 "insensitivity" | `AA 01 27 <v>` (read-modify-write) | A (T2), B, C, D | High for bits 7, 3, 5; Low for 6, 1, 0 |
| 0x28 | 1 | display flags | bit7 mph (1 = mph), bit6 show total km | `AA` | A (T2: `80`/`00`), B | High (bit7) |
| 0x2A | 1 | status | bit5 brake lever. bit3 "statusStateOfCharge" (charging) appears only in a synthetic fixture | read-only | B | Low |
| 0x2B | 1 | flags | bit6 bike guard, bit5 double speed, **bit1 throttle disabled (inverted)** | `AA` | A (T2: `00` = throttle on, `02` = off), B | High (bit1) |
| 0x2C | 1 | flags | bit7 PAS limit / "6 km/h throttle restriction", bit6 slow mode (on boot), **bit4 key sound off (inverted)**. T2 captured baseline `0xB0`; C11 capture `0xE0` | `AA` (RMW, shared bits!) | A, B | High |
| 0x2D–0x34 | 8 | **capability bits** (what the bike declares it supports): 0x2D.1 torque sensor, 0x2D.0 energy meter, 0x30.5 Hall sensor in pack, 0x33.4 CAN to battery | read-only | B | Medium |
| 0x38 | 1 | bits3:2 speaker/horn silent (`00` = audible; write `04` to silence). bits 0/1 left/right turn signals appear only in a synthetic fixture | `AA 01 38 00/04` | A (T2 "horn"), B | High (bits 3:2) |
| 0x39 | 1 | bit3 auto screen off, bit1 ring. Bits 7:5 must be written as 0 | **`FF` only** | B (experimental) | Low |
| 0x3C | 1 | **speed-limit value**, km/h: 6, 25 or 100 (100 = no limit) | `AA` | A (T2 "effective throttle ceiling", raw[32]), B | High |
| 0x3E–0x3F | 2 | **max speed** | u16 BE, 0.1 km/h | — | A (T2) | Medium-High |
| 0x40–0x41 | 2 | **average speed** (keeps falling while stopped because ride time keeps counting) | u16 BE, 0.1 km/h | — | A (T2) | Medium-High |
| 0x52 | 1 | PAS "boost" level | raw | `AA` | B (experimental, no effect seen) | Low |
| 0x57 | 1 | display brightness | raw | `FF` | B (experimental) | Low |
| 0x58 | 1 | guard time (s) | raw | `FF` | B (experimental, bike reverts it) | Low |
| 0x60 | 13 | **METER** (display unit): [0] HW ver, [1] SW ver, [2] resource ver, [3..6] mode (4-byte string), [7] modeData, [8] agreement ver, [9] CAN protocol ver | — | B | Medium |
| 0x7B | 13 | **BATTERY**: [0] HW, [1] SW, [2..3] capacity 0.1 Ah, [4..5] voltage 0.1 V, [7..8] "current voltage", [9..10] current 0.1 A, [11] failure list, [12] manufacturer | — | B | Medium (voltage stuck at nameplate 48.0 V and current = 0 on C11/M1) |
| 0x96 | 12 | **MOTOR**: [0] version, [1] magnetic, [2] wire count, [3] magnet steel count, [4] reduction ratio 0.1, [5..6] wheel diameter 0.1 inch, [7..8] temperature °C (signed), [9..10] rated power W | — | B | Medium |
| 0xAF | 12 | **CTRL** (motor controller): [0] HW, [1] SW, [2..3] upper V limit, [4..5] lower V limit, [7..8] current, [9] temperature, [10] version, [11] manufacturer | — | B | Medium (mostly zeros on C11/M1) |
| 0xC8 | 12 | **ENERGY**: [0..1] crank torque 0.1 Nm, [2..3] crank rpm, [4..5] this-ride energy 0.1 Wh, [6..9] total energy 0.1 Wh, **[10..11] seconds** | — | B ("startup time / uptime since power-on"), A (T2 "ride duration", polled every 2.5 s by the official app) | High for [10..11]; others zero on C11/M1 |
| 0xFF | 53 | **Air only, "EXT"**: payload[50..51] **u16 LE** wheel rotation period in ms (4000 = standstill) | — | D | Low-Medium |

### Gear labels (B)
3-level: OFF / eco / sport / turbo. 5-level: OFF / eco / normal / sport / turbo / turbo+. The
BMS keeps the gear number across a 3↔5 mode change.

---

## 6. Telemetry frame examples

### 6.1 T2 / C11 official-app status frame (44 bytes = 5 + 38 + 1)
Captured on a C11 by source C (`PROTOCOL.md`), quoted exactly:
```
46 64 AA 26 1C 00 01 26 EC 00 1A 00 00 0F 50 05 80 00 00 00 00 E0 64 7B 02 48 1E 0F 00 00 00 00 00 00 00 00 00 19 04 01 75 00 90 E4
```
My decode, using the register map above (XOR checks: computed `E4` = stored `E4`):
- 0x1C–0x1F `00 01 26 EC` → total **7550.0 km**. With A's 16-bit decode of `26 EC` this would
  read 996.4 km, so A's 16-bit odometer overflows above 6553.5 km. **Use 32-bit.**
- 0x20–0x21 `00 1A` → trip 2.6 km. 0x22–0x23 `00 00` → 0.0 km/h.
- 0x24 `0F` → SOC 15 %. 0x25 `50` → 5-level mode. 0x26 `05` → PAS 5.
- 0x27 `80` → powered, light off, bit5 clear. 0x28 `00` → km/h.
- 0x2B `00` → throttle enabled. 0x2C `E0` → bits 7, 6, 5 set (bit 5 is unknown).
- 0x2D–0x34 `64 7B 02 48 1E 0F 00 00` → capability bytes (meaning per bit only partly known).
- 0x3C `19` → speed limit 25 km/h. 0x3E–0x3F `01 75` → max 37.3 km/h. 0x40–0x41 `00 90` → avg 14.4 km/h.

### 6.2 A's decode table for the 38-byte payload on the T2 (`raw[i]` = reg 0x1C + i)
- raw[2..3] odometer (0.1 km; see the overflow note), raw[4..5] trip, raw[6..7] speed
- raw[8] battery value: A maps it to 5 bars as `(v+19)/20`, clamped to 5
- raw[9] gear count (`0x30` = 3, `0x50` = 5), raw[10] PAS mode, raw[11] state flags (reg 0x27)
- raw[12] bit7 mph, raw[15] throttle (`00` = unlocked), raw[16] reg 0x2C
- raw[28] horn (`00` = enabled), raw[32] effective throttle ceiling (6/25/100)
- raw[34..35] max speed, raw[36..37] avg speed

### 6.3 Duration / ENERGY response (T2, A)
Request `46 64 55 0C C8 B3`. The response is 18 bytes, `46 64 AA 0C C8 <12 bytes> <xor>`.
Bytes `data[15..16]` (= payload[10..11]) are a big-endian seconds counter.

### 6.4 Captured / reconstructed frames from B (C11 Pro)
```
BATTERY (live):  46 64 AA 0D 7B 01 01 00 74 01 E0 00 00 00 00 00 00 00 6B   → 11.6 Ah, 48.0 V
CTRL    (live):  46 64 AA 0C AF 01 D3 00 00 00 00 00 00 00 00 12 01 EA      → HW1 SW211 ver18 mfr1
MOTOR (recon.):  46 64 AA 0C 96 01 00 00 00 00 01 18 00 00 01 5E 00 55      → 28.0", 350 W
ENERGY(recon.):  46 64 AA 0C C8 00 00 00 00 00 00 00 00 00 00 00 39 75      → 57 s
METER (recon.):  46 64 AA 0D 60 20 28 00 00 00 00 00 37 00 00 00 00 00 DA   → HW32 SW40 modeData 55
```

---

## 7. Commands (writes)

All writes are `46 64 <AA|FF> 01 <reg> <value> <xor>`. There is no ack, so poll again to
confirm. Read-modify-write is required for shared flag registers (0x27, 0x2B, 0x2C, 0x38):
read the current byte, change only your bit, and write the whole byte back.

| Action | Frame (exact) | Source | Notes |
|---|---|---|---|
| PAS level 0 / 3 / 5 | `46 64 AA 01 26 00 AF` / `46 64 AA 01 26 03 AC` / `46 64 AA 01 26 05 AA` | A (T2), B, C | B: the controller must be on first |
| Power on | `46 64 AA 01 27 80 2E` (or the current 0x27 byte with 0x80 set) | A, B, C | C: the official app sends this as a "wake" right after connecting |
| Power on + light | `46 64 AA 01 27 88 26` | A, B, D | Light changes are rejected while power is off (B, D) |
| Power off | A writes `46 64 AA 01 27 00 AE`. C writes `46 64 AA 01 27 08 A6` (light bit left set) | A, C | B: the light bit survives an off/on cycle, so clear it when powering off |
| Units mph / km/h | `46 64 AA 01 28 80 21` / `46 64 AA 01 28 00 A1` | A (T2), B | Strictly RMW on bit 7 in B |
| 5 / 3 PAS levels | `46 64 FF 01 25 50 A9` / `46 64 FF 01 25 30 C9` | A (T2), B | **J0 (`FF`) type**. Controller must be on |
| Horn enable / disable | `46 64 AA 01 38 00 B1` / `46 64 AA 01 38 04 B5` | A (T2), B | Inverted |
| Throttle enable / disable | `46 64 AA 01 2B 00 A2` / `46 64 AA 01 2B 02 A0` | A (T2), B | Inverted. A writes the whole byte; B does RMW |
| Key sounds / slow mode / 6 km/h flag | RMW of reg 0x2C (bit4 inverted key sound, bit6 slow mode, bit7 PAS/6 km/h limit) | A, B | Shared register, so preserve the other bits |
| Speed limit (6 / 25 / none) | Two steps (B): (1) set 0x2C bit7 if it differs; (2) after 50 ms, write 0x3C = value **and** 0x27 bit5 = flag | B | Clearing 0x2C.7 makes the BMS write 0x3C = 25 by itself. Valid read-backs: 100 with flag off, or 6/25 with flag on |

**Legal note.** A and E describe a "rocket mode" (A: register 0x27 bit 5 clear while
powered, with raw[32] showing an unrestricted ceiling of 100). Together with the speed-limit
and throttle registers, this changes whether the bike is still an EU pedelec (250 W, assist
cut-off at 25 km/h). A's README warns about this and says to test only with the wheel lifted.
I have recorded where these registers are; whether to use them is a legal question for the
owner.

---

## 8. Caveats, disagreements and open questions

- **fiido-open's frame parsing is off by one.** Its `PROTOCOL.md` reads byte 3 as the
  register (for example "register 0x26 = status"). In `46 64 AA 26 1C …`, `0x26` is the
  length (38) and `0x1C` is the start address. Its "register scan" `46 64 55 <reg> 00 <xor>`
  therefore actually requests `<reg>` bytes from address 0x00. Its captured frames are still
  valid. Its finding that "0x2B values 0x40/0x00: no observable effect" fits B (bike guard is
  bit 6, and its ON path needs an extra unlock step).
- **Odometer width:** use the 32-bit value at 0x1C–0x1F (B). A's 16-bit read overflows.
- **Battery:** SOC (0x24) is the only reliable battery value on C11/M1/T2. BATTERY-block
  voltage is a constant 48.0 V and current is 0 on C11/M1 (B, issue #23). The T2 BATTERY
  block is unknown, and the T2 uses a 48 V pack *(inferred from model specs, not code)*.
- **Errors / fault codes:** no source decodes error codes. Candidates are BATTERY [11]
  "failureList" and the capability/status bytes at 0x2A–0x34 *(inferred)*.
- **T2 BLE name, handshake need, and the other poll blocks (METER, BATTERY, MOTOR, CTRL)**
  are not documented for the T2. A only uses the 0x1C and 0xC8 polls. The register map
  probably applies *(inferred from the matching 0x1C–0x41 layout)*, but this needs checking
  on the bike.
- **Air:** the BMS doesn't answer polls while the controller sleeps, and the charger
  disconnects BLE (D). The C11/M1 answer with the controller off.
- **Bits that latch but do nothing:** B warns that a write read back successfully does not
  prove the feature exists. Check the capability bytes 0x2D–0x34.
- **Auto-off:** B adds its own optional "auto shutdown" after 15 min of inactivity. That is
  the component's own behaviour, not the bike's.

---

## 9. Suggested next steps (for the capture/verification slice)

1. On the T2, scan the advertisement (name, address type, any manufacturer data) and confirm
   the FFE0 service.
2. Poll `46 64 55 35 05 47` (STATS), `46 64 55 0D 7B 01` (BATTERY) and `46 64 55 0D 60 1A`
   (METER). These polls are read-only and safe, and they test whether B's map holds on the T2.
3. Take an Android HCI snoop of the official app connecting, to see whether it sends 0x0D or
   any unlock step, especially for bike guard.

## 10. Source URLs
- RideLinkBLE: https://github.com/ToasterForSale/RideLinkBLE (files `src/RideLinkBLE.cpp`, `src/RideLinkBLE.h`, `README.md`)
- esphome-fiido-bms: https://github.com/dzikus/esphome-fiido-bms (`PROTOCOL.md`, `README.md`, `components/fiido_bms/fiido_protocol.h`, `fiido_protocol.cpp`, `fiido_model.h`, `fiido_link.cpp`, `tests/test_protocol/fixtures.h`, `test_captured.cpp`)
- fiido-open: https://github.com/thisishakeem/fiido-open (`PROTOCOL.md`, `app/src/main/java/com/fiidoopen/explorer/BleClient.kt`, `FrameDecoder.kt`)
- fiido-panel (Air): https://github.com/Madrasss/fiido-panel (`fiido-air-panel_final2.html`, `fiido-air-scanner8.html`)
- Companion for Fiido (closed source): https://github.com/beyondbeliefai/Companion-for-Fiido
- FEA0 UUID reuse elsewhere: Gadgetbridge `devices/hama/fit6900/HamaFit6900Constants.java`; https://github.com/TranTam31/make-watcher-alive `docs/01-protocol-fundo.md`
- Official app: Google Play `com.fiido.meter` (https://play.google.com/store/apps/details?id=com.fiido.meter), iOS https://apps.apple.com/app/id6451085110
- Fiido blog (PIN remark, BLE in BMS): https://fiido.com/blogs/e-bikes/where-is-bluetooth-on-an-electric-bike
