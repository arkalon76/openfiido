# 02 – Hardware, controller and display OEM protocols

Scope: what electronics the Fiido T2 and the current Fiido range use, where the BLE radio sits, and which OEM display or controller protocols could apply.

Each claim is tagged:
- **[SRC]**: stated by a cited source.
- **[INF]**: my inference from the sources. Not verified.
- **[UNK]**: searched for but not found.

Research date: 2026-11-05.

---

## 1. Summary

| Item | Finding | Confidence |
|---|---|---|
| Where BLE lives | **In the BMS (battery pack)**, not the display or controller. Fiido says so on its own blog, and a reverse-engineered ESPHome project shows it in practice (BLE drops out while charging; the Air "BMS" stops answering polls while the controller sleeps). | High for C11 Pro, M1 Pro 2025 and Air. **[INF]** for the T2: same app, same platform era. |
| BLE protocol | A Fiido-specific framed protocol over a vendor GATT service (`...FFE0`, notify `FFE1`, write `FFE2`). Frames start with `46 64` ("Fd"), use an XOR checksum, and work as reads and writes of a register map. The register map covers display, controller, motor and battery fields, so the BMS acts as a **gateway** to the bike's wired bus. | High (community RE, 2 bikes verified) |
| BLE chip | Not identified. The GATT base UUID `00010203-0405-0607-0809-0a0b0c0dXXXX` is the **Telink SDK** convention. The bikes also expose **Nordic Secure DFU (`0xFE59`)**, which points to a Nordic nRF5x. The evidence conflicts. | Low **[INF]** |
| Display (T2) | 2.4" colour LCD, IP67/IP68 depending on source. Buttons: Mode, Select, Power, Horn. Fiido sells it as a Fiido part ("Display for T2" and "Display for T2 2025", $61). No OEM name or model code found. | OEM **[UNK]** |
| Display family | Fiido names its own displays S2 (Fiido X), S4 (C21), S5 (Titan) and S6 (C11). S4, S5 and S6 pair with the app and the Fiido Mate watch. | **[SRC]** Fiido blog |
| Controller (T2) | Model and OEM unknown. Manual specs: 48 V, undervoltage cutoff 39±1 V, overcurrent 25±1 A. Error codes E1 to E6. | OEM **[UNK]** |
| Motor (T2) | "XD Brushless geared motor", 750 W rear hub. Torque 60 Nm (marketing) or 55 Nm (manual). "XD" is likely **Xiongda** (Changzhou), a well-known hub-motor brand, but this is **[INF]**. A 2025 listing mentions a **Mivice** torque sensor. | Medium |
| Battery (T2) | 48 V, 998.4 Wh (about 20.8 Ah), DMEGC cells per one spec listing, UL 2271. Charger 54.6 V 3 A (13S). BMS vendor unknown. | Cells **[SRC]**, BMS vendor **[UNK]** |
| FCC filings | No Fiido grantee code found. FCC open-data grantee search for "fiido" returned nothing, and fccid.io and fcc.report blocked automated access. The radio may use a pre-certified module, or Fiido may not file with the FCC at all. | **[UNK]** |

**What this means for the app:** none of the classic OEM display protocols (KingMeter, Bafang, KT/APT, Lishui "No.2") is the BLE protocol. Those run on the wired UART between display and controller. The phone talks to the **BMS gateway** using Fiido's own `46 64` framing. Section 4 covers the wired OEM protocols as background and as a fallback for wired sniffing.

---

## 2. Model-by-model hardware notes

### Fiido T2 (longtail cargo; 2024 and 2025 versions)
- Display: 2.4" colour LCD. "IP68" (Norwegian listing, finn.no) or "IP-67" (Fiido UK guide). **[SRC]**
  - Buttons: Mode, Select, Power, Horn. **[SRC]** https://uk.fiido.com/blogs/news/fiido-t2-electric-bike-comprehensive-guide
