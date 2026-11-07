import Foundation

#if !NQRB_CALL_HARNESS && !NQRB_MEDIA_HARNESS && !NQRB_ADAPTER_HARNESS

/// Models ONLY the SDK boundary, including an independently owned activation.
/// All admission, preemption, accounting and rollback decisions use production code.
private final class Gateway: NqrbAudioSessionGateway {
    enum Error: Swift.Error { case injected }
    let gate = NSLock()
    private let metadata = NSLock()
    private var depth = 0
    private var operations: [String] = []
    var failures = Set<String>()
    var references = 1 // Independent WebRTC owner, never an app lease.
    var failedNoConsumes = true
    var contended: DispatchSemaphore?
    var trace: [String] { metadata.lock(); defer { metadata.unlock() }; return operations }
    var locked: Bool { metadata.lock(); defer { metadata.unlock() }; return depth != 0 }
    func withConfigurationLock<T>(_ action: () throws -> T) rethrows -> T {
        // The barrier observes an actual failed acquisition while an SDK holder
        // owns this SAME gate, not a sleep or a marker before an uncontended lock.
        if !gate.try() { contended?.signal(); gate.lock() }
        metadata.lock(); precondition(depth == 0); depth = 1; metadata.unlock()
        defer { metadata.lock(); depth = 0; metadata.unlock(); gate.unlock() }
        return try action()
    }
    private func operation(_ name: String) throws {
        metadata.lock()
        precondition(depth == 1, "setter outside SDK lock")
        operations.append(name)
        metadata.unlock()
        if failures.contains(name) { throw Error.injected }
    }
    func configure(_ profile: NqrbAudioOwnership.Profile) throws { try operation("category:\(profile)") }
    func setActive(_ enabled: Bool) throws {
        if enabled { try operation("YES"); references += 1 }
        else {
            // Both possible SDK error outcomes must leave the coordinator poisoned.
            if failures.contains("NO"), failedNoConsumes { references -= 1 }
            try operation("NO"); references -= 1
        }
    }
    func applyRoute(_ route: String) throws { try operation("route:\(route)") }
    func clearOutputOverride() throws { try operation("clearOutput") }
    func clearPreferredInput() throws { try operation("clearInput") }
}

@main enum AudioOwnershipRegression {
    static var assertions = 0
    static func check(_ value: @autoclosure () -> Bool, _ message: String = "", line: UInt = #line) {
        assertions += 1; precondition(value(), "\(message) at \(line)")
    }
    static func rejects(_ operation: () throws -> Void, line: UInt = #line) {
        do { try operation(); preconditionFailure("expected rejection at \(line)") } catch { assertions += 1 }
    }
    static func acquire(_ ownership: NqrbAudioOwnership, _ owner: String, _ kind: NqrbAudioOwnership.Kind = .call,
                        cleanup: @escaping (NqrbAudioOwnership.Lease) -> Void = { _ in }) throws -> NqrbAudioOwnership.Lease {
        try ownership.acquire(owner, kind: kind, cleanup: cleanup)
    }
    static func ownershipRegressions() throws {
        let sdk = Gateway()
        // Use a separate fresh instance so independent SDK references are visible.
        let coordinated = NqrbAudioOwnership(gateway: sdk)
        var recorderStops = 0
        var playerStops = 0
        let record = try acquire(coordinated, "synthetic-record", .voice) { old in
            check(!sdk.locked); recorderStops += 1; coordinated.finish(old)
        }
        try coordinated.activate(record, profile: .record)
        let call = try acquire(coordinated, "synthetic-call")
        check(recorderStops == 1 && !coordinated.owns(record))
        check(coordinated.finish(record) == .succeeded)
        check(coordinated.owns(call) && sdk.references == 1)
        try coordinated.activate(call, profile: .call)
        let beforeDenial = sdk.trace
        rejects { _ = try acquire(coordinated, "synthetic-play", .voice) { _ in playerStops += 1 } }
        check(sdk.trace == beforeDenial)
        check(coordinated.finish(call, clearCallRoute: true) == .succeeded)
        let player = try acquire(coordinated, "synthetic-play", .voice) { old in
            check(!sdk.locked); playerStops += 1; coordinated.finish(old)
        }
        try coordinated.activate(player, profile: .playback)
        let newCall = try acquire(coordinated, "synthetic-new-call")
        check(playerStops == 1 && coordinated.owns(newCall))
        try coordinated.activate(newCall, profile: .call)
        let count = sdk.trace.count
        check(coordinated.finish(player) == .succeeded)
        rejects { try coordinated.setRoute("speaker", for: player) }
        check(sdk.trace.count == count)
        let duplicate = try acquire(coordinated, "synthetic-new-call")
        check(duplicate === newCall)
        let acquired = try coordinated.activate(duplicate, profile: .call)
        check(!acquired && sdk.trace.count == count && sdk.references == 2)
        // A caller-only failure must not roll back the earlier token.
        if acquired { coordinated.finish(duplicate) }
        check(coordinated.owns(newCall) && sdk.references == 2)
        try coordinated.setRoute("speaker", for: newCall)
        check(coordinated.finish(newCall, clearCallRoute: true) == .succeeded)
        let final = sdk.trace
        check(coordinated.finish(newCall, clearCallRoute: true) == .succeeded)
        check(sdk.trace == final && sdk.references == 1)
        check(recorderStops == 1 && playerStops == 1)
        // Fresh leases with the same owner have different exact incarnations.
        let first = try acquire(coordinated, "same")
        coordinated.finish(first)
        let second = try acquire(coordinated, "same")
        check(second !== first && second.incarnation > first.incarnation)
        coordinated.finish(first); check(coordinated.owns(second)); coordinated.finish(second)
    }
    static func pauseAndTransitions() throws {
        for profile: NqrbAudioOwnership.Profile in [.record, .playback] {
            for paused in [false, true] {
                let sdk = Gateway()
                let coordinator = NqrbAudioOwnership(gateway: sdk)
                var stops = 0
                let voice = try acquire(coordinator, "voice", .voice) { lease in
                    check(!sdk.locked); stops += 1; coordinator.finish(lease)
                }
                try coordinator.activate(voice, profile: profile)
                if paused {
                    check(coordinator.pause(voice) == .succeeded && coordinator.owns(voice))
                    let trace = sdk.trace
                    check(coordinator.pause(voice) == .succeeded && sdk.trace == trace)
                }
                let call = try acquire(coordinator, "call")
                try coordinator.activate(call, profile: .call)
                check(stops == 1 && sdk.references == 2)
                let trace = sdk.trace
                check(coordinator.pause(voice) == .succeeded)
                coordinator.finish(voice, clearCallRoute: true)
                check(sdk.trace == trace)
                let next = try acquire(coordinator, "next-call")
                try coordinator.activate(next, profile: .call)
                check(sdk.references == 2 && !coordinator.owns(call))
                coordinator.finish(call, clearCallRoute: true)
                coordinator.finish(next, clearCallRoute: true)
                let after = try acquire(coordinator, "after-call", .voice)
                try coordinator.activate(after, profile: .playback)
                coordinator.finish(after)
                check(sdk.references == 1)
                // Denied activation of a stale same-owner incarnation.
                let stale = try acquire(coordinator, "old"); coordinator.finish(stale)
                rejects { try coordinator.activate(stale, profile: .playback) }
            }
        }
        let sdk = Gateway()
        let owner = NqrbAudioOwnership(gateway: sdk)
        let player = try acquire(owner, "resume", .voice)
        try owner.activate(player, profile: .playback)
        for _ in 0..<3 {
            check(owner.pause(player) == .succeeded && sdk.references == 1)
            let before = sdk.trace
            check(owner.pause(player) == .succeeded && sdk.trace == before)
            let resumed = try owner.activate(player, profile: .playback)
            check(resumed)
            check(sdk.references == 2)
            let duplicate = try owner.activate(player, profile: .playback)
            check(!duplicate)
        }
        owner.finish(player); check(sdk.references == 1)
        let identity = NqrbAudioEventIdentity()
        let a = try acquire(owner, "a", .voice)
        identity.publish(a)
        let captured = identity.snapshot()
        let b = try acquire(owner, "b", .voice)
        identity.publish(b); identity.clear(a)
        check(captured === a && !owner.owns(captured!) && identity.snapshot() === b)
        owner.finish(b)
    }
    static func failures() throws {
        for failure in ["category:call", "YES"] {
            let sdk = Gateway()
            let coordinator = NqrbAudioOwnership(gateway: sdk)
            sdk.failures = [failure]
            let lease = try acquire(coordinator, "setup")
            rejects { try coordinator.activate(lease, profile: .call) }
            check(!coordinator.owns(lease) && sdk.references == 1 && !sdk.trace.contains("NO"))
            coordinator.finish(lease); check(!sdk.trace.contains("NO"))
            sdk.failures = []
            let retry = try acquire(coordinator, "retry")
            try coordinator.activate(retry, profile: .call); coordinator.finish(retry)
            check(sdk.references == 1)
            // Post-YES disk/recorder/player/snapshot failure releases exactly once.
            let post = try acquire(coordinator, "post", .voice)
            try coordinator.activate(post, profile: .record)
            check(coordinator.finish(post) == .succeeded); check(coordinator.finish(post) == .succeeded)
            check(sdk.references == 1 && sdk.trace.filter { $0 == "NO" }.count == 2)
        }
        for failureSet: Set<String> in [["clearOutput"], ["clearInput"], ["clearOutput", "clearInput"]] {
            let sdk = Gateway()
            let owner = NqrbAudioOwnership(gateway: sdk)
            let lease = try acquire(owner, "route-clear")
            try owner.activate(lease, profile: .call); sdk.failures = failureSet
            check(owner.finish(lease, clearCallRoute: true) == .unknown)
            check(Array(sdk.trace.suffix(3)) == ["clearOutput", "clearInput", "NO"] && sdk.references == 1)
            let trace = sdk.trace
            check(owner.finish(lease, clearCallRoute: true) == .unknown)
            check(Array(sdk.trace.dropFirst(trace.count)) == ["clearOutput", "clearInput"].filter { failureSet.contains($0) })
            check(owner.resultForRetiredOwner("route-clear") == .unknown)
            rejects { _ = try acquire(owner, "next") }
            rejects { _ = try acquire(owner, "voice", .voice) }
            sdk.failures = []
            let beforeRetry = sdk.trace.count
            check(owner.finish(lease, clearCallRoute: true) == .succeeded)
            check(Array(sdk.trace.dropFirst(beforeRetry)) == ["clearOutput", "clearInput"].filter { failureSet.contains($0) })
            check(sdk.trace.filter { $0 == "NO" }.count == 1 && sdk.references == 1)
            let settled = sdk.trace
            check(owner.finish(lease, clearCallRoute: true) == .succeeded && sdk.trace == settled)
            let rebound = try acquire(owner, "route-clear")
            try owner.activate(rebound, profile: .call)
            check(owner.finish(rebound, clearCallRoute: true) == .succeeded)
            check(owner.resultForRetiredOwner("route-clear") == nil)
            check(owner.finish(lease) == .succeeded)
            check(owner.resultForRetiredOwner("route-clear") == nil)
        }
        for consumes in [false, true] {
            for paused in [false, true] {
                let sdk = Gateway()
                let coordinator = NqrbAudioOwnership(gateway: sdk)
                let lease = try acquire(coordinator, "uncertain", paused ? .voice : .call)
                try coordinator.activate(lease, profile: paused ? .playback : .call)
                sdk.failedNoConsumes = consumes; sdk.failures = ["NO", "clearOutput"]
                if paused { check(coordinator.pause(lease) == .unknown) }
                else { check(coordinator.finish(lease, clearCallRoute: true) == .unknown) }
                let noCount = sdk.trace.filter { $0 == "NO" }.count
                check(noCount == 1)
                check(coordinator.pause(lease) == .unknown)
                check(coordinator.finish(lease, clearCallRoute: true) == .unknown)
                check(coordinator.finish(lease) == .unknown)
                check(coordinator.resultForRetiredOwner("uncertain") == .unknown)
                let trace = sdk.trace
                sdk.failures = [] // Recovery/retry never clears coordinator poison.
                rejects { _ = try acquire(coordinator, "fresh") }
                rejects { _ = try acquire(coordinator, "uncertain", .voice) }
                rejects { try coordinator.activate(lease, profile: .playback) }
                rejects { try coordinator.setRoute("speaker", for: lease) }
                check(sdk.trace == trace && sdk.trace.filter { $0 == "NO" }.count == 1)
                check(sdk.references == (consumes ? 1 : 2))
            }
        }
        let sdk = Gateway()
        let coordinator = NqrbAudioOwnership(gateway: sdk)
        let call = try acquire(coordinator, "call")
        try coordinator.activate(call, profile: .call)
        sdk.failures = ["route:bluetooth"]
        rejects { try coordinator.setRoute("bluetooth", for: call) }
        check(coordinator.owns(call) && sdk.references == 2)
        coordinator.finish(call, clearCallRoute: true); check(sdk.references == 1)
        let player = try acquire(coordinator, "player", .voice)
        try coordinator.activate(player, profile: .playback)
        check(coordinator.pause(player) == .succeeded)
        sdk.failures = ["category:playback"]
        rejects { try coordinator.activate(player, profile: .playback) }
        coordinator.finish(player)
        check(sdk.references == 1)
    }
    static func reentry() throws {
        let sdk = Gateway(), owner = NqrbAudioOwnership(gateway: sdk)
        var third: NqrbAudioOwnership.Lease?
        var stops = 0
        let old = try acquire(owner, "old-player", .voice) { old in
            check(!sdk.locked); stops += 1
            owner.finish(old)
            // Actual arbitrary host event reentry replaces the pending call.
            third = try! acquire(owner, "third-call")
            try! owner.activate(third!, profile: .call)
        }
        try owner.activate(old, profile: .playback)
        rejects { _ = try acquire(owner, "pending-call") }
        check(stops == 1 && owner.owns(third!) && sdk.references == 2)
        let before = sdk.trace
        owner.finish(old, clearCallRoute: true)
        rejects { try owner.setRoute("speaker", for: old) }
        check(sdk.trace == before)
        owner.finish(third!, clearCallRoute: true); check(sdk.references == 1)

        // A reentrant activation cannot bypass an old token whose cleanup hasn't
        // yet released it. Reservation replacement is still detected by acquire.
        let sdk2 = Gateway(), owner2 = NqrbAudioOwnership(gateway: sdk2)
        var reservation: NqrbAudioOwnership.Lease?
        let held = try acquire(owner2, "held", .voice) { _ in
            check(!sdk2.locked)
            reservation = try! acquire(owner2, "reentrant")
            rejects { try owner2.activate(reservation!, profile: .call) }
        }
        try owner2.activate(held, profile: .record)
        rejects { _ = try acquire(owner2, "displaced") }
        check(sdk2.references == 1 && owner2.owns(reservation!))
        try owner2.activate(reservation!, profile: .call)
        owner2.finish(reservation!); check(sdk2.references == 1)
    }
    static func barrier() {
        let sdk = Gateway()
        let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        let attempted = DispatchSemaphore(value: 0), done = DispatchSemaphore(value: 0)
        sdk.contended = attempted
        DispatchQueue.global().async {
            sdk.withConfigurationLock { entered.signal(); precondition(release.wait(timeout: .now() + 10) == .success) }
        }
        check(entered.wait(timeout: .now() + 10) == .success)
        // Tests execute this instance on ONE worker; production defaults to main.
        let owner = NqrbAudioOwnership(gateway: sdk, checkThread: {})
        DispatchQueue.global().async {
            let call = try! acquire(owner, "barrier")
            try! owner.activate(call, profile: .call)
            try! owner.setRoute("speaker", for: call)
            owner.finish(call, clearCallRoute: true)
            done.signal()
        }
        check(attempted.wait(timeout: .now() + 10) == .success)
        check(sdk.trace.isEmpty, "no setter while independent SDK holder owns gate")
        release.signal()
        check(done.wait(timeout: .now() + 10) == .success)
        check(sdk.trace == ["category:call", "YES", "route:speaker", "clearOutput", "clearInput", "NO"])
        check(sdk.references == 1 && !sdk.locked)
    }
    static func main() throws {
        try ownershipRegressions()
        try pauseAndTransitions()
        try failures()
        try reentry()
        barrier()
        try deferredConnectRegression()
        let phases: [String: NqrbSafeDiagnostics.Phase] = [
            "StartOutgoingCall": .start, "GetIncomingCall": .receipt,
            "GetCallDeliveryStatus": .receipt, "ConfirmIncomingReceipt": .receipt,
            "GetCallIceConfiguration": .ice, "CallIceCandidate": .ice,
            "JoinCall": .join, "CallOffer": .join, "CallAnswer": .join,
            "AnswerIncomingCall": .join, "EndCall": .end,
            "RejectIncomingCall": .end, "CallMuteState": .audio,
        ]
        for (method, phase) in phases { precondition(NqrbSafeDiagnostics.phase(method) == phase) }
        let timeout = NqrbSafeDiagnostics.failure(NSError(domain: NSURLErrorDomain, code: NSURLErrorTimedOut))
        precondition(timeout.category == .timeout && timeout.code == NSURLErrorTimedOut)
        precondition(NqrbSafeDiagnostics.failure(SignalRError.httpTimeoutError) == timeout)
        precondition(NqrbSafeDiagnostics.failure(SignalRError.serverTimeout(30)) == timeout)
        let rejected = NqrbSafeDiagnostics.failure(SignalRError.invocationError("synthetic-private-payload"))
        precondition(rejected.category == .rejected && rejected.code == 0 && rejected.domain == "signalr")
        precondition(NqrbSafeDiagnostics.failure(NSError(domain: "synthetic-private-domain", code: 123)).domain == "other")
        print("PASS audio leases: call preemption, call priority, exactly-once cleanup, stale release fence")
        print("PASS actual calling method phases, distinct timeout, safe allowlisted diagnostics")
        print("PASS production coordinator: \(assertions) assertions; SDK tokens, errors, Unknown, resume, reentry, exact events, deterministic shared-gate barrier")
    }

