import Foundation
import FiidoKit
import Observation

/// Tracks when each register (and each undocumented byte seen by a sweep) last changed.
@MainActor @Observable
final class RegisterTracker {
    struct Change: Identifiable {
        let id = UUID()
        let date: Date
        let raw: String
        let display: String
    }

    struct Entry {
        var raw: [UInt8]
        var display: String
        var firstSeen: Date
        var changedAt: Date?
        var changes = 0
        var history: [Change]
    }

    private(set) var entries: [Int: Entry] = [:]
    /// Counters (ride time) tick by themselves; they are left out of "changed" unless this is on.
    var includeCounters = false
    private let historyLimit = 80

    func reset() { entries = [:] }

    func ingest(_ snapshot: BikeSnapshot) {
        for (addr, reg) in snapshot.registers {
            let date = snapshot.updatedAt[addr] ?? Date()
            update(addr, raw: reg.raw, display: reg.value.display, at: date)
        }
    }

    func ingest(sweep: SweepResult, definition: ProtocolDefinition) {
        for a in sweep.undocumented where definition.register(covering: a) == nil {
            if let v = sweep.memory[a], let b = v {
                update(a, raw: [b], display: "", at: sweep.startedAt)
            }
        }
    }

    private func update(_ addr: Int, raw: [UInt8], display: String, at date: Date) {
        let hex = raw.isEmpty ? display : Hex.string(raw)
        guard var e = entries[addr] else {
            entries[addr] = Entry(raw: raw, display: display, firstSeen: date, history: [Change(date: date, raw: hex, display: display)])
            return
        }
        guard e.raw != raw || e.display != display else { return }
        e.raw = raw
        e.display = display
        e.changedAt = date
        e.changes += 1
        e.history.append(Change(date: date, raw: hex, display: display))
        if e.history.count > historyLimit { e.history.removeFirst(e.history.count - historyLimit) }
        entries[addr] = e
    }

    func hasChanged(_ addr: Int, isCounter: Bool) -> Bool {
        guard let e = entries[addr], e.changes > 0 else { return false }
        return includeCounters || !isCounter
    }
}