- App: "Download the Fiido application ... and connect via Bluetooth." **[SRC]** (same guide)
- The manual says switching from 3 to 5 PAS gears "requires the Fiido APP". This matches the 5-gear option in the BLE register map (section 3). **[SRC]** https://www.manualslib.com/manual/3660082/Fiido-T2.html
- Error codes: E1 communication, E2 throttle, E3 brake lever, E4 motor hall, E5 motor, E6 controller. **[SRC]** manual
- Controller protection: undervoltage 39±1 V, overcurrent 25±1 A. **[SRC]** manual
- Motor: "XD Brushless geared motor" (Fiido UK spec table), 750 W, 60 Nm, rated 400 rpm. The manual is internally inconsistent: it lists a "geared motor" but also says there is no deceleration mechanism. **[SRC]**
- Battery: 48 V, 998.4 Wh, DMEGC (one spec listing), UL 2271. Charger 54.6 V / 3 A. **[SRC]** https://newatlas.com/bicycles/fiido-t2-longtail-cargo-ebike
- Remote power-on from the Fiido Mate smartwatch (sold separately). **[SRC]** New Atlas
  - **[INF]** This matches the BMS register `0x09`, "pair watch (6-byte BLE address)", which stores the watch's address as a proximity-unlock companion.
- Spare parts: "Display for T2" and "Display for T2 2025" are listed separately. **[SRC]** https://fiido.com/collections/t2-1
  - **[INF]** The 2025 refresh probably changed the display hardware or firmware, so the BLE profile could also differ between years. Check this on the owner's bike.

### C11 / C11 Pro, C21, Titan, X
- Display codes from Fiido's blog: S2 = Fiido X (no watch support), S4 = C21, S5 = Titan, S6 = C11. **[SRC]** https://fiido.com/blogs/e-bikes/the-electric-bike-display-a-key-element
  - S4, S5 and S6 "can be paired with both the app and the smartwatch".
  - S4, S5 and S6 also support "satellite-based remote security": remote location and throttle deactivation.
  - **[INF]** "Satellite" probably means a GPS module or the phone's GPS. No separate GPS or 4G module was found in any source.
- C11 Pro BLE name: `Fiido_C11Pro`. **[SRC]** dzikus README

### M1 Pro (2025)
- BLE name: `Fiido_M1PRO`. Same FFE0 profile as the C11 Pro. **[SRC]** dzikus README

### Air
- No display. MIVICE drive and torque sensor. Fingerprint unlock. Bundled watch. **[SRC]**
  - https://github.com/mhd6271/esphome-fiido-air
  - https://www.t3.com/active/cycling/fiido-air-review
- Uses a **different GATT profile** (`C3E6FEA0-E966-1000-8000-BE99C223DF6A`) but the same `46 64` frames. **[SRC]**
  - **[INF]** The BLE stack, and maybe the BMS or BLE supplier, differs between model generations. An app should support both profiles and detect which one is present.

### D11, D2S, D3 Pro, older models
- D2S used a "G20" display and a WK3615YS 36 V 250 W controller (pedelecs.co.uk forum). Aftermarket KT and Brainpower controllers have been swapped in. **[SRC]**
  - https://www.pedelecs.co.uk/forum/threads/fiido-d2s-with-d4s-components.48354
  - **[INF]** Older Fiidos used generic Chinese displays and controllers with UART protocols (KT, "No.2" class). Newer models moved to Fiido-branded S-series displays.
- D3 Pro and Titan: Bluetooth confirmed by Fiido. **[SRC]** https://fiido.com/blogs/e-bikes/where-is-bluetooth-on-an-electric-bike

### T1
- 750 W rear geared hub, 48 V 20 Ah (Electrek). No electronics OEM found. **[UNK]**

---

## 3. Where the BLE radio is, and what it speaks

### 3.1 Fiido's own statement
Fiido's blog says that in Fiido bikes the Bluetooth module "is integrated into the Battery Management System (BMS)". **[SRC]** https://fiido.com/blogs/e-bikes/where-is-bluetooth-on-an-electric-bike

