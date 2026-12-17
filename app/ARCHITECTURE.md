# OpenFiido app: architecture and FiidoKit API

OpenFiido is a native macOS client for the Fiido T2 over Bluetooth LE. All protocol, safety,
transport and logging code is in the `FiidoKit` library (no SwiftUI). The `OpenFiido` app target is
a thin SwiftUI layer on top of one object: `FiidoSession`.

```
app/
  Package.swift               swift-tools 6.0, macOS 15, Swift 6 language mode, no dependencies
  build.sh                    protocol JSON + release build + OpenFiido.app + ad-hoc codesign
  Support/                    Info.plist, OpenFiido.entitlements (no sandbox), yaml2json.py
  Sources/FiidoKit/
    Protocol/                 ProtocolDefinition, ProtocolLoader, FrameCodec, RegisterModel
    Safety/SafetyPolicy.swift every "may we touch this?" decision, and the error types
    Transport/                BLETransport protocol, CoreBluetoothTransport, SimulatedBike
    Engine/                   BikeConnection (actor), Poller, value types (WritePlan, CommandReport, ...)
    Logging/SessionLog.swift  JSONL session logs (same format as the scanner), CSV export
    Session/                  FiidoSession (@Observable façade), BikeSnapshot, TelemetryHistory
    Resources/fiido.json      protocol/fiido.yaml converted by build.sh
  Sources/OpenFiido/          placeholder SwiftUI app (runs on the simulator)
  Tests/FiidoKitTests/        swift test
```

Layers, bottom up:

| Layer | Type | Isolation | Job |
|---|---|---|---|
| Protocol | `ProtocolDefinition` | value | registers, commands, channels, safety lists from fiido.yaml |
| Codec | `FrameCodec`, `FrameReassembler` | value | `46 64 <type> <n> <addr> <data> <xor>` frames, chunk reassembly, redaction |
| Safety | `SafetyPolicy` | value | deny lists, closed/restricted commands, raw-write limits |
| Transport | `BLETransport` | `CoreBluetoothTransport` (own queue) or `SimulatedBike` (actor) | scan, connect, notify, write, read |
| Engine | `BikeConnection` | actor | one request at a time, matching replies, timeouts, latency, before/after reads |
| Session | `FiidoSession` | `@MainActor @Observable` | everything the GUI binds to |

The GUI should only need `FiidoSession`. `BikeConnection` is public for tools and tests.

## Quick start

```swift
import FiidoKit
import SwiftUI

@main struct OpenFiidoApp: App {
    @State private var session = try! FiidoSession(transport: .bluetooth)   // or .simulator
    var body: some Scene { WindowGroup { ContentView().environment(session) } }
}

struct ContentView: View {
    @Environment(FiidoSession.self) private var session
    var body: some View {
        VStack {
            Text(session.snapshot.speedKmh.map { "\($0, specifier: "%.1f") km/h" } ?? "–")
            Text(session.snapshot.batteryPercent.map { "\(Int($0)) %" } ?? "–")
            List(session.devices) { d in
                Button("\(d.name ?? d.id)  \(d.rssi) dBm") { Task { await session.connect(d) } }
            }
        }
        .task { session.startScan() }
    }
}
```

`FiidoSession.init` throws only if the bundled protocol file is missing or invalid.
`connect` starts polling on its own (official poll set, every 2.5 s).

## FiidoSession

`@MainActor @Observable public final class FiidoSession`

### Observable state (read only unless marked)

