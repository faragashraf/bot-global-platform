import AVFAudio
import Foundation
import Nqrb
import SignalRClient
import UIKit
import WebRTC
#if DEBUG
import CoreFoundation
import Darwin
#endif

final class NqrbNativeCallingHost: NSObject, NqrbIosCallingHost, NqrbIosVoipCallingHost, @unchecked Sendable {
    private let lock = NSLock()
    private weak var eventSink: NqrbIosCallingEventSink?
    private var lifecycleController: NqrbIosLifecycleController?
    private var connections: [Int64: HubConnection] = [:]
    private var activeConnectionGeneration: Int64 = -1
    private var newestConnectionGeneration: Int64 = -1
    private var invalidatedThroughGeneration: Int64 = -1
    private var media: NqrbWebRTCPeer?
    private var audioDiagnosticsAllowed = true
    // BEGIN AUDIO ADMISSION STATE (extracted verbatim by host regressions).
    private final class AudioAdmission {
        enum Phase { case pending, activating, active, retired }
        let owner: String
        let incarnation: UInt64
        let diagnosticRevocation: UInt64
        var phase = Phase.pending
        var terminal = false
        var interrupted = false
        var cleanupUnknown = false
        var markedActive = false
        var attemptId: String?
        var startEligible: (() -> Bool)?
        var lease: NqrbAudioOwnership.Lease?
        weak var peer: NqrbWebRTCPeer?
        weak var callPeer: NqrbWebRTCPeer?
        init(_ owner: String, _ incarnation: UInt64, _ diagnosticRevocation: UInt64) {
            self.owner = owner; self.incarnation = incarnation; self.diagnosticRevocation = diagnosticRevocation
        }
    }
    private var audioSequence: UInt64 = 0
    private var activeAudio: AudioAdmission?
    private var pendingAudio: AudioAdmission?
    private var configuringAudio: AudioAdmission?
    private var terminalAudio: AudioAdmission?
    // Actual coordinator debt, independent of ordinary terminal-ticket age.
    private var unresolvedCleanupAudio: AudioAdmission?
    private var mediaAudio: AudioAdmission?
    // Lock order: registration gate -> independent short peer-state/host reads.
    // Never enter with host/peer/RTC/sampler locks held; SDK work stays outside.
    private let diagnosticRegistrationGate = NSLock()
    private var diagnosticTransitions = 0
    private weak var registeredDiagnosticPeer: NqrbWebRTCPeer?
    private weak var registeredDiagnosticAudio: AudioAdmission?
    private var diagnosticMediaRevoked = false
    private var diagnosticRevocation: UInt64 = 0
    // Real media ownership is independent of diagnostic registration/revocation.
    private var callAudio: AudioAdmission?
    private var audioSceneVersion: UInt64 = 0
    private var callSceneForeground = true
    private var backgroundProofRevocation: UInt64 = 0
    private struct BackgroundAudioProof {
        let callId: String
        let owner: String
        let incarnation: UInt64
        let media: Int64
        let connection: Int64
        let scene: UInt64
    }
    private var backgroundAudioProof: BackgroundAudioProof?
    // A receipt belongs to actual SDK retirement, not a timed-out Kotlin waiter.
    // Keep the detached peer fenced until close() returns; retries join it.
    private final class MediaRetirement {
        let generation: Int64
        var waiters: [NativeCompletion] = []
        init(_ generation: Int64, _ waiter: NativeCompletion) {
            self.generation = generation; waiters = [waiter]
        }
    }
    private var retiringMedia: MediaRetirement?
    private var retiredMediaThrough: Int64 = -1
    private final class VoipAdmission {
        let callId: String
        let epoch: Int64
        let expires: Int64
        var connection: Int64?
        var owner: String?
        var accepted = false
        var active = false
        var retired = false
        var lease: NqrbAudioOwnership.Lease?
        init(_ id: String, _ epoch: Int64, _ expires: Int64) { callId = id; self.epoch = epoch; self.expires = expires }
        var current: Bool { !retired && (accepted || Int64(Date().timeIntervalSince1970 * 1000) < expires) }
    }
    private var voipAdmission: VoipAdmission?
    // END AUDIO ADMISSION STATE
    private let audioSession = AVAudioSession.sharedInstance()
    private let audioOwnership = NqrbAudioOwnership.shared
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()
    private let outgoingStart = NqrbOutgoingStartObligation { seconds, action in
        let task = Task {
            try? await Task.sleep(for: .seconds(seconds))
            if !Task.isCancelled { action() }
        }
        return { task.cancel() }
    }

