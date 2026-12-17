import Foundation
import FiidoKit
import SwiftUI

@main
struct OpenFiidoApp: App {
    @State private var model = AppModel()

    var body: some Scene {
        WindowGroup("OpenFiido") {
            if let session = model.session {
                RootView()
                    .environment(model)
                    .environment(session)
                    .frame(minWidth: 1000, minHeight: 640)
            } else {
                ContentUnavailableView("Protocol file could not be loaded", systemImage: "exclamationmark.triangle",
                                       description: Text(model.loadError ?? "unknown error"))
                    .frame(minWidth: 500, minHeight: 300)
            }
        }
        .defaultSize(width: 1320, height: 860)
        .commands { AppCommands(model: model) }
    }
}

struct AppCommands: Commands {
    let model: AppModel

    var body: some Commands {
        // Cmd-M is the quick-marker shortcut; this removes the system Minimize/Zoom items that own it.
        CommandGroup(replacing: .windowSize) {}
        CommandMenu("Bike") {
            let connected = model.session?.connectionState.isConnected ?? false
            Button("Connect Simulated Bike") { Task { await model.session?.connectSimulator() } }
                .keyboardShortcut("k", modifiers: [.command, .shift])
                .disabled(connected)
            Button("Go to Connect…") { model.selection = .connect }
                .keyboardShortcut("k", modifiers: .command)
            Button("Disconnect") { Task { await model.session?.disconnect() } }
                .keyboardShortcut("d", modifiers: [.command, .shift])
                .disabled(!connected)
            Divider()
            Button(model.session?.isPolling == true ? "Stop Polling" : "Start Polling") { model.togglePolling() }
                .keyboardShortcut("p", modifiers: [.command, .shift])
                .disabled(!connected)
            Button("Sweep Registers") { model.sweep() }
                .keyboardShortcut("r", modifiers: [.command, .shift])
                .disabled(!connected)
            Divider()
            Button("Add Marker…") { model.focusMarkerField() }
                .keyboardShortcut("m", modifiers: .command)
        }
        CommandMenu("Go") {
            ForEach(Array(SidebarItem.allCases.enumerated()), id: \.element) { i, item in
                Button(item.title) { model.selection = item }
                    .keyboardShortcut(KeyEquivalent(Character("\(i + 1)")), modifiers: .command)
            }
        }
    }
}
