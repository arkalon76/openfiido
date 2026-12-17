import Foundation
import FiidoKit
import SwiftUI

extension CommandOutcome {
    var symbol: String {
        switch self {
        case .tookEffect: "checkmark.circle.fill"
        case .unchanged: "equal.circle.fill"
        case .differs: "xmark.octagon.fill"
        case .noReadback: "questionmark.circle.fill"
        }
    }

    var color: Color {
        switch self {
        case .tookEffect: .green
        case .unchanged: .orange
        case .differs: .red
        case .noReadback: .gray
        }
    }

    var title: String {
        switch self {
        case .tookEffect: "Took effect"
        case .unchanged: "Unchanged"
        case .differs: "Differs"
        case .noReadback: "No read-back"
        }
    }

    var detail: String {
        switch self {
        case .tookEffect: "Read-back matches what was written."
        case .unchanged: "The register still holds its old value: the bike ignored the write."
        case let .differs(e, a): "Expected \(Hex.string(e)), the bike now holds \(Hex.string(a))."
        case let .noReadback(r): "The read-back failed (\(r)); the effect is not confirmed."
        }
    }
}

/// What was sent, what came back, and whether it took effect.
struct ReportView: View {
    let report: CommandReport
    var showName = false

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: report.outcome.symbol).foregroundStyle(report.outcome.color)
                Text(report.outcome.title).font(.callout.weight(.semibold)).foregroundStyle(report.outcome.color)
                if showName { Text(report.plan.command ?? report.plan.summary).font(.system(.callout, design: .monospaced)) }
                Spacer()
                Text(Fmt.clock(report.sentAt)).font(.caption).foregroundStyle(.secondary)
            }
            Text(report.outcome.detail).font(.caption).foregroundStyle(.secondary)
            Grid(alignment: .leading, horizontalSpacing: 8, verticalSpacing: 2) {
                GridRow {
                    Text("sent").foregroundStyle(.secondary)
                    HexText(hex: report.plan.frameHex)
                }
                GridRow {
                    Text("before").foregroundStyle(.secondary)
                    MonoText(Fmt.bytes(report.before))
                }
                GridRow {
                    Text("after").foregroundStyle(.secondary)
                    MonoText(Fmt.bytes(report.after))
                }
            }
            .font(.caption)
        }
        .padding(8)
        .background(report.outcome.color.opacity(0.08), in: RoundedRectangle(cornerRadius: 6))
    }
}

struct ReadResultView: View {
    let read: RegisterRead

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            HStack {
                Image(systemName: "arrow.down.circle.fill").foregroundStyle(.blue)
                Text("Read \(Hex.address(read.address))+\(read.count)").font(.callout.weight(.semibold))
                Spacer()
                Text("\(read.latency.millisecondsText) · \(Fmt.clock(read.receivedAt))").font(.caption).foregroundStyle(.secondary)
            }
            MonoText(Hex.string(read.bytes), size: 10)
            Text(read.registers.prefix(8).map { "\($0.name)=\($0.value.display)" }.joined(separator: "  ")
                + (read.registers.count > 8 ? "  +\(read.registers.count - 8) more" : ""))
                .font(.caption).foregroundStyle(.secondary).lineLimit(3)
        }
        .padding(8)
        .background(Color.blue.opacity(0.07), in: RoundedRectangle(cornerRadius: 6))
    }
}

/// Every write in this session, newest first.
struct CommandHistoryView: View {
    @Environment(FiidoSession.self) private var session

    var body: some View {
        if session.commandHistory.isEmpty {
            ContentUnavailableView("No commands sent yet", systemImage: "clock.arrow.circlepath",
                                   description: Text("Writes and their read-back results are listed here."))
        } else {
            List(session.commandHistory.reversed()) { r in
                ReportView(report: r, showName: true)
                    .listRowSeparator(.hidden)
            }
            .listStyle(.plain)
        }
    }
}
