@testable import FiidoKit
import Foundation
import Synchronization
import Testing

/// Tests for the round 2 review findings.

private let plan = WritePlan(command: "x", summary: "x", address: 0x28, register: nil, frameType: 0xAA, before: [0], payload: [0x80],
                             frame: [], isRestricted: false, restrictedReason: nil, isReadModifyWrite: false, status: nil, notes: [])

// MARK: - 1, 2. Session

@Suite struct SessionRound2Tests {
    @MainActor @Test func pendingConfirmationsCancelledOnDisconnectAndLinkLoss() async throws {
        let s = try FiidoSession(transport: .simulator, logDirectory: nil)
        s.autoReconnect = false
        await s.connectSimulator()
        #expect(s.connectionState.isConnected)
        let a = Task { await s.confirmQueue.ask(plan) }
        while s.confirmQueue.count < 1 { await Task.yield() }
        await s.disconnect()
        #expect(await a.value == false)
        #expect(s.confirmQueue.count == 0)

        await s.connectSimulator()
        #expect(s.connectionState.isConnected)
        let b = Task { await s.confirmQueue.ask(plan) }
        while s.confirmQueue.count < 1 { await Task.yield() }
        await s.simulatedBike?.simulateDisconnect()
        #expect(await b.value == false)
        #expect(s.confirmQueue.count == 0)
    }

    @MainActor @Test func userConnectCancelsAutomaticReconnect() async throws {
        let s = try FiidoSession(transport: .simulator, logDirectory: nil)
        s.autoReconnect = true
        await s.connectSimulator()
        await s.simulatedBike?.simulateDisconnect()
        // The link loss schedules a reconnect (first try after 2 s).
        for _ in 0 ..< 200 where !(s.connectionState == .reconnecting(attempt: 1)) { try await Task.sleep(for: .milliseconds(5)) }
        #expect(s.connectionState == .reconnecting(attempt: 1))
        await s.connectSimulator()
        #expect(s.connectionState.isConnected)
        s.clearError()
        try await Task.sleep(for: .milliseconds(2300))
        #expect(s.lastError == nil) // no late "Already connected"
        #expect(s.connectionState.isConnected)
        await s.disconnect()
    }

    @MainActor @Test func deviceListIsCappedAndAgesOut() throws {
        let s = try FiidoSession(transport: .simulator, logDirectory: nil)
        s.scanFilter.fiidoOnly = false
        s.maxDevices = 5
        let now = Date()
        for i in 0 ..< 20 {
            s.ingestForTesting(DiscoveredDevice(id: "d\(i)", name: "other\(i)", rssi: -50, advertisedServices: [], manufacturerData: nil,
                                                lastSeen: now.addingTimeInterval(Double(i))))
        }
        #expect(s.devices.count == 5)
        #expect(Set(s.devices.map(\.id)) == Set((15 ..< 20).map { "d\($0)" }))
        s.ingestForTesting(DiscoveredDevice(id: "late", name: "x", rssi: -50, advertisedServices: [], manufacturerData: nil,
                                            lastSeen: now.addingTimeInterval(200)))
        #expect(s.devices.map(\.id) == ["late"])
    }
}

// MARK: - 3, 11. Partial masking and wrap

@Suite struct PartialMaskTests {
    @Test func handshakeBlockShowsOnlyNonFloorBytes() throws {
        let def = try ProtocolLoader.bundled()
        let hb = try #require(def.register(named: "handshake_block"))
        #expect(hb.address == 0x0D)
        #expect(!hb.isSensitive)
        let data = (0 ..< hb.size).map { UInt8(0x40 + $0) }
        let d = try #require(def.decodeRegister(hb, bytes: data))
        #expect(d.masked == [0, 1]) // 0x0D, 0x0E
        #expect(d.raw[0] == 0x2A && d.raw[1] == 0x2A && d.raw[2] == 0x42)
        #expect(d.value == .hex("** ** " + Hex.string(data[2...])))
        #expect(d.rawDisplay.hasPrefix("** ** 42"))
        // Through a whole reply too.
        let regs = def.decodeRegisters(start: 0x0D, data: data)
        #expect(regs.first { $0.name == "handshake_block" }?.value == d.value)
        // companion_mac itself stays hidden whole.
        let mac = try #require(def.register(at: 0x09))
        #expect(def.decodeRegister(mac, bytes: Array(repeating: 1, count: mac.size))?.value == .hidden)
    }

