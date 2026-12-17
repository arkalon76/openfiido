import Foundation
import FiidoKit
import SwiftUI

/// The "Allow restricted" switch. Binds to the core's `allowRestricted` (off at every launch).
/// Turning it on asks once; turning it off is immediate.
struct RestrictedToggle: View {
    @Environment(FiidoSession.self) private var session
    @State private var asking = false

    var body: some View {
        if RestrictedSwitch.isBuilt { toggle } else {
            Label("Restricted commands are not in this build", systemImage: "lock.fill")
                .foregroundStyle(.secondary)
                .help("Build with OPENFIIDO_RESTRICTED=1 ./build.sh to include them. See README.md first.")
        }
    }

    private var toggle: some View {
        Toggle(isOn: Binding(
            get: { session.allowRestricted },
            set: { on in
                if on { asking = true } else { session.allowRestricted = false }
            }
        )) {
            Label("Allow restricted (not road-legal)", systemImage: session.allowRestricted ? "lock.open.fill" : "lock.fill")
                .foregroundStyle(session.allowRestricted ? .red : .primary)
        }
        .toggleStyle(.switch)
        .tint(.red)
        .alert("Allow restricted commands?", isPresented: $asking) {
            Button("Cancel", role: .cancel) {}
            Button("Allow", role: .destructive) { session.allowRestricted = true }
        } message: {
            Text("Restricted commands can make the bike non-compliant with road rules (speed limit, throttle, assist). Every restricted send still asks for confirmation. The switch resets to off at the next launch.")
        }
    }
}
