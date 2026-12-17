# OpenFiido for Android

A native Android app for the Fiido T2 that talks to the bike directly over Bluetooth LE.
It uses Kotlin and Jetpack Compose (Material 3) and has no internet permission.
It runs on Android 8.0 (API 26) and later.

## Build

The normal way to install OpenFiido is a **release APK signed with your own key**. The debug APK
is only for development over adb (see below).

```sh
cd android
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew testDebugUnitTest assembleDebug
```

This runs the tests and builds the debug APK. `local.properties` points to the Android SDK at
`~/Library/Android/sdk`.

### Release APK signed with your own key

Make a key once (keep the `.jks` file and its password safe; updates must be signed with the
same key):

```sh
keytool -genkeypair -v -keystore ~/openfiido-release.jks -alias openfiido \
  -keyalg RSA -keysize 4096 -validity 10000
```

Build, align and sign (the tools come with the JDK and the Android SDK build-tools):

```sh
./gradlew assembleRelease
BT=~/Library/Android/sdk/build-tools/35.0.0
$BT/zipalign -p -f 4 app/build/outputs/apk/release/app-release-unsigned.apk app-release-aligned.apk
$BT/apksigner sign --ks ~/openfiido-release.jks --ks-key-alias openfiido \
  --out openfiido-release.apk app-release-aligned.apk
$BT/apksigner verify --print-certs openfiido-release.apk
```

Write down the `SHA-256 digest` that the last command prints for the signer certificate. That is
your key's fingerprint.

## Sideload

Install `openfiido-release.apk`:

1. Copy it to the phone (by USB, cloud drive or e-mail).
2. **After any transfer**, check the copy before you install it. Run this on the copy that
   arrived (for a cloud drive or e-mail, download it to a computer first):

   ```sh
   $BT/apksigner verify --print-certs openfiido-release.apk
   ```

   It must say the APK verifies and print the same SHA-256 digest you wrote down. If it does not,
   delete the file and do not install it.
3. Open the file on the phone. Allow your file manager to "install unknown apps" when Android asks.

Android installs an update only if it is signed with the same key as the installed app.

### Debug APK (adb only)

The debug APK (`app/build/outputs/apk/debug/app-debug.apk`) is signed with the shared Android
debug key and is **debuggable**: anyone with adb access to the phone can attach a debugger to it,
read its private files (the stored legal values and the incomplete flag) and change its memory.
Use it only for development, installed straight from the build machine with adb (turn on USB
debugging on the phone and connect it):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Do not pass the debug APK around by cloud drive or e-mail. Android will not install the release
build over the debug build (different key): uninstall the debug build first. That also clears its
stored data; until the next switch saves new values, a return to legal uses the defaults
(0x3C = 6, 0x2C bit 7 set).

The first time the app starts, it asks for Bluetooth access. On Android 12 and later this is the
"Nearby devices" permission. On Android 11 and earlier it is the location permission, and
location services must be on, because Android does not return scan results otherwise.

## Using it

1. Turn the bike on, and close the Fiido app on every phone, because the bike accepts only one
   connection at a time.
2. Open OpenFiido. It scans automatically and shows each `Fiido_*` bike as a card with its signal
   strength. The `Fiido_S3` watch is left out.
3. Tap your bike to connect. After that, the app connects to the same bike by itself (same
   address and name), once per scan.

The **Ride** tab shows:

- speed, battery with a range estimate, assist level with − and + buttons, and a headlight toggle;
- motor and controller temperature;
- four data tiles (by default trip, odometer, average speed and ride time). Long-press a tile to
  choose what it shows: trip, odometer, average or top speed, ride time, range, battery %, motor
  or controller temperature, pedal cadence, rider power, battery power or the clock;
