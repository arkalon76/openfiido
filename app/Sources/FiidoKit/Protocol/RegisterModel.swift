import Foundation

/// A decoded register value.
public enum RegisterValue: Sendable, Equatable, Hashable {
    /// Plain integer (no scale).
    case integer(Int)
    /// Scaled number (`scale:`/`add:`), rounded to 4 decimals like the scanner.
    case number(Double)
    /// `enum:` value with its label (`unknown(n)` when the value is not listed).
    case label(raw: Int, String)
    /// `bits:` register: each named bit, plus the raw byte.
    case flags([FlagValue], raw: UInt8)
    /// `ascii` string (up to the first NUL).
    case text(String)
    /// `hex` blob.
    case hex(String)
    /// `sensitive: true`. The bytes are never decoded.
    case hidden

    public struct FlagValue: Sendable, Hashable {
        public let bit: Int
        public let name: String
        public let isSet: Bool
    }

    /// Number for charts and range checks (nil for text, hex, flags, hidden).
    public var doubleValue: Double? {
        switch self {
        case let .integer(i): return Double(i)
        case let .number(d): return d
        case let .label(raw, _): return Double(raw)
        default: return nil
        }
    }

    public func flag(_ name: String) -> Bool? {
        if case let .flags(f, _) = self { return f.first { $0.name == name }?.isSet }
        return nil
    }

    /// Short human-readable form.
    public var display: String {
        switch self {
        case let .integer(i): return String(i)
        case let .number(d): return JSONValue.formatDouble(d)
        case let .label(_, s): return s
        case let .flags(f, raw):
            let on = f.filter(\.isSet).map(\.name)
            return "0x\(Hex.byte(raw))" + (on.isEmpty ? "" : " " + on.joined(separator: "|"))
        case let .text(s): return s
        case let .hex(s): return s
        case .hidden: return "<hidden>"
        }
    }

    /// The scanner's log/JSON form (`decode_register()` output).
    public var jsonValue: JSONValue {
        switch self {
        case let .integer(i): return .int(i)
        case let .number(d): return .double(d)
        case let .label(_, s): return .string(s)
        case let .flags(f, raw): return .object(f.map { ($0.name, .bool($0.isSet)) } + [("raw", .string("0x\(Hex.byte(raw))"))])
        case let .text(s): return .string(s)
        case let .hex(s): return .string(s)
        case .hidden: return .string("<hidden>")
        }
    }
}

/// One register decoded from a reply.
public struct DecodedRegister: Sendable, Identifiable, Hashable {
    public var id: Int { definition.address }
    public let definition: RegisterDefinition
    public let value: RegisterValue
    /// Raw bytes of this register. Empty for sensitive registers.
    public let raw: [UInt8]
    /// nil when the register has no `range:` or the value is not a number.
    public let inRange: Bool?
    /// Offsets into ``raw`` that fall on a sensitive address (``SafetyFloors``) and were
    /// masked to 0x2A. A register that only partly overlaps a sensitive area keeps its other
    /// bytes visible.
    public var masked: Set<Int> = []

    /// ``raw`` for display, with masked bytes as `**`.
    public var rawDisplay: String {
        raw.enumerated().map { masked.contains($0.offset) ? "**" : Hex.byte($0.element) }.joined(separator: " ")
    }

    public var name: String { definition.name }
    public var address: Int { definition.address }
}

