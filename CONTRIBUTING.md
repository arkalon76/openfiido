# Contributing to OpenFiido

Thanks for helping. Bug reports, register findings from your own bike and code are all welcome.

## Ground rules

- **Safety rules stay.** Pull requests must not weaken the safety floors: the closed ranges
  (0x09-0x0E, 0xD4-0xD9, 0x2B bit 6, 0x52), read-before-write, the firmware and pairing
  services, and the opt-in for restricted (not road-legal) commands. A change that touches
  `SafetyFloors`, `WireGuard`, `SafetyPolicy` or `safety.py` needs a test that shows what is
  still refused.
- **Normal builds stay road-legal.** New features that change the speed limit, the push-assist
  limit or the throttle go only into the restricted builds, never into a normal build.
- **No network.** The apps don't use the internet, and new code shouldn't add analytics,
  crash reporting or other network calls.
- **Mark what's verified.** In `protocol/fiido.yaml` and `docs/PROTOCOL.md`, say whether a
  finding was checked on a real bike, and which model and firmware.

## Building and testing

Run the tests for every part you changed, in both builds where there are two.

**Android** (JDK 17 and the Android SDK, platform 35):

```sh
cd android
./gradlew testDebugUnitTest assembleDebug
./gradlew -Popenfiido.restricted=true testDebugUnitTest
```

**macOS app** (Xcode 16 or later):

```sh
cd app
swift test
swift test -Xswiftc -DOPENFIIDO_RESTRICTED
```

**Scanner** ([uv](https://docs.astral.sh/uv/)):

```sh
cd scanner
uv run pytest
```

The protocol file is the source of truth. After editing `protocol/fiido.yaml`, run
`cd app && ./build.sh protocol` to regenerate the macOS app's `fiido.json`.

## Sharing logs and ride captures

A log or capture from your bike helps map unknown registers. Before you attach one to an
issue:

- Replace your bike's Bluetooth name if you'd rather not share it.
- The apps already hide the companion MAC and the code string. If you see six ASCII digits from
  0xD4-0xD9 anywhere, don't post them, and please report it as a bug.
- Say what you did during the capture (for example: "mark 1 = assist 3 uphill").

## Pull requests

Keep each pull request to one change, explain why, and include the tests. By contributing you
agree that your work is licensed under the GPL version 3 or later, as the rest of the project.