### 3.2 Community evidence (dzikus/esphome-fiido-bms)
Source: https://github.com/dzikus/esphome-fiido-bms (README and PROTOCOL.md). Verified on the C11 Pro and M1 Pro 2025. Targets the official app's protocol, package `com.fiido.meter`.

**Behaviour that shows the BLE radio is in the BMS:**
- "BMS shuts the BLE radio off completely while the charger is plugged in" (C11 Pro).
  - On the M1, charging is invisible on BLE.
- "The bike's BMS only accepts one BLE central at a time."
  - The watch and the app compete for that one slot (Air owner report).
- "The BMS only enters low-power state after the central disconnects."
- Air: "the BMS does not answer polls while the controller sleeps."
  - **[INF]** The BMS relays to the controller and display over the wired bus.

**GATT profiles:**

| Profile | Service | Notify | Write |
|---|---|---|---|
| C11 Pro / M1 Pro 2025 | `00010203-0405-0607-0809-0a0b0c0dffe0` | `...ffe1` (handle 0x12) | `...ffe2` (handle 0x10; WRITE and WRITE_NR) |
| Air | `c3e6fea0-e966-1000-8000-be99c223df6a` | `c3e6fea2-...` (handle 0x12) | `c3e6fea1-...` (handle 0x10) |

- Both profiles also expose Nordic Secure DFU, `0xFE59`.
- MTU 247.

**Frame format:**

```
poll:    46 64 55 <len> <addr> <xor>
write:   46 64 <type> <payload_len> <addr> <payload...> <xor>    type AA = "L0", FF = "J0"
notify:  46 64 AA <payload_len> <addr> <payload...> <xor>
xor = XOR of all preceding bytes
```

- Example STATS poll: `46 64 55 35 05 47`.
  - Check: 46^64^55^35^05 = 0x47.
  - Source: https://github.com/mhd6271/esphome-fiido-air
- Poll groups (addr, length):

  | Group | Addr | Length |
  |---|---|---|
  | STATS | 0x05 | 53 |
  | METER | 0x60 | 13 |
  | SPEEDLIM | 0x3C | 1 |
  | BOOST | 0x52 | 1 |
  | DISPLAY | 0x57 | 2 |
  | BATTERY | 0x7B | 13 |
  | MOTOR | 0x96 | 12 |
  | CTRL | 0xAF | 12 |
  | ENERGY | 0xC8 | 12 |

  - Handshake: addr 0x0D, sent once per connection.
- Selected registers:

  | Addr | Content |
  |---|---|
  | 0x09 | Pair watch |
  | 0x1F | Total km |
  | 0x23 | Speed |
  | 0x24 | SOC |
  | 0x25 / 0x26 | Gear count / gear |
  | 0x27 | b7 motor power, b6 cruise, b3 light |
  | 0x28 | b7 speed unit |
  | 0x2B | b1 throttle (inverted), b5 double speed, b6 bike guard |
  | 0x3C | Speed limit |
  | 0x57 | Brightness |
  | 0x80 | Battery voltage |
  | 0x9C | Wheel diameter |

  - ADDR 0x39 only latches under J0 (type FF).
  - Writes get no acknowledgement. Re-poll STATS to verify.
- **[INF]** The register groups named DISPLAY, CTRL, MOTOR and METER, and the app package name `com.fiido.meter` ("meter" is Chinese e-bike jargon for the display), suggest the BMS mirrors the display's and controller's parameter tables. Fiido's in-house display firmware may define the register map, with the BMS forwarding it.

The detailed protocol belongs to the code-research slice (01). It is repeated here only to anchor the hardware conclusions.

### 3.3 BLE chip clues
- **Telink clue [INF]:** the base UUID `00010203-0405-0607-0809-0a0b0c0dXXXX` is the byte pattern the Telink BLE SDK uses for its private services.
  - Example: `TELINK_SPP_DATA_OTA1 0x12,0x2B,0x0d,0x0c,0x0b,0x0a,0x09,0x08,0x07,0x06,0x05,0x04,0x03,0x02,0x01,0x00`, which is UUID `00010203-0405-0607-0809-0a0b0c0d2b12`. Seen in Telink-based firmware: https://raw.githubusercontent.com/atc1441/ATC_MiThermometer/master/ATC_Thermometer/app_att.c
  - Telink devices such as the LYWSD03MMC (TLSR8251) show OTA service `00010203-0405-0607-0809-0a0b0c0d1912`: https://gist.github.com/qwandor/39f97d84854e0f1fcdae00b8a130c0f3
  - Fiido's service uses the same base with an FFE0, FFE1, FFE2 suffix (the classic HM-10-style serial pipe).
