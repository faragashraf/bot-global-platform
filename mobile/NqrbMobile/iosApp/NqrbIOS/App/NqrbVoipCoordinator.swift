import Foundation

// This entire state is one atomic, device-only Keychain value. No bearer or
// account credential is retained. Requests below are never diagnostics.
struct NqrbVoipRegistrationRecord: Codable, Equatable {
    enum Phase: String, Codable { case stable, putUnknown, preparing, commitUnknown, loggedOut }
    struct Receipt: Codable, Equatable {
        let registrationId: String
        let generation: Int64
        let expiresAtUtc: String
    }
    struct Request: Codable, Equatable {
        let method: String
        let path: String
        let operation: String
        let body: Data
        let epoch: Int64
    }
    var installationId: String
    var possessionSecret: String
    var epoch: Int64 = 0
    var phase = Phase.loggedOut
    var account: String?
    var anchors: [String] = []
    var receipt: Receipt?
    var request: Request?
    var deadline: Int64 = 0
    var priorAuthorityExpiry: Int64 = 0
    var token: String?
    var rejectedToken: String?
    var active = false
    var invalidated = false
    // Latest OS intent is independent of the exact in-flight request body.
    var latestToken: String?
    var recoveryNeeded: Bool?
    var createProbeAllowed: Bool?
    var recoveryFence: Int64?

    func validate() -> Bool {
        guard NqrbVoipPayload.uuid(installationId) != nil,
              Data(base64Encoded: possessionSecret)?.count == 32,
              anchors.count <= 2, Set(anchors).count == anchors.count,
              anchors.allSatisfy({ NqrbVoipPayload.uuid($0) != nil }), epoch >= 0 else { return false }
        if phase == .loggedOut { return request == nil && account == nil && receipt == nil && token == nil && !active }
        if phase == .stable { return request == nil && anchors.count <= 2 }
        guard let request, request.epoch == epoch, request.body.count < 16_384, account != nil else { return false }
        if phase == .commitUnknown { return anchors.count == 2 && anchors.last == request.operation && request.path == "/transfer" }
        if phase == .preparing { return !anchors.isEmpty && !anchors.contains(request.operation) && request.path == "/transfer/prepare" }
        return request.path.isEmpty
    }
}

