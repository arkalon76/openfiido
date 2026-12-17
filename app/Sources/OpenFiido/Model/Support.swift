import Foundation
import FiidoKit
import SwiftUI

/// How sure we are about a register or command. Colours: verified green, documented blue,
/// experimental orange, restricted red, closed grey.
enum BadgeKind: Equatable {
    case verified, documented, experimental, restricted, closed, unknown, unrated

    init(status: String?) {
        switch status {
        case "verified-t2": self = .verified
        case "documented": self = .documented
        case "experimental": self = .experimental
        case "closed": self = .closed
        case "unknown": self = .unknown
        default: self = .unrated
        }
    }

    init(_ s: RegisterStatus) { self.init(status: s == .unspecified ? nil : s.rawValue) }

    var label: String {
        switch self {
        case .verified: "verified-t2"
        case .documented: "documented"
        case .experimental: "experimental"
        case .restricted: "restricted"
        case .closed: "closed"
        case .unknown: "unknown"
        case .unrated: "unrated"
        }
    }

    var color: Color {
        switch self {
        case .verified: .green
        case .documented: .blue
        case .experimental: .orange
        case .restricted: .red
        case .closed: .gray
        case .unknown: .purple
        case .unrated: Color.secondary
        }
    }

    var explanation: String {
        switch self {
        case .verified: "Confirmed on the owner's T2 (value read or effect seen)."
        case .documented: "Described by at least one source; not yet confirmed on the T2."
        case .experimental: "Taken from other projects. Not verified on a T2. Effects may differ."
        case .restricted: "Not road-legal. Needs the Allow-restricted switch and a confirmation."
        case .closed: "Closed area (security, update, pairing). Never accessed."
        case .unknown: "Seen on the T2, meaning not known."
        case .unrated: "The protocol file gives no status."
        }
    }
}

extension RegisterDefinition {
    var badge: BadgeKind { BadgeKind(status) }
    var addressText: String { Hex.address(address) }

    /// One-paragraph provenance for tooltips.
    var provenance: String {
        var parts = ["\(name) @ \(addressText)", badge.label]
        if let source { parts.append("src \(source)") }
        if let confidence { parts.append("confidence \(confidence)") }
        var s = parts.joined(separator: " · ")
        if let note { s += "\n" + note }
        return s
    }
}

extension CommandDefinition {
    var badge: BadgeKind { isClosed ? .closed : BadgeKind(status: status) }
    var targetText: String? { targetAddress.map { Hex.address($0) } }
}

extension Duration {
    var milliseconds: Double { Double(components.seconds) * 1000 + Double(components.attoseconds) / 1e15 }
    var millisecondsText: String {
        let ms = milliseconds
        return ms < 10 ? String(format: "%.1f ms", ms) : String(format: "%.0f ms", ms)
    }
    var shortText: String {
        let ms = milliseconds
        return ms < 1000 ? String(format: "%.0f ms", ms) : String(format: "%g s", ms / 1000)
    }
}

enum Fmt {
    static func clock(_ d: Date) -> String {
        d.formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute().second())
    }

    static func clockMs(_ d: Date) -> String {
        d.formatted(.dateTime.hour(.twoDigits(amPM: .omitted)).minute().second().secondFraction(.milliseconds(3)))
    }

    static func duration(seconds s: Double) -> String {
        let t = Int(s.rounded())
        return String(format: "%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60)
    }

    static func number(_ v: Double, precision: Int) -> String { String(format: "%.\(precision)f", v) }

    static func bytes(_ b: [UInt8]?) -> String { b.map { Hex.string($0) } ?? "–" }

    static func size(_ bytes: Int) -> String { ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file) }

    static func error(_ e: Error) -> String { (e as? LocalizedError)?.errorDescription ?? "\(e)" }
}
