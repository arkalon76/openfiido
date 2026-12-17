@testable import FiidoKit
import Foundation
import Testing

@Suite struct ReassemblyTests {
    let def = try! ProtocolLoader.bundled()
    let sensitiveFrame = Hex.bytes("46 64 AA 10 D0 00 00 00 4E 30 31 32 33 34 35 08 46 69 69 64 6F 42")!

    func reassembler() -> FrameReassembler {
        FrameReassembler(codec: def.framing)
    }

    @Test func everySplitPoint() {
        let a = Hex.bytes("46 64 AA 01 27 A0 0E")!
        let b = Hex.bytes("46 64 AA 26 1C 00 01 26 EC 00 1A 00 00 0F 50 05 80 00 00 00 00 E0 64 7B 02 48 1E 0F 00 00 00 00 00 00 00 00 00 19 04 01 75 00 90 E4")!
        let stream = a + b + a
        for cut1 in 1 ..< stream.count {
            for cut2 in [cut1 + 1, min(stream.count, cut1 + 20), stream.count] where cut2 > cut1 && cut2 <= stream.count {
                var r = reassembler()
                var frames: [FiidoFrame] = []
                var sizes = 0
                for chunk in [Array(stream[..<cut1]), Array(stream[cut1 ..< cut2]), Array(stream[cut2...])] where !chunk.isEmpty {
                    let o = r.ingest(chunk)
                    frames += o.frames
                    sizes += o.chunkSize
                    #expect(o.dropped.isEmpty)
                }
                #expect(frames.map(\.bytes) == [a, b, a], "cuts \(cut1) \(cut2)")
                #expect(frames.allSatisfy { $0.checksumOK })
                #expect(sizes == stream.count)
                #expect(r.pendingByteCount == 0)
            }
        }
    }

    @Test func twentyByteChunksAreRedacted() {
        var r = reassembler()
        let c1 = Array(sensitiveFrame[..<20]), c2 = Array(sensitiveFrame[20...])
        let o1 = r.ingest(c1), o2 = r.ingest(c2)
        #expect(o1.chunkSize == 20 && o2.chunkSize == 2)
        #expect(o2.frames.count == 1)
        #expect(o2.frames[0].checksumOK) // the raw frame still validates
        let red = def.redact(o2.frames[0])
        // Checksum masked too: the XOR would give the hidden bytes back.
        #expect(Hex.string(red.bytes) == "46 64 AA 10 D0 00 00 00 4E 2A 2A 2A 2A 2A 2A 08 46 69 69 64 6F 2A")
        let regs = def.decodeRegisters(start: 0xD0, data: o2.frames[0].payload)
        #expect(regs.first { $0.name == "code_string" }?.value == .hidden)
        #expect(regs.first { $0.name == "ride_time_s" }?.value == .integer(78))
        #expect(regs.first { $0.name == "name_length" }?.value == .integer(8))
    }

    @Test func splitInsideTheCode() {
        // Byte-at-a-time: every chunk boundary, including inside the code.
        var r = reassembler()
        var frames: [FiidoFrame] = []
        for b in sensitiveFrame {
            let o = r.ingest([b])
            #expect(o.chunkSize == 1 && o.dropped.isEmpty)
            frames += o.frames
        }
        #expect(frames.count == 1)
        let red = def.redact(frames[0])
        #expect(!red.hex.contains("31 32"))
        #expect(red.bytes.filter { $0 == 0x2A }.count == 7)
    }

    @Test func garbageAndBadChecksum() {
        var r = reassembler()
        let good = Hex.bytes("46 64 AA 01 27 A0 0E")!
        let bad = Hex.bytes("46 64 AA 01 27 A0 0F")!
        let o = r.ingest([0x01, 0x02, 0x46] + good + bad)
        #expect(o.frames.count == 2)
        #expect(o.frames[0].checksumOK)
        #expect(!o.frames[1].checksumOK)
        #expect(o.dropped == [3])
        // A bad-checksum frame is masked whole: its address byte may be the corrupt one.
        #expect(def.redact(o.frames[1]).hex == "46 64 AA 01 27 2A 2A")
        #expect(def.redact(o.frames[0]).hex == "46 64 AA 01 27 A0 0E")
    }

