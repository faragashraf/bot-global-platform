import Foundation
#if canImport(SignalRClient)
import SignalRClient
#endif

/// Main-confined logical ownership; the SDK gateway serializes only session setters.
/// A lease owns app activation attempts, never the SDK's independent activations.
final class NqrbAudioOwnership {
    #if os(iOS) && canImport(WebRTC)
    static let shared = NqrbAudioOwnership(gateway: NqrbRTCSessionGateway())
    #endif
    enum Kind { case call, voice }
    enum Profile { case call, record, playback }
    enum Cleanup { case succeeded, unknown }
    enum Failure: Error { case denied, stale, unknown }
    final class Lease {
        let owner: String
        let kind: Kind
        let incarnation: UInt64
        fileprivate var systemOwned = false
        fileprivate var systemSession: AnyObject?
        fileprivate var systemConfigured = false
        fileprivate enum Activation { case none, held, consumed, unknown }
        fileprivate var activation = Activation.none
        fileprivate var cleanup: ((Lease) -> Void)?
        fileprivate init(owner: String, kind: Kind, incarnation: UInt64, cleanup: @escaping (Lease) -> Void) {
            self.owner = owner; self.kind = kind; self.incarnation = incarnation; self.cleanup = cleanup
        }
    }
    private let gateway: NqrbAudioSessionGateway
    private let checkThread: () -> Void
    private var current: Lease?
    private var sequence: UInt64 = 0
    private var poison: Lease?
    private final class RouteReset {
        let lease: Lease
        var output = true
        var input = true
        init(_ lease: Lease) { self.lease = lease }
    }
    // One exact route obligation retains hardware authority until both setters
    // settle. It is independent of the irreversible ambiguous-NO poison.
    private var routeReset: RouteReset?
    // Only the synchronous preemption stack. Never retain historical owners.
    private var retiring: [Lease] = []
    // A retired CallKit session remains a reservation until its real deactivate
    // callback. No successor can consume a late OS callback as its activation.
    private var systemReservation: Lease?

