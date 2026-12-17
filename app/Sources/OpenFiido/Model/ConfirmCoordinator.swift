import FiidoKit

/// Bridges the core's confirm closure to a SwiftUI sheet. The queue lives in FiidoKit
/// (``ConfirmQueue``) so it is unit-tested; answers are by request id.
typealias ConfirmCoordinator = ConfirmQueue
