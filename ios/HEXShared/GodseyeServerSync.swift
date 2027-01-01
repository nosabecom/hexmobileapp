import Foundation
import Security

/// The optional private server's switch, address, token and last known active model.
///
/// Off by default: Hex's on-device speech needs no server and no token, and while this is off
/// `GodseyeServerClient` makes no requests at all.
nonisolated struct GodseyeServerSettings {
    static let defaultServerURL = "https://godseye.tail3123d8.ts.net:8444"

    private enum Key {
        static let enabled = "godseye.enabled"
        static let serverURL = "godseye.serverURL"
        static let activeModel = "godseye.syncedActiveModel"
    }

    private let defaults: UserDefaults?

    init(defaults: UserDefaults? = KeyboardBridge.sharedDefaults) {
        self.defaults = defaults
    }

    var isEnabled: Bool {
        get { defaults?.bool(forKey: Key.enabled) ?? false }
        nonmutating set { defaults?.set(newValue, forKey: Key.enabled) }
    }

    /// Setting a different address forgets the last server's active model; a blank one goes back
    /// to the default.
    var serverURL: String {
        get { defaults?.string(forKey: Key.serverURL) ?? Self.defaultServerURL }
        nonmutating set {
            let previous = serverURL
            let trimmed = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                defaults?.removeObject(forKey: Key.serverURL)
            } else {
                defaults?.set(trimmed, forKey: Key.serverURL)
            }
            if serverURL != previous { syncedActiveModel = "" }
        }
    }

    /// The model every device shares, as the server last reported it. Only for display: it is
    /// empty until a server reports one and is never sent with a recording.
    var syncedActiveModel: String {
        get { defaults?.string(forKey: Key.activeModel) ?? "" }
        nonmutating set { defaults?.set(newValue, forKey: Key.activeModel) }
    }

    /// The access token, in the Keychain. Empty when there is none.
    var token: String { GodseyeKeychain.read() ?? "" }

    /// Saves the token; an empty one removes it.
    func saveToken(_ token: String) throws {
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        // It goes in a header, so nothing that could end the line.
        guard trimmed.unicodeScalars.allSatisfy({ $0.isASCII && $0.value > 32 && $0.value != 127 }) else {
            throw GodseyeServerError.invalidToken
        }
        try GodseyeKeychain.write(trimmed)
    }

    /// An HTTPS address with no credentials, query or fragment, so the token is never sent in
    /// the clear.
    static func baseURL(from text: String) -> URL? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parts = URLComponents(string: trimmed),
              parts.scheme?.lowercased() == "https",
              let host = parts.host, !host.isEmpty,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil
        else { return nil }
        return parts.url
    }
}