    @Test func staleFrameDropped() {
        var r = reassembler()
        let t0 = Date()
        _ = r.ingest([0x46, 0x64, 0xAA, 0x05, 0x27], at: t0)
        let o = r.ingest(Hex.bytes("46 64 AA 01 27 A0 0E")!, at: t0.addingTimeInterval(5))
        #expect(o.frames.count == 1)
        #expect(o.dropped == [5])
    }
}

@Suite struct LogTests {
    let def = try! ProtocolLoader.bundled()

    @Test func pythonCompatibleLines() {
        let log = SessionLog(directory: nil, clock: { Date(timeIntervalSince1970: 1_762_000_000.123456) })
        log.mark("horn pressed")
        log.write("tx", [("char", .string(fdWrite)), ("hex", .string("46 64 55 01 27 51")), ("reason", .string("regread 0x27+1"))])
        log.write("x", [("s", .string("é\"\n")), ("n", .null), ("d", .double(2.0)), ("i", .int(3))])
        let l = log.recentLines
        #expect(l[0] == #"{"t": 1762000000.1235, "event": "mark", "label": "horn pressed"}"#)
        #expect(l[1] == #"{"t": 1762000000.1235, "event": "tx", "char": "00010203-0405-0607-0809-0a0b0c0dffe2", "hex": "46 64 55 01 27 51", "reason": "regread 0x27+1"}"#)
        #expect(l[2] == #"{"t": 1762000000.1235, "event": "x", "s": "\u00e9\"\n", "n": null, "d": 2.0, "i": 3}"#)
    }

    @Test func filesAndRotation() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("openfiido-test-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let log = SessionLog(directory: dir, maxFileBytes: 400)
        log.startSession(kind: "sim")
        for i in 0 ..< 20 { log.mark("marker number \(i)") }
        log.close()
        let files = log.sessionFiles
        #expect(files.count > 1)
        #expect(files[0].lastPathComponent.hasSuffix("-sim.jsonl"))
        #expect(files[1].lastPathComponent.hasSuffix("-sim.2.jsonl"))
        let text = try files.map { try String(contentsOf: $0, encoding: .utf8) }.joined()
        #expect(text.split(separator: "\n").count == 20)
        // Every line parses as JSON with t and event.
        for line in text.split(separator: "\n") {
            let v = try JSONValue.parse(String(line))
            #expect(v["t"]?.doubleValue != nil)
            #expect(v["event"]?.stringValue == "mark")
        }
        let out = dir.appendingPathComponent("export.jsonl")
        try SessionLog.exportJSONL(files, to: out)
        #expect(try String(contentsOf: out, encoding: .utf8).split(separator: "\n").count == 20)
        let csvURL = dir.appendingPathComponent("export.csv")
        try SessionLog.exportCSV(files, definition: def, to: csvURL)
        let csv = try String(contentsOf: csvURL, encoding: .utf8)
        #expect(csv.hasPrefix("t,time,event,address,register,value,unit,raw\n"))
        #expect(csv.contains(",mark,,,marker number 3,,"))
    }

    @Test func csvOfDecodedValues() async throws {
        let rig = try await Rig.connected()
        _ = try await rig.connection.query("read_status")
        let csv = SessionLog.csv(lines: rig.log.recentLines, definition: rig.def)
        #expect(csv.contains(",rx,0x24,battery_pct,90,%,5A"))
        #expect(csv.contains(",rx,0x27,state,0xA0,,A0"))
    }
}

@Suite struct ProtocolFileTests {
    @Test func bundledJSONLoads() throws {
        let def = try ProtocolLoader.bundled()
        #expect(def.registers.count > 50)
        #expect(def.register(at: 0x27)?.name == "state")
        #expect(def.registerSpace.maxRead == 0x35)
        #expect(def.registerSpace.writeTypes == [0xAA, 0xFF])
        #expect(def.sensitiveAddresses == SafetyFloors.sensitiveAddresses)
        #expect(def.primaryChannel?.write == fdWrite)
        #expect(def.warnings.isEmpty, "\(def.warnings)")
        #expect(def.register(at: 0x2B)?.closedBitMask == 0x40)
        #expect(def.matchesDevice(name: "Fiido_T2"))
        #expect(!def.matchesDevice(name: "Fiido_S3"))
        // Experimental additions carry status/src/note.
        for c in def.commands where c.status == "experimental" {
            #expect(c.source != nil && c.note != nil, "\(c.name)")
        }
    }

