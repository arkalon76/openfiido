import Foundation

/// The Fiido protocol as described by `protocol/fiido.yaml`.
///
/// Every register, command, channel and safety list comes from that file (shipped
/// as `fiido.json`, or loaded at runtime with ``ProtocolLoader``). FiidoKit keeps
/// no register or command tables of its own, except the built-in ``SafetyFloors``
/// (sensitive, closed and restricted areas, frame header and write types) that a loaded
/// file can add to but never remove.
public struct ProtocolDefinition: Sendable {
    public let name: String
    public let version: String
    /// Where the definition was loaded from (nil for an in-memory definition).
    public let source: URL?
    /// The whole file, for fields FiidoKit does not model.
    public let raw: JSONValue
    public let device: DeviceMatch
    /// Primary channels (`channels:`), in file order. The first is the main one.
    public let channels: [Channel]
    /// Alternative profiles (`alt_channels:`), e.g. the Fiido Air.
    public let alternativeChannels: [Channel]
    public let framing: FrameCodec
    public let registerSpace: RegisterSpace
    /// Registers sorted by address.
    public let registers: [RegisterDefinition]
    /// Commands in file order.
    public let commands: [CommandDefinition]
    /// Extra deny lists from the file's `safety:` section (normalised UUIDs).
    public let forbiddenServices: Set<String>
    public let forbiddenCharacteristics: Set<String>
    public let mock: MockDefinition?
    /// Problems found while loading that did not stop the load.
    public let warnings: [String]

    public var primaryChannel: Channel? { channels.first }
    public var allChannels: [Channel] { channels + alternativeChannels }

    public func register(at address: Int) -> RegisterDefinition? {
        registers.first { $0.address == address }
    }

    public func register(named name: String) -> RegisterDefinition? {
        registers.first { $0.name == name }
    }

    /// The register whose byte range covers `address`.
    public func register(covering address: Int) -> RegisterDefinition? {
        registers.first { $0.byteRange.contains(address) }
    }

    public func command(named name: String) -> CommandDefinition? {
        commands.first { $0.name == name }
    }

    /// Bytes that are masked everywhere: those of `sensitive: true` registers in the file, plus
    /// ``SafetyFloors/sensitiveAddresses`` (0x09-0x0E companion MAC, 0xD4-0xD9 code).
    public let sensitiveAddresses: Set<Int>

    /// True for the protocol bundled with the app; false after loading another file. The GUI
    /// shows a "custom protocol" warning when false.
    public internal(set) var isBundled = false

    func markedBundled() -> ProtocolDefinition {
        var d = self
        d.isBundled = true
        return d
    }

    /// Does an advertisement look like a Fiido bike? (`device.name_patterns`, or the advertised service.)
    public func matchesDevice(name: String?, advertisedServices: [String] = []) -> Bool {
        if let svc = device.advertisedService, advertisedServices.map(BLEUUID.normalize).contains(svc) { return true }
        guard let name, !name.isEmpty else { return false }
        // Case-sensitive on purpose (the scanner uses re.I): with re.I, "^FIIDO" also matches
        // "Fiido_S3", the Fiido watch that "^Fiido_(?!S3)" is written to exclude.
        // Compiled once per definition (``DeviceMatch/nameRegexes``).
        return device.nameRegexes.contains { re in
            re.firstMatch(in: name, range: NSRange(name.startIndex..., in: name)) != nil
        }
    }
}

// MARK: - Parts

public struct DeviceMatch: Sendable {
    public let namePatterns: [String]
    public let advertisedService: String?
    public let manufacturerID: Int?
    public let pairing: String?
    /// ``namePatterns`` compiled once (invalid ones left out).
    let nameRegexes: [NSRegularExpression]

    init(namePatterns: [String], advertisedService: String?, manufacturerID: Int?, pairing: String?) {
        self.namePatterns = namePatterns
        self.advertisedService = advertisedService
        self.manufacturerID = manufacturerID
        self.pairing = pairing
        nameRegexes = namePatterns.compactMap { try? NSRegularExpression(pattern: $0) }
    }
}