final class NqrbVoipRegistrationMachine {
    typealias Record = NqrbVoipRegistrationRecord
    private(set) var record: Record
    private let save: (Data) -> Bool
    private let uuid: () -> String
    private(set) var storageBlocked = false
    private var deferredLogout = false
    private var deferredAuthorityExpiry: Int64 = 0
    private let encoder: JSONEncoder = { let e = JSONEncoder(); e.outputFormatting = [.sortedKeys]; return e }()
    init(record: Record, save: @escaping (Data) -> Bool, uuid: @escaping () -> String = { UUID().uuidString.lowercased() }) throws {
        guard record.validate() else { throw Failure.invalid }
        self.record = record; self.save = save; self.uuid = uuid
    }
    enum Failure: Error { case invalid, storage }
    private func persist(_ next: Record) throws {
        guard next.validate() else { throw Failure.invalid }
        guard save(try encoder.encode(next)) else { storageBlocked = true; throw Failure.storage }
        record = next
        storageBlocked = false
    }
    func logout(authorityExpiry: Int64? = nil) throws {
        deferredLogout = true
        deferredAuthorityExpiry = max(deferredAuthorityExpiry, authorityExpiry ?? 0)
        var next = record
        next.priorAuthorityExpiry = max(next.priorAuthorityExpiry, deferredAuthorityExpiry)
        next.epoch += 1
        // PUT can have either the previous or proposed binding. Its old session
        // must expire before cross-session recovery unless explicit revocation is
        // proved externally; there is no old bearer retained to retry logout.
        if next.phase == .putUnknown { next.deadline = max(next.deadline, next.priorAuthorityExpiry) }
        next.recoveryFence = max(next.recoveryFence ?? 0, next.priorAuthorityExpiry)
        next.phase = .loggedOut; next.account = nil; next.request = nil
        next.receipt = nil; next.token = nil; next.latestToken = nil; next.active = false
        try persist(next)
        deferredLogout = false
        deferredAuthorityExpiry = 0
    }
    func invalidateToken() throws {
        var next = record; next.invalidated = true; next.active = false
        next.rejectedToken = next.latestToken ?? next.token; next.latestToken = nil
        try persist(next)
    }
    func intent(token: String?) throws {
        if deferredLogout { try logout() }
        var next = record; next.latestToken = token
        try persist(next)
    }
    private func request(_ next: inout Record, method: String, path: String, operation: String, fields: [String: Any]) throws -> Record.Request {
        var body = fields
        body["installationId"] = next.installationId; body["possessionSecret"] = next.possessionSecret
        let value = Record.Request(method: method, path: path, operation: operation,
            body: try JSONSerialization.data(withJSONObject: body, options: [.sortedKeys]), epoch: next.epoch)
        next.request = value
        return value
    }
    // One explicit step. No timeout path invents a fresh operation or retries a
    // mutating request in a loop. A prepare success may yield exactly one commit.
    func begin(account: String, token: String?, authorityExpiry: Int64, now: Int64) throws -> Record.Request? {
        if deferredLogout { try logout() }
        try intent(token: token)
        var next = record
        if let owner = next.account, owner != account { try logout(); next = record }
        if next.recoveryNeeded == true {
            guard now >= next.deadline else { return nil }
            if next.phase == .putUnknown && now < next.priorAuthorityExpiry { return try reconcileRequest() }
            if next.phase == .stable || next.phase == .putUnknown {
                next.recoveryFence = max(next.recoveryFence ?? 0, next.priorAuthorityExpiry)
            }
            // A conflict never guesses a generation or resets installation keys.
            // Re-enter explicit prepare only after the old request is fenced.
            next.epoch += 1; next.request = nil; next.receipt = nil; next.active = false
            next.account = nil; next.token = nil; next.phase = .loggedOut
            next.recoveryNeeded = false
            try persist(next)
        }
        if let pending = next.request {
            // Retrying with refreshed authority may extend this same server
            // session. Persist that fence before sending the old exact body.
            next.priorAuthorityExpiry = max(next.priorAuthorityExpiry, authorityExpiry)
            try persist(next)
            if next.phase == .preparing || next.phase == .commitUnknown {
                if next.invalidated { return try reconcileRequest() }
                if now < next.deadline { return pending }
                // After a lost commit reconcile this same authenticated session
                // first. A conflict is not permission to create a third anchor.
                return try reconcileRequest()
            }
            if pending.method == "PUT" && next.invalidated { return try reconcileRequest() }
            return pending
        }
        guard let token, token.count >= 32, token.count <= 512,
              token.allSatisfy({ $0.isHexDigit }), token != next.rejectedToken else {
            if next.invalidated, next.receipt != nil, next.account == account { return try deleteRequest() }
            return nil
        }
        if next.phase == .loggedOut {
            guard now >= next.deadline else { return nil }
            next.epoch += 1; next.account = account; next.priorAuthorityExpiry = authorityExpiry
            next.token = token; next.latestToken = token; next.invalidated = false
            if next.createProbeAllowed == true, now >= (next.recoveryFence ?? Int64.max), let anchor = next.anchors.first {
                // Create-only, after all previous writers/reservations expired.
                // Reuse a known anchor, not a third possible binding. An occupied
                // installation conflicts; this is never a version/owner guess.
                next.phase = .putUnknown; next.createProbeAllowed = false
                let result = try request(&next, method: "PUT", path: "", operation: anchor,
                    fields: ["token": token, "operationId": anchor, "expectedGeneration": 0, "rebind": false])
                try persist(next); return result
            }
            let op = uuid()
            if next.anchors.isEmpty {
                next.phase = .putUnknown; next.anchors = [op]
                let result = try request(&next, method: "PUT", path: "", operation: op,
                    fields: ["token": token, "operationId": op, "expectedGeneration": 0, "rebind": false])
                try persist(next); return result
            }
            next.phase = .preparing; next.deadline = now + 30_000
            let result = try request(&next, method: "POST", path: "/transfer/prepare", operation: op,
                fields: ["candidates": next.anchors, "token": token, "operationId": op, "deadlineUnixMs": next.deadline])
            try persist(next); return result
        }
        if next.invalidated, next.receipt != nil { return try deleteRequest() }
        if next.token == token && next.active { return try reconcileRequest() }
        guard let receipt = next.receipt, !next.anchors.isEmpty else { return try reconcileRequest() }
        // A 410 readback can leave two candidate anchors but fences both old
        // versioned requests. Reusing one under the read-back generation keeps
        // the uncertainty set at two; a fresh third UUID would be unsafe.
        let op = next.anchors.count == 2 ? next.anchors.last! : uuid()
        next.phase = .putUnknown; if !next.anchors.contains(op) { next.anchors.append(op) }
        next.token = token; next.priorAuthorityExpiry = authorityExpiry; next.active = false
        let result = try request(&next, method: "PUT", path: "", operation: op,
            fields: ["token": token, "operationId": op, "registrationId": receipt.registrationId,
                     "expectedGeneration": receipt.generation, "rebind": false])
        try persist(next); return result
    }
    func reconcileRequest() throws -> Record.Request? {
        guard record.account != nil else { return nil }
        var fields: [String: Any] = ["installationId": record.installationId, "possessionSecret": record.possessionSecret]
        if let receipt = record.receipt { fields["registrationId"] = receipt.registrationId }
        return Record.Request(method: "POST", path: "/reconcile", operation: reconciliationIdentity,
            body: try JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys]), epoch: record.epoch)
    }
    private var reconciliationIdentity: String {
        "reconcile:\(record.request?.operation ?? record.anchors.joined(separator: ",")):\(record.receipt?.generation ?? 0)"
    }
    private func deleteRequest() throws -> Record.Request? {
        guard let receipt = record.receipt, record.account != nil else { return nil }
        var next = record; next.phase = .putUnknown; next.active = false
        // Superseding an uncertain PUT revokes all of its local callbacks. The
        // server CAS, not this local epoch, fences a late network commit.
        next.epoch += 1
        let op = uuid()
        let result = try request(&next, method: "DELETE", path: "", operation: op,
            fields: ["operationId": op, "registrationId": receipt.registrationId, "expectedGeneration": receipt.generation])
        try persist(next); return result
    }
    func complete(_ sent: Record.Request, status: Int, data: Data, now: Int64) throws -> Record.Request? {
        guard sent.epoch == record.epoch, record.account != nil,
              (sent.path == "/reconcile" && sent.operation == reconciliationIdentity) || sent == record.request else { return nil }
        guard !storageBlocked, !deferredLogout, data.count <= 16_384 else { return nil }
        if status == 409 || status == 410 {
            var next = record; next.active = false
            if sent.path == "/reconcile" {
                next.recoveryNeeded = true
                if next.phase == .preparing { next.createProbeAllowed = true }
            }
            try persist(next)
            return sent.path == "/reconcile" ? nil : try reconcileRequest()
        }
        guard status == 200 else { return nil }
        var next = record
        if sent.path == "/transfer/prepare" {
            guard !next.invalidated, next.latestToken == next.token else { return nil }
            guard now < next.deadline,
                  let body = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let source = body["matchedCandidate"] as? String, next.anchors.contains(source),
                  let capability = body["capability"] as? String, !capability.isEmpty, capability.count <= 4096,
                  let token = next.token else { throw Failure.invalid }
            next.phase = .commitUnknown
            next.anchors = [source, sent.operation] // Discard the complete Preparing request/candidate array.
            let commit = try request(&next, method: "POST", path: "/transfer", operation: sent.operation,
                fields: ["predecessorOperationId": source, "operationId": sent.operation, "token": token,
                         "preparationCapability": capability])
            try persist(next); return commit
        }
        if sent.path == "/reconcile" {
            struct State: Decodable { let receipt: Record.Receipt; let active: Bool; let tokenReplacementRequired: Bool; let lastClientOperationId: String? }
            let value = try JSONDecoder().decode(State.self, from: data)
            guard NqrbVoipPayload.uuid(value.receipt.registrationId) != nil, value.receipt.generation > 0,
                  value.receipt.generation >= (next.receipt?.generation ?? 0) else { throw Failure.invalid }
            if next.phase == .putUnknown, let pending = next.request,
               value.lastClientOperationId != pending.operation {
                let body = try JSONSerialization.jsonObject(with: pending.body) as? [String: Any]
                let expected = (body?["expectedGeneration"] as? NSNumber)?.int64Value ?? Int64.max
                // Reading the predecessor is not proof a delayed PUT/DELETE
                // cannot still commit. Preserve its exact request and two
                // anchors until its operation is observed or its CAS is fenced.
                if value.receipt.generation <= expected {
                    if next.invalidated, pending.method == "PUT",
                       value.receipt.generation == expected,
                       value.receipt.registrationId == next.receipt?.registrationId,
                       value.lastClientOperationId.map(next.anchors.contains) == true {
                        // Keep BOTH possible binding anchors. Retire the exact
                        // authenticated predecessor generation. If P1 wins the
                        // race, DELETE conflicts and the next read discovers P1;
                        // if DELETE wins, P1 can never commit at this generation.
                        next.receipt = value.receipt; next.active = false
                        try persist(next)
                        return try deleteRequest()
                    }
                    next.active = false; try persist(next); return nil
                }
            }
            // Only an already-known binding anchor can settle an uncertain write.
            if next.phase != .stable {
                if let op = value.lastClientOperationId, next.anchors.contains(op) {
                    next.anchors = [op]
                } else if value.lastClientOperationId == nil && !value.active && value.tokenReplacementRequired {
                    // Provider 410 clears LastOperationId, but retains the binding
                    // anchor. Exact authenticated reconcile proves this session.
                    // Keep both known anchors until a successful versioned PUT.
                    if next.phase == .commitUnknown { next.anchors = [next.request!.operation] }
                } else if next.request?.method == "DELETE", value.lastClientOperationId == next.request?.operation {
                    next.invalidated = false
                } else { return nil }
            }
            next.receipt = value.receipt; next.active = value.active && !next.invalidated
            if value.tokenReplacementRequired { next.rejectedToken = next.token; next.active = false }
            next.phase = .stable; next.request = nil; next.recoveryNeeded = false
            // An inactive same-session readback settles invalidation even when
            // a DELETE response was lost. The rejected token remains banned.
            if !value.active { next.invalidated = false }
            try persist(next)
            // Advance only a real OS replacement intent, under this same
            // authenticated session. send() bounds the entire request chain.
            if let latest = next.latestToken, latest != next.rejectedToken,
               next.invalidated || latest != next.token || !next.active {
                return try begin(account: next.account!, token: latest,
                    authorityExpiry: next.priorAuthorityExpiry, now: now)
            }
            return nil
        }
        let receipt = try JSONDecoder().decode(Record.Receipt.self, from: data)
        guard NqrbVoipPayload.uuid(receipt.registrationId) != nil, receipt.generation > 0 else { throw Failure.invalid }
        next.receipt = receipt
        if sent.method != "DELETE" { next.anchors = [sent.operation] }
        else { next.invalidated = false }
        next.phase = .stable; next.request = nil; next.active = false
        next.recoveryNeeded = false; next.createProbeAllowed = false
        try persist(next)
        // PUT/commit receipt alone does not prove that a subsequent 410/DELETE
        // has not retired this generation. Strict same-session readback follows.
        return try reconcileRequest()
    }
}

