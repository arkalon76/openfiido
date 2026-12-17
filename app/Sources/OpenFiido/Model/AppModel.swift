import FiidoKit
import Foundation
import Observation
import SwiftUI

enum SidebarItem: String, CaseIterable, Identifiable, Hashable {
    case connect, dashboard, controls, restricted, registers, markers, console, gatt, logs

    var id: String { rawValue }

    var title: String {
        switch self {
        case .connect: "Connect"
        case .dashboard: "Dashboard"
        case .controls: "Controls"
        case .restricted: "Restricted"
        case .registers: "Registers"
        case .markers: "Markers"
        case .console: "Frames"
        case .gatt: "GATT"
        case .logs: "Logs & Sessions"
        }
    }

    var symbol: String {
        switch self {
        case .connect: "dot.radiowaves.left.and.right"
        case .dashboard: "gauge.with.dots.needle.50percent"
        case .controls: "slider.horizontal.3"
        case .restricted: "exclamationmark.shield"
        case .registers: "memorychip"
        case .markers: "flag"
        case .console: "terminal"
        case .gatt: "point.3.connected.trianglepath.dotted"
        case .logs: "doc.text.magnifyingglass"
        }
    }
}

@MainActor @Observable
final class AppModel {
    let session: FiidoSession?
    let loadError: String?
    var selection: SidebarItem = .connect
    let confirm = ConfirmCoordinator()
    let tracker = RegisterTracker()
    let markers = MarkerStore()
    let runner: CommandRunner
    /// App-level errors (the session keeps its own `lastError`).
    var localError: String?
    /// Bumped to focus the quick-marker field.
    var markerFocusTick = 0
    var watchMode = false
    /// The Connect screen scans by itself once per launch; after that only on request,
    /// so disconnecting and coming back does not silently reconnect.
    var didAutoScan = false
    @ObservationIgnored private var priorPoller: PollerConfiguration?

    init() {
        runner = CommandRunner(confirm: confirm)
        do {
            // Bluetooth by default; the Connect screen starts the first scan. The simulator is
            // one click away there (and OPENFIIDO_SIM=1 switches to it for screenshots).
            let s = try FiidoSession(transport: .bluetooth, confirmQueue: confirm)
            session = s
            loadError = nil
        } catch {
            session = nil
            loadError = Fmt.error(error)
        }
        // Test conveniences for screenshots: OPENFIIDO_SECTION=dashboard, OPENFIIDO_SIM=1 (simulator only).
        let env = ProcessInfo.processInfo.environment
        if let n = env["OPENFIIDO_SECTION"], let item = SidebarItem(rawValue: n) { selection = item }
        if env["OPENFIIDO_SIM"] == "1", let s = session {
            didAutoScan = true
            Task { await s.connectSimulator() }
        }
    }

    var bannerError: String? { session?.lastError ?? localError }

    func dismissError() {
        session?.clearError()
        localError = nil
    }

    func report(_ error: Error) { localError = Fmt.error(error) }

    func addMarker(_ label: String) {
        guard let s = session else { return }
        markers.add(label, session: s)
    }

    func focusMarkerField() {
        selection = .markers
        markerFocusTick += 1
    }

    func sweep() {
        guard let s = session, s.connectionState.isConnected, s.sweepProgress == nil else { return }
        Task {
            do { _ = try await s.sweep() } catch { report(error) }
        }
    }

    func togglePolling() {
        guard let s = session else { return }
        if s.isPolling { s.stopPolling() } else { s.startPolling() }
    }

    /// Watch mode = the core poller in full-sweep mode with a short pause between sweeps.
    func setWatch(_ on: Bool) {
        guard let s = session else { return }
        if on, !watchMode {
            priorPoller = s.pollerConfiguration
            var c = s.pollerConfiguration
            c.mode = .fullSweep
            c.interval = .milliseconds(250)
            s.pollerConfiguration = c
            if !s.isPolling { s.startPolling() }
            watchMode = true
        } else if !on, watchMode {
            if let p = priorPoller { s.pollerConfiguration = p }
            priorPoller = nil
            watchMode = false
        }
    }

    func connectionChanged() {
        guard let s = session else { return }
        if s.connectionState.isConnected {
            tracker.reset()
        } else if watchMode {
            if let p = priorPoller { s.pollerConfiguration = p }
            priorPoller = nil
            watchMode = false
        }
    }
}