- a coloured banner and a vibration for battery low (20 %) and critical (10 %), motor hot
  (85 °C), controller hot (70 °C) and a connection lost while riding (the bike was moving at
  the last reading; parking and switching off stays quiet). A value must stay past its limit for
  10 s, and each warning fires once per crossing (with 2 % / 5 °C hysteresis). The phone
  vibrates at most once per warning in 5 minutes and once per 30 s overall; the banner always
  shows. Limits and an on/off switch are in Settings.

The button at the top right switches to **big numbers**: only speed, battery, range and assist
with large − and + buttons, and one warning row. The list button opens the **ride history** (also on the Connect
screen).

Values older than 5 s are dimmed. The screen stays on while the bike is connected (a switch in
Settings turns this off). The theme (follow system, dark, or high-contrast light for bright sun)
is in Settings.

**Range estimate.** The T2 reports battery voltage and current as zeros, so the range is learned
from battery % only: the app adds up the distance ridden against each whole-% drop, per assist
level and overall, while connected. A lower % counts only after it has held for 25 s, so the
battery sagging under load is not taken as use, and a drop undone by a rise of 3 % within three
minutes is taken back (the distance ridden before it is kept; if the reading comes back a
little lower, only that real drop is counted). Segments with stale data, a rising battery (charging), an odometer that
goes backwards or moves faster than the time and reported speed allow, a drop of more than 5 %
at once, or more than 2 km per % are left out; a drop with under 0.1 km or fewer than 0.15 km
per % (a held sag) is carried into the next one and learned with it (up to 10 %), and the range shown is at most 250 km. A full
battery therefore never shows more than about 200 km; riding mostly at assist 0 or 1, or
pedalling hard, can exceed 2 km per %, and such segments are not learned (that level then uses
the overall figure). It shows "Learning…" until it has about 3 km and 3 %, then "≈ N km" for the current assist
level (or the overall figure for a level not learned yet). It is marked "est." on the Ride screen
and Experimental in Settings. The totals are kept in app storage;
Settings can reset them.

**Ride log.** A ride starts when the connected bike moves and ends three minutes after it last
moved (standing still or a dropped connection; reconnecting and moving on within that time
continues the same ride), or at once when you disconnect. Rides under 0.5 km or 2 minutes of
moving are not kept. The ride in progress is saved every minute; if Android closes the app, the
ride continues when the app comes back within three minutes of the last movement, and is saved
as it was otherwise. A summary appears on whichever screen is showing when a ride ends (it is
dropped when you close it, when the next ride worth keeping starts or after 10 minutes). Each ride keeps start and end
time, distance (odometer), moving time, average and top speed, battery % at start and end, peak
motor and controller temperature and average assist level. The log is a JSON file in the app's
private storage, at most 500 rides (oldest dropped first). Each save first copies the last good
log to `rides.json.prev`. A damaged log is kept aside as `rides.json.bad-<time>` (never
overwritten; the newest three are kept) and every complete ride that can still be read from it,
from `.prev` and from the `.bad` files is loaded and saved again at once. A deleted ride is
remembered so a recovery never brings it back. Rides can be deleted one by one or all
at once ("Clear all" deletes the log and every recovery copy, and says so if a file could not be
deleted).

The **Settings** tab holds the documented settings. Each one carries a badge (verified,
documented or experimental). Every change is read back from the bike, and the line under it says
whether it took effect, was unchanged, or got no read-back.

The **Info** tab shows:

- the firmware and hardware bytes, and the battery block;
- a raw register view;
- **ride capture** (see below);
- the redacted frame log, which you can export through the share sheet. The export leaves out
  the mode-switch step lines unless you tick "Include sequence steps"; the in-app log always
  shows them.

