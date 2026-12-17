import Foundation
import FiidoKit
import Observation

struct Marker: Identifiable, Hashable {
    let id = UUID()
    let date: Date
    let label: String
}

/// Markers added in this app run. Each one is also written to the log (`mark` event).
@MainActor @Observable
final class MarkerStore {
    private(set) var markers: [Marker] = []

    static let presets = ["Light button", "Assist +", "Assist −", "Brake", "Power button", "Walk mode", "Throttle",
                          "Horn button", "Display button", "Other button"]

    func add(_ label: String, session: FiidoSession) {
        let t = label.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        session.mark(t)
        markers.append(Marker(date: Date(), label: t))
    }
}
