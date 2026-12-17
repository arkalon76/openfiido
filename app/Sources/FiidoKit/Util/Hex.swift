import Foundation

/// Hex helpers matching the scanner's `hx()` / `parse_hex()`.
public enum Hex {
    /// `[0x46, 0x64]` → `"46 64"` (upper case, space separated), like `hx()` in the scanner.
    public static func string(_ bytes: some Sequence<UInt8>) -> String {
        bytes.map { byte($0) }.joined(separator: " ")
    }

    public static func byte(_ b: UInt8) -> String {
        let digits = Array("0123456789ABCDEF")
        return String([digits[Int(b >> 4)], digits[Int(b & 0x0F)]])
    }

    /// `0x27` → `"0x27"`.
    public static func address(_ a: Int) -> String {
        "0x" + byte(UInt8(truncatingIfNeeded: a))
    }

    /// Parses `"46 64 55"`, `"466455"`, `"0x46,0x64"` and similar. Returns nil on bad input.
    public static func bytes(_ text: String) -> [UInt8]? {
        var t = text.replacingOccurrences(of: "0x", with: "", options: .caseInsensitive)
        t.removeAll { " \t\n:,_-".contains($0) }
        guard t.count % 2 == 0 else { return nil }
        var out: [UInt8] = []
        out.reserveCapacity(t.count / 2)
        var idx = t.startIndex
        while idx < t.endIndex {
            let next = t.index(idx, offsetBy: 2)
            guard let b = UInt8(t[idx ..< next], radix: 16) else { return nil }
            out.append(b)
            idx = next
        }
        return out
    }
}

/// Bluetooth UUID normalisation, matching the scanner's `norm_uuid()`:
/// 16- and 32-bit UUIDs are expanded to the 128-bit Bluetooth base, all lower case.
public enum BLEUUID {
    public static func normalize(_ u: String) -> String {
        let s = u.trimmingCharacters(in: .whitespaces).lowercased()
        let isHex = !s.isEmpty && s.allSatisfy { $0.isHexDigit }
        if isHex && s.count == 4 { return "0000\(s)-0000-1000-8000-00805f9b34fb" }
        if isHex && s.count == 8 { return "\(s)-0000-1000-8000-00805f9b34fb" }
        return s
    }

    /// Short form for display: `"0000fe59-…"` → `"FE59"`, Fiido base → `"ffe1"` style 4-char tail.
    public static func short(_ u: String) -> String {
        let n = normalize(u)
        if n.hasSuffix("-0000-1000-8000-00805f9b34fb"), n.hasPrefix("0000") {
            return String(n.dropFirst(4).prefix(4)).uppercased()
        }
        return n
    }
}