- **Nordic clue [INF]:** `0xFE59` (Nordic Secure DFU) is SIG-assigned to Nordic Semiconductor and normally appears only on nRF5 SDK or nRF Connect SDK firmware. That points to an nRF52.
  - A firmware author could have copied the Telink-style base UUID onto Nordic firmware, so the Nordic clue is the stronger of the two.
  - Not confirmed. A photo of the BMS board, or the Device Information service (0x180A) if present, would settle it.
- **Air profile:** `c3e6fea0-e966-1000-8000-be99c223df6a` gave no web matches. Its vendor is **[UNK]**.

---

## 4. Candidate OEM protocols (wired UART between display and controller)

These matter only if the owner taps the display–controller wire, or if a T2 variant puts BLE in the display.

**[INF]** None of them is the Fiido BLE protocol. Their framing differs. The one partial overlap: KingMeter 618U's controller-to-display frame also starts with 0x46 and uses an XOR checksum. That is probably a coincidence. The Fiido BLE header is two bytes, `46 64`.

The main open-source reference is **EBiCS_Firmware** (FOC firmware for Lishui controllers), which implements five display protocols: https://github.com/EBiCS/EBiCS_Firmware (`Src/display_*.c`).

### 4.1 KingMeter (J-LCD / 618U and KM5S / 901U)
Source: https://raw.githubusercontent.com/EBiCS/EBiCS_Firmware/master/Src/display_kingmeter.c

**618U (J-LCD compatible):**
- Display → controller: 5 bytes. Bytes [1..3] are data. Checksum: `RxBuff[4] == RxBuff[1]^RxBuff[2]^RxBuff[3]`.
  - Assist level: `RxBuff[1] & 0x07`.
  - Headlight: `RxBuff[1] & 0x80`.
  - Push assist: `RxBuff[1] & 0x10`.
  - Speed limit: `(((RxBuff[2]&0xF8)>>3)+10)` km/h.
  - Wheel size: index `RxBuff[2]&0x07` into {16, 18, 20, 22, 24, 26, 700c, 28}.
- Controller → display: 8 bytes.
  - `46 <batt-state 0x00/0x01> <current in 1/3 A> <wheeltime_ms hi> <wheeltime_ms lo> 7A <error> <xor of bytes 1..6>`
  - The source comments `0x7A` as "WheelSize 26" / Maxspeed 25km/h".

**901U (KM5S):**
- Start code `0x3A`. Address byte: `0x1A` = controller.
- Commands: `0x52` = operation mode, `0x53` = settings mode.
- Checksum: 16-bit sum of bytes [1 .. 3+len], sent low byte then high byte. The firmware also expects the usual `0D 0A` trailer, which is not shown in the excerpt.
- 0x52 request:
  - `[4]` = assist level 0..255.
  - `[5]` bit flags: b7..6 headlight, b5 battery low, b4 push assist, b3 power assist, b2 throttle, b1 cruise, b0 overspeed.
- Controller reply: `3A 1A 52 05 <state> <current/3A> <wheeltime hi> <wheeltime lo> <error> <cksum lo> <cksum hi> ...`
- 0x53 settings fields: PAS direction, PAS tolerance, PAS ratio, slow start 1..9, speed magnets, undervoltage ×10, wheel size in mm, max speed.
- The source also contains a 64-byte `KM_901U_HANDSHAKE` table.

