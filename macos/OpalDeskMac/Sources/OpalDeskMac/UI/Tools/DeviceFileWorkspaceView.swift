import SwiftUI
import AppKit
import OpalDeskCore

/// Window-local navigation; every operation captures a device-specific channel.
struct DeviceFileWorkspaceView: View {
    @Bindable var model: AppModel
    let fingerprint: String
    @State private var path = "/sdcard"
    @State private var items: [RemoteFileItem] = []
    @State private var error: String?
    @State private var loading = false
    @State private var generation = UUID()

    private var channel: DeviceFileChannel? {
        if let channel = model.deviceConnections.existing(fingerprint)?.openDeviceFileChannel(fingerprint: fingerprint),
           channel.isConnected { return channel }
        if let channel = model.deviceFileChannel, channel.fingerprint == fingerprint, channel.isConnected { return channel }
        return nil
    }
    private var online: Bool {
        _ = model.backgroundDevices
        return channel != nil
    }
    private var deviceName: String {
        model.fileDeviceChoices.first { $0.id == fingerprint }?.name ?? String(fingerprint.prefix(8))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(deviceName).font(.headline)
                Text(OpalL10n.text(online ? "files.device.online" : "files.device.offline"))
                    .foregroundStyle(.secondary)
                Spacer()
                Button { refresh() } label: { Image(systemName: "arrow.clockwise") }
                Button {
                    path = FileBrowserPresentation.parentPath(of: path) ?? "/sdcard"
                    refresh()
                } label: { Image(systemName: "arrow.up") }
                .disabled(path == "/sdcard")
                Button {
                    guard let channel else { return }
                    let panel = NSOpenPanel()
                    panel.allowsMultipleSelection = true
                    panel.canChooseDirectories = false
                    if panel.runModal() == .OK {
                        model.uploadFilesToRemoteDirectory(panel.urls, remoteDirectory: path, scopedChannel: channel)
                    }
                } label: { Image(systemName: "square.and.arrow.up") }
                .disabled(!online)
            }
            Text(path).font(.caption).textSelection(.enabled)
            if loading { ProgressView().controlSize(.small) }
            if let error { Text(error).foregroundStyle(.red) }
            List(items) { item in
                Button {
                    if item.isDirectory {
                        path = item.path
                        refresh()
                    } else if let channel {
                        model.downloadRemoteItems([item], scopedChannel: channel)
                    }
                } label: {
                    HStack {
                        Image(systemName: item.isDirectory ? "folder" : "doc")
                        Text(item.name)
                        Spacer()
                        if !item.isDirectory {
                            Text(FileBrowserPresentation.formatByteCount(item.sizeBytes)).foregroundStyle(.secondary)
                            Image(systemName: "arrow.down.circle")
                        }
                    }
                }
                .buttonStyle(.plain)
                .disabled(!online)
            }
            Divider()
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    ForEach(model.fileBrowserTransfers.filter { $0.deviceFingerprint == fingerprint }) { item in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(item.fileName).lineLimit(1)
                                Text(item.statusSummary).font(.caption).foregroundStyle(.secondary)
                                ProgressView(value: item.fractionCompleted)
                            }
                            if item.canRetry {
                                Button {
                                    if let channel { model.retryFileBrowserTransfer(id: item.id, scopedChannel: channel) }
                                } label: { Image(systemName: "arrow.clockwise") }
                                .disabled(!online)
                            }
                            if !item.state.isTerminal {
                                Button { model.cancelFileBrowserTransfer(id: item.id) } label: { Image(systemName: "xmark.circle") }
                            }
                        }
                    }
                }
            }.frame(maxHeight: 160)
        }
        .padding(16)
        .onAppear { refresh() }
        .onChange(of: online) { _, _ in refresh() }
    }

    private func refresh() {
        let request = UUID()
        generation = request
        guard let channel else {
            items = []
            loading = false
            error = OpalL10n.text("app.files.disconnected")
            return
        }
        loading = true
        error = nil
        let requestedPath = path
        Task { @MainActor in
            do {
                let entries = try await channel.client.listDirectory(path: requestedPath)
                guard generation == request else { return }
                guard channel.isConnected else {
                    loading = false
                    return
                }
                items = entries.map { entry in
                    RemoteFileItem(name: entry.name, path: entry.path, isDirectory: entry.isDir,
                                   sizeBytes: entry.size, modifiedAtMs: entry.modifiedMs, mimeType: entry.mime)
                }
                loading = false
            } catch {
                guard generation == request else { return }
                self.error = error.localizedDescription
                loading = false
            }
        }
    }
}
