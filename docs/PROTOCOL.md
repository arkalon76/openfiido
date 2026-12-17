# Fiido "Fd" BLE protocol

Reference for the openfiido app. It merges three research reports (`research/01`, `02`,
`03`) with what we measured on the owner's **Fiido T2 (2025)** using `fiidoscan`.

The machine-readable version of this document is [`protocol/fiido.yaml`](../protocol/fiido.yaml).
The scanner and the main app read that file. When the two disagree, fix both.

Last updated: 2026-11-05.

## How sure we are

Every fact carries one of these tags.

| Tag | Meaning |
|---|---|
| **T2** | Measured on the owner's T2 with `fiidoscan` (read-only, unless a write is named). |
| **A** | [RideLinkBLE](https://github.com/ToasterForSale/RideLinkBLE): ESP32 library built from captures of the official app on a **T2 2025**. |
| **B** | [esphome-fiido-bms](https://github.com/dzikus/esphome-fiido-bms): the fullest public map. Tested on a C11 Pro and an M1 Pro 2025. |
| **C** | [fiido-open](https://github.com/thisishakeem/fiido-open): Android explorer for the C11, with real captured frames. Its parser is off by one byte, see §9. |
| **D** | [fiido-panel](https://github.com/Madrasss/fiido-panel): Web Bluetooth panel for the Fiido Air. |
| **inf** | Our inference. Not proven. |

## Areas we do not touch

The project rule is to stay inside the open part of the protocol. These areas exist, and we
write down where they are so our tools can avoid them. `fiidoscan` refuses to write to any
of them, and the main app must do the same.

| Area | Where | Why it is closed |
|---|---|---|
| Firmware update | GATT service `FE59` (Nordic Secure DFU), characteristic `8ec90003-…` Buttonless DFU (**T2**) | A write here reboots the BLE chip into its bootloader. |
| Telink OTA | `…0d1912` service, `…0d2b12` characteristic | Not present on the T2. Blocked anyway, because it shares the bike's UUID base. |
| Bike Guard (anti-theft) | `0x2B` bit 6 (**B**) | The official app sends an extra unlock step that is not public. Guessing it could lock the owner out. |
| Companion pairing | Register `0x09`, 6-byte MAC of the Fiido Mate watch (**B**) | Proximity unlock. Security-related. |
| Code string | Registers `0xD4`–`0xD9`: six ASCII digits (**T2**) | Looks like a display or unlock code (the Titan has a display password). Treat it as a secret: don't show, log to others, or write it. |
| Account binding | Fiido cloud | The app binds the bike to a Fiido account on Fiido's servers. Nothing we found shows a cloud key on BLE: the T2 answers every read with no login. |

**Restricted (legal), not closed.** The throttle enable bit (`0x2B` bit 1), the speed-limit
value (`0x3C`) and the rocket/boost flag (`0x27` bit 5) decide whether the bike is still an
EU pedelec (25 km/h assist cut-off, throttle only up to 6 km/h). The registers are
documented because the official app uses them. `fiidoscan` sends these writes only with
`--allow-restricted`. Whether to use them is the owner's legal call.

## 1. Discovery and connection

| Item | Value | Source |
|---|---|---|
| Advertised name | `Fiido_T2` | **T2** |
| Other names | `Fiido_C11Pro`, `Fiido_M1PRO`. `Fiido_S3` is the Fiido watch, not a bike. | B |
| Advertised service UUID | `c3e60203-e966-1000-8000-be99c223df6a` | **T2** |
| Manufacturer data | Company ID `0x0059` (Nordic Semiconductor) | **T2** |
| Pairing / bonding | None. Connect and talk. No PIN, no encryption. | **T2**, A, B |
| Handshake | None needed. Reads work straight after connecting. | **T2**, A |
| Centrals | One at a time. Close the official app (and keep the watch away) before connecting. | B, **T2** |

The manufacturer ID and the FE59 DFU service both point to a **Nordic nRF5x** chip. The
Telink-style UUID base `00010203-0405-0607-0809-0a0b0c0dXXXX` is copied branding, not a
Telink chip (**inf**, research 02). Fiido says the radio sits in the battery management
system (BMS), which acts as a gateway to the wired bus between display, controller and
motor (research 02).

### GATT on the T2

```
service 00010203-0405-0607-0809-0a0b0c0dffe0
  ffe2  handle 15  write-without-response, write    phone → bike
  ffe1  handle 17  notify (CCCD handle 19)          bike → phone
service 0000fe59-…                                  Nordic Secure DFU   CLOSED
  8ec90003-f315-4f60-9fb8-838830daea50  write, indicate   Buttonless DFU  CLOSED
```

Always resolve characteristics by UUID. Handles differ between models (the C11 Pro uses 0x10
and 0x12, per B).

The Fiido Air uses a different service with the same frames: service `c3e6fea0-…`, write
`c3e6fea1-…`, notify `c3e6fea2-…` (B, D). The rest of the UUID is
`-e966-1000-8000-be99c223df6a`, the same base as the T2's advertised UUID.

## 2. Frames

```
46 64 <type> <n> <addr> <data × n> <xor>
```

| Byte | Meaning |
|---|---|
| `46 64` | Header, ASCII `Fd`. |
| type | `55` = read request. `AA` = reply from the bike, or an "L0" write from the phone. `FF` = "J0" write. |
| n | Number of data bytes. In a read request, the number of bytes wanted; the request itself carries no data. |
| addr | First register. Reads and writes share one address space, and a read of n bytes returns registers `addr … addr+n-1`. |
| xor | XOR of every byte before it, header included. |

- **Big-endian** for multi-byte values. Most values are in tenths.
- **Writes get no acknowledgement.** Read the register again to confirm.
- **Shared flag bytes** (`0x27`, `0x28`, `0x2B`, `0x2C`, `0x38`) need read-modify-write:
  read the byte, change your bit, write the whole byte back.
- **The bike is silent until polled.** Nothing arrives on `ffe1` unless you send a read (**T2**).
- **Frames can be split.** At the default MTU a 44-byte reply arrives in 20-byte pieces.
  Buffer the notifications, find `46 64`, and use `n` to know where the frame ends.
- **Largest read in use** is 53 bytes (`n = 0x35`). The T2 answered every address from
  `0x00` to `0xFF` (**T2**).
- XOR is weak, so range-check values before trusting them (B: odometer ≤ 200000 km, trip
  ≤ 1000 km, speed ≤ 100 km/h, battery ≤ 100 %).
- Some registers only accept one write type. B found that `0x39` needs `FF`, and an `AA`
  write to it is silently dropped. The level count `0x25` is written with `FF`.

Example (read 38 bytes from `0x1C`): `46 64 55 26 1C 4D`, since
`46^64^55^26^1C = 4D`.

## 3. Polling

The official app polls these two blocks about every 2.5 s (A, C). This is all a dashboard
needs.

| Purpose | Request | Reply |
|---|---|---|
| Status (odometer … average speed) | `46 64 55 26 1C 4D` | 44 bytes, `46 64 AA 26 1C …` |
| Ride time | `46 64 55 0C C8 B3` | 18 bytes, `46 64 AA 0C C8 …` |

Other blocks, read once per connection (all **T2**-verified):

| Block | Request | Contents |
|---|---|---|
| Stats | `46 64 55 35 05 47` | `0x05`–`0x39` in one read |
| "Handshake" | `46 64 55 0D 0D 77` | Fixed test pattern. B sends it once; not needed |
| Meter (display) | `46 64 55 0D 60 1A` | Versions |
| Battery | `46 64 55 0D 7B 01` | Pack info |
| Motor | `46 64 55 0C 96 ED` | Wheel, temperature, power |
| Controller | `46 64 55 0C AF D4` | Versions |
| Speed limit | `46 64 55 01 3C 4A` | `0x3C` |
| Boost | `46 64 55 01 52 24` | `0x52` |
| Display | `46 64 55 02 57 22` | `0x57`–`0x58` |

## 4. Register map

"T2 value" is what the owner's T2 returned on 2026-11-05, parked, powered on, assist 1,
3-level mode. Status: **verified** means the T2 value fits the meaning; **seen** means the
T2 answered but the meaning is not proven on the T2; **unknown** means nobody has decoded it.

### 4.1 Status block `0x1C`–`0x41`

| Reg | Size | Name | Encoding | T2 value | Write | Status | Src |
|---|---|---|---|---|---|---|---|
| `0x1C` | 4 | odometer | u32, 0.1 km | `00 00 09 F6` = 255.0 km | – | verified | A, B, **T2** |
| `0x20` | 2 | trip | u16, 0.1 km | 0.0 | – | seen | A, B |
| `0x22` | 2 | speed | u16, 0.1 km/h | 0.0 | – | seen (parked) | A, B, D |
| `0x24` | 1 | battery | % in 10 % steps, like the display bars | 90 | – | verified | A–D, **T2** |
| `0x25` | 1 | level count | `0x30` = 3 levels, `0x50` = 5 levels | `0x30` | `FF` | verified | A, B, **T2** |
| `0x26` | 1 | assist level | 0–3 or 0–5 | 1 | `AA` | verified | A–D, **T2** |
| `0x27` | 1 | state | bit 7 power on · bit 6 cruise · bit 5 speed-limit flag · bit 3 headlight · bit 1 start mode · bit 0 "insensitivity" | `0xA0` = power on + limit flag | `AA`, RMW | bits 7, 5 verified | A–D, **T2** |
| `0x28` | 1 | display | bit 7 mph · bit 6 show total km | `0x00` = km/h | `AA`, RMW | seen | A, B |
| `0x2A` | 1 | status | bit 5 brake lever · bit 3 charging | `0x00` | – | unknown on T2 | B (low) |
| `0x2B` | 1 | flags | bit 6 Bike Guard (CLOSED) · bit 5 double speed · bit 1 throttle **disabled** | `0x00` | `AA`, RMW | seen | A, B |
| `0x2C` | 1 | flags | bit 7 6 km/h limit · bit 6 slow mode · bit 5 ? · bit 4 key sound **off** · bit 0 ? | `0xE1` | `AA`, RMW | seen | A, B |
| `0x2D`–`0x34` | 8 | capabilities | bits for fitted hardware. `0x2D.1` torque sensor, `0x2D.0` energy meter, `0x30.5` hall sensor in pack, `0x33.4` CAN to battery | `E5 7B 22 48 0E 7F 03 00` | – | seen | B |
| `0x38` | 1 | sound | bits 3:2 horn silent (`04` = silent) · bits 1/0 turn signals (low) | `0x00` | `AA` | seen | A, B |
| `0x39` | 1 | flags | bit 3 auto screen off · bit 1 ring | `0x00` | **`FF` only** | experimental | B |
| `0x3C` | 1 | speed limit, km/h | 6, 25 or 100 (= none). A calls it the throttle ceiling | 6 | restricted | verified | A, B, **T2** |
| `0x3D` | 1 | ? | | `0x04` | – | unknown | **T2** |
| `0x3E` | 2 | max speed | u16, 0.1 km/h | 33.0 | – | verified | A, **T2** |
| `0x40` | 2 | average speed | u16, 0.1 km/h. Falls while parked | 0.0 | – | seen | A |

The T2 combination `0x27` bit 5 set + `0x2C` bit 7 set + `0x3C = 6` reads as "EU mode,
throttle capped at 6 km/h" (**inf** from B's rules: valid states are 100 with the flag off,
or 6/25 with the flag on). Rocket/boost mode, per A, clears `0x27` bit 5.

### 4.2 Other single registers

| Reg | Size | Name | T2 value | Status | Src |
|---|---|---|---|---|---|
| `0x00`–`0x08` | 9 | pattern `00 01 02 03 04 01 02 03 04` | as shown | unknown | **T2** |
| `0x09` | 6 | companion MAC (watch) | `00…` | **CLOSED** | B |
| `0x0D` | 13 | test pattern `00 00 15 16 … 25` | same as C11 Pro | seen | B, **T2** |
| `0x50` | 1 | ? | `0x50` (80) | unknown | **T2** |
| `0x51` | 1 | ? | `0x5A` (90) | unknown | **T2** |
| `0x52` | 1 | boost level | 6 | experimental | B |
| `0x57` | 1 | display brightness | 0 | experimental (`FF` write) | B |
| `0x58` | 1 | guard time, s | 0 | experimental | B |

`0x50`/`0x51` = 80/90 could be battery or assist percentages (**inf**). Regwatch will tell.

### 4.3 Meter block `0x60` (13 bytes)

| Reg | Name | T2 value | Src |
|---|---|---|---|
| `0x60` | hardware version | 32 | B, **T2** |
| `0x61` | software version | 40 | B, **T2** |
| `0x62` | resource version | 0 | B |
| `0x63` | mode, 4-byte string | zeros | B |
| `0x67` | mode data | 48 (C11 Pro: 55) | B, **T2** |
| `0x68` | agreement (protocol) version | 18 | B, **T2** |
| `0x69` | CAN protocol version | 0 | B |

### 4.4 Battery block `0x7B` (13 bytes)

| Reg | Name | T2 value | Src |
|---|---|---|---|
| `0x7B` | hardware version | 1 | B |
| `0x7C` | software version | 1 | B |
| `0x7D` | capacity, 0.1 Ah | 11.6 Ah | B |
| `0x7F` | nominal voltage, 0.1 V | 48.0 V | B |
| `0x82` | voltage, 0.1 V | 0 | B |
| `0x84` | current, 0.1 A | 0 | B |
| `0x86` | failure list | 0 | B |
| `0x87` | manufacturer | 0 | B |

The T2 returns byte-for-byte the same block as B's C11 Pro, and its real pack is about
20.8 Ah. These are **placeholders**: don't show them as live battery data. Use `0x24` for
charge.

### 4.5 Motor block `0x96` (12 bytes)

| Reg | Name | T2 value | Src |
|---|---|---|---|
| `0x96` | motor version | 1 | B, **T2** |
| `0x97`–`0x9A` | magnetics, wire count, magnet count, reduction ×0.1 | 0 | B |
| `0x9B` | wheel diameter, u16, 0.1 inch | **22.0"** | B, **T2** |
| `0x9D` | motor temperature, i16, °C | 25 | B, **T2** |
| `0x9F` | rated power, u16, W | **750** | B, **T2** |
| `0xA1` | ? (byte 11) | `0x10` | **T2** |

The T2 has 20 × 4.0" tyres, which are about 22" overall, so 22.0 fits. 750 W matches the
spec sheet.

### 4.6 Controller block `0xAF` (12 bytes)

| Reg | Name | T2 value | Src |
|---|---|---|---|
| `0xAF` | hardware version | 1 | B |
| `0xB0` | software version | 180 | B, **T2** |
| `0xB1` / `0xB3` | upper / lower voltage limit, 0.1 V | 0 | B |
| `0xB6` | current, 0.1 A | 0 | B |
| `0xB8` | temperature, °C | 0 | B |
| `0xB9` | version | 18 | B |
| `0xBA` | manufacturer | 1 | B |

### 4.7 Energy block `0xC8` (12 bytes)

| Reg | Name | T2 value | Src |
|---|---|---|---|
| `0xC8` | crank torque, 0.1 Nm (needs a torque sensor; the T2 has none, `0x2D` bit 1 = 0) | 0 | B |
| `0xCA` | crank rpm | 0 | B |
| `0xCC` | this ride's energy, 0.1 Wh | 0 | B |
| `0xCE` | total energy, u32, 0.1 Wh | 0 | B |
| `0xD2` | seconds since power-on, u16 | counts up once per second | A, B, **T2** |

### 4.8 Above the energy block

| Reg | Size | Name | Status | Src |
|---|---|---|---|---|
| `0xD4` | 6 | ASCII digits (see "Areas we do not touch") | **CLOSED** | **T2** |
| `0xDA` | 1 + 8 | length-prefixed string: `08` then `Fiido_T2`, the BLE name | seen | **T2** |
| `0xFB`–`0xFF` | 5 | `88` filler | unknown | **T2** |

Everything else from `0x00` to `0xFF` read as zero on the T2.

## 5. Writes

All writes are `46 64 <AA|FF> 01 <reg> <value> <xor>`. Confirm each with a read.

| Action | Frame | Notes | Status |
|---|---|---|---|
| Assist 0 / 3 / 5 | `46 64 AA 01 26 00 AF` / `… 03 AC` / `… 05 AA` | Controller must be on. Display follows at once | **T2** (`02 AD`), A, B, C |
| Power on | current `0x27` with bit 7 set | Read-modify-write | A, B, C |
| Light on / off | current `0x27` with bit 3 set / cleared | Ignored while power is off. T2: `A0` → `A8` = `46 64 AA 01 27 A8 06`, light came on; `A8` → `A0` = `46 64 AA 01 27 A0 0E` | **T2**, A, B, D |
| Power off | current `0x27` with bits 7 and 3 cleared | | A |
| (C11 fixed bytes) | `46 64 AA 01 27 80 2E` / `… 88 26` / `… 00 AE` | **Don't use on a T2.** It reads `0xA0`, and these bytes clear bit 5, the speed-limit flag. **restricted** | A, B, C |
| mph / km/h | `46 64 AA 01 28 80 21` / `46 64 AA 01 28 00 A1` | RMW bit 7 | A, B |
| 5 / 3 levels | `46 64 FF 01 25 50 A9` / `46 64 FF 01 25 30 C9` | `FF` type. Persistent | A, B |
| Horn on / silent | `46 64 AA 01 38 00 B1` / `46 64 AA 01 38 04 B5` | | A, B |
| Throttle off | `46 64 AA 01 2B 02 A0` | RMW bit 1 | A, B |
| Throttle on | `46 64 AA 01 2B 00 A2` | **restricted** | A, B |
| Speed limit | (1) set `0x2C` bit 7 if it differs, (2) 50 ms later write `0x3C` and `0x27` bit 5 | **restricted** | B |

Verified on the T2 so far: assist level (up and down), headlight on and off (2026-11-05). The rest are untested on the T2. The scanner's `verify` and `regs`
commands are read-only.

## 6. Values from the bike's buttons

From the T2 manual (research 03). These are the actions to watch for in `regwatch`.

| Button | Action | Expected register |
|---|---|---|
| Power, long press 3 s | on/off | `0x27` bit 7 |
| Up, single | assist up | `0x26` |
| Up, double | headlight | `0x27` bit 3 |
| Up, triple | boost (ends on brake) | `0x27` bit 5? `0x3C`? |
| Down, double | km/h ↔ mph | `0x28` bit 7 |
| Down, long 3 s | cruise | `0x27` bit 6 |
| ∧ + ∨ 3 s | pair watch | `0x09` (closed) |
| Brake lever | motor cut | `0x2A` bit 5 |

## 7. Errors

The T2 display shows E1 communication, E2 throttle, E3 brake lever, E4 motor hall, E5
motor, E6 controller (manual). No source has decoded where the error code lives on BLE.
Candidates: battery `0x86` "failure list" and `0x2A` (**inf**).

## 8. What the official app does

Research 03 has the full feature table. In short:

- **Over BLE:** live data, units, 3/5 levels, assist level, rocket/boost, walk assist,
  throttle toggle, Bike Guard, keyless power-on.
- **In the cloud:** account login, binding the bike to the account, ride history,
  leaderboards, bike name, firmware download.
- **Firmware updates** download from the cloud and transfer over BLE (FE59). Closed.
- Walk assist has no button on the T2, and no register is known for it yet.

## 9. Known disagreements

- **fiido-open (C) reads byte 3 as the register.** It is the length. In
  `46 64 AA 26 1C …`, `26` is 38 bytes and `1C` is the address. Its frames are still good.
- **Odometer width.** A reads 16 bits at `0x1E`, which wraps at 6553.5 km. Use the 32-bit
  value at `0x1C` (B).
- **Battery block** is a placeholder on the C11 Pro, M1 Pro and T2 (§4.4).

## 10. Open questions

1. Which registers change for light, cruise, boost, brake, walk mode and charging? (Run
   `regwatch` while doing each one.)
2. Where is the error code?
3. Is there a walk-assist register?
4. What are `0x00`–`0x08`, `0x3D`, `0x50`, `0x51` and `0xA1`?
5. Does the T2 accept the documented writes, and do they persist across power cycles?
6. What does each capability bit in `0x2D`–`0x34` mean on the T2?
7. Which register carries motor current or power while riding? `0x82`/`0x84` are placeholders
   and the T2 has no torque sensor (`0x2D` = `0xE5`, bit 1 clear), so the battery and pedal
   power from source B do not work on a T2. Answer with a ride capture.

## 11. Using the scanner to extend this document

```bash
cd scanner
bin/fiido-term verify Fiido_T2          # check every documented read
bin/fiido-term regs Fiido_T2            # dump 0x00–0xFF, list undocumented bytes
bin/fiido-term regwatch Fiido_T2        # watch for changes while you use the bike
uv run fiidoscan analyze logs/<file>.jsonl
```

See [`scanner/README.md`](../scanner/README.md).

The scanner runs on a computer, so it only sees a parked bike: every regwatch on the T2 so far
(2026-11-05) changed nothing but `0xD2`/`0xD3`. To see registers under load, use the Android
app's **ride capture** (Info tab, see `android/README.md`). It reads `0x0F`–`0xD3` about once a
second while you ride and writes one line per changed byte, with the speed, assist level and
your marks alongside. Open questions it should answer: is motor current at `0xB6` (controller)
or `0x84` (battery), does `0xCC` (ride energy) count up, and does `0xCA` carry cadence on a
bike with no torque sensor.
