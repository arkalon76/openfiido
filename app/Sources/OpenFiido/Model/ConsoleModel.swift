import Foundation
import FiidoKit
import Observation
import SwiftUI

struct LogRow: Identifiable, Hashable {
    enum Kind: String { case tx, rx, mark, event, problem }
    let id: Int
    let date: Date
    let event: String
    let kind: Kind
    let hex: String?
    let checksumBad: Bool
    let identity: String
    let summary: String

    var directionSymbol: String {
        switch kind {
        case .tx: "arrow.up.right"
        case .rx: "arrow.down.left"
        case .mark: "flag.fill"
        case .event: "circle.fill"
        case .problem: "exclamationmark.triangle.fill"
        }
    }

    var copyText: String {
        [Fmt.clockMs(date), event, hex ?? "", identity, summary].joined(separator: "\t")
    }
}

/// Parses the session log's recent JSONL lines into rows for the frame console.
@MainActor @Observable
final class ConsoleModel {
    private(set) var rows: [LogRow] = []

    /// Events that are bulky and not frames; hidden unless "raw log" is on.
    static let noisy: Set<String> = ["rx_chunk", "register_dump", "gatt", "adv"]

    func refresh(session: FiidoSession) {
        let lines = session.log.recentLines
        let total = session.log.recordCount
        let base = total - lines.count
        let def = session.definition
        var out: [LogRow] = []
        out.reserveCapacity(lines.count)
        for (i, line) in lines.enumerated() {
            if let r = Self.parse(line, id: base + i, definition: def) { out.append(r) }
        }
        rows = out
    }

    static func parse(_ line: String, id: Int, definition: ProtocolDefinition) -> LogRow? {
        guard let rec = try? JSONValue.parse(line), let t = rec["t"]?.doubleValue, let ev = rec["event"]?.stringValue else { return nil }
        let date = Date(timeIntervalSince1970: t)
        let hex = rec["hex"]?.stringValue
        var identity = ""
        var summary = ""
        var kind = LogRow.Kind.event
        var bad = false

        switch ev {
        case "tx", "rx":
            kind = ev == "tx" ? .tx : .rx
            if let hex, let bytes = Hex.bytes(hex), let f = try? definition.framing.decode(bytes) {
                identity = describe(definition.identify(f, outgoing: ev == "tx"))
            }
            if ev == "tx" {
                summary = rec["reason"]?.stringValue ?? ""
            } else {
                bad = rec["checksum_ok"]?.boolValue == false
                if let regs = rec["registers"]?.objectPairs, !regs.isEmpty {
                    let shown = regs.prefix(4).map { "\($0.0)=\($0.1.textValue ?? "")" }.joined(separator: ", ")
                    summary = regs.count > 4 ? shown + " +\(regs.count - 4)" : shown
                } else if bad {
                    summary = "checksum mismatch"
                }
                if rec["redacted"]?.boolValue == true { summary += summary.isEmpty ? "redacted" : " (redacted)" }
            }
        case "mark":
            kind = .mark
            summary = rec["label"]?.stringValue ?? ""
        case "command":
            summary = [rec["name"]?.stringValue, rec["result"]?.stringValue].compactMap { $0 }.joined(separator: ": ")
            identity = "command"
        case "refused":
            kind = .problem
            summary = [rec["what"]?.stringValue, rec["reason"]?.stringValue].compactMap { $0 }.joined(separator: ": ")
        case "timeout":
            kind = .problem
            summary = "no reply for \(Hex.address(rec["addr"]?.intValue ?? 0)) (n=\(rec["n"]?.intValue ?? 0))"
        case "restricted_switch":
            kind = .problem
            summary = rec["on"]?.boolValue == true ? "allow restricted ON" : "allow restricted off"
        case "register_dump":
            summary = "register dump"
        default:
            let s = line.count > 160 ? String(line.prefix(160)) + "…" : line
            summary = s
        }
        return LogRow(id: id, date: date, event: ev, kind: kind, hex: hex, checksumBad: bad, identity: identity, summary: summary)
    }

    static func describe(_ i: FrameIdentity) -> String {
        switch i {
        case let .readRequest(a, n, c): "read \(Hex.address(a))+\(n)" + (c.map { " · \($0)" } ?? "")
        case let .registerReply(a, names):
            "reply \(Hex.address(a)) · " + (names.count > 3 ? names.prefix(3).joined(separator: ", ") + " +\(names.count - 3)" : names.joined(separator: ", "))
        case let .write(_, a, cmds): "write \(Hex.address(a))" + (cmds.isEmpty ? " · (no command)" : " · " + cmds.prefix(3).joined(separator: " | "))
        case .unknown: "–"
        }
    }
}