    @Test func wrappingFrameIsMaskedWhole() throws {
        let def = try ProtocolLoader.bundled()
        let f = try def.framing.decode(def.framing.encode(type: 0xAA, address: 0xFA, payload: Array(1 ... 10)))
        let r = def.redact(f)
        #expect(r.payload.allSatisfy { $0 == 0x2A })
        #expect(r.checksum == 0x2A)
        #expect(def.touchesSensitive(f))
    }
}

// MARK: - 5. Late replies

@Suite struct LateReplyTests {
    @Test func lateReplyDoesNotAnswerTheNextRead() async throws {
        let rig = try await Rig.connected()
        await rig.bike.setSilent([0x27])
        let conn = rig.connection
        await #expect(throws: FiidoError.timeout(address: 0x27)) { try await conn.read(address: 0x27, count: 1) }
        let next = Task { try await conn.read(address: 0x27, count: 1) }
        try await Task.sleep(for: .milliseconds(50))
        await rig.bike.injectNotification([0x46, 0x64, 0xAA, 0x01, 0x27, 0xA0, 0x0E]) // the late reply
        await #expect(throws: FiidoError.timeout(address: 0x27)) { try await next.value }
        #expect(rig.log.recentLines.contains { $0.contains("\"late_reply\"") })
        // After the window the register reads normally again.
        await rig.bike.setSilent([])
        try await Task.sleep(for: .milliseconds(1100))
        let r = try await conn.read(address: 0x27, count: 1)
        #expect(r.bytes.count == 1)
    }
}

// MARK: - 7. More restricted effects

@Suite struct RestrictedRound2Tests {
    @Test func doubleSpeedAndSlowMode() throws {
        #expect(SafetyFloors.restriction(address: 0x2B, before: 0x00, after: 0x20) != nil)
        #expect(SafetyFloors.restriction(address: 0x2B, before: 0x20, after: 0x20) == nil)
        #expect(SafetyFloors.restriction(address: 0x2B, before: 0x20, after: 0x00) == nil)
        #expect(SafetyFloors.restriction(address: 0x2B, before: nil, after: 0x22) != nil)
        #expect(SafetyFloors.restriction(address: 0x2C, before: 0x40, after: 0x00) != nil)
        #expect(SafetyFloors.restriction(address: 0x2C, before: 0x00, after: 0x40) == nil)
        #expect(SafetyFloors.restriction(address: 0x2C, before: 0x50, after: 0x40) == nil)

        let obj = try bundledJSONObject()
        let cmds = try #require(obj["commands"] as? NSMutableDictionary)
        cmds["ds_on"] = ["kind": "set", "frame": ["type": 170, "addr": 0x2B], "rmw": ["set": 0x20]]
        cmds["slow_off"] = ["kind": "set", "frame": ["type": 170, "addr": 0x2C], "rmw": ["clear": 0x40]]
        cmds["beep_off"] = ["kind": "set", "frame": ["type": 170, "addr": 0x2C], "rmw": ["set": 0x10]]
        let def = try definition(from: obj)
        let p = SafetyPolicy(def)
        #expect(p.restrictionReason(of: try #require(def.command(named: "ds_on"))) != nil)
        #expect(p.restrictionReason(of: try #require(def.command(named: "slow_off"))) != nil)
        #expect(p.restrictionReason(of: try #require(def.command(named: "beep_off"))) == nil)
    }
}

// MARK: - 9. Sizes and numbers from a file