**Ride capture.** Finds which registers carry live values such as motor current and power,
which the T2 does not report where the dashboard looks for them (see "Not trustworthy").
On the Info tab, tap **Start capture**, then ride with the app open and the screen on. While it
runs the app also reads 0x0F–0xD3 every cycle (about once a second; the closed range
0x09–0x0E is outside it and 0xD4–0xD9 is skipped), and the Ride screen shows a bar with a
**Mark** button. Tap Mark each time you change what you do, for example: 1 pedal with assist 0,
2 assist 1, 3 assist max, 4 throttle, 5 brake and coast. Stop it on the Info tab and use
**Share last** to send the file. Each change is one line (time, register, new byte, speed and
assist at that moment), after a baseline of every register; stopping adds a summary. The file
is in the app's private storage and flushed every 5 s, so it survives the app being closed
(without the summary). The newest five captures are kept.

## What is verified and what is not

Verified on a T2 (`verified-t2` in `protocol/fiido.yaml`):

- the GATT channel (service ffe0, notify ffe1, write without response ffe2) and the frame
  format and checksum;
- the status block 0x1C+0x26: speed, battery %, assist level and the 0x27 state byte;
- the assist level write and the headlight on/off write;
- motor temperature 0x9D, wheel size, motor rated power, ride time 0xD2 and the BLE name.

Documented but not tested on a T2 (from the Fiido app and other models):

- power on/off;
- 3 or 5 assist levels;
- the odometer, trip and max/average speed decodes;
- controller temperature 0xB8;
- the meaning of the firmware and hardware bytes.

Experimental (low confidence):

- mph display, key sound, horn silent/audible, throttle off, auto screen off and display
  brightness. Watch the result line after each change.

Not trustworthy:

- The T2's battery block returns placeholder values (11.6 Ah, 48.0 V, the same as the C11 Pro).
  V and A appear on the dashboard only when the voltage is between 20 V and 80 V, so battery
  power shows "--" on a T2.
- Pedal power uses crank torque 0xC8, but the T2's capability byte 0x2D (0xE5) has the
  torque-sensor bit clear: it has a cadence sensor only, so rider power cannot be measured
  this way. A ride capture is the way to find what the T2 does report.

Not tested on real hardware:

- Most of the app has been checked only with JVM unit tests against a fake bike. It has been
  tried on one real T2; the speed-limit switch has not.

## Safety floors (hard-coded)

- Nothing ever reads or writes 0x09–0x0E (companion MAC) or 0xD4–0xD9 (code). Those bytes, and
  the checksum of any frame that contains them, are masked in the UI and in the log.
- 0x2B bit 6 is never changed, and 0x52 is never written.
- Only `46 64` frames are sent, and only the write types `AA` and `FF`.
- Every write is: a fresh read, then the change, then the write, then a read back.
- The normal UI refuses every restricted (legal) change. A normal build cannot make one at all:
  without the restricted build no grant can be issued (`StandardBuildTest` checks this).
- Power off works only when the bike reads 0 km/h.
- Protocol timing uses a monotonic clock, so changing the phone's clock never stalls the link.
- The bike's address is not written to the log.

## Restricted build (speed-limit switch)

> **Warning.** Lifting the speed limit makes the bike a motor vehicle in the EU and many other
> places. Riding it on public roads then needs registration, insurance and a licence, and your
> insurance may not cover a crash. You are responsible for how you use this. It has not been
> tested on a real T2.

Normal builds don't contain the switch. To include it, build with the Gradle property:

```sh
./gradlew -Popenfiido.restricted=true testDebugUnitTest assembleDebug
```

The version name then ends in `-restricted`. Run the tests both ways: plain `./gradlew
testDebugUnitTest` checks that the normal build has no switch, and the restricted run also
tests the switch itself (`src/testRestricted`).

In that build, tapping the big speed number 7 times within 3 s, while connected and stopped,
toggles between legal and unrestricted: two short buzzes mean unrestricted, one long buzz means
legal, three fast buzzes mean it failed (also while moving), and a tiny dot after "km/h" shows it
is unrestricted. A switch cut off by a dropped link is finished (back to legal) on the next
connect, but only once the bike reads 0 km/h.

Every build shows the dot if the bike reads as not legal, whatever changed it.