| Property | Type | Notes |
|---|---|---|
| `definition` | `ProtocolDefinition` | the loaded protocol |
| `transportChoice` | `.bluetooth` / `.simulator` | change with `setTransport(_:)` |
| `bluetoothState` | `BluetoothState` | `.poweredOn`, `.unauthorized`, ... |
| `devices` | `[DiscoveredDevice]` | filtered by `scanFilter`, Fiido devices first, then by RSSI; at most `maxDevices` (200), entries not seen for `deviceMaxAge` (60 s) dropped |
| `scanFilter` (settable) | `ScanFilter` | `fiidoOnly` (default true), `minimumRSSI` (-95), `advertisedServiceOnly` |
| `isScanning` | `Bool` | |
| `connectionState` | `.disconnected` / `.connecting(name)` / `.connected(name)` / `.reconnecting(attempt:)` / `.failed(msg)` | `.isConnected` helper |
| `connectedDevice` | `DiscoveredDevice?` | |
| `snapshot` | `BikeSnapshot` | latest decoded value of every register seen |
| `history` | `TelemetryHistory` | numeric series for charts, `history["speed_kmh"]` |
| `recentFrames` | `[IncomingFrame]` | last `recentFrameLimit` (300) received frames, decoded and identified |
| `commandHistory` | `[CommandReport]` | every write in this session |
| `latency` | `LatencyStats` | `last`, `mean`, `min`, `max`, `count`, `timeouts` |
| `lastSweep`, `sweepProgress` | `SweepResult?`, `Double?` (0...1 while running) | |
| `gattServices` | `[GATTService]` | after connect; values filled by `exploreGATT()` |
| `lastError` | `String?` | last failure, for a banner |
| `isPolling` | `Bool` | |
| `pollerConfiguration` (settable) | `PollerConfiguration` | restarts the poller when changed |
| `autoReconnect` (settable) | `Bool` | 3 tries after an unexpected disconnect |
| `allowRestricted` (settable) | `Bool` | the "allow restricted" switch, see Safety. Default false, not persisted |
| `logFileURL` | `URL?` | current JSONL file |
| `log` | `SessionLog` | `log.recentLines` for a live log view |

`BikeSnapshot` accessors (nil until read): `speedKmh`, `batteryPercent`, `assistLevel`, `odometerKm`,
`tripKm`, `maxSpeedKmh`, `averageSpeedKmh`, `speedLimitKmh`, `rideTimeSeconds`, `isPoweredOn`,
`isHeadlightOn`, `speedLimitFlag`. Generic: `snapshot["name"]`, `snapshot.value("name")`,
`snapshot.number("name")`, `snapshot.sorted` (all registers by address), `snapshot.updatedAt[addr]`.

Each `DecodedRegister` has `definition` (name, unit, range, status, confidence, src, t2, isCounter,
isSensitive, ...), `value: RegisterValue`, `raw` and `inRange`. `RegisterValue` is one of
`.integer`, `.number`, `.label(raw:, String)`, `.flags([FlagValue], raw:)`, `.text`, `.hex`, `.hidden`.
`value.display` gives a ready string; `value.flag("headlight")` reads one bit.

### Actions

```swift
session.startScan(); session.stopScan()
await session.connect(device)          // connect, discover, subscribe, start polling
await session.connectSimulator()       // switch to the simulated bike and connect
await session.disconnect()
await session.reconnect()

session.startPolling(); session.stopPolling()
session.pollerConfiguration.mode = .fullSweep           // .officialPollSet, .fullSweep, .pollWithPeriodicSweep
session.pollerConfiguration.interval = .seconds(1)

let r = try await session.query("read_status")          // documented query command
let r2 = try await session.read(address: 0x27, count: 1) // any read inside 0x00...0xFF, ≤ max_read
let sweep = try await session.sweep()                   // 0x00...0xFF in blocks of 16
await session.exploreGATT()                              // reads readable, open characteristics only

session.mark("climbing the hill")                        // marker in the log
try session.exportJSONL(to: url); try session.exportCSV(to: url)
try await session.reloadProtocol(from: url)              // .yaml or .json, only while disconnected; runs off the main actor
```

Errors are `FiidoError` (not connected, timeout, ...) or `SafetyError` (refused). Both conform to
`LocalizedError`, so `error.localizedDescription` is fit for the UI.

### Sending commands

Every write goes through one path: a read of the target register, your confirmation, a fresh
read under the lock that must equal what you confirmed, the write, a short settle time (300 ms),
then a read-back. The result says what happened.

```swift
let report = try await session.send("set_assist", arguments: ["level": 3]) { plan in
    // Called once, after the before-read, with exactly what will be written.
    await confirmSheet.ask(plan.summary, plan.frameHex, plan.isRestricted, plan.notes)
}
switch report.outcome {
case .tookEffect: ...              // register now holds the written value
case .unchanged: ...               // bike ignored it
case .differs(let expected, let actual): ...
case .noReadback(let why): ...
}
```