struct NqrbVoipPayload: Equatable {
    let callId: String
    let registrationId: String
    let generation: Int64
    let expires: Int64
    static func uuid(_ value: String) -> String? {
        guard let id = UUID(uuidString: value), id.uuidString.lowercased() == value,
              value != "00000000-0000-0000-0000-000000000000" else { return nil }
        return value
    }
    init?(_ data: [AnyHashable: Any], now: Int64) {
        guard JSONSerialization.isValidJSONObject(data), let bytes = try? JSONSerialization.data(withJSONObject: data), bytes.count <= 2048,
              Set(data.keys.compactMap { $0 as? String }) == ["aps", "version", "callId", "expiresAtUtc", "registrationId", "generation"],
              (data["aps"] as? [String: Any])?.isEmpty == true,
              let version = data["version"] as? NSNumber, String(cString: version.objCType) != "c", version.stringValue == "1",
              let call = data["callId"] as? String, Self.uuid(call) != nil,
              let registration = data["registrationId"] as? String, Self.uuid(registration) != nil,
              let gen = data["generation"] as? NSNumber, String(cString: gen.objCType) != "c", gen.int64Value > 0,
              gen.stringValue == String(gen.int64Value),
              let expiry = data["expiresAtUtc"] as? String, let expires = Self.milliseconds(expiry) else { return nil }
        // U2 sends the original 45-second offer expiry. The 30-second server
        // delivery-claim lifetime is private and is not the offer lifetime.
        guard expires > now, expires - now <= 45_000 else { return nil }
        callId = call; registrationId = registration; generation = gen.int64Value; self.expires = expires
    }
    static func date(_ value: String) -> Date? {
        let formatter = ISO8601DateFormatter(); formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter.date(from: value) ?? ISO8601DateFormatter().date(from: value)
    }
    static func milliseconds(_ value: String) -> Int64? {
        // .NET emits up to seven fractional digits. Truncate to milliseconds,
        // exactly like Instant.toEpochMilliseconds(), without floating rounding.
        guard value.range(of: #"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,7})?(Z|\+00:00)$"#, options: .regularExpression) != nil else { return nil }
        let seconds = String(value.prefix(19)) + "Z"
        let formatter = ISO8601DateFormatter()
        guard let date = formatter.date(from: seconds), formatter.string(from: date) == seconds else { return nil }
        let fraction = value.dropFirst(19).first == "." ? String(value.dropFirst(20).prefix(while: { $0.isNumber })) : ""
        return Int64(date.timeIntervalSince1970) * 1000 + (Int64((fraction + "000").prefix(3)) ?? 0)
    }
}

final class NqrbVoipOnce {
    private let lock = NSLock()
    private var callback: (() -> Void)?
    init(_ callback: @escaping () -> Void) { self.callback = callback }
    func finish() { lock.lock(); let action = callback; callback = nil; lock.unlock(); action?() }
}

/// No redirects, cookies or unbounded response buffering for possession-bearing
/// requests. Each task owns its buffer and reports exactly one terminal result.
final class NqrbVoipRegistrationTransport: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private struct Pending {
        var data = Data()
        var response: HTTPURLResponse?
        let completion: (Data?, HTTPURLResponse?) -> Void
    }
    private let lock = NSLock()
    private var pending: [Int: Pending] = [:]
    private let configuration: URLSessionConfiguration
    private lazy var session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
    init(configuration: URLSessionConfiguration = .ephemeral) {
        configuration.timeoutIntervalForRequest = 6; configuration.timeoutIntervalForResource = 7
        configuration.urlCache = nil; configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        self.configuration = configuration
        super.init()
    }
    func send(_ request: URLRequest, completion: @escaping (Data?, HTTPURLResponse?) -> Void) {
        let task = session.dataTask(with: request)
        lock.lock(); pending[task.taskIdentifier] = Pending(completion: completion); lock.unlock()
        task.resume()
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard let http = response as? HTTPURLResponse, response.expectedContentLength <= 16_384 else {
            completionHandler(.cancel); return
        }
        lock.lock(); pending[dataTask.taskIdentifier]?.response = http; lock.unlock()
        completionHandler(.allow)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        let fits = pending[dataTask.taskIdentifier].map { $0.data.count + data.count <= 16_384 } == true
        if fits { pending[dataTask.taskIdentifier]?.data.append(data) }
        else { pending[dataTask.taskIdentifier]?.response = nil }
        lock.unlock()
        if !fits { dataTask.cancel() }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock(); let value = pending.removeValue(forKey: task.taskIdentifier); lock.unlock()
        value?.completion(error == nil ? value?.data : nil, error == nil ? value?.response : nil)
    }
}

