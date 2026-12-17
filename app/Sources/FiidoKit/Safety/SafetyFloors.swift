import Foundation

/// Built-in safety rules that hold whatever protocol file is loaded. A file can add to
/// them (more sensitive registers, more closed areas, more restricted commands); it can
/// never remove them. Applied by ``ProtocolDefinition/init(json:source:)`` and
/// ``SafetyPolicy``.
public enum SafetyFloors {
    /// Frame header. A file with another header is refused.
    public static let header: [UInt8] = [0x46, 0x64]
    public static let readType: UInt8 = 0x55
    public static let replyType: UInt8 = 0xAA
    /// The only write frame types ever sent. Others in `write_types` are dropped.
    public static let writeTypes: Set<UInt8> = [0xAA, 0xFF]

    /// Masked everywhere: 0x09-0x0E (6-byte MAC of the proximity-unlock companion) and
    /// 0xD4-0xD9 (six-digit code).
    public static let sensitiveAddresses: Set<Int> = Set(0x09 ... 0x0E).union(0xD4 ... 0xD9)
    /// Never written: the companion MAC and the code.
    public static let closedAddresses: Set<Int> = Set(0x09 ... 0x0E).union(0xD4 ... 0xD9)
    /// Bits every write must leave unchanged: 0x2B bit 6 (bike guard).
    public static let closedBits: [Int: UInt8] = [0x2B: 0x40]

    /// Registers whose writes can be restricted (legal limits). Raw writes to them are always
    /// restricted.
    public static let restrictedAddresses: Set<Int> = [0x27, 0x2B, 0x2C, 0x3C, 0x52]

    /// Why writing `after` over `before` at `address` is restricted, or nil. `before == nil`
    /// (unknown) is treated as the worst case.
    ///
    /// - 0x27 bit 5 changes (speed-limit flag),
    /// - 0x2B bit 1 is cleared (throttle enabled) or bit 5 is set (double_speed),
    /// - 0x2C bit 7 changes (6 km/h PAS limit) or bit 6 is cleared (slow mode off),
    /// - any write to 0x3C (speed limit) or 0x52 (boost level).
    public static func restriction(address: Int, before: UInt8?, after: UInt8) -> String? {
        switch address {
        case 0x27:
            guard let before else { return "may change 0x27 bit 5 (speed-limit flag)" }
            return (before ^ after) & 0x20 != 0 ? "changes 0x27 bit 5 (speed-limit flag)" : nil
        case 0x2B:
            if after & 0x02 == 0 {
                guard let before else { return "may clear 0x2B bit 1 (enables the throttle)" }
                if before & 0x02 != 0 { return "clears 0x2B bit 1 (enables the throttle)" }
            }
            if after & 0x20 != 0 {
                guard let before else { return "may set 0x2B bit 5 (double_speed)" }
                if before & 0x20 == 0 { return "sets 0x2B bit 5 (double_speed)" }
            }
            return nil
        case 0x2C:
            guard let before else {
                return after & 0x40 == 0 ? "may clear 0x2C bit 6 (slow mode)" : "may change 0x2C bit 7 (6 km/h PAS limit)"
            }
            if (before ^ after) & 0x80 != 0 { return "changes 0x2C bit 7 (6 km/h PAS limit)" }
            if before & 0x40 != 0, after & 0x40 == 0 { return "clears 0x2C bit 6 (slow mode)" }
            return nil
        case 0x3C: return "writes 0x3C (speed limit)"
        case 0x52: return "writes 0x52 (boost level)"
        default: return nil
        }
    }

    /// The same rule for a whole write starting at `address`.
    public static func restriction(address: Int, before: [UInt8]?, payload: [UInt8]) -> String? {
        for (i, b) in payload.enumerated() {
            let prev = before.flatMap { i < $0.count ? $0[i] : nil }
            if let r = restriction(address: address + i, before: prev, after: b) { return r }
        }
        return nil
    }

    /// Static classification of a command, before any value is read: what it could write.
    /// rmw commands are judged by their set/clear masks; other writes by their fixed payload
    /// when they have one, else as the worst case.
    public static func restriction(of c: CommandDefinition) -> String? {
        guard !c.isQuery, let f = c.frame, let a8 = f.address else { return nil }
        let a = Int(a8)
        if let rmw = c.rmw {
            switch a {
            case 0x27: return (rmw.set | rmw.clear) & 0x20 != 0 ? "changes 0x27 bit 5 (speed-limit flag)" : nil
            case 0x2B:
                if rmw.clear & 0x02 != 0 { return "clears 0x2B bit 1 (enables the throttle)" }
                if rmw.set & 0x20 != 0 { return "sets 0x2B bit 5 (double_speed)" }
                return nil
            case 0x2C:
                if (rmw.set | rmw.clear) & 0x80 != 0 { return "changes 0x2C bit 7 (6 km/h PAS limit)" }
                if rmw.clear & 0x40 != 0 { return "clears 0x2C bit 6 (slow mode)" }
                return nil
            default: return restriction(address: a, before: 0, after: 0)
            }
        }
        let len = max(1, (c.payload?.count ?? 0) + c.params.reduce(0) { $0 + ($1.type.fixedSize ?? 1) })
        if let p = c.payload, c.params.isEmpty {
            return restriction(address: a, before: nil, payload: p)
        }
        // Parameters: any of the floor addresses in range is the worst case.
        for i in 0 ..< len where restrictedAddresses.contains(a + i) {
            return restriction(address: a + i, before: nil, after: 0) ?? "writes \(Hex.address(a + i))"
        }
        return nil
    }
}
