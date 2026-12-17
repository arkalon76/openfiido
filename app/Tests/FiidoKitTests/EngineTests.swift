@testable import FiidoKit
import Foundation
import Testing

let fd = "00010203-0405-0607-0809-0a0b0c0dffe0"
let fdWrite = "00010203-0405-0607-0809-0a0b0c0dffe2"
let fdNotify = "00010203-0405-0607-0809-0a0b0c0dffe1"
let dfuService = "0000fe59-0000-1000-8000-00805f9b34fb"
let dfuButtonless = "8ec90003-f315-4f60-9fb8-838830daea50"

struct Rig {
    let def: ProtocolDefinition
    let bike: SimulatedBike
    let connection: BikeConnection
    let log: SessionLog
    let restricted: RestrictedSwitch

    static func connected() async throws -> Rig {
        let def = try ProtocolLoader.bundled()
        let bike = SimulatedBike(definition: def)
        let log = SessionLog.inMemory()
        let sw = RestrictedSwitch()
        let c = BikeConnection(transport: bike, definition: def, log: log, restricted: sw)
        await c.setTiming(readTimeout: .milliseconds(400), settleTime: .milliseconds(20), sweepDelay: .zero)
        try await c.connect(deviceID: bike.deviceID, name: "Fiido_MOCK")
        return Rig(def: def, bike: bike, connection: c, log: log, restricted: sw)
    }

    /// Frames written to the bike that are writes (not reads).
    func writes() async -> [[UInt8]] {
        await bike.writtenFrames.filter { $0.count > 2 && $0[2] != 0x55 }
    }
}

let yes: ConfirmHandler = { _ in true }

@Suite struct SafetyTests {
    let def = try! ProtocolLoader.bundled()

    @Test func denyListedCharacteristicsRefused() throws {
        let p = SafetyPolicy(def)
        #expect(throws: SafetyError.self) { try p.checkWrite(service: "FE59", characteristic: dfuButtonless) }
        #expect(throws: SafetyError.self) { try p.checkSubscribe(service: "FE59", characteristic: dfuButtonless) }
        #expect(throws: SafetyError.self) { try p.checkSubscribe(service: fd, characteristic: dfuButtonless) }
        #expect(throws: SafetyError.self) { try p.checkWrite(service: "00010203-0405-0607-0809-0a0b0c0d1912", characteristic: "00010203-0405-0607-0809-0a0b0c0d2b12") }
        #expect(throws: SafetyError.self) { try p.checkWrite(service: "1800", characteristic: "2a00") }
        // Built-in lists survive a YAML without a safety section.
        #expect(throws: SafetyError.self) { try SafetyPolicy.builtIn.checkWrite(service: "00001530-1212-efde-1523-785feabcd123", characteristic: "00001531-1212-efde-1523-785feabcd123") }
        // Undocumented characteristics are not written or subscribed.
        #expect(throws: SafetyError.undocumentedCharacteristic(fdNotify)) { try p.checkWrite(service: fd, characteristic: fdNotify) }
        #expect(throws: SafetyError.self) { try p.checkSubscribe(service: "180f", characteristic: "2a19") }
        // The documented ones pass.
        try p.checkWrite(service: fd, characteristic: fdWrite)
        try p.checkSubscribe(service: fd, characteristic: fdNotify)
    }

    @Test func closedCommandsRefusedEvenWithSwitch() throws {
        let p = SafetyPolicy(def)
        for name in ["bike_guard_on", "pair_companion"] {
            let c = try #require(def.command(named: name))
            #expect(c.isClosed)
            #expect(throws: SafetyError.self) { try p.checkCommand(c, allowRestricted: true) }
        }
    }

    @Test func restrictedNeedsSwitch() throws {
        let p = SafetyPolicy(def)
        for name in ["speed_limit", "throttle_enable", "set_state", "rocket_mode_on", "throttle_enable_rmw", "pas_6kmh_limit_off", "set_boost_level"] {
            let c = try #require(def.command(named: name))
            #expect(throws: SafetyError.self) { try p.checkCommand(c, allowRestricted: false) }
            try p.checkCommand(c, allowRestricted: true)
        }
    }

