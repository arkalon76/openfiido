import Foundation
import FiidoKit
import SwiftUI

struct MarkersView: View {
    @Environment(FiidoSession.self) private var session
    @Environment(AppModel.self) private var model
    @State private var text = ""
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            PaneHeader(title: "Markers", subtitle: "Press a button on the bike, then tag it here. Markers go into the log and show as yellow lines on the charts.")

            HStack {
                Image(systemName: "flag.fill").foregroundStyle(.yellow)
                TextField("What did you just do? (⌘M to focus, Return to add)", text: $text)
                    .textFieldStyle(.plain)
                    .font(.title3)
                    .focused($focused)
                    .onSubmit(add)
                Button("Add", action: add).keyboardShortcut(.return, modifiers: .command).disabled(text.trimmingCharacters(in: .whitespaces).isEmpty)
            }
            .padding(12)
            .background(.background.secondary, in: RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(focused ? Color.accentColor : Color.secondary.opacity(0.3), lineWidth: focused ? 2 : 1))

            LazyVGrid(columns: [GridItem(.adaptive(minimum: 130), spacing: 8)], spacing: 8) {
                ForEach(MarkerStore.presets, id: \.self) { p in
                    Button { model.addMarker(p) } label: { Text(p).frame(maxWidth: .infinity) }
                        .controlSize(.large)
                }
            }

            if !session.connectionState.isConnected {
                Label("Not connected: markers are still written to the log, but there is no bike data around them.", systemImage: "info.circle")
                    .font(.caption).foregroundStyle(.secondary)
            }

            Text("Markers this run (\(model.markers.markers.count))").font(.headline)
            if model.markers.markers.isEmpty {
                ContentUnavailableView("No markers yet", systemImage: "flag", description: Text("Add one above or use a preset."))
            } else {
                List(model.markers.markers.reversed()) { m in
                    HStack {
                        Image(systemName: "flag.fill").foregroundStyle(.yellow)
                        Text(m.label)
                        Spacer()
                        Text(Fmt.clockMs(m.date)).font(.system(.caption, design: .monospaced)).foregroundStyle(.secondary)
                    }
                }
            }
        }
        .padding(20)
        .onAppear { focus() }
        .onChange(of: model.markerFocusTick) { _, _ in focus() }
    }

    private func focus() { Task { @MainActor in focused = true } }

    private func add() {
        model.addMarker(text)
        text = ""
        focused = true
    }
}
