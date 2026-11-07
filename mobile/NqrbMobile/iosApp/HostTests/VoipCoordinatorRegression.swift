import Foundation

#if !NQRB_VOIP_ADAPTER_HARNESS
@main enum VoipCoordinatorRegression {
    static var checks = 0
    static func expect(_ value: Bool, line: UInt = #line) { checks += 1; precondition(value, "VoIP regression line \(line)") }
    static let installation = "11111111-1111-4111-8111-111111111111"
    static let registration = "22222222-2222-4222-8222-222222222222"
    static let token = String(repeating: "ab", count: 32)
    static var serial = 10
    static func uuid() -> String { serial += 1; return String(format: "00000000-0000-4000-8000-%012d", serial) }
    static func receipt(_ generation: Int64) throws -> Data {
        try JSONEncoder().encode(NqrbVoipRegistrationRecord.Receipt(registrationId: registration, generation: generation, expiresAtUtc: "2030-01-01T00:00:00Z"))
    }
    static func state(_ generation: Int64, _ anchor: String, active: Bool = true, rejected: Bool = false) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["receipt": ["registrationId": registration, "generation": generation,
            "expiresAtUtc": "2030-01-01T00:00:00Z"], "lastClientOperationId": anchor, "active": active, "tokenReplacementRequired": rejected])
    }
    final class Disk {
        var data = Data(); var writable = true
        func write(_ value: Data) -> Bool { if writable { data = value }; return writable }
        func restore() throws -> NqrbVoipRegistrationMachine {
            try NqrbVoipRegistrationMachine(record: JSONDecoder().decode(NqrbVoipRegistrationRecord.self, from: data), save: write, uuid: VoipCoordinatorRegression.uuid)
        }
    }
    static func initial(_ disk: Disk) throws -> NqrbVoipRegistrationMachine {
        let record = NqrbVoipRegistrationRecord(installationId: installation, possessionSecret: Data(repeating: 1, count: 32).base64EncodedString())
        disk.data = try JSONEncoder().encode(record)
        return try disk.restore()
    }
    static func registrationMatrix() throws {
        let d = Disk(); var machine = try initial(d)
        let create = try machine.begin(account: "A", token: token, authorityExpiry: 1000, now: 0)!
        expect(create.method == "PUT"); expect(machine.record.anchors.count == 1)
        machine = try d.restore() // process death AFTER persistence / BEFORE dispatch
        expect(try machine.begin(account: "A", token: token, authorityExpiry: 1000, now: 1) == create)
        let readback = try machine.complete(create, status: 200, data: receipt(1), now: 2)!
        machine = try d.restore() // process death after receipt
        _ = try machine.complete(readback, status: 200, data: state(1, create.operation), now: 3)
        expect(machine.record.active)
        let rotate = try machine.begin(account: "A", token: String(repeating: "cd", count: 32), authorityExpiry: 1000, now: 4)!
        expect(machine.record.anchors.count == 2)
        machine = try d.restore()
        expect(try machine.begin(account: "A", token: token, authorityExpiry: 1000, now: 5) == rotate)
        try machine.logout(); machine = try d.restore()
        expect(machine.record.account == nil && machine.record.token == nil && machine.record.request == nil)
        expect(machine.record.anchors.count == 2)
        expect(try machine.begin(account: "B", token: token, authorityExpiry: 3000, now: 999) == nil)
        _ = try machine.complete(rotate, status: 200, data: receipt(2), now: 1000)
        expect(machine.record.phase == .loggedOut) // late A cannot revive tickets
        let prepare = try machine.begin(account: "B", token: token, authorityExpiry: 3000, now: 1001)!
        expect(prepare.path == "/transfer/prepare")
        let known = machine.record.anchors
        machine = try d.restore()
        expect(try machine.begin(account: "B", token: token, authorityExpiry: 3000, now: 1002) == prepare)
        let preparation = try JSONSerialization.data(withJSONObject: ["matchedCandidate": known.last!, "capability": "synthetic-capability"])
        let commit = try machine.complete(prepare, status: 200, data: preparation, now: 1003)!
        expect(commit.path == "/transfer"); expect(machine.record.anchors == [known.last!, prepare.operation])
        expect(machine.record.request == commit)
        machine = try d.restore() // exact commit survives lost response/process death
        expect(try machine.begin(account: "B", token: token, authorityExpiry: 3000, now: 1004) == commit)
        let deadline = machine.record.deadline
        try machine.logout(); machine = try d.restore()
        expect(machine.record.anchors.count == 2 && machine.record.deadline == deadline)
        expect(try machine.begin(account: "C", token: token, authorityExpiry: 60000, now: deadline - 1) == nil)
        let next = try machine.begin(account: "C", token: token, authorityExpiry: 60000, now: deadline)!
        expect(next.path == "/transfer/prepare" && next.operation != prepare.operation)
        let before = d.data
        _ = try machine.complete(commit, status: 200, data: receipt(3), now: deadline)
        expect(before == d.data)
        d.writable = false
        do { try machine.logout(); preconditionFailure("must fail atomic storage") } catch {}
        expect(machine.record.request == next)
    }
    static func rejectionAndDelete() throws {
        let d = Disk(); var m = try initial(d)
        let put = try m.begin(account: "A", token: token, authorityExpiry: 1000, now: 0)!
        let reconcile = try m.complete(put, status: 200, data: receipt(1), now: 1)!
        _ = try m.complete(reconcile, status: 200, data: state(1, put.operation, active: false, rejected: true), now: 2)
        m = try d.restore(); expect(m.record.rejectedToken == token && !m.record.active)
        expect(try m.begin(account: "A", token: token, authorityExpiry: 1000, now: 3) == nil)
        try m.logout(); m = try d.restore()
        expect(try m.begin(account: "B", token: token, authorityExpiry: 1000, now: 4) == nil)
        let d2 = Disk(); m = try initial(d2)
        let p = try m.begin(account: "A", token: token, authorityExpiry: 1000, now: 0)!
        let r = try m.complete(p, status: 200, data: receipt(1), now: 1)!
        _ = try m.complete(r, status: 200, data: state(1, p.operation), now: 2)
        try m.invalidateToken()
        let delete = try m.begin(account: "A", token: nil, authorityExpiry: 1000, now: 3)!
        expect(delete.method == "DELETE")
        m = try d2.restore(); expect(try m.begin(account: "A", token: nil, authorityExpiry: 1000, now: 4) == delete)
        try m.logout(); expect(m.record.anchors == [p.operation])
        _ = try m.complete(delete, status: 200, data: receipt(2), now: 5)
        expect(m.record.phase == .loggedOut)
    }
    final class Gateway: NqrbAudioSessionGateway, NqrbSystemAudioGateway {
        var activations: [Bool] = []; var systemOn = 0; var systemOff = 0
        var profiles: [NqrbAudioOwnership.Profile] = []
        func withConfigurationLock<T>(_ action: () throws -> T) rethrows -> T { try action() }
        func configure(_ profile: NqrbAudioOwnership.Profile) throws { profiles.append(profile) }
        func setActive(_ enabled: Bool) throws { activations.append(enabled) }
        func applyRoute(_ route: String) throws {}
        func clearOutputOverride() throws {}
        func clearPreferredInput() throws {}
        func systemDidActivate(_ session: AnyObject) { systemOn += 1 }
        func systemDidDeactivate(_ session: AnyObject) { systemOff += 1 }
    }
    static func audio() throws {
        let g = Gateway(), ownership = NqrbAudioOwnership(gateway: Gateway())
        let actual = NqrbAudioOwnership(gateway: g), session = NSObject()
        _ = ownership
        let lease = try actual.acquireSystem("A") { _ in }
        try actual.prepareSystemCall(lease)
        try actual.prepareSystemCall(lease)
        expect(g.profiles == [.call] && g.activations.isEmpty)
        do { _ = try actual.activate(lease, profile: .call); preconditionFailure("early activation") } catch {}
        try actual.systemDidActivate(lease, session: session)
        try actual.systemDidActivate(lease, session: session)
        _ = try actual.activate(lease, profile: .call)
        _ = actual.finish(lease, clearCallRoute: true)
        expect(g.activations.isEmpty && g.systemOn == 1 && g.systemOff == 0)
        do { _ = try actual.acquire("successor", kind: .call) { _ in }; preconditionFailure("unsettled system lease") } catch {}
        actual.systemDidDeactivate(lease, session: session)
        actual.systemDidDeactivate(lease, session: session)
        expect(g.systemOff == 1 && g.activations.isEmpty)
        let next = try actual.acquire("manual", kind: .call) { _ in }
        try actual.activate(next, profile: .call)
        actual.systemDidDeactivate(lease, session: session)
        expect(actual.owns(next)); actual.finish(next)
        expect(g.activations == [true, false])
        let voice = try actual.acquire("voice", kind: .voice) { _ in }
        do { _ = try actual.acquireSystem("B") { _ in }; preconditionFailure("must not steal voice") } catch {}
        expect(actual.owns(voice))
        actual.finish(voice)
        let playback = try actual.acquire("playback", kind: .voice) { _ in }
        try actual.activate(playback, profile: .playback); actual.finish(playback)
        let call = try actual.acquireSystem("afterPlayback") { _ in }
        try actual.prepareSystemCall(call)
        expect(g.profiles.suffix(2) == [.playback, .call])
        expect(g.activations == [true, false, true, false])
        actual.finish(call)
    }
    static func payload() {
        let now: Int64 = 1000
        var p: [AnyHashable: Any] = ["aps": [String: String](), "version": 1, "callId": installation,
            "registrationId": registration, "generation": 1, "expiresAtUtc": "1970-01-01T00:00:20Z"]
        expect(NqrbVoipPayload(p, now: now) != nil)
        for key in Array(p.keys) { var bad = p; bad.removeValue(forKey: key); expect(NqrbVoipPayload(bad, now: now) == nil) }
        p["callerName"] = "not allowed"; expect(NqrbVoipPayload(p, now: now) == nil); p.removeValue(forKey: "callerName")
        p["generation"] = 1.5; expect(NqrbVoipPayload(p, now: now) == nil)
        p["generation"] = 1; p["version"] = true; expect(NqrbVoipPayload(p, now: now) == nil)
        p["version"] = 1.5; expect(NqrbVoipPayload(p, now: now) == nil)
        p["version"] = 1; p["expiresAtUtc"] = "1970-01-01T00:00:46.0009999+00:00"
        expect(NqrbVoipPayload(p, now: now)?.expires == 46_000)
        expect(NqrbVoipPayload(p, now: 46_000) == nil)
        p["expiresAtUtc"] = "1970-01-01T00:00:46.001Z"; expect(NqrbVoipPayload(p, now: now) == nil)
        for invalid in ["1970-02-30T00:00:20Z", "1970-01-01T00:00:20.12345678Z", "1970-01-01T00:00:20+01:00", "1970-01-01T00:00:20Ztail"] {
            expect(NqrbVoipPayload.milliseconds(invalid) == nil)
        }
        expect(NqrbVoipPayload.milliseconds("2026-11-05T12:00:00.1234567Z") == 1_793_880_000_123)
        var completions = 0; let once = NqrbVoipOnce { completions += 1 }; for _ in 0..<10 { once.finish() }; expect(completions == 1)
    }
    static func recoveryMatrix() throws {
        let d = Disk(); var m = try initial(d)
        let p = try m.begin(account: "A", token: token, authorityExpiry: 1000, now: 0)!
        let r = try m.complete(p, status: 200, data: receipt(1), now: 1)!
        _ = try m.complete(r, status: 200, data: state(1, p.operation), now: 2)
        try m.invalidateToken(); m = try d.restore()
        let replacement = String(repeating: "cd", count: 32)
        let deletion = try m.begin(account: "A", token: replacement, authorityExpiry: 1000, now: 3)!
        expect(deletion.method == "DELETE" && m.record.latestToken == replacement)
        let read = try m.complete(deletion, status: 200, data: receipt(2), now: 4)!
        _ = try m.complete(read, status: 200, data: state(2, deletion.operation, active: false), now: 5)
        m = try d.restore()
        let rotate = try m.begin(account: "A", token: replacement, authorityExpiry: 1000, now: 6)!
        expect(rotate.method == "PUT" && !m.record.invalidated)
        let latest = String(repeating: "ef", count: 32)
        try m.intent(token: latest); m = try d.restore()
        expect(m.record.latestToken == latest && m.record.request == rotate)
        let conflictRead = try m.complete(rotate, status: 409, data: Data(), now: 7)!
        expect(conflictRead.path == "/reconcile")
        let provider410 = try JSONSerialization.data(withJSONObject: ["receipt": ["registrationId": registration,
            "generation": 4, "expiresAtUtc": "2030-01-01T00:00:00Z"], "lastClientOperationId": NSNull(),
            "active": false, "tokenReplacementRequired": true])
        let automaticReplacement = try m.complete(conflictRead, status: 200, data: provider410, now: 8)
        m = try d.restore(); expect(!m.record.active && m.record.request == automaticReplacement && automaticReplacement?.method == "PUT" && m.record.anchors.count <= 2)
        let after410 = try m.begin(account: "A", token: latest, authorityExpiry: 1000, now: 9)!
        expect(after410.method == "PUT" && m.record.anchors.count <= 2)
        let afterRead = try m.complete(after410, status: 200, data: receipt(5), now: 10)!
        _ = try m.complete(afterRead, status: 200, data: state(5, after410.operation), now: 11)
        // Same principal with a new server session: read conflict goes through
        // prepare, never blind same-owner PUT or resetting installation keys.
        let newSession = try m.begin(account: "A", token: latest, authorityExpiry: 2000, now: 12)!
        _ = try m.complete(newSession, status: 409, data: Data(), now: 13)
        m = try d.restore()
        let prepare = try m.begin(account: "A", token: latest, authorityExpiry: 2000, now: 14)!
        expect(prepare.path == "/transfer/prepare")
        let deadline = m.record.deadline
        let expiredRead = try m.begin(account: "A", token: latest, authorityExpiry: 2000, now: deadline)!
        _ = try m.complete(expiredRead, status: 409, data: Data(), now: deadline)
        m = try d.restore()
        let createOnly = try m.begin(account: "A", token: latest, authorityExpiry: 100000, now: deadline + 1)!
        let body = try JSONSerialization.jsonObject(with: createOnly.body) as! [String: Any]
        expect(createOnly.method == "PUT" && (body["expectedGeneration"] as? Int) == 0)
        expect(body["registrationId"] == nil && m.record.anchors.count <= 2)
        let before = d.data
        _ = try m.complete(rotate, status: 200, data: receipt(99), now: deadline + 2)
        expect(before == d.data)
        d.writable = false
        do { try m.logout(); preconditionFailure("locked logout") } catch {}
        expect(m.storageBlocked)
        _ = try m.complete(createOnly, status: 200, data: receipt(6), now: deadline + 3)
        expect(before == d.data)
        d.writable = true
        try m.intent(token: latest)
        expect(m.record.phase == .loggedOut && m.record.account == nil)
    }
    static func predecessorReadDoesNotSettlePendingWrite() throws {
        let d = Disk(); var m = try initial(d)
        let p = try m.begin(account: "A", token: token, authorityExpiry: 1000, now: 0)!
        let r = try m.complete(p, status: 200, data: receipt(1), now: 1)!
        _ = try m.complete(r, status: 200, data: state(1, p.operation), now: 2)
        let rotate = try m.begin(account: "A", token: String(repeating: "cd", count: 32), authorityExpiry: 1000, now: 3)!
        let read = try m.complete(rotate, status: 409, data: Data(), now: 4)!
        _ = try m.complete(read, status: 200, data: state(1, p.operation), now: 5)
        m = try d.restore()
        expect(m.record.request == rotate && m.record.anchors == [p.operation, rotate.operation] && !m.record.active)
        expect(try m.begin(account: "A", token: String(repeating: "ef", count: 32), authorityExpiry: 2000, now: 6) == rotate)
        expect(m.record.latestToken == String(repeating: "ef", count: 32))
        try m.logout(); expect(m.record.deadline >= 2000)
    }
    static func invalidatedLostRotationIsFenced() throws {
        for lateCommit in [false, true] {
            let d = Disk(); var m = try initial(d)
            let p0 = try m.begin(account: "A", token: token, authorityExpiry: 100000, now: 0)!
            let read0 = try m.complete(p0, status: 200, data: receipt(1), now: 1)!
            _ = try m.complete(read0, status: 200, data: state(1, p0.operation), now: 2)
            let t1 = String(repeating: "cd", count: 32), t2 = String(repeating: "ef", count: 32)
            let p1 = try m.begin(account: "A", token: t1, authorityExpiry: 100000, now: 3)!
            m = try d.restore(); try m.invalidateToken(); m = try d.restore()
            let read1 = try m.begin(account: "A", token: t2, authorityExpiry: 100000, now: 4)!
            let delete1 = try m.complete(read1, status: 200, data: state(1, p0.operation, rejected: true), now: 5)!
            m = try d.restore()
            expect(delete1.method == "DELETE" && m.record.anchors == [p0.operation, p1.operation])
            expect(delete1.epoch > p1.epoch && m.record.rejectedToken == t1)
            let frozen = d.data
            _ = try m.complete(p1, status: 200, data: receipt(2), now: 6)
            _ = try m.complete(read1, status: 200, data: state(1, p0.operation), now: 6)
            expect(d.data == frozen)
            var deletion = delete1
            if lateCommit {
                // P1 wins the server's CAS before DELETE. Read its exact new
                // generation; no guessed generation and no old-token PUT retry.
                let conflict = try m.complete(delete1, status: 409, data: Data(), now: 7)!
                deletion = try m.complete(conflict, status: 200, data: state(2, p1.operation), now: 8)!
                m = try d.restore()
                expect(deletion.method == "DELETE" && m.record.anchors == [p1.operation])
            }
            let generation: Int64 = lateCommit ? 3 : 2
            let read2 = try m.complete(deletion, status: 200, data: receipt(generation), now: 9)!
            m = try d.restore()
            let replacement = try m.complete(read2, status: 200,
                data: state(generation, deletion.operation, active: false), now: 10)!
            m = try d.restore()
            let body = try JSONSerialization.jsonObject(with: replacement.body) as! [String: Any]
            expect(replacement.method == "PUT" && body["token"] as? String == t2)
            expect((body["expectedGeneration"] as? Int64) == generation && m.record.anchors.count <= 2)
            let finalRead = try m.complete(replacement, status: 200, data: receipt(generation + 1), now: 11)!
            _ = try m.complete(finalRead, status: 200, data: state(generation + 1, replacement.operation), now: 12)
            m = try d.restore(); expect(m.record.active && m.record.token == t2 && m.record.rejectedToken == t1)
            let successor = d.data
            _ = try m.complete(p1, status: 200, data: receipt(2), now: 13)
            _ = try m.complete(delete1, status: 200, data: receipt(2), now: 13)
            expect(d.data == successor)
        }
    }
    static func directAccountSwitchPersistsLatestIntent() throws {
        let d = Disk(); var m = try initial(d)
        let put = try m.begin(account: "A", token: token, authorityExpiry: 1000, now: 0)!
        let read = try m.complete(put, status: 200, data: receipt(1), now: 1)!
        _ = try m.complete(read, status: 200, data: state(1, put.operation), now: 2)
        let prepare = try m.begin(account: "B", token: token, authorityExpiry: 2000, now: 3)!
        m = try d.restore()
        expect(m.record.latestToken == token && m.record.account == "B")
        let body = try JSONSerialization.data(withJSONObject: ["matchedCandidate": put.operation, "capability": "synthetic"])
        let commit = try m.complete(prepare, status: 200, data: body, now: 4)
        expect(commit?.path == "/transfer" && m.record.anchors.count == 2)
    }
    static func transportGuards() {
        let transport = NqrbVoipRegistrationTransport()
        let session = URLSession(configuration: .ephemeral)
        let request = URLRequest(url: URL(string: "https://synthetic.invalid/registration")!)
        let task = session.dataTask(with: request) // Never resumed.
        var redirected = true
        transport.urlSession(session, task: task,
            willPerformHTTPRedirection: HTTPURLResponse(url: request.url!, statusCode: 307, httpVersion: nil, headerFields: nil)!,
            newRequest: URLRequest(url: URL(string: "https://other.invalid/")!)) { redirected = $0 != nil }
        expect(!redirected)
        var accepted = true
        transport.urlSession(session, dataTask: task,
            didReceive: URLResponse(url: request.url!, mimeType: "application/json", expectedContentLength: 16_385, textEncodingName: nil)) {
            accepted = $0 == .allow
        }
        expect(!accepted)
        session.invalidateAndCancel()
    }
    final class RedirectFixture: URLProtocol {
        static var requests: [URLRequest] = []
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            Self.requests.append(request)
            if request.url!.host == "origin.invalid" {
                var redirect = request; redirect.url = URL(string: "https://secondary.invalid/registration")!
                let response = HTTPURLResponse(url: request.url!, statusCode: 307, httpVersion: nil,
                    headerFields: ["Location": redirect.url!.absoluteString])!
                client?.urlProtocol(self, wasRedirectedTo: redirect,
                    redirectResponse: response)
                // Supply the original response body when the delegate declines
                // the redirect, just as the HTTP protocol implementation does.
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
                client?.urlProtocolDidFinishLoading(self)
            } else {
                client?.urlProtocol(self, didReceive: HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, cacheStoragePolicy: .notAllowed)
                client?.urlProtocolDidFinishLoading(self)
            }
        }
        override func stopLoading() {}
    }
    static func inProcessRedirect() {
        let config = URLSessionConfiguration.ephemeral; config.protocolClasses = [RedirectFixture.self]
        let transport = NqrbVoipRegistrationTransport(configuration: config)
        var request = URLRequest(url: URL(string: "https://origin.invalid/registration")!)
        request.httpMethod = "PUT"; request.httpBody = Data("synthetic-token-and-proof".utf8)
        request.setValue("Bearer synthetic", forHTTPHeaderField: "Authorization")
        let done = DispatchSemaphore(value: 0)
        transport.send(request) { _, _ in done.signal() }
        expect(done.wait(timeout: .now() + 2) == .success)
        expect(RedirectFixture.requests.count == 1)
        expect(RedirectFixture.requests.allSatisfy { $0.url?.host == "origin.invalid" })
    }
    static func main() throws {
        try invalidatedLostRotationIsFenced()
        try registrationMatrix(); try rejectionAndDelete(); try recoveryMatrix(); try predecessorReadDoesNotSettlePendingWrite()
        try directAccountSwitchPersistsLatestIntent()
        try audio(); payload(); transportGuards(); inProcessRedirect()
        print("PASS VoIP production reducers: \(checks) assertions; exact serialized process-death recovery, fixed deadlines, late epochs, rejection, system/manual audio leases, payload and completion")
    }
}
#else
// Fake system/native boundaries only. The runner appends the verbatim production
// NqrbVoipCoordinator declaration; there is no duplicate lifecycle algorithm.
enum PKPushType: Hashable { case voIP }
final class PKPushCredentials: NSObject { let token = Data() }
final class PKPushPayload: NSObject {
    let dictionaryPayload: [AnyHashable: Any]
    init(_ value: [AnyHashable: Any]) { dictionaryPayload = value }
}
final class PKVoIPPushMetadata: NSObject { let mustReport: Bool; init(_ value: Bool) { mustReport = value } }
@objc protocol PKPushRegistryDelegate {
    @objc optional func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingVoIPPushWith payload: PKPushPayload,
        metadata: PKVoIPPushMetadata, withCompletionHandler completion: @escaping () -> Void)
}
final class PKPushRegistry: NSObject {
    weak var delegate: PKPushRegistryDelegate?
    var desiredPushTypes: Set<PKPushType> = []
    init(queue: DispatchQueue) {}
}
protocol CXProviderDelegate: AnyObject {}
class CXAction: NSObject {
    private(set) var isComplete = false
    var failures = 0; var fulfillments = 0
    func fail() { precondition(!isComplete); isComplete = true; failures += 1 }
    func fulfill() { precondition(!isComplete); isComplete = true; fulfillments += 1 }
}
class CXCallAction: CXAction { let callUUID: UUID; init(_ id: UUID) { callUUID = id } }
final class CXAnswerCallAction: CXCallAction {}
final class CXEndCallAction: CXCallAction {}
final class CXHandle { enum Kind: Hashable { case generic }; init(type: Kind, value: String) {} }
final class CXCallUpdate {
    var remoteHandle: CXHandle?; var hasVideo = false; var supportsHolding = false
    var supportsGrouping = false; var supportsUngrouping = false
}
final class CXProviderConfiguration {
    var supportsVideo = false; var maximumCallsPerCallGroup = 1; var maximumCallGroups = 1
    var includesCallsInRecents = false; var supportedHandleTypes: Set<CXHandle.Kind> = []
}
final class CXProvider {
    enum EndReason { case remoteEnded }
    static var last: CXProvider!
    var reports: [(UUID, (Error?) -> Void)] = []; var ended: [UUID] = []
    init(configuration: CXProviderConfiguration) { Self.last = self }
    func setDelegate(_ delegate: CXProviderDelegate, queue: DispatchQueue) {}
    func reportNewIncomingCall(with id: UUID, update: CXCallUpdate, completion: @escaping (Error?) -> Void) { reports.append((id, completion)) }
    func reportCall(with id: UUID, endedAt: Date, reason: EndReason) { ended.append(id) }
}
final class AVAudioSession: NSObject {}
protocol NqrbIosVoipEvents { func authorityObserved(refreshExpiresAtUtc: String); func accountRetired(); func accountAvailable(); func callEnded(callId: String) }
final class KotlinBoolean { let boolValue: Bool; init(_ value: Bool) { boolValue = value } }
final class NqrbIosVoipAuthorization {
    let account = "A", accessToken = "synthetic-only", refreshExpiresAtUtc = "2030-01-01T00:00:00Z"
}
final class NqrbIosProcessCore {
    var receives: [(Bool) -> Void] = []; var answers: [(Bool) -> Void] = []
    var presentations = 0; var activations = 0; var ends: [String] = []
    func authorization(completion: (NqrbIosVoipAuthorization?) -> Void) { completion(NqrbIosVoipAuthorization()) }
    func receiveVoip(callId: String, expiresAt: Int64, presented: Bool, authorization: NqrbIosVoipAuthorization, completion: @escaping (KotlinBoolean) -> Void) { receives.append { completion(KotlinBoolean($0)) } }
    func presentVoip(callId: String, completion: (KotlinBoolean) -> Void) { presentations += 1; completion(KotlinBoolean(true)) }
    func answerVoip(callId: String, acknowledgement: @escaping (KotlinBoolean) -> Void) { answers.append { acknowledgement(KotlinBoolean($0)) } }
    func endVoip(callId: String) { ends.append(callId) }
    func activateVoip(callId: String) { activations += 1 }
}
final class NqrbNativeCallingHost {
    enum Microphone { case granted, denied }
    var microphone = Microphone.granted; var preparations = 0; var activations = 0; var deactivations = 0
    func microphoneStatus() -> Microphone { microphone }
    func prepareVoipAnswer(_ id: String) -> Bool { preparations += 1; return microphone == .granted }
    func acknowledgeVoip(_ id: String) -> Bool { true }
    func activateVoip(_ id: String, session: AVAudioSession) -> Bool { activations += 1; return true }
    func deactivateVoip(_ id: String, session: AVAudioSession) { deactivations += 1 }
}
final class NqrbVoipKeychain {
    static var machine: NqrbVoipRegistrationMachine!
    var logoutPending = false; var invalidationPending = false; var tokenUpdatePending = false
    func markLogout(expiry: Int64) { logoutPending = true }
    func loadOrCreate() -> NqrbVoipRegistrationMachine? { Self.machine }
}
func nqrbOnMain<T>(_ operation: () -> T) -> T { operation() }
final class VoipHTTPFixture: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        precondition(request.url?.host == "synthetic.invalid")
        precondition(request.url?.path.hasSuffix("/reconcile") == true)
        let data = try! JSONSerialization.data(withJSONObject: ["receipt": ["registrationId": AdapterCases.registration,
            "generation": 1, "expiresAtUtc": "2030-01-01T00:00:00Z"], "active": true,
            "tokenReplacementRequired": false, "lastClientOperationId": AdapterCases.anchor])
        client?.urlProtocol(self, didReceive: HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: data); client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}