    /// The bundled JSON must match a fresh conversion of protocol/fiido.yaml (skipped without uv).
    @Test func bundledJSONIsFresh() throws {
        let here = URL(fileURLWithPath: #filePath)
        let root = here.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let yaml = root.appendingPathComponent("protocol/fiido.yaml")
        guard FileManager.default.fileExists(atPath: yaml.path),
              let data = try? YAMLConverter.convert(yaml) else { return }
        let fresh = try JSONValue.parse(data)
        let bundled = try JSONValue.parse(Data(contentsOf: try #require(ProtocolLoader.bundledURL())))
        #expect(fresh == bundled, "fiido.json is stale: run app/build.sh protocol")
    }

    @Test func hexKeysAndT2Values() throws {
        let json = #"{"name": "t", "channels": {"fd": {"service": "ffe0", "notify": "ffe1", "write": "ffe2"}}, "register_space": {"read": {"type": 85}, "reply_match": {"type": 170}, "write_types": [170]}, "registers": {"39": {"name": "a", "type": "u8", "t2": 160}, "0x28": {"name": "b", "type": "u16be", "scale": 0.1, "t2": 25.5}, "0x30": {"name": "c", "type": "ascii", "size": 4, "t2": "AB"}, "0x40": {"name": "d", "type": "hex", "size": 2, "t2": "01 02"}}}"#
        let def = try ProtocolLoader.load(jsonData: Data(json.utf8))
        #expect(def.register(at: 0x27)?.t2Bytes == [0xA0])
        #expect(def.register(at: 0x28)?.t2Bytes == [0x00, 0xFF])
        #expect(def.register(at: 0x28)?.t2Value == .number(25.5))
        #expect(def.register(at: 0x30)?.t2Bytes == [0x41, 0x42, 0, 0])
        #expect(def.register(at: 0x40)?.t2Bytes == [1, 2])
    }
}

@Suite struct SessionTests {
    @MainActor @Test func simulatorSessionPollsAndSends() async throws {
        let s = try FiidoSession(transport: .simulator, logDirectory: nil)
        #expect(s.allowRestricted == false)
        s.pollerConfiguration.interval = .milliseconds(200)
        s.pollerConfiguration.readAllOnConnect = false
        await s.connectSimulator()
        #expect(s.connectionState.isConnected)
        for _ in 0 ..< 50 where s.snapshot.batteryPercent == nil { try await Task.sleep(for: .milliseconds(50)) }
        #expect(s.snapshot.batteryPercent == 90)
        #expect(s.snapshot.speedLimitFlag == true)
        #expect(s.history["battery_pct"].count >= 1)
        let r = try await s.send("set_assist", arguments: ["level": 2]) { _ in true }
        #expect(r.outcome == .tookEffect)
        #expect(s.commandHistory.count == 1)
        let closed = try #require(s.definition.command(named: "bike_guard_on"))
        if case .closed = s.availability(of: closed) {} else { Issue.record("bike_guard_on should be closed") }
        #expect(!s.commands.contains { $0.name == "bike_guard_on" })
        let sl = try #require(s.definition.command(named: "speed_limit"))
        #expect(s.availability(of: sl) == .needsRestrictedSwitch("legal"))
        s.mark("test marker")
        #expect(s.log.recentLines.last?.contains("test marker") == true)
        await s.disconnect()
        #expect(s.connectionState == .disconnected)
    }

    @MainActor @Test func scanShowsFiidoFirst() async throws {
        let s = try FiidoSession(transport: .simulator, logDirectory: nil)
        s.scanFilter.fiidoOnly = false
        s.startScan()
        for _ in 0 ..< 40 where s.devices.count < 2 { try await Task.sleep(for: .milliseconds(50)) }
        s.stopScan()
        #expect(s.devices.count == 2)
        #expect(s.devices.first?.isFiido == true)
        s.scanFilter.fiidoOnly = true
        #expect(s.devices.count == 1)
        s.scanFilter.fiidoOnly = false
        s.scanFilter.minimumRSSI = -70
        #expect(s.devices.count == 1)
    }
}
