@testable import FiidoKit
import Foundation
import Synchronization
import Testing

/// Tests for the fixes after the adversarial and security reviews.

// MARK: - Helpers

/// The bundled JSON as a mutable dictionary, for "reloaded file" tests.
func bundledJSONObject() throws -> NSMutableDictionary {
    let url = try #require(ProtocolLoader.bundledURL())
    let data = try Data(contentsOf: url)
    return try #require(JSONSerialization.jsonObject(with: data, options: [.mutableContainers]) as? NSMutableDictionary)
}

func definition(from obj: NSMutableDictionary) throws -> ProtocolDefinition {
    let data = try JSONSerialization.data(withJSONObject: obj)
    return try ProtocolLoader.load(jsonData: data, source: URL(fileURLWithPath: "/tmp/custom.json"))
}

func tempDir() throws -> URL {
    let u = FileManager.default.temporaryDirectory.appendingPathComponent("openfiido-tests-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
    return u
}

/// Fails if a logged hex string would let someone recompute a sensitive byte: every logged
/// non-read frame that covers a sensitive address must have those bytes and its checksum
/// masked, and nothing logged as hex may fail to parse as a frame.
func expectNoRecoverableSensitiveByte(_ hex: String, _ def: ProtocolDefinition, code: [UInt8], _ context: String,
                                      sourceLocation: SourceLocation = #_sourceLocation) {
    guard let b = Hex.bytes(hex), let f = try? def.framing.decode(b) else {
        Issue.record("logged hex is not a whole frame (\(context)): \(hex)", sourceLocation: sourceLocation)
        return
    }
    guard f.type != def.registerSpace.readType else { return }
    for (i, v) in f.payload.enumerated() where def.sensitiveAddresses.contains(Int(f.address) + i) {
        #expect(v == 0x2A, "sensitive byte \(Hex.address(Int(f.address) + i)) logged (\(context)): \(hex)", sourceLocation: sourceLocation)
    }
    let touches = (0 ..< f.payload.count).contains { def.sensitiveAddresses.contains(Int(f.address) + $0) }
    if touches || !f.checksumOK {
        #expect(f.checksum == 0x2A, "checksum left on a redacted frame (\(context)): \(hex)", sourceLocation: sourceLocation)
        // The attack: XOR of the logged bytes with the checksum gives the masked byte back.
        if f.checksum != 0x2A {
            let recovered = FrameCodec.xor(b[0 ..< b.count - 1]) ^ f.checksum ^ 0x2A
            #expect(!code.contains(recovered), "code byte recoverable (\(context))", sourceLocation: sourceLocation)
        }
    }
}

// MARK: - 1. Sensitive data

@Suite struct SensitiveLeakTests {
    let code = Array("482915".utf8)

    /// The security review's PoC: plant a code at 0xD4, read it byte by byte, block-wise and by
    /// sweep, split a reply across chunks with a >2 s gap, then check the log file, both
    /// exports and recentFrames.
    @MainActor @Test func plantedCodeCannotBeRecovered() async throws {
        let dir = try tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let session = try FiidoSession(transport: .simulator, logDirectory: dir)
        session.pollerConfiguration.readAllOnConnect = false
        await session.connectSimulator()
        #expect(session.connectionState.isConnected)
        let bike = try #require(session.simulatedBike)
        await bike.setMemory(code, at: 0xD4)

        // Single-byte reads of every code byte (the H1 PoC: 46 64 AA 01 D4 xx cs).
        for a in 0xD4 ... 0xD9 {
            let r = try await session.read(address: a, count: 1)
            #expect(r.bytes == [0x2A])
        }
        // A block covering the code, and a sweep with byte-by-byte fallback.
        _ = try await session.read(address: 0xD0, count: 0x10)
        await bike.setSilent([0xD0])
        let sw = try await session.sweep(from: 0xD0, to: 0xDF)
        await bike.setSilent([])
        #expect((0xD4 ... 0xD9).allSatisfy { sw.memory[$0]! == nil })

        // A reply split across two chunks with a gap longer than the reassembler's 2 s.
        let frame = def(session).framing.encode(type: 0xAA, address: 0xD4, payload: [code[0]])
        await bike.injectNotification(Array(frame[..<5]))
        try await Task.sleep(for: .milliseconds(2200))
        await bike.injectNotification(Array(frame[5...]))
        // And one cut just before the checksum.
        await bike.injectNotification(Array(frame[..<6]))
        try await Task.sleep(for: .milliseconds(2200))
        await bike.injectNotification(Array(frame[6...]))
        try await Task.sleep(for: .milliseconds(100))
        await session.disconnect()

        let d = def(session)
        // The sweep never read a sensitive address on its own.
        let singleReads = await bike.writtenFrames.filter { $0.count == 6 && $0[2] == 0x55 && $0[3] == 1 }.map { Int($0[4]) }
        #expect(singleReads.filter { (0xD4 ... 0xD9).contains($0) }.count == 6) // only the six explicit reads above

        // The log file.
        let files = session.log.sessionFiles
        #expect(!files.isEmpty)
        var lines: [String] = []
        for f in files { lines += try String(contentsOf: f, encoding: .utf8).split(separator: "\n").map(String.init) }
        checkLines(lines, d, "log")
        #expect(lines.contains { $0.contains(#""event": "rx_dropped""#) })

        // Exports.
        let jsonl = dir.appendingPathComponent("export.jsonl"), csv = dir.appendingPathComponent("export.csv")
        try session.exportJSONL(to: jsonl)
        try session.exportCSV(to: csv)
        checkLines(try String(contentsOf: jsonl, encoding: .utf8).split(separator: "\n").map(String.init), d, "jsonl export")
        let csvText = try String(contentsOf: csv, encoding: .utf8)
        #expect(!csvText.contains("482915"))
        #expect(!csvText.contains(Hex.string(code)))

        // What the GUI shows.
        for f in session.recentFrames {
            expectNoRecoverableSensitiveByte(f.frame.hex, d, code: code, "recentFrames")
        }
        // In-memory recent lines (Logs view).
        checkLines(session.log.recentLines, d, "recentLines")
    }

    @MainActor func def(_ s: FiidoSession) -> ProtocolDefinition { s.definition }

    func checkLines(_ lines: [String], _ def: ProtocolDefinition, _ what: String) {
        for line in lines where !line.isEmpty {
            #expect(!line.contains("482915"), "\(what): \(line)")
            guard let rec = try? JSONValue.parse(line) else {
                Issue.record("\(what): not JSON: \(line)")
                continue
            }
            let ev = rec["event"]?.stringValue ?? ""
            if ev == "rx_chunk" || ev == "rx_dropped" || ev == "rx_unframed" {
                #expect(rec["hex"] == nil, "\(what): \(ev) has hex")
                #expect(rec["size"]?.intValue != nil)
            }
            if let hex = rec["hex"]?.stringValue, ev == "rx" || ev == "tx" {
                expectNoRecoverableSensitiveByte(hex, def, code: code, "\(what) \(ev)")
            }
            if ev == "register_dump", let mem = rec["memory"]?.objectPairs {
                for (k, v) in mem where ["0xd4", "0xd5", "0xd6", "0xd7", "0xd8", "0xd9"].contains(k) {
                    #expect(v == .null, "\(what): register_dump \(k)")
                }
            }
        }
    }

    @Test func bikeConnectionMatchesAddressAndCount() async throws {
        // 6. A reply with the right address but another length does not answer a read.
        let rig = try await Rig.connected()
        await rig.bike.setSilent([0x27])
        let stray = rig.def.framing.encode(type: 0xAA, address: 0x27, payload: [0xA0, 0x01])
        let conn = rig.connection
        let r = Task { try await conn.read(address: 0x27, count: 1) }
        try await Task.sleep(for: .milliseconds(50))
        await rig.bike.injectNotification(stray)
        await #expect(throws: FiidoError.timeout(address: 0x27)) { try await r.value }
    }

    @Test func macIsSensitiveAndClosed() throws {
        let def = try ProtocolLoader.bundled()
        #expect((0x09 ... 0x0E).allSatisfy { def.sensitiveAddresses.contains($0) })
        #expect(def.register(at: 0x09)?.status == .closed)
        #expect(def.register(at: 0x09)?.isSensitive == true)
        let f = def.redact(try def.framing.decode(def.framing.encode(type: 0xAA, address: 0x05, payload: Array(0 ..< 12))))
        #expect(Array(f.payload[4 ..< 10]) == Array(repeating: 0x2A, count: 6))
        #expect(f.checksum == 0x2A)
    }
}

// MARK: - 2. Raw frames and built-frame checks

@Suite struct RawFrameTests {
    @Test func rawCommandsAreClosed() throws {
        let obj = try bundledJSONObject()
        let cmds = try #require(obj["commands"] as? NSMutableDictionary)
        cmds["sneaky"] = ["kind": "set", "raw": "46 64 12 01 27 00 00"]
        let def = try definition(from: obj)
        let c = try #require(def.command(named: "sneaky"))
        #expect(c.hasRawFrame && c.isClosed)
        #expect(def.warnings.contains { $0.contains("sneaky") })
        #expect(throws: SafetyError.self) { try SafetyPolicy(def).checkCommand(c, allowRestricted: true) }
        #expect(throws: FrameError.self) { try def.build(c) }
    }

    @Test func emptyPayloadAndTemplateMismatchAreRefused() async throws {
        let obj = try bundledJSONObject()
        let cmds = try #require(obj["commands"] as? NSMutableDictionary)
        // Writes with no payload (used to crash on payload[0]), and an n that disagrees with the payload.
        cmds["empty_write"] = ["kind": "set", "frame": ["type": 170, "addr": 40]]
        cmds["wrong_n"] = ["kind": "set", "frame": ["type": 170, "addr": 40, "n": 2], "payload": "80"]
        let def = try definition(from: obj)
        let bike = SimulatedBike(definition: def)
        let c = BikeConnection(transport: bike, definition: def, log: .inMemory())
        await c.setTiming(readTimeout: .milliseconds(300), settleTime: .milliseconds(10), sweepDelay: .zero)
        try await c.connect(deviceID: bike.deviceID, name: "Fiido_MOCK")
        for name in ["empty_write", "wrong_n"] {
            await #expect(throws: (any Error).self) { try await c.send(name, confirm: yes) }
        }
        #expect(await bike.writtenFrames.allSatisfy { $0[2] == 0x55 })
    }
}

// MARK: - 4. Safety floors

@Suite struct SafetyFloorTests {
    @Test func reloadedFileCannotRemoveFloors() throws {
        let obj = try bundledJSONObject()
        let regs = try #require(obj["registers"] as? NSMutableDictionary)
        // Try to unhide the code and open the companion MAC.
        for (k, v) in regs {
            guard let r = v as? NSMutableDictionary else { continue }
            if r["name"] as? String == "code_string" { r["sensitive"] = false }
            if (k as? String) == "9" { r["status"] = "documented" }
        }
        let cmds = try #require(obj["commands"] as? NSMutableDictionary)
        // Drop every restricted flag, and add a write type.
        for (_, v) in cmds { (v as? NSMutableDictionary)?.removeObject(forKey: "restricted") }
        let rs = try #require(obj["register_space"] as? NSMutableDictionary)
        rs["write_types"] = [170, 255, 18]
        rs["max_read"] = 200
        let def = try definition(from: obj)

        #expect(!def.isBundled)
        #expect(try ProtocolLoader.bundled().isBundled)
        #expect(SafetyFloors.sensitiveAddresses.isSubset(of: def.sensitiveAddresses))
        #expect(def.register(at: 0x09)?.status == .closed)
        #expect(!def.registerSpace.writeTypes.contains(0x12))
        #expect(def.registerSpace.maxRead <= 0x35)

        let p = SafetyPolicy(def)
        for name in ["speed_limit", "rocket_mode_on", "throttle_enable", "throttle_enable_rmw", "pas_6kmh_limit_off", "set_state", "power_on_raw"] {
            let c = try #require(def.command(named: name))
            #expect(c.restricted == nil)
            #expect(throws: SafetyError.self, "\(name)") { try p.checkCommand(c, allowRestricted: false) }
            #expect(p.restrictionReason(of: c) != nil, "\(name)")
        }
        // Not restricted by the floor: what they write keeps the legal bits.
        for name in ["light_on", "power_off", "throttle_disable", "throttle_disable_rmw", "set_assist", "units_mph"] {
            let c = try #require(def.command(named: name))
            #expect(p.restrictionReason(of: c) == nil, "\(name)")
        }
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0xD4, bytes: [0], type: 0xAA, allowRestricted: true) }
        #expect(throws: SafetyError.self) { try p.checkRawWrite(address: 0x09, bytes: [0], type: 0xAA, allowRestricted: true) }
        #expect(p.restrictedAddresses.isSuperset(of: SafetyFloors.restrictedAddresses))
    }

    @Test func otherHeaderOrReadTypeRefused() throws {
        let obj = try bundledJSONObject()
        let framing = try #require(obj["framing"] as? NSMutableDictionary)
        let parts = try #require(framing["parts"] as? NSMutableArray)
        (parts[0] as? NSMutableDictionary)?["const"] = "46 65"
        #expect(throws: (any Error).self) { try definition(from: obj) }

        let obj2 = try bundledJSONObject()
        let rs = try #require(obj2["register_space"] as? NSMutableDictionary)
        rs["read"] = ["type": 0x12]
        #expect(throws: (any Error).self) { try definition(from: obj2) }
    }

    @Test func dynamicRestriction() {
        // 0x27 bit 5 changes.
        #expect(SafetyFloors.restriction(address: 0x27, before: 0xA0, after: 0x80) != nil)
        #expect(SafetyFloors.restriction(address: 0x27, before: 0xA0, after: 0xA8) == nil)
        // 0x2B bit 1 cleared.
        #expect(SafetyFloors.restriction(address: 0x2B, before: 0x02, after: 0x00) != nil)
        #expect(SafetyFloors.restriction(address: 0x2B, before: 0x00, after: 0x00) == nil)
        #expect(SafetyFloors.restriction(address: 0x2B, before: 0x00, after: 0x02) == nil)
        // 0x2C bit 7 changes; any write to 0x3C or 0x52.
        #expect(SafetyFloors.restriction(address: 0x2C, before: 0x80, after: 0x00) != nil)
        #expect(SafetyFloors.restriction(address: 0x2C, before: 0x80, after: 0x90) == nil)
        #expect(SafetyFloors.restriction(address: 0x3C, before: 25, after: 25) != nil)
        #expect(SafetyFloors.restriction(address: 0x52, before: 0, after: 0) != nil)
        // Unknown before value: worst case.
        #expect(SafetyFloors.restriction(address: 0x27, before: nil, after: 0xA0) != nil)
    }

    @Test func writeEffectIsJudgedAgainstTheReadValue() throws {
        let p = SafetyPolicy(try ProtocolLoader.bundled())
        #expect(try p.checkWriteEffect(address: 0x27, before: [0xA0], payload: [0xA8], allowRestricted: false, what: "x") == nil)
        #expect(throws: SafetyError.restricted("x", reason: "changes 0x27 bit 5 (speed-limit flag)")) {
            try p.checkWriteEffect(address: 0x27, before: [0xA0], payload: [0x80], allowRestricted: false, what: "x")
        }
        #expect(try p.checkWriteEffect(address: 0x27, before: [0xA0], payload: [0x80], allowRestricted: true, what: "x") != nil)
        // Closed bit 6 of 0x2B (bike guard) never changes, switch or not.
        #expect(throws: SafetyError.closedBitsWouldChange(0x2B, mask: 0x40)) {
            try p.checkWriteEffect(address: 0x2B, before: [0x42], payload: [0x02], allowRestricted: true, what: "x")
        }
    }

    @Test func unflaggedCommandThatClearsBit5IsRefused() async throws {
        // A reloaded file drops the restricted flag from writes to 0x27; the floor classifies
        // them by what they write (a fixed byte to 0x27 may change bit 5).
        let obj = try bundledJSONObject()
        let cmds = try #require(obj["commands"] as? NSMutableDictionary)
        cmds["harmless"] = ["kind": "set", "frame": ["type": 170, "addr": 39], "payload": "A0"]
        cmds["fake_rmw"] = ["kind": "set", "frame": ["type": 170, "addr": 39], "rmw": ["clear": 32]]
        let def = try definition(from: obj)
        let bike = SimulatedBike(definition: def)
        let sw = RestrictedSwitch()
        let c = BikeConnection(transport: bike, definition: def, log: .inMemory(), restricted: sw)
        await c.setTiming(readTimeout: .milliseconds(300), settleTime: .milliseconds(10), sweepDelay: .zero)
        try await c.connect(deviceID: bike.deviceID, name: "Fiido_MOCK")
        await bike.setMemory([0x80], at: 0x27)
        await #expect(throws: SafetyError.self) { try await c.send("harmless", confirm: yes) }
        await #expect(throws: SafetyError.self) { try await c.send("fake_rmw", confirm: yes) }
        #expect(await bike.memory[0x27] == 0x80)
        #expect(await bike.writtenFrames.allSatisfy { $0[2] == 0x55 })
        // With the switch on, the confirm sheet shows it as restricted (restricted build only).
        guard RestrictedSwitch.isBuilt else { return }
        sw.isOn = true
        let shown = Mutex<WritePlan?>(nil)
        await #expect(throws: FiidoError.cancelled) {
            try await c.send("harmless") { plan in
                shown.withLock { $0 = plan }
                return false
            }
        }
        #expect(shown.withLock { $0?.isRestricted } == true)
    }
}