    override init() {
        super.init()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(audioRouteChanged),
            name: AVAudioSession.routeChangeNotification,
            object: audioSession
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(audioInterrupted),
            name: AVAudioSession.interruptionNotification,
            object: audioSession
        )
    }

    deinit {
        media?.stopAudioDiagnostics()
        NotificationCenter.default.removeObserver(self)
        let lease = activeAudio?.lease ?? configuringAudio?.lease
        let ownership = audioOwnership
        DispatchQueue.main.async { if let lease { ownership.finish(lease, clearCallRoute: true) } }
    }

    func attachEventSink(sink: NqrbIosCallingEventSink) {
        withLock { eventSink = sink }
    }

    func attachLifecycleController(controller: NqrbIosLifecycleController) {
        withLock { lifecycleController = controller }
    }

    func sceneBecameActive() {
        withLock { audioSceneVersion &+= 1; callSceneForeground = true; backgroundAudioProof = nil }
        diagnosticTransition { NqrbAudioDiagnostics.fence { withLock { audioDiagnosticsAllowed = true } } }
        withLock { lifecycleController }?.onForeground()
    }

    func sceneEnteredBackground() {
        withLock { audioSceneVersion &+= 1; callSceneForeground = false; backgroundAudioProof = nil }
        diagnosticTransition { NqrbAudioDiagnostics.fence {
            let current = withLock { () -> NqrbWebRTCPeer? in
                audioDiagnosticsAllowed = false
                diagnosticMediaRevoked = true
                diagnosticRevocation &+= 1
                return media
            }
            current?.stopAudioDiagnostics()
        } }
        withLock { lifecycleController }?.onBackground()
    }

    // Kept in the existing lifecycle/connection extraction boundary so the
    // accepted manual connection tests compile this exact admission function.
    private var voipConnectionAdmission: ((Int64) -> Bool)?
    private func connectionAdmission(_ generation: Int64, _ scene: UInt64) -> Bool {
        (callSceneForeground && audioSceneVersion == scene) || voipConnectionAdmission?(generation) == true
    }

    func proveBackgroundAudio(owner: String, callId: String, mediaGeneration: Int64, connectionGeneration: Int64,
                              completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        let once = NativeCompletion(completion)
        let version = withLock { audioSceneVersion }
        let revocation = withLock { backgroundProofRevocation }
        let prove = { [weak self] in
            guard let self else { return once.fail() }
            // Main owns the coordinator. No lock is held across this hop, a
            // callback, or any coordinator/peer operation.
            let proof = self.withLock { () -> (AudioAdmission, NqrbAudioOwnership.Lease, NqrbWebRTCPeer, HubConnection)? in
                guard self.audioSceneVersion == version, self.backgroundProofRevocation == revocation, !self.callSceneForeground,
                      self.activeConnectionGeneration == connectionGeneration,
                      let connection = self.connections[connectionGeneration],
                      let audio = self.activeAudio, audio.owner == owner,
                      audio.phase == .active, audio.markedActive, !audio.terminal,
                      !audio.interrupted, !audio.cleanupUnknown,
                      self.pendingAudio == nil, self.configuringAudio == nil,
                      self.unresolvedCleanupAudio == nil,
                      let lease = audio.lease, let peer = self.media,
                      peer.generation == mediaGeneration, self.callAudio === audio,
                      audio.callPeer === peer else { return nil }
                return (audio, lease, peer, connection)
            }
            guard let (audio, lease, peer, connection) = proof,
                  self.audioOwnership.owns(lease), peer.ownsBackgroundMedia() else { return once.fail() }
            let current = self.withLock { () -> Bool in
                guard self.audioSceneVersion == version, self.backgroundProofRevocation == revocation,
                      !self.callSceneForeground, self.activeAudio === audio,
                      !audio.terminal, !audio.interrupted, !audio.cleanupUnknown,
                      audio.lease === lease, self.callAudio === audio, audio.callPeer === peer,
                      self.media === peer, self.pendingAudio == nil, self.configuringAudio == nil,
                      self.unresolvedCleanupAudio == nil, self.activeConnectionGeneration == connectionGeneration,
                      self.connections[connectionGeneration] === connection else { return false }
                self.backgroundAudioProof = BackgroundAudioProof(callId: callId, owner: owner,
                    incarnation: audio.incarnation, media: mediaGeneration, connection: connectionGeneration, scene: version)
                return true
            }
            if current { once.succeed() } else { once.fail() }
        }
        if Thread.isMainThread { prove() } else { DispatchQueue.main.async(execute: prove) }
    }

    func revokeBackgroundAudio(owner: String, mediaGeneration: Int64, connectionGeneration: Int64) {
        withLock {
            guard activeAudio?.owner == owner, media?.generation == mediaGeneration else { return }
            if let proof = backgroundAudioProof, proof.connection != connectionGeneration { return }
            backgroundProofRevocation &+= 1
            backgroundAudioProof = nil
        }
    }

    private func nativeMediaAllowed(_ generation: Int64) -> Bool {
        withLock {
            if callSceneForeground { return true }
            if let v = voipAdmission, v.current, v.accepted, v.active,
               v.connection == activeConnectionGeneration, media?.generation == generation { return true }
            guard let proof = backgroundAudioProof, proof.scene == audioSceneVersion,
                  proof.media == generation, activeConnectionGeneration == proof.connection,
                  connections[proof.connection] != nil,
                  let audio = activeAudio, audio.owner == proof.owner, audio.incarnation == proof.incarnation,
                  audio.phase == .active, !audio.terminal, !audio.interrupted, !audio.cleanupUnknown,
                  pendingAudio == nil, configuringAudio == nil, unresolvedCleanupAudio == nil,
                  callAudio === audio, let peer = media, peer.generation == generation,
                  audio.callPeer === peer else { return false }
            return true
        }
    }

    private func nativeInvocationAllowed(_ method: String, _ argument: String, _ connection: Int64) -> Bool {
        if withLock({ callSceneForeground }) { return true }
        if let v = withLock({ voipAdmission }), v.current, v.connection == connection,
           let data = argument.data(using: .utf8),
           let value = try? JSONSerialization.jsonObject(with: data),
           ((value as? [String: Any])?["callId"] as? String ?? (value as? [String: Any])?["value"] as? String) == v.callId {
            if ["GetIncomingCall", "ConfirmIncomingReceipt", "AnswerIncomingCall", "RejectIncomingCall", "EndCall"].contains(method) { return true }
            if v.accepted && v.active && ["GetCallIceConfiguration", "JoinCall", "CallOffer", "CallAnswer", "CallIceCandidate", "CallMuteState"].contains(method) { return true }
        }
        // Existing exact-socket terminal obligations remain best effort, even
        // after leaveMedia has retired the native media proof.
        if method == "EndCall" { return true }
        let target: (String, Int64)?
        switch method {
        case "CallOffer", "CallAnswer":
            target = (try? decode(DescriptionDto.self, argument)).map { ($0.callId, $0.generation) }
        case "CallIceCandidate":
            target = (try? decode(IceCandidateDto.self, argument)).map { ($0.callId, $0.generation) }
        case "CallMuteState":
            target = (try? decode(MuteDto.self, argument)).map { ($0.callId, $0.generation) }
        default: return false
        }
        guard let (call, media) = target, nativeMediaAllowed(media) else { return false }
        return withLock { backgroundAudioProof?.callId == call && backgroundAudioProof?.connection == connection }
    }

    func reserveVoip(callId: String, epoch: Int64, expiresAt: Int64) -> Bool {
        withLock {
            guard voipAdmission == nil, activeAudio == nil, pendingAudio == nil, configuringAudio == nil,
                  unresolvedCleanupAudio == nil, media == nil else { return false }
            voipAdmission = VoipAdmission(callId, epoch, expiresAt)
            voipConnectionAdmission = { [weak self] generation in
                self?.voipAdmission?.current == true && self?.voipAdmission?.connection == generation
            }
            return voipAdmission!.current
        }
    }
    func bindVoipConnection(callId: String, epoch: Int64, connection: Int64) -> Bool {
        withLock {
            guard let v = voipAdmission, v.callId == callId, v.epoch == epoch, v.current,
                  v.connection == nil || v.connection == connection else { return false }
            v.connection = connection; return true
        }
    }
    func bindVoipOwner(callId: String, epoch: Int64, owner: String) -> Bool {
        nqrbOnMain {
            guard let v = withLock({ voipAdmission }), v.callId == callId, v.epoch == epoch, v.current else { return false }
            do {
                let lease = try audioOwnership.acquireSystem("call:" + owner) { [weak self] _ in self?.retireVoip(callId: callId, epoch: epoch) }
                return withLock { guard v.current, voipAdmission === v else { _ = audioOwnership.finish(lease); return false }
                    v.owner = owner; v.lease = lease; return true }
            } catch { return false }
        }
    }
    func retireVoip(callId: String, epoch: Int64) {
        let retired = withLock { () -> VoipAdmission? in
            guard let v = voipAdmission, v.callId == callId, v.epoch == epoch else { return nil }
            v.retired = true; return v
        }
        guard let retired else { return }
        if let lease = retired.lease { nqrbOnMain { self.audioOwnership.finish(lease, clearCallRoute: true) } }
        withLock { if voipAdmission === retired && !retired.active { voipAdmission = nil } }
    }
    func prepareVoipAnswer(_ callId: String) -> Bool {
        guard let v = withLock({ voipAdmission }), v.callId == callId, v.current,
              let lease = v.lease, microphoneStatus() == .granted else { return false }
        do { try audioOwnership.prepareSystemCall(lease); return withLock { voipAdmission === v && v.current } }
        catch { return false }
    }
    func acknowledgeVoip(_ callId: String) -> Bool {
        withLock { guard let v = voipAdmission, v.callId == callId, v.current, v.owner != nil else { return false }
            v.accepted = true; return true }
    }
    func activateVoip(_ callId: String, session: AVAudioSession) -> Bool {
        guard let v = withLock({ voipAdmission }), v.callId == callId, v.current, let lease = v.lease else { return false }
        do { try audioOwnership.systemDidActivate(lease, session: session)
            return withLock { guard voipAdmission === v, v.current else { return false }; v.active = true; return true }
        } catch { return false }
    }
    func deactivateVoip(_ callId: String, session: AVAudioSession) {
        guard let v = withLock({ voipAdmission }), v.callId == callId, let lease = v.lease else { return }
        withLock { v.active = false; v.retired = true }
        audioOwnership.systemDidDeactivate(lease, session: session)
        withLock { if voipAdmission === v { voipAdmission = nil } }
    }
    private func voipMediaAdmission(_ owner: String? = nil) -> Bool {
        guard let v = voipAdmission, v.current, v.active, v.accepted,
              v.connection == activeConnectionGeneration else { return false }
        return owner == nil || owner == v.owner
    }

    func connect(
        hubUrl: String,
        accessToken: String,
        connectionGeneration: Int64,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        let once = NativeCompletion(completion)
        let submittedScene = withLock { connectionAdmission(connectionGeneration, audioSceneVersion) ? audioSceneVersion : nil }
        guard let submittedScene else { return once.fail() }
        let timeout = timeoutTask(once, phase: .connect) { [weak self] in
            self?.invalidateConnection(connectionGeneration)
        }
        Task { @MainActor [weak self] in
            guard let self, self.withLock({ self.connectionAdmission(connectionGeneration, submittedScene) }) else { return once.fail() }
            final class DispatchTicket: @unchecked Sendable { weak var connection: HubConnection? }
            let ticket = DispatchTicket()
            var options = HttpConnectionOptions()
            options.accessTokenFactory = { [weak self] in
                guard let self, self.withLock({ self.connectionAdmission(connectionGeneration, submittedScene) &&
                    self.newestConnectionGeneration == connectionGeneration &&
                    connectionGeneration > self.invalidatedThroughGeneration && ticket.connection != nil &&
                    self.connections[connectionGeneration] === ticket.connection })
                else { throw CancellationError() }
                return accessToken
            }
            options.logMessageContent = false
            options.timeout = 7
            let newConnection = HubConnectionBuilder()
                .withUrl(url: hubUrl, options: options)
                .withKeepAliveInterval(keepAliveInterval: 5)
                .withServerTimeout(serverTimeout: 30)
                .build()
            withLock { ticket.connection = newConnection }
            await register(connection: newConnection, generation: connectionGeneration)
            let registration = withLock { () -> (Bool, [(Int64, HubConnection)]) in
                guard self.connectionAdmission(connectionGeneration, submittedScene), connectionGeneration > self.invalidatedThroughGeneration,
                      connectionGeneration >= self.newestConnectionGeneration
                else { return (false, []) }
                self.newestConnectionGeneration = connectionGeneration
                self.connections[connectionGeneration] = newConnection
                let stale = self.connections.compactMap { generation, value in
                    generation < connectionGeneration ? (generation, value) : nil
                }
                if self.activeConnectionGeneration < connectionGeneration {
                    self.activeConnectionGeneration = -1
                }
                return (true, stale)
            }
            guard registration.0 else {
                await newConnection.stop()
                timeout.cancel()
                return once.fail()
            }
            for (generation, stale) in registration.1 {
                if !outgoingStart.quarantine(generation: generation) {
                    await stale.stop()
                    removeConnection(stale, generation: generation)
                }
            }
            do {
                // Registration and predecessor shutdown both suspend. The
                // submitted scene is a one-use dispatch ticket, including across
                // Home -> return. The token factory independently fences the
                // SDK's later credential consumption on its own executor.
                let dispatch = withLock {
                    self.connectionAdmission(connectionGeneration, submittedScene) &&
                    connectionGeneration > self.invalidatedThroughGeneration &&
                    self.newestConnectionGeneration == connectionGeneration &&
                    self.connections[connectionGeneration] === newConnection
                }
                guard dispatch else {
                    await newConnection.stop()
                    removeConnection(newConnection, generation: connectionGeneration)
                    timeout.cancel()
                    return once.fail()
                }
                try await newConnection.start()
                let adopted = withLock { () -> Bool in
                    guard self.connectionAdmission(connectionGeneration, submittedScene), connectionGeneration > self.invalidatedThroughGeneration,
                          self.newestConnectionGeneration == connectionGeneration,
                          self.connections[connectionGeneration] === newConnection
                    else { return false }
                    self.activeConnectionGeneration = connectionGeneration
                    return true
                }
                guard adopted else {
                    await newConnection.stop()
                    removeConnection(newConnection, generation: connectionGeneration)
                    return once.fail()
                }
                timeout.cancel()
                NqrbSafeDiagnostics.record(.connect)
                once.succeed()
            } catch {
                NqrbSafeDiagnostics.record(.connect, error: error)
                removeConnection(newConnection, generation: connectionGeneration)
                timeout.cancel()
                once.fail()
            }
        }
    }

    func disconnect(
        connectionGeneration: Int64,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        diagnosticTransition {
            NqrbAudioDiagnostics.fence {
                let peer = withLock { () -> NqrbWebRTCPeer? in
                    diagnosticMediaRevoked = true; diagnosticRevocation &+= 1; return media
                }
                peer?.stopAudioDiagnostics()
            }
        }
        invalidateOutgoingStartAdmission(throughGeneration: connectionGeneration)
        let once = NativeCompletion(completion)
        let timeout = timeoutTask(once, phase: .end)
        Task { [weak self] in
            guard let self else { return once.fail() }
            let stale = withLock { () -> HubConnection? in
                self.invalidatedThroughGeneration = max(self.invalidatedThroughGeneration, connectionGeneration)
                self.newestConnectionGeneration = max(self.newestConnectionGeneration, connectionGeneration)
                if self.activeConnectionGeneration == connectionGeneration {
                    self.activeConnectionGeneration = -1
                }
                return self.connections[connectionGeneration]
            }
            if let stale, !outgoingStart.quarantine(generation: connectionGeneration) {
                await stale.stop()
                removeConnection(stale, generation: connectionGeneration)
            }
            timeout.cancel()
            once.succeed()
        }
    }

    func invalidateOutgoingStartAdmission(throughGeneration: Int64) {
        // No host lock is held while obligation effects call back into this host.
        outgoingStart.invalidateAdmission(throughGeneration: throughGeneration)
        withLock {
            invalidatedThroughGeneration = max(invalidatedThroughGeneration, throughGeneration)
        }
    }

    func beginOutgoingStart(
        attemptId: String,
        connectionGeneration: Int64,
        argumentJson: String,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        let key = NqrbOutgoingStartObligation.Key(attempt: attemptId, generation: connectionGeneration)
        let once = NativeCompletion(completion)
        let startScene = withLock { audioSceneVersion }
        guard let argument = try? decode(StartCallDto.self, argumentJson) else { return once.fail() }
        let origin = withLock { () -> HubConnection? in
            guard callSceneForeground, audioSceneVersion == startScene, let connection = connections[connectionGeneration],
                  activeConnectionGeneration == connectionGeneration else { return nil }
            let accepted = outgoingStart.begin(key: key, callback: { payload in
                // Invalidation is synchronous under Kotlin's admission gate.
                // Resume its suspended caller off that stack so an unconfined
                // caller cannot re-enter lifecycle/generation work under it.
                Task {
                    if let payload { once.succeed(payload) } else { once.fail() }
                }
            }, quarantine: { [weak self, weak connection] in
                guard let self, let connection else { return }
                self.quarantineConnection(connection, generation: connectionGeneration)
            }, end: { id, reason, returned in
                Task {
                    // send avoids another uncooperative unary invocation. Dispatch
                    // is UNKNOWN remote outcome, never confirmed cancellation.
                    try? await connection.send(method: "EndCall", arguments: EndCallDto(callId: id, reason: reason))
                    returned()
                }
            }, stop: { [weak self] returned in
                // Remove only this quarantined origin, never a newer generation.
                self?.removeConnection(connection, generation: connectionGeneration)
                Task { await connection.stop(); returned() }
            })
            return accepted ? connection : nil
        }
        guard let origin else { return once.fail() }
        Task { [self] in
            guard self.withLock({ self.callSceneForeground && self.audioSceneVersion == startScene && self.activeConnectionGeneration == connectionGeneration }) else {
                _ = outgoingStart.abandon(key: key)
                return
            }
            guard outgoingStart.tryBeginDispatch(key: key) else { return }
            do {
                let result: StartedCallDto = try await origin.invoke(method: "StartOutgoingCall", arguments: argument)
                let payload = try? encode(result)
                outgoingStart.resolve(key: key, callID: result.callId.isEmpty ? nil : result.callId, payload: payload)
            } catch {
                NqrbSafeDiagnostics.record(.start, error: error)
                outgoingStart.resolve(key: key, callID: nil, payload: nil)
            }
        }
    }

    func claimOutgoingStart(attemptId: String, connectionGeneration: Int64, callId: String) -> Bool {
        withLock {
            guard activeConnectionGeneration == connectionGeneration else { return false }
            return outgoingStart.claim(key: .init(attempt: attemptId, generation: connectionGeneration), callID: callId)
        }
    }

    func abandonOutgoingStart(attemptId: String, connectionGeneration: Int64) -> NqrbIosStartOriginDisposition {
        // Decide ownership under the obligation lock before inspecting the host.
        // Effects run outside that lock; an already queued quarantine still wins.
        let disposition = outgoingStart.abandon(key: .init(attempt: attemptId, generation: connectionGeneration))
        return withLock {
            if activeConnectionGeneration > connectionGeneration { return .superseded }
            if disposition == .retired { return .retired }
            if activeConnectionGeneration == connectionGeneration,
               connections[connectionGeneration] != nil { return .usable }
            return .retired
        }
    }

    func confirmOutgoingJoin(attemptId: String, connectionGeneration: Int64, callId: String) -> Bool {
        withLock {
            guard activeConnectionGeneration == connectionGeneration,
                  connections[connectionGeneration] != nil else { return false }
            return outgoingStart.confirmJoined(key: .init(attempt: attemptId, generation: connectionGeneration), callID: callId)
        }
    }

    func invoke(
        method: String,
        argumentJson: String,
        expectsResult: Bool,
        connectionGeneration: Int64,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        let once = NativeCompletion(completion)
        // A claimed-but-not-yet-joined start retains its exact origin, including
        // during logout/background compensation. No ensureConnected/auth hop.
        if method == "EndCall", let argument = try? decode(EndCallDto.self, argumentJson),
           outgoingStart.endClaimed(generation: connectionGeneration, callID: argument.callId, reason: argument.reason) {
            once.fail() // Best-effort send is not a server acknowledgement.
            return
        }
        let timeout = timeoutTask(once, phase: NqrbSafeDiagnostics.phase(method))
        Task { [weak self] in
            guard let self,
                  let connection = currentConnection(generation: connectionGeneration),
                  nativeInvocationAllowed(method, argumentJson, connectionGeneration)
            else { return once.fail() }
            do {
                let payload: String?
                switch method {
                case "GetIncomingCall":
                    let argument = try decode(CallIdDto.self, argumentJson)
                    let result: IncomingCallDto = try await connection.invoke(method: method, arguments: argument)
                    payload = try encode(result)
                case "GetCallDeliveryStatus":
                    let argument = try decode(CallIdDto.self, argumentJson)
                    let result: CallDeliveryStatusDto = try await connection.invoke(method: method, arguments: argument)
                    payload = try encode(result)
                case "GetCallIceConfiguration":
                    let argument = try decode(StringArgumentDto.self, argumentJson)
                    let result: IceConfigurationDto = try await connection.invoke(method: method, arguments: argument.value)
                    payload = try encode(result)
                case "JoinCall":
                    let argument = try decode(JoinCallDto.self, argumentJson)
                    let result: JoinCallResultDto = try await connection.invoke(method: method, arguments: argument)
                    payload = try encode(result)
                case "ConfirmIncomingReceipt", "AnswerIncomingCall", "RejectIncomingCall":
                    try await connection.invoke(method: method, arguments: try decode(CallIdDto.self, argumentJson))
                    payload = nil
                case "EndCall":
                    try await connection.invoke(method: method, arguments: try decode(EndCallDto.self, argumentJson))
                    payload = nil
                case "CallOffer", "CallAnswer":
                    try await connection.invoke(method: method, arguments: try decode(DescriptionDto.self, argumentJson))
                    payload = nil
                case "CallIceCandidate":
                    try await connection.invoke(method: method, arguments: try decode(IceCandidateDto.self, argumentJson))
                    payload = nil
                case "CallMuteState":
                    try await connection.invoke(method: method, arguments: try decode(MuteDto.self, argumentJson))
                    payload = nil
                default:
                    return once.fail()
                }
                guard isCurrent(connection, generation: connectionGeneration), expectsResult == (payload != nil),
                      nativeInvocationAllowed(method, argumentJson, connectionGeneration) else {
                    return once.fail()
                }
                timeout.cancel()
                NqrbSafeDiagnostics.record(NqrbSafeDiagnostics.phase(method))
                once.succeed(payload)
            } catch is CancellationError {
                timeout.cancel()
                once.cancel()
            } catch {
                timeout.cancel()
                NqrbSafeDiagnostics.record(NqrbSafeDiagnostics.phase(method), error: error)
                once.fail()
            }
        }
    }

    func createMediaPeer(configurationJson: String, mediaGeneration: Int64) -> Bool {
        guard withLock({ (callSceneForeground || voipMediaAdmission()) && retiringMedia == nil && mediaGeneration > retiredMediaThrough }) else { return false }
        let callProof = withLock { () -> AudioAdmission? in
            guard let audio = activeAudio, audio.phase == .active, !audio.terminal,
                  !audio.interrupted, !audio.cleanupUnknown, audio.lease != nil,
                  pendingAudio == nil, configuringAudio == nil else { return nil }
            return audio
        }
        let proof = withLock { () -> (AudioAdmission, NqrbAudioOwnership.Lease, UInt64)? in
            guard audioDiagnosticsAllowed, !diagnosticMediaRevoked,
                  let admission = activeAudio, admission.phase == .active, !admission.terminal,
                  let lease = admission.lease, admission.diagnosticRevocation == diagnosticRevocation,
                  configuringAudio == nil || configuringAudio === admission else { return nil }
            return (admission, lease, diagnosticRevocation)
        }
        guard microphoneStatus() == .granted,
              let configuration = try? decode(NativeIceConfigurationDto.self, configurationJson)
        else { return false }
        guard let peer = NqrbWebRTCPeer(configuration: configuration, generation: mediaGeneration, event: { [weak self] event in
            self?.handle(peerEvent: event, generation: mediaGeneration)
        }) else { return false }
        var published = false
        diagnosticTransition {
        let stale = NqrbAudioDiagnostics.fence {
            withLock { () -> NqrbWebRTCPeer? in
                guard (self.callSceneForeground || self.voipMediaAdmission()), self.retiringMedia == nil,
                      mediaGeneration > self.retiredMediaThrough else { return peer }
                let value = self.media
                if self.mediaAudio?.peer === value { self.mediaAudio?.peer = nil }
                self.media = peer
                published = true
                self.mediaAudio = nil
                self.callAudio?.callPeer = nil
                self.callAudio = nil
                if let audio = callProof, self.activeAudio === audio, audio.phase == .active,
                   !audio.terminal, !audio.interrupted, !audio.cleanupUnknown,
                   self.pendingAudio == nil, self.configuringAudio == nil {
                    self.callAudio = audio
                    audio.callPeer = peer
                }
                if let (admission, lease, revocation) = proof,
                   self.audioDiagnosticsAllowed, !self.diagnosticMediaRevoked,
                   self.activeAudio === admission, admission.phase == .active, !admission.terminal,
                   admission.lease === lease, admission.diagnosticRevocation == revocation,
                   self.diagnosticRevocation == revocation,
                   self.configuringAudio == nil || self.configuringAudio === admission {
                    self.mediaAudio = admission
                    admission.peer = peer
                }
                return value
            }
        }
        stale?.close()
        }
        return published
    }

    func mediaOperation(
        operation: String,
        payloadJson: String?,
        mediaGeneration: Int64,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        let once = NativeCompletion(completion)
        if operation == "close" {
            var issue: MediaRetirement?
            let alreadyRetired = withLock { () -> Bool in
                if let pending = retiringMedia, pending.generation == mediaGeneration {
                    pending.waiters.append(once)
                    return false
                }
                guard media?.generation == mediaGeneration else { return true }
                // Only one published peer exists. A different generation cannot
                // replace it while its retirement receipt is outstanding.
                guard retiringMedia == nil else { return false }
                let receipt = MediaRetirement(mediaGeneration, once)
                retiringMedia = receipt; issue = receipt
                return false
            }
            if alreadyRetired { once.succeed(); return }
            guard let receipt = issue else { return }
            Task { [self] in
                diagnosticTransition {
                    let peer = NqrbAudioDiagnostics.fence {
                        withLock { () -> NqrbWebRTCPeer? in
                            guard retiringMedia === receipt, media?.generation == receipt.generation else { return nil }
                            let value = media
                            mediaAudio?.peer = nil; mediaAudio = nil
                            callAudio?.callPeer = nil; callAudio = nil
                            media = nil
                            return value
                        }
                    }
                    peer?.close() // May block in SDK. Never synthesize completion on a timer.
                }
                let waiters = withLock { () -> [NativeCompletion] in
                    guard retiringMedia === receipt else { return [] }
                    retiredMediaThrough = max(retiredMediaThrough, receipt.generation)
                    retiringMedia = nil
                    let values = receipt.waiters; receipt.waiters.removeAll()
                    return values
                }
                waiters.forEach { $0.succeed() }
            }
            return
        }
        let timeout = timeoutTask(once)
        Task { [weak self] in
            guard let self else { return once.fail() }
            guard let peer = withLock({ self.media?.generation == mediaGeneration ? self.media : nil })
            else { return once.fail() }
            guard nativeMediaAllowed(mediaGeneration) else { return once.fail() }
            do {
                let result: String?
                switch operation {
                case "createOffer":
                    result = try await peer.createOffer()
                case "acceptOffer":
                    let value = try decode(DescriptionOnlyDto.self, payloadJson).sessionDescription
                    result = try await peer.acceptOfferAndCreateAnswer(value)
                case "acceptAnswer":
                    let value = try decode(DescriptionOnlyDto.self, payloadJson).sessionDescription
                    try await peer.acceptAnswer(value)
                    result = nil
                case "addIceCandidate":
                    let value = try decode(CandidateOnlyDto.self, payloadJson)
                    try await peer.addIceCandidate(value)
                    result = nil
                default:
                    return once.fail()
                }
                timeout.cancel()
                guard nativeMediaAllowed(mediaGeneration) else { return once.fail() }
                NqrbSafeDiagnostics.record(.join)
                once.succeed(result)
            } catch is CancellationError {
                timeout.cancel()
                once.cancel()
            } catch {
                timeout.cancel()
                NqrbSafeDiagnostics.record(.join, error: error)
                once.fail()
            }
        }
    }

    func setMediaMuted(muted: Bool, mediaGeneration: Int64) {
        guard nativeMediaAllowed(mediaGeneration) else { return }
        withLock { self.media?.generation == mediaGeneration ? self.media : nil }?.setMuted(muted)
    }

    func microphoneStatus() -> NqrbIosMicrophoneStatus {
        switch audioSession.recordPermission {
        case .undetermined: return .undetermined
        case .granted: return .granted
        case .denied: return .denied
        @unknown default: return .unavailable
        }
    }

    func requestMicrophone(completion: @escaping (NqrbIosMicrophoneStatus) -> Void) {
        guard withLock({ callSceneForeground }) else { return completion(.unavailable) }
        audioSession.requestRecordPermission { [weak self] _ in
            guard let self, self.withLock({ self.callSceneForeground }) else { return completion(.unavailable) }
            completion(self.microphoneStatus())
        }
    }

    func openApplicationSettings() {
        DispatchQueue.main.async {
            guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
            UIApplication.shared.open(url)
        }
    }

    func startAudio(
        owner: String,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        submitAudioStart(owner: owner, attemptId: nil, eligible: nil, completion: completion)
    }

    func startAudioAttempt(owner: String, attemptId: String, eligible: @escaping () -> KotlinBoolean,
                           completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        submitAudioStart(owner: owner, attemptId: attemptId, eligible: { eligible().boolValue }, completion: completion)
    }

    private func submitAudioStart(owner: String, attemptId: String?, eligible: (() -> Bool)?,
                                  completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        let once = NativeCompletion(completion)
        // Reservation and enqueue share one linearization point, even when main
        // is blocked in YES. No completion or hardware operation under this gate.
        let accepted = withLock { () -> Bool in
            guard (callSceneForeground || voipMediaAdmission(owner)), eligible?() != false else { return false }
            let admission: AudioAdmission
            if let existing = matchingAudio(owner), !existing.terminal, existing.phase != .retired {
                guard existing.attemptId == attemptId else { return false }
                admission = existing
            } else {
                // A configuring incumbent or already-terminal queued start is
                // retained by its work item; allow one pending successor only.
                guard pendingAudio == nil || pendingAudio!.terminal || pendingAudio!.phase == .activating else { return false }
                audioSequence += 1
                admission = AudioAdmission(owner, audioSequence, diagnosticRevocation)
                admission.attemptId = attemptId
                admission.startEligible = eligible
                pendingAudio = admission
            }
            DispatchQueue.main.async { [weak self] in self?.executeAudioStart(admission, once: once) ?? once.fail() }
            return true
        }
        if !accepted { once.fail() }
    }

    private func executeAudioStart(_ admission: AudioAdmission, once: NativeCompletion) {
        let existing = withLock { admission.phase == .active && !admission.terminal && activeAudio === admission }
        guard withLock({ callSceneForeground || voipMediaAdmission(admission.owner) }), microphoneStatus() == .granted,
              withLock({ admission.startEligible?() != false && !admission.terminal && (pendingAudio === admission || activeAudio === admission) }) else {
            if !existing { retireAudio(admission) }
            return once.fail()
        }
        do {
            if !existing {
                let lease: NqrbAudioOwnership.Lease
                if let system = withLock({ voipAdmission }), system.owner == admission.owner {
                    guard system.current, system.active, system.accepted, let held = system.lease else { throw NqrbAudioOwnership.Failure.denied }
                    lease = held
                } else { lease = try audioOwnership.acquire("call:" + admission.owner, kind: .call) { [weak self, weak admission] retiredLease in
                    guard let self, let admission else { return }
                    self.finishAudioAdmission(admission, retiredLease: retiredLease, clearCallRoute: false)
                } }
                let eligible = withLock { () -> Bool in
                    admission.lease = lease
                    guard admission.startEligible?() != false, !admission.terminal, pendingAudio === admission else { return false }
                    admission.phase = .activating
                    configuringAudio = admission
                    return true
                }
                guard eligible else { throw NqrbAudioOwnership.Failure.stale }
                try audioOwnership.activate(lease, profile: .call)
                guard audioOwnership.owns(lease), withLock({ admission.startEligible?() != false && !admission.terminal && pendingAudio === admission }) else {
                    throw NqrbAudioOwnership.Failure.stale
                }
            }
            let payload = try encode(audioSnapshot())
            let committed = withLock { () -> Bool in
                guard (callSceneForeground || voipMediaAdmission(admission.owner)), admission.startEligible?() != false, !admission.terminal,
                      pendingAudio === admission || activeAudio === admission else { return false }
                admission.phase = .active
                if !existing && audioDiagnosticsAllowed && admission.diagnosticRevocation == diagnosticRevocation {
                    diagnosticMediaRevoked = false
                }
                activeAudio = admission
                if pendingAudio === admission { pendingAudio = nil }
                if configuringAudio === admission { configuringAudio = nil }
                return true
            }
            guard committed else { throw NqrbAudioOwnership.Failure.stale }
            registerAudioDiagnostics()
            once.succeed(payload)
            if let lease = admission.lease { emitAudioSnapshot(owner: admission.owner, lease: lease) }
        } catch {
            // A duplicate's snapshot failure never rolls back a committed owner.
            if !existing {
                finishAudioAdmission(admission, clearCallRoute: true)
            }
            NqrbSafeDiagnostics.record(.audio, error: error)
            once.fail()
        }
    }

    // Caller holds only host lock. Owner strings select an earlier submission;
    // queued work always captures this reference, never a later string lookup.
    private func matchingAudio(_ owner: String) -> AudioAdmission? {
        if let pendingAudio, pendingAudio.owner == owner { return pendingAudio }
        if let configuringAudio, configuringAudio.owner == owner { return configuringAudio }
        if let activeAudio, activeAudio.owner == owner { return activeAudio }
        if let unresolvedCleanupAudio, unresolvedCleanupAudio.owner == owner { return unresolvedCleanupAudio }
        if let terminalAudio, terminalAudio.owner == owner { return terminalAudio }
        return nil
    }

    private func retireAudio(_ admission: AudioAdmission) {
        withLock {
            admission.terminal = true; admission.phase = .retired
            // The terminal bit permanently fences queued/late execution. Debt
            // needs only the exact ticket/lease, never the Kotlin eligibility
            // closure (which may retain the prior credential-bearing binding).
            admission.startEligible = nil
            admission.callPeer = nil
            if callAudio === admission { callAudio = nil }
            if activeAudio === admission { activeAudio = nil }
            if pendingAudio === admission { pendingAudio = nil }
            if configuringAudio === admission { configuringAudio = nil }
            if terminalAudio == nil || terminalAudio!.incarnation <= admission.incarnation { terminalAudio = admission }
        }
        // Eligibility is revoked before entering registration gate. Mismatch,
        // including nil, must not stop a replacement's entering activation.
        diagnosticRegistrationGate.lock()
        if registeredDiagnosticAudio === admission, let peer = registeredDiagnosticPeer {
            peer.stopAudioDiagnostics()
            registeredDiagnosticAudio = nil; registeredDiagnosticPeer = nil
        }
        diagnosticRegistrationGate.unlock()
    }

    // Main-confined. Pin the actual resource before retirement/reentry, and
    // publish its real finish result before any external completion can run.
    @discardableResult private func finishAudioAdmission(
        _ admission: AudioAdmission,
        retiredLease: NqrbAudioOwnership.Lease? = nil,
        clearCallRoute: Bool
    ) -> NqrbAudioOwnership.Cleanup {
        let lease = withLock { () -> NqrbAudioOwnership.Lease? in
            if let retiredLease { admission.lease = retiredLease }
            return admission.lease
        }
        retireAudio(admission)
        guard let lease else { return .succeeded }
        let result = audioOwnership.finish(lease, clearCallRoute: clearCallRoute)
        let prior = withLock { unresolvedCleanupAudio }
        let priorStillUnknown = prior.map { audioOwnership.resultForRetiredOwner("call:" + $0.owner) == .unknown } ?? false
        withLock {
            admission.cleanupUnknown = result == .unknown
            if result == .unknown {
                if prior == nil || prior === admission || !priorStillUnknown { unresolvedCleanupAudio = admission }
            } else if unresolvedCleanupAudio === admission {
                unresolvedCleanupAudio = nil
            }
        }
        return result
    }

    func markAudioActive(owner: String) {
        guard let lease = withLock({ () -> NqrbAudioOwnership.Lease? in
            guard (callSceneForeground || voipMediaAdmission(owner)), let audio = activeAudio, audio.owner == owner, audio.phase == .active,
                  !audio.terminal, !audio.interrupted else { return nil }
            audio.markedActive = true
            return audio.lease
        }) else { return }
        DispatchQueue.main.async { [weak self] in self?.emitAudioSnapshot(owner: owner, lease: lease) }
    }

    func requestAudioRoute(
        owner: String,
        route: String,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        let once = NativeCompletion(completion)
        withLock {
        let submittedScene = audioSceneVersion
        let admission = matchingAudio(owner)
        DispatchQueue.main.async { [weak self] in
            guard let self, let admission, let lease = admission.lease,
                  self.withLock({ self.callSceneForeground && self.audioSceneVersion == submittedScene }),
                  self.isCurrentAudio(owner: owner, lease: lease) else { return once.fail() }
            do {
                try audioOwnership.setRoute(route, for: lease)
                let snapshot = audioSnapshot()
                let payload = try encode(snapshot)
                guard self.withLock({ self.callSceneForeground && self.audioSceneVersion == submittedScene }),
                      isCurrentAudio(owner: owner, lease: lease) else { return once.fail() }
                once.succeed(payload)
                emitAudioSnapshot(owner: owner, lease: lease)
            } catch {
                once.fail()
            }
        }
        }
    }

    func endAudio(
        owner: String,
        completion: @escaping (NqrbIosNativeOperationResult) -> Void
    ) {
        retireAudioStart(owner: owner, attemptId: nil, completion: completion)
    }

    func endAudioAttempt(owner: String, attemptId: String,
                         completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        retireAudioStart(owner: owner, attemptId: attemptId, completion: completion)
    }

    private func retireAudioStart(owner: String, attemptId: String?,
                                   completion: @escaping (NqrbIosNativeOperationResult) -> Void) {
        let once = NativeCompletion(completion)
        withLock {
        // An old attempt must never select a replacement with the same owner.
        // Search every retained slot, including actual unresolved lease debt.
        let admission = [pendingAudio, configuringAudio, activeAudio, unresolvedCleanupAudio, terminalAudio]
            .compactMap { $0 }.first { $0.owner == owner && (attemptId == nil || $0.attemptId == attemptId) }
        admission?.terminal = true
        admission?.startEligible = nil
        DispatchQueue.main.async { [weak self] in
            guard let self else { return once.fail() }
            guard let admission else {
                if audioOwnership.resultForRetiredOwner("call:" + owner) == .unknown { once.fail() } else { once.succeed() }
                return
            }
            let result = finishAudioAdmission(admission, clearCallRoute: true)
            // An empty ticket is not activation debt, but cannot truthfully
            // report success while this same owner's real debt is unresolved.
            if result == .succeeded, audioOwnership.resultForRetiredOwner("call:" + owner) != .unknown {
                once.succeed()
            } else { once.fail() }
        }
        }
    }

    // Tracks true global publication/removal transitions from BEFORE the first
    // fence until SDK close returns. No SDK work or wait under registration gate.
    private func diagnosticTransition<T>(_ work: () -> T) -> T {
        diagnosticRegistrationGate.lock(); diagnosticTransitions += 1; diagnosticRegistrationGate.unlock()
        defer {
            diagnosticRegistrationGate.lock()
            diagnosticTransitions -= 1
            if diagnosticTransitions == 0 { registerAudioDiagnosticsUnderGate() }
            diagnosticRegistrationGate.unlock()
        }
        return work()
    }
    private func registerAudioDiagnostics() {
        diagnosticRegistrationGate.lock()
        if diagnosticTransitions == 0 { registerAudioDiagnosticsUnderGate() }
        diagnosticRegistrationGate.unlock()
    }
    private func registerAudioDiagnosticsUnderGate() {
        let candidate = withLock { () -> (NqrbWebRTCPeer, AudioAdmission, NqrbAudioOwnership.Lease, UInt64)? in
            guard audioDiagnosticsAllowed, !diagnosticMediaRevoked, let peer = media, let admission = mediaAudio,
                  admission.peer === peer, activeAudio === admission, admission.phase == .active, !admission.terminal,
                  let lease = admission.lease, admission.diagnosticRevocation == diagnosticRevocation,
                  configuringAudio == nil || configuringAudio === admission else { return nil }
            return (peer, admission, lease, diagnosticRevocation)
        }
        guard let (peer, admission, lease, revocation) = candidate else { return }
        registeredDiagnosticPeer = peer; registeredDiagnosticAudio = admission
        peer.startAudioDiagnostics { [weak self, weak peer, weak admission] in
            guard let self, let peer, let admission else { return false }
            return self.withLock {
                self.audioDiagnosticsAllowed && !self.diagnosticMediaRevoked && self.media === peer &&
                self.mediaAudio === admission && admission.peer === peer && self.activeAudio === admission &&
                admission.phase == .active && !admission.terminal && admission.lease === lease &&
                admission.diagnosticRevocation == revocation && self.diagnosticRevocation == revocation &&
                (self.configuringAudio == nil || self.configuringAudio === admission)
            }
        }
    }

    private func register(connection: HubConnection, generation: Int64) async {
        for handler in NqrbCallingWire.handlers {
            await handler.install(connection) { [weak self, weak connection] name, payload in
                guard let self, let connection, isCurrent(connection, generation: generation) else { return }
                currentSink()?.onSignalREvent(name: name, payloadJson: payload, connectionGeneration: generation)
            }
        }
        await connection.onClosed { [weak self, weak connection] _ in
            guard let self, let connection else { return }
            connectionClosed(connection, generation: generation)
        }
    }

    private func handle(peerEvent: NqrbWebRTCPeer.Event, generation: Int64) {
        guard let peer = withLock({ media?.generation == generation ? media : nil }) else { return }
        // SDK delegates can arrive while SDK configuration is locked. Never let
        // a Kotlin callback synchronously hop back to main from that thread.
        DispatchQueue.main.async { [weak self, weak peer] in
            guard let self, let peer, self.withLock({ self.media === peer && peer.generation == generation }) else { return }
            switch peerEvent {
            case let .candidate(value):
                self.currentSink()?.onPeerIceCandidate(
                    candidate: value.sdp,
                    sdpMid: value.sdpMid,
                    sdpMLineIndex: Int32(value.sdpMLineIndex),
                    mediaGeneration: generation
                )
            case let .state(value):
                self.currentSink()?.onPeerState(state: value, mediaGeneration: generation)
            }
        }
    }

    @objc private func audioRouteChanged() {
        guard let identity = withLock({ activeAudio.flatMap { admission in admission.lease.map { ($0, admission.owner) } } }) else { return }
        DispatchQueue.main.async { [weak self] in
            self?.emitAudioSnapshot(owner: identity.1, lease: identity.0)
        }
    }

    @objc private func audioInterrupted(_ notification: Notification) {
        guard
            let raw = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
            AVAudioSession.InterruptionType(rawValue: raw) == .began
        else { return }
        let identity = withLock { () -> AudioAdmission? in
            guard let admission = configuringAudio ?? activeAudio,
                  !admission.terminal, !admission.interrupted, admission.phase != .retired else { return nil }
            admission.interrupted = true
            if admission.phase == .activating {
                admission.terminal = true
                admission.startEligible = nil
            }
            return admission
        }
        guard let identity else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, let lease = identity.lease, self.isCurrentAudio(owner: identity.owner, lease: lease) else { return }
            self.currentSink()?.onAudioAction(owner: identity.owner, action: "end", value: nil)
        }
    }

    private func isCurrentAudio(owner: String, lease: NqrbAudioOwnership.Lease) -> Bool {
        audioOwnership.owns(lease) && withLock {
            activeAudio?.owner == owner && activeAudio?.lease === lease && activeAudio?.terminal == false && activeAudio?.phase == .active
        }
    }
    private func emitAudioSnapshot(owner: String, lease: NqrbAudioOwnership.Lease) {
        guard isCurrentAudio(owner: owner, lease: lease) else { return }
        let snapshot = audioSnapshot()
        guard isCurrentAudio(owner: owner, lease: lease) else { return }
        currentSink()?.onAudioAction(owner: owner, action: "route", value: snapshot.route)
        guard isCurrentAudio(owner: owner, lease: lease) else { return }
        currentSink()?.onAudioAction(owner: owner, action: "availableRoutes", value: snapshot.availableRoutes.joined(separator: ","))
    }

    private func audioSnapshot() -> AudioSnapshotDto {
        let current = audioSession.currentRoute.outputs.first.map(audioRoute) ?? "system"
        var available = Set((audioSession.availableInputs ?? []).map(audioRoute))
        available.insert("speaker")
        available.insert("earpiece")
        return AudioSnapshotDto(route: current, availableRoutes: available.sorted())
    }

    private func audioRoute(_ port: AVAudioSessionPortDescription) -> String {
        switch port.portType {
        case .builtInReceiver, .builtInMic: return "earpiece"
        case .builtInSpeaker: return "speaker"
        case .headphones, .headsetMic, .lineOut: return "wiredheadset"
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE: return "bluetooth"
        default: return "system"
        }
    }

    private func currentSink() -> NqrbIosCallingEventSink? { withLock { eventSink } }
    private func currentConnection(generation: Int64) -> HubConnection? {
        withLock { activeConnectionGeneration == generation ? connections[generation] : nil }
    }
    private func isCurrent(_ value: HubConnection, generation: Int64) -> Bool {
        withLock { activeConnectionGeneration == generation && connections[generation] === value }
    }
    private func invalidateConnection(_ generation: Int64) {
        let stale = withLock { () -> HubConnection? in
            invalidatedThroughGeneration = max(invalidatedThroughGeneration, generation)
            newestConnectionGeneration = max(newestConnectionGeneration, generation)
            if activeConnectionGeneration == generation { activeConnectionGeneration = -1 }
            return connections[generation]
        }
        guard let stale else { return }
        if outgoingStart.quarantine(generation: generation) { return }
        Task { [weak self] in
            await stale.stop()
            self?.removeConnection(stale, generation: generation)
        }
    }
    private func connectionClosed(_ value: HubConnection, generation: Int64) {
        let wasActive = withLock { () -> Bool in
            guard connections[generation] === value else { return false }
            connections[generation] = nil
            guard activeConnectionGeneration == generation else { return false }
            activeConnectionGeneration = -1
            return true
        }
        _ = outgoingStart.quarantine(generation: generation)
        if wasActive { currentSink()?.onSignalRClosed(connectionGeneration: generation) }
    }
    private func removeConnection(_ value: HubConnection, generation: Int64) {
        withLock {
            if connections[generation] === value { connections[generation] = nil }
            if activeConnectionGeneration == generation { activeConnectionGeneration = -1 }
        }
    }
    private func quarantineConnection(_ value: HubConnection, generation: Int64) {
        withLock {
            guard connections[generation] === value else { return }
            invalidatedThroughGeneration = max(invalidatedThroughGeneration, generation)
            if activeConnectionGeneration == generation { activeConnectionGeneration = -1 }
        }
    }
    private func encode<T: Encodable>(_ value: T) throws -> String {
        guard let result = String(data: try encoder.encode(value), encoding: .utf8) else { throw NativeError.encoding }
        return result
    }
    private func decode<T: Decodable>(_ type: T.Type, _ value: String?) throws -> T {
        guard let value, let data = value.data(using: .utf8) else { throw NativeError.encoding }
        return try decoder.decode(type, from: data)
    }
    private func timeoutTask(
        _ completion: NativeCompletion,
        phase: NqrbSafeDiagnostics.Phase = .audio,
        onTimeout: @escaping @Sendable () -> Void = {}
    ) -> Task<Void, Never> {
        Task {
            try? await Task.sleep(for: .seconds(7))
            guard !Task.isCancelled else { return }
            NqrbSafeDiagnostics.record(phase, error: NSError(domain: NSURLErrorDomain, code: NSURLErrorTimedOut))
            onTimeout()
            completion.fail()
        }
    }
    @discardableResult private func withLock<T>(_ work: () -> T) -> T {
        lock.lock(); defer { lock.unlock() }
        return work()
    }
}