### 4.2 Bafang (display UART, 1200 baud)
- Source: https://raw.githubusercontent.com/EBiCS/EBiCS_Firmware/master/Inc/display_bafang.h
- More detail: https://endless-sphere.com/sphere/threads/bafang-communication-protocol-uart.74692/
- Commands: `0x11` read request, `0x16` write.
- Sub-commands:

  | Code | Meaning |
  |---|---|
  | 0x08 | Status |
  | 0x0A | Power |
  | 0x0B | Assist level |
  | 0x11 | Battery |
  | 0x1A | Light |
  | 0x1F | Wheel diameter |
  | 0x20 | Speed |
  | 0x22 | Range |
  | 0x24 | Calories |
  | 0x31 | Unknown (`GET2`) |

- Checksum: plain byte sum. In the source: `BF_Message[3]==BF_Message[0]+BF_Message[1]+BF_Message[2]`.
- Assist level codes (`BF_LEVELn`): 0, 11, 13, 21, 23, 3, 27, 28, 29, 30. Push assist = 6. Light on = 241 (0xF1).
- Example frames:
  - `16 0B 0B 2C`: set level 1 (0x16 + 0x0B + 0x0B = 0x2C).
  - `16 1A F1 21`: light on (0x16 + 0x1A + 0xF1 = 0x121, low byte 0x21).
  - These are derived from the cited constants. They are not captured traffic.
- A Lishui-sold Bluetooth dongle for Bafang UART systems reportedly contains a **standard HM-10 BLE module** (FFE0/FFE1 transparent serial). **[SRC]** endless-sphere thread above.

### 4.3 Kunteng (KT-LCD3/LCD5)
Source: https://raw.githubusercontent.com/EBiCS/EBiCS_Firmware/master/Src/display_kunteng.c

- Display → controller: 13 bytes.
  - Trailer: `[11]=0x32` or `0x37`, then `[12]=0x0E`.
  - Checksum: `[5]` = XOR over the other bytes, then XORed with a version-dependent constant (often `^10`). The firmware auto-learns the constant.
  - Fields: P1 = `[3]`, P2 = `[4]&0x07`, P5 = `[0]`, C1/C2 = `[6]`, C4 = `[8]>>5`, C5 = `[7]&0x0F`, C12, C13, C14.
- Controller → display: 12 bytes.
  - Checksum: `[6]` = XOR of bytes 1..11.
  - `[8]` = current/250 mA. `[9]` = motor temperature − 15.

### 4.4 "No.2" protocol (generic: Brainpower, Greentime, many S866/APT-style displays)
Source: https://raw.githubusercontent.com/EBiCS/EBiCS_Firmware/master/Src/display_No_2.c

- Display → controller: 20 bytes, XOR checksum in `[19]`.
  - Assist level: `[4]`, range 0–15.
  - Throttle mode: `[3]`. Headlight: `[5]` b5. Push assist: `[5]` b1. Zero start: `[5]` b6.
  - Gear ratio: `[6]`. Wheel size ×10: `[7..8]`. PAS start delay: `[9]`. Boost: `[10]`.
  - Speed max: `[12]`. Current limit: `[13]`. Vmin ×10: `[14..15]`. PAS magnets and cruise: `[18]`.
- Controller → display: 14 bytes, template `02 0E 01 00 80 00 00 2C 00 F9 00 00 FF 0A`.
  - `[3]` error. `[4]` b5 brake. `[6..7]` current ×10. `[8..9]` wheel time in ms. `[13]` XOR.
- endless-sphere says "the most generic cheap controllers like Brainpower, Greentime etc. are using the well known No.2 protocol". **[SRC]** https://endless-sphere.com/sphere/threads/reverse-engineering-uart-protocol-of-xcm-controllers.129001/

### 4.5 Generic BLE serial profiles worth probing
**[INF]** These are standard knowledge, not Fiido-specific.
- HM-10 / CC254x "transparent UART": service `0000FFE0-0000-1000-8000-00805F9B34FB`, characteristic `FFE1` (notify and write).
  - Fiido's FFE0/FFE1/FFE2 split, on the Telink-style base, looks like a variant of this.
- Nordic UART Service: `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`, RX `...0002` (write), TX `...0003` (notify). Not reported on any Fiido.