/// One generic password, shared with the keyboard through the App Group where signing allows it.
private nonisolated enum GodseyeKeychain {
    private static var item: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "dev.nosa.hexkeyboard.godseye",
            kSecAttrAccount as String: "server-token",
        ]
    }

    static func read() -> String? {
        var query = item
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data
        else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func write(_ token: String) throws {
        guard !token.isEmpty else {
            let status = SecItemDelete(item as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else {
                throw GodseyeServerError.keychain(status)
            }
            return
        }
        // Updating in place keeps the saved token if the new one can't be stored.
        let values: [String: Any] = [kSecValueData as String: Data(token.utf8)]
        var status = SecItemUpdate(item as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            var new = item.merging(values) { $1 }
            // The keyboard may ask while the device is locked again; backups never carry it.
            new[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            new[kSecAttrAccessGroup as String] = KeyboardBridge.appGroup
            status = SecItemAdd(new as CFDictionary, nil)
            if status == errSecMissingEntitlement {
                // A sideloaded or unsigned build without the group: this target's own Keychain.
                new[kSecAttrAccessGroup as String] = nil
                status = SecItemAdd(new as CFDictionary, nil)
            }
        }
        guard status == errSecSuccess else { throw GodseyeServerError.keychain(status) }
    }
}

nonisolated enum GodseyeServerError: LocalizedError, Equatable {
    case disabled
    case invalidURL
    case invalidToken
    case missingToken
    case unauthorized
    case invalidModel
    /// The server has no `PUT /models/active` yet.
    case needsUpdate
    case rejected(status: Int, message: String?)
    case badResponse
    case keychain(OSStatus)

    var errorDescription: String? {
        switch self {
        case .disabled: String(localized: "Godseye is turned off.")
        case .invalidURL: String(localized: "Enter an address that starts with https://.")
        case .invalidToken: String(localized: "That token has spaces or characters a token can't have.")
        case .missingToken: String(localized: "Add your access token first.")
        case .unauthorized: String(localized: "The server didn't accept this token.")
        case .invalidModel: String(localized: "That model name isn't valid.")
        case .needsUpdate: String(localized: "Update the Hex server on Godseye to switch models from here.")
        case .rejected(let status, let message):
            message ?? String(localized: "The server answered with error \(status).")
        case .badResponse: String(localized: "The server's answer couldn't be read.")
        case .keychain(let status): String(localized: "The token couldn't be saved (Keychain error \(Int(status))).")
        }
    }
}

nonisolated struct GodseyeHealth: Decodable, Equatable, Sendable {
    /// Missing from servers older than the shared active model.
    let activeModel: String?
    /// The model in memory now; nil while none is loaded.
    let model: String?
    let ready: Bool

    enum CodingKeys: String, CodingKey {
        case activeModel = "active_model"
        case model, ready
    }
}

nonisolated struct GodseyeModel: Decodable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
    let detail: String
    let bytes: Int64
    let installed: Bool
    let loaded: Bool
    /// The download's state in words, such as `Downloading 40%`.
    let download: String?

    var isDownloading: Bool { download?.hasPrefix("Downloading") == true }
}

nonisolated struct GodseyeCatalog: Decodable, Equatable, Sendable {
    let activeModel: String?
    let models: [GodseyeModel]

    enum CodingKeys: String, CodingKey {
        case activeModel = "active_model"
        case models
    }
}

nonisolated struct GodseyeTranscript: Decodable, Equatable, Sendable {
    let text: String
    /// Before AI cleanup; nil when cleanup didn't run.
    let rawText: String?
    /// The model that wrote it: the shared one, even if another device has just switched it.
    let model: String?

    enum CodingKeys: String, CodingKey {
        case text, model
        case rawText = "raw_text"
    }
}

/// Talks to the Hex server on Godseye with whatever `GodseyeServerSettings` holds at the time.
nonisolated struct GodseyeServerClient: Sendable {
    private static let privateSession = URLSession(configuration: .ephemeral)

    private let session: URLSession

    init(session: URLSession = Self.privateSession) {
        self.session = session
    }

    @discardableResult
    func fetchHealth() async throws -> GodseyeHealth {
        let (health, server): (GodseyeHealth, String) = try await send("GET", "health", timeout: 15)
        sync(health.activeModel ?? health.model, from: server)
        return health
    }

    @discardableResult
    func fetchModels() async throws -> GodseyeCatalog {
        let (catalog, server): (GodseyeCatalog, String) = try await send("GET", "models", timeout: 15)
        sync(catalog.activeModel ?? catalog.models.first(where: \.loaded)?.id, from: server)
        return catalog
    }

    /// Switches the model for every device. Only for a model the user has just picked: the server
    /// unloads the current one.
    func setActiveModel(_ id: String) async throws {
        struct Answer: Decodable {
            let active_model: String
        }
        try Self.check(id)
        do {
            // Loading a few gigabytes onto the GPU can take a while.
            let (answer, server): (Answer, String) = try await send(
                "PUT", "models/active",
                body: JSONEncoder().encode(["model": id]), contentType: "application/json", timeout: 180
            )
            sync(answer.active_model, from: server)
        } catch GodseyeServerError.rejected(status: 404, _) {
            throw GodseyeServerError.needsUpdate
        }
    }

    /// Asks the server to download a model to itself; `fetchModels()` reports its progress.
    func downloadModel(_ id: String) async throws {
        struct Answer: Decodable {}
        try Self.check(id)
        let _: (Answer, String) = try await send("POST", "models/\(id)/download", timeout: 15)
    }

    /// Transcribes a mono 16 kHz PCM16 WAV of up to two minutes. It sends no `X-Hex-Model`, so
    /// the server always uses the model every device shares and never loads a second one.
    func transcribe(wavData: Data, contextBefore: String = "", contextAfter: String = "") async throws -> GodseyeTranscript {
        var headers = ["X-Hex-Postprocess": "1"]
        headers["X-Hex-Context-Before"] = Self.contextHeader(contextBefore, keepingEnd: true)
        headers["X-Hex-Context-After"] = Self.contextHeader(contextAfter, keepingEnd: false)
        let (transcript, server): (GodseyeTranscript, String) = try await send(
            "POST", "transcribe", body: wavData, contentType: "audio/wav", headers: headers, timeout: 90
        )
        sync(transcript.model, from: server)
        return transcript
    }

    /// Base64 of the text nearest the cursor. The server drops a header over 512 characters,
    /// which is 384 bytes, so it is cut between characters to fit.
    static func contextHeader(_ text: String, keepingEnd: Bool) -> String? {
        var kept: [Character] = []
        var bytes = 0
        let nearest = keepingEnd ? Array(text.suffix(256).reversed()) : Array(text.prefix(256))
        for character in nearest {
            bytes += character.utf8.count
            guard bytes <= 384 else { break }
            kept.append(character)
        }
        guard !kept.isEmpty else { return nil }
        return Data(String(keepingEnd ? kept.reversed() : kept).utf8).base64EncodedString()
    }

    private static func check(_ id: String) throws {
        guard isModelID(id) else { throw GodseyeServerError.invalidModel }
    }

    private static func isModelID(_ id: String) -> Bool {
        !id.isEmpty && id.utf8.allSatisfy { byte in
            (UInt8(ascii: "a")...UInt8(ascii: "z")).contains(byte)
                || (UInt8(ascii: "0")...UInt8(ascii: "9")).contains(byte)
                || byte == UInt8(ascii: "_")
        }
    }

    /// Keeps the reported model, unless the address has changed since the request went out.
    private func sync(_ model: String?, from server: String) {
        let settings = GodseyeServerSettings()
        guard let model, Self.isModelID(model), settings.serverURL == server,
              settings.syncedActiveModel != model
        else { return }
        settings.syncedActiveModel = model
    }

    /// The decoded answer, and the address it came from.
    private func send<Answer: Decodable>(
        _ method: String,
        _ path: String,
        body: Data? = nil,
        contentType: String? = nil,
        headers: [String: String] = [:],
        timeout: TimeInterval
    ) async throws -> (Answer, String) {
        let settings = GodseyeServerSettings()
        guard settings.isEnabled else { throw GodseyeServerError.disabled }
        let server = settings.serverURL
        guard let base = GodseyeServerSettings.baseURL(from: server) else { throw GodseyeServerError.invalidURL }
        let token = settings.token
        guard !token.isEmpty else { throw GodseyeServerError.missingToken }

        var request = URLRequest(url: base.appending(path: path), timeoutInterval: timeout)
        request.httpMethod = method
        request.httpBody = body
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        if let contentType { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue("ios-hex-mobile", forHTTPHeaderField: "X-Hex-Client")

        let (data, response) = try await session.data(for: request, delegate: GodseyeRedirectBlocker())
        guard let status = (response as? HTTPURLResponse)?.statusCode else { throw GodseyeServerError.badResponse }
        guard status == 200 else {
            if status == 401 { throw GodseyeServerError.unauthorized }
            let message = (try? JSONDecoder().decode([String: String].self, from: data))?["error"]
            throw GodseyeServerError.rejected(status: status, message: message)
        }
        guard let answer = try? JSONDecoder().decode(Answer.self, from: data) else {
            throw GodseyeServerError.badResponse
        }
        return (answer, server)
    }
}

/// The server never redirects, so the token and audio don't follow anyone who does.
private nonisolated final class GodseyeRedirectBlocker: NSObject, URLSessionTaskDelegate, Sendable {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping @Sendable (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}