final class NativeCompletion: @unchecked Sendable {
    private let lock = NSLock()
    private var completion: ((NqrbIosNativeOperationResult) -> Void)?
    init(_ completion: @escaping (NqrbIosNativeOperationResult) -> Void) { self.completion = completion }
    func succeed(_ payload: String? = nil) { finish(.success, payload) }
    func fail() { finish(.failed, nil) }
    func cancel() { finish(.cancelled, nil) }
    private func finish(_ status: NqrbIosNativeOperationStatus, _ payload: String?) {
        lock.lock()
        let callback = completion
        completion = nil
        lock.unlock()
        callback?(NqrbIosNativeOperationResult(status: status, payloadJson: payload))
    }
}

private final class NqrbWebRTCPeer: NSObject, RTCPeerConnectionDelegate, @unchecked Sendable {
    enum Event { case candidate(RTCIceCandidate); case state(String) }
    let generation: Int64
    private let operationGate = AsyncSerialGate()
    private let stateLock = NSLock()
    private let factory: RTCPeerConnectionFactory
    private let peer: RTCPeerConnection
    private let audioSource: RTCAudioSource
    private let audioTrack: RTCAudioTrack
#if DEBUG
    private var diagnosticSender: RTCRtpSender?
#endif
    private let event: (Event) -> Void
    private var pendingCandidates: [RTCIceCandidate] = []
    private var remoteDescriptionReady = false
    private var closed = false