### 4.6 Not found
**[UNK]**
- No public BLE GATT documentation for KingMeter, APT, Bafang (Bafang Go/BESST), Jinghui, Shengyi or Toseven displays turned up in this research.
- No evidence links any of these OEMs to the current Fiido S-series or T2 displays.

---

## 5. Suggested hardware checks for the owner (T2)

All of these are non-invasive.

1. **Advertising and GATT.** Scan with nRF Connect.
   - Record the advertised name. **[INF]** Expect something like `Fiido_T2...`.
   - Record the services: is it `...0a0b0c0dffe0` (C11 style) or `c3e6fea0-...` (Air style)? Is `0xFE59` present? Is Device Information `0x180A` present? Its manufacturer and model strings would name the BLE vendor.
2. **Confirm the radio is in the BMS.**
   - Plug in the charger. If BLE disappears, the radio is in the BMS (C11 behaviour).
   - Pull the battery with the display on, or vice versa, and watch whether advertising stops.
3. **Test the framing.** Send `46 64 55 35 05 47` (STATS poll) to the write characteristic and look for a `46 64 AA 35 05 ...` notify. Test this read-only first.
4. **Read labels.** Photograph the display's rear label and the controller label (usually under the rear rack or in a frame box on the T2). Look for an OEM prefix:
   - KingMeter "KM", Jinghui "JH", Lishui "LSW", or a "YS"/"WK" model code like the D2S controller.
5. **Do not open the battery pack.** It is a 1 kWh lithium pack.
   - If a BMS photo is wanted, use photos of existing spare-part listings or a professional teardown.

---

## 6. Sources

**Fiido**
- Fiido blog, BLE in BMS: https://fiido.com/blogs/e-bikes/where-is-bluetooth-on-an-electric-bike
- Fiido blog, S2/S4/S5/S6 displays: https://fiido.com/blogs/e-bikes/the-electric-bike-display-a-key-element
- Fiido app guide: https://eu.fiido.com/blogs/news/fiido-app-operation-guide
- Fiido T2 UK guide (XD motor, IP67 LCD, buttons): https://uk.fiido.com/blogs/news/fiido-t2-electric-bike-comprehensive-guide
- Fiido T2 parts collection: https://fiido.com/collections/t2-1

**T2 manual and reviews**
- T2 manual (ManualsLib): https://www.manualslib.com/manual/3660082/Fiido-T2.html
- New Atlas T2 article: https://newatlas.com/bicycles/fiido-t2-longtail-cargo-ebike
- ifun.de T2 article: https://www.ifun.de/fiido-t2-e-lastenrad-275672/
- finn.no T2 listing: https://www.finn.no/449360736

**Fiido Air**
- T3 Fiido Air review: https://www.t3.com/active/cycling/fiido-air-review
- Fiido Air ESPHome fork: https://github.com/mhd6271/esphome-fiido-air

**BLE protocol and chip clues**
- dzikus/esphome-fiido-bms (README, PROTOCOL.md): https://github.com/dzikus/esphome-fiido-bms
- Telink UUID pattern (ATC_MiThermometer): https://raw.githubusercontent.com/atc1441/ATC_MiThermometer/master/ATC_Thermometer/app_att.c
- LYWSD03MMC GATT dump: https://gist.github.com/qwandor/39f97d84854e0f1fcdae00b8a130c0f3

**OEM display protocols**
- EBiCS firmware, display protocols: https://github.com/EBiCS/EBiCS_Firmware
- Bafang UART thread: https://endless-sphere.com/sphere/threads/bafang-communication-protocol-uart.74692/
- XCM / No.2 thread: https://endless-sphere.com/sphere/threads/reverse-engineering-uart-protocol-of-xcm-controllers.129001/

**Forums**
- D2S forum (G20 display, WK3615YS controller): https://www.pedelecs.co.uk/forum/threads/fiido-d2s-with-d4s-components.48354

**FCC**
- FCC open-data grantee dataset (searched; no Fiido entry): https://opendata.fcc.gov/resource/3b3k-34jp.json
