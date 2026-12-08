import SwiftUI
import AppKit
import OpalDeskCore

struct DeviceNotificationsView: View {
    @Bindable var model: AppModel
    @State private var failure = false

    var body: some View {
        let _ = model.backgroundNotificationRevision
        let devices = model.backgroundDevices
        VStack(alignment: .leading, spacing: 12) {
            Text(OpalL10n.text("hub.device.notifications")).font(.title2.bold())
            Text(OpalL10n.text("hub.device.notification_hint")).font(.caption).foregroundStyle(.secondary)
            if model.preferences.clipboardSyncEnabled {
                ForEach(devices) { device in
                    if let manager = model.deviceConnections.existing(device.id),
                       let snapshot = manager.scopedNotifications() {
                        HStack {
                            Text(device.name).lineLimit(1)
                            Spacer()
                            Button(OpalL10n.text("hub.device.clipboard_receive")) {
                                guard let value = manager.scopedClipboardText(fingerprint: snapshot.fingerprint,
                                    generation: snapshot.generation) else { failure = true; return }
                                model.clipboardSync.writeLocalTextSuppressingSync(value)
                            }
                            Menu(OpalL10n.text("hub.device.clipboard_image")) {
                                Button(OpalL10n.text("hub.device.clipboard_receive_image")) {
                                    guard let data = manager.scopedClipboardImage(fingerprint: snapshot.fingerprint,
                                        generation: snapshot.generation),
                                        model.clipboardSync.writeLocalPNGSuppressingSync(data) else { failure = true; return }
                                }
                                Button(OpalL10n.text("hub.device.clipboard_send_image")) {
                                    let board = NSPasteboard.general
                                    guard let raw = board.data(forType: .png) ?? board.data(forType: .tiff) else {
                                        failure = true; return
                                    }
                                    let tiff = board.data(forType: .png) == nil
                                    Task { @MainActor in
                                        let png = await Task.detached(priority: .utility) {
                                            ClipboardSyncManager.normalizePNGData(raw, isTIFF: tiff)
                                        }.value
                                        guard model.preferences.clipboardSyncEnabled, let png,
                                              manager.sendScopedClipboardImage(png, fingerprint: snapshot.fingerprint,
                                                generation: snapshot.generation) else { failure = true; return }
                                    }
                                }
                            }
                            Button(OpalL10n.text("hub.device.clipboard_send")) {
                                guard let value = NSPasteboard.general.string(forType: .string),
                                      manager.sendScopedClipboardText(value, fingerprint: snapshot.fingerprint,
                                          generation: snapshot.generation) else { failure = true; return }
                            }
                        }
                        .id("\(device.id):\(snapshot.generation):clipboard")
                    }
                }
            }
            if !model.preferences.notificationsSyncEnabled {
                Text(OpalL10n.text("hub.device.notification_disabled")).foregroundStyle(.secondary)
            } else {
                List {
                    ForEach(devices) { device in
                        Section {
                            if let manager = model.deviceConnections.existing(device.id),
                               let snapshot = manager.scopedNotifications() {
                                if snapshot.items.isEmpty {
                                    Text(OpalL10n.text("hub.device.notification_empty")).foregroundStyle(.secondary)
                                }
                                ForEach(snapshot.items) { item in
                                    ScopedNotificationRow(item: item) { action in
                                        if !manager.sendScopedNotification(action, fingerprint: snapshot.fingerprint,
                                                                           generation: snapshot.generation) {
                                            failure = true
                                        }
                                    }
                                    .id("\(device.id):\(snapshot.generation):\(item.key)")
                                }
                            } else {
                                Text(OpalL10n.text("files.device.offline")).foregroundStyle(.secondary)
                            }
                        } header: {
                            HStack {
                                Text(device.name)
                                Spacer()
                                Text(OpalL10n.text(device.state.isConnected ? "files.device.online" : "files.device.offline"))
                            }
                        }
                    }
                }
            }
        }
        .padding(16)
        .alert(OpalL10n.text("hub.device.clipboard_unavailable"), isPresented: $failure) {
            Button("OK", role: .cancel) {}
        }
    }
}

private struct ScopedNotificationRow: View {
    let item: RemoteNotificationItem
    let send: (NotificationActionPayload) -> Void
    @State private var reply = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(item.displayAppLabel).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                Spacer()
                if item.clearable {
                    Button { send(.dismiss(key: item.key)) } label: { Image(systemName: "xmark.circle") }
                        .buttonStyle(.borderless)
                }
            }
            if !item.title.isEmpty { Text(item.title).font(.headline) }
            if !item.text.isEmpty { Text(item.text).textSelection(.enabled) }
            if !item.otpCode.isEmpty {
                Button(OpalL10n.text("common.copy") + " " + item.otpCode) {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(item.otpCode, forType: .string)
                }
            }
            ForEach(item.displayActions.prefix(3)) { action in
                Button(action.label) { send(.invokeAction(key: item.key, actionIndex: action.index)) }
            }
            if item.canReply {
                HStack {
                    TextField(item.replyLabel.isEmpty ? OpalL10n.text("common.send") : item.replyLabel, text: $reply)
                    Button(OpalL10n.text("common.send")) {
                        let value = reply.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !value.isEmpty { send(.reply(key: item.key, text: value)); reply = "" }
                    }
                    .disabled(reply.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
        .padding(.vertical, 4)
    }
}