    init?(configuration: NativeIceConfigurationDto, generation: Int64, event: @escaping (Event) -> Void) {
        self.generation = generation
        self.event = event
        RTCInitializeSSL()
        let factory = RTCPeerConnectionFactory(
            encoderFactory: RTCDefaultVideoEncoderFactory(),
            decoderFactory: RTCDefaultVideoDecoderFactory()
        )
        let mediaConstraints = RTCMediaConstraints(
            mandatoryConstraints: [
                "googEchoCancellation": "true",
                "googNoiseSuppression": "true",
                "googAutoGainControl": "true",
            ],
            optionalConstraints: nil
        )
        let audioSource = factory.audioSource(with: mediaConstraints)
        let audioTrack = factory.audioTrack(with: audioSource, trackId: "nqrb-audio-\(generation)")
        let rtcConfiguration = RTCConfiguration()
        rtcConfiguration.sdpSemantics = .unifiedPlan
        rtcConfiguration.bundlePolicy = .maxBundle
        rtcConfiguration.rtcpMuxPolicy = .require
        rtcConfiguration.iceTransportPolicy = configuration.relayOnly ? .relay : .all
        rtcConfiguration.iceServers = configuration.servers.map {
            RTCIceServer(urlStrings: $0.urls, username: $0.username, credential: $0.credential)
        }
        guard let peer = factory.peerConnection(
            with: rtcConfiguration,
            constraints: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil),
            delegate: nil
        ) else { return nil }
        self.factory = factory
        self.audioSource = audioSource
        self.audioTrack = audioTrack
        self.peer = peer
        super.init()
        peer.delegate = self
#if DEBUG
        diagnosticSender = peer.add(audioTrack, streamIds: ["nqrb-voice"])
#else
        peer.add(audioTrack, streamIds: ["nqrb-voice"])
#endif
    }

    func startAudioDiagnostics(owned: @escaping () -> Bool) {
#if DEBUG
        NqrbAudioDiagnostics.sampler?.activate(self) { [weak self] in
            guard let self, self.withStateLock({ !self.closed }) else { return false }
            return owned()
        }
#endif
    }

    func ownsBackgroundMedia() -> Bool {
        withStateLock { !closed && remoteDescriptionReady }
    }

    func stopAudioDiagnostics() {
#if DEBUG
        NqrbAudioDiagnostics.sampler?.stop(self)
#endif
    }