    @Test func rawWriteLimits() throws {
        let p = SafetyPolicy(def)
        let aa: UInt8 = 0xAA
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0xD4, bytes: [0x31], type: aa, allowRestricted: true) } // sensitive
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x09, bytes: [0], type: aa, allowRestricted: true) } // closed
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x00, bytes: [0], type: aa, allowRestricted: true) } // unknown
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x1C, bytes: [0, 0, 0, 1], type: aa, allowRestricted: true) } // no documented write
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x58, bytes: [1], type: aa, allowRestricted: true) } // guard time
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0xF0, bytes: [1], type: aa, allowRestricted: true) } // undocumented
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x26, bytes: [1, 2], type: aa, allowRestricted: true) } // too long
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x26, bytes: [1], type: 0x55, allowRestricted: true) } // not a write type
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x27, bytes: [0xA8], type: aa, allowRestricted: false) } // restricted register
        try p.checkRawWrite(address: 0x26, bytes: [2], type: aa, allowRestricted: false)
        try p.checkRawWrite(address: 0x27, bytes: [0xA8], type: aa, allowRestricted: true)
    }

    @Test func sweepReadsStayInRegisterSpace() {
        let p = SafetyPolicy(def)
        #expect(throws: SafetyError.self) { try p.checkRead(address: 0xF0, count: 0x20) }
        #expect(throws: SafetyError.self) { try p.checkRead(address: 0, count: 0x36) }
    }
}

@Suite struct EngineTests {
    @Test func subscribesOnlyDocumentedNotify() async throws {
        let rig = try await Rig.connected()
        #expect(await rig.bike.subscribed == [fdNotify])
        #expect(await rig.bike.forbiddenAttempts.isEmpty)
        let lines = rig.log.recentLines.joined(separator: "\n")
        #expect(lines.contains(#""event": "subscribe_skipped", "char": "8ec90003-f315-4f60-9fb8-838830daea50", "reason": "closed service""#))
        // Explicit subscribe to DFU is refused before the transport sees it.
        await #expect(throws: SafetyError.self) { try await rig.connection.subscribe(characteristic: dfuButtonless, service: dfuService) }
        #expect(await rig.bike.forbiddenAttempts.isEmpty)
        // The transport refuses too (second line of defence) and records it.
        await #expect(throws: SafetyError.self) { try await rig.bike.write([1], characteristic: dfuButtonless, service: dfuService, withResponse: true) }
        await #expect(throws: SafetyError.self) { try await rig.bike.setNotify(true, characteristic: dfuButtonless, service: dfuService) }
        #expect(await rig.bike.forbiddenAttempts.count == 2)
    }

    @Test func sendWithReadback() async throws {
        let rig = try await Rig.connected()
        #expect(await rig.bike.memory[0x27] == 0xA0)
        let seen = PlanBox()
        let r = try await rig.connection.send("light_on", confirm: { plan in seen.set(plan); return true })
        #expect(r.outcome == .tookEffect)
        #expect(r.before == [0xA0])
        #expect(r.after == [0xA8])
        #expect(Hex.string(r.plan.frame) == "46 64 AA 01 27 A8 06")
        #expect(seen.plan?.isReadModifyWrite == true)
        #expect(await rig.bike.memory[0x27] == 0xA8)
        // Bit 5 survived.
        #expect(await rig.bike.memory[0x27] & 0x20 == 0x20)
        let log = rig.log.recentLines.joined(separator: "\n")
        #expect(log.contains(#""reason": "cmd:light_on""#))
        #expect(log.contains(#""reason": "regread 0x27+1""#))
        #expect(log.contains(#""result": "took effect""#))

        let off = try await rig.connection.send("light_off", confirm: yes)
        #expect(off.outcome == .tookEffect)
        #expect(await rig.bike.memory[0x27] == 0xA0)
    }

    @Test func unchangedWhenBikeIgnoresWrite() async throws {
        let rig = try await Rig.connected()
        await rig.bike.setIgnoreWrites(true)
        let r = try await rig.connection.send("set_assist", arguments: ["level": 3], confirm: yes)
        #expect(r.outcome == .unchanged)
    }