public struct Channel: Sendable, Hashable {
    public let name: String
    public let service: String
    public let notify: String?
    public let write: String?
    public let writeWithResponse: Bool
}

public struct RegisterSpace: Sendable {
    /// Read request frame type (0x55).
    public let readType: UInt8
    /// Register reply frame type (0xAA).
    public let replyType: UInt8
    /// Largest read in one request (`max_read`, 0x35).
    public let maxRead: Int
    /// Documented write frame types (`write_types`: 0xAA, 0xFF).
    public let writeTypes: [UInt8]
}

public enum RegisterStatus: String, Sendable {
    case verifiedT2 = "verified-t2"
    case documented
    case experimental
    case closed
    case unknown
    /// No status in the file.
    case unspecified
}

public enum RegisterType: String, Sendable {
    case u8, i8, u16le, u16be, i16le, i16be, u24le, u24be, u32le, u32be, i32le, i32be
    case ascii, hex, bits

    var fixedSize: Int? {
        switch self {
        case .u8, .i8, .bits: return 1
        case .u16le, .u16be, .i16le, .i16be: return 2
        case .u24le, .u24be: return 3
        case .u32le, .u32be, .i32le, .i32be: return 4
        case .ascii, .hex: return nil
        }
    }

    var isSigned: Bool { [.i8, .i16le, .i16be, .i32le, .i32be].contains(self) }
    var isLittleEndian: Bool { rawValue.hasSuffix("le") }
}

public struct RegisterBit: Sendable, Hashable {
    public let bit: Int
    public let name: String
}

public struct RegisterDefinition: Sendable, Identifiable, Hashable {
    public var id: Int { address }
    public let address: Int
    public let name: String
    public let type: RegisterType
    public let size: Int
    public let scale: Double?
    public let offset: Double?
    public let unit: String?
    public let range: ClosedRange<Double>?
    /// `enum:` raw value → label.
    public let enumLabels: [Int: String]
    /// `bits:` in file order (high bit first).
    public let bits: [RegisterBit]
    /// Bits that writes must leave unchanged (`closed_bits:`, e.g. 0x2B bit 6 Bike Guard).
    public internal(set) var closedBits: [Int]
    public internal(set) var status: RegisterStatus
    public let confidence: String?
    public let source: String?
    public let note: String?
    /// The value read from the owner's T2 (`t2:`), as written in the file.
    public let t2: JSONValue?
    /// `sensitive: true` in the file: never shown, logged or written. A register that only
    /// overlaps ``SafetyFloors/sensitiveAddresses`` is not marked; its floor bytes are masked.
    public internal(set) var isSensitive: Bool
    /// `counter: true`: counts up by itself (ride time).
    public let isCounter: Bool

    public var byteRange: Range<Int> { address ..< address + size }
    public var closedBitMask: UInt8 { closedBits.reduce(0) { $0 | UInt8(1 << ($1 & 7)) } }
    public var isClosed: Bool { status == .closed }
    public var isNumeric: Bool { type != .ascii && type != .hex && type != .bits && enumLabels.isEmpty }

    public static func == (a: Self, b: Self) -> Bool { a.address == b.address && a.name == b.name }
    public func hash(into h: inout Hasher) { h.combine(address); h.combine(name) }
}

public enum CommandKind: Sendable, Hashable {
    case query, set, action
    case ota, firmware, pairing, factoryReset
    case other(String)

    init(_ s: String?) {
        switch s ?? "" {
        case "query": self = .query
        case "set": self = .set
        case "action": self = .action
        case "ota": self = .ota
        case "firmware": self = .firmware
        case "pairing": self = .pairing
        case "factory_reset": self = .factoryReset
        default: self = .other(s ?? "")
        }
    }

    public var name: String {
        switch self {
        case .query: return "query"
        case .set: return "set"
        case .action: return "action"
        case .ota: return "ota"
        case .firmware: return "firmware"
        case .pairing: return "pairing"
        case .factoryReset: return "factory_reset"
        case let .other(s): return s
        }
    }