@Suite struct NumericLimitTests {
    @Test func registerSizeAndRangeChecked() throws {
        let obj = try bundledJSONObject()
        let regs = try #require(obj["registers"] as? NSMutableDictionary)
        regs["0xF0"] = ["name": "huge", "type": "hex", "size": 300]
        regs["0xFE"] = ["name": "past_end", "type": "u32"]
        regs["0xF4"] = ["name": "zero", "type": "hex", "size": 0]
        let def = try definition(from: obj)
        for n in ["huge", "past_end", "zero"] {
            #expect(def.register(named: n) == nil, "\(n)")
            #expect(def.warnings.contains { $0.contains(n) || $0.contains("size") }, "\(n)")
        }
        #expect(def.registers.allSatisfy { $0.address + $0.size <= 0x100 && (1 ... 256).contains($0.size) })
    }

    @Test func doubleConversionsDoNotTrap() throws {
        let obj = try bundledJSONObject()
        let cmds = try #require(obj["commands"] as? NSMutableDictionary)
        cmds["scaled"] = ["kind": "set", "frame": ["type": 170, "addr": 0x3C],
                          "params": [["name": "v", "type": "u8", "scale": 1e-300]]]
        let def = try definition(from: obj)
        let c = try #require(def.command(named: "scaled"))
        #expect(throws: FrameError.self) { try def.build(c, arguments: ["v": .value(Int.max)]) }
        let u8 = try #require(def.registers.first { $0.type == .u8 && $0.scale == nil })
        #expect(u8.encode(.double(1e30)) == nil)
        #expect(u8.encode(.double(.nan)) == nil)
        #expect(u8.encode(.double(300)) == nil)
        #expect(u8.encode(.double(7)) == [7])
    }
}

// MARK: - 4. Retention

@Suite struct RetentionRound2Tests {
    @Test func prunedFilesGoToTrashOnRotationAndThrottle() throws {
        let dir = try tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let trashDir = try tempDir()
        defer { try? FileManager.default.removeItem(at: trashDir) }
        let trash: @Sendable (URL) throws -> Void = { u in
            try FileManager.default.moveItem(at: u, to: trashDir.appendingPathComponent(u.lastPathComponent))
        }
        nonisolated(unsafe) var now = Date(timeIntervalSince1970: 1_800_000_000)
        // An older session first.
        let old = SessionLog(directory: dir, maxFileBytes: 300, maxFiles: 3, trash: trash, clock: { now })
        old.startSession(kind: "old")
        old.mark("a")
        old.close()
        now = now.addingTimeInterval(60)
        let log = SessionLog(directory: dir, maxFileBytes: 300, maxFiles: 3, trash: trash, clock: { now })
        log.startSession(kind: "new")
        for i in 0 ..< 15 { log.mark("line \(i) with some padding to rotate the file quickly") }
        // Rotation enforced the cap: the old session went to the trash, not deleted.
        #expect(FileManager.default.fileExists(atPath: trashDir.appendingPathComponent(old.sessionFiles[0].lastPathComponent).path))
        #expect(log.isThrottled) // the current session alone is over 3 files
        let before = log.recordCount
        log.write("rx_chunk", [("char", .string("x")), ("size", .int(3))])
        #expect(log.recordCount == before + 1)
        let text = try log.sessionFiles.map { try String(contentsOf: $0, encoding: .utf8) }.joined()
        #expect(text.components(separatedBy: "\"log_throttled\"").count == 2)
        #expect(!text.contains("\"rx_chunk\""))
        #expect(text.contains("line 14")) // other events still logged
        let dmode = try FileManager.default.attributesOfItem(atPath: dir.path)[.posixPermissions] as? Int
        #expect(dmode == 0o700)
    }

    @Test func exportsAre0600() throws {
        let dir = try tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let log = SessionLog(directory: dir)
        log.startSession(kind: "x")
        log.mark("m")
        let out = dir.appendingPathComponent("out.jsonl")
        try SessionLog.exportJSONL(log.sessionFiles, to: out)
        let csv = dir.appendingPathComponent("out.csv")
        try SessionLog.exportCSV(log.sessionFiles, definition: try ProtocolLoader.bundled(), to: csv)
        for u in [out, csv] {
            #expect(try FileManager.default.attributesOfItem(atPath: u.path)[.posixPermissions] as? Int == 0o600)
        }
    }
}