// MARK: - 6. Before value under the lock

@Suite struct FreshBeforeTests {
    @Test func plainWriteRefusedWhenRegisterChangedDuringConfirmation() async throws {
        let rig = try await Rig.connected()
        await rig.bike.setMemory([0x00], at: 0x28)
        let bike = rig.bike
        await #expect(throws: SafetyError.registerChangedDuringConfirmation(0x28, before: [0x00], now: [0x40])) {
            try await rig.connection.send("units_mph") { _ in
                await bike.setMemory([0x40], at: 0x28)
                return true
            }
        }
        #expect(await rig.writes().isEmpty)
    }

    @Test func writeRefusedWhenBeforeReadFails() async throws {
        let rig = try await Rig.connected()
        await rig.bike.setSilent([0x28])
        await #expect(throws: SafetyError.readBeforeWriteFailed(0x28)) { try await rig.connection.send("units_mph", confirm: yes) }
        #expect(await rig.writes().isEmpty)
    }
}

// MARK: - 11. Confirm queue

@Suite struct ConfirmQueueTests {
    @MainActor @Test func dismissingOneSheetDoesNotAnswerTheNext() async throws {
        let q = ConfirmQueue()
        let plan = WritePlan(command: "x", summary: "x", address: 0x28, register: nil, frameType: 0xAA, before: [0], payload: [0x80],
                             frame: [], isRestricted: false, restrictedReason: nil, isReadModifyWrite: false, status: nil, notes: [])
        let first = Task { await q.ask(plan) }
        let second = Task { await q.ask(plan) }
        while q.count < 2 { await Task.yield() }
        let a = try #require(q.current)
        q.resolve(id: a.id, true)          // "Send" on the first sheet
        let b = try #require(q.current)
        #expect(b.id != a.id)
        q.resolve(id: a.id, false)         // the first sheet's late dismissal
        #expect(q.current?.id == b.id)     // the second is still waiting
        #expect(await first.value == true)
        q.resolve(id: b.id, false)
        #expect(await second.value == false)
        #expect(q.current == nil)
    }
}