    /// Kinds that are never sent, whatever else the file says.
    public var isForbidden: Bool {
        switch self {
        case .ota, .firmware, .pairing, .factoryReset: return true
        default: return false
        }
    }
}

public struct FrameTemplate: Sendable, Hashable {
    public let type: UInt8
    /// Fixed `n` (reads: bytes requested). Nil for writes, where n = payload length.
    public let count: UInt8?
    public let address: UInt8?
}

public struct ReadModifyWrite: Sendable, Hashable {
    public let set: UInt8
    public let clear: UInt8

    public func apply(to current: UInt8) -> UInt8 { (current | set) & ~clear }
}

public struct CommandParameter: Sendable, Hashable {
    public let name: String
    public let type: RegisterType
    public let min: Int?
    public let max: Int?
    public let scale: Double?
    /// Allowed raw values → label (when the file lists an `enum:`).
    public let enumLabels: [Int: String]
    public let defaultValue: Int?
}

public struct CommandDefinition: Sendable, Identifiable, Hashable {
    public var id: String { name }
    public let name: String
    public let kind: CommandKind
    public let status: String?
    public let summary: String?
    public let frame: FrameTemplate?
    /// Fixed payload (`payload:`).
    public let payload: [UInt8]?
    /// The file gave a whole fixed frame (`raw:`). The app never sends those: such a command
    /// is closed (``isClosed``).
    public let hasRawFrame: Bool
    public let rmw: ReadModifyWrite?
    public let params: [CommandParameter]
    /// Reply match (`response.match`) and timeout in seconds.
    public let responseMatch: [String: Int]
    public let timeout: Double?
    /// `restricted:` reason (e.g. "legal"). Needs the allow-restricted switch and a confirmation.
    public let restricted: String?
    /// `closed: true` in the file.
    public let closedFlag: Bool
    public let example: [UInt8]?
    public let source: String?
    public let note: String?
    public let confidence: String?

    /// Closed commands are never sent: `closed: true`, `status: closed`, or an ota/firmware/pairing/factory_reset kind.
    public var isClosed: Bool { closedFlag || status == "closed" || kind.isForbidden || hasRawFrame }
    public var isRestricted: Bool { restricted != nil }
    public var isQuery: Bool { kind == .query }
    public var targetAddress: Int? { frame?.address.map(Int.init) }

    public static func == (a: Self, b: Self) -> Bool { a.name == b.name }
    public func hash(into h: inout Hasher) { h.combine(name) }
}

public struct MockDefinition: Sendable {
    public struct Characteristic: Sendable {
        public let uuid: String
        public let properties: [String]
        public let value: [UInt8]?
        public let handle: Int?
    }

    public struct Service: Sendable {
        public let uuid: String
        public let characteristics: [Characteristic]
    }

    public let name: String
    public let services: [Service]
    public let notify: String?
    public let chunkSize: Int
    public let seedFrames: [[UInt8]]
    public let ticking: [Int]
}

// MARK: - Parsing

public enum ProtocolError: Error, LocalizedError, Sendable {
    case invalid(String)
    case conversionUnavailable(String)
    case conversionFailed(String)

    public var errorDescription: String? {
        switch self {
        case let .invalid(s): return "Protocol file is invalid: \(s)"
        case let .conversionUnavailable(s): return "Cannot read YAML here: \(s)"
        case let .conversionFailed(s): return "YAML conversion failed: \(s)"
        }
    }
}