- Arguments: `["level": 3]` or enum labels `["state": "on"]` (`CommandArgument` is integer and string literal).
  Values outside the parameter's range or enum are refused before anything is sent.
- `WritePlan` has `command`, `summary`, `address`, `register`, `frameType`, `before`, `payload`,
  `frame`/`frameHex`, `isRestricted`, `restrictedReason`, `isReadModifyWrite`, `status`
  (`verified-t2`, `experimental`, ...) and `notes` (warnings to show). Show `notes` and `status` in
  the confirmation.
- Return `false` from the handler to cancel: nothing is written, the call throws `FiidoError.cancelled`.
- `ConfirmQueue` (FiidoKit, used by the GUI's confirm sheet) queues plans; `resolve(id:_:)` answers
  one request by id, so dismissing a sheet can never answer the next queued request. The session
  owns one (`session.confirmQueue`, passed in by the GUI) and cancels every waiting request on
  disconnect and when the link is lost.
- `session.commands` lists the commands the GUI may offer (closed ones are not in it).
  `session.availability(of:)` returns `.available`, `.needsRestrictedSwitch(reason)` or `.closed(reason)`.
- Raw register editor: `try await session.writeRegister(address: 0x26, bytes: [2]) { plan in ... }`.
  Same confirmation and read-back path; see the limits below.

## Safety (what FiidoKit refuses, whatever the GUI asks)

These are enforced in `SafetyPolicy` and `BikeConnection`, and covered by tests. The GUI cannot
turn them off.

1. **Closed GATT areas.** No write and no subscribe (a subscribe writes the CCCD) to deny-listed
   services or characteristics: Nordic DFU (FE59, 8ec90001-8ec90004), legacy Nordic DFU (1530/1531/1532),
   Telink, Dialog, TI OTA and the others in `SafetyPolicy.builtInDenyServices`, plus the YAML
   `safety:` lists. Read-only services (1800, 1801, 180A, 180F) are never written. Writes go only to
   the documented write characteristic (fd: ffe2); subscriptions only to documented notify
   characteristics. `CoreBluetoothTransport` repeats the built-in deny check itself, as a second gate.
   The GATT explorer reads only readable characteristics outside closed services.
2. **Closed commands** (status `closed`, `closed: true`, kind ota/firmware/pairing/factory_reset)
   are never sent. Closed registers are never written. Bits listed in `closed_bits:` (0x2B bit 6,
   bike guard) must be unchanged by any write.
3. **Restricted commands** (`restricted:` in the YAML: throttle enable, speed limit, PAS 6 km/h,
   rocket mode, boost level, raw writes to those registers) are only in a build made with
   `OPENFIIDO_RESTRICTED=1 ./build.sh` (`-DOPENFIIDO_RESTRICTED`; otherwise `RestrictedSwitch`
   can't be turned on), and then need `allowRestricted == true` **and**
   the per-send confirmation. The switch defaults to off, is not saved, and is checked again just
   before the write. Independently of the flag, a write is restricted by **what it writes**
   (`SafetyFloors.restriction`): changing 0x27 bit 5, clearing 0x2B bit 1, setting 0x2B bit 5
   (double_speed), changing 0x2C bit 7, clearing 0x2C bit 6 (slow mode), or any write to 0x3C or 0x52. Commands are classified statically (rmw by their masks; fixed
   bytes and parameters as the worst case) and again against the value read just before the write
   (`SafetyPolicy.checkWriteEffect`).
4. **Every write** takes a before-read; if it fails, nothing is written. After confirmation the
   register is read again under the lock; if it differs from what the sheet showed, nothing is
   written. The frame is then rebuilt (it must equal the confirmed frame), decoded and checked
   against the command template (header, documented write type, address, `n` = payload length,
   checksum). `rmw:` commands compute their byte from that fresh read. This keeps 0x27 bit 5.
5. **Sensitive registers** (`sensitive: true`, at least 0xD4-0xD9 and the companion MAC
   0x09-0x0E) are `.hidden` in every model, `*` (2A) in logged hex, `null` in sweeps and `<hidden>`
   in CSV. A register that only overlaps a sensitive area (handshake_block 0x0D over the MAC's
   0x0D-0x0E) is not hidden whole: only the sensitive bytes are masked (`**` in the GUI, 2A in
   `raw`; a `hex` register shows the rest, other types are `.hidden`). When any byte of a frame is
   masked its checksum is masked too (the XOR would give the byte back); a non-read frame with a
   bad checksum, or whose payload runs past 0xFF, is masked whole. GATT explorer reads of framed
   (fd channel) characteristics are redacted the same way, or shown by size only if they are not
   exactly one frame. Notification chunks and bytes
   that never formed a frame are logged by size only. The sweep's byte-by-byte fallback never
   reads a sensitive address.
6. **Reads** use only the documented read frame (`55`), only inside 0x00-0xFF, at most `max_read`
   bytes per request.
7. **Raw writes** go only to documented, non-closed, non-sensitive registers that a documented,
   non-closed write command already targets, with that command's frame type, at the register's
   start and within its size. Unknown addresses are refused.
8. **`raw:` frames** in the YAML are never sent: such commands are closed at load time.
9. **Built-in floors** (`SafetyFloors`) hold whatever protocol file is loaded; a reloaded file can
   add to them, never remove them: sensitive 0x09-0x0E and 0xD4-0xD9; closed 0x09-0x0E,
   0xD4-0xD9 and 0x2B bit 6; restricted as in 3; header `46 64`, read `55`, reply `AA`, write
   types only `AA`/`FF`, `max_read` at most 0x35. `session.isBundledProtocol` is false after a
   reload, and the status bar shows "custom protocol loaded".

## Engine details (BikeConnection)

- `actor BikeConnection(transport:definition:log:restricted:)`. One request at a time (FIFO lock);
  a read waits for the `AA` reply with the same address and the same `n`, with a timeout (1 s default).
  After a timeout, the first matching reply within `lateReplyWindow` (1 s) is treated as the late
  reply to the timed-out read (`late_reply` event) and answers nothing.
  Notifications that are not the pending reply still update the snapshot.
- `updates()` returns an `AsyncStream<ConnectionUpdate>` (`.frame(IncomingFrame)`, `.disconnected`).
  Several streams may be open. They finish when the link goes down (`endUpdates()`); the session
  ignores events from any connection that is not the current one, and auto-reconnect runs in its
  own task that `disconnect()` cancels.
- `memory` is the byte map from all reads (sensitive bytes absent).
- `setTiming(readTimeout:settleTime:sweepDelay:)` for tests and slow links.

## Transport

```swift
public protocol BLETransport: AnyObject, Sendable {
    func waitUntilReady() async -> BluetoothState
    func scan(services: [String]?) -> AsyncStream<DiscoveredDevice>
    func stopScan() async
    func connect(deviceID: String) async throws -> (services: [GATTService], events: AsyncStream<LinkEvent>)
    func setNotify(_ on: Bool, characteristic: String, service: String) async throws
    func write(_ bytes: [UInt8], characteristic: String, service: String, withResponse: Bool) async throws
    func read(characteristic: String, service: String) async throws -> [UInt8]
    func disconnect() async
}
```

- `CoreBluetoothTransport.shared` is the only CoreBluetooth central (one per process). It is created
  on first use, so the Bluetooth permission prompt appears when `.bluetooth` is first used.
- `SimulatedBike` implements the same protocol. It starts from the YAML `mock:` seed frames with the
  `t2:` values on top, applies writes (except to sensitive registers), ticks counters and, with
  `setRiding(true)`, simulates speed, trip and odometer. It also exposes a DFU service (closed) so
  the deny list is exercised. Test hooks: `setIgnoreWrites`, `setSilent`, `setReplyDelay`,
  `simulateDisconnect`, `injectNotification`, `writtenFrames`, `forbiddenAttempts`. Get it with
  `session.simulatedBike`.
- `CoreBluetoothTransport` refuses a GATT read of a characteristic while it notifies (and a
  subscribe while a read of it is pending), because both arrive through `didUpdateValueFor`.
  Each ready/read waiter has its own id, so a timeout removes only itself. The 3 s disconnect
  fallback is tied to the link generation, so a quick reconnect is not torn down.

## Logging

- One JSONL file per session in `~/Library/Application Support/OpenFiido/logs/`, named
  `yyyyMMdd-HHmmss-<kind>.jsonl`, rotated to `.2.jsonl`, `.3.jsonl`, ... at 64 MB (`maxFileBytes`).
  Files and exports are mode 0600; the directory is set to 0700 on every open. Retention: whenever a
  file is opened (session start and every rotation), the oldest files are moved to the Trash (never
  deleted) so at most 1000 files and 5 GB remain (whichever is hit first; the current session is
  never moved). If the current session alone is over the cap, `rx_chunk` lines stop and one
  `log_throttled` event is written; everything else is still logged.
- Same record format as the scanner's `SessionLog` (`{"t": ..., "event": ...}`, same key order and
  separators), so `fiidoscan analyze <file>` reads it. Events: `adv`, `connected`, `gatt`, `subscribe`,
  `subscribe_skipped`, `subscribe_failed`, `read` (GATT explorer), `tx` (with `reason`: `regread 0x27+1`, `cmd:<name>`, `rawwrite 0x26`),
  `rx_chunk` (`size` only), `rx_dropped` (`size` only), `rx`, `timeout`, `late_reply`, `log_throttled`, `command` (plan, before, after, result), `register_dump`, `mark`,
  `restricted_switch`, `refused`, `disconnected`, `protocol_reloaded`.
- `rx` hex is redacted (see Safety 5); a redacted record has `"redacted": true`. `adv` is written
  only for devices that match the Fiido name/service patterns (or while connected).
- `SessionLog.exportJSONL(_:to:)`, `SessionLog.exportCSV(_:definition:to:)` (columns
  `t,time,event,address,register,value,unit,raw`, one row per decoded register). Cells starting
  with `= + - @`, tab or CR get a `'` prefix (plain numbers like `-3.5` are left alone).

## Protocol file and reload

`protocol/fiido.yaml` is the source of truth. FiidoKit has no YAML parser (no dependencies), so:

- **Build time:** `build.sh` runs `Support/yaml2json.py` in the scanner's uv environment (pyyaml)
  and writes `Sources/FiidoKit/Resources/fiido.json`. YAML semantics are therefore exactly
  fiidoscan's. `./build.sh protocol` does only this step. A test fails when the bundled JSON is stale.
- **Run time:** `reloadProtocol(from:)` takes `.json` directly. For `.yaml` it runs the same
  conversion through `uv run --frozen --project <scanner> python -I` with the working directory
  in the scanner. The scanner dir is `OPENFIIDO_SCANNER_DIR` or the `scanner/` of the source tree
  the app was built from; it is never chosen from the input file's location. There is no
  fallback: if conversion fails the error is shown, with how to convert by hand. Files over 2 MB
  or nested deeper than 64 levels are refused. The converter's stdout is read in chunks; it is
  killed past 2 MB of output or after 10 s. Loading runs off the main actor. Reload is refused
  while connected.
- **Limits from the file:** register `size` must be 1...256 and `address + size` ≤ 0x100 (the
  register is skipped with a warning otherwise); non-finite or zero `scale`, non-finite `add` and
  non-positive response timeouts are ignored; all Double → Int conversions use `Int(exactly:)`
  and range checks, so a bad value refuses the value instead of trapping. Device name regexes
  are compiled once per definition.
- **Hex keys:** pyyaml turns `0x27:` into the integer 39, which JSON writes as the key `"39"`. The
  loader accepts decimal keys and `"0x27"` style keys, and hex strings like `"0xAA"` as values.
- **`t2:` values** are the T2's observed values: numbers (scaled values are encoded back to raw
  with `scale:`/`add:`), strings for `ascii`, `"01 02"` strings or lists for `hex`. They seed the
  simulator and are available as `RegisterDefinition.t2`.
- Problems that do not stop loading are in `definition.warnings`.

## Build and test

```sh
cd app
swift build
swift test
./build.sh                      # -> app/build/OpenFiido.app (ad-hoc signed, hardened runtime, no sandbox)
./build.sh smoke                # same, then launch on the simulator for 5 s as a launch check
codesign -dv build/OpenFiido.app
```

Tests use only the simulator and never touch Bluetooth.