#if os(iOS) && canImport(Nqrb)
import AVFAudio
import CallKit
import Nqrb
import PushKit
import Security
import UIKit

final class NqrbVoipKeychain {
    enum Read { case found(Data), missing, locked, failed }
    private var query: [String: Any] { [kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "com.botglobal.nqrb.voip.installation", kSecAttrAccount as String: "v1"] }
    // Non-secret fail-closed tombstones survive a locked Keychain. They contain
    // no account, token, proof, bearer or registration identifier.
    var logoutPending: Bool {
        get { UserDefaults.standard.object(forKey: "nqrb.voip.logout.pending") != nil }
        set { if !newValue { UserDefaults.standard.removeObject(forKey: "nqrb.voip.logout.pending") } }
    }
    private var logoutDeadline: Int64 {
        (UserDefaults.standard.dictionary(forKey: "nqrb.voip.logout.pending")?["deadline"] as? NSNumber)?.int64Value ?? Int64.max
    }
    func markLogout(expiry: Int64) {
        // One non-secret tombstone contains the latest observed authority fence,
        // including refreshes while a registration request was in flight.
        UserDefaults.standard.set(["deadline": NSNumber(value: expiry)], forKey: "nqrb.voip.logout.pending")
    }
    var invalidationPending: Bool {
        get { UserDefaults.standard.bool(forKey: "nqrb.voip.invalidation.pending") }
        set { UserDefaults.standard.set(newValue, forKey: "nqrb.voip.invalidation.pending") }
    }
    var tokenUpdatePending: Bool {
        get { UserDefaults.standard.bool(forKey: "nqrb.voip.token-update.pending") }
        set { UserDefaults.standard.set(newValue, forKey: "nqrb.voip.token-update.pending") }
    }
    func read() -> Read {
        var q = query; q[kSecReturnData as String] = true; q[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        switch SecItemCopyMatching(q as CFDictionary, &item) {
        case errSecSuccess: return (item as? Data).map(Read.found) ?? .failed
        case errSecItemNotFound: return .missing
        case errSecInteractionNotAllowed: return .locked
        default: return .failed
        }
    }
    func save(_ data: Data) -> Bool {
        let attributes: [String: Any] = [kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecSuccess { return true }
        guard status == errSecItemNotFound else { return false }
        var q = query; attributes.forEach { q[$0.key] = $0.value }
        return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
    }
    func loadOrCreate() -> NqrbVoipRegistrationMachine? {
        let record: NqrbVoipRegistrationRecord
        switch read() {
        case .found(let data): guard let stored = try? JSONDecoder().decode(NqrbVoipRegistrationRecord.self, from: data) else { return nil }; record = stored
        case .missing:
            var bytes = [UInt8](repeating: 0, count: 32)
            guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { return nil }
            record = NqrbVoipRegistrationRecord(installationId: UUID().uuidString.lowercased(), possessionSecret: Data(bytes).base64EncodedString())
            guard let data = try? JSONEncoder().encode(record), save(data) else { return nil }
        case .locked, .failed: return nil
        }
        guard let machine = try? NqrbVoipRegistrationMachine(record: record, save: save) else { return nil }
        do {
            if logoutPending { try machine.logout(authorityExpiry: logoutDeadline); logoutPending = false }
            if invalidationPending { try machine.invalidateToken(); invalidationPending = false; tokenUpdatePending = false }
            return machine
        } catch { return nil }
    }
}

final class NqrbVoipCoordinator: NSObject, PKPushRegistryDelegate, CXProviderDelegate, NqrbIosVoipEvents {
    private let provider: CXProvider
    private var registry: PKPushRegistry?
    private let callingHost: NqrbNativeCallingHost
    private let coreFactory: (NqrbIosVoipEvents) -> NqrbIosProcessCore
    private lazy var core = coreFactory(self)
    private let store = NqrbVoipKeychain()
    private var registration: NqrbVoipRegistrationMachine?
    private var pushToken: String?
    private var requestInFlight = false
    private var enrollmentPending = false
    private var epoch: Int64 = 0
    private var latestAuthorityExpiry: Int64 = 0
    private let baseURL: URL
    private final class Incoming {
        let id: UUID; let payload: NqrbVoipPayload?; let epoch: Int64
        var presented = false; var validated = false; var ended = false
        var reportAccepted = false; var systemEnded = false
        var accepted = false; var activated = false
        var adopted = false; var adoptionStarted = false; var answerStarted = false
        var completion: NqrbVoipOnce
        var answer: CXAnswerCallAction?
        var answerCompletion: NqrbVoipOnce?
        init(_ id: UUID, _ payload: NqrbVoipPayload?, _ epoch: Int64, _ completion: NqrbVoipOnce) {
            self.id = id; self.payload = payload; self.epoch = epoch; self.completion = completion
        }
    }
    private var incoming: Incoming?
    private var systemSession: AVAudioSession?
    private var systemCall: Incoming?
    private let transport: NqrbVoipRegistrationTransport
    init(callingHost: NqrbNativeCallingHost, baseURL: URL, registerForPushes: Bool = true,
         transport: NqrbVoipRegistrationTransport = NqrbVoipRegistrationTransport(),
         coreFactory: @escaping (NqrbIosVoipEvents) -> NqrbIosProcessCore) {
        self.callingHost = callingHost; self.baseURL = baseURL; self.coreFactory = coreFactory
        self.transport = transport
        let config = CXProviderConfiguration(); config.supportsVideo = false
        config.maximumCallsPerCallGroup = 1; config.maximumCallGroups = 1
        config.includesCallsInRecents = false; config.supportedHandleTypes = [.generic]
        provider = CXProvider(configuration: config)
        super.init()
        provider.setDelegate(self, queue: .main)
        if registerForPushes {
            let registry = PKPushRegistry(queue: .main); self.registry = registry
            registry.delegate = self; registry.desiredPushTypes = [.voIP]
        }
    }
    func attachCore() -> NqrbIosProcessCore { core }
    func foreground() { enroll() }
    func pushRegistry(_ registry: PKPushRegistry, didUpdate pushCredentials: PKPushCredentials, for type: PKPushType) {
        guard type == .voIP else { return }
        store.tokenUpdatePending = true
        pushToken = pushCredentials.token.map { String(format: "%02x", $0) }.joined()
        persistIntent()
        enroll()
    }
    func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        guard type == .voIP else { return }
        pushToken = nil; store.invalidationPending = true
        persistIntent()
        if let incoming { finish(incoming) }; enroll()
    }
    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
                      for type: PKPushType, completion: @escaping () -> Void) {
        receive(payload.dictionaryPayload, required: true, completion: completion)
    }
    @available(iOS 26.4, *)
    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingVoIPPushWith payload: PKPushPayload,
                      metadata: PKVoIPPushMetadata, withCompletionHandler completion: @escaping () -> Void) {
        receive(payload.dictionaryPayload, required: metadata.mustReport, completion: completion)
    }
    // The selector is imported from the actual SDK protocol, not a handwritten
    // Objective-C selector string. The offline simulator probe calls this.
    @available(iOS 26.4, *)
    static func implementsMetadataCallback(_ delegate: NSObject) -> Bool {
        delegate.responds(to: #selector(PKPushRegistryDelegate.pushRegistry(_:didReceiveIncomingVoIPPushWith:metadata:withCompletionHandler:)))
    }
    private func receive(_ dictionary: [AnyHashable: Any], required: Bool, completion: @escaping () -> Void) {
        let once = NqrbVoipOnce(completion)
        guard required else { once.finish(); return } // No fabricated presentation/receipt.
        let payload = NqrbVoipPayload(dictionary, now: now)
        let id = payload.flatMap { UUID(uuidString: $0.callId) } ?? UUID()
        let update = CXCallUpdate(); update.remoteHandle = CXHandle(type: .generic, value: "Incoming call")
        update.hasVideo = false; update.supportsHolding = false; update.supportsGrouping = false; update.supportsUngrouping = false
        // Mandatory report precedes all auth/network/permission work, including
        // malformed input and genuine duplicate UUIDs.
        if let previous = incoming, previous.id == id {
            provider.reportNewIncomingCall(with: id, update: update) { _ in once.finish() }
            return
        }
        let item = Incoming(id, payload, epoch, once)
        let canOwn = incoming == nil && systemCall == nil
        if canOwn { incoming = item }
        provider.reportNewIncomingCall(with: id, update: update) { [weak self] error in
            DispatchQueue.main.async {
                once.finish()
                guard let self else { return }
                item.reportAccepted = error == nil
                guard error == nil, canOwn, self.current(item), payload != nil else { self.finish(item); return }
                item.presented = true; self.presentIfReady(item)
            }
        }
        guard canOwn, let payload else { return }
        let captured = epoch
        core.authorization { [weak self, weak item] auth in
            DispatchQueue.main.async {
                guard let self, let item, self.current(item), self.epoch == captured, let auth else { if let self, let item { self.finish(item) }; return }
                if self.registration == nil { self.registration = self.store.loadOrCreate() }
                self.verifyRegistration(auth: auth, item: item) { valid in
                    guard self.current(item), valid else { self.finish(item); return }
                    self.core.receiveVoip(callId: payload.callId, expiresAt: payload.expires, presented: false, authorization: auth) { ok in
                        DispatchQueue.main.async {
                            guard self.current(item), ok.boolValue else { self.finish(item); return }
                            item.validated = true; self.presentIfReady(item)
                        }
                    }
                }
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + max(0, Double(payload.expires - now) / 1000)) { [weak self, weak item] in
            guard let self, let item, !item.accepted else { return }; self.finish(item)
        }
    }
    private func current(_ item: Incoming) -> Bool {
        incoming === item && !item.ended && item.epoch == epoch && (item.accepted || item.payload.map { $0.expires > now } == true)
    }
    private func verifyRegistration(auth: NqrbIosVoipAuthorization, item: Incoming, completion: @escaping (Bool) -> Void) {
        guard let machine = registration, !machine.storageBlocked, !store.logoutPending, !store.invalidationPending, !store.tokenUpdatePending,
              machine.record.account == auth.account, let payload = item.payload,
              let request = try? machine.reconcileRequest() else { completion(false); return }
        var url = baseURL; url.appendPathComponent("api/mobile/nqrb/voip/registrations/reconcile")
        var message = URLRequest(url: url); message.httpMethod = "POST"; message.httpBody = request.body
        message.setValue("application/json", forHTTPHeaderField: "Content-Type")
        message.setValue("Bearer " + auth.accessToken, forHTTPHeaderField: "Authorization")
        transport.send(message) { [weak self, weak item] data, response in DispatchQueue.main.async {
            guard let self, let item, self.current(item), self.registration === machine,
                  let data, let response, response.statusCode == 200 else { completion(false); return }
            do { _ = try machine.complete(request, status: response.statusCode, data: data, now: self.now) }
            catch { completion(false); return }
            let r = machine.record
            completion(!machine.storageBlocked && r.account == auth.account && r.active && !r.invalidated &&
                r.receipt?.registrationId == payload.registrationId && r.receipt?.generation == payload.generation)
        } }
    }
    private func presentIfReady(_ item: Incoming) {
        guard current(item), item.presented, item.validated, !item.adoptionStarted, let payload = item.payload else { return }
        item.adoptionStarted = true
        core.presentVoip(callId: payload.callId) { [weak self, weak item] ok in DispatchQueue.main.async {
            guard let self, let item else { return }
            guard self.current(item), ok.boolValue else { self.finish(item); return }
            item.adopted = true; self.answerIfReady(item)
        } }
    }
    private func finish(_ item: Incoming) {
        guard !item.ended else { item.completion.finish(); endSystemReport(item); return }
        item.ended = true; item.completion.finish(); item.answerCompletion?.finish(); item.answer = nil
        endSystemReport(item)
        if incoming === item, let payload = item.payload { core.endVoip(callId: payload.callId) }
        if incoming === item { incoming = nil }
    }
    private func endSystemReport(_ item: Incoming) {
        guard item.reportAccepted, !item.systemEnded else { return }
        item.systemEnded = true
        provider.reportCall(with: item.id, endedAt: Date(), reason: .remoteEnded)
    }
    func providerDidReset(_ provider: CXProvider) {
        if let incoming { finish(incoming) }; epoch += 1
        // Keep an activated reservation until the real didDeactivate. Reset is
        // not a synthetic AVAudioSession callback and cannot release hardware.
    }
    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        guard !action.isComplete else { return }
        guard let item = incoming, item.id == action.callUUID else { action.fail(); return }
        if item.answer === action { return }
        if item.answer != nil { action.fail(); return }
        guard current(item), !item.accepted,
              callingHost.microphoneStatus() == .granted else { action.fail(); finish(item); return }
        item.answer = action
        item.answerCompletion = NqrbVoipOnce { [weak item, weak action] in
            guard let action else { return }
            if item?.accepted == true { action.fulfill() } else { action.fail() }
        }
        answerIfReady(item)
    }
    private func answerIfReady(_ item: Incoming) {
        guard current(item), item.presented, item.adopted, !item.answerStarted,
              item.answer != nil, let payload = item.payload else { return }
        guard callingHost.prepareVoipAnswer(payload.callId) else { finish(item); return }
        item.answerStarted = true
        core.answerVoip(callId: payload.callId) { [weak self, weak item] ack in
            DispatchQueue.main.async {
                guard let self, let item else { return }
                guard self.current(item), item.answer != nil, ack.boolValue,
                      self.callingHost.acknowledgeVoip(payload.callId) else { self.finish(item); return }
                item.accepted = true; item.answerCompletion?.finish(); item.answer = nil
                if self.systemCall === item, let session = self.systemSession { self.activate(item, session) }
            }
        }
    }
    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        guard !action.isComplete else { return }
        guard let item = incoming, item.id == action.callUUID else { action.fail(); return }
        finish(item); action.fulfill()
    }
    func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        guard !action.isComplete else { return }
        guard let call = action as? CXCallAction, let item = incoming, item.id == call.callUUID else { return }
        if item.answer === action { finish(item) }
    }
    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        guard let item = incoming, current(item), item.answerStarted, systemCall == nil else { return }
        systemSession = audioSession; systemCall = item
        activate(item, audioSession)
    }
    private func activate(_ item: Incoming, _ session: AVAudioSession) {
        guard current(item), item.accepted, item.adopted, !item.activated, let payload = item.payload else { return }
        guard callingHost.activateVoip(payload.callId, session: session) else { finish(item); return }
        item.activated = true; core.activateVoip(callId: payload.callId)
    }
    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        guard systemSession === audioSession, let item = systemCall else { return }
        if let payload = item.payload { callingHost.deactivateVoip(payload.callId, session: audioSession) }
        systemSession = nil; systemCall = nil; finish(item)
    }
    func accountRetired() {
        nqrbOnMain {
            self.epoch += 1
            let fence = max(self.latestAuthorityExpiry, self.registration?.record.priorAuthorityExpiry ?? 0)
            self.store.markLogout(expiry: fence)
            if let machine = self.registration {
                do { try machine.logout(authorityExpiry: fence); self.store.logoutPending = false } catch { self.registration = nil }
            }
            if let incoming = self.incoming { self.finish(incoming) }
        }
    }
    func authorityObserved(refreshExpiresAtUtc: String) {
        nqrbOnMain {
            if let expiry = NqrbVoipPayload.date(refreshExpiresAtUtc) {
                latestAuthorityExpiry = max(latestAuthorityExpiry, Int64(expiry.timeIntervalSince1970 * 1000))
            }
        }
    }
    func accountAvailable() { DispatchQueue.main.async { self.enroll() } }
    func callEnded(callId: String) { DispatchQueue.main.async { if let item = self.incoming, item.payload?.callId == callId { self.finish(item) } } }
    private var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    private func persistIntent() {
        if registration == nil || store.logoutPending || store.invalidationPending {
            registration = store.loadOrCreate()
        }
        do {
            if let registration {
                try registration.intent(token: pushToken)
                if pushToken != nil { store.tokenUpdatePending = false }
            }
        } catch { registration = nil }
    }
    private func enroll() {
        enrollmentPending = true
        guard !requestInFlight else { return }
        enrollmentPending = false
        persistIntent()
        guard !store.tokenUpdatePending else { return }
        requestInFlight = true
        let captured = epoch
        core.authorization { [weak self] auth in DispatchQueue.main.async {
            guard let self else { return }; self.requestInFlight = false
            guard self.epoch == captured, let auth else { self.drainEnrollment(); return }
            if self.registration == nil { self.registration = self.store.loadOrCreate() }
            guard let machine = self.registration,
                  let expiry = NqrbVoipPayload.date(auth.refreshExpiresAtUtc),
                  let request = try? machine.begin(account: auth.account, token: self.pushToken,
                    authorityExpiry: Int64(expiry.timeIntervalSince1970 * 1000), now: self.now) else { self.drainEnrollment(); return }
            self.send(request, auth: auth, epoch: captured, remaining: 7)
        } }
    }
    private func drainEnrollment() { if enrollmentPending && !requestInFlight { enroll() } }
    private func send(_ request: NqrbVoipRegistrationRecord.Request, auth: NqrbIosVoipAuthorization, epoch: Int64, remaining: Int) {
        guard self.epoch == epoch, remaining > 0, registration?.record.account == auth.account,
              registration?.record.epoch == request.epoch else { return }
        var url = baseURL; url.appendPathComponent("api/mobile/nqrb/voip/registrations" + request.path)
        var message = URLRequest(url: url); message.httpMethod = request.method; message.httpBody = request.body
        message.setValue("application/json", forHTTPHeaderField: "Content-Type")
        message.setValue("Bearer " + auth.accessToken, forHTTPHeaderField: "Authorization")
        requestInFlight = true
        transport.send(message) { [weak self] data, response in DispatchQueue.main.async {
            guard let self else { return }; self.requestInFlight = false
            guard self.epoch == epoch, let machine = self.registration, machine.record.account == auth.account,
                  let response, let data else { self.drainEnrollment(); return }
            if let follow = try? machine.complete(request, status: response.statusCode, data: data, now: self.now) {
                self.send(follow, auth: auth, epoch: epoch, remaining: remaining - 1)
            }
            self.drainEnrollment()
        } }
    }
}
#endif