    @Test func cancelledConfirmationWritesNothing() async throws {
        let rig = try await Rig.connected()
        await #expect(throws: FiidoError.cancelled) { try await rig.connection.send("light_on", confirm: { _ in false }) }
        #expect(await rig.writes().isEmpty)
    }

    @Test func restrictedRefusedWhileSwitchOff() async throws {
        let rig = try await Rig.connected()
        let asked = PlanBox()
        await #expect(throws: SafetyError.self) {
            try await rig.connection.send("speed_limit", arguments: ["kmh": 25], confirm: { p in asked.set(p); return true })
        }
        #expect(asked.plan == nil)
        await #expect(throws: SafetyError.self) {
            try await rig.connection.writeRegister(address: 0x3C, bytes: [25], confirm: yes)
        }
        #expect(await rig.writes().isEmpty)

        rig.restricted.isOn = true
        guard RestrictedSwitch.isBuilt else {
            // A normal build: the switch cannot be turned on, so it is still refused.
            #expect(!rig.restricted.isOn)
            await #expect(throws: SafetyError.self) {
                try await rig.connection.send("speed_limit", arguments: ["kmh": 25], confirm: yes)
            }
            #expect(await rig.writes().isEmpty)
            return
        }
        // On: still asks for confirmation, then writes.
        let r = try await rig.connection.send("speed_limit", arguments: ["kmh": 25], confirm: { p in asked.set(p); return true })
        #expect(asked.plan?.isRestricted == true)
        #expect(r.outcome == .tookEffect)
        #expect(await rig.bike.memory[0x3C] == 25)
    }

    @Test func switchTurnedOffDuringConfirmation() async throws {
        let rig = try await Rig.connected()
        rig.restricted.isOn = true
        let sw = rig.restricted
        await #expect(throws: SafetyError.self) {
            try await rig.connection.send("speed_limit", arguments: ["kmh": 25], confirm: { _ in sw.isOn = false; return true })
        }
        #expect(await rig.writes().isEmpty)
    }

    @Test func closedCommandsNeverSent() async throws {
        let rig = try await Rig.connected()
        rig.restricted.isOn = true
        for name in ["bike_guard_on", "pair_companion"] {
            await #expect(throws: SafetyError.self) { try await rig.connection.send(name, confirm: yes) }
        }
        await #expect(throws: SafetyError.self) { try await rig.connection.writeRegister(address: 0xD4, bytes: Array("123456".utf8), confirm: yes) }
        await #expect(throws: SafetyError.self) { try await rig.connection.writeRegister(address: 0x09, bytes: [0], confirm: yes) }
        #expect(await rig.writes().isEmpty)
    }

    @Test func rmwRefusedWhenReadFails() async throws {
        let rig = try await Rig.connected()
        await rig.bike.setSilent([0x27])
        await #expect(throws: SafetyError.readBeforeWriteFailed(0x27)) { try await rig.connection.send("light_on", confirm: yes) }
        #expect(await rig.writes().isEmpty)
    }

    @Test func rmwRefusedWhenRegisterChangesDuringConfirmation() async throws {
        let rig = try await Rig.connected()
        let bike = rig.bike
        await #expect(throws: SafetyError.self) {
            try await rig.connection.send("light_on", confirm: { _ in await bike.setMemory([0x80], at: 0x27); return true })
        }
        #expect(await rig.writes().isEmpty)
    }

    @Test func closedBitsGuard() async throws {
        let rig = try await Rig.connected()
        // 0x2B bit 6 is the closed Bike Guard bit. throttle_disable writes a fixed 02.
        await rig.bike.setMemory([0x40], at: 0x2B)
        await #expect(throws: SafetyError.closedBitsWouldChange(0x2B, mask: 0x40)) { try await rig.connection.send("throttle_disable", confirm: yes) }
        #expect(await rig.writes().isEmpty)
        // The rmw version keeps bit 6.
        let r = try await rig.connection.send("throttle_disable_rmw", confirm: yes)
        #expect(r.outcome == .tookEffect)
        #expect(await rig.bike.memory[0x2B] == 0x42)
        // With bit 6 clear, the fixed write is fine.
        await rig.bike.setMemory([0x00], at: 0x2B)
        #expect(try await rig.connection.send("throttle_disable", confirm: yes).outcome == .tookEffect)
    }

    @Test func rawRegisterWrite() async throws {
        let rig = try await Rig.connected()
        let r = try await rig.connection.writeRegister(address: 0x26, bytes: [3], confirm: yes)
        #expect(r.outcome == .tookEffect)
        #expect(Hex.string(r.plan.frame) == "46 64 AA 01 26 03 AC")
    }

    @Test func sensitiveBytesNeverLeave() async throws {
        let rig = try await Rig.connected()
        await rig.bike.setMemory(Array("123456".utf8), at: 0xD4)
        let r = try await rig.connection.read(address: 0xD0, count: 0x10)
        #expect(Array(r.bytes[4 ..< 10]) == Array(repeating: 0x2A, count: 6))
        #expect(r.registers.first { $0.name == "code_string" }?.value == .hidden)
        #expect(r.registers.first { $0.name == "code_string" }?.raw == [])
        let sweep = try await rig.connection.sweep(from: 0xD0, to: 0xDF, block: 0x10)
        #expect(sweep.memory[0xD4]! == nil)
        #expect(await rig.connection.memory[0xD4] == nil)

        let lines = rig.log.recentLines
        let all = lines.joined(separator: "\n")
        #expect(!all.contains("31 32 33 34 35 36"))
        #expect(!all.contains("33 34"))
        #expect(!all.contains("\"0xd4\": 51"))
        #expect(!all.contains("123456"))
        #expect(all.contains(#""code_string": "<hidden>""#))
        #expect(all.contains(#""0xd4": null"#))
        #expect(all.contains("2A 2A 2A 2A 2A 2A"))
        #expect(all.contains(#""redacted": true"#))
        let csv = SessionLog.csv(lines: lines, definition: rig.def)
        #expect(!csv.contains("123456"))
        #expect(!csv.contains("31 32"))
        #expect(csv.contains("code_string,<hidden>"))
    }

    @Test func pollSetQueries() async throws {
        let rig = try await Rig.connected()
        let s = try await rig.connection.query("read_status")
        #expect(s.registers.contains { $0.name == "battery_pct" && $0.value == .integer(90) })
        #expect(s.registers.contains { $0.name == "state" })
        let t = try await rig.connection.query("read_ride_time")
        #expect(t.registers.contains { $0.name == "ride_time_s" })
        #expect(await rig.connection.latency.count == 2)
        await rig.bike.setSilent([0x1C])
        await #expect(throws: FiidoError.timeout(address: 0x1C)) { try await rig.connection.query("read_status") }
        #expect(await rig.connection.latency.timeouts == 1)
    }

    @Test func concurrentRequestsAreSerialised() async throws {
        let rig = try await Rig.connected()
        let c = rig.connection
        try await withThrowingTaskGroup(of: Int.self) { g in
            for a in [0x1C, 0x26, 0x27, 0x3C, 0x52, 0x57, 0x60, 0x7B] {
                g.addTask { try await c.read(address: a, count: 1).address }
            }
            var got: [Int] = []
            for try await a in g { got.append(a) }
            #expect(got.count == 8)
        }
    }

    @Test func gattExplorerReadsOnlyOpenCharacteristics() async throws {
        let rig = try await Rig.connected()
        let svcs = await rig.connection.exploreGATT()
        let all = svcs.flatMap(\.characteristics)
        #expect(all.first { $0.uuid == BLEUUID.normalize("2a00") }?.textValue == "Fiido_MOCK")
        // The Telink OTA characteristic is readable but closed: not read.
        let ota = all.first { $0.uuid == "00010203-0405-0607-0809-0a0b0c0d2b12" }
        #expect(ota?.isClosed == true)
        #expect(ota?.value == nil)
        #expect(await rig.bike.forbiddenAttempts.isEmpty)
    }
}

final class PlanBox: @unchecked Sendable {
    private let lock = NSLock()
    private var _plan: WritePlan?
    var plan: WritePlan? { lock.withLock { _plan } }
    func set(_ p: WritePlan) { lock.withLock { _plan = p } }
}
