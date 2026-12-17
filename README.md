# OpenFiido

Open-source tools that talk to the **Fiido T2** e-bike over Bluetooth LE, with no account,
no cloud and no internet permission.

| Folder | What it is |
|---|---|
| [`android/`](android/README.md) | Android app (Kotlin, Jetpack Compose): ride dashboard, assist and light controls, range estimate, ride log, warnings, ride capture |
| [`app/`](app/ARCHITECTURE.md) | macOS app (Swift, SwiftUI): register browser, console and protocol research tool |
| [`scanner/`](scanner/README.md) | `fiidoscan`, a Python command-line tool to scan, monitor and verify the protocol |
| [`protocol/fiido.yaml`](protocol/fiido.yaml) | The protocol as data: registers, commands and safety tags. The apps are built from it |
| [`docs/PROTOCOL.md`](docs/PROTOCOL.md) | The protocol written out, with what is verified and what is still open |
| [`research/`](research/) | Notes on public sources, the hardware and the official app |

> **Status: experimental.** The Android app has been tested only against a simulated bike and
> on one owner's T2. Expect wrong readings. Other Fiido models may use the same protocol but
> have not been tested.

OpenFiido is not made by, affiliated with or endorsed by Fiido. "Fiido" is a trademark of its
owner and is used here only to say which bikes these tools work with.

## Safety

These tools write to your bike's controller. Every write is checked first, but you use them at
your own risk. The license (below) comes with **no warranty**.

What every build does:

- **Reads before it writes.** Every write is a fresh read, the change, the write and a read back.
- **Never touches closed areas.** No firmware-update or pairing services, no factory reset, no
  writes to the companion MAC (0x09-0x0E), the code string (0xD4-0xD9), Bike Guard (0x2B bit 6)
  or 0x52. The code string is never read or logged.
- **Keeps the bike road-legal.** A normal build can't change the speed limit, the 6 km/h push
  assist limit or the throttle in the illegal direction. In the Android app this is enforced in
  two independent places, and tests check that the switch isn't in the build at all.
- **Asks first, and waits until you stop.** Power off works only at 0 km/h.

Known limits: the T2's Bluetooth link has no pairing or encryption, so anyone nearby with a
similar tool could connect to a bike that is switched on. That is how the bike is made, and no
app can fix it. Only one phone can be connected at a time.

### Speed limit (restricted builds)

The code to lift the speed limit is in this repository, but **normal builds don't include it**.
You have to opt in when you build: `-Popenfiido.restricted=true` (Android),
`OPENFIIDO_RESTRICTED=1 ./build.sh` (macOS) or `OPENFIIDO_RESTRICTED=1` plus `--allow-restricted`
(scanner).

Lifting the limit makes the bike a motor vehicle in the EU (EN 15194) and many other places.
Riding it on public roads then needs registration, insurance and a licence, and your
insurance may not cover a crash. Only build it if you know the rules where you ride. Please
don't distribute restricted builds.

## Privacy

Nothing leaves your device unless you share it yourself. The apps have no analytics and no
network access. Logs and ride captures stay on the device. A shared log or capture contains
your bike's Bluetooth name and the times you rode, so check it before you post it anywhere.

## Getting started

- **Android:** see [android/README.md](android/README.md). Build with your own signing key;
  there are no official binaries yet.
- **macOS:** `cd app && ./build.sh` (needs Xcode 16 or later). See
  [app/ARCHITECTURE.md](app/ARCHITECTURE.md).
- **Scanner:** `cd scanner && uv run fiidoscan scan`. See [scanner/README.md](scanner/README.md).

To help map the registers that are still unknown, record a ride capture in the Android app (Info
screen) and open an issue with it. See [CONTRIBUTING.md](CONTRIBUTING.md).

## Thanks

The protocol work builds on earlier public projects: RideLinkBLE, esphome-fiido-bms, fiido-open,
fiido-panel and esphome-fiido-air. See [research/01-open-source-code.md](research/01-open-source-code.md)
for links and what each one found.

## License

Copyright (C) 2026 Kenth Fagerlund and the OpenFiido contributors.

OpenFiido is free software: you can redistribute it and/or modify it under the terms of the GNU
General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version. It is distributed in the hope that it will be
useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
FITNESS FOR A PARTICULAR PURPOSE. See [LICENSE](LICENSE) for the full text.
