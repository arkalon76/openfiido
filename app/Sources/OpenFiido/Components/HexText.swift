import Foundation
import SwiftUI

/// Monospaced frame hex with the checksum (last byte) shaded.
struct HexText: View {
    let hex: String
    var shadeChecksum = true
    var bad = false
    var font: Font = .system(size: 11, design: .monospaced)

    var body: some View {
        Text(attributed)
            .font(font)
            .textSelection(.enabled)
            .lineLimit(2)
    }

    private var attributed: AttributedString {
        let parts = hex.split(separator: " ")
        guard shadeChecksum, parts.count > 1, let last = parts.last else { return AttributedString(hex) }
        var head = AttributedString(parts.dropLast().joined(separator: " ") + " ")
        var tail = AttributedString(String(last))
        let c: Color = bad ? .red : .orange
        tail.foregroundColor = c
        tail.backgroundColor = c.opacity(0.18)
        head.append(tail)
        return head
    }
}

/// Plain monospaced text for hex bytes with no checksum.
struct MonoText: View {
    let text: String
    var size: CGFloat = 11
    init(_ text: String, size: CGFloat = 11) {
        self.text = text
        self.size = size
    }

    var body: some View {
        Text(text).font(.system(size: size, design: .monospaced)).textSelection(.enabled)
    }
}
