import SwiftUI

/// The optional private server: its switch, address and token, and the model it shares with every
/// device. With the switch off the page makes no requests.
struct GodseyeServerSettingsView: View {
    private enum Field: Hashable {
        case url, token
    }

    private enum Status: Equatable {
        case idle
        case connecting
        case connected
        case failed(String)
    }

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var enabled = GodseyeServerSettings().isEnabled
    @State private var serverURL = GodseyeServerSettings().serverURL
    /// Only what is being typed: the saved token is never read back onto the screen.
    @State private var tokenDraft = ""
    @State private var hasToken = !GodseyeServerSettings().token.isEmpty
    @State private var activeModel = GodseyeServerSettings().syncedActiveModel
    @State private var models: [GodseyeModel] = []
    @State private var status = Status.idle
    /// The model being switched to, while the server loads it.
    @State private var switchingTo: String?
    @State private var modelError: String?
    @FocusState private var focus: Field?

    private let client = GodseyeServerClient()

    private var activeModelName: String {
        if activeModel.isEmpty { return String(localized: "Not synced yet") }
        return models.first { $0.id == activeModel }?.name ?? activeModel
    }

    var body: some View {
        SettingsPageScaffold(title: "Godseye server") {
            SettingsCard {
                SettingsToggleRow(
                    title: String(localized: "Godseye private server"),
                    detail: String(localized: "Optional. Hex's on-device speech works without it."),
                    isOn: $enabled
                )
            }

            if enabled {
                connectionSection
                activeModelSection
                if !models.isEmpty { modelsSection }
            }
        }
        .animation(HexMotion.settleAnimation(reduceMotion: reduceMotion), value: enabled)
        .onChange(of: enabled) { _, on in
            GodseyeServerSettings().isEnabled = on
            if !on {
                status = .idle
                models = []
                modelError = nil
            }
        }
        .onChange(of: focus) { old, _ in
            if old == .url { saveServerURL() }
        }
        .onDisappear { saveServerURL() }
        // Another device can switch the model at any time, and downloads report progress here.
        .task(id: enabled) {
            while enabled, !Task.isCancelled {
                if hasToken, switchingTo == nil, focus == nil { await refresh() }
                try? await Task.sleep(for: .seconds(5))
            }
        }
    }

    @ViewBuilder
    private var connectionSection: some View {
        SettingsSectionHeader(title: "Connection")

        SettingsCard {
            field(String(localized: "Server address")) {
                TextField(GodseyeServerSettings.defaultServerURL, text: $serverURL)
                    .keyboardType(.URL)
                    .textContentType(.URL)
                    .submitLabel(.done)
                    .focused($focus, equals: .url)
                    .accessibilityLabel(String(localized: "Server address"))
            }

            SettingsDivider()

            field(String(localized: "Access token")) {
                SecureField(
                    hasToken ? String(localized: "Saved in Keychain") : String(localized: "Paste your token"),
                    text: $tokenDraft
                )
                .submitLabel(.go)
                .focused($focus, equals: .token)
                .onSubmit { Task { await connect() } }
                .accessibilityLabel(String(localized: "Access token"))
            }

            SettingsDivider()

            HStack(spacing: 12) {
                statusLabel
                Spacer(minLength: 8)
                Button {
                    Task { await connect() }
                } label: {
                    Text("Test connection")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(HexTheme.textBase)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(HexTheme.layer02, in: Capsule())
                }
                .buttonStyle(.plain)
                .disabled(status == .connecting || switchingTo != nil)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(minHeight: 54)

            if hasToken {
                SettingsDivider()
                Button(role: .destructive) {
                    removeToken()
                } label: {
                    Text("Remove token")
                        .font(.body)
                        .foregroundStyle(HexTheme.danger)
                        .frame(maxWidth: .infinity, minHeight: 50, alignment: .leading)
                        .padding(.horizontal, 16)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(switchingTo != nil)
            }
        }
    }

    @ViewBuilder
    private var statusLabel: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            switch status {
            case .idle:
                HexStatusDot(color: HexTheme.textFaint)
                Text("Not connected")
            case .connecting:
                HexStatusDot(color: HexTheme.warmMic)
                Text("Connecting…")
            case .connected:
                HexStatusDot(color: HexTheme.success)
                Text("Connected")
            case .failed(let message):
                HexStatusDot(color: HexTheme.danger)
                Text(message)
            }
        }
        .font(.footnote)
        .foregroundStyle(HexTheme.textMuted)
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var activeModelSection: some View {
        SettingsSectionHeader(title: "Active model")

        SettingsCard {
            HStack(spacing: 12) {
                SettingsRowLabel(
                    title: activeModelName,
                    detail: String(localized: "Shared by all your devices that use Godseye")
                )
                Spacer(minLength: 8)
                if switchingTo != nil { ProgressView() }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(minHeight: 54)
            .accessibilityElement(children: .combine)
        }
    }

    @ViewBuilder
    private var modelsSection: some View {
        SettingsSectionHeader(title: "Models on Godseye")

        SettingsCard {
            ForEach(Array(models.enumerated()), id: \.element.id) { index, model in
                if index > 0 { SettingsDivider() }
                row(for: model)
            }
        }

        if let modelError {
            Text(modelError)
                .font(.footnote)
                .foregroundStyle(HexTheme.danger)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 16)
        }

        Text("Switching changes the model for every device that uses Godseye. Godseye keeps one model in memory at a time.")
            .font(.footnote)
            .foregroundStyle(HexTheme.textMuted)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 16)
    }

