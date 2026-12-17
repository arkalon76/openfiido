# fiidoscan

A command-line tool for macOS that talks to a Fiido e-bike over Bluetooth LE. It checks the
documented protocol against the real bike and looks for registers nobody has documented
yet.

Everything it knows about the protocol comes from [`../protocol/fiido.yaml`](../protocol/fiido.yaml).
The human-readable version is [`../docs/PROTOCOL.md`](../docs/PROTOCOL.md).

## Setup

You need [uv](https://docs.astral.sh/uv/) and Python 3.13.

```bash
cd scanner
uv sync
uv run pytest -q
```

### Bluetooth permission on macOS

macOS asks for Bluetooth permission per app. A shell run from an app that has no Bluetooth
permission aborts with exit code 134 (SIGABRT). `bin/fiido-term` avoids this: it runs the
command in Terminal.app and records the output to `logs/last-run.txt`. The first time,
allow Terminal under System Settings → Privacy & Security → Bluetooth.

```bash
bin/fiido-term verify Fiido_T2
```

If your own terminal already has Bluetooth access, `uv run fiidoscan …` works directly.

### Before connecting

- Turn the bike on.
- Close the official Fiido app and keep the Fiido watch away. The bike accepts only one
  connection at a time.

## Commands

| Command | What it does | Sends to the bike |
|---|---|---|
| `scan [--all]` | List nearby BLE devices, Fiido first | nothing |
| `gatt <dev>` | List services and characteristics, read the readable ones, check the documented channels exist | GATT reads |
| `verify <dev>` | Send every documented read and check each reply decodes and is in range | documented reads |
| `regs <dev>` | Read registers `0x00`–`0xFF`, print a hexdump, the documented values and a list of undocumented non-zero bytes | reads |
| `regwatch <dev>` | Read all registers in a loop and print each byte that changes. Type a label + Enter to mark what you just did | reads |
| `monitor <dev>` | Subscribe to all notifications and highlight changed bytes | nothing |
| `send <dev> <cmd> [args]` | Send one documented command and show the reply. Writes ask for confirmation unless `--yes` | that command |
| `shell <dev>` | Interactive console: read, write, subscribe, send, mark, decode | what you type |
| `probe <dev>` | Generic read-only sweep using the protocol's probe template | reads |
| `analyze <log>` | Offline: group frames, profile bytes, find fields that change around markers | nothing |
| `checksum <hex>…` | Offline: guess the checksum algorithm of example frames | nothing |
| `decode <hex>` | Offline: decode one frame | nothing |

`<dev>` is a name (`Fiido_T2`), a name prefix or a CoreBluetooth address.

Global options: `--mock` (simulated bike, no Bluetooth needed), `--protocol <file>`,
`--log <file>`, `--no-log`, `--scan-time <s>`, `--allow-restricted`.

## Finding new registers

1. `regs Fiido_T2 --json logs/before.json` gives a baseline.
2. `regwatch Fiido_T2 --interval 0.5`. Change one thing on the bike at a time (light,
   assist level, cruise, brake…). After each one, type what you did and press Enter. Stop
   with Ctrl-C.
3. `uv run fiidoscan analyze logs/<time>-regwatch.jsonl` shows which bytes changed near
   each marker.
4. Add what you learned to `protocol/fiido.yaml` and `docs/PROTOCOL.md`.

## Safety model

The scanner reads freely but writes only what the protocol file documents.

- **Discovery is read-only.** `regs`, `regwatch`, `probe` and `verify` only send the
  documented read request (`46 64 55 …`). The scanner never makes up write types or frame
  types.
- **Firmware-update services can't be written.** Nordic DFU (`FE59`, `8ec9000x`), legacy
  Nordic DFU, Telink OTA, Dialog SUOTA, TI OAD and common Chinese OTA services are blocked
  in code (`safety.py`), plus any listed under `safety:` in the YAML.
- **Standard services are read-only** (Generic Access, Generic Attribute, Device
  Information, Battery).
- **Closed commands are refused.** Bike Guard, companion pairing and any command of kind
  `ota`, `firmware`, `pairing` or `factory_reset` can't be sent.
- **Restricted commands are opt-in.** Throttle enable and speed limit change whether the
  bike is road-legal as an EU pedelec. They need `OPENFIIDO_RESTRICTED=1` in the environment
  **and** `--allow-restricted`; see the warning in the top-level README first.
- **Raw shell writes are checked.** A `w` in the shell that holds a Fiido write frame is refused
  if it touches a closed register (0x09-0x0E, 0x2B, 0x52, 0xD4-0xD9), or the speed-limit
  registers (0x27, 0x2C, 0x3C) without the opt-in above.
- **Writes ask first.** `send` and `shell` show the frame and ask before writing.
- **Sensitive registers are hidden.** Registers marked `sensitive: true` in the YAML (the
  six-digit code at `0xD4` on the T2) are blanked in sweeps and dumps, shown as `*` in hex,
  and decoded as `<hidden>`.

## Logs

Every run writes a JSON Lines session log to `logs/` (ignored by git): each frame sent
and received with its decode, plus your markers. Sensitive register bytes are redacted.
The logs do include your odometer and the bike's address, so check them before you share
one.

## Layout

```
src/fiidoscan/
  cli.py        commands
  protocol.py   YAML loader, frame codec, register decoding
  link.py       BLE link (bleak), simulated bike, session log
  regs.py       register sweeps
  safety.py     write policy
  analyze.py    offline log analysis
  checksums.py  checksum and CRC catalogue
bin/fiido-term  run a command in Terminal.app
tests/          offline tests (simulated bike)
```
