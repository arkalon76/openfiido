import Foundation
import SwiftUI

/// Colour-coded confidence/status capsule. Hover for the meaning.
struct StatusBadge: View {
    let kind: BadgeKind
    var text: String?

    var body: some View {
        Text(text ?? kind.label)
            .font(.system(size: 10, weight: .semibold))
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(kind.color.opacity(0.16), in: Capsule())
            .foregroundStyle(kind.color)
            .overlay(Capsule().strokeBorder(kind.color.opacity(0.35), lineWidth: 0.5))
            .help(kind.explanation)
            .fixedSize()
    }
}

/// Small grey chip (source letters, confidence).
struct Chip: View {
    let text: String
    var symbol: String?

    var body: some View {
        HStack(spacing: 3) {
            if let symbol { Image(systemName: symbol).font(.system(size: 9)) }
            Text(text)
        }
        .font(.system(size: 10, design: .monospaced))
        .padding(.horizontal, 5)
        .padding(.vertical, 2)
        .background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 4))
        .foregroundStyle(.secondary)
        .fixedSize()
    }
}