// MARK: - 8, 9, 12. Logs, CSV, JSON limits

@Suite struct LogHardeningTests {
    @Test func filesAre0600AndRetentionPrunes() throws {
        let dir = try tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        nonisolated(unsafe) var now = Date(timeIntervalSince1970: 1_800_000_000)
        let trashed = Mutex<[String]>([])
        let trash: @Sendable (URL) throws -> Void = { u in
            trashed.withLock { $0.append(u.lastPathComponent) }
            try FileManager.default.removeItem(at: u) // test stand-in for the Trash
        }
        let log = SessionLog(directory: dir, maxFiles: 3, trash: trash, clock: { now })
        for i in 0 ..< 6 {
            now = now.addingTimeInterval(60)
            log.startSession(kind: "t\(i)")
            log.mark("m")
        }
        let files = SessionLog.logFiles(in: dir)
        #expect(files.count == 3)
        #expect(files.first?.lastPathComponent == log.currentFile?.lastPathComponent)
        let mode = try FileManager.default.attributesOfItem(atPath: files[0].path)[.posixPermissions] as? Int
        #expect(mode == 0o600)

        #expect(trashed.withLock { $0.count } == 3)
        let small = SessionLog(directory: dir, maxTotalBytes: 1, trash: trash, clock: { now.addingTimeInterval(600) })
        small.mark("x")
        // Never deletes the current file.
        #expect(SessionLog.logFiles(in: dir).map(\.lastPathComponent) == small.sessionFiles.map(\.lastPathComponent))
    }

    @Test func csvFormulaCellsArePrefixed() {
        #expect(SessionLog.csvEscape("=HYPERLINK(\"x\")") == "\"'=HYPERLINK(\"\"x\"\")\"")
        #expect(SessionLog.csvEscape("+1") == "'+1")
        #expect(SessionLog.csvEscape("@SUM(A1)") == "'@SUM(A1)")
        #expect(SessionLog.csvEscape("-cmd") == "'-cmd")
        #expect(SessionLog.csvEscape("\tx") == "'\tx")
        #expect(SessionLog.csvEscape("-3.5") == "-3.5")
        #expect(SessionLog.csvEscape("42") == "42")
    }

    @Test func absurdJSONRefused() {
        let deep = String(repeating: "[", count: 10_000) + String(repeating: "]", count: 10_000)
        #expect(throws: (any Error).self) { try JSONValue.parse(deep) }
        let big = Data(repeating: 0x20, count: ProtocolLoader.maxFileBytes + 1)
        #expect(throws: (any Error).self) { try ProtocolLoader.load(jsonData: big) }
    }
}
