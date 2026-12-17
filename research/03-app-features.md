# 03 — The official Fiido app and its feature set

Research slice: what the official Fiido app does for the **Fiido T2** (longtail cargo) and closely related models.
This sets what our own BLE app must be able to carry. Sources are public web pages only (store listings,
Fiido pages, the official T2 manual PDF read as text, reviews). No APK or binary was downloaded or run.

Research date: 2026-11-05.

**Legend**
- **[FACT]**: stated in a cited source.
- **[USER]**: user report (review or forum). One person's report, not checked.
- **[INF]**: our inference. Not confirmed. Must be checked on the bike with a BLE sniffer.
- **Transport**: **BLE** means phone to bike over Bluetooth. **CLOUD** means the app talks to Fiido servers.
  **LOCAL** means bike buttons only, no app.

---

## 1. App identity

| Item | Value | Source |
|---|---|---|
| Name | "Fiido" (Fiido's site calls it "Fiido Cycling" / "Fiido App") | Play, App Store, fiido.com/pages/app-download |
| Android package | `com.fiido.meter` | Play Store URL `play.google.com/store/apps/details?id=com.fiido.meter`; APKPure |
| Android developer | "Fiido IT" (FIIDO Technology Co., Limited, Hong Kong; service@fiido.com, +852 5621 6918) | Play |
| Android version (latest) | 1.8.0, updated **2026-09-30**; earlier 1.7.9 (2026-09-11) and 1.7.8 (2026-08-30). Needs Android 10+. Oldest seen: 1.2.1 (2023-02-12) | Play, APKPure |
| Android installs and rating | 100K+ installs. Rating 4.3 (US), 3.2 (GB), 2.8 (DE), about 290 reviews. Category Sports | Play |
| Android Data safety | "May collect Personal info". "No data shared with third parties". Encrypted in transit. Deletion on request | Play |
| Android support email | A developer's personal address, given in store replies (left out here) | Play |
| iOS app id | `id6451085110`, seller FIIDO TECHNOLOGY CO., LIMITED, developer "Shenzhen Fiido Technology Development Co.Ltd" | App Store |
| iOS version (latest) | 1.7.8 (Oct 11, 2026). History from 1.5.4 (2025-06-10) to 1.7.8, about 25 releases in 16 months | App Store |
| iOS requirements | iOS 15.6+, 135.4 MB, category Health & Fitness, rating 2.8 (8 ratings) | App Store |
| iOS privacy label | "Data Not Collected" (developer's own claim). Listing also says "This app may use your location even when it isn't open" (background location) | App Store |
| Languages (iOS) | EN, FR, DE, IT, PL, zh-Hans, ES, UK | App Store |

**Changelogs carry no information.** Every iOS release note is "Fix known issues and optimize the experience. / 修复已知问题，优化体验". Android 1.8.0 says "1.Fix some bugs. 2.Optimize user experience." The release history can't tell us when protocol features were added.

**One app, three jobs** (store description, both stores):
1. Companion for the Fiido smart watch "Fiido_S3" (also S7 per a review): steps, sleep, heart rate, notification push.
2. "The control application for Fiido electric bicycles has a Bluetooth connection. You can issue commands to control the bike and also preview the cycling status in real-time."
3. A social module (feed, posts, distance leaderboards).

**Unrelated apps with similar names (don't confuse):** "Fiido Smart Lock / 飞道智锁" (`id1483000942`, APKPure `smartLock.com`) is a door-lock app. The FiiO "Control" app belongs to an audio company. "Fido" is a Canadian carrier.

**Supported models.** No official compatibility list was found. Evidence:
- The T2 manual says 5 PAS levels need the "Fiido APP" **[FACT]**.
- The T2 support page says to "register your e-bike on Fiido APP" **[FACT]**.
- Notebookcheck (2023) says the Titan and C21/C22 Pro were the first bikes "compatible with the new Fiido app" **[FACT]**.
- The Mate watch page lists C11, C11 PRO, C21, AIR, T2, TITAN, L3 and NOMADS **[FACT]**.
- Reviews also mention the D3 Pro **[USER]** and the D11 (in an image caption) **[FACT]**.
- **[INF]** The "new" app generation (2023+) covers the C11/C21/C22/T2/Titan/Air/Nomads family, and these probably share a display and controller protocol. The T2 and C11 manuals have identical "Function DESC" pages, so the display is the same or very close.

---

## 2. Pairing and connection flow

### What the sources say
1. **A Fiido account is required.** Fiido's guide says to install the app, then "Sign up with email address and password", verify by email link, and log in **[FACT]**. Google and Facebook login also exist **[USER, EyeCycled; Play review]**.
   - The login screen comes back after a period of not using the app. Credentials aren't remembered. One reviewer reset his password three times **[USER, EyeCycled C21 Pro]**.
   - Registration needs the Fiido servers to be reachable. A user in the Philippines could only register over a VPN. Fiido called it a "network issue" for that region **[USER + vendor reply, Play, 2026-10-01]**.
2. **The bike is "bound" to the account.** The app calls this binding and unbinding. One user had to "unbind the bike and start from scratch" to get BLE working again and says this "happens alot" in owner groups **[USER, Play, 2026-05-18]**. The T2 FAQ ties app registration to support and owner perks **[FACT]**.
3. **The app handles BLE itself, not the OS.** Pairing in Android's Bluetooth settings did *not* let the app connect. The connection must be started from inside the app **[USER, EyeCycled]**.
   - A "Device" tab lists bikes connected before **[USER]**.
   - The flow is "select your bike model in the app, then confirm the connection" **[FACT, Fiido guide]**.
4. **The bike shows the link on its display.** The "APP connection Indicator" lights up: "When the bike connects with the phone successfully, the Bluetooth icon will be shown" **[FACT, T2 manual p.5]**.
5. **The bike may need a button press before it can be found.** One iPhone 15 Pro user turned on "Fiido Bluetooth" by pressing "M and up/down together" (still no connection) **[USER, App Store 2024]**. Note that the manual documents **∧+V held 3 s** as *watch* pairing mode. **[INF]** The display may advertise or open pairing only after this combo, or the user may have mixed up watch pairing with app pairing. Check on the T2.
6. **PIN or code.** A generic Fiido SEO blog says "some models may ask for a PIN", found in the manual, the app or a sticker **[FACT but low quality, generic text]**. No T2 source mentions a PIN, QR code or serial entry. The T2 manual only gives the "serial number location: under the frame" **[FACT]**.
   - **[INF]** The serial may be what is bound to the account, read either over BLE or from a sticker.
7. **Generic troubleshooting** (Fiido blog): battery installed and charged, phone Bluetooth on, location permission granted, bike "not already connected to another device" (so **[INF]** one central at a time), restart both, update the app **[FACT]**.
8. **Internet at pairing.** The Fiido blog says "keep internet access on, since the app may need to fetch settings" during pairing, and that firmware updates need data **[FACT, generic blog]**.

### Cloud involvement in pairing (protected parts; document only, don't bypass)
- Account login, bike binding and unbinding, and social and leaderboard features are **CLOUD** **[FACT/USER]**.
- **[INF]** Binding to an account plus "fetch settings" at pairing plus mandatory login fits a common Chinese e-mobility pattern. In that pattern the server issues a per-bike secret or session key (or allowed-feature flags) that the app then uses on BLE to authenticate or unlock. **None of the app-facing sources in this slice (store pages, Fiido pages, reviews) confirms or describes such a key or token exchange.** Open-source BLE work exists, including a T2 (2025) library built from the official app's captures. See 01-open-source-code.md, which reports a fixed "handshake" poll, not an account-derived one. We found no public documentation of the Fiido *cloud* API.
- If sniffing shows a challenge-response or encrypted payloads tied to the account, treat it as a protected part. Only the owner's own legitimately obtained credentials for their own bike may be used. Document that the mechanism exists, and don't extract or circumvent vendor secrets.
- The Fiido BLE module is said to be "built into the BMS" **[FACT but generic SEO blog, doubtful]**. **[INF]** On the T2 the BLE radio is more likely in the colour display (the display shows the BT icon and handles watch pairing). The research-hardware slice should confirm.

---

## 3. Feature catalogue (T2 and close models)

| # | Feature | Where it shows up | Transport | Evidence / notes |
|---|---|---|---|---|
| 1 | **Live ride data**: speed, battery %, distance/trip, ODO, range estimate, boost state | App dashboard ("speedometer", "battery level and estimated range") | **BLE** | **[FACT]** guide. Values seen: real-time speed, total distance, battery status/level/charge status. "Cyclist/Bike" view works **only while connected** **[USER]**, so it is BLE |
| 2 | **Configurable data tiles** ("Meter Setting") | App | Local to app | Drag items into display squares **[USER, EyeCycled]** |
| 3 | **Data refresh rate** | App setting | **[INF]** app-side poll interval or BLE notify rate | "Configure how often the display refreshes" **[FACT, guide]** |
| 4 | **Units km/mph** | App, and on the bike (double-click PAS-down) | **BLE** (write to display) + LOCAL | **[FACT]** app page "switch between mile and km". Manual: "Double-click to switch kmh/mph display". One user's app "was in kph and wouldnt allow me to change" **[USER]** |
| 5 | **Max PAS levels 3 or 5** | App only (factory default 3) | **BLE** | **[FACT]** T2 manual: "factory settings in 3 power-assisted gear… to set it in 5… download Fiido APP". This is a persistent config write |
| 6 | **Current assist level** (0–3 / 0–5) | Bike buttons; app ("switch between electric power modes") | LOCAL + **BLE** (read; **[INF]** probably write) | **[FACT]** guide: "Switch between electric power modes… adjust the motor power level". A C11 review says the app can adjust power output *per* PAS level **[USER, low reliability, see §6]** |
| 7 | **Speed limit unlock ("rocket" / boost)** 25 km/h → about 40 km/h (25 mph) | Bike: long-press "M" until the rocket icon shows (T2 FAQ/review), or press the headlight/gear button **three times** (manual "Boost"). Also app and watch | LOCAL + **BLE** | **[FACT]** T2 FAQ: "Long press the 'M' button… until the 'rocket' icon appears", or "unlock the speed directly through the app or smartwatch". Manual: boost icon shows after 3 presses and **turns off when brakes are applied**. BikeRide: unlocked "24.8 mph" claimed, 28–29 mph measured. Default limit 25 km/h / 15.5 mph (EU). **[INF]** Rocket and boost are the same state. The protocol needs a read and a write for it |
| 8 | **Walk assist** | App toggle ("Turn on Walk-Assist") | **BLE** | **[FACT]** fiido.com/pages/app-download. The T2 manual has no button for it, so it may be app-only enable |
| 9 | **Throttle enable/disable** | App (D3 Pro, removed in an update in 2025) | **BLE** | **[USER]** Play 2025-10-15: "I was able to turn my throttle on and off… through the app… after the new update, that feature seems to have completely disappeared". Fiido replied that the D3 Pro shows "throttle-related functions" normally. **[INF]** A throttle-enable flag probably exists in the protocol for some models |
| 10 | **Headlight on/off** | Bike: double-click headlight/gear button | LOCAL. **[INF]** maybe BLE | Manual **[FACT]**. No source says the app toggles lights. Check whether light state appears in BLE telemetry |
| 11 | **Cruise control** | Bike: hold throttle steady about 8 s, or long-press PAS-down 3 s (speed flashes) | LOCAL. **[INF]** state in telemetry | T2 manual **[FACT]**. Brake or throttle change cancels it |
| 12 | **Lock / "Bike Guard"** (stop power-on) | App | **BLE** (**[INF]**: maybe cloud-authorized) | **[FACT]** app page: "Lock your dashboard through the app, so others can't power on the bike". Titan manual: app "unlock button", a long beep means success. A C11 review describes a "remote lock" that disables assist when parked **[USER]** |
| 13 | **Keyless unlock / power-on from app** | App ("Tap to unlock") | **BLE** | **[FACT]** app page "Keyless Unlock… Tap to unlock". Titan manual: unlock via app or **password**, two beeps mean wrong password **[FACT, manualslib summary]**. A Play review says there are "far too many steps between opening the app and unlocking your bike" and that a back press opened "a second version of the app" so it couldn't connect **[USER, 2023-11]** |
| 14 | **Display password** | Titan, Fiido X | LOCAL (+ app?) | **[FACT]** for Titan and X. **No T2 source mentions a display password.** **[INF]** May exist in shared firmware |
| 15 | **Proximity start / auto-off** | **Watch only** (Fiido Mate), not the phone | BLE (watch to bike) | **[FACT]** Mate page: bike "starts automatically when your Fiido Mate is nearby and shuts off on its own when you walk away". EyeCycled: the phone app can't do proximity start. Fiido T1 page: doing it in the app "can easily result in bugs… we have not implemented this feature for the app". **[INF]** The bike can accept power on/off commands from an authenticated central, so our app could do proximity start in principle |
| 16 | **Watch link** (Fiido Mate cycling watch) | Bike: hold ∧ + V for 3 s, BT icon blinks then stays solid | BLE (bike to watch, separate from phone link) | T2 manual **[FACT]**. Watch can start the bike, change PAS, unlock speed, show HR/SpO2 **[FACT, T2 FAQ via search summary]** |
| 17 | **Ride history / trips** (date, distance, duration, avg speed, totals, trends; yearly goal) | App | **[INF]** Recorded by the app from live BLE data, then synced to **CLOUD** for leaderboards | **[FACT]** guide and app page "Mileage Record", "Detailed Ride Data". Discover tab ranks users by distance (day/week/month/all) **[USER]**, so ride totals are uploaded |
| 18 | **Bike name** | App | Probably **CLOUD** (account metadata). **[INF]** possibly BLE name write | EyeCycled: you can rename the bike **[USER]** |
| 19 | **Firmware update (OTA)** | App | **CLOUD** download + **BLE** transfer | Fiido blog: app can "update the bike's firmware", needs data **[FACT, generic]**. C11 review: controller firmware update via app in under 5 min, and a later update in about 10 min with the bike on and stationary **[USER, low reliability]**. **[INF]** The controller and/or display are OTA-able through the display's BLE link. Our app must **never** trigger OTA by accident: check which opcodes belong to OTA and block them |
| 20 | **Health and diagnostics alerts** | App ("operational status and maintenance needs") | **BLE** (error code read) | **[FACT, guide]**. **[INF]** The E1–E6 codes are in telemetry |
| 21 | **Location / find bike** | App logs the phone's location (background location permission) so you can find where you parked | Phone GPS, **not** bike GPS | **[FACT]** iOS "may use your location even when it isn't open". Mate/blog: app logs location to find the bike later. **The T2 has no GPS or 4G module in any source** **[FACT by absence]** |
| 22 | **Alarm / anti-theft siren** | Not documented for the T2 | n/a | Only generic blog text. The horn is a physical display button. **[INF]** Probably absent |
| 23 | **NFC card unlock** | **Not on the T2** in any source | n/a | Fiido Air uses fingerprint. No NFC found for Fiido e-bikes |
| 24 | **Auto power-off timer** | Not documented | **[INF]** display firmware has a fixed idle timeout | Not in the T2 manual |
| 25 | **Wheel size / speed calibration** | Not exposed in the app per any source | **[INF]** display "background parameters" | T2 manual: "Please do not change the instrument background parameters settings at will". So a hidden settings menu exists on the display. The access combo isn't public for the T2 |
| 26 | **Region / legal speed profile** | App or vendor | **[INF]** | Default limit 25 km/h (EU/UK). Unlock to about 40 km/h via rocket. US T2 FAQ cites 40 km/h top speed. **[INF]** The limit may be set per region by firmware or by the cloud account region |
| 27 | **Social feed, posts, leaderboards, profile** | App | **CLOUD** only | Store description, EyeCycled |
| 28 | **Developer mode** (motor temperature, battery cycles, efficiency, torque) | App settings | BLE | **[USER, very low reliability]**. Only in a TecnoAndroid C11 "review" that also claims Strava, Apple Health and Apple Watch sync, which no other source supports. Treat as unverified, possibly AI-generated |

### On-bike controls (T2 manual "1.4 Function DESC") — LOCAL
- **Power button:** click to cycle data shown on the display. Long-press for more than 3 s to turn power on or off.
- **Headlight/gear (PAS up) button:** single click = PAS up. Double click = headlight on/off. Triple press = **Boost** (exits on brake).
- **PAS down button:** single click = PAS down. Double click = km/h ↔ mph. Long-press 3 s (speed flashes) = cruise on/off.
- **∧ + V held 3 s:** pair the Fiido Mate watch.
- **Electric mode button:** "throttle", proportional ("the stronger the press, the faster").
- **PAS 0:** pressing past PAS 3/5 goes to PAS 0, motor off.
- **Display icons:** speed, battery status, PAS level, APP connection (BT), watch connection, cruise, boost/rocket, derailleur gear (7-speed shown on display: **[INF]** a gear sensor exists).
- **Power cut-off brakes:** throttle doesn't work while braking.

### T2 specs useful for protocol value ranges [FACT, T2 manual]
- 48 V battery, 998.4 Wh. Undervoltage cut-off **39 ± 1 V**. Overcurrent **25 ± 1 A**.
- Brushless geared hub motor, 55 N·m, rated 450 rpm (Fiido marketing says 60 N·m, 750 W).
- 20×4.0" tyres.
- Charger 54.6 V / 3 A.
- PAS 3/5. Max speed 25 km/h (EU spec). Riding modes: electric, PAS, pedal.
- **[INF]** Expect voltage in the 39–54.6 V range in telemetry, current up to about 25 A, and the wheel circumference for 20" × 4.0 tyres (about 1.6 m).

---

## 4. Error codes (T2 display)

From the official T2 manual (section 4.1), identical in the C11 manual **[FACT]**:

| Code | Manual meaning | Fiido T2 support page fix hints [FACT] |
|---|---|---|
| **E1** | Communication issues | Check cables. Unplug the "booster" connector to test. (Fiido X: also the PIN pad.) Otherwise replace the display or controller |
| **E2** | Throttle issues | Reseat the throttle connector, test with the rear wheel lifted, replace the throttle or controller |
| **E3** | Brake lever issues | Lever must return fully. Reseat the connector or replace the brake sensor |
| **E4** | Motor hall issues | Check the motor cable. Replace the motor |
| **E5** | Motor issues (support page says "display/controller") | Replace the display first. If E1 follows, replace the controller |
| **E6** | Controller issues | Check for shorts (main line, lamp, phase wires). Controller must match the bike |
| (no code given) | Overheating protection | The manual lists it without a code. **[INF]** Probably E7 or a symbol |

Other Fiido families use different code formats (for example the M21 uses E001–E005 for the same categories, per Endless-Sphere). **[INF]** BLE telemetry probably carries a raw error byte (1–6, perhaps a bitmask) that the app turns into these strings.

---

## 5. User pain points and bugs (BLE and app)

| Date | Platform | Report | Source |
|---|---|---|---|
| 2026-10-01 | Android | Can't register or log in (email, Gmail, Facebook) from the Philippines. Worked over a VPN. Fiido: "network issue", will "optimize the network for that region" | Play |
| 2026-05-18 | Android | App suddenly couldn't find the bike over BLE. Stuck in km/h. Display went off. Only fix was **unbind + rebind**; "happens alot" in owner groups. Fiido: "quite rare", send a screen recording | Play |
| 2025-10-15 | Android | Throttle on/off toggle vanished after an app update (D3). User left with throttle disabled | Play |
| 2025-09-06 | iOS | "Bricked the bike for a bit… The fix was to uninstall the app" | App Store |
| 2024-06-10 | iOS | iPhone 15 Pro: BT on, bike BT on (M + ∧∨), "No connection!" | App Store |
| 2023-11-19 | Android | Too many steps to unlock. After an update, pressing back opens a second app instance that can't connect. 13 people found it helpful. Fiido replied in Chinese only | Play |
| 2023-06 | Android | OS-level pairing doesn't work, the app must connect itself. Credentials forgotten, password reset 3 times. Clunky UI overlapping nav bar. Can't change settings beyond name and units on the C21 Pro | EyeCycled |
| (search summary) | Android | "Extremely temperamental. Have to force stop and restart app multiple times before it connects" | Play (via search result) |
| — | Watch | Proximity power-on can't be turned off, so the bike stays on at home and drains the battery | Fiido EU Mate page review (via search) |

**What these reports mean for our design [INF]:**
- Bad state on the bike side (the "bricked" display, stuck units) seems to come from app commands. Our app must only send writes it understands, and must read back after each write.
- The unbind/rebind fix suggests a binding or key stored on the bike that can fall out of sync with the cloud record. Expect an auth or handshake step on BLE.
- Single-central behaviour: the official app or the watch may hold the link. Our app should handle "bike already connected" gracefully.
- Users would value: offline use with no account, fast unlock, a proximity unlock they can switch off, a throttle toggle, persistent units.

---

## 6. Source quality notes
- **Strong:** the T2 manual PDF from Fiido's CDN (`cdn.shopify.com/s/files/1/0511/3308/7940/files/T2_-S6.pdf`, read as text); store listings (Play and App Store pages fetched directly); fiido.com/pages/app-download; fiido.com/pages/t2-support.
- **Medium:** Fiido blog "app operation guide" (marketing tone, mixes models D11/C21); EyeCycled C21 Pro review (hands-on); Palmsolo T2 review; BikeRide T2 (via search summary only, page returned 403).
- **Weak:** Fiido "where is Bluetooth" blog (generic SEO, "BMS" claim doubtful); TecnoAndroid C11 review (claims no other source supports, possibly AI-written).
- **Not reachable:** support.fiido.com (TLS handshake failure from our client); Reddit (blocked to our tools); Fiido Shopify product pages (HTTP 429 rate limit), so the full T2 product-page FAQ text was seen only through search-engine summaries; manualslib and manuals.plus (bot protection, only summaries); YouTube (no relevant results surfaced).

## 7. Open questions for the BLE capture phase
1. BLE advertising name and service/characteristic UUIDs of the T2. Is the radio in the display, the controller or the BMS?
2. Is there an auth handshake after connect? Is it derived from account binding (cloud-issued) or fixed? **Document only; don't bypass.**
3. Does the bike accept telemetry reads *before* auth? (This decides whether a read-only open app is possible without the account.)
4. Opcodes for: PAS max (3/5), current PAS, units, walk assist, rocket/speed unlock, lock/unlock (Bike Guard), throttle enable, lights (if any).
5. Telemetry fields: speed, voltage, current, battery %, trip, ODO, range, error code, light/cruise/boost flags, gear.
6. OTA opcodes, to identify and block.
7. What M + ∧/∨ (or ∧ + V) does to the phone-side BLE advertising.
8. Does the T2 have a hidden display menu (wheel size, speed limit), and is it reachable over BLE?

## Sources
- Google Play: https://play.google.com/store/apps/details?id=com.fiido.meter
- App Store: https://apps.apple.com/us/app/fiido/id6451085110
- APKPure listing (metadata only): https://apkpure.com/fiido/com.fiido.meter
- Fiido app page: https://fiido.com/pages/app-download
- Fiido app operation guide: https://fiido.com/blogs/e-bikes/fiido-app-operation-guide
- Fiido T2 support / FAQ: https://fiido.com/pages/t2-support
- T2 manual PDF: https://cdn.shopify.com/s/files/1/0511/3308/7940/files/T2_-S6.pdf
- T2 manual (manualslib): https://www.manualslib.com/manual/3660082/Fiido-T2.html
- C11 manual (eBay docs copy): https://docs.ebay.com/document/0c5a4efe-a9d8-477d-bdbe-965b04437649
- Titan manual (manualslib): https://www.manualslib.com/manual/3719912/Fiido-Titan.html
- Fiido Bluetooth blog: https://fiido.com/blogs/e-bikes/where-is-bluetooth-on-an-electric-bike
- T2 comprehensive guide: https://fiido.com/blogs/e-bikes/fiido-t2-electric-bike-comprehensive-guide
- Mate watch: https://uk.fiido.com/products/fiido-mate-cycling-watch
- Palmsolo T2 review: https://palmsolo.substack.com/p/fiido-t2-longtail-cargo-ebike-review
- BikeRide T2 review: https://www.bikeride.com/fiido-t2/
- EyeCycled C21 Pro review: https://eyecycled.com/2023/06/03/the-fiido-c21-pro-e-gravel-bike/
- TecnoAndroid C11 review: https://www.tecnoandroid.it/news/fiido-c11-1390673/
- Notebookcheck (C21/C22 Pro, watch): https://www.notebookcheck.net/Fiido-C21-Pro-and-C22-Pro-launch-with-gravel-tires-remote-unlocking-and-centrally-mounted-displays.703854.0.html
- Notebookcheck (T2 launch, DE): https://www.notebookcheck.com/Fiido-T2-Starkes-Longtail-startet-mit-Rabatt-und-Geschenken.825257.0.html
- Endless-Sphere M21 E4: https://endless-sphere.com/sphere/threads/my-fiido-m21-thrown-up-error-code-e4.115794
