# Security policy

OpenFiido writes to an e-bike's controller, so a bug can affect someone's safety on the road.
Please report anything that could:

- make an app write something it shouldn't (a closed register, a restricted change in a normal
  build, a write without a fresh read first),
- crash or freeze an app while riding,
- show a wrong speed, battery level or warning in a way that could mislead a rider,
- leak the code string (0xD4-0xD9), the companion MAC or other personal data into a log,
  capture or export.

## How to report

Use **Report a vulnerability** on the repository's Security tab (GitHub private vulnerability
reporting). Please don't open a public issue for these. Include the build (normal or restricted),
the app or tool and its version, and the steps or a log.

You'll get a reply within two weeks. This is a volunteer project, so there is no bug bounty.

## Known limitations

These are not bugs in OpenFiido and can't be fixed here:

- The T2's Bluetooth link has no pairing or encryption. Anyone nearby can connect to a bike
  that is switched on and not already connected.
- The protocol was worked out from public sources and testing, not from Fiido documentation.
  Registers marked unverified may mean something else on your bike or firmware.
