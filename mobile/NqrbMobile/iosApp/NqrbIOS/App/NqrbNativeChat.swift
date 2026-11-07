import Foundation
import Nqrb
import SignalRClient

final class NqrbNativeChatHost: NSObject, NqrbIosChatHost, @unchecked Sendable {
    private let lock = NSLock()
    private weak var sink: NqrbIosChatSink?
    private let disk: NqrbChatDisk?
    private let voice: NqrbChatMedia?
    private var account: NqrbChatAccount?
    private var foreground = true
    private var newest: Int64 = -1
    private var invalidThrough: Int64 = -1
    private var connections: [Int64: HubConnection] = [:]
    private var active: Int64?
    private var authorityRevision: Int64 = 0

    override init() {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        let store = support.flatMap { try? NqrbChatDisk(root: $0.appendingPathComponent("NqrbChat", isDirectory: true)) }
        disk = store; voice = store.map { NqrbChatMedia(disk: $0) }
        super.init()
        voice?.event = { [weak self] name, payload in self?.currentSink()?.onChatMediaEvent(name: name, payloadJson: payload) }
    }
    func attachChatSink(sink: NqrbIosChatSink) { locked { self.sink = sink } }
    func storage(operation: String, requestJson: String) -> String? {
        if operation == "deleteAccount",
           let object = try? JSONSerialization.jsonObject(with: Data(requestJson.utf8)) as? [String: Any],
           let scope = object["scope"],
           let data = try? JSONSerialization.data(withJSONObject: scope),
           let owner = try? JSONDecoder().decode(NqrbChatAccount.self, from: data),
           locked({ account == owner }) { voice?.shutdown() }
        do {
            guard let disk else { return operation == "readDraft" ? NqrbChatDraftRead.temporary.json : nil }
            return try disk.perform(operation, request: requestJson)
        } catch {
            NqrbSafeDiagnostics.record(.audio, error: error)
            return operation == "readDraft" ? NqrbChatDraftRead.temporary.json : nil
        }
    }
    func media(operation: String, requestJson: String) -> String? { voice?.perform(operation, request: requestJson) }
    func updateChatAccount(scopeJson: String?) {
        let value = scopeJson.flatMap { try? JSONDecoder().decode(NqrbChatAccount.self, from: Data($0.utf8)) }
        let changed = locked { () -> Bool in
            guard account != value else { return false }
            authorityRevision += 1; account = value; return true
        }
        if changed { invalidateAll(); voice?.updateAccount(value) }
    }
    func setChatForeground(allowed: Bool) {
        locked { if foreground != allowed { authorityRevision += 1 }; foreground = allowed }
        if !allowed { invalidateAll() }
        voice?.setForeground(allowed)
    }
    private func invalidateAll() {
        let stale = locked { () -> [HubConnection] in
            invalidThrough = max(invalidThrough, newest); active = nil
            let result = Array(connections.values); connections.removeAll(); return result
        }
        for value in stale { Task { await value.stop() } }
    }
    func connectChat(hubUrl: String, accessToken: String, generation: Int64,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        let once = NativeCompletion(completion)
        guard let authority = locked({ foreground && account != nil ? authorityRevision : nil }) else { return once.fail() }
        let timeout = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: 7_000_000_000) } catch { return }
            self?.disconnectChat(generation: generation); once.fail()
        }
        Task { [weak self] in
            guard let self else { timeout.cancel(); return once.fail() }
            var options = HttpConnectionOptions()
            options.accessTokenFactory = { accessToken }; options.logMessageContent = false; options.timeout = 7
            let connection = HubConnectionBuilder().withUrl(url: hubUrl, options: options)
                .withKeepAliveInterval(keepAliveInterval: 5).withServerTimeout(serverTimeout: 30).build()
            await connection.on("chat_message") { [weak self, weak connection] (value: NqrbChatMessageEvent) in
                guard let self, let connection, current(connection, generation),
                      let payload = try? JSONEncoder().encode(value) else { return }
                currentSink()?.onChatEvent(name: "chat_message", payloadJson: String(decoding: payload, as: UTF8.self), generation: generation)
            }
            await connection.on("chat_presence") { [weak self, weak connection] (value: NqrbChatPresenceEvent) in
                guard let self, let connection, current(connection, generation),
                      let payload = try? JSONEncoder().encode(value) else { return }
                currentSink()?.onChatEvent(name: "chat_presence", payloadJson: String(decoding: payload, as: UTF8.self), generation: generation)
            }
            await connection.onClosed { [weak self, weak connection] _ in
                guard let self, let connection else { return }
                let owned = locked { () -> Bool in
                    guard self.connections[generation] === connection else { return false }
                    self.connections[generation] = nil
                    if self.active == generation { self.active = nil }
                    return true
                }
                if owned { currentSink()?.onChatClosed(generation: generation) }
            }
            let accepted = locked { () -> Bool in
                guard self.foreground, self.account != nil, authority == self.authorityRevision,
                      generation > self.invalidThrough, generation >= self.newest else { return false }
                self.newest = generation; self.connections[generation] = connection; return true
            }
            guard accepted else { timeout.cancel(); await connection.stop(); return once.fail() }
            do {
                try await connection.start()
                let adopted = locked { () -> Bool in
                    guard self.foreground, self.account != nil, authority == self.authorityRevision, generation > self.invalidThrough,
                          generation == self.newest, self.connections[generation] === connection else { return false }
                    self.active = generation; return true
                }
                guard adopted else { disconnectChat(generation: generation); timeout.cancel(); return once.fail() }
                timeout.cancel(); once.succeed()
            } catch {
                disconnectChat(generation: generation); timeout.cancel()
                NqrbSafeDiagnostics.record(.connect, error: error); once.fail()
            }
        }
    }
    func disconnectChat(generation: Int64) {
        let stale = locked { () -> HubConnection? in
            invalidThrough = max(invalidThrough, generation)
            if active == generation { active = nil }
            return connections.removeValue(forKey: generation)
        }
        if let stale { Task { await stale.stop() } }
    }
    func chatPresence(requestJson: String, generation: Int64,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        let once = NativeCompletion(completion)
        guard let connection = locked({ connections[generation] }), current(connection, generation),
              let request = try? JSONDecoder().decode(NqrbChatPresenceRequest.self, from: Data(requestJson.utf8)) else { return once.fail() }
        let timeout = Task {
            do { try await Task.sleep(nanoseconds: 5_000_000_000) } catch { return }; once.fail()
        }
        Task { [weak self] in
            do {
                try await connection.invoke(method: "SetChatPresence", arguments: request)
                timeout.cancel()
                guard self?.current(connection, generation) == true else { return once.fail() }
                once.succeed()
            } catch { timeout.cancel(); once.fail() }
        }
    }
    private func current(_ connection: HubConnection, _ generation: Int64) -> Bool {
        locked { foreground && account != nil && active == generation && generation > invalidThrough && connections[generation] === connection }
    }
    private func currentSink() -> NqrbIosChatSink? { locked { sink } }
    @discardableResult private func locked<T>(_ action: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return action() }
}
private struct NqrbChatMessageEvent: Codable, Sendable {
    let applicationId: String; let conversationId: String; let messageId: String
    let sequence: Int64; let kind: String; let createdAtUtc: String
}
private struct NqrbChatPresenceEvent: Codable, Sendable {
    let applicationId: String; let conversationId: String; let subjectId: String
    let state: String; let changedAtUtc: String; let expiresAtUtc: String
}
private struct NqrbChatPresenceRequest: Codable, Sendable { let conversationId: String; let state: String }