    // Compile the real connect and scene methods on every run. Only SDK types
    // are synthetic; a suspended predecessor stop is the deterministic barrier.
    static func deferredConnectRegression() throws {
        let source = try String(contentsOfFile: "mobile/NqrbMobile/iosApp/NqrbIOS/App/NqrbNativeCalling.swift", encoding: .utf8)
        func chunk(_ begin: String, _ end: String) -> String {
            precondition(source.components(separatedBy: begin).count == 2)
            precondition(source.components(separatedBy: end).count == 2)
            let first = source.range(of: begin)!.lowerBound
            let last = source.range(of: end, range: first..<source.endIndex)!.lowerBound
            return String(source[first..<last])
        }
        let directory = URL(fileURLWithPath: "/private/tmp/nqrb-connect-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let fixture = #"""
        import Foundation
        enum NqrbIosNativeOperationStatus { case success, failed }
        struct NqrbIosNativeOperationResult { let status: NqrbIosNativeOperationStatus }
        final class NativeCompletion {
            var completed = false
            let callback: (NqrbIosNativeOperationResult) -> Void
            init(_ callback: @escaping (NqrbIosNativeOperationResult) -> Void) { self.callback = callback }
            func fail() { if !completed { completed = true; callback(.init(status: .failed)) } }
            func succeed() { if !completed { completed = true; callback(.init(status: .success)) } }
        }
        enum NqrbSafeDiagnostics { enum Phase { case connect }; static func record(_ phase: Phase, error: Error? = nil) {} }
        enum NqrbAudioDiagnostics { static func fence(_ work: () -> Void) { work() } }
        final class NqrbWebRTCPeer { func stopAudioDiagnostics() {} }
        final class Lifecycle { func onForeground() {}; func onBackground() {} }
        struct HttpConnectionOptions {
            var accessTokenFactory: (@Sendable () async throws -> String?)?
            var logMessageContent = false; var timeout: Double = 0
        }
        final class HubConnection: @unchecked Sendable {
            var stopEntered = false, starts = 0, credentials = 0
            var blockStop = false
            var releaseStop: CheckedContinuation<Void, Never>?
            var factory: (@Sendable () async throws -> String?)?
            func stop() async {
                stopEntered = true
                if blockStop { await withCheckedContinuation { releaseStop = $0 } }
            }
            func start() async throws {
                starts += 1
                if try await factory?() != nil { credentials += 1 }
            }
        }
        final class HubConnectionBuilder {
            static var built: [HubConnection] = []
            var options = HttpConnectionOptions()
            func withUrl(url: String, options: HttpConnectionOptions) -> Self { self.options = options; return self }
            func withKeepAliveInterval(keepAliveInterval: Double) -> Self { self }
            func withServerTimeout(serverTimeout: Double) -> Self { self }
            func build() -> HubConnection {
                let connection = HubConnection(); connection.factory = options.accessTokenFactory
                Self.built.append(connection); return connection
            }
        }
        final class Outgoing { func quarantine(generation: Int64) -> Bool { false } }
        final class Host: @unchecked Sendable {
            let lock = NSLock()
            var connections: [Int64: HubConnection] = [:]
            var activeConnectionGeneration: Int64 = -1, newestConnectionGeneration: Int64 = -1, invalidatedThroughGeneration: Int64 = -1
            var callSceneForeground = true, audioSceneVersion: UInt64 = 0
            var backgroundAudioProof: Int? = nil
            var audioDiagnosticsAllowed = true, diagnosticMediaRevoked = false, diagnosticRevocation: UInt64 = 0
            var lifecycleController: Lifecycle? = nil, media: NqrbWebRTCPeer? = nil
            let outgoingStart = Outgoing()
            func withLock<T>(_ work: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return work() }
            func diagnosticTransition(_ work: () -> Void) { work() }
            func register(connection: HubConnection, generation: Int64) async {}
            func removeConnection(_ connection: HubConnection, generation: Int64) {
                withLock { if connections[generation] === connection { connections.removeValue(forKey: generation) } }
            }
            func invalidateConnection(_ generation: Int64) { withLock { invalidatedThroughGeneration = max(invalidatedThroughGeneration, generation) } }
            func timeoutTask(_ once: NativeCompletion, phase: NqrbSafeDiagnostics.Phase, onTimeout: @escaping @Sendable () -> Void) -> Task<Void, Never> { Task {} }
        """#
        let tests = #"""
        }
        @main enum Regression {
            static func pump(_ condition: () -> Bool) {
                let deadline = Date(timeIntervalSinceNow: 5)
                while !condition() { precondition(Date() < deadline); _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.001)) }
            }
            static func main() {
                for returnHome in [false, true] {
                    let host = Host(), predecessor = HubConnection()
                    predecessor.blockStop = true
                    host.connections[1] = predecessor; host.activeConnectionGeneration = 1
                    var outcome: NqrbIosNativeOperationStatus?
                    host.connect(hubUrl: "https://synthetic.invalid", accessToken: "synthetic", connectionGeneration: 2) { outcome = $0.status }
                    pump { predecessor.releaseStop != nil }
                    let candidate = HubConnectionBuilder.built.last!
                    host.sceneEnteredBackground()
                    if returnHome { host.sceneBecameActive() }
                    predecessor.releaseStop!.resume()
                    pump { outcome != nil }
                    precondition(outcome == .failed && candidate.starts == 0 && candidate.credentials == 0)
                    precondition(host.connections[2] == nil)
                }
                // Same-scene control proves the fixture can start and consume a token.
                let host = Host(); var result: NqrbIosNativeOperationStatus?
                host.connect(hubUrl: "https://synthetic.invalid", accessToken: "synthetic", connectionGeneration: 1) { result = $0.status }
                pump { result != nil }
                let candidate = HubConnectionBuilder.built.last!
                precondition(result == .success && candidate.starts == 1 && candidate.credentials == 1)
                // Credential factory itself refuses a stale scene after dispatch.
                host.sceneEnteredBackground(); host.sceneBecameActive()
                var refused = false
                Task { do { _ = try await candidate.factory?(); preconditionFailure("stale credential consumed") } catch { refused = true } }
                pump { refused }
                print("PASS extracted production connect: deferred stop/Home, Home-return, exact registration, credential fence and same-scene control")
            }
        }
        """#
        let program = fixture + "\n" + chunk("    func sceneBecameActive()", "    func proveBackgroundAudio(") +
            chunk("    func connect(", "    func disconnect(") + tests
        let swift = directory.appendingPathComponent("connect.swift")
        try program.write(to: swift, atomically: true, encoding: .utf8)
        let developer = ProcessInfo.processInfo.environment["DEVELOPER_DIR"] ?? "/Applications/Xcode-27.0.0.app/Contents/Developer"
        let compile = Process()
        compile.executableURL = URL(fileURLWithPath: developer + "/Toolchains/XcodeDefault.xctoolchain/usr/bin/swiftc")
        compile.arguments = ["-swift-version", "5", "-parse-as-library", "-sdk", developer + "/Platforms/MacOSX.platform/Developer/SDKs/MacOSX.sdk",
            "-module-cache-path", directory.appendingPathComponent("cache").path, swift.path, "-o", directory.appendingPathComponent("connect").path]
        try compile.run(); compile.waitUntilExit(); precondition(compile.terminationStatus == 0)
        let run = Process(); run.executableURL = directory.appendingPathComponent("connect")
        try run.run(); run.waitUntilExit(); precondition(run.terminationStatus == 0)
        print("CONNECT_ARTIFACTS \(directory.path)")
    }
}
#endif

#if NQRB_MEDIA_HARNESS
// BEGIN MEDIA BOUNDARIES
import Foundation
import AVFoundation

// Host substitutes for unavailable iOS media/session boundary types ONLY.
// NqrbChatMedia, disk and the coordinator compile unchanged from product files.
let AVAudioSessionInterruptionTypeKey = "NqrbTestInterruptionType"
final class AVAudioSession: NSObject {
    enum RecordPermission { case granted, denied }
    enum InterruptionType: UInt { case began = 1 }
    static let interruptionNotification = Notification.Name("NqrbTestInterruption")
    static let value = AVAudioSession()
    static func sharedInstance() -> AVAudioSession { value }
    var recordPermission = RecordPermission.granted
}
protocol AVAudioRecorderDelegate: AnyObject {
    func audioRecorderEncodeErrorDidOccur(_ recorder: AVAudioRecorder, error: Error?)
    func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool)
}
@objc(NqrbTestRecorder) final class AVAudioRecorder: NSObject {
    static let fixture = try! Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
    static var instances: [AVAudioRecorder] = []
    static var failInit = false, failPrepare = false, failRecord = false
    static var onRecord: (() -> Void)?
    weak var delegate: AVAudioRecorderDelegate?
    var isMeteringEnabled = false
    let url: URL
    var stops = 0
    init(url: URL, settings: [String: Any]) throws {
        if Self.failInit { throw NqrbChatDiskError.unavailable }
        self.url = url; super.init(); Self.instances.append(self)
    }
    func prepareToRecord() -> Bool { !Self.failPrepare }
    func record() -> Bool {
        try! Self.fixture.write(to: url)
        Self.onRecord?()
        return !Self.failRecord
    }
    func stop() { stops += 1 }
    func updateMeters() {}
    func averagePower(forChannel: Int) -> Float { -20 }
}
protocol AVAudioPlayerDelegate: AnyObject {
    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool)
    func audioPlayerDecodeErrorDidOccur(_ player: AVAudioPlayer, error: Error?)
}
@objc(NqrbTestPlayer) final class AVAudioPlayer: NSObject {
    static var instances: [AVAudioPlayer] = []
    static var failInit = false, failPrepare = false, failPlay = false
    static var onPlay: (() -> Void)?
    weak var delegate: AVAudioPlayerDelegate?
    var isPlaying = false
    var currentTime: Double = 0
    let duration: Double = 2.024
    var stops = 0
    init(contentsOf: URL) throws {
        if Self.failInit { throw NqrbChatDiskError.unavailable }
        super.init(); Self.instances.append(self)
    }
    func prepareToPlay() -> Bool { !Self.failPrepare }
    func play() -> Bool { Self.onPlay?(); isPlaying = !Self.failPlay; return isPlaying }
    func pause() { isPlaying = false }
    func stop() { stops += 1; isPlaying = false }
}
final class MediaGateway: NqrbAudioSessionGateway {
    var locked = false, yes = 0, no = 0, count = 1, failNo = false
    func withConfigurationLock<T>(_ action: () throws -> T) rethrows -> T {
        precondition(!locked); locked = true; defer { locked = false }; return try action()
    }
    func configure(_ profile: NqrbAudioOwnership.Profile) throws { precondition(locked) }
    func setActive(_ enabled: Bool) throws {
        precondition(locked)
        if enabled { yes += 1; count += 1 }
        else { no += 1; count -= 1; if failNo { throw NqrbChatDiskError.unavailable } }
    }
    func applyRoute(_ route: String) throws { precondition(locked) }
    func clearOutputOverride() throws { precondition(locked) }
    func clearPreferredInput() throws { precondition(locked) }
}
extension NqrbAudioOwnership { static let shared = NqrbAudioOwnership(gateway: MediaGateway()) }

@main enum MediaRegression {
    static var checks = 0
    static func expect(_ value: @autoclosure () -> Bool, line: UInt = #line) {
        checks += 1; precondition(value(), "media regression line \(line)")
    }
    static func drain() {
        var completed = false
        DispatchQueue.main.async { completed = true }
        while !completed { _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.01)) }
    }
    static func main() throws {
        let root = URL(fileURLWithPath: "/private/tmp/nqrb-repair-media-" + UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = try NqrbChatDisk(root: root, testDecoder: { url in
            guard try Data(contentsOf: url) == AVAudioRecorder.fixture else { throw NqrbChatDiskError.invalid }
            return 2024
        })
        let account = NqrbChatAccount(applicationId: "synthetic-app", subjectId: "synthetic-owner")
        let scope = try JSONSerialization.jsonObject(with: JSONEncoder().encode(account))
        func request(_ data: [String: Any]) -> String { String(decoding: try! JSONSerialization.data(withJSONObject: data), as: UTF8.self) }
        let record = request(["scope": scope, "conversationId": "synthetic-thread"])
        let sdk = MediaGateway(), owner = NqrbAudioOwnership(gateway: MediaGateway())
        let coordinator = NqrbAudioOwnership(gateway: sdk)
        let media = NqrbChatMedia(disk: disk, ownership: coordinator)
        media.updateAccount(account)
        var events: [(String, String)] = []
        media.event = { name, payload in expect(!sdk.locked); events.append((name, payload)) }
        // Real production guard runs before acquire/any SDK setter.
        AVAudioSession.value.recordPermission = .denied
        expect(media.perform("record", request: record) == nil && sdk.yes == 0)
        AVAudioSession.value.recordPermission = .granted
        media.setForeground(false)
        expect(media.perform("record", request: record) == nil && sdk.yes == 0)
        media.setForeground(true)
        for stage in 0..<3 {
            AVAudioRecorder.failInit = stage == 0
            AVAudioRecorder.failPrepare = stage == 1
            AVAudioRecorder.failRecord = stage == 2
            expect(media.perform("record", request: record) == nil)
            expect(sdk.yes == stage + 1 && sdk.no == stage + 1 && sdk.count == 1)
        }
        AVAudioRecorder.failInit = false; AVAudioRecorder.failPrepare = false; AVAudioRecorder.failRecord = false
        expect(media.perform("record", request: record) != nil)
        let staleRecorder = AVAudioRecorder.instances.last!
        let draftString = media.perform("finish", request: "{}")!
        expect(sdk.count == 1 && staleRecorder.stops == 1)
        let draft = try JSONSerialization.jsonObject(with: Data(draftString.utf8))
        let play = request(["draft": draft])
        for stage in 0..<3 {
            AVAudioPlayer.failInit = stage == 0
            AVAudioPlayer.failPrepare = stage == 1
            AVAudioPlayer.failPlay = stage == 2
            expect(media.perform("playDraft", request: play) == nil && sdk.count == 1)
        }
        AVAudioPlayer.failInit = false; AVAudioPlayer.failPrepare = false; AVAudioPlayer.failPlay = false
        expect(media.perform("playDraft", request: play) != nil && sdk.count == 2)
        let player = AVAudioPlayer.instances.last!
        expect(media.perform("pause", request: "{}") != nil && sdk.count == 1)
        let no = sdk.no
        expect(media.perform("pause", request: "{}") != nil && sdk.no == no)
        expect(media.perform("resume", request: "{}") != nil && sdk.count == 2)
        expect(media.perform("pause", request: "{}") != nil && sdk.count == 1)
        AVAudioPlayer.failPlay = true
        expect(media.perform("resume", request: "{}") == nil && sdk.count == 1 && player.stops == 1)
        expect(media.perform("resume", request: "{}") == nil && sdk.count == 1)
        AVAudioPlayer.failPlay = false
        // All three preemption paths stop exactly the media that owns the lease.
        for state in ["record", "playing", "paused"] {
            if state == "record" { expect(media.perform("record", request: record) != nil) }
            else {
                expect(media.perform("playDraft", request: play) != nil)
                if state == "paused" { expect(media.perform("pause", request: "{}") != nil) }
            }
            let recorder = AVAudioRecorder.instances.last!, player = AVAudioPlayer.instances.last!
            let rStops = recorder.stops, pStops = player.stops
            let call = try coordinator.acquire("call-" + state, kind: .call) { _ in }
            try coordinator.activate(call, profile: .call)
            expect(sdk.count == 2)
            expect(state == "record" ? recorder.stops == rStops + 1 : player.stops == pStops + 1)
            let before = sdk.yes
            expect(media.perform("record", request: record) == nil && sdk.yes == before)
            expect(media.perform("playDraft", request: play) == nil && sdk.yes == before)
            expect(media.perform("resume", request: "{}") == nil && sdk.yes == before)
            coordinator.finish(call, clearCallRoute: true); expect(sdk.count == 1)
        }
        // Event-time interruption captured before a replacement must not shut it down.
        expect(media.perform("record", request: record) != nil)
        let entered = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            sdk.withConfigurationLock {
                NotificationCenter.default.post(name: AVAudioSession.interruptionNotification, object: AVAudioSession.value,
                    userInfo: [AVAudioSessionInterruptionTypeKey: UInt(1)])
            }
            entered.signal()
        }
        expect(entered.wait(timeout: .now() + 5) == .success)
        _ = media.perform("cancel", request: "{}")
        expect(media.perform("record", request: record) != nil)
        let replacement = AVAudioRecorder.instances.last!
        // Old delegate on SDK thread captures current identity but still must pass
        // exact recorder identity when eventually delivered on main.
        DispatchQueue.global().async {
            staleRecorder.delegate?.audioRecorderEncodeErrorDidOccur(staleRecorder, error: nil)
            entered.signal()
        }
        expect(entered.wait(timeout: .now() + 5) == .success)
        drain()
        expect(replacement.stops == 0 && sdk.count == 2)
        media.updateAccount(nil); expect(replacement.stops == 1 && sdk.count == 1)
        media.updateAccount(account)
        expect(media.perform("playDraft", request: play) != nil)
        let backgroundPlayer = AVAudioPlayer.instances.last!
        media.setForeground(false); expect(backgroundPlayer.stops == 1 && sdk.count == 1)
        media.setForeground(true)
        // Loss of exact reservation during native setup stops only the transient
        // object, after returning from the SDK transaction and before publication.
        var setupCall: NqrbAudioOwnership.Lease?
        AVAudioRecorder.onRecord = {
            expect(!sdk.locked)
            setupCall = try! coordinator.acquire("setup-call", kind: .call) { _ in }
            try! coordinator.activate(setupCall!, profile: .call)
        }
        expect(media.perform("record", request: record) == nil && sdk.count == 2)
        expect(AVAudioRecorder.instances.last!.stops == 1 && coordinator.owns(setupCall!))
        AVAudioRecorder.onRecord = nil
        coordinator.finish(setupCall!); expect(sdk.count == 1)
        AVAudioPlayer.onPlay = {
            expect(!sdk.locked)
            setupCall = try! coordinator.acquire("player-setup-call", kind: .call) { _ in }
            try! coordinator.activate(setupCall!, profile: .call)
        }
        expect(media.perform("playDraft", request: play) == nil && sdk.count == 2)
        expect(AVAudioPlayer.instances.last!.stops == 1 && coordinator.owns(setupCall!))
        AVAudioPlayer.onPlay = nil
        coordinator.finish(setupCall!); expect(sdk.count == 1)
        // Reentrant old cleanup installs a new owner; pending media cannot publish.
        expect(media.perform("record", request: record) != nil)
        var third: NqrbAudioOwnership.Lease?
        media.event = { name, _ in
            expect(!sdk.locked)
            if name == "automaticStop" {
                third = try! coordinator.acquire("third", kind: .call) { _ in }
                try! coordinator.activate(third!, profile: .call)
            }
        }
        do { _ = try coordinator.acquire("pending", kind: .call) { _ in }; preconditionFailure("pending admitted") } catch {}
        expect(third != nil && coordinator.owns(third!) && sdk.count == 2)
        coordinator.finish(third!); expect(sdk.count == 1)
        media.event = { _, _ in expect(!sdk.locked) }
        // Ambiguous pause cannot be repeated into another NO or a fresh YES.
        expect(media.perform("playDraft", request: play) != nil)
        sdk.failNo = true
        expect(media.perform("pause", request: "{}") == nil)
        let attemptedNo = sdk.no, attemptedYes = sdk.yes
        _ = media.perform("pause", request: "{}")
        _ = media.perform("resume", request: "{}")
        _ = media.perform("stop", request: "{}")
        expect(media.perform("playDraft", request: play) == nil)
        media.shutdown(); expect(sdk.no == attemptedNo && sdk.yes == attemptedYes)
        let unused = try owner.acquire("unused", kind: .voice) { _ in }; owner.finish(unused)
        // Cleanup Unknown is independent of a valid, account-scoped draft.
        for automatic in [false, true] {
            let boundary = MediaGateway(), ownership = NqrbAudioOwnership(gateway: MediaGateway())
            let poisonOwner = NqrbAudioOwnership(gateway: boundary)
            let recording = NqrbChatMedia(disk: disk, ownership: poisonOwner)
            recording.updateAccount(account)
            var published: [String] = []
            recording.event = { name, payload in
                expect(!boundary.locked)
                if name == "automaticStop" { published.append(payload) }
            }
            expect(recording.perform("record", request: record) != nil)
            let recorder = AVAudioRecorder.instances.last!
            boundary.failNo = true
            let payload: String
            if automatic {
                recording.audioRecorderDidFinishRecording(recorder, successfully: true)
                recording.audioRecorderDidFinishRecording(recorder, successfully: true)
                drain()
                expect(published.count == 1)
                payload = published[0]
            } else { payload = recording.perform("finish", request: "{}")! }
            let completed = try JSONDecoder().decode(NqrbChatDraft.self, from: Data(payload.utf8))
            let verified = try disk.verifiedDraft(completed)
            expect(completed.owner == account && verified != nil)
            expect(FileManager.default.fileExists(atPath: recorder.url.path) && recorder.stops == 1)
            expect(recording.perform("finish", request: "{}") == nil)
            expect(recording.perform("record", request: record) == nil)
            expect(boundary.no == 1 && boundary.yes == 1 && boundary.count == 1)
            recording.shutdown(); expect(boundary.no == 1)
            let unused = try ownership.acquire("unused", kind: .voice) { _ in }; ownership.finish(unused)
        }
        for disposition in ["corrupt", "missing", "cancel"] {
            let boundary = MediaGateway(), ownership = NqrbAudioOwnership(gateway: MediaGateway())
            let recorderOwner = NqrbAudioOwnership(gateway: boundary)
            let recording = NqrbChatMedia(disk: disk, ownership: recorderOwner)
            recording.updateAccount(account)
            expect(recording.perform("record", request: record) != nil)
            let recorder = AVAudioRecorder.instances.last!
            if disposition == "corrupt" { try Data([1, 2, 3]).write(to: recorder.url) }
            if disposition == "missing" { try FileManager.default.removeItem(at: recorder.url) }
            boundary.failNo = true
            if disposition == "cancel" { _ = recording.perform("cancel", request: "{}") }
            else { expect(recording.perform("finish", request: "{}") == nil) }
            expect(!FileManager.default.fileExists(atPath: recorder.url.path) && recorder.stops == 1 && boundary.no == 1)
            let unused = try ownership.acquire("unused", kind: .voice) { _ in }; ownership.finish(unused)
        }
        print("PASS actual NqrbChatMedia + coordinator + real disk/fixture: \(checks) assertions; valid manual/automatic Unknown drafts, poison, corrupt/missing/cancel; not native codec/device acceptance")
    }
}
// END MEDIA BOUNDARIES
#endif

#if NQRB_ADAPTER_HARNESS
// BEGIN ADAPTER BOUNDARIES
import Foundation
final class AVAudioSession {
    enum Category: String { case playAndRecord, playback }
    enum Mode: String { case voiceChat, `default` }
    enum Port { case builtInMic, bluetoothHFP, headsetMic }
    enum PortOverride: String { case speaker, none }
    struct CategoryOptions: OptionSet {
        let rawValue: Int
        static let allowBluetoothHFP = Self(rawValue: 1)
        static let defaultToSpeaker = Self(rawValue: 2)
    }
    var availableInputs: [AVAudioSessionPortDescription]? = []
    func setPreferredInput(_ input: AVAudioSessionPortDescription?) throws {
        precondition(input == nil)
        try RTCAudioSession.value.record("direct:nilInput")
    }
}
final class AVAudioSessionPortDescription {
    let portType: AVAudioSession.Port
    init(_ type: AVAudioSession.Port) { portType = type }
}
final class RTCAudioSession {
    static let value = RTCAudioSession()
    static func sharedInstance() -> RTCAudioSession { value }
    let session = AVAudioSession()
    var locked = false, trace: [String] = [], counts = 1
    func lockForConfiguration() { precondition(!locked); locked = true }
    func unlockForConfiguration() { precondition(locked); locked = false }
    func record(_ value: String) throws { precondition(locked); trace.append(value) }
    func setCategory(_ category: AVAudioSession.Category, mode: AVAudioSession.Mode, options: AVAudioSession.CategoryOptions) throws {
        try record("category:\(category.rawValue):\(mode.rawValue):\(options.rawValue)")
    }
    func setActive(_ active: Bool) throws { try record(active ? "YES" : "NO"); counts += active ? 1 : -1 }
    func overrideOutputAudioPort(_ port: AVAudioSession.PortOverride) throws { try record("output:" + port.rawValue) }
    // Nonnullable by design, mirroring M155's real importer.
    func setPreferredInput(_ input: AVAudioSessionPortDescription) throws { try record("proxyInput:\(input.portType)") }
}
@main enum AdapterRegression {
    static var checks = 0
    static func expect(_ value: @autoclosure () -> Bool, line: UInt = #line) { checks += 1; precondition(value(), "adapter line \(line)") }
    static func main() throws {
        let rtc = RTCAudioSession.value
        let owner = NqrbAudioOwnership(gateway: NqrbRTCSessionGateway())
        let call = try owner.acquire("call", kind: .call) { _ in }
        try owner.activate(call, profile: .call)
        expect(rtc.trace == ["category:playAndRecord:voiceChat:1", "YES"])
        rtc.session.availableInputs = [.init(.builtInMic), .init(.bluetoothHFP), .init(.headsetMic)]
        for (route, expected) in [("speaker", ["output:speaker"]), ("system", ["output:none", "proxyInput:builtInMic"]),
            ("earpiece", ["output:none", "proxyInput:builtInMic"]), ("bluetooth", ["output:none", "proxyInput:bluetoothHFP"]),
            ("wiredheadset", ["output:none", "proxyInput:headsetMic"])] {
            let before = rtc.trace.count
            try owner.setRoute(route, for: call)
            expect(Array(rtc.trace.dropFirst(before)) == expected)
        }
        rtc.session.availableInputs = []
        for route in ["bluetooth", "wiredheadset"] {
            let before = rtc.trace.count
            do { try owner.setRoute(route, for: call); preconditionFailure("unavailable input admitted") } catch {}
            expect(Array(rtc.trace.dropFirst(before)) == ["output:none"])
        }
        let before = rtc.trace.count
        try owner.setRoute("system", for: call)
        expect(Array(rtc.trace.dropFirst(before)) == ["output:none"])
        expect(owner.finish(call, clearCallRoute: true) == .succeeded)
        expect(Array(rtc.trace.suffix(3)) == ["output:none", "direct:nilInput", "NO"])
        expect(rtc.counts == 1 && !rtc.locked)
        let trace = rtc.trace
        owner.finish(call, clearCallRoute: true)
        do { try owner.setRoute("speaker", for: call); preconditionFailure("stale route") } catch {}
        expect(rtc.trace == trace)
        for (profile, category): (NqrbAudioOwnership.Profile, String) in [(.record, "category:playAndRecord:default:3"), (.playback, "category:playback:default:0")] {
            let voice = try owner.acquire("voice", kind: .voice) { _ in }
            let before = rtc.trace.count
            try owner.activate(voice, profile: profile)
            expect(Array(rtc.trace.dropFirst(before)) == [category, "YES"])
            owner.finish(voice)
        }
        expect(rtc.counts == 1 && rtc.trace.filter { $0 == "direct:nilInput" }.count == 1)
        print("PASS verbatim production RTC adapter policy: \(checks) assertions; fake SDK boundary; pinned real importer separately typechecked")
    }
}
// END ADAPTER BOUNDARIES
#endif

#if NQRB_CALL_HARNESS
// BEGIN CALL BOUNDARIES
import Foundation
import CoreFoundation
import Darwin
private enum Clock { static var now: Double = 100 }
private struct ProcessInfo {
    static var processInfo: Self { Self() }
    var systemUptime: Double { Clock.now }
    var environment: [String: String] { Foundation.ProcessInfo.processInfo.environment }
}
private let AVAudioSessionInterruptionTypeKey = "synthetic-interruption"
private final class AVAudioSession: NSObject {
    enum InterruptionType: UInt { case began = 1 }
    enum Port: String { case builtInMic, builtInReceiver, builtInSpeaker, headphones, headsetMic, bluetoothHFP, bluetoothA2DP, bluetoothLE, usbAudio, airPlay }
    enum Category: String { case playAndRecord, playback, record, ambient, soloAmbient, multiRoute }
    enum Mode: String { case `default`, voiceChat, videoChat, measurement, spokenAudio }
    static let interruptionNotification = Notification.Name("synthetic-call-interruption")
    var category = Category.playAndRecord, mode = Mode.voiceChat
    var isInputAvailable = true, inputNumberOfChannels = 1, outputNumberOfChannels = 1
    var sampleRate = 48000.0, outputVolume = 1.0
    var currentRoute: (inputs: [AVAudioSessionPortDescription], outputs: [AVAudioSessionPortDescription]) = ([], [])
}
private final class AVAudioSessionPortDescription { let portType: AVAudioSession.Port; init(_ port: AVAudioSession.Port) { portType = port } }
private struct TestStat { let type: String; let values: [String: NSObject] }
private final class RTCStatisticsReport { let statistics: [String: TestStat] = [:] }
typealias KotlinBoolean = NSNumber
enum NqrbIosNativeOperationStatus { case success, failed, cancelled }
struct NqrbIosNativeOperationResult { let status: NqrbIosNativeOperationStatus; let payloadJson: String? }
private struct CallDeliveryStatusDto: Codable {}
private final class HubConnection { func stop() async {} }
private final class TestLifecycle { func onForeground() {}; func onBackground() {} }
private final class NativeTrack { var isEnabled = true }
private final class NativePeer {
    var onClose: (() -> Void)?
    func close() { onClose?() }
}
private final class NqrbWebRTCPeer: @unchecked Sendable {
    enum Event { case state(String) }
    let generation: Int64
    let stateLock = NSLock()
    var closed = false, remoteDescriptionReady = false
    var pendingCandidates: [Int] = []
    let audioTrack = NativeTrack(), peer = NativePeer()
    let event: (Event) -> Void
    static var onCreate: (() -> Void)?
    static var proofHook: ((NqrbWebRTCPeer) -> Void)?
    var onProof: (() -> Void)?
    var requests = 0, snapshots = 0
    var pending: ((RTCStatisticsReport) -> Void)?
    init?(configuration: NativeIceConfigurationDto, generation: Int64, event: @escaping (Event) -> Void) {
        self.generation = generation; self.event = event; Self.onCreate?()
    }
    func withStateLock<T>(_ work: () -> T) -> T {
        stateLock.lock(); let result = work(); stateLock.unlock()
        Self.proofHook?(self); return result
    }
    func requestAudioDiagnostics(_ completion: @escaping (RTCStatisticsReport) -> Void) { requests += 1; pending = completion }
    func audioDiagnosticSnapshot() -> [String: Any] { snapshots += 1; return [:] }
    func respond() { let callback = pending; pending = nil; callback?(RTCStatisticsReport()) }
    func createOffer() async throws -> String { "{}" }
    func acceptOfferAndCreateAnswer(_ value: String) async throws -> String { "{}" }
    func acceptAnswer(_ value: String) async throws {}
    func addIceCandidate(_ value: CandidateOnlyDto) async throws {}
    // Production diagnostic registration/stop and close methods inserted below.
// END CALL PEER PREFIX
}
// BEGIN CALL HOST PREFIX
private final class CallGateway: NqrbAudioSessionGateway {
    enum Error: Swift.Error { case injected }
    let gate = NSLock()
    var trace: [String] = [], references = 1, locked = false
    var failures = Set<String>()
    var hook: ((String) -> Void)?
    func withConfigurationLock<T>(_ action: () throws -> T) rethrows -> T {
        gate.lock(); locked = true; defer { locked = false; gate.unlock() }; return try action()
    }
    private func operation(_ name: String) throws {
        precondition(locked); trace.append(name); hook?(name)
        if failures.contains(name) { throw Error.injected }
    }
    func configure(_ profile: NqrbAudioOwnership.Profile) throws { try operation("category") }
    func setActive(_ value: Bool) throws {
        try operation(value ? "YES" : "NO"); references += value ? 1 : -1
    }
    func applyRoute(_ value: String) throws { try operation("route:" + value) }
    func clearOutputOverride() throws { try operation("clearOutput") }
    func clearPreferredInput() throws { try operation("clearInput") }
}
private final class CallSink {
    var actions: [(String, String)] = []
    var callback: (() -> Void)?
    func onAudioAction(owner: String, action: String, value: String?) { callback?(); actions.append((owner, action)) }
}
private final class CallingHarness: NSObject {
    private let lock = NSLock()
    private var media: NqrbWebRTCPeer?
    private var audioDiagnosticsAllowed = true
    private var lifecycleController: TestLifecycle?
    private var connections: [Int64: HubConnection] = [:]
    private var invalidatedThroughGeneration: Int64 = -1
    private var newestConnectionGeneration: Int64 = -1
    private var activeConnectionGeneration: Int64 = -1
    private let outgoingStart = NqrbOutgoingStartObligation { _, _ in return {} }
    let audioSession = AVAudioSession()
    let audioOwnership: NqrbAudioOwnership
    let sdk: CallGateway
    let sink = CallSink()
    var failEncode = false, snapshotHook: (() -> Void)?
    init(_ sdk: CallGateway) {
        self.sdk = sdk; audioOwnership = NqrbAudioOwnership(gateway: sdk); super.init()
        sink.callback = { [weak self] in precondition(!sdk.locked); self?.withLock {} }
        NotificationCenter.default.addObserver(self, selector: #selector(audioInterrupted), name: AVAudioSession.interruptionNotification, object: audioSession)
    }
    deinit { NotificationCenter.default.removeObserver(self) }
    func withLock<T>(_ work: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return work() }
    enum Mic { case granted }
    func microphoneStatus() -> Mic { .granted }
    func audioSnapshot() -> AudioSnapshotDto { snapshotHook?(); return AudioSnapshotDto(route: "system", availableRoutes: ["speaker"]) }
    func encode<T: Encodable>(_ value: T) throws -> String {
        if failEncode { throw CallGateway.Error.injected }
        return String(decoding: try JSONEncoder().encode(value), as: UTF8.self)
    }
    func decode<T: Decodable>(_ type: T.Type, _ value: String?) throws -> T { try JSONDecoder().decode(type, from: Data((value ?? "{}").utf8)) }
    func currentSink() -> CallSink? { sink }
    func handle(peerEvent: NqrbWebRTCPeer.Event, generation: Int64) {}
    func timeoutTask(_ once: NativeCompletion, phase: NqrbSafeDiagnostics.Phase = .join) -> Task<Void, Never> {
        Task {
            try? await Task.sleep(for: .seconds(7))
            if !Task.isCancelled { once.fail() }
        }
    }
    func removeConnection(_ connection: HubConnection, generation: Int64) {}
// END CALL HOST PREFIX
}
// BEGIN CALL TESTS
#if DEBUG
private extension NqrbAudioDiagnosticSampler {
    func testTick() { sample(); worker.sync {} }
    func testDrain() { worker.sync {} }
    var testPeer: NqrbWebRTCPeer? { control { peer } }
    var testRows: Int { control { budget.rows } }
    var testStart: Double? { control { budget.start } }
}
private var callChecks = 0
private final class EligibilityLifetime {
    private let lock = NSLock()
    private var valid = true
    func eligible() -> Bool { lock.lock(); defer { lock.unlock() }; return valid }
    func retire() { lock.lock(); valid = false; lock.unlock() }
}
private extension CallingHarness {
    static var checks: Int { get { callChecks } set { callChecks = newValue } }
    static func expect(_ value: @autoclosure () -> Bool, line: UInt = #line) { checks += 1; precondition(value(), "call regression \(line)") }
    static func drain() {
        var done = false; DispatchQueue.main.async { done = true }
        while !done { _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.01)) }
    }
    static func awaitResult(_ work: (@escaping (NqrbIosNativeOperationResult) -> Void) -> Void) -> Bool {
        var result: Bool?; work { result = $0.status == .success }
        let deadline = Date(timeIntervalSinceNow: 5)
        while result == nil { precondition(Date() < deadline); _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.01)) }
        return result!
    }
    static func start(_ host: CallingHarness, _ owner: String) -> Bool { awaitResult { host.startAudio(owner: owner, completion: $0) } }
    static func end(_ host: CallingHarness, _ owner: String) -> Bool { awaitResult { host.endAudio(owner: owner, completion: $0) } }
    static func audioHandoffRegressions() {
        // These are the extracted production registration, main-queue start,
        // AVAudioSession lease and close methods, with only the SDK substituted.
        for barrier in ["before-submission", "main-queue", "activation", "committed"] {
            let sdk = CallGateway(), host = CallingHarness(CallGateway())
            let actual = CallingHarness(sdk)
            _ = host // independent host must never be needed for compensation
            var valid = true, startResult: Bool?, cleanupResult: Bool?
            let retire = {
                valid = false
                actual.endAudioAttempt(owner: "handoff", attemptId: "old") { cleanupResult = $0.status == .success }
            }
            if barrier == "before-submission" { retire(); drain() }
            if barrier == "activation" { sdk.hook = { if $0 == "YES" { retire() } } }
            actual.startAudioAttempt(owner: "handoff", attemptId: "old", eligible: { NSNumber(value: valid) }) { result in
                startResult = result.status == .success
                if barrier == "committed" { retire() } // BEFORE a Kotlin continuation could accept it
            }
            if barrier == "main-queue" {
                // Main remains blocked beyond Kotlin's real seven-second bound.
                Thread.sleep(forTimeInterval: 7.05)
                retire()
                actual.sceneEnteredBackground(); actual.sceneBecameActive()
            }
            drain(); drain()
            expect(startResult == (barrier == "committed"))
            expect(cleanupResult == true)
            expect(actual.activeAudio == nil && actual.pendingAudio == nil)
            if barrier == "main-queue" || barrier == "before-submission" { expect(!sdk.trace.contains("YES")) }
            sdk.hook = nil
            var nextValid = true
            expect(awaitResult { actual.startAudioAttempt(owner: "handoff", attemptId: "new", eligible: { NSNumber(value: nextValid) }, completion: $0) })
            let replacement = actual.activeAudio
            // Delayed registration and old exact-ticket cleanup cannot adopt or
            // release the successor even if an owner string is accidentally reused.
            expect(!awaitResult { actual.startAudioAttempt(owner: "handoff", attemptId: "old", eligible: { NSNumber(value: valid) }, completion: $0) })
            expect(awaitResult { actual.endAudioAttempt(owner: "handoff", attemptId: "old", completion: $0) })
            expect(actual.activeAudio === replacement && actual.audioOwnership.owns(replacement!.lease!))
            nextValid = false
            expect(awaitResult { actual.endAudioAttempt(owner: "handoff", attemptId: "new", completion: $0) })
        }
        print("PASS extra1 exact audio handoff before submission, queued past 7s, activation and committed-before-acceptance; successor fencing")
    }
    static func concurrentPreSubmissionRegressions() {
        for exit in ["home", "logout", "cancel", "timeout"] {
            let sdk = CallGateway(), host = CallingHarness(sdk), eligibility = EligibilityLifetime()
            let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
            let returned = DispatchSemaphore(value: 0)
            var completion: Bool?
            DispatchQueue.global().async {
                // Actual concurrent issuer paused before entering the extracted
                // production host registration, while main performs retirement.
                entered.signal()
                precondition(release.wait(timeout: .now() + 15) == .success)
                host.startAudioAttempt(owner: "concurrent", attemptId: "old", eligible: { NSNumber(value: eligibility.eligible()) }) { result in
                    DispatchQueue.main.async { completion = result.status == .success }
                }
                returned.signal()
            }
            expect(entered.wait(timeout: .now() + 5) == .success)
            expect(host.withLock { host.pendingAudio == nil && host.activeAudio == nil })
            if exit == "timeout" { Thread.sleep(forTimeInterval: 7.05) }
            eligibility.retire() // Kotlin's exact reserved attempt is revoked.
            expect(awaitResult { host.endAudioAttempt(owner: "concurrent", attemptId: "old", completion: $0) })
            if exit == "home" || exit == "logout" { host.sceneEnteredBackground() }
            release.signal()
            expect(returned.wait(timeout: .now() + 5) == .success)
            drain()
            expect(completion == false && !sdk.trace.contains("YES"))
            host.sceneBecameActive()
            expect(awaitResult { host.startAudioAttempt(owner: "concurrent", attemptId: "next", eligible: { NSNumber(value: true) }, completion: $0) })
            let successor = host.activeAudio
            expect(awaitResult { host.endAudioAttempt(owner: "concurrent", attemptId: "old", completion: $0) })
            expect(host.activeAudio === successor && host.audioOwnership.owns(successor!.lease!))
            expect(awaitResult { host.endAudioAttempt(owner: "concurrent", attemptId: "next", completion: $0) })
        }
        print("PASS extra2 concurrent pre-host submission: Home/logout/cancel/timeout and exact successor")
    }
    static func retiredEligibilityLifetimeRegressions() {
        for debt in [false, true] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            var lifetime: EligibilityLifetime? = EligibilityLifetime()
            weak var observed = lifetime
            expect(awaitResult { completion in
                host.startAudioAttempt(owner: "lifetime", attemptId: "old",
                    eligible: { [captured = lifetime!] in NSNumber(value: captured.eligible()) }, completion: completion)
            })
            lifetime = nil
            expect(observed != nil) // Admission really owns the capture.
            let admission = host.activeAudio!
            if debt { sdk.failures = ["clearInput"] }
            var cleanup: Bool?
            host.endAudioAttempt(owner: "lifetime", attemptId: "old") { cleanup = $0.status == .success }
            // Synchronous terminal fencing releases the cross-language capture
            // even before main executes the possibly failing hardware cleanup.
            expect(observed == nil && host.withLock { admission.terminal && admission.startEligible == nil })
            drain()
            expect(cleanup == !debt)
            expect(host.withLock { host.terminalAudio === admission && admission.startEligible == nil })
            expect(host.withLock { debt ? host.unresolvedCleanupAudio === admission : host.unresolvedCleanupAudio == nil })
            let trace = sdk.trace
            var late: Bool?
            host.executeAudioStart(admission, once: NativeCompletion { late = $0.status == .success })
            expect(late == false && sdk.trace == trace && host.activeAudio == nil)
            sdk.failures = []
            expect(awaitResult { host.endAudioAttempt(owner: "lifetime", attemptId: "old", completion: $0) })
            expect(host.withLock { host.unresolvedCleanupAudio == nil && admission.startEligible == nil })
            expect(awaitResult { host.startAudioAttempt(owner: "lifetime", attemptId: "next", eligible: { NSNumber(value: true) }, completion: $0) })
            let successor = host.activeAudio
            host.executeAudioStart(admission, once: NativeCompletion { expect($0.status != .success) })
            expect(awaitResult { host.endAudioAttempt(owner: "lifetime", attemptId: "old", completion: $0) })
            expect(host.activeAudio === successor && host.audioOwnership.owns(successor!.lease!))
            expect(awaitResult { host.endAudioAttempt(owner: "lifetime", attemptId: "next", completion: $0) })
        }
        print("PASS extra2 eligibility capture released for settled and unresolved terminal slots; late callback fencing")
    }
    static func interrupt(_ host: CallingHarness) { NotificationCenter.default.post(name: AVAudioSession.interruptionNotification, object: host.audioSession, userInfo: [AVAudioSessionInterruptionTypeKey: UInt(1)]) }
    static func blockedSDKCloseRetainsReceipt() {
        let host = CallingHarness(CallGateway())
        let configuration = "{\"servers\":[],\"relayOnly\":false}"
        expect(start(host, "blocked-close"))
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 801))
        let old = host.withLock { host.media! }
        let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0)
        let observations = NSLock()
        var issues = 0, completions = 0, successes = 0
        old.peer.onClose = {
            observations.lock(); issues += 1; observations.unlock()
            entered.signal(); precondition(release.wait(timeout: .now() + 15) == .success)
        }
        let complete: (NqrbIosNativeOperationResult) -> Void = { result in
            observations.lock(); completions += 1
            if result.status == .success { successes += 1 }
            observations.unlock()
        }
        host.mediaOperation(operation: "close", payloadJson: nil, mediaGeneration: 801, completion: complete)
        expect(entered.wait(timeout: .now() + 5) == .success)
        // Past the production seven-second operation timeout. The actual
        // extracted host close and peer close remain blocked at the SDK boundary.
        let deadline = Date(timeIntervalSinceNow: 7.2)
        while Date() < deadline { _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.01)) }
        observations.lock(); let pending = completions == 0 && issues == 1; observations.unlock()
        expect(pending)
        host.mediaOperation(operation: "close", payloadJson: nil, mediaGeneration: 801, completion: complete)
        expect(!host.createMediaPeer(configurationJson: configuration, mediaGeneration: 802))
        expect(host.withLock { host.retiringMedia?.generation == 801 && host.media == nil })
        release.signal()
        let finish = Date(timeIntervalSinceNow: 5)
        while true {
            observations.lock(); let done = completions == 2; observations.unlock()
            if done { break }
            precondition(Date() < finish)
            _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.01))
        }
        expect(issues == 1 && successes == 2)
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 802))
        let successor = host.withLock { host.media! }
        expect(awaitResult { host.mediaOperation(operation: "close", payloadJson: nil, mediaGeneration: 801, completion: $0) })
        expect(host.withLock { host.media === successor } && !successor.closed)
        expect(end(host, "blocked-close"))
        print("PASS actual SDK close beyond seven seconds: one issue, joined receipts, successor fenced until SDK return")
    }
    static func backgroundLeaseRegressions() {
        let configuration = "{\"servers\":[],\"relayOnly\":false}"
        func prepared() -> CallingHarness {
            let host = CallingHarness(CallGateway())
            expect(start(host, "active"))
            expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 41))
            host.withLock {
                host.media!.remoteDescriptionReady = true
                host.connections[7] = HubConnection(); host.activeConnectionGeneration = 7
            }
            host.markAudioActive(owner: "active")
            drain()
            return host
        }
        func proof(_ host: CallingHarness, owner: String = "active", media: Int64 = 41, socket: Int64 = 7) -> Bool {
            awaitResult { host.proveBackgroundAudio(owner: owner, callId: "exact-call", mediaGeneration: media,
                connectionGeneration: socket, completion: $0) }
        }
        let host = prepared()
        for returnHome in [false, true] {
            let routed = prepared()
            let trace = routed.sdk.trace
            var result: Bool?
            routed.requestAudioRoute(owner: "active", route: "speaker") { result = $0.status == .success }
            routed.sceneEnteredBackground()
            if returnHome { routed.sceneBecameActive() }
            drain()
            expect(result == false)
            expect(routed.sdk.trace == trace) // stale queued request never mutates hardware
            expect(end(routed, "active"))
        }
        let lease = host.withLock { host.activeAudio!.lease! }, peer = host.withLock { host.media! }
        let activationTrace = host.sdk.trace
        for _ in 0..<3 {
            host.sceneEnteredBackground()
            expect(proof(host))
            expect(host.withLock { host.activeAudio!.lease === lease && host.media === peer && host.diagnosticMediaRevoked })
            expect(host.sdk.trace == activationTrace) // no activation or route change
            expect(host.nativeInvocationAllowed("CallIceCandidate",
                "{\"callId\":\"exact-call\",\"generation\":41,\"candidate\":\"synthetic\",\"sdpMLineIndex\":0}", 7))
            expect(!host.nativeInvocationAllowed("JoinCall", "{}", 7))
            expect(!host.nativeInvocationAllowed("AnswerIncomingCall", "{}", 7))
            expect(!host.nativeInvocationAllowed("CallMuteState", "{\"callId\":\"other\",\"generation\":41,\"muted\":false}", 7))
            expect(!host.createMediaPeer(configurationJson: configuration, mediaGeneration: 42))
            host.sceneBecameActive()
        }
        expect(end(host, "active")); expect(host.sdk.trace.filter { $0 == "YES" }.count == 1)
        expect(host.sdk.trace.filter { $0 == "NO" }.count == 1)
        for failure in ["owner", "media", "socket", "unmarked", "interrupted", "pending", "configuring", "debt", "terminal", "closed-peer", "unready-peer", "replaced-peer", "lease"] {
            let host = prepared()
            host.withLock {
                let admission = host.activeAudio!
                switch failure {
                case "unmarked": admission.markedActive = false
                case "interrupted": admission.interrupted = true
                case "pending": host.pendingAudio = AudioAdmission("pending", 999, 0)
                case "configuring": host.configuringAudio = admission
                case "debt": admission.cleanupUnknown = true
                case "terminal": admission.terminal = true
                case "closed-peer": host.media!.closed = true
                case "unready-peer": host.media!.remoteDescriptionReady = false
                case "replaced-peer": admission.callPeer = nil
                default: break
                }
            }
            if failure == "lease" { host.audioOwnership.finish(host.withLock { host.activeAudio!.lease! }) }
            host.sceneEnteredBackground()
            expect(!proof(host, owner: failure == "owner" ? "wrong" : "active",
                media: failure == "media" ? 42 : 41, socket: failure == "socket" ? 8 : 7))
            host.sceneBecameActive(); _ = end(host, "active")
        }
        for accountRace in [false, true] {
            let racing = prepared()
            racing.sceneEnteredBackground()
            var result: Bool?
            let queued = DispatchSemaphore(value: 0)
            DispatchQueue.global().async {
                racing.proveBackgroundAudio(owner: "active", callId: "exact-call", mediaGeneration: 41, connectionGeneration: 7) {
                    result = $0.status == .success
                }
                queued.signal()
            }
            expect(queued.wait(timeout: .now() + 5) == .success)
            if accountRace { racing.revokeBackgroundAudio(owner: "active", mediaGeneration: 41, connectionGeneration: 7) }
            else { racing.sceneBecameActive() }
            drain(); expect(result == false); expect(end(racing, "active"))
        }
        print("PASS actual native background lease proof, exact invocation fences, stale scene denial and activation balance")
    }
    static func extraCleanupRegressions() throws {
        // Independent witness 1: a newer empty retirement cannot hide older
        // hardware debt. Keep the external SDK reference throughout recovery.
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "A"))
            let real = host.withLock { host.activeAudio! }, lease = host.withLock { host.activeAudio!.lease! }
            var cancelled: [Bool] = []
            host.startAudio(owner: "B") { cancelled.append($0.status == .success) }
            host.endAudio(owner: "B") { cancelled.append($0.status == .success) }
            drain(); expect(cancelled == [false, true])
            expect(host.withLock { host.terminalAudio?.owner == "B" && host.activeAudio === real })
            sdk.failures = ["clearInput"]
            expect(!end(host, "A"))
            expect(host.withLock { host.unresolvedCleanupAudio === real && real.lease === lease })
            expect(sdk.references == 1 && sdk.trace.filter { $0 == "NO" }.count == 1)
            let before = sdk.trace.count
            sdk.failures = []
            expect(end(host, "A"))
            expect(Array(sdk.trace.dropFirst(before)) == ["clearInput"])
            expect(host.withLock { host.unresolvedCleanupAudio == nil })
            expect(start(host, "C"))
            let current = sdk.trace
            expect(end(host, "A") && sdk.trace == current && sdk.references == 2)
            expect(end(host, "C") && sdk.references == 1)
        }
        // Independent witness 2: same-string empty tickets must not manufacture
        // success or replace the exact resource. Poison never replays NO.
        for ambiguous in [false, true] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "same"))
            let real = host.withLock { host.activeAudio! }, lease = host.withLock { host.activeAudio!.lease! }
            sdk.failures = ambiguous ? ["NO"] : ["clearInput"]
            expect(!end(host, "same")); sdk.failures = []
            var results: [Bool] = []
            host.startAudio(owner: "same") { results.append($0.status == .success) }
            let empty = host.withLock { host.pendingAudio! }
            host.endAudio(owner: "same") { results.append($0.status == .success) }
            drain()
            expect(results == [false, false] && host.audioOwnership.resultForRetiredOwner("call:same") == .unknown)
            expect(host.withLock { host.unresolvedCleanupAudio === real && real.lease === lease && empty.lease == nil && !empty.cleanupUnknown })
            let before = sdk.trace.count
            expect(end(host, "same") == !ambiguous)
            expect(Array(sdk.trace.dropFirst(before)) == (ambiguous ? [] : ["clearInput"]))
            expect(sdk.trace.filter { $0 == "NO" }.count == 1)
            if ambiguous {
                for _ in 0..<3 { expect(!end(host, "same") && !start(host, "C")) }
                expect(host.withLock { host.unresolvedCleanupAudio === real })
                expect(sdk.trace.filter { $0 == "NO" }.count == 1)
            } else { expect(start(host, "C")); expect(end(host, "C") && sdk.references == 1) }
        }
        // Real setup/encode/terminal/interrupted rollback. An SDK-thread End is
        // submitted during cleanup, and the debt must already be pinned when
        // the initial completion runs. No sleep establishes the ordering.
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            sdk.failures = ["category", "clearInput", "NO"]
            var ended: Bool?
            sdk.hook = { name in if name == "category" { host.endAudio(owner: "setup") { ended = $0.status == .success } } }
            expect(!start(host, "setup")); drain()
            expect(ended == true && host.withLock { host.unresolvedCleanupAudio == nil })
            expect(sdk.trace == ["category"] && sdk.references == 1)
        }
        for phase in ["encode", "terminal", "interrupted"] {
            for ambiguous in [false, true] {
                let sdk = CallGateway(), host = CallingHarness(sdk)
                sdk.failures = ambiguous ? ["NO"] : ["clearInput"]
                host.failEncode = phase == "encode"
                let entered = DispatchSemaphore(value: 0), submitted = DispatchSemaphore(value: 0)
                var endResult: Bool?, startResult: Bool?
                DispatchQueue.global().async {
                    precondition(entered.wait(timeout: .now() + 5) == .success)
                    host.endAudio(owner: "rollback") { endResult = $0.status == .success }
                    submitted.signal()
                }
                sdk.hook = { name in
                    if name == "YES" && phase == "terminal" { host.endAudio(owner: "rollback") { expect($0.status != .success) } }
                    if name == "YES" && phase == "interrupted" { interrupt(host) }
                    if name == "clearInput" {
                        sdk.hook = nil
                        entered.signal(); expect(submitted.wait(timeout: .now() + 5) == .success)
                    }
                }
                host.startAudio(owner: "rollback") { value in
                    expect(!sdk.locked && value.status != .success)
                    expect(host.withLock { host.unresolvedCleanupAudio?.owner == "rollback" && host.unresolvedCleanupAudio?.lease != nil })
                    startResult = false
                }
                let deadline = Date(timeIntervalSinceNow: 5)
                while endResult == nil { precondition(Date() < deadline); drain() }
                expect(startResult == false && endResult == false)
                sdk.hook = nil; sdk.failures = []; host.failEncode = false
                let before = sdk.trace.count
                expect(end(host, "rollback") == !ambiguous)
                expect(Array(sdk.trace.dropFirst(before)) == (ambiguous ? [] : ["clearInput"]))
                expect(sdk.trace.filter { $0 == "NO" }.count == 1)
                if !ambiguous { expect(start(host, "C")); expect(end(host, "C") && sdk.references == 1) }
            }
        }
        // Preemption callback observes real finish, including the lease provided
        // directly by the coordinator rather than a published admission lookup.
        for unpublishedLease in [false, true] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "A"))
            let real = host.withLock { host.activeAudio! }, lease = host.withLock { host.activeAudio!.lease! }
            if unpublishedLease { host.withLock { real.lease = nil } }
            sdk.failures = ["NO"]
            host.startAudio(owner: "B") { result in
                expect(result.status != .success && !sdk.locked)
                expect(host.withLock { host.unresolvedCleanupAudio === real && real.lease === lease })
            }
            drain()
            expect(sdk.trace.filter { $0 == "NO" }.count == 1)
            expect(!sdk.trace.contains("clearInput") && !sdk.trace.contains("clearOutput"))
            sdk.failures = []
            expect(!end(host, "A") && !start(host, "C"))
            expect(sdk.trace.filter { $0 == "NO" }.count == 1)
        }
        // Natural acquire-stack preemption BEFORE A's acquire returns: the old
        // voice cleanup reenters End(A)/acquire(B). A has not published its lease;
        // only the coordinator callback can supply that exact retired resource.
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            var replacement: NqrbAudioOwnership.Lease?
            let voice = try host.audioOwnership.acquire("voice", kind: .voice) { retired in
                expect(!sdk.locked)
                host.audioOwnership.finish(retired)
                host.endAudio(owner: "A") { expect($0.status == .success) }
                replacement = try! host.audioOwnership.acquire("external-B", kind: .call) { _ in }
                try! host.audioOwnership.activate(replacement!, profile: .call)
            }
            try host.audioOwnership.activate(voice, profile: .record)
            expect(!start(host, "A")); drain()
            expect(host.withLock { host.activeAudio == nil && host.terminalAudio?.lease != nil && host.unresolvedCleanupAudio == nil })
            expect(host.audioOwnership.owns(replacement!))
            expect(sdk.references == 2 && sdk.trace.filter { $0 == "NO" }.count == 1)
            expect(!sdk.trace.contains("clearInput") && !sdk.trace.contains("clearOutput"))
            let trace = sdk.trace
            expect(end(host, "A") && sdk.trace == trace && sdk.references == 2)
            expect(host.audioOwnership.finish(replacement!, clearCallRoute: true) == .succeeded && sdk.references == 1)
        }
        print("PASS extra1 F2 real-debt retention, converse/same-string, rollback and preemption schedules")
    }

    static func extraDiagnosticRegressions(_ sampler: NqrbAudioDiagnosticSampler) {
        let configuration = "{\"servers\":[],\"relayOnly\":false}"
        func numericRow(_ peer: NqrbWebRTCPeer) {
            let before = sampler.testRows
            Clock.now += 1; sampler.testTick(); peer.respond(); sampler.testDrain()
            expect(sampler.testRows == before + 1 && sampler.testPeer === peer)
        }
        // Independent witness 3, both publication orderings. A queued B has no
        // hardware admission and cannot claim the constructor's committed A.
        for publishBeforeB in [true, false] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "A"))
            let a = host.withLock { host.activeAudio! }
            var bStarted: Bool?
            host.startAudio(owner: "B") { bStarted = $0.status == .success }
            if publishBeforeB {
                expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 918))
                let peer = host.withLock { host.media! }
                expect(host.withLock { host.mediaAudio === a } && sampler.testPeer === peer)
                numericRow(peer)
                let requests = peer.requests
                Clock.now += 1; sampler.testTick()
                expect(peer.requests == requests + 1 && peer.pending != nil)
                // An actual in-flight A completion after retirement cannot
                // admit a fresh row (not a tick suppressed by the rate gate).
                drain(); let before = sampler.testRows; peer.respond(); sampler.testDrain()
                expect(sampler.testRows == before && sampler.testPeer == nil)
            } else {
                let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0), done = DispatchSemaphore(value: 0)
                NqrbWebRTCPeer.onCreate = { entered.signal(); precondition(release.wait(timeout: .now() + 5) == .success) }
                DispatchQueue.global().async {
                    precondition(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 918)); done.signal()
                }
                expect(entered.wait(timeout: .now() + 5) == .success)
                NqrbWebRTCPeer.onCreate = nil
                drain(); expect(bStarted == true)
                release.signal(); expect(done.wait(timeout: .now() + 5) == .success)
                expect(host.withLock { host.mediaAudio == nil } && sampler.testPeer == nil)
            }
            expect(bStarted == true && host.withLock { host.activeAudio?.owner == "B" })
            expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 919))
            numericRow(host.withLock { host.media! })
            expect(end(host, "B"))
        }
        do {
            let host = CallingHarness(CallGateway())
            host.startAudio(owner: "pending-only") { expect($0.status == .success) }
            expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 917))
            expect(host.withLock { host.mediaAudio == nil })
            drain(); expect(sampler.testPeer == nil && host.withLock { host.mediaAudio == nil })
            expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 919))
            numericRow(host.withLock { host.media! }); expect(end(host, "pending-only"))
        }
        // Independent witness 4, background and disconnect. Old creation spans
        // revocation and genuine B registration on distinct threads. It may
        // replace transport but cannot change B's global eligibility epoch/gate.
        for disconnect in [false, true] {
            let host = CallingHarness(CallGateway())
            expect(start(host, "A"))
            let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0), done = DispatchSemaphore(value: 0)
            NqrbWebRTCPeer.onCreate = { entered.signal(); precondition(release.wait(timeout: .now() + 5) == .success) }
            DispatchQueue.global().async {
                precondition(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 919)); done.signal()
            }
            expect(entered.wait(timeout: .now() + 5) == .success)
            NqrbWebRTCPeer.onCreate = nil
            if disconnect { expect(awaitResult { host.disconnect(connectionGeneration: 99, completion: $0) }) }
            else { host.sceneEnteredBackground() }
            host.sceneBecameActive()
            expect(start(host, "A")) // duplicate old admission cannot reopen.
            expect(host.withLock { host.diagnosticMediaRevoked } && sampler.testPeer == nil)
            expect(end(host, "A") && start(host, "B"))
            let epoch = host.withLock { host.diagnosticRevocation }
            expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 920))
            numericRow(host.withLock { host.media! })
            release.signal(); expect(done.wait(timeout: .now() + 5) == .success)
            expect(host.withLock { host.media?.generation == 919 && host.mediaAudio == nil &&
                !host.diagnosticMediaRevoked && host.diagnosticRevocation == epoch && host.activeAudio?.owner == "B" })
            expect(sampler.testPeer == nil)
            expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 921))
            numericRow(host.withLock { host.media! })
            expect(end(host, "B"))
        }
        print("PASS extra1 F4 committed-entry proof, pending-only denial, background/disconnect stale construction; actual numeric rows")
    }
    static func main() throws {
        backgroundLeaseRegressions()
        audioHandoffRegressions()
        concurrentPreSubmissionRegressions()
        retiredEligibilityLifetimeRegressions()
        if CommandLine.arguments.contains("--diagnostic-gate") {
            expect((NqrbAudioDiagnostics.sampler != nil) == (Foundation.ProcessInfo.processInfo.environment["NQRB_AUDIO_DIAGNOSTICS"] == "1"))
            print("PASS actual diagnostics DEBUG opt-in/default-off gate")
            return
        }
        let sampler = NqrbAudioDiagnostics.sampler!
        blockedSDKCloseRetainsReceipt()
        try extraCleanupRegressions()
        for pendingEnd in [false, true] {
            let sdk = CallGateway(), host = CallingHarness(CallGateway())
            let actual = CallingHarness(sdk)
            var results: [Bool] = []
            actual.startAudio(owner: "A") { expect(!sdk.locked); results.append($0.status == .success) }
            actual.requestAudioRoute(owner: "A", route: "speaker") { results.append($0.status == .success) }
            if pendingEnd { actual.endAudio(owner: "A") { results.append($0.status == .success) } }
            drain()
            expect(results == (pendingEnd ? [false, false, true] : [true, true]))
            expect(sdk.references == (pendingEnd ? 1 : 2))
            if pendingEnd { expect(sdk.trace.isEmpty) } else { expect(end(actual, "A")) }
            expect(end(host, "absent"))
        }
        // Real main executes blocked YES while a worker submits exact End.
        for operation in ["category", "YES"] {
            let sdk = CallGateway(), host = CallingHarness(CallGateway())
            let actual = CallingHarness(sdk)
            let entered = DispatchSemaphore(value: 0), submitted = DispatchSemaphore(value: 0)
            var results: [Bool] = []
            sdk.hook = { name in if name == operation { entered.signal(); expect(submitted.wait(timeout: .now() + 5) == .success) } }
            DispatchQueue.global().async {
                precondition(entered.wait(timeout: .now() + 5) == .success)
                actual.endAudio(owner: "A") { results.append($0.status == .success) }
                submitted.signal()
            }
            actual.startAudio(owner: "A") { expect(!sdk.locked); results.append($0.status == .success) }
            let deadline = Date(timeIntervalSinceNow: 5)
            while results.count < 2 { precondition(Date() < deadline); drain() }
            expect(results == [false, true] && sdk.references == 1)
            expect(sdk.trace.filter { $0 == "YES" }.count == 1 && sdk.trace.filter { $0 == "NO" }.count == 1)
            expect(end(host, "absent"))
        }
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            var results: [Bool] = []
            host.startAudio(owner: "same") { results.append($0.status == .success) }
            host.startAudio(owner: "same") { results.append($0.status == .success) }
            drain(); expect(results == [true, true] && sdk.trace.filter { $0 == "YES" }.count == 1)
            host.requestAudioRoute(owner: "same", route: "speaker") { results.append($0.status == .success) }
            host.endAudio(owner: "same") { results.append($0.status == .success) }
            host.endAudio(owner: "same") { results.append($0.status == .success) }
            host.startAudio(owner: "same") { results.append($0.status == .success) }
            drain(); expect(Array(results.suffix(4)) == [false, true, true, true])
            expect(sdk.references == 2 && sdk.trace.filter { $0 == "NO" }.count == 1)
            host.failEncode = true
            expect(!start(host, "same") && sdk.references == 2)
            host.failEncode = false; expect(end(host, "same") && sdk.references == 1)
        }
        // Deterministic cross-thread submission before main drain, no sleeps.
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            host.snapshotHook = {
                host.snapshotHook = nil
                host.endAudio(owner: "A") { expect($0.status == .success) }
                host.startAudio(owner: "B") { expect($0.status == .success) }
            }
            expect(!start(host, "A")); drain(); expect(sdk.references == 2)
            expect(host.withLock { host.activeAudio?.owner == "B" })
            expect(end(host, "A") && sdk.references == 2)
            expect(end(host, "B") && sdk.references == 1)
        }
        for endFirst in [false, true] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            let first = DispatchSemaphore(value: 0), second = DispatchSemaphore(value: 0)
            var results: [Bool] = []
            DispatchQueue.global().async {
                host.startAudio(owner: "A") { results.append($0.status == .success) }; first.signal()
            }
            expect(first.wait(timeout: .now() + 5) == .success)
            DispatchQueue.global().async {
                if endFirst { host.endAudio(owner: "A") { results.append($0.status == .success) } }
                else { host.requestAudioRoute(owner: "A", route: "speaker") { results.append($0.status == .success) } }
                second.signal()
            }
            expect(second.wait(timeout: .now() + 5) == .success)
            drain(); expect(results == (endFirst ? [false, true] : [true, true]))
            expect(end(host, "A") && sdk.references == 1)
        }
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            var results: [Bool] = []
            host.startAudio(owner: "same") { results.append($0.status == .success) }
            host.requestAudioRoute(owner: "same", route: "speaker") { results.append($0.status == .success) }
            host.endAudio(owner: "same") { results.append($0.status == .success) }
            host.startAudio(owner: "same") { results.append($0.status == .success) }
            drain(); expect(results == [false, false, true, true])
            expect(sdk.trace.filter { $0 == "YES" }.count == 1 && sdk.references == 2)
            expect(end(host, "same") && sdk.references == 1)
        }
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "same"))
            host.snapshotHook = {
                host.snapshotHook = nil
                host.endAudio(owner: "same") { expect($0.status == .success) }
                host.startAudio(owner: "same") { expect($0.status == .success) }
            }
            expect(!awaitResult { host.requestAudioRoute(owner: "same", route: "speaker", completion: $0) })
            drain(); expect(sdk.references == 2)
            expect(end(host, "same") && sdk.references == 1)
        }
        // Interruption observer runs at actual configure/YES, failed YES and active.
        for phase in ["category", "YES", "failedYES", "active"] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            if phase == "failedYES" { sdk.failures = ["YES"] }
            if phase != "active" {
                sdk.hook = { name in if name == (phase == "category" ? "category" : "YES") { interrupt(host); interrupt(host) } }
                expect(!start(host, "A")); drain()
                expect(host.sink.actions.filter { $0.1 == "end" }.isEmpty)
                expect(sdk.references == 1 && sdk.trace.filter { $0 == "NO" }.count == (phase == "failedYES" ? 0 : 1))
            } else {
                expect(start(host, "A")); interrupt(host); interrupt(host); drain()
                expect(host.sink.actions.filter { $0.0 == "A" && $0.1 == "end" }.count == 1)
                expect(end(host, "A"))
            }
        }
        do {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "A"))
            host.startAudio(owner: "B") { expect($0.status == .success) }
            interrupt(host); interrupt(host) // queued B does not steal hardware A.
            drain(); expect(host.sink.actions.filter { $0.1 == "end" }.isEmpty)
            expect(end(host, "B"))
        }
        for failures: Set<String> in [["clearOutput"], ["clearInput"], ["clearOutput", "clearInput"], ["NO", "clearOutput"]] {
            let sdk = CallGateway(), host = CallingHarness(sdk)
            expect(start(host, "A")); sdk.failures = failures
            expect(!end(host, "A")); expect(!start(host, "B"))
            sdk.failures = []
            expect(end(host, "A") == !failures.contains("NO"))
            expect(sdk.trace.filter { $0 == "NO" }.count == 1)
            if !failures.contains("NO") { expect(start(host, "B")); expect(end(host, "A")); expect(sdk.references == 2); expect(end(host, "B")) }
            else { expect(!start(host, "B")) }
        }
        // Test actual peer publication, immutable sampler, late peers, per-lease
        // retirement and global stale closes. All generations are synthetic.
        let sdk = CallGateway(), host = CallingHarness(sdk)
        let configuration = "{\"servers\":[],\"relayOnly\":false}"
        expect(start(host, "A"))
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 1))
        let a = host.withLock { host.media! }
        expect(sampler.testPeer === a)
        sampler.testTick(); let aRequests = a.requests
        expect(aRequests == 1)
        expect(start(host, "B")) // exact A retired; B has no peer yet.
        a.respond(); sampler.testDrain()
        expect(sampler.testRows == 0)
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 2))
        let b = host.withLock { host.media! }
        expect(sampler.testPeer === b)
        let processStart = sampler.testStart
        expect(end(host, "A")); expect(sampler.testPeer === b) // stale nonnil A
        expect(awaitResult { host.mediaOperation(operation: "close", payloadJson: nil, mediaGeneration: 1, completion: $0) })
        expect(sampler.testPeer === b) // stale close AFTER B registered, rearmed.
        Clock.now += 1; sampler.testTick(); b.respond(); sampler.testDrain()
        expect(sampler.testRows == 1 && sampler.testStart == processStart)
        expect(end(host, "B")); expect(sampler.testPeer == nil)
        expect(start(host, "B"))
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 3))
        let c = host.withLock { host.media! }
        expect(sampler.testPeer === c)
        // B activation enters while stale retirement waits: registration holds
        // the production registration gate across the real sampler.activate.
        let entered = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0), stopped = DispatchSemaphore(value: 0)
        let oldAdmission = host.withLock { host.terminalAudio! }
        host.withLock { host.activeAudio!.peer = c }
        // True global close blocks only at the SDK boundary, outside host gates.
        c.peer.onClose = { entered.signal(); precondition(release.wait(timeout: .now() + 5) == .success) }
        host.mediaOperation(operation: "close", payloadJson: nil, mediaGeneration: 3) { expect($0.status == .success); stopped.signal() }
        expect(entered.wait(timeout: .now() + 5) == .success)
        expect(!host.createMediaPeer(configurationJson: configuration, mediaGeneration: 4))
        expect(sampler.testPeer == nil)
        host.retireAudio(oldAdmission) // nil/old binding cannot invalidate D entry.
        release.signal()
        while stopped.wait(timeout: .now()) != .success { _ = RunLoop.main.run(mode: .default, before: Date(timeIntervalSinceNow: 0.01)) }
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 4))
        let d = host.withLock { host.media! }
        expect(sampler.testPeer === d && sampler.testStart == processStart)
        Clock.now += 1; sampler.testTick(); d.respond(); sampler.testDrain(); expect(sampler.testRows == 2)
        // A partially built peer cannot be restamped as successor's diagnostics.
        NqrbWebRTCPeer.onCreate = { host.endAudio(owner: "B") { _ in }; drain() }
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 5))
        NqrbWebRTCPeer.onCreate = nil
        expect(sampler.testPeer == nil)
        expect(start(host, "last")); expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 6))
        // Existing lifecycle fence plus revocation must suppress exit rearm.
        host.sceneEnteredBackground()
        expect(sampler.testPeer == nil)
        host.diagnosticTransition { NqrbAudioDiagnostics.fence {} }; expect(sampler.testPeer == nil)
        host.sceneBecameActive(); expect(sampler.testPeer == nil)
        expect(end(host, "last"))
        expect(start(host, "after-background"))
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 7))
        expect(sampler.testPeer != nil)
        expect(awaitResult { host.disconnect(connectionGeneration: 99, completion: $0) })
        expect(sampler.testPeer == nil)
        expect(host.createMediaPeer(configurationJson: configuration, mediaGeneration: 8))
        expect(sampler.testPeer == nil) // same revoked audio cannot rearm.
        expect(end(host, "after-background"))
        // Exact registration gate, both empty-slot/entering-B orderings. This
        // fixture pauses only the OS/SDK boundary, never production state logic.
        for retirementFirst in [true, false] {
            let boundary = CallGateway(), coordinated = CallingHarness(boundary)
            expect(start(coordinated, "old"))
            expect(coordinated.createMediaPeer(configurationJson: configuration, mediaGeneration: 100))
            let old = coordinated.withLock { coordinated.activeAudio! }
            expect(start(coordinated, "next"))
            expect(sampler.testPeer == nil)
            let proofEntered = DispatchSemaphore(value: 0), proofRelease = DispatchSemaphore(value: 0)
            let registrationDone = DispatchSemaphore(value: 0), retirementSubmitted = DispatchSemaphore(value: 0), retirementDone = DispatchSemaphore(value: 0)
            if retirementFirst { coordinated.retireAudio(old) }
            NqrbWebRTCPeer.proofHook = { peer in
                if peer.generation == 101 {
                    proofEntered.signal(); precondition(proofRelease.wait(timeout: .now() + 5) == .success)
                }
            }
            DispatchQueue.global().async {
                precondition(coordinated.createMediaPeer(configurationJson: configuration, mediaGeneration: 101))
                registrationDone.signal()
            }
            expect(proofEntered.wait(timeout: .now() + 5) == .success)
            if !retirementFirst {
                DispatchQueue.global().async {
                    retirementSubmitted.signal(); coordinated.retireAudio(old); retirementDone.signal()
                }
                expect(retirementSubmitted.wait(timeout: .now() + 5) == .success)
                expect(retirementDone.wait(timeout: .now()) == .timedOut)
            }
            proofRelease.signal()
            expect(registrationDone.wait(timeout: .now() + 5) == .success)
            if !retirementFirst { expect(retirementDone.wait(timeout: .now() + 5) == .success) }
            NqrbWebRTCPeer.proofHook = nil
            let next = coordinated.withLock { coordinated.media! }
            expect(sampler.testPeer === next && sampler.testStart == processStart)
            Clock.now += 1; sampler.testTick(); next.respond(); sampler.testDrain()
            expect(sampler.testPeer === next)
            expect(end(coordinated, "next"))
        }
        extraDiagnosticRegressions(sampler)
        var budget = NqrbAudioDiagnosticBudget(); budget.activate(now: 100)
        for _ in 0..<60 { expect(budget.takeRow(now: 100)) }
        expect(!budget.takeRow(now: 100) && !budget.isOpen(now: 160))
        expect(NqrbAudioDiagnosticFields.stats([:]).values.allSatisfy { $0 is NSNull })
        expect(!NqrbAudioDiagnosticFields.line(["privateSecret": "hidden"])!.contains("hidden"))
        print("PASS actual calling/observer/peer lifecycle + immutable diagnostics: \(checks) assertions; SDK boundaries only")
    }
}
@main private enum CallRegression { static func main() throws { try CallingHarness.main() } }
#else
@main private enum CallReleaseRegression {
    static func main() {
        var ran = false
        NqrbAudioDiagnostics.fence { ran = true }
        precondition(ran)
        print("PASS actual diagnostics Release fence: no sampler/output")
    }
}
#endif
// END CALL TESTS
#endif