#if DEBUG
    func requestAudioDiagnostics(_ completion: @escaping (RTCStatisticsReport) -> Void) {
        peer.statistics(completionHandler: completion)
    }

    func audioDiagnosticSnapshot() -> [String: Any] {
        let senderTrack = diagnosticSender?.track
        let receivers = peer.receivers.compactMap { $0.track }.filter { $0.kind == "audio" }
        let transceivers = peer.transceivers.filter { $0.mediaType == .audio }
        var direction = RTCRtpTransceiverDirection.inactive
        let knownDirection = transceivers.count == 1 && transceivers[0].currentDirection(&direction)
        let directionName: String
        switch knownDirection ? direction : nil {
        case .sendRecv?: directionName = "send_recv"
        case .sendOnly?: directionName = "send_only"
        case .recvOnly?: directionName = "recv_only"
        case .inactive?: directionName = "inactive"
        case .stopped?: directionName = "stopped"
        default: directionName = "unknown"
        }
        var row = NqrbAudioDiagnosticFields.session(AVAudioSession.sharedInstance())
        row["sender_present"] = diagnosticSender != nil
        row["local_enabled"] = senderTrack.map { $0.isEnabled } as Any? ?? NSNull()
        row["receiver_enabled"] = receivers.count == 1 ? receivers[0].isEnabled as Any : NSNull()
        row["direction"] = directionName
        return row
    }
