import Foundation

/// How the session polls the bike.
public struct PollerConfiguration: Sendable, Equatable {
    public enum Mode: String, Sendable, CaseIterable {
        /// The official app's poll set: `pollCommands` every `interval`.
        case officialPollSet
        /// Sweep 0x00-0xFF over and over (every `interval` between sweeps).
        case fullSweep
        /// Official poll set, plus a full sweep every `sweepEvery`.
        case pollWithPeriodicSweep
    }

    public var mode: Mode = .officialPollSet
    /// Time between poll cycles (the official app: ~2.5 s).
    public var interval: Duration = .milliseconds(2500)
    /// Queries run every cycle.
    public var pollCommands: [String] = ["read_status", "read_ride_time"]
    /// Run every other documented query once after connecting (meter, battery, motor, …).
    public var readAllOnConnect = true
    /// For ``Mode/pollWithPeriodicSweep``.
    public var sweepEvery: Duration = .seconds(60)
    /// Sweep block size (clamped to `register_space.max_read`).
    public var sweepBlock = 16

    public init() {}
}

/// Runs the poll loop against a ``BikeConnection``. Owned by ``FiidoSession``; frames reach
/// the session through ``BikeConnection/updates()``, so the poller only issues requests.
struct Poller {
    let connection: BikeConnection
    let config: PollerConfiguration
    let onConnectQueries: [String]
    let onSweep: @Sendable (SweepResult) async -> Void
    let onError: @Sendable (Error) async -> Void

    func run() async {
        let clock = ContinuousClock()
        if config.readAllOnConnect {
            for q in onConnectQueries {
                if Task.isCancelled { return }
                do { _ = try await connection.query(q) } catch { await onError(error) }
            }
        }
        var lastSweep: ContinuousClock.Instant?
        while !Task.isCancelled, await connection.isConnected {
            let cycle = clock.now
            switch config.mode {
            case .officialPollSet, .pollWithPeriodicSweep:
                for q in config.pollCommands {
                    if Task.isCancelled { return }
                    do { _ = try await connection.query(q) } catch { await onError(error) }
                }
                if config.mode == .pollWithPeriodicSweep, lastSweep.map({ clock.now - $0 >= config.sweepEvery }) ?? true {
                    lastSweep = clock.now
                    await sweep()
                }
            case .fullSweep:
                await sweep()
            }
            let next = cycle + config.interval
            if next > clock.now { try? await Task.sleep(until: next, clock: clock) }
        }
    }

    private func sweep() async {
        do {
            let r = try await connection.sweep(block: config.sweepBlock)
            await onSweep(r)
        } catch {
            await onError(error)
        }
    }
}