    init(gateway: NqrbAudioSessionGateway, checkThread: @escaping () -> Void = { precondition(Thread.isMainThread) }) {
        self.gateway = gateway; self.checkThread = checkThread
    }
    func acquire(_ owner: String, kind: Kind, cleanup: @escaping (Lease) -> Void) throws -> Lease {
        checkThread()
        guard systemReservation == nil else { throw Failure.denied }
        guard poison == nil, routeReset == nil else { throw Failure.unknown }
        if let current, current.owner == owner, current.kind == kind { return current }
        if current?.kind == .call && kind == .voice { throw Failure.denied }
        sequence += 1
        let lease = Lease(owner: owner, kind: kind, incarnation: sequence, cleanup: cleanup)
        let previous = current
        current = lease // Revoke old route authority BEFORE arbitrary cleanup.
        if let previous {
            retiring.append(previous)
            let stop = previous.cleanup
            previous.cleanup = nil
            stop?(previous) // No SDK or application lock held. May replace our reservation.
            _ = finish(previous, clearCallRoute: false)
            retiring.removeAll { $0 === previous }
        }
        guard poison == nil, routeReset == nil else {
            if current === lease { current = nil; lease.cleanup = nil }
            throw Failure.unknown
        }
        guard current === lease else { throw Failure.stale }
        return lease
    }
    func acquireSystem(_ owner: String, cleanup: @escaping (Lease) -> Void) throws -> Lease {
        checkThread()
        if let lease = systemReservation, current === lease, lease.owner == owner { return lease }
        guard current == nil, retiring.isEmpty, systemReservation == nil, poison == nil, routeReset == nil else { throw Failure.denied }
        sequence += 1
        let lease = Lease(owner: owner, kind: .call, incarnation: sequence, cleanup: cleanup)
        lease.systemOwned = true
        current = lease; systemReservation = lease
        return lease
    }
    func systemDidActivate(_ lease: Lease, session: AnyObject) throws {
        checkThread()
        guard current === lease, systemReservation === lease, lease.systemOwned,
              poison == nil, routeReset == nil else { throw Failure.stale }
        if lease.systemSession === session { return }
        guard lease.systemSession == nil, let system = gateway as? NqrbSystemAudioGateway else { throw Failure.denied }
        lease.systemSession = session
        system.systemDidActivate(session)
        lease.activation = .held
    }
    /// Called only for the exact accepted answer action. CallKit owns activation.
    func prepareSystemCall(_ lease: Lease) throws {
        checkThread()
        guard current === lease, systemReservation === lease, lease.systemOwned,
              poison == nil, routeReset == nil else { throw Failure.stale }
        if lease.systemConfigured { return }
        try gateway.withConfigurationLock { try gateway.configure(.call) }
        lease.systemConfigured = true
    }
    func systemDidDeactivate(_ lease: Lease, session: AnyObject) {
        checkThread()
        guard systemReservation === lease, lease.systemSession === session else { return }
        (gateway as? NqrbSystemAudioGateway)?.systemDidDeactivate(session)
        lease.systemSession = nil; lease.activation = .consumed
        systemReservation = nil
        _ = finish(lease, clearCallRoute: true)
    }
    /// Returns whether THIS invocation acquired a new token (for setup rollback).
    @discardableResult func activate(_ lease: Lease, profile: Profile) throws -> Bool {
        checkThread()
        guard poison == nil, routeReset == nil else { throw Failure.unknown }
        guard current === lease else { throw Failure.stale }
        if lease.systemOwned {
            guard lease.activation == .held, lease.systemSession != nil else { throw Failure.denied }
            return false
        }
        if lease.activation == .held { return false }
        guard retiring.allSatisfy({ $0.activation != .held && $0.activation != .unknown }) else {
            throw Failure.unknown
        }
        do {
            try gateway.withConfigurationLock {
                try gateway.configure(profile)
                try gateway.setActive(true)
                lease.activation = .held // Only a successful YES grants a token.
            }
            return true
        } catch {
            // No successful YES: never compensate with NO.
            if current === lease { current = nil; lease.cleanup = nil }
            throw error
        }
    }
    func owns(_ lease: Lease) -> Bool { checkThread(); return current === lease }
    func setRoute(_ route: String, for lease: Lease) throws {
        checkThread()
        guard poison == nil else { throw Failure.unknown }
        guard current === lease, lease.kind == .call, lease.activation == .held else { throw Failure.stale }
        try gateway.withConfigurationLock { try gateway.applyRoute(route) }
    }
    func pause(_ lease: Lease) -> Cleanup {
        checkThread()
        return releaseToken(lease)
    }
    @discardableResult func finish(_ lease: Lease, clearCallRoute: Bool = false) -> Cleanup {
        checkThread()
        let clear = current === lease && lease.kind == .call && clearCallRoute
        if current === lease { current = nil }
        lease.cleanup = nil
        if lease.systemOwned && lease.systemSession == nil && systemReservation === lease { systemReservation = nil }
        // Route authority and activation ownership are separate. Try every phase,
        // even when an earlier route setter fails. No arbitrary callbacks here.
        if clear && routeReset == nil { routeReset = RouteReset(lease) }
        if let reset = routeReset, reset.lease === lease {
            gateway.withConfigurationLock {
                if reset.output { do { try gateway.clearOutputOverride(); reset.output = false } catch {} }
                if reset.input { do { try gateway.clearPreferredInput(); reset.input = false } catch {} }
                consumeTokenUnderLock(lease)
            }
            if !reset.output && !reset.input { routeReset = nil }
        } else { _ = releaseToken(lease) }
        return lease.activation == .unknown || routeReset?.lease === lease ? .unknown : .succeeded
    }
    func resultForRetiredOwner(_ owner: String) -> Cleanup? {
        checkThread()
        return poison?.owner == owner || routeReset?.lease.owner == owner ? .unknown : nil
    }
    private func releaseToken(_ lease: Lease) -> Cleanup {
        if lease.activation == .held { gateway.withConfigurationLock { consumeTokenUnderLock(lease) } }
        return lease.activation == .unknown || routeReset?.lease === lease ? .unknown : .succeeded
    }
    private func consumeTokenUnderLock(_ lease: Lease) {
        guard lease.activation == .held else { return }
        if lease.systemOwned { return } // Only the real system callback consumes this lease.
        lease.activation = .consumed // Consume the attempt BEFORE calling the SDK.
        do { try gateway.setActive(false) } catch {
            lease.activation = .unknown
            poison = lease // Bounded global ambiguity, never automatically reset.
        }
    }
}

protocol NqrbSystemAudioGateway {
    func systemDidActivate(_ session: AnyObject)
    func systemDidDeactivate(_ session: AnyObject)
}

protocol NqrbAudioSessionGateway {
    func withConfigurationLock<T>(_ action: () throws -> T) rethrows -> T
    func configure(_ profile: NqrbAudioOwnership.Profile) throws
    func setActive(_ enabled: Bool) throws
    func applyRoute(_ route: String) throws
    func clearOutputOverride() throws
    func clearPreferredInput() throws
}

/// Event-time identity only. Never hold this short gate across a session/media
/// operation or a main hop; SDK notification threads can safely take a snapshot.
final class NqrbAudioEventIdentity {
    private let lock = NSLock()
    private var lease: NqrbAudioOwnership.Lease?
    func publish(_ lease: NqrbAudioOwnership.Lease) { lock.lock(); self.lease = lease; lock.unlock() }
    func snapshot() -> NqrbAudioOwnership.Lease? { lock.lock(); defer { lock.unlock() }; return lease }
    func clear(_ retired: NqrbAudioOwnership.Lease) {
        lock.lock(); defer { lock.unlock() }
        if lease === retired { lease = nil }
    }
}

#if os(iOS) && canImport(WebRTC)
import AVFAudio
import WebRTC