#endif

    func createOffer() async throws -> String {
        try await serialized {
            try self.requireOpen()
            let value = try await self.createDescription(offer: true)
            try self.requireOpen()
            try await self.setLocalDescription(value)
            try self.requireOpen()
            return value.sdp
        }
    }

    func acceptOfferAndCreateAnswer(_ sdp: String) async throws -> String {
        try await serialized {
            try self.requireOpen()
            try await self.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: sdp))
            try self.requireOpen()
            let value = try await self.createDescription(offer: false)
            try self.requireOpen()
            try await self.setLocalDescription(value)
            try self.requireOpen()
            return value.sdp
        }
    }

    func acceptAnswer(_ sdp: String) async throws {
        try await serialized {
            try self.requireOpen()
            try await self.setRemoteDescription(RTCSessionDescription(type: .answer, sdp: sdp))
            try self.requireOpen()
        }
    }

    func addIceCandidate(_ value: CandidateOnlyDto) async throws {
        try await serialized {
            try self.requireOpen()
            let candidate = RTCIceCandidate(
                sdp: value.candidate,
                sdpMLineIndex: Int32(value.sdpMLineIndex),
                sdpMid: value.sdpMid
            )
            let addNow = self.withStateLock { () -> Bool in
                guard !self.closed else { return false }
                if self.remoteDescriptionReady { return true }
                self.pendingCandidates.append(candidate)
                return false
            }
            if addNow { try await self.addCandidate(candidate) }
            try self.requireOpen()
        }
    }

    func setMuted(_ muted: Bool) {
        guard withStateLock({ !self.closed }) else { return }
        audioTrack.isEnabled = !muted
    }

    func close() {
        let shouldClose = NqrbAudioDiagnostics.fence {
            stopAudioDiagnostics()
            return withStateLock { () -> Bool in
                guard !self.closed else { return false }
                self.closed = true
                self.remoteDescriptionReady = false
                self.pendingCandidates.removeAll()
                return true
            }
        }
        guard shouldClose else { return }
        audioTrack.isEnabled = false
        peer.close()
        event(.state("closed"))
    }

    private func serialized<T>(_ operation: () async throws -> T) async throws -> T {
        await operationGate.acquire()
        do {
            let value = try await operation()
            await operationGate.release()
            return value
        } catch {
            await operationGate.release()
            throw error
        }
    }

    private func requireOpen() throws {
        if withStateLock({ self.closed }) { throw NativeError.closed }
    }

    private func createDescription(offer: Bool) async throws -> RTCSessionDescription {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<RTCSessionDescription, Error>) in
            let constraints = RTCMediaConstraints(
                mandatoryConstraints: ["OfferToReceiveAudio": "true"],
                optionalConstraints: nil
            )
            let completion: @Sendable (RTCSessionDescription?, Error?) -> Void = { description, error in
                if let error { continuation.resume(throwing: error) }
                else if let description { continuation.resume(returning: description) }
                else { continuation.resume(throwing: NativeError.missingResult) }
            }
            if offer { peer.offer(for: constraints, completionHandler: completion) }
            else { peer.answer(for: constraints, completionHandler: completion) }
        }
    }

    private func setLocalDescription(_ description: RTCSessionDescription) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            peer.setLocalDescription(description) { error in
                if let error { continuation.resume(throwing: error) }
                else { continuation.resume(returning: ()) }
            }
        }
        try requireOpen()
    }

    private func setRemoteDescription(_ description: RTCSessionDescription) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            peer.setRemoteDescription(description) { error in
                if let error { continuation.resume(throwing: error) }
                else { continuation.resume(returning: ()) }
            }
        }
        let pending = try withStateLock { () throws -> [RTCIceCandidate] in
            guard !self.closed else { throw NativeError.closed }
            self.remoteDescriptionReady = true
            let values = self.pendingCandidates
            self.pendingCandidates.removeAll()
            return values
        }
        for candidate in pending { try await addCandidate(candidate) }
        try requireOpen()
    }

    private func addCandidate(_ candidate: RTCIceCandidate) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            peer.add(candidate) { error in
                if let error { continuation.resume(throwing: error) }
                else { continuation.resume(returning: ()) }
            }
        }
        try requireOpen()
    }

    @discardableResult private func withStateLock<T>(_ work: () throws -> T) rethrows -> T {
        stateLock.lock()
        defer { stateLock.unlock() }
        return try work()
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        guard withStateLock({ !self.closed }) else { return }
        event(.candidate(candidate))
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
        let value: String
        switch newState {
        case .new: value = "new"
        case .connecting: value = "connecting"
        case .connected: value = "connected"
        case .disconnected: value = "disconnected"
        case .failed: value = "failed"
        case .closed: value = "closed"
        @unknown default: value = "failed"
        }
        guard withStateLock({ !self.closed || value == "closed" }) else { return }
        event(.state(value))
    }
}

