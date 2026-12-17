import Foundation
import Observation

/// Queue of write confirmations waiting for the user, for a confirm sheet. ``ask(_:)`` suspends
/// until that request is answered. Answers name the request they answer (``resolve(id:_:)``),
/// so dismissing one sheet can never answer the next queued request.
@MainActor @Observable
public final class ConfirmQueue {
    public struct Pending: Identifiable {
        public let id = UUID()
        public let plan: WritePlan
        let resume: CheckedContinuation<Bool, Never>
    }

    private var queue: [Pending] = []

    public init() {}

    /// The request to show (oldest first).
    public var current: Pending? { queue.first }
    public var count: Int { queue.count }

    public func ask(_ plan: WritePlan) async -> Bool {
        await withCheckedContinuation { c in queue.append(Pending(plan: plan, resume: c)) }
    }

    /// Answers request `id`. Does nothing if it was already answered, so it is safe to call
    /// from both a button and the sheet's dismissal.
    public func resolve(id: UUID, _ ok: Bool) {
        guard let i = queue.firstIndex(where: { $0.id == id }) else { return }
        queue.remove(at: i).resume.resume(returning: ok)
    }

    /// Cancels every waiting request (e.g. on disconnect).
    public func cancelAll() {
        let q = queue
        queue = []
        for p in q { p.resume.resume(returning: false) }
    }
}