extension RegisterDefinition {
    /// Decode the register's bytes, like the scanner's `decode_register()`.
    public func decode(_ data: [UInt8]) -> RegisterValue? {
        if isSensitive { return .hidden }
        if type == .bits {
            guard let v = data.first else { return nil }
            return .flags(bits.map { .init(bit: $0.bit, name: $0.name, isSet: (v >> UInt8($0.bit & 7)) & 1 == 1) }, raw: v)
        }
        switch type {
        case .ascii:
            let s = Array(data.prefix(size))
            let upToNul = s.prefix { $0 != 0 }
            return .text(String(upToNul.map { $0 < 0x80 ? Character(UnicodeScalar($0)) : "\u{FFFD}" }))
        case .hex:
            return .hex(Hex.string(data.prefix(size)))
        default:
            guard let n = type.fixedSize, data.count >= n else { return nil }
            var bytes = Array(data.prefix(n))
            if type.isLittleEndian { bytes.reverse() }
            var u: UInt64 = 0
            for b in bytes { u = (u << 8) | UInt64(b) }
            var v = Int64(bitPattern: u)
            if type.isSigned, n < 8, u & (1 << UInt64(n * 8 - 1)) != 0 { v -= Int64(1) << Int64(n * 8) }
            let iv = Int(v)
            if !enumLabels.isEmpty { return .label(raw: iv, enumLabels[iv] ?? "unknown(\(iv))") }
            if scale != nil || offset != nil {
                let d = Double(iv) * (scale ?? 1) + (offset ?? 0)
                return .number((d * 10000).rounded() / 10000)
            }
            return .integer(iv)
        }
    }

    /// Range check against `range:` (nil if not applicable).
    public func inRange(_ value: RegisterValue) -> Bool? {
        guard let range, let d = value.doubleValue else { return nil }
        if case .label = value { return nil }
        return range.contains(d)
    }

    /// Encode a value to this register's bytes (used for t2 seeds and raw-write helpers).
    /// Numbers are unscaled with `scale:`/`add:`.
    public func encode(_ value: JSONValue) -> [UInt8]? {
        switch type {
        case .hex:
            guard let s = value.textValue, let b = Hex.bytes(s) else { return nil }
            return Array(b.prefix(size)) + Array(repeating: 0, count: max(0, size - b.count))
        case .ascii:
            guard let s = value.textValue else { return nil }
            let b = Array(s.utf8.prefix(size))
            return b + Array(repeating: 0, count: size - b.count)
        case .bits:
            guard let i = value.intValue, (0 ... 255).contains(i) else { return nil }
            return [UInt8(i)]
        default:
            guard let d = value.doubleValue, d.isFinite, let n = type.fixedSize else { return nil }
            let s = scale ?? 1
            guard s.isFinite, s != 0 else { return nil }
            let scaled = ((d - (offset ?? 0)) / s).rounded()
            // Int(exactly:) refuses NaN, infinities and values outside Int64.
            guard scaled.isFinite, let rawValue = Int64(exactly: scaled) else { return nil }
            // Must fit the register's width (signed or unsigned).
            if n < 8 {
                let bits = Int64(n * 8)
                let lo: Int64 = type.isSigned ? -(Int64(1) << (bits - 1)) : 0
                let hi: Int64 = type.isSigned ? (Int64(1) << (bits - 1)) - 1 : (Int64(1) << bits) - 1
                guard (lo ... hi).contains(rawValue) else { return nil }
            }
            let u = UInt64(bitPattern: rawValue)
            let be = (0 ..< n).map { UInt8(truncatingIfNeeded: u >> (8 * UInt64(n - 1 - $0))) }
            return type.isLittleEndian ? be.reversed() : be
        }
    }

    /// The `t2:` reference value as bytes, if the file has one.
    public var t2Bytes: [UInt8]? { t2.flatMap { encode($0) } }

    /// The `t2:` reference value decoded for display.
    public var t2Value: RegisterValue? { t2Bytes.flatMap { decode($0) } }
}

extension ProtocolDefinition {
    /// Is this a register reply (`AA` from the bike)? Returns (start address, payload).
    public func registerReply(_ f: FiidoFrame) -> (start: Int, data: [UInt8])? {
        guard f.type == registerSpace.replyType else { return nil }
        return (Int(f.address), f.payload)
    }