@main enum AdapterCases {
    static let call = "11111111-1111-4111-8111-111111111111"
    static let second = "44444444-4444-4444-8444-444444444444"
    static let registration = "22222222-2222-4222-8222-222222222222"
    static let anchor = "33333333-3333-4333-8333-333333333333"
    static var checks = 0
    static func expect(_ value: Bool, line: UInt = #line) { checks += 1; precondition(value, "adapter line \(line)") }
    static func pump(_ condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(3)
        while !condition() && Date() < deadline { RunLoop.current.run(until: Date().addingTimeInterval(0.005)) }
        expect(condition())
    }
    static func settle() { RunLoop.current.run(until: Date().addingTimeInterval(0.03)) }
    static func payload(_ id: String = call) -> PKPushPayload {
        PKPushPayload(["aps": [String: String](), "version": 1, "callId": id, "registrationId": registration,
            "generation": 1, "expiresAtUtc": ISO8601DateFormatter().string(from: Date().addingTimeInterval(40))])
    }
    static func fixture() throws -> (NqrbVoipCoordinator, NqrbIosProcessCore, NqrbNativeCallingHost, CXProvider) {
        var record = NqrbVoipRegistrationRecord(installationId: call, possessionSecret: Data(repeating: 1, count: 32).base64EncodedString())
        record.phase = .stable; record.account = "A"; record.anchors = [anchor]; record.active = true
        record.receipt = .init(registrationId: registration, generation: 1, expiresAtUtc: "2030-01-01T00:00:00Z")
        NqrbVoipKeychain.machine = try NqrbVoipRegistrationMachine(record: record, save: { _ in true })
        let configuration = URLSessionConfiguration.ephemeral; configuration.protocolClasses = [VoipHTTPFixture.self]
        let core = NqrbIosProcessCore(), host = NqrbNativeCallingHost()
        let delegate = NqrbVoipCoordinator(callingHost: host, baseURL: URL(string: "https://synthetic.invalid")!,
            registerForPushes: false, transport: NqrbVoipRegistrationTransport(configuration: configuration)) { _ in core }
        return (delegate, core, host, CXProvider.last)
    }
    static func main() throws {
        let registry = PKPushRegistry(queue: .main)
        for activationFirst in [false, true] {
            let (d, core, host, provider) = try fixture()
            var completions = 0
            d.pushRegistry(registry, didReceiveIncomingPushWith: payload(), for: .voIP) { completions += 1 }
            expect(provider.reports.count == 1 && core.receives.isEmpty)
            provider.reports[0].1(nil); pump { completions == 1 && core.receives.count == 1 }
            let answer = CXAnswerCallAction(UUID(uuidString: call)!)
            d.provider(provider, perform: answer)
            expect(core.answers.isEmpty && !answer.isComplete)
            core.receives[0](true); pump { core.answers.count == 1 }
            expect(core.presentations == 1 && host.preparations == 1)
            let session = AVAudioSession()
            if activationFirst { d.provider(provider, didActivate: session); expect(host.activations == 0) }
            core.answers[0](true); pump { answer.isComplete }
            expect(answer.fulfillments == 1 && answer.failures == 0)
            if !activationFirst { d.provider(provider, didActivate: session) }
            expect(host.activations == 1 && core.activations == 1)
            d.provider(provider, didActivate: session); expect(host.activations == 1)
            d.provider(provider, perform: answer); d.provider(provider, timedOutPerforming: answer)
            expect(answer.fulfillments == 1 && core.ends.isEmpty)
            d.providerDidReset(provider); expect(core.ends == [call])
            d.provider(provider, didDeactivate: session); d.provider(provider, didDeactivate: session)
            expect(host.deactivations == 1 && provider.ended == [UUID(uuidString: call)!])
        }
        do {
            let (d, core, _, provider) = try fixture()
            var completed = 0
            d.pushRegistry(registry, didReceiveIncomingPushWith: payload(), for: .voIP) { completed += 1 }
            pump { core.receives.count == 1 }
            let end = CXEndCallAction(UUID(uuidString: call)!)
            d.provider(provider, perform: end)
            expect(end.fulfillments == 1 && completed == 1 && core.ends == [call])
            provider.reports[0].1(nil); settle()
            expect(provider.ended == [UUID(uuidString: call)!])
            d.pushRegistry(registry, didReceiveIncomingPushWith: payload(second), for: .voIP) {}
            provider.reports[1].1(nil); pump { core.receives.count == 2 }
            let stale = CXAnswerCallAction(UUID(uuidString: call)!)
            d.provider(provider, perform: stale); d.provider(provider, timedOutPerforming: stale)
            core.receives[0](true); settle()
            expect(stale.failures == 1 && core.ends == [call] && core.presentations == 0)
            core.receives[1](true); pump { core.presentations == 1 }
            let answer = CXAnswerCallAction(UUID(uuidString: second)!)
            d.provider(provider, perform: answer); pump { core.answers.count == 1 }
            d.provider(provider, timedOutPerforming: answer)
            core.answers[0](true); settle()
            expect(answer.failures == 1 && answer.fulfillments == 0 && core.ends == [call, second])
        }
        do {
            let (d, core, host, provider) = try fixture()
            var completed = 0
            d.pushRegistry(registry, didReceiveIncomingVoIPPushWith: payload(), metadata: PKVoIPPushMetadata(false)) { completed += 1 }
            expect(completed == 1 && provider.reports.isEmpty && core.receives.isEmpty)
            d.pushRegistry(registry, didReceiveIncomingPushWith: PKPushPayload(["version": 1.5]), for: .voIP) { completed += 1 }
            provider.reports[0].1(nil); pump { completed == 2 }
            expect(provider.ended.count == 1 && core.receives.isEmpty && core.ends.isEmpty)
            d.pushRegistry(registry, didReceiveIncomingPushWith: payload(), for: .voIP) { completed += 1 }
            provider.reports[1].1(nil); pump { core.receives.count == 1 }
            host.microphone = .denied
            let action = CXAnswerCallAction(UUID(uuidString: call)!)
            d.provider(provider, perform: action); core.receives[0](true); settle()
            expect(action.failures == 1 && core.answers.isEmpty && core.presentations == 0 && host.activations == 0)
        }
        print("PASS actual production coordinator with synthetic OS/auth/media/HTTP boundaries: \(checks) assertions; not an SDK selector or device test")
    }
}
#endif