    private func row(for model: GodseyeModel) -> some View {
        HStack(spacing: 12) {
            SettingsRowLabel(title: model.name, detail: detail(for: model))
            Spacer(minLength: 8)
            if model.id == activeModel, switchingTo == nil {
                Image(systemName: "checkmark")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(HexTheme.success)
                    .accessibilityLabel(String(localized: "Active"))
            } else if model.id == switchingTo || model.isDownloading {
                ProgressView()
            } else {
                Button {
                    Task { model.installed ? await activate(model) : await download(model) }
                } label: {
                    Text(model.installed ? "Use" : "Download")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(HexTheme.textBase)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(HexTheme.layer02, in: Capsule())
                }
                .buttonStyle(.plain)
                .disabled(switchingTo != nil)
                .accessibilityLabel(
                    model.installed
                        ? String(localized: "Use \(model.name) on every device")
                        : String(localized: "Download \(model.name) to Godseye")
                )
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .frame(minHeight: 54)
    }

    private func detail(for model: GodseyeModel) -> String {
        let size = model.bytes.formatted(.byteCount(style: .file))
        guard !model.installed, let download = model.download else { return "\(model.detail) · \(size)" }
        return "\(download) · \(size)"
    }

    private func field(_ title: String, @ViewBuilder input: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title)
                .font(.footnote)
                .foregroundStyle(HexTheme.textMuted)
                .accessibilityHidden(true)
            input()
                .font(.body)
                .foregroundStyle(HexTheme.textBase)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    HexTheme.layer01,
                    in: RoundedRectangle(cornerRadius: HexTheme.controlRadius, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: HexTheme.controlRadius, style: .continuous)
                        .strokeBorder(HexTheme.borderStrong, lineWidth: 0.5)
                )
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
    }

    private func saveServerURL() {
        let settings = GodseyeServerSettings()
        let previous = settings.serverURL
        settings.serverURL = serverURL
        serverURL = settings.serverURL
        guard serverURL != previous else { return }
        activeModel = ""
        models = []
        status = .idle
    }

    /// Saves what's typed, then checks the connection.
    private func connect() async {
        focus = nil
        saveServerURL()
        modelError = nil
        do {
            if !tokenDraft.isEmpty {
                try GodseyeServerSettings().saveToken(tokenDraft)
                tokenDraft = ""
                hasToken = !GodseyeServerSettings().token.isEmpty
            }
        } catch {
            status = .failed(error.localizedDescription)
            return
        }
        status = .connecting
        await refresh()
    }

    private func removeToken() {
        do {
            try GodseyeServerSettings().saveToken("")
            tokenDraft = ""
            hasToken = false
            models = []
            status = .idle
        } catch {
            status = .failed(error.localizedDescription)
        }
    }

    private func refresh() async {
        let server = GodseyeServerSettings().serverURL
        let result: Result<GodseyeCatalog, any Error>
        do {
            try await client.fetchHealth()
            result = .success(try await client.fetchModels())
        } catch {
            result = .failure(error)
        }
        // The page moved on while this was on its way: turned off, signed out, switching model or
        // pointed at another server.
        guard !Task.isCancelled, enabled, hasToken || status == .connecting, switchingTo == nil,
              server == GodseyeServerSettings().serverURL
        else { return }
        switch result {
        case .success(let catalog):
            models = catalog.models
            activeModel = GodseyeServerSettings().syncedActiveModel
            status = .connected
        case .failure(let error):
            status = .failed(error.localizedDescription)
        }
    }

    private func activate(_ model: GodseyeModel) async {
        guard switchingTo == nil else { return }
        switchingTo = model.id
        modelError = nil
        do {
            try await client.setActiveModel(model.id)
        } catch {
            modelError = error.localizedDescription
        }
        switchingTo = nil
        activeModel = GodseyeServerSettings().syncedActiveModel
        await refresh()
    }

    private func download(_ model: GodseyeModel) async {
        modelError = nil
        do {
            try await client.downloadModel(model.id)
        } catch {
            modelError = error.localizedDescription
        }
        await refresh()
    }
}