/// M155 proxy; no media, callbacks, main hops or host locks in its transactions.
private final class NqrbRTCSessionGateway: NqrbAudioSessionGateway {
    private let rtc = RTCAudioSession.sharedInstance()
    func withConfigurationLock<T>(_ action: () throws -> T) rethrows -> T {
        rtc.lockForConfiguration()
        defer { rtc.unlockForConfiguration() }
        return try action()
    }
    func configure(_ profile: NqrbAudioOwnership.Profile) throws {
        switch profile {
        case .call: try rtc.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothHFP])
        case .record: try rtc.setCategory(.playAndRecord, mode: .default, options: [.allowBluetoothHFP, .defaultToSpeaker])
        case .playback: try rtc.setCategory(.playback, mode: .default, options: [])
        }
    }
    func setActive(_ enabled: Bool) throws { try rtc.setActive(enabled) }
    func applyRoute(_ route: String) throws {
        switch route {
        case "speaker": try rtc.overrideOutputAudioPort(.speaker)
        case "earpiece", "system":
            try rtc.overrideOutputAudioPort(.none)
            if let input = rtc.session.availableInputs?.first(where: { $0.portType == .builtInMic }) { try rtc.setPreferredInput(input) }
        case "bluetooth", "wiredheadset":
            try rtc.overrideOutputAudioPort(.none)
            let type: AVAudioSession.Port = route == "bluetooth" ? .bluetoothHFP : .headsetMic
            guard let input = rtc.session.availableInputs?.first(where: { $0.portType == type }) else { throw NqrbAudioOwnership.Failure.denied }
            try rtc.setPreferredInput(input)
        default: throw NqrbAudioOwnership.Failure.denied
        }
    }
    func clearOutputOverride() throws { try rtc.overrideOutputAudioPort(.none) }
    func clearPreferredInput() throws {
        // Independently approved sole exception: the pinned proxy is nonnullable.
        // Exact-current-call teardown only, inside the SAME RTC configuration lock.
        try rtc.session.setPreferredInput(nil)
    }
}

// BEGIN SYSTEM AUDIO GATEWAY (SDK-bound, separate from the legacy proxy fixture).
extension NqrbRTCSessionGateway: NqrbSystemAudioGateway {
    func systemDidActivate(_ session: AnyObject) {
        guard let session = session as? AVAudioSession else { return }
        rtc.audioSessionDidActivate(session)
    }
    func systemDidDeactivate(_ session: AnyObject) {
        guard let session = session as? AVAudioSession else { return }
        rtc.audioSessionDidDeactivate(session)
    }
}
#endif

func nqrbOnMain<T>(_ operation: () -> T) -> T {
    Thread.isMainThread ? operation() : DispatchQueue.main.sync(execute: operation)
}

enum NqrbSafeDiagnostics {
    enum Phase: String { case connect, start, receipt, ice, join, audio, end }
    enum Failure: String { case timeout, network, storage, audio, cancelled, rejected, protocolFailure, other }
    struct SafeFailure: Equatable {
        let category: Failure
        let domain: String
        let code: Int
    }
    static func failure(_ error: Error) -> SafeFailure {
        #if canImport(SignalRClient) || NQRB_WIRE_HARNESS
        if let signal = error as? SignalRError {
            switch signal {
            case .httpTimeoutError, .serverTimeout:
                return SafeFailure(category: .timeout, domain: NSURLErrorDomain, code: NSURLErrorTimedOut)
            case .invocationError, .handshakeError, .negotiationError:
                return SafeFailure(category: .rejected, domain: "signalr", code: 0)
            case .connectionAborted, .cannotSentUntilTransportConnected, .eventSourceFailedToConnect, .failedToStartConnection:
                return SafeFailure(category: .network, domain: "signalr", code: 0)
            default: return SafeFailure(category: .protocolFailure, domain: "signalr", code: 0)
            }
        }
        #endif
        let value = error as NSError
        let category: Failure
        switch value.domain {
        case NSURLErrorDomain:
            category = value.code == NSURLErrorTimedOut ? .timeout : value.code == NSURLErrorCancelled ? .cancelled : .network
        case NSCocoaErrorDomain, NSPOSIXErrorDomain: category = .storage
        case NSOSStatusErrorDomain, "AVFoundationErrorDomain", "com.apple.coreaudio.avfaudio": category = .audio
        default: return SafeFailure(category: .other, domain: "other", code: 0)
        }
        return SafeFailure(category: category, domain: value.domain, code: value.code)
    }
    static func record(_ phase: Phase, error: Error? = nil) {
        guard let error else { NSLog("nqrb phase=%@ result=ok", phase.rawValue); return }
        let safe = failure(error)
        NSLog("nqrb phase=%@ result=failed category=%@ domain=%@ code=%ld", phase.rawValue, safe.category.rawValue, safe.domain, safe.code)
    }
    static func phase(_ method: String) -> Phase {
        switch method {
        case "StartOutgoingCall": return .start
        case "ConfirmIncomingReceipt", "GetIncomingCall", "GetCallDeliveryStatus": return .receipt
        case "GetCallIceConfiguration", "CallIceCandidate": return .ice
        case "JoinCall", "CallOffer", "CallAnswer", "AnswerIncomingCall": return .join
        case "CallMuteState": return .audio
        case "EndCall", "RejectIncomingCall": return .end
        default: return .audio
        }
    }
}