// Invalidate on both sides of host publication/removal. Work (including host/peer
// locks) runs OUTSIDE diagnostic authority; lifecycle never waits for the worker.
private enum NqrbAudioDiagnostics {
#if DEBUG
    static let sampler: NqrbAudioDiagnosticSampler? =
        ProcessInfo.processInfo.environment["NQRB_AUDIO_DIAGNOSTICS"] == "1" ? .init() : nil
#endif
    static func fence<T>(_ work: () -> T) -> T {
#if DEBUG
        sampler?.retireAll()
        defer { sampler?.retireAll() }
#endif
        return work()
    }
}

#if DEBUG
// BEGIN AUDIO DIAGNOSTIC PURE HELPERS (also extracted verbatim for focused tests).
private struct NqrbAudioDiagnosticBudget {
    private(set) var start: TimeInterval?
    private(set) var rows = 0
    private var lastRequest: TimeInterval?
    private var inFlight: (token: Int, started: TimeInterval)?
    private var sequence = 0
    private(set) var stopped = false

    mutating func disable() { stopped = true }

    mutating func activate(now: TimeInterval) {
        if start == nil { start = now }
    }
    mutating func isOpen(now: TimeInterval) -> Bool {
        guard let start, now.isFinite, now >= start, now - start < 60,
              rows < 60, !stopped else { return false }
        if let inFlight, now - inFlight.started >= 3 { stopped = true; return false }
        return true
    }
    mutating func claim(now: TimeInterval) -> Int? {
        guard isOpen(now: now), inFlight == nil,
              lastRequest.map({ now - $0 >= 1 }) ?? true else { return nil }
        sequence += 1
        lastRequest = now
        inFlight = (sequence, now)
        return sequence
    }
    mutating func finish(token: Int, now: TimeInterval) -> Bool {
        guard isOpen(now: now), inFlight?.token == token else { return false }
        inFlight = nil
        return true
    }
    mutating func takeRow(now: TimeInterval) -> Bool {
        guard isOpen(now: now) else { return false }
        rows += 1
        return true
    }
}

private enum NqrbAudioDiagnosticFields {
    struct Record {
        let type: String
        let values: [String: NSObject]
    }
    static func number(_ value: Any?) -> Any {
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
              number.doubleValue.isFinite, number.doubleValue >= 0 else { return NSNull() }
        return number
    }
    static func stats(_ records: [String: Record]) -> [String: Any] {
        func audio(_ record: Record) -> Bool {
            let kind = record.values["kind"] as? String
            let media = record.values["mediaType"] as? String
            return (kind == "audio" || media == "audio") &&
                (kind == nil || kind == "audio") && (media == nil || media == "audio")
        }
        func unique(_ type: String) -> Record? {
            let matches = records.values.filter { $0.type == type && audio($0) }
            return matches.count == 1 ? matches[0] : nil
        }
        let outbound = unique("outbound-rtp")
        let inbound = unique("inbound-rtp")
        // Only the unique audio sender's referenced source can supply capture energy.
        let source = (outbound?.values["mediaSourceId"] as? String).flatMap { records[$0] }
        let audioSource = source.flatMap { $0.type == "media-source" && audio($0) ? $0 : nil }
        var row: [String: Any] = [:]
        for (prefix, record, fields) in [
            ("out", outbound, ["packetsSent", "bytesSent"]),
            ("source", audioSource, ["audioLevel", "totalAudioEnergy", "totalSamplesDuration"]),
            ("in", inbound, ["packetsReceived", "bytesReceived", "totalAudioEnergy", "audioLevel",
                             "totalSamplesDuration", "totalSamplesReceived", "concealedSamples"])
        ] {
            for field in fields { row[prefix + "_" + field] = number(record?.values[field]) }
        }
        return row
    }
    static func normalized(_ value: String, allowed: [String: String]) -> String {
        allowed[value] ?? "unknown"
    }
    static func line(_ row: [String: Any]) -> String? {
        // Fixed compact wire keys keep ordinary rows within Darwin's 512-byte
        // PIPE_BUF. Oversized rows fail closed at the endpoint; never truncate.
        let keys = [
            "out_packetsSent": "op", "out_bytesSent": "ob",
            "source_audioLevel": "sl", "source_totalAudioEnergy": "se", "source_totalSamplesDuration": "sd",
            "in_packetsReceived": "ip", "in_bytesReceived": "ib", "in_totalAudioEnergy": "ie",
            "in_audioLevel": "il", "in_totalSamplesDuration": "id", "in_totalSamplesReceived": "is",
            "in_concealedSamples": "ic", "category": "cat", "mode": "mode", "input_available": "ia",
            "input_channels": "ich", "output_channels": "och", "sample_rate": "hz", "output_volume": "vol",
            "input_route": "ir", "output_route": "or", "sender_present": "sp", "local_enabled": "le",
            "receiver_enabled": "re", "direction": "dir", "generation": "generation",
            "sequence": "sequence", "elapsed_ms": "ms"
        ]
        var wire: [String: Any] = [:]
        for (key, alias) in keys { if let value = row[key] { wire[alias] = value } }
        guard JSONSerialization.isValidJSONObject(wire),
              let data = try? JSONSerialization.data(withJSONObject: wire, options: [.sortedKeys]),
              let json = String(data: data, encoding: .utf8) else { return nil }
        return "NQRB_AUDIO_DIAG " + json + "\n"
    }
}
// END AUDIO DIAGNOSTIC PURE HELPERS.

private extension NqrbAudioDiagnosticFields {
    static func session(_ session: AVAudioSession) -> [String: Any] {
        func port(_ ports: [AVAudioSessionPortDescription]) -> String {
            guard ports.count == 1 else { return "unknown" }
            return normalized(ports[0].portType.rawValue, allowed: [
                AVAudioSession.Port.builtInMic.rawValue: "built_in_mic",
                AVAudioSession.Port.builtInReceiver.rawValue: "built_in_receiver",
                AVAudioSession.Port.builtInSpeaker.rawValue: "built_in_speaker",
                AVAudioSession.Port.headphones.rawValue: "headphones",
                AVAudioSession.Port.headsetMic.rawValue: "headset_mic",
                AVAudioSession.Port.bluetoothHFP.rawValue: "bluetooth_hfp",
                AVAudioSession.Port.bluetoothA2DP.rawValue: "bluetooth_a2dp",
                AVAudioSession.Port.bluetoothLE.rawValue: "bluetooth_le",
                AVAudioSession.Port.usbAudio.rawValue: "usb_audio",
                AVAudioSession.Port.airPlay.rawValue: "airplay"
            ])
        }
        return [
            "category": normalized(session.category.rawValue, allowed: [
                AVAudioSession.Category.playAndRecord.rawValue: "play_and_record",
                AVAudioSession.Category.playback.rawValue: "playback",
                AVAudioSession.Category.record.rawValue: "record",
                AVAudioSession.Category.ambient.rawValue: "ambient",
                AVAudioSession.Category.soloAmbient.rawValue: "solo_ambient",
                AVAudioSession.Category.multiRoute.rawValue: "multi_route"
            ]),
            "mode": normalized(session.mode.rawValue, allowed: [
                AVAudioSession.Mode.default.rawValue: "default",
                AVAudioSession.Mode.voiceChat.rawValue: "voice_chat",
                AVAudioSession.Mode.videoChat.rawValue: "video_chat",
                AVAudioSession.Mode.measurement.rawValue: "measurement",
                AVAudioSession.Mode.spokenAudio.rawValue: "spoken_audio"
            ]),
            "input_available": session.isInputAvailable,
            "input_channels": number(session.inputNumberOfChannels),
            "output_channels": number(session.outputNumberOfChannels),
            "sample_rate": number(session.sampleRate),
            "output_volume": number(session.outputVolume),
            "input_route": port(session.currentRoute.inputs),
            "output_route": port(session.currentRoute.outputs)
        ]
    }
}

// Only FIFO and local stream socket endpoints have a proven nonblocking path.
// No stdio, files, terminal, retries, pending output buffer, or blocking fallback.
private final class NqrbAudioDiagnosticOutput {
    private let descriptor: Int32
    private let socket: Bool
    private let limit: Int
    private var failed = false