extension ProtocolDefinition {
    /// Builds a definition from the JSON form of fiido.yaml.
    public init(json: JSONValue, source: URL? = nil) throws {
        guard json.objectPairs != nil else { throw ProtocolError.invalid("top level is not a mapping") }
        var warnings: [String] = []
        raw = json
        self.source = source
        name = json["name"]?.textValue ?? source?.deletingPathExtension().lastPathComponent ?? "protocol"
        version = json["version"]?.textValue ?? "?"

        let dev = json["device"]
        let patterns = dev?["name_patterns"]?.arrayValue?.compactMap(\.stringValue) ?? []
        for p in patterns where (try? NSRegularExpression(pattern: p)) == nil {
            warnings.append("device name pattern \(p) is not a valid regex; ignored")
        }
        device = DeviceMatch(
            namePatterns: patterns,
            advertisedService: dev?["advertised_service"]?.stringValue.map(BLEUUID.normalize),
            manufacturerID: dev?["manufacturer_id"]?.intValue,
            pairing: dev?["pairing"]?.textValue
        )

        func channels(_ v: JSONValue?) -> [Channel] {
            (v?.objectPairs ?? []).compactMap { name, c in
                guard let svc = c["service"]?.stringValue else { return nil }
                return Channel(
                    name: name,
                    service: BLEUUID.normalize(svc),
                    notify: c["notify"]?.stringValue.map(BLEUUID.normalize),
                    write: c["write"]?.stringValue.map(BLEUUID.normalize),
                    writeWithResponse: c["write_response"]?.boolValue ?? false
                )
            }
        }
        self.channels = channels(json["channels"])
        alternativeChannels = channels(json["alt_channels"])
        if self.channels.isEmpty { throw ProtocolError.invalid("no channels") }

        // Framing: header constant from the file; the rest of the Fd layout is the codec.
        var header: [UInt8] = [0x46, 0x64]
        if let first = json["framing"]?["parts"]?.arrayValue?.first, let c = first["const"]?.stringValue, let b = Hex.bytes(c) {
            header = b
        } else {
            warnings.append("framing.parts[0].const missing; using 46 64")
        }
        guard header == SafetyFloors.header else {
            throw ProtocolError.invalid("framing header \(Hex.string(header)) is not 46 64 (safety floor)")
        }

        let rs = json["register_space"]
        guard let readType = rs?["read"]?["type"]?.intValue, let replyType = rs?["reply_match"]?["type"]?.intValue else {
            throw ProtocolError.invalid("register_space.read.type / reply_match.type missing")
        }
        guard readType == Int(SafetyFloors.readType), replyType == Int(SafetyFloors.replyType) else {
            throw ProtocolError.invalid("register_space read/reply types must be 0x55/0xAA (safety floor)")
        }
        let fileWriteTypes = (rs?["write_types"]?.arrayValue ?? []).compactMap { $0.intValue.map { UInt8(truncatingIfNeeded: $0) } }
        for t in fileWriteTypes where !SafetyFloors.writeTypes.contains(t) {
            warnings.append("write type \(Hex.address(Int(t))) is not AA/FF; ignored (safety floor)")
        }
        registerSpace = RegisterSpace(
            readType: UInt8(truncatingIfNeeded: readType),
            replyType: UInt8(truncatingIfNeeded: replyType),
            maxRead: max(1, min(0x35, rs?["max_read"]?.intValue ?? 0x10)),
            writeTypes: fileWriteTypes.filter { SafetyFloors.writeTypes.contains($0) }
        )
        framing = FrameCodec(header: header, readType: registerSpace.readType)

        var regs: [RegisterDefinition] = []
        for (key, r) in json["registers"]?.objectPairs ?? [] {
            guard let addr = JSONValue.parseInt(key), (0 ... 0xFF).contains(addr) else {
                warnings.append("register key \(key) is not an address 0x00-0xFF; skipped")
                continue
            }
            do { regs.append(try RegisterDefinition(address: addr, json: r)) } catch {
                warnings.append("register \(key): \(error)")
            }
        }
        // Safety floors: a file can add sensitive/closed areas, never remove the built-in ones.
        // A register that only overlaps the floor is not hidden whole: just the floor bytes are
        // masked (``decodeRegister(_:bytes:)``, ``redact(_:)``).
        let sensitive = Set(regs.filter(\.isSensitive).flatMap { Array($0.byteRange) }).union(SafetyFloors.sensitiveAddresses)
        for i in regs.indices {
            if SafetyFloors.closedAddresses.contains(regs[i].address), regs[i].status != .closed {
                regs[i].status = .closed
            }
            if let bits = SafetyFloors.closedBits[regs[i].address] {
                for b in 0 ..< 8 where bits & (1 << b) != 0 && !regs[i].closedBits.contains(b) { regs[i].closedBits.append(b) }
            }
        }
        sensitiveAddresses = sensitive
        registers = regs.sorted { $0.address < $1.address }

        var cmds: [CommandDefinition] = []
        for (key, c) in json["commands"]?.objectPairs ?? [] {
            do { cmds.append(try CommandDefinition(name: key, json: c)) } catch {
                warnings.append("command \(key): \(error)")
            }
        }
        commands = cmds

        let safety = json["safety"]
        forbiddenServices = Set((safety?["forbidden_services"]?.arrayValue ?? []).compactMap(\.stringValue).map(BLEUUID.normalize))
        forbiddenCharacteristics = Set((safety?["forbidden_characteristics"]?.arrayValue ?? []).compactMap(\.stringValue).map(BLEUUID.normalize))

        if let m = json["mock"] {
            let services: [MockDefinition.Service] = (m["services"]?.arrayValue ?? []).compactMap { s in
                guard let u = s["uuid"]?.textValue else { return nil }
                let chars: [MockDefinition.Characteristic] = (s["characteristics"]?.arrayValue ?? []).compactMap { c in
                    guard let cu = c["uuid"]?.textValue else { return nil }
                    var value: [UInt8]?
                    if let v = c["value"]?.textValue {
                        value = (c["text"]?.boolValue ?? false) ? Array(v.utf8) : Hex.bytes(v)
                    }
                    return .init(uuid: BLEUUID.normalize(cu), properties: c["properties"]?.arrayValue?.compactMap(\.stringValue) ?? ["read"],
                                 value: value, handle: c["handle"]?.intValue)
                }
                return .init(uuid: BLEUUID.normalize(u), characteristics: chars)
            }
            let rm = m["register_memory"]
            mock = MockDefinition(
                name: m["name"]?.textValue ?? "Fiido_MOCK",
                services: services,
                notify: rm?["notify"]?.stringValue.map(BLEUUID.normalize),
                chunkSize: rm?["mtu_chunk"]?.intValue ?? 244,
                seedFrames: (rm?["seed"]?.arrayValue ?? []).compactMap { $0.stringValue.flatMap(Hex.bytes) },
                ticking: (rm?["ticking"]?.arrayValue ?? []).compactMap(\.intValue)
            )
        } else {
            mock = nil
        }

        // Cross-checks.
        for c in cmds where c.hasRawFrame {
            warnings.append("command \(c.name) has a raw: frame; raw frames are never sent, so it is closed")
        }
        for c in cmds {
            if let f = c.frame, f.type != registerSpace.readType, !registerSpace.writeTypes.contains(f.type) {
                warnings.append("command \(c.name) uses frame type \(Hex.address(Int(f.type))), which is neither the read type nor a documented write type; it will be refused")
            }
        }
        self.warnings = warnings
    }
}

