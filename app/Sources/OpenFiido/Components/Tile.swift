import Foundation
import SwiftUI

/// One live value on the dashboard, with its confidence dot and a provenance tooltip.
struct Tile: View {
    let title: String
    let value: String
    var unit: String?
    var subtitle: String?
    var badge: BadgeKind?
    var help: String = ""
    var stale = false
    var emphasis = false
    var progress: Double?

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 5) {
                Text(title).font(.caption).foregroundStyle(.secondary)
                Spacer(minLength: 0)
                if let badge {
                    Circle().fill(badge.color).frame(width: 7, height: 7)
                }
            }
            HStack(alignment: .firstTextBaseline, spacing: 3) {
                Text(value)
                    .font(.system(size: emphasis ? 34 : 24, weight: .semibold, design: .rounded))
                    .monospacedDigit()
                    .minimumScaleFactor(0.6)
                    .lineLimit(1)
                if let unit { Text(unit).font(.callout).foregroundStyle(.secondary) }
            }
            if let progress {
                ProgressView(value: min(max(progress, 0), 1)).progressViewStyle(.linear).tint(badge?.color ?? .accentColor)
            }
            Text(subtitle ?? " ").font(.caption2).foregroundStyle(.tertiary).lineLimit(1)
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.background.secondary, in: RoundedRectangle(cornerRadius: 10))
        .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(.quaternary))
        .opacity(stale ? 0.55 : 1)
        .help(help)
    }
}

/// Section title used on every screen.
struct PaneHeader: View {
    let title: String
    var subtitle: String?
    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).font(.title2.weight(.semibold))
            if let subtitle { Text(subtitle).font(.callout).foregroundStyle(.secondary) }
        }
    }
}

/// A coloured callout box.
struct Callout: View {
    let symbol: String
    let text: String
    var tint: Color = .orange
    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: symbol).foregroundStyle(tint)
            Text(text).font(.callout).fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .padding(10)
        .background(tint.opacity(0.10), in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(tint.opacity(0.3)))
    }
}

/// Background that flashes when `changedAt` changes, then fades out.
struct FlashText: View {
    let text: String
    let changedAt: Date?
    var mono = true
    var dim = false
    @State private var flash = false

    var body: some View {
        Text(text)
            .font(mono ? .system(size: 12, design: .monospaced) : .system(size: 12))
            .foregroundStyle(dim ? .secondary : .primary)
            .padding(.horizontal, 3)
            .background(RoundedRectangle(cornerRadius: 3).fill(Color.yellow.opacity(flash ? 0.55 : 0)))
            .onChange(of: changedAt) { _, new in
                guard new != nil else { return }
                withTransaction(Transaction(animation: nil)) { flash = true }
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(60))
                    withAnimation(.easeOut(duration: 2.5)) { flash = false }
                }
            }
    }
}