    init?(descriptor source: Int32 = STDOUT_FILENO) {
        let fd = dup(source)
        guard fd >= 0 else { return nil }
        var info = stat()
        guard fstat(fd, &info) == 0 else { close(fd); return nil }
        let kind = info.st_mode & S_IFMT
        if kind == S_IFIFO {
            let flags = fcntl(fd, F_GETFL)
            let atomic = fpathconf(fd, _PC_PIPE_BUF)
            // dup shares file-status flags with stdout. This DELIBERATELY changes
            // stdout to nonblocking only in the explicitly opted-in DEBUG process.
            guard flags >= 0, flags & O_ACCMODE != O_RDONLY, atomic > 0,
                  fcntl(fd, F_SETNOSIGPIPE, 1) == 0,
                  fcntl(fd, F_GETNOSIGPIPE) == 1,
                  fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0 else { close(fd); return nil }
            socket = false
            limit = min(Int(atomic), 4096)
        } else if kind == S_IFSOCK {
            let flags = fcntl(fd, F_GETFL)
            var type: Int32 = 0
            var size = socklen_t(MemoryLayout<Int32>.size)
            var address = sockaddr()
            var addressSize = socklen_t(MemoryLayout<sockaddr>.size)
            var yes: Int32 = 1
            // Also set shared O_NONBLOCK: MSG_DONTWAIT alone is insufficient on
            // the validated Darwin local-stream short-write path. As with FIFO,
            // this is a deliberate opt-in change to the process stdout flags.
            guard flags >= 0,
                  getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &size) == 0, type == SOCK_STREAM,
                  getsockname(fd, &address, &addressSize) == 0, address.sa_family == AF_UNIX,
                  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size)) == 0,
                  fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0
            else { close(fd); return nil }
            socket = true
            limit = 4096
        } else { close(fd); return nil }
        descriptor = fd
    }
    deinit { close(descriptor) }

    func tryEmit(_ line: String) -> Bool {
        guard !failed else { return false }
        let bytes = Array(line.utf8)
        guard bytes.count <= limit, line.hasPrefix("NQRB_AUDIO_DIAG "), line.hasSuffix("\n") else {
            failed = true
            return false
        }
        // Guard against a changed shared stdout mode; no fallback if unsupported.
        let flags = fcntl(descriptor, F_GETFL)
        guard flags >= 0, flags & O_NONBLOCK != 0 else { failed = true; return false }
        let count = bytes.withUnsafeBytes { buffer in
            socket ? send(descriptor, buffer.baseAddress, buffer.count, MSG_DONTWAIT)
                   : write(descriptor, buffer.baseAddress, buffer.count)
        }
        // EAGAIN/EPIPE/EINTR/short writes all permanently fail closed, without retry.
        failed = count != bytes.count
        return !failed
    }
}

private final class NqrbAudioDiagnosticSampler: @unchecked Sendable {
    private struct Lease {
        let epoch: UInt64
        weak var peer: NqrbWebRTCPeer?
        let owned: () -> Bool
    }
    private final class Operation {
        let token: Int
        let lease: Lease
        var requestReturned = false
        var completionAccepted = false
        var completionFinished = false
        init(token: Int, lease: Lease) { self.token = token; self.lease = lease }
    }
    private let gate = NSLock()
    private let worker = DispatchQueue(label: "nqrb.audio.diagnostics.worker")
    private let watchdog = DispatchQueue(label: "nqrb.audio.diagnostics.watchdog")
    private let timer: DispatchSourceTimer
    private var budget = NqrbAudioDiagnosticBudget()
    private weak var peer: NqrbWebRTCPeer?
    private var owned: (() -> Bool)?
    private var epoch: UInt64 = 0
    private var operation: Operation?
    // Only touched by the single worker, never lifecycle/control.
    private lazy var output = NqrbAudioDiagnosticOutput()

    init() {
        timer = DispatchSource.makeTimerSource(queue: watchdog)
        timer.schedule(deadline: .now() + 1, repeating: 0.25)
        timer.setEventHandler { [weak self] in self?.sample() }
        timer.resume()
    }
    deinit { timer.cancel() }

    // Only short authority/budget/reservation operations belong inside this gate.
    private func control<T>(_ work: () -> T) -> T {
        gate.lock(); defer { gate.unlock() }
        return work()
    }
    func retireAll() { control { retire() } }
    func stop(_ peer: NqrbWebRTCPeer) {
        control {
            // Retirement before first publication must also invalidate activation.
            // A late stop for an old peer cannot revoke a published replacement.
            if self.peer == nil || self.peer === peer { retire() }
        }
    }
    private func retire() {
        epoch &+= 1
        peer = nil
        owned = nil
        // The process window and outstanding operation survive every retirement.
    }
    private func disable() { budget.disable(); retire() }

    func activate(_ peer: NqrbWebRTCPeer, owned: @escaping () -> Bool) {
        let before = control { (epoch, self.peer) }
        guard owned() else { return } // arbitrary external proof runs outside gate
        let now = ProcessInfo.processInfo.systemUptime
        control {
            guard epoch == before.0, self.peer === before.1 else { return }
            budget.activate(now: now) // first actual owned activation, never reset
            guard budget.isOpen(now: now) else { return }
            epoch &+= 1
            self.peer = peer
            self.owned = owned
        }
    }
    private func current(_ lease: Lease) -> Bool {
        epoch == lease.epoch && lease.peer != nil && peer === lease.peer
    }
    private func valid(_ op: Operation, now: TimeInterval) -> Bool {
        operation === op && current(op.lease) && budget.isOpen(now: now)
    }
    private func prove(_ op: Operation) -> Bool {
        let before = ProcessInfo.processInfo.systemUptime
        guard control({ valid(op, now: before) }) else { return false }
        let owns = op.lease.owned()
        let after = ProcessInfo.processInfo.systemUptime
        return control {
            guard valid(op, now: after) else { return false }
            if !owns { retire(); return false }
            return true
        }
    }
    private func sample() {
        let now = ProcessInfo.processInfo.systemUptime
        let op: Operation? = control {
            guard budget.isOpen(now: now) else {
                if budget.start != nil { retire() }
                return nil
            }
            guard operation == nil, let peer, let owned, let token = budget.claim(now: now) else { return nil }
            let op = Operation(token: token, lease: Lease(epoch: epoch, peer: peer, owned: owned))
            operation = op
            return op
        }
        guard let op else { return }
        // Independent of the worker, even if SDK, getters, or proof callbacks block.
        watchdog.asyncAfter(deadline: .now() + 3) { [weak self, weak op] in
            guard let self, let op else { return }
            self.control { if self.operation === op { self.disable() } }
        }
        worker.async { [weak self] in self?.request(op) }
    }
    private func request(_ op: Operation) {
        guard let peer = op.lease.peer, prove(op) else {
            complete(op, requestReturned: true, completionFinished: true)
            return
        }
        peer.requestAudioDiagnostics { [weak self] report in
            guard let self else { return }
            let accepted = self.control {
                guard self.operation === op, !op.completionAccepted else { return false }
                op.completionAccepted = true
                return true
            }
            guard accepted else { return }
            // At most one completion is enqueued, and the reservation remains held
            // through BOTH SDK return and all getters/mapping/nonblocking output.
            self.worker.async { [weak self] in self?.collect(report, op: op) }
        }
        complete(op, requestReturned: true)
    }
    private func complete(_ op: Operation, requestReturned: Bool = false, completionFinished: Bool = false) {
        let now = ProcessInfo.processInfo.systemUptime
        control {
            guard operation === op else { return }
            op.requestReturned = op.requestReturned || requestReturned
            op.completionFinished = op.completionFinished || completionFinished
            if op.requestReturned && op.completionFinished {
                _ = budget.finish(token: op.token, now: now)
                operation = nil // only this operation; never retire a replacement
            }
        }
    }
    private func collect(_ report: RTCStatisticsReport, op: Operation) {
        defer { complete(op, completionFinished: true) }
        guard let peer = op.lease.peer, prove(op) else { return }
        let records = report.statistics.mapValues {
            NqrbAudioDiagnosticFields.Record(type: $0.type, values: $0.values)
        }
        var row = NqrbAudioDiagnosticFields.stats(records)
        row.merge(peer.audioDiagnosticSnapshot()) { _, value in value }
        // Reentrant getters/mappers and proof callbacks cannot refresh an old lease.
        guard prove(op) else { return }
        let now = ProcessInfo.processInfo.systemUptime
        let metadata = control { (budget.rows + 1, budget.start ?? now) }
        row["generation"] = NqrbAudioDiagnosticFields.number(peer.generation)
        row["sequence"] = metadata.0
        row["elapsed_ms"] = (now - metadata.1) * 1000
        guard let line = NqrbAudioDiagnosticFields.line(row), let output else {
            control { if operation === op && current(op.lease) { disable() } }; return
        }
        guard prove(op) else { return }
        let admissionTime = ProcessInfo.processInfo.systemUptime
        let admitted = control { valid(op, now: admissionTime) && budget.takeRow(now: admissionTime) }
        // Emission linearizes at admission: prior retirement prevents the write.
        // A row already admitted gets ONE bounded nonblocking syscall, with no
        // host/peer/control lock held and no lifecycle wait or later output queue.
        if admitted && !output.tryEmit(line) {
            control { if operation === op && current(op.lease) { disable() } }
        }
    }
}
#endif

private actor AsyncSerialGate {
    private var acquired = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func acquire() async {
        if !acquired {
            acquired = true
            return
        }
        await withCheckedContinuation { waiters.append($0) }
    }

    func release() {
        if waiters.isEmpty {
            acquired = false
        } else {
            waiters.removeFirst().resume()
        }
    }
}

private enum NativeError: Error { case encoding, missingResult, closed }

private struct StartCallDto: Codable, Sendable { let calleeMembershipId: String }
private struct CallIdDto: Codable, Sendable { let callId: String }
private struct StringArgumentDto: Codable, Sendable { let value: String }
private struct EndCallDto: Codable, Sendable { let callId: String; let reason: String }
private struct IncomingCallDto: Codable, Sendable {
    let callId: String; let applicationContext: String; let callerMembershipId: String
    let callerDisplayName: String; let expiresAtUtc: String
}
private struct StartedCallDto: Codable, Sendable {
    let callId: String; let calleeMembershipId: String; let calleeDisplayName: String
    let delivery: CallDeliveryStatusDto?
}
private struct JoinCallDto: Codable, Sendable { let callId: String; let generation: Int64 }
private struct JoinCallResultDto: Codable, Sendable {
    let callId: String; let generation: Int64; let participantId: String; let connectionId: String
    let isInitiator: Bool; let peerPresent: Bool; let peerParticipantId: String?; let peerConnectionId: String?
}
private struct DescriptionDto: Codable, Sendable { let callId: String; let generation: Int64; let sessionDescription: String }
private struct IceCandidateDto: Codable, Sendable {
    let callId: String; let generation: Int64; let candidate: String; let sdpMid: String?; let sdpMLineIndex: Int32
}
private struct MuteDto: Codable, Sendable { let callId: String; let generation: Int64; let muted: Bool }
private struct IceServerDto: Codable, Sendable { let urls: [String]; let username: String?; let credential: String? }
private struct IceConfigurationDto: Codable, Sendable { let servers: [IceServerDto]; let expiresAtUtc: String }
private struct NativeIceServerDto: Codable { let urls: [String]; let username: String?; let credential: String? }
private struct NativeIceConfigurationDto: Codable { let servers: [NativeIceServerDto]; let relayOnly: Bool }
private struct DescriptionOnlyDto: Codable { let sessionDescription: String }
private struct CandidateOnlyDto: Codable { let candidate: String; let sdpMid: String?; let sdpMLineIndex: Int }
private struct AudioSnapshotDto: Codable { let route: String; let availableRoutes: [String] }