extension RegisterDefinition {
    init(address: Int, json r: JSONValue) throws {
        guard let name = r["name"]?.textValue else { throw ProtocolError.invalid("register without name") }
        self.address = address
        self.name = name
        let bits: [RegisterBit] = (r["bits"]?.objectPairs ?? []).compactMap { k, v in
            guard let b = JSONValue.parseInt(k), let n = v.textValue else { return nil }
            return RegisterBit(bit: b, name: n)
        }
        self.bits = bits
        if !bits.isEmpty {
            type = .bits
        } else {
            let t = r["type"]?.textValue ?? "u8"
            guard let rt = RegisterType(rawValue: t) else { throw ProtocolError.invalid("unknown type \(t)") }
            type = rt
        }
        let sz = r["size"]?.intValue ?? type.fixedSize ?? 1
        guard (1 ... 256).contains(sz) else { throw ProtocolError.invalid("size \(sz) is not 1...256") }
        guard address + sz <= 0x100 else {
            throw ProtocolError.invalid("size \(sz) at \(Hex.address(address)) runs past 0xFF")
        }
        size = sz
        scale = r["scale"]?.doubleValue.flatMap { $0.isFinite && $0 != 0 ? $0 : nil }
        offset = r["add"]?.doubleValue.flatMap { $0.isFinite ? $0 : nil }
        unit = r["unit"]?.textValue
        if let rg = r["range"]?.arrayValue, rg.count == 2, let lo = rg[0].doubleValue, let hi = rg[1].doubleValue, lo <= hi {
            range = lo ... hi
        } else {
            range = nil
        }
        var labels: [Int: String] = [:]
        for (k, v) in r["enum"]?.objectPairs ?? [] {
            if let key = JSONValue.parseInt(k), let label = v.textValue { labels[key] = label }
        }
        enumLabels = labels
        closedBits = (r["closed_bits"]?.arrayValue ?? []).compactMap(\.intValue)
        status = RegisterStatus(rawValue: r["status"]?.textValue ?? "") ?? .unspecified
        confidence = r["confidence"]?.textValue
        source = r["src"]?.textValue
        note = r["note"]?.textValue
        t2 = r["t2"]
        isSensitive = r["sensitive"]?.boolValue ?? false
        isCounter = r["counter"]?.boolValue ?? false
    }
}

