import Foundation
import FiidoKit
import SwiftUI

struct RestrictedView: View {
    @Environment(FiidoSession.self) private var session

    private var restricted: [CommandDefinition] { session.definition.commands.filter { $0.isRestricted && !$0.isClosed } }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                PaneHeader(title: "Restricted commands", subtitle: "Not road-legal. Separate from everything else on purpose.")

                GroupBox {
                    VStack(alignment: .leading, spacing: 12) {
                        RestrictedToggle().font(.title3)
                        Text("Default: off. Not saved: it is off again at every launch. While off, restricted commands are disabled in Controls and refused by the core.")
                            .font(.callout).foregroundStyle(.secondary)
                    }
                    .padding(8)
                }

                Callout(symbol: "exclamationmark.triangle.fill", text: """
                Restricted commands change what the bike's controller enforces: the 25 km/h pedelec speed limit and its flags, the throttle, \
                the 6 km/h walk-assist limit, boost level and raw writes to those registers. In the EU and many other places a bike changed this way \
                is no longer a legal e-bike on public roads. Use these only on private land and at your own risk.
                """, tint: .red)

                Callout(symbol: "checkmark.shield", text: "Turning the switch on does not send anything. Each restricted send still opens the confirmation sheet with a red warning and needs a second tick before it can be sent. The core checks the switch again right before the write.", tint: .blue)

                GroupBox("Restricted commands in the loaded protocol (\(restricted.count))") {
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(restricted) { c in
                            HStack(spacing: 8) {
                                Image(systemName: session.allowRestricted ? "lock.open" : "lock").foregroundStyle(.red).frame(width: 18)
                                Text(c.name).font(.system(.callout, design: .monospaced))
                                StatusBadge(kind: c.badge)
                                if let t = c.targetText { Chip(text: t) }
                                Text(c.summary ?? "").font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                Spacer()
                                Text(c.restricted ?? "").font(.caption).foregroundStyle(.red)
                            }
                            .padding(.vertical, 4)
                            Divider()
                        }
                    }
                    .padding(4)
                }
            }
            .padding(20)
        }
    }
}