    /// Decode every documented register fully inside a register reply, in address order.
    public func decodeRegisters(start: Int, data: [UInt8]) -> [DecodedRegister] {
        registers.compactMap { r in
            guard start <= r.address, r.address + r.size <= start + data.count else { return nil }
            let slice = Array(data[(r.address - start) ..< (r.address - start + r.size)])
            return decodeRegister(r, bytes: slice)
        }
    }

    /// Decodes one register from its bytes, masking those on ``sensitiveAddresses``.
    /// A `sensitive: true` register is `.hidden` with no raw bytes. A register that only
    /// partly overlaps a sensitive area (e.g. the handshake block over the companion MAC)
    /// shows its other bytes: a `hex` register as hex with `**` for the masked bytes, any other
    /// type as `.hidden`; ``DecodedRegister/raw`` holds 0x2A at the masked offsets.
    public func decodeRegister(_ r: RegisterDefinition, bytes: [UInt8]) -> DecodedRegister? {
        if r.isSensitive { return DecodedRegister(definition: r, value: .hidden, raw: [], inRange: nil) }
        let sens = sensitiveAddresses
        let masked = Set((0 ..< bytes.count).filter { sens.contains(r.address + $0) || r.address + $0 > 0xFF })
        guard !masked.isEmpty else {
            guard let v = r.decode(bytes) else { return nil }
            return DecodedRegister(definition: r, value: v, raw: bytes, inRange: r.inRange(v))
        }
        let raw = bytes.enumerated().map { masked.contains($0.offset) ? 0x2A : $0.element }
        let value: RegisterValue = r.type == .hex
            ? .hex(raw.prefix(r.size).enumerated().map { masked.contains($0.offset) ? "**" : Hex.byte($0.element) }.joined(separator: " "))
            : .hidden
        var d = DecodedRegister(definition: r, value: value, raw: raw, inRange: nil)
        d.masked = masked
        return d
    }

    /// Copy of a frame with the bytes of `sensitive` registers set to `*` (0x2A), like the
    /// scanner's `redact()`. Whenever a byte is masked the checksum is masked too: the checksum
    /// is the XOR of the frame, so leaving it would give the hidden byte back.
    ///
    /// A non-read frame with a bad checksum has its whole payload and checksum masked: its
    /// address byte may itself be corrupt, so which bytes are sensitive cannot be known.
    /// A frame whose payload runs past 0xFF (address + i ≥ 0x100) is out of the register space;
    /// the bike may wrap it to 0x00, so its whole payload and checksum are masked too.
    /// Read requests (no data) are returned unchanged.
    public func redact(_ f: FiidoFrame) -> FiidoFrame {
        guard f.type != registerSpace.readType else { return f }
        let h = framing.headerLength
        var bytes = f.bytes
        var payload = f.payload
        var changed = false
        let wraps = Int(f.address) + payload.count > 0x100
        let maskAll = !f.checksumOK || wraps
        for i in 0 ..< payload.count where maskAll || sensitiveAddresses.contains(Int(f.address) + i) {
            payload[i] = 0x2A
            if h + i < bytes.count { bytes[h + i] = 0x2A }
            changed = true
        }
        var checksum = f.checksum
        if changed || maskAll {
            checksum = 0x2A
            if let last = bytes.indices.last, last >= h { bytes[last] = 0x2A }
        }
        guard changed || checksum != f.checksum else { return f }
        return FiidoFrame(type: f.type, count: f.count, address: f.address, payload: payload, checksum: checksum,
                          bytes: bytes, checksumOK: f.checksumOK)
    }

    /// True if the frame's payload touches a sensitive register.
    public func touchesSensitive(_ f: FiidoFrame) -> Bool {
        guard f.type != registerSpace.readType else { return false }
        let sens = sensitiveAddresses
        if Int(f.address) + f.payload.count > 0x100 { return true }
        return (0 ..< f.payload.count).contains { sens.contains(Int(f.address) + $0) }
    }
}
