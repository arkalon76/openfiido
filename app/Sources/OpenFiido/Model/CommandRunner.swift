import Foundation
import FiidoKit
import Observation

/// Runs documented commands through `FiidoSession` (always with the confirmation sheet for
/// writes) and keeps the latest result per command for inline display.
@MainActor @Observable
final class CommandRunner {
    struct Result {
        var report: CommandReport?
        var read: RegisterRead?
        var message: String?
        var isError = false
        var at = Date()
    }

    private(set) var results: [String: Result] = [:]
    private(set) var busy: Set<String> = []
    private let confirm: ConfirmCoordinator

    init(confirm: ConfirmCoordinator) { self.confirm = confirm }

    func run(_ command: CommandDefinition, arguments: [String: CommandArgument], session: FiidoSession) async {
        let key = command.name
        busy.insert(key)
        defer { busy.remove(key) }
        let c = confirm
        do {
            if command.isQuery {
                let r = try await session.query(key)
                results[key] = Result(read: r)
            } else {
                let r = try await session.send(key, arguments: arguments) { plan in await c.ask(plan) }
                results[key] = Result(report: r)
            }
        } catch FiidoError.cancelled {
            results[key] = Result(message: "Cancelled, nothing was written.")
        } catch {
            results[key] = Result(message: Fmt.error(error), isError: true)
        }
    }

    /// Raw register write (only where the core allows it), same confirmation path.
    func runRaw(address: Int, bytes: [UInt8], session: FiidoSession) async {
        let key = "raw " + Hex.address(address)
        busy.insert(key)
        defer { busy.remove(key) }
        let c = confirm
        do {
            let r = try await session.writeRegister(address: address, bytes: bytes) { plan in await c.ask(plan) }
            results[key] = Result(report: r)
        } catch FiidoError.cancelled {
            results[key] = Result(message: "Cancelled, nothing was written.")
        } catch {
            results[key] = Result(message: Fmt.error(error), isError: true)
        }
    }
}