extension CommandDefinition {
    init(name: String, json c: JSONValue) throws {
        self.name = name
        kind = CommandKind(c["kind"]?.textValue)
        status = c["status"]?.textValue
        summary = c["description"]?.textValue
        if let f = c["frame"] {
            guard let t = f["type"]?.intValue else { throw ProtocolError.invalid("frame without type") }
            frame = FrameTemplate(
                type: UInt8(truncatingIfNeeded: t),
                count: f["n"]?.intValue.map { UInt8(truncatingIfNeeded: $0) },
                address: f["addr"]?.intValue.map { UInt8(truncatingIfNeeded: $0) }
            )
        } else {
            frame = nil
        }
        if let p = c["payload"]?.textValue {
            guard let b = Hex.bytes(p) else { throw ProtocolError.invalid("bad payload hex \(p)") }
            payload = b
        } else {
            payload = nil
        }
        hasRawFrame = c["raw"] != nil
        if let m = c["rmw"] {
            rmw = ReadModifyWrite(set: UInt8(truncatingIfNeeded: m["set"]?.intValue ?? 0), clear: UInt8(truncatingIfNeeded: m["clear"]?.intValue ?? 0))
        } else {
            rmw = nil
        }
        params = try (c["params"]?.arrayValue ?? []).map { p in
            guard let n = p["name"]?.textValue else { throw ProtocolError.invalid("param without name") }
            let t = p["type"]?.textValue ?? "u8"
            guard let rt = RegisterType(rawValue: t), rt.fixedSize != nil, rt != .bits else { throw ProtocolError.invalid("param \(n): cannot encode type \(t)") }
            var labels: [Int: String] = [:]
            for (k, v) in p["enum"]?.objectPairs ?? [] {
                if let key = JSONValue.parseInt(k) { labels[key] = v.textValue ?? k }
            }
            return CommandParameter(name: n, type: rt, min: p["min"]?.intValue, max: p["max"]?.intValue, scale: p["scale"]?.doubleValue,
                                    enumLabels: labels, defaultValue: p["default"]?.intValue)
        }
        var match: [String: Int] = [:]
        for (k, v) in c["response"]?["match"]?.objectPairs ?? [] {
            if let i = v.intValue { match[k] = i }
        }
        responseMatch = match
        timeout = c["response"]?["timeout"]?.doubleValue.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
        restricted = c["restricted"].flatMap { v -> String? in
            if case let .bool(b) = v { return b ? "yes" : nil }
            return v.textValue
        }
        closedFlag = c["closed"]?.boolValue ?? false
        example = c["example"]?.textValue.flatMap(Hex.bytes)
        source = c["src"]?.textValue
        note = c["note"]?.textValue
        confidence = c["confidence"]?.textValue
    }
}
