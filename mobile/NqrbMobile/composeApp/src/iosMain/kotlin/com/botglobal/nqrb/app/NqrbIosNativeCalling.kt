package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.calling.CallAudioRoute
import com.botglobal.mobile.platform.calling.CallCleanupResult
import com.botglobal.mobile.platform.calling.CallDeliveryState
import com.botglobal.mobile.platform.calling.CallDeliveryStatus
import com.botglobal.mobile.platform.calling.CallDirection
import com.botglobal.mobile.platform.calling.CallEventAuthority
import com.botglobal.mobile.platform.calling.ScopedCallEvent
import com.botglobal.mobile.platform.calling.IncomingCallActionDispatchGuard
import com.botglobal.mobile.platform.calling.IncomingActionNotDispatched
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.calling.CallSessionSnapshot
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.mobile.platform.calling.CallParticipant
import com.botglobal.mobile.platform.calling.CallPlatformAction
import com.botglobal.mobile.platform.calling.CallPlatformLifecycle
import com.botglobal.mobile.platform.calling.CallSignaling
import com.botglobal.mobile.platform.calling.CallSignalingEvent
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.calling.OutgoingCallRequest
import com.botglobal.mobile.platform.calling.StartedCall
import com.botglobal.mobile.platform.calling.TargetedCallPlatformAction
import com.botglobal.mobile.platform.device.PermissionController
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.device.PermissionState
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.FederatedIdentityGateway
import com.botglobal.mobile.platform.identity.FederatedCredential
import com.botglobal.mobile.platform.identity.FederatedSignInResult
import com.botglobal.mobile.platform.voice.IceServer
import com.botglobal.mobile.platform.voice.VoiceIceConfiguration
import com.botglobal.mobile.platform.voice.VoiceIcePolicy
import com.botglobal.mobile.platform.voice.VoiceJoinResult
import com.botglobal.mobile.platform.voice.VoiceMediaPath
import com.botglobal.mobile.platform.voice.VoiceMediaPeer
import com.botglobal.mobile.platform.voice.VoiceMediaPeerFactory
import com.botglobal.mobile.platform.voice.VoiceMediaPeerListener
import com.botglobal.mobile.platform.voice.VoiceMediaStats
import com.botglobal.mobile.platform.voice.VoicePeerConnectionState
import com.botglobal.mobile.platform.voice.VoiceSignal
import com.botglobal.mobile.platform.voice.VoiceSignalingTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import com.botglobal.mobile.platform.calling.CallSessionController
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class NqrbIosNativeOperationStatus { Success, Failed, Cancelled }
enum class NqrbIosStartOriginDisposition { Usable, Retired, Superseded }

class NqrbIosNativeOperationResult(
    val status: NqrbIosNativeOperationStatus,
    val payloadJson: String? = null,
)

enum class NqrbIosMicrophoneStatus { Undetermined, Granted, Denied, Unavailable }

interface NqrbIosCallingEventSink {
    fun onSignalREvent(name: String, payloadJson: String, connectionGeneration: Long)
    fun onSignalRInterrupted(connectionGeneration: Long)
    fun onSignalRRecovered(connectionGeneration: Long)
    fun onSignalRClosed(connectionGeneration: Long)
    fun onPeerIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int, mediaGeneration: Long)
    fun onPeerState(state: String, mediaGeneration: Long)
    fun onPeerStats(payloadJson: String, mediaGeneration: Long)
    fun onAudioAction(owner: String, action: String, value: String?)
}

/** Native iOS boundary. The host owns SignalR, WebRTC, AVAudioSession, and microphone APIs. */
interface NqrbIosCallingHost {
    fun attachEventSink(sink: NqrbIosCallingEventSink)
    fun attachLifecycleController(controller: NqrbIosLifecycleController)
    fun connect(
        hubUrl: String,
        accessToken: String,
        connectionGeneration: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    fun disconnect(
        connectionGeneration: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    fun invoke(
        method: String,
        argumentJson: String,
        expectsResult: Boolean,
        connectionGeneration: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    fun beginOutgoingStart(attemptId: String, connectionGeneration: Long, argumentJson: String,
        completion: (NqrbIosNativeOperationResult) -> Unit)
    fun invalidateOutgoingStartAdmission(throughGeneration: Long)
    fun claimOutgoingStart(attemptId: String, connectionGeneration: Long, callId: String): Boolean
    fun abandonOutgoingStart(attemptId: String, connectionGeneration: Long): NqrbIosStartOriginDisposition
    fun confirmOutgoingJoin(attemptId: String, connectionGeneration: Long, callId: String): Boolean
    fun createMediaPeer(configurationJson: String, mediaGeneration: Long): Boolean
    fun mediaOperation(
        operation: String,
        payloadJson: String?,
        mediaGeneration: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    fun setMediaMuted(muted: Boolean, mediaGeneration: Long)
    fun microphoneStatus(): NqrbIosMicrophoneStatus
    fun requestMicrophone(completion: (NqrbIosMicrophoneStatus) -> Unit)
    fun openApplicationSettings()
    fun startAudio(
        owner: String,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    /** Eligibility is nonblocking and must be checked under the native registration
     * lock and again by queued work. Retirement precedes exact-ticket cleanup. */
    fun startAudioAttempt(owner: String, attemptId: String, eligible: () -> Boolean,
        completion: (NqrbIosNativeOperationResult) -> Unit)
    fun endAudioAttempt(owner: String, attemptId: String,
        completion: (NqrbIosNativeOperationResult) -> Unit)
    fun markAudioActive(owner: String)
    fun requestAudioRoute(
        owner: String,
        route: String,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    fun endAudio(
        owner: String,
        completion: (NqrbIosNativeOperationResult) -> Unit,
    )
    /** Main-confined proof of the existing lease/peer/socket; never activates audio. */
    fun proveBackgroundAudio(owner: String, callId: String, mediaGeneration: Long, connectionGeneration: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit)
    fun revokeBackgroundAudio(owner: String, mediaGeneration: Long, connectionGeneration: Long)
}

class NqrbIosLifecycleController internal constructor(
    private val scope: CoroutineScope,
    private val bridge: NqrbIosCallingBridge,
    private val onForegroundAction: () -> Unit,
    private val onBackgroundAction: () -> Unit,
    private val disconnectCalling: suspend () -> Unit,
    private val callState: StateFlow<CallSessionSnapshot>? = null,
) {
    private val transitionMutex = Mutex()
    @Volatile private var foregroundRequested = true
    @Volatile private var foregroundResumePending = false

    init {
        bridge.callSnapshot = { callState?.value }
        bridge.onBackgroundRevoked = { scheduleDrain() }
        bridge.onAccountEligibilityChanged = {
            if (foregroundRequested) foregroundResumePending = true
            scheduleDrain()
        }
        callState?.let { state -> scope.launch {
            state.collect { bridge.observeBackgroundCall(state.value) }
        } }
    }

    private fun scheduleDrain() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transitionMutex.withLock {
                if (bridge.backgroundDrainPending()) drain()
                if (foregroundResumePending && foregroundRequested && !bridge.hasCleanupReservation() && bridge.accountEligible()) {
                    foregroundResumePending = false
                    bridge.finishBackgroundCleanup()
                    onForegroundAction()
                }
            }
        }
    }

    private suspend fun drain() {
        // Remote terminal owns Ending/leaveMedia. Do not race a local EndCall
        // against it; the bounded fallback still releases exact native resources.
        if (callState != null && (callState.value.state == CallState.Ending || bridge.remoteTerminalPending())) {
            withTimeoutOrNull(7_000) { callState.first { it.state !in setOf(CallState.Active, CallState.Ending) } }
        }
        bridge.drainBackground(disconnectCalling)
    }

    fun onForeground() {
        if (bridge.moveVoipScene(true)) {
            foregroundRequested = true; foregroundResumePending = false; onForegroundAction(); return
        }
        if (foregroundRequested && bridge.sceneForegroundAllowed()) { onForegroundAction(); return }
        foregroundRequested = true
        foregroundResumePending = true
        val version = bridge.closeSceneAdmission(newBackground = false)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transitionMutex.withLock {
                if (!foregroundRequested || !bridge.sceneCurrent(version)) return@withLock
                if (!bridge.resumeRetainedCall(callState?.value)) {
                    drain()
                    if (bridge.hasCleanupReservation() || !bridge.accountEligible()) return@withLock
                    if (!foregroundRequested || !bridge.sceneCurrent(version)) return@withLock
                    bridge.finishBackgroundCleanup()
                }
                foregroundResumePending = false
                onForegroundAction()
            }
        }
    }

    fun onBackground() {
        if (bridge.moveVoipScene(false)) {
            foregroundRequested = false; foregroundResumePending = false; onBackgroundAction(); return
        }
        foregroundRequested = false
        foregroundResumePending = false
        val version = bridge.closeSceneAdmission()
        onBackgroundAction()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transitionMutex.withLock {
                if (foregroundRequested || !bridge.sceneCurrent(version)) return@withLock
                if (bridge.retainActiveCall(version) { callState?.value }) return@withLock
                if (!bridge.sceneCurrent(version)) return@withLock
                try {
                    drain()
                } finally {
                    bridge.finishBackgroundCleanup(allowForeground = false)
                }
            }
        }
    }
}

@OptIn(ExperimentalAtomicApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class NqrbIosCallingBridge(
    private val scope: CoroutineScope,
    private val hubUrl: String,
    private val host: NqrbIosCallingHost,
    private val sessionProvider: suspend (forceRefresh: Boolean) -> MobileSession?,
    private val nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val liveSession: (() -> MobileSession?)? = null,
) : CallSignaling, VoiceSignalingTransport, VoiceMediaPeerFactory, PermissionController,
    CallPlatformLifecycle, NqrbIosCallingEventSink {

    private val connectionMutex = Mutex()
    // Short synchronous lifecycle/generation gate, available on Native and the
    // host harness. Never await or acquire connectionMutex while holding it.
    private val admissionGate = AtomicInt(0)
    private var invalidatedThroughAdmissionGeneration = 0L
    // One multicast stamped stream. Callback ingress never launches a job or waits
    // for a consumer. Only the drainer performs suspending emission, outside gates.
    private val mutableEvents = MutableSharedFlow<ScopedCallEvent>()
    private val eventWakeup = Channel<Unit>(Channel.CONFLATED)
    private val pendingOffers = LinkedHashMap<String, ScopedCallEvent>()
    private val pendingTerminals = LinkedHashMap<String, ScopedCallEvent>()
    private val pendingDelivery = LinkedHashMap<String, ScopedCallEvent>()
    private val offerAuthorities = LinkedHashSet<EventAuthority>()
    private val incomingOwners = LinkedHashMap<String, EventAuthority>()
    // Separate from user-action authority: a one-use obligation on the exact
    // admitted socket. Epoch invalidation revokes actions, not terminal cleanup.
    private val incomingTerminalLeases = LinkedHashMap<String, IncomingTerminalLease>()
    private val terminalIds = LinkedHashSet<String>()
    private val dismissedIds = LinkedHashSet<String>()
    private val retiredIncomingIds = LinkedHashSet<String>()
    private val settledIncomingIds = LinkedHashSet<String>()
    private var pendingInterrupted: ScopedCallEvent? = null
    private var pendingRecovered: ScopedCallEvent? = null
    private val bindingReady = MutableStateFlow<ConnectionBinding?>(null)
    @Volatile private var principalEpoch = 0L
    @Volatile private var principalKey: String? = null
    @Volatile private var recoveryEpisode = 0L
    @Volatile private var lossActive = false
    @Volatile private var protectedCallId: String? = null
    @Volatile override var eventWatermark = 0L
        private set
    internal var offerOverflowCount = 0L
        private set
    internal val pendingCandidateCount get() = withAdmissionGate { offerAuthorities.size }
    private val mutableSignals = MutableSharedFlow<VoiceSignal>(extraBufferCapacity = 64)
    private val mutableTargetedActions = MutableSharedFlow<TargetedCallPlatformAction>(extraBufferCapacity = 8)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Volatile private var foregroundAllowed = true
    @Volatile private var backgroundTerminalGeneration: Long? = null
    @Volatile private var shutdownEpoch = 0L
    @Volatile private var shutdownInProgress = false
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var connectionGeneration = 0L
    private var retiredThroughConnectionGeneration = 0L
    @Volatile private var activeConnection: ConnectionBinding? = null
    @Volatile private var pendingOutgoingStart: PendingOutgoingStart? = null
    private var lastOutgoingTerminal: CallId? = null
    @Volatile private var mediaGeneration: Long? = null
    @Volatile private var mediaListener: VoiceMediaPeerListener? = null
    private enum class SceneMode { Foreground, Proving, BackgroundActive, Draining, BackgroundClosed }
    @Volatile private var sceneMode = SceneMode.Foreground
    @Volatile private var sceneVersion = 0L
    private class AudioStartAttempt {
        val id = Uuid.random().toString()
        // 0 reserved/never issued, 1 submitted/unsettled, 2 accepted,
        // 3 retired (possibly native debt), 4 cleanup settled.
        val phase = AtomicInt(0)
    }
    private class CleanupOperation(val audioStart: AudioStartAttempt? = null) {
        var result: CompletableDeferred<CallCleanupResult>? = null
        var attempts = 0
    }
    private data class AudioOwnerBinding(val owner: CallOwner, val callId: String,
        val binding: ConnectionBinding, var markedActive: Boolean = false,
        val cleanup: CleanupOperation = CleanupOperation(AudioStartAttempt()), var route: CallAudioRoute = CallAudioRoute.System)
    private class BackgroundCapability(val audio: AudioOwnerBinding, val media: Long?,
        val listener: VoiceMediaPeerListener?, val expires: Long) {
        var remoteTerminal = false
        var wireTerminalIssued = false
        var socketRetired = false
    }
    @Volatile private var audioOwner: AudioOwnerBinding? = null
    // Captured resources are cleanup authority only. Publication is a separate
    // reference minted exclusively after native proof and the post-await check.
    @Volatile private var backgroundCall: BackgroundCapability? = null
    @Volatile private var retainedCall: BackgroundCapability? = null
    private var retainedScene: Long? = null
    private var accountGeneration = 0L
    @Volatile private var accountBlocked = false
    private var logoutCompleted = false
    private var expiryJob: Job? = null
    private val mediaCleanup = LinkedHashMap<Long, CleanupOperation>()
    private val audioCleanup = LinkedHashMap<CallOwner, CleanupOperation>()
    // No credential/binding/payload retained here. Only the first exact terminal
    // admitted for this call may complete after revocation.
    private class TerminalReceipt(val epoch: Long, val callId: String, val connection: Long,
        val sequence: Long, val owner: CallOwner?) {
        @Volatile var pending = true
    }
    private val receivedTerminals = LinkedHashMap<String, TerminalReceipt>()
    private val deliveryRevisions = LinkedHashMap<String, Long>()
    internal var callSnapshot: () -> CallSessionSnapshot? = { null }
    internal var onBackgroundRevoked: () -> Unit = {}
    internal var onAccountEligibilityChanged: () -> Unit = {}
    internal var onVoipRevoked: (String) -> Unit = {}
    internal var onVoipInterrupted: (NqrbIosVoipTicket) -> Unit = {}
    @Volatile internal var voipTicket: NqrbIosVoipTicket? = null
        private set

    internal fun beginHeadless() { foregroundAllowed = false; sceneMode = SceneMode.BackgroundClosed }
    internal fun moveVoipScene(foreground: Boolean): Boolean {
        if (!voipCurrent()) return false
        foregroundAllowed = foreground
        sceneMode = if (foreground) SceneMode.Foreground else SceneMode.BackgroundClosed
        return true
    }

    private fun voipCurrent(id: String? = null, binding: ConnectionBinding? = activeConnection): Boolean {
        val ticket = voipTicket ?: return false
        return ticket.current() && !accountBlocked && !shutdownInProgress &&
            (id == null || id == ticket.callId) &&
            (binding == null || ticket.connection == binding.generation &&
                binding.accountKey == ticket.account && liveCredential(binding, liveSession?.invoke(), 0))
    }

    internal suspend fun prepareVoip(ticket: NqrbIosVoipTicket): Pair<CallSignalingEvent.IncomingOffered, CallEventAuthority>? {
        if (voipTicket != null || callSnapshot()?.state in setOf(CallState.Ringing, CallState.Answering, CallState.Connecting, CallState.Active)) return null
        val native = host as? NqrbIosVoipCallingHost ?: return null
        if (!ticket.current() || !native.reserveVoip(ticket.callId, ticket.epoch, ticket.expiresAt)) return null
        voipTicket = ticket
        val binding = ensureConnected(recoverInitialFailure = false, expectedAccountKey = ticket.account, voip = ticket)
        check(ticket.current() && voipTicket === ticket)
        ticket.connection = binding.generation
        check(native.bindVoipConnection(ticket.callId, ticket.epoch, binding.generation))
        val event = CallSignalingEvent.IncomingOffered(CallId(ticket.callId), NqrbApplicationContext,
            CallParticipant("", ""))
        val authority = EventAuthority(binding, event, recoveryEpisode, pushTicket = ticket)
        withAdmissionGate {
            check(eventKey(binding.principalEpoch, ticket.callId) !in terminalIds)
            offerAuthorities.add(authority)
        }
        val offer = authority.prepareIncoming(event) ?: return null
        return offer to authority
    }

    /** A subsequent locked call uses the normal shared admission transaction,
     * which can replace a terminal snapshot without an unguarded dismiss. Its
     * authority permits exactly the terminal snapshot owned by our prior push.
     * The shared mutex still excludes live calls, pending admissions and debt. */
    internal suspend fun adoptVoipAfterTerminal(ticket: NqrbIosVoipTicket,
        offer: CallSignalingEvent.IncomingOffered, authority: CallEventAuthority,
        predecessor: CallSessionSnapshot, calling: CallSessionController): Boolean = withTimeout(OperationTimeoutMillis) {
        var adopted = false
        var open = true
        val guarded = object : CallEventAuthority by authority {
            override fun stillCurrent(): Boolean = open && authority.stillCurrent() &&
                (adopted || ticket.current() && voipTicket === ticket && !foregroundAllowed &&
                    callSnapshot() === predecessor && withAdmissionGate { !cleanupDebtLocked() && backgroundCall == null })
            override suspend fun check(): Boolean = stillCurrent() && authority.check() && stillCurrent()
            override suspend fun prepareIncoming(event: CallSignalingEvent.IncomingOffered) =
                if (check()) authority.prepareIncoming(event)?.takeIf { stillCurrent() } else null
            override suspend fun replacementIncoming(event: CallSignalingEvent.IncomingOffered): CallSignalingEvent.IncomingOffered? = null
            override fun adopted() {
                if (stillCurrent()) { authority.adopted(); adopted = true }
            }
        }
        try {
            if (!guarded.check()) return@withTimeout false
            val event = withAdmissionGate { ScopedCallEvent(offer, ++eventWatermark, guarded) }
            mutableEvents.emit(event)
            calling.state.first { it.callId == offer.callId && it.state == CallState.Ringing }
            adopted && guarded.stillCurrent()
        } finally {
            // A timed-out queued callback cannot adopt a successor afterwards.
            if (!adopted) open = false
        }
    }

    internal fun retireVoip(ticket: NqrbIosVoipTicket) {
        ticket.retire()
        (host as? NqrbIosVoipCallingHost)?.retireVoip(ticket.callId, ticket.epoch)
        withAdmissionGate {
            val currentTicket = voipTicket === ticket
            if (currentTicket) voipTicket = null
            offerAuthorities.removeAll { it.pushMatches(ticket).also { matched -> if (matched) it.discarded = true } }
            // Healthy foreground reuse outlives its ticket. A definitive close
            // instead owes exact cache retirement after shared owner teardown,
            // even for a borrowed socket. Only the current borrower may do that;
            // a stale ticket cannot retire a later borrower on the same hub.
            activeConnection?.takeIf { it.generation == ticket.connection &&
                (ticket.ownsConnection || currentTicket && it.closed) }?.let { binding ->
                binding.closed = true
                binding.ready = false
                activeConnection = null
                if (bindingReady.value === binding) bindingReady.value = null
                // Loss belongs to this exact retired socket, not the next call.
                lossActive = false
                host.disconnect(binding.generation) {}
            }
        }
    }

    internal suspend fun endVoip(ticket: NqrbIosVoipTicket, cleanup: suspend () -> Unit) {
        ticket.ending = true
        val lease = withAdmissionGate { incomingTerminalLeases[ticket.callId]?.takeIf {
            it.binding.generation == ticket.connection && it.authority.pushMatches(ticket)
        }?.also { it.authority.terminalCleanupBinding = it.binding } }
        try {
            kotlinx.coroutines.withContext(IncomingTerminalCleanupProof(listOfNotNull(lease))) { cleanup() }
        } finally {
            lease?.authority?.terminalCleanupBinding = null
            retireVoip(ticket)
        }
    }

    internal fun accountEligible() = !accountBlocked

    /** Composition hook: only a completed real sign-in after logout may reopen
     * an account fence, including an identical account/token after conflation. */
    internal fun identityGateway(delegate: FederatedIdentityGateway): FederatedIdentityGateway =
        object : FederatedIdentityGateway by delegate {
            override suspend fun logout() {
                val generation = withAdmissionGate { accountGeneration }
                delegate.logout()
                withAdmissionGate { if (accountGeneration == generation) logoutCompleted = true }
            }
            override suspend fun authenticate(credential: FederatedCredential): FederatedSignInResult {
                val ticket = withAdmissionGate { accountGeneration.takeIf { !accountBlocked || logoutCompleted } }
                val result = delegate.authenticate(credential)
                if (result is FederatedSignInResult.Authenticated && ticket != null) {
                    val online = liveSession?.invoke()
                    val opened = withAdmissionGate {
                        if (accountGeneration != ticket || online != result.session ||
                            online.identity.applicationKey != NqrbApplicationContext) false
                        else { accountBlocked = false; logoutCompleted = false; true }
                    }
                    if (opened) onAccountEligibilityChanged()
                }
                return result
            }
        }

    // Scene edges fence synchronously before sampling shared state or hopping to
    // main. The version rejects proof callbacks from an older scene transition.
    internal fun closeSceneAdmission(newBackground: Boolean = true): Long {
        val version = withAdmissionGate {
            foregroundAllowed = false
            audioOwner?.cleanup?.audioStart?.let { attempt ->
                if (attempt.phase.load() < 2) attempt.phase.store(3)
            }
            // A direct foreground return may consume only the immediately prior
            // successful Home proof. Every distinct Home invalidates that proof.
            if (newBackground) { retainedCall = null; retainedScene = null }
            sceneVersion += 1
            if (sceneMode != SceneMode.Draining) sceneMode = SceneMode.Proving
            if (backgroundCall == null) {
                val audio = audioOwner
                val media = mediaGeneration
                val listener = mediaListener
                if (audio != null) {
                    val expires = liveSession?.invoke()?.let { runCatching {
                        Instant.parse(it.accessExpiresAtUtc).toEpochMilliseconds() - 60_000
                    }.getOrNull() } ?: nowEpochMillis()
                    // Private exact-resource cleanup survives loss of admission
                    // even when Active/native retention proof is unavailable.
                    backgroundCall = BackgroundCapability(audio, media, listener, expires).also {
                        it.remoteTerminal = receivedTerminals[eventKey(audio.binding.principalEpoch, audio.callId)]?.owner == audio.owner
                    }
                }
            }
            val retainedKey = backgroundCall?.let { eventKey(it.audio.binding.principalEpoch, it.audio.callId) }
            pendingOffers.clear()
            pendingDelivery.keys.filter { it != retainedKey }.forEach { pendingDelivery.remove(it) }
            pendingTerminals.keys.filter { it != retainedKey }.forEach { pendingTerminals.remove(it) }
            pendingInterrupted = null; pendingRecovered = null
            offerAuthorities.forEach { it.discarded = true }; offerAuthorities.clear()
            sceneVersion
        }
        reconnectJob?.cancel(); reconnectJob = null
        expiryJob?.cancel(); expiryJob = null
        // The host scene fence blocks queued native dispatch. Do not retire the
        // retained generation through the permanent outgoing-start high-water.
        return version
    }

    internal fun sceneCurrent(version: Long) = sceneVersion == version
    internal fun sceneForegroundAllowed() = foregroundAllowed && sceneMode == SceneMode.Foreground
    internal fun backgroundDrainPending() = sceneMode == SceneMode.Draining
    internal fun hasCleanupReservation() = backgroundCall != null
    internal fun remoteTerminalPending() = backgroundCall?.remoteTerminal == true

    private fun liveBinding(binding: ConnectionBinding, session: MobileSession? = liveSession?.invoke()): Boolean {
        return liveCredential(binding, session, 60_000)
    }

    // Visible ingress authenticates the exact live socket up to actual expiry.
    // EventAuthority retains foreground refresh/validation; hidden retention
    // deliberately uses the stricter early-expiry predicate above.
    private fun liveCredential(binding: ConnectionBinding, session: MobileSession?, margin: Long): Boolean {
        session ?: return false
        val expires = runCatching { Instant.parse(session.accessExpiresAtUtc).toEpochMilliseconds() }.getOrNull() ?: return false
        return session.identity.applicationKey == NqrbApplicationContext &&
            !accountBlocked && session.connectionCredentialKey() == binding.credentialKey && expires - margin > nowEpochMillis() &&
            binding.principalEpoch == principalEpoch && binding.accountKey == principalKey
    }

    private fun sameActiveCall(snapshot: CallSessionSnapshot?, audio: AudioOwnerBinding) =
        snapshot?.state == CallState.Active && snapshot.applicationContext == NqrbApplicationContext &&
            canonicalIncomingId(snapshot.callId?.value.orEmpty()) == audio.callId

    internal suspend fun retainActiveCall(version: Long, snapshot: () -> CallSessionSnapshot?): Boolean {
        val current = snapshot()
        val session = liveSession?.invoke()
        val candidate = withAdmissionGate {
            val audio = audioOwner ?: return@withAdmissionGate null
            val binding = audio.binding
            val media = mediaGeneration ?: return@withAdmissionGate null
            val listener = mediaListener ?: return@withAdmissionGate null
            if (sceneVersion != version || sceneMode != SceneMode.Proving || !audio.markedActive ||
                !sameActiveCall(current, audio) || protectedCallId != audio.callId || !liveBinding(binding, session) ||
                activeConnection !== binding || !binding.ready || binding.closed || lossActive || shutdownInProgress ||
                binding.shutdownEpoch != shutdownEpoch || pendingOutgoingStart != null ||
                binding.generation <= retiredThroughConnectionGeneration || backgroundCall?.remoteTerminal == true ||
                eventKey(binding.principalEpoch, audio.callId) in terminalIds) return@withAdmissionGate null
            val expires = session?.let { runCatching { Instant.parse(it.accessExpiresAtUtc).toEpochMilliseconds() - 60_000 }.getOrNull() }
                ?: return@withAdmissionGate null
            (backgroundCall?.takeIf { it.audio === audio && it.media == media && !it.remoteTerminal }
                ?: BackgroundCapability(audio, media, listener, expires)).also {
                // This is only private cleanup proof until native validation
                // publishes BackgroundActive. No media/admission uses Proving.
                backgroundCall = it
            }
        } ?: return false
        val proved = withTimeoutOrNull(500) {
            runCatching { awaitHost { host.proveBackgroundAudio(candidate.audio.owner.value, candidate.audio.callId,
                checkNotNull(candidate.media), candidate.audio.binding.generation, it) } }.isSuccess
        } == true
        val latest = snapshot()
        val latestSession = liveSession?.invoke()
        val retained = withAdmissionGate {
            if (!proved || sceneVersion != version || sceneMode != SceneMode.Proving ||
                audioOwner !== candidate.audio || !sameActiveCall(latest, candidate.audio) ||
                backgroundCall !== candidate || candidate.remoteTerminal ||
                eventKey(candidate.audio.binding.principalEpoch, candidate.audio.callId) in receivedTerminals ||
                !liveBinding(candidate.audio.binding, latestSession) || activeConnection !== candidate.audio.binding ||
                candidate.audio.binding.closed || lossActive || shutdownInProgress ||
                mediaGeneration != candidate.media || mediaListener !== candidate.listener) false
            else {
                backgroundCall = candidate
                retainedCall = candidate
                retainedScene = version
                sceneMode = SceneMode.BackgroundActive
                true
            }
        }
        if (retained) {
            val deadline = scope.launch(start = CoroutineStart.LAZY) {
                delay((candidate.expires - nowEpochMillis()).coerceAtLeast(0))
                revokeBackground(candidate)
            }
            val start = withAdmissionGate {
                if (backgroundCall === candidate && sceneMode == SceneMode.BackgroundActive && sceneVersion == version) {
                    expiryJob = deadline
                    true
                } else false
            }
            if (start) deadline.start() else deadline.cancel()
        } else candidate.media?.let { host.revokeBackgroundAudio(candidate.audio.owner.value, it, candidate.audio.binding.generation) }
        return retained
    }

    internal fun resumeRetainedCall(snapshot: CallSessionSnapshot?): Boolean = withAdmissionGate {
        val cap = backgroundCall ?: return@withAdmissionGate false
        if (accountBlocked || retainedCall !== cap || retainedScene != sceneVersion - 1 || sceneMode == SceneMode.Draining || cap.remoteTerminal || !sameActiveCall(snapshot, cap.audio) ||
            !retainedResourcesCurrent(cap)) return@withAdmissionGate false
        backgroundCall = null
        retainedCall = null
        foregroundAllowed = true
        sceneMode = SceneMode.Foreground
        true
    }

    private fun retainedResourcesCurrent(cap: BackgroundCapability) =
        audioOwner === cap.audio && activeConnection === cap.audio.binding && cap.audio.binding.ready &&
            !cap.audio.binding.closed && !lossActive && !shutdownInProgress &&
            cap.audio.binding.shutdownEpoch == shutdownEpoch && liveBinding(cap.audio.binding) &&
            nowEpochMillis() < cap.expires && mediaGeneration == cap.media && mediaListener === cap.listener

    private fun maintenanceCurrentLocked(binding: ConnectionBinding, callId: String?, generation: Long? = null): Boolean {
        val cap = backgroundCall ?: return false
        return sceneMode == SceneMode.BackgroundActive && retainedCall === cap && cap.audio.binding === binding &&
            callId == cap.audio.callId && (generation == null || generation == cap.media) &&
            !cap.remoteTerminal && retainedResourcesCurrent(cap)
    }

    private fun terminalCurrentLocked(binding: ConnectionBinding, callId: String?): Boolean {
        val cap = backgroundCall ?: return false
        // Strict LIVE ingress only. Local projection uses an exact receipt below.
        return cap.audio.binding === binding && cap.audio.callId == callId &&
            activeConnection === binding && binding.ready && !binding.closed && liveBinding(binding) &&
            (sceneMode in setOf(SceneMode.Proving, SceneMode.BackgroundActive) ||
                sceneMode == SceneMode.Draining && cap.remoteTerminal)
    }

    private fun revokeBackground(expected: BackgroundCapability? = backgroundCall) {
        val changed = withAdmissionGate {
            if (expected == null || backgroundCall !== expected || sceneMode == SceneMode.Draining) false
            else { sceneMode = SceneMode.Draining; retainedCall = null; foregroundAllowed = false; true }
        }
        if (changed) {
            expected!!.media?.let { host.revokeBackgroundAudio(expected.audio.owner.value, it, expected.audio.binding.generation) }
            expiryJob?.cancel(); onBackgroundRevoked()
        }
    }

    internal fun authorityChanged() {
        voipTicket?.let { if (!voipCurrent()) onVoipRevoked(it.callId) }
        val cap = backgroundCall ?: return
        if (!liveBinding(cap.audio.binding)) revokeBackground(cap)
    }

    internal fun beforeAccountTeardown() {
        voipTicket?.let(::retireVoip)
        // Synchronous epoch fence catches logout -> identical login even if the
        // availability StateFlow conflates the intermediate state.
        closeSceneAdmission() // Includes acquired audio before a peer is published.
        withAdmissionGate {
            principalEpoch += 1; accountGeneration += 1; accountBlocked = true; logoutCompleted = false
            sceneMode = SceneMode.Draining
        }
        val audio = audioOwner
        val media = mediaGeneration
        if (audio != null && media != null) host.revokeBackgroundAudio(audio.owner.value, media, audio.binding.generation)
        onAccountEligibilityChanged()
    }

    internal fun observeBackgroundCall(snapshot: CallSessionSnapshot) {
        withAdmissionGate {
            receivedTerminals.entries.removeAll { (_, receipt) ->
                (snapshot.callId?.value != receipt.callId || snapshot.state !in setOf(CallState.Active, CallState.Ending))
                    .also { if (it) receipt.pending = false }
            }
            pruneCleanupLocked()
        }
        val cap = backgroundCall ?: return
        if (snapshot.callId?.value != cap.audio.callId || snapshot.state !in setOf(CallState.Active, CallState.Ending))
            if (sceneMode == SceneMode.Draining) onBackgroundRevoked() else revokeBackground(cap)
    }

    private class BackgroundLocalCleanup(val capability: BackgroundCapability) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<BackgroundLocalCleanup>
    }

    // The native callback, not the waiting coroutine, owns completion. A timeout
    // or cancellation leaves the issued operation joinable; never issue a second
    // hardware operation while its outcome is unresolved. Definitive failures
    // permit at most two retries shared by controller and lifecycle cleanup.
    private suspend fun cleanupOnce(operation: CleanupOperation,
        issue: ((NqrbIosNativeOperationResult) -> Unit) -> Unit): CallCleanupResult {
        var dispatch = false
        val result = withAdmissionGate {
            val old = operation.result
            if (old != null && (!old.isCompleted || old.getCompleted() == CallCleanupResult.Succeeded || operation.attempts >= 3)) old
            else CompletableDeferred<CallCleanupResult>().also {
                operation.result = it; operation.attempts += 1; dispatch = true
            }
        }
        if (dispatch) {
            try { issue { result.complete(if (it.status == NqrbIosNativeOperationStatus.Success)
                CallCleanupResult.Succeeded else CallCleanupResult.Unknown) } }
            catch (_: Throwable) { result.complete(CallCleanupResult.Unknown) }
        }
        return withTimeoutOrNull(OperationTimeoutMillis) { result.await() } ?: CallCleanupResult.Unknown
    }

    private suspend fun closeMedia(generation: Long): CallCleanupResult {
        val operation = withAdmissionGate {
            mediaCleanup[generation] ?: if (mediaGeneration == generation || backgroundCall?.media == generation)
                CleanupOperation().also { mediaCleanup[generation] = it } else null
        } ?: return CallCleanupResult.Succeeded // already retired, never touch a successor
        return cleanupOnce(operation) { host.mediaOperation("close", null, generation, it) }
    }

    private suspend fun closeAudio(owner: CallOwner): CallCleanupResult {
        val operation = withAdmissionGate {
            audioCleanup[owner]?.also { op ->
                op.audioStart?.let { if (it.phase.load() != 4) it.phase.store(3) }
            }
        // start(owner) publishes the exact obligation under this same gate
        // BEFORE any host submission. Only successful cleanup is pruned. Thus
        // absence means presentation-only/never-issued or already-settled;
        // submitted, timed-out and failed cleanup obligations cannot disappear.
        } ?: return CallCleanupResult.Succeeded
        val attempt = operation.audioStart ?: return CallCleanupResult.Unknown
        return cleanupOnce(operation) { completion ->
            host.endAudioAttempt(owner.value, attempt.id) { result ->
                if (result.status == NqrbIosNativeOperationStatus.Success) attempt.phase.store(4)
                completion(result)
            }
        }
    }

    private fun pruneCleanupLocked() {
        fun <K> prune(records: LinkedHashMap<K, CleanupOperation>, protected: K?) {
            val settled = records.filter { (key, op) -> key != protected &&
                op.result?.let { it.isCompleted && it.getCompleted() == CallCleanupResult.Succeeded } == true }.keys
            settled.take((settled.size - 8).coerceAtLeast(0)).forEach { records.remove(it) }
        }
        prune(mediaCleanup, backgroundCall?.media ?: mediaGeneration)
        prune(audioCleanup, backgroundCall?.audio?.owner ?: audioOwner?.owner)
    }

    internal val cleanupBookkeepingSize get() = withAdmissionGate { mediaCleanup.size + audioCleanup.size }
    internal val terminalReceiptCount get() = withAdmissionGate { receivedTerminals.size }

    private fun cleanupDebtLocked() = (mediaCleanup.values + audioCleanup.values).any {
        it.result?.let { result -> !result.isCompleted || result.getCompleted() != CallCleanupResult.Succeeded } == true
    }

    private suspend fun retireLocalResources(cap: BackgroundCapability) = coroutineScope {
        // Neither a shared media lock nor an unresolved peer close may delay
        // issuance of the independent exact-owner audio retirement.
        val media = async { cap.media?.let { closeMedia(it) } }
        val audio = async { closeAudio(cap.audio.owner) }
        // Unknown remains in the callback-owned records and blocks fresh media;
        // it is not converted to success when the lifecycle waiter times out.
        media.await()
        audio.await()
    }

    internal suspend fun drainBackground(disconnectCalling: suspend () -> Unit) {
        val cap = withAdmissionGate {
            backgroundCall?.also { sceneMode = SceneMode.Draining; retainedCall = null; foregroundAllowed = false }
        }
        if (cap == null) {
            beginBackgroundCleanup()
            runCatching { withTerminalCleanup(disconnectCalling) }
            return
        }
        expiryJob?.cancel(); expiryJob = null
        try {
            if (!cap.remoteTerminal) kotlinx.coroutines.withContext(BackgroundLocalCleanup(cap)) {
                retireLocalResources(cap)
                runCatching { disconnectCalling() }
            }
        } finally {
            // No credential, shared-authority or live-socket dependency for LOCAL
            // release. Always target the original generation/owner, once only.
            retireLocalResources(cap)
            // Cleanup owns A's resources; signaling shutdown separately owns
            // current/in-flight B and any originally bound start obligation.
            val original = cap.audio.binding
            // B may be ready or still connecting while A owns the audio. Retire
            // both sockets independently of the local terminal projection; never
            // borrow B for A's terminal wire obligation.
            val terminalLease = withAdmissionGate { incomingTerminalLeases[cap.audio.callId] }
            if (!cap.remoteTerminal && terminalLease?.claimed == true)
                withTimeoutOrNull(OperationTimeoutMillis) { terminalLease.completed.await() }
            withAdmissionGate { terminalLease?.claimed = true }
            terminalLease?.completed?.complete(Unit)
            if (cap.remoteTerminal && callSnapshot()?.state in setOf(CallState.Active, CallState.Ending)) {
                if (!cap.socketRetired) {
                    cap.socketRetired = true
                    val sockets = withAdmissionGate {
                        listOfNotNull(original, activeConnection).distinctBy { it.generation }.onEach { it.closed = true }
                    }
                    sockets.forEach { socket -> runCatching { awaitHost { host.disconnect(socket.generation, it) } } }
                }
                // Do not manufacture Local or reopen admission while an already
                // received remote projection is still suspended in the consumer.
                return
            }
            if (!cap.socketRetired && activeConnection !== original) runCatching { awaitHost { host.disconnect(original.generation, it) } }
            connectionMutex.withLock {
                pendingOutgoingStart?.takeIf { it.callId?.value == cap.audio.callId }?.let { pending ->
                    if (lastOutgoingTerminal != pending.callId && !cap.remoteTerminal && !cap.wireTerminalIssued) {
                        lastOutgoingTerminal = pending.callId
                        cap.wireTerminalIssued = true
                        host.invoke("EndCall", json.encodeToString(EndCallDto(cap.audio.callId, "cancelled")),
                            false, pending.binding.generation) { }
                    }
                    completePendingOutgoingStartLocked(pending)
                }
            }
            if (cap.socketRetired && activeConnection?.closed == true) activeConnection = null
            disconnectSignalingResources()
            withAdmissionGate {
                if (mediaGeneration == cap.media) { mediaGeneration = null; mediaListener = null }
                if (audioOwner === cap.audio) audioOwner = null
                if (backgroundCall === cap) backgroundCall = null
                invalidateEventEpochLocked()
                incomingTerminalLeases.remove(cap.audio.callId)
                if (terminalLease != null) rememberBounded(settledIncomingIds, cap.audio.callId)
                pruneCleanupLocked()
                sceneMode = SceneMode.BackgroundClosed
                shutdownInProgress = false
            }
        }
    }

    override val scopedEvents: Flow<ScopedCallEvent> = mutableEvents.asSharedFlow()
    override val events: Flow<CallSignalingEvent> = scopedEvents.mapNotNull {
        try { it.authority.resolve(it.event) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }
    override val signals: Flow<VoiceSignal> = mutableSignals.asSharedFlow()
    override val targetedActions: Flow<TargetedCallPlatformAction> = mutableTargetedActions.asSharedFlow()
    override val strictOwnerTargeting = true
    override val confirmsIncomingPresentation = false

    init {
        host.attachEventSink(this)
        scope.launch {
            for (ignored in eventWakeup) {
                while (true) {
                    val next = withAdmissionGate {
                        fun take(map: LinkedHashMap<String, ScopedCallEvent>): ScopedCallEvent? {
                            val key = map.keys.firstOrNull() ?: return null
                            return map.remove(key)
                        }
                        take(pendingTerminals) ?: pendingInterrupted?.also { pendingInterrupted = null }
                            ?: pendingRecovered?.also { pendingRecovered = null }
                            ?: take(pendingDelivery) ?: take(pendingOffers)
                    } ?: break
                    mutableEvents.emit(next)
                }
            }
        }
    }

    fun beginBackgroundCleanup() {
        withAdmissionGate {
            foregroundAllowed = false
            sceneMode = SceneMode.Draining
            shutdownInProgress = true
            shutdownEpoch += 1
            invalidateEventEpochLocked()
            invalidateAdmissionLocked()
        }
        reconnectJob?.cancel()
        reconnectJob = null
        backgroundTerminalGeneration = activeConnection?.generation
        pendingOutgoingStart?.takeIf { it.callId == null }?.let {
            host.abandonOutgoingStart(it.attemptId, it.binding.generation)
        }
    }

    fun finishBackgroundCleanup(allowForeground: Boolean = true) {
        withAdmissionGate {
            if (backgroundCall != null || allowForeground && accountBlocked) return@withAdmissionGate
            backgroundTerminalGeneration = null
            shutdownInProgress = false
            foregroundAllowed = allowForeground
            sceneMode = if (allowForeground) SceneMode.Foreground else SceneMode.BackgroundClosed
        }
    }

    // Only the lifecycle teardown inherits this proof. Shared end() can retire
    // local media/state after ingress is fenced, without reviving user actions.
    suspend fun withTerminalCleanup(cleanup: suspend () -> Unit) {
        val leases = withAdmissionGate {
            incomingTerminalLeases.values.filter { !foregroundAllowed && shutdownInProgress &&
                !it.claimed && it.authority.permitsTerminalCleanup() }.onEach {
                it.authority.terminalCleanupBinding = it.binding
            }
        }
        try {
            kotlinx.coroutines.withContext(IncomingTerminalCleanupProof(leases)) { cleanup() }
        } finally {
            withAdmissionGate { leases.forEach { it.authority.terminalCleanupBinding = null } }
        }
    }

    override suspend fun connect() {
        ensureConnected()
    }

    override suspend fun disconnect() {
        // Retained teardown is drained by the lifecycle owner after shared
        // leaveMedia/endAudio. Never run generic incoming compensations here.
        if (backgroundCall != null) return
        disconnectSignalingResources()
    }

    private suspend fun disconnectSignalingResources() {
        // Fence even when a connect owns the coroutine mutex or no binding has
        // been published. The latest issued generation includes both cases.
        val epoch = withAdmissionGate {
            shutdownEpoch += 1
            invalidateEventEpochLocked()
            shutdownInProgress = true
            invalidateAdmissionLocked()
            shutdownEpoch
        }
        val shutdown = connectionMutex.withLock {
            reconnectJob?.cancel()
            reconnectJob = null
            val binding = activeConnection
            backgroundTerminalGeneration = binding?.generation
            pendingOutgoingStart?.takeIf { it.callId == null }?.let {
                host.abandonOutgoingStart(it.attemptId, it.binding.generation)
                completePendingOutgoingStartLocked(it)
            }
            val incoming = withAdmissionGate {
                incomingTerminalLeases.values.filter { !it.claimed }
                    .onEach { it.claimed = true }
            }
            ShutdownWork(binding, pendingOutgoingStart?.takeIf { it.binding == binding }?.terminalCompleted,
                incoming, withAdmissionGate {
                    incomingTerminalLeases.values.filter { it.claimed }.map { it.completed }
                })
        }
        // The current shared controller may already have fenced its owner after
        // background/logout. Drain its captured obligation before the socket.
        shutdown.incoming.forEach { runCatching { dispatchIncomingTerminal(it, CallTerminationReason.Local) } }
        withTimeoutOrNull(OperationTimeoutMillis) { shutdown.incomingCompletions.forEach { it.await() } }
        shutdown.pendingTerminal?.let { withTimeoutOrNull(OperationTimeoutMillis) { it.await() } }
        val stale = connectionMutex.withLock {
            withAdmissionGate { connectionGeneration += 1 }
            backgroundTerminalGeneration = null
            // A claimed start can still be awaiting shared-controller compensation.
            // Keep its origin after the shutdown wait expires; a later terminal
            // request must never resolve the replacement account's connection.
            pendingOutgoingStart?.takeIf { it.callId == null }?.let(::completePendingOutgoingStartLocked)
            withAdmissionGate { if (shutdownEpoch == epoch) shutdownInProgress = false }
            shutdown.binding.takeIf { activeConnection == it }.also {
                if (it != null) activeConnection = null
            }
        }
        stale?.let {
            runCatching {
                awaitHost { completion -> host.disconnect(it.generation, completion) }
            }
        }
    }

    override suspend fun startOutgoing(request: OutgoingCallRequest): StartedCall {
        require(request.applicationContext.equals(NqrbApplicationContext, ignoreCase = true))
        val callerContext = currentCoroutineContext()
        val binding = ensureConnected()
        val pending = connectionMutex.withLock {
            withAdmissionGate {
                callerContext.ensureActive()
                check(activeConnection == binding && foregroundAllowed && !shutdownInProgress &&
                    shutdownEpoch == binding.shutdownEpoch && binding.generation > invalidatedThroughAdmissionGeneration) {
                    "Calling authority changed before the outgoing call started."
                }
                check(pendingOutgoingStart == null) { "An outgoing call start is already pending." }
                PendingOutgoingStart(binding, Uuid.random().toString()).also { pendingOutgoingStart = it }
            }
        }
        var claimed = false
        try {
            val (value, current) = withTimeout(OperationTimeoutMillis) {
                val operationContext = currentCoroutineContext()
                val payload = awaitHost { completion ->
                    withAdmissionGate {
                        callerContext.ensureActive()
                        operationContext.ensureActive()
                        check(pendingOutgoingStart === pending && activeConnection == binding &&
                            foregroundAllowed && !shutdownInProgress && shutdownEpoch == binding.shutdownEpoch &&
                            binding.generation > invalidatedThroughAdmissionGeneration) {
                            "Calling authority changed before native outgoing registration."
                        }
                    }
                    // Lifecycle may win after this check. The native high-water
                    // fence remains authoritative through registration/dispatch.
                    host.beginOutgoingStart(
                        pending.attemptId,
                        binding.generation,
                        json.encodeToStringArgument(StartCallDto(request.callee.membershipId)),
                        completion,
                    )
                } ?: throw IllegalStateException("Native calling response was empty.")
                val value = json.decodeFromString<StartedCallDto>(payload)
                check(value.callId.isNotBlank() && value.calleeMembershipId == request.callee.membershipId) {
                    "Invalid outgoing call response."
                }
                value to currentAuthorizedSession()
            }
            val callId = CallId(value.callId)
            val started = StartedCall(callId, CallParticipant(value.calleeMembershipId, value.calleeDisplayName),
                value.delivery?.toDomain())
            // Validate the refreshed authority before entering the non-suspending
            // claim/return section. Prompt cancellation at either await leaves native
            // ownership intact; finally abandons even an already accepted callback.
            // Another connect can hold this mutex across a native callback. Do
            // not extend the foreground deadline waiting to claim a stale offer.
            check(connectionMutex.tryLock()) { "Calling state changed before outgoing adoption." }
            try {
                check(pendingOutgoingStart === pending && activeConnection == binding &&
                    foregroundAllowed && !shutdownInProgress && shutdownEpoch == binding.shutdownEpoch &&
                    current?.connectionCredentialKey() == binding.credentialKey) {
                    "Calling authority changed while the outgoing call was in flight."
                }
                check(host.claimOutgoingStart(pending.attemptId, binding.generation, callId.value)) {
                    "Native outgoing start is no longer claimable."
                }
                pending.callId = callId
                claimed = true
                return started
            } finally {
                connectionMutex.unlock()
            }
        } finally {
            if (!claimed) {
                val disposition = host.abandonOutgoingStart(pending.attemptId, binding.generation)
                fun finishLocked() {
                    if (disposition == NqrbIosStartOriginDisposition.Retired && activeConnection == binding) {
                        activeConnection = null
                        retiredThroughConnectionGeneration = maxOf(retiredThroughConnectionGeneration, binding.generation)
                        scheduleStartOriginRecovery(binding)
                    }
                    completePendingOutgoingStartLocked(pending)
                }
                if (connectionMutex.tryLock()) {
                    try { finishLocked() } finally { connectionMutex.unlock() }
                } else {
                    // Native abandonment above is synchronous. Bookkeeping can
                    // drain behind an in-flight connection without delaying the
                    // failed/cancelled caller. Pending identity fences reuse.
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        connectionMutex.withLock { finishLocked() }
                    }
                }
            }
        }
    }

    override suspend fun receiveIncoming(callId: CallId) {
        val id = canonicalIncomingId(callId.value) ?: return
        withAdmissionGate {
            val binding = activeConnection?.takeIf(::originCurrentLocked) ?: return@withAdmissionGate
            enqueueLocked(binding, CallSignalingEvent.IncomingOffered(CallId(id), NqrbApplicationContext,
                CallParticipant("", "")), id)
        }
    }

    override fun noteIncomingDismissed(callId: CallId) = withAdmissionGate {
        val key = eventKey(principalEpoch, callId.value)
        rememberBounded(dismissedIds, key)
        offerAuthorities.filter { it.incomingId == callId.value }.forEach { it.discarded = true }
        incomingOwners[callId.value]?.discarded = true
    }

    override fun mediaGenerationAuthority(callId: CallId): CallEventAuthority? = withAdmissionGate {
        if (!foregroundAllowed && !voipCurrent(callId.value)) return@withAdmissionGate null
        protectedCallId = callId.value
        activeConnection?.takeIf(::originCurrentLocked)?.let {
            EventAuthority(it, CallSignalingEvent.Recovered, recoveryEpisode, mediaCallId = callId.value,
                pushTicket = voipTicket?.takeIf { ticket -> ticket.callId == callId.value })
        }
    }

    override suspend fun confirmIncomingReceipt(callId: CallId) = invokeUnit("ConfirmIncomingReceipt", CallIdDto(callId.value))
    override suspend fun deliveryStatus(callId: CallId) = invokeResult<CallDeliveryStatusDto>("GetCallDeliveryStatus", CallIdDto(callId.value)).toDomain()
    override suspend fun answer(callId: CallId) = invokeUnit("AnswerIncomingCall", CallIdDto(callId.value))
    override suspend fun reject(callId: CallId) = invokeUnit("RejectIncomingCall", CallIdDto(callId.value))
    override suspend fun end(callId: CallId, reason: CallTerminationReason) {
        val cleanup = currentCoroutineContext()[BackgroundLocalCleanup]?.capability
        if (cleanup != null && backgroundCall === cleanup && cleanup.audio.callId == callId.value) {
            val pending = connectionMutex.withLock { pendingOutgoingStart?.takeIf { it.callId == callId } }
            var issuedByAnother = false
            var leaseAlreadyClaimed = false
            val lease = withAdmissionGate { incomingTerminalLeases[callId.value]?.also {
                leaseAlreadyClaimed = it.claimed; it.claimed = true
            } }
            if (leaseAlreadyClaimed) {
                withTimeoutOrNull(OperationTimeoutMillis) { lease?.completed?.await() }
                return
            }
            try {
                // Best effort only on the captured socket. Local cleanup below
                // must work even after close, logout, expiry or remote terminal.
                if (!cleanup.remoteTerminal && (pending != null || !accountBlocked &&
                    (liveBinding(cleanup.audio.binding) || liveSession == null && lease != null) &&
                    activeConnection === cleanup.audio.binding && !cleanup.audio.binding.closed)) {
                    val issue = connectionMutex.withLock {
                        if (lastOutgoingTerminal == callId) {
                            issuedByAnother = true
                            false
                        } else withAdmissionGate {
                            if (cleanup.wireTerminalIssued) false else {
                                cleanup.wireTerminalIssued = true
                                if (pending != null) lastOutgoingTerminal = callId
                                true
                            }
                        }
                    }
                    if (issue) runCatching {
                        // Local resources have already retired independently.
                        // Preserve the original bounded wire obligation before
                        // disconnecting its socket, without borrowing a successor.
                        awaitHost { completion -> host.invoke("EndCall", json.encodeToString(EndCallDto(callId.value,
                            reason.name.lowercase())), false, pending?.binding?.generation ?: cleanup.audio.binding.generation, completion) }
                    }
                }
            } finally {
                lease?.completed?.complete(Unit)
                if (pending != null && !issuedByAnother) connectionMutex.withLock {
                    lastOutgoingTerminal = callId
                    completePendingOutgoingStartLocked(pending)
                }
            }
            return
        }
        val incoming = withAdmissionGate {
            if (callId.value in settledIncomingIds) return
            incomingTerminalLeases[callId.value]?.also { if (it.claimed) return }
                ?: if (callId.value in retiredIncomingIds) throw IncomingActionNotDispatched() else null
        }
        if (incoming != null) {
            val cleanup = currentCoroutineContext()[IncomingTerminalCleanupProof]
            val structured = withAdmissionGate {
                if (cleanup?.leases?.any { it === incoming } == true) {
                    if (incoming.claimed) return
                    incoming.claimed = true
                    true
                } else false
            }
            if (structured) dispatchIncomingTerminal(incoming, reason)
            else dispatchCurrentIncomingTerminal(callId, incoming, reason)
            return
        }
        val origin = connectionMutex.withLock {
            // Keep one bounded terminal tombstone across the next attempt. A
            // repeated old compensation must not resolve fresh credentials.
            if (lastOutgoingTerminal == callId) return
            pendingOutgoingStart?.takeIf { it.callId == callId }?.binding.also {
                if (it != null) lastOutgoingTerminal = callId
            }
        }
        try {
            if (origin != null) {
                // Shared-controller compensation belongs to the original start,
                // even when a newer connection/principal has become current.
                awaitHost { completion -> host.invoke("EndCall",
                    json.encodeToStringArgument(EndCallDto(callId.value, reason.name.lowercase())),
                    false, origin.generation, completion) }
            } else {
                invokeUnit("EndCall", EndCallDto(callId.value, reason.name.lowercase()), allowBackgroundTerminal = true)
            }
        } finally {
            connectionMutex.withLock {
                if (origin != null) {
                    retiredThroughConnectionGeneration = maxOf(retiredThroughConnectionGeneration, origin.generation)
                    if (activeConnection == origin && foregroundAllowed && !shutdownInProgress &&
                        shutdownEpoch == origin.shutdownEpoch) {
                        activeConnection = null
                        scheduleStartOriginRecovery(origin)
                    }
                }
                pendingOutgoingStart?.takeIf { it.callId == callId }?.let(::completePendingOutgoingStartLocked)
            }
        }
    }

    private suspend fun dispatchCurrentIncomingTerminal(callId: CallId, lease: IncomingTerminalLease, reason: CallTerminationReason) {
        // A normal user action cannot borrow the teardown lease after revocation.
        // The adopted authority survives only continuous same-principal recovery.
        if (!lease.authority.check()) throw IncomingActionNotDispatched()
        var claimed = false
        try {
            awaitHost { completion ->
                withAdmissionGate {
                    if (lease.claimed) return@withAdmissionGate completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
                    val binding = lease.currentBinding
                    if (incomingTerminalLeases[callId.value] !== lease || incomingOwners[callId.value] !== lease.authority ||
                        !lease.authority.stillCurrent() || !originCurrentLocked(binding) || lossActive ||
                        lease.currentEpisode != recoveryEpisode) throw IncomingActionNotDispatched()
                    // Both paths claim under the same gate, immediately before SDK
                    // issuance. Failure/timeout after this point is never replayed.
                    lease.claimed = true
                    claimed = true
                    host.invoke("EndCall", json.encodeToString(EndCallDto(callId.value, reason.name.lowercase())),
                        false, binding.generation, completion)
                }
            }
        } finally {
            if (claimed) completeIncomingTerminal(lease)
        }
    }

    private suspend fun dispatchIncomingTerminal(lease: IncomingTerminalLease, reason: CallTerminationReason) {
        try {
            awaitHost { completion ->
                withAdmissionGate {
                    val owner = lease.authority
                    if (activeConnection !== lease.binding || !lease.binding.ready || lease.binding.closed ||
                        !owner.permitsTerminalCleanup()) throw IncomingActionNotDispatched()
                    // No fresh session, reconnect or replacement binding. This
                    // lease retains the originally admitted principal/epoch only.
                    host.invoke("EndCall", json.encodeToString(EndCallDto(owner.incomingId!!, reason.name.lowercase())),
                        false, lease.binding.generation, completion)
                }
            }
        } finally {
            completeIncomingTerminal(lease)
        }
    }

    private fun completeIncomingTerminal(lease: IncomingTerminalLease) {
        withAdmissionGate {
            lease.authority.discarded = true
            rememberBounded(retiredIncomingIds, lease.authority.incomingId!!)
        }
        lease.completed.complete(Unit)
    }

    override suspend fun iceConfiguration(roomId: String): VoiceIceConfiguration {
        val value = invokePrejoinResult<IceConfigurationDto>(roomId, "GetCallIceConfiguration", StringArgumentDto(roomId))
        return VoiceIceConfiguration(
            servers = value.servers.map { IceServer(it.urls, it.username, it.credential) },
            expiresAtUtc = value.expiresAtUtc,
            policy = VoiceIcePolicy.All,
        )
    }

    override suspend fun join(roomId: String, generation: Long): VoiceJoinResult {
        val value = invokePrejoinResult<JoinCallResultDto>(roomId, "JoinCall", JoinCallDto(roomId, generation), confirmJoin = true)
        return VoiceJoinResult(
            roomId = value.callId,
            generation = value.generation,
            participantId = value.participantId,
            isInitiator = value.isInitiator,
            peerPresent = value.peerPresent,
            connectionId = value.connectionId,
            peerParticipantId = value.peerParticipantId,
            peerConnectionId = value.peerConnectionId,
        )
    }

    override suspend fun leave(roomId: String, generation: Long) = Unit
    override suspend fun offer(roomId: String, generation: Long, sessionDescription: String) =
        invokeVoiceUnit("CallOffer", DescriptionDto(roomId, generation, sessionDescription), roomId, generation)
    override suspend fun answer(roomId: String, generation: Long, sessionDescription: String) =
        invokeVoiceUnit("CallAnswer", DescriptionDto(roomId, generation, sessionDescription), roomId, generation)
    override suspend fun iceCandidate(roomId: String, generation: Long, candidate: String, sdpMid: String?, sdpMLineIndex: Int) =
        invokeVoiceUnit("CallIceCandidate", IceCandidateDto(roomId, generation, candidate, sdpMid, sdpMLineIndex), roomId, generation)
    override suspend fun muted(roomId: String, generation: Long, muted: Boolean) =
        invokeVoiceUnit("CallMuteState", MuteDto(roomId, generation, muted), roomId, generation)

    private suspend fun invokeVoiceUnit(method: String, argument: Any, roomId: String, generation: Long) {
        val binding = if (foregroundAllowed) ensureConnected() else withAdmissionGate {
            activeConnection?.takeIf { maintenanceCurrentLocked(it, roomId, generation) ||
                voipCurrent(roomId, it) && voipTicket?.mediaAllowed() == true && mediaGeneration == generation }
        } ?: error("Background call maintenance is unavailable.")
        fun permitted() = withAdmissionGate {
            originCurrentLocked(binding) || maintenanceCurrentLocked(binding, roomId, generation)
        }
        check(permitted())
        awaitHost { completion ->
            check(permitted())
            host.invoke(method, json.encodeToStringArgument(argument), false, binding.generation, completion)
        }
        check(permitted())
    }

    override fun create(
        configuration: VoiceIceConfiguration,
        generation: Long,
        listener: VoiceMediaPeerListener,
    ): VoiceMediaPeer {
        check((foregroundAllowed || voipTicket?.mediaAllowed() == true && voipCurrent()) && !shutdownInProgress) { "Media admission is closed." }
        check(withAdmissionGate { !cleanupDebtLocked() }) { "Previous native cleanup is unresolved." }
        val created = host.createMediaPeer(
            json.encodeToString(configuration.toNative()),
            generation,
        )
        check(created) { "Native WebRTC peer creation failed." }
        val adopted = withAdmissionGate {
            if ((!foregroundAllowed && !(voipTicket?.mediaAllowed() == true && voipCurrent())) || shutdownInProgress) false else {
                mediaGeneration = generation
                mediaListener = listener
                mediaCleanup[generation] = CleanupOperation()
                pruneCleanupLocked()
                true
            }
        }
        if (!adopted) {
            host.mediaOperation("close", null, generation) { }
            error("Native WebRTC admission changed during creation.")
        }
        return NativeVoiceMediaPeer(generation)
    }

    override suspend fun state(permission: PermissionKind): PermissionState = when (permission) {
        PermissionKind.Microphone -> host.microphoneStatus().toPermissionState()
        else -> PermissionState.Unavailable
    }

    override suspend fun requestAfterExplanation(permission: PermissionKind): PermissionState {
        if (permission != PermissionKind.Microphone || !foregroundAllowed) return PermissionState.Unavailable
        return awaitMicrophone().toPermissionState().takeIf { foregroundAllowed } ?: PermissionState.Unavailable
    }

    override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) {
        val proof = currentCoroutineContext()[IncomingPresentationProof] ?: return
        check(proof.authority.incomingId == callId.value && proof.authority.check())
        voipTicket?.takeIf { it.callId == callId.value }?.let {
            check(it.presented && it.current())
            check((host as? NqrbIosVoipCallingHost)?.bindVoipOwner(it.callId, it.epoch, owner.value) == true)
            it.owner = owner
        }
    }
    override suspend fun presentIncoming(callId: CallId, participant: CallParticipant) = Unit

    override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit

    override suspend fun start(owner: CallOwner, callId: CallId, participant: CallParticipant, direction: CallDirection) {
        voipTicket?.takeIf { it.callId == callId.value }?.let {
            check(it.owner == owner && it.accepted && it.current())
            withTimeout(OperationTimeoutMillis) { it.activation.await() }
            check(it.mediaAllowed() && voipCurrent(callId.value))
        }
        val audio = withAdmissionGate {
            val binding = activeConnection?.takeIf(::originCurrentLocked)
                ?: error("Calling audio admission is closed.")
            check(!accountBlocked && !cleanupDebtLocked() && audioOwner == null && owner !in audioCleanup) {
                "Previous native audio ownership is unresolved."
            }
            AudioOwnerBinding(owner, callId.value, binding).also {
                audioOwner = it; audioCleanup[owner] = it.cleanup
            }
        }
        val attempt = checkNotNull(audio.cleanup.audioStart)
        val scene = sceneVersion
        // No admission gate is acquired by this callback: Swift calls it under
        // its registration lock, and Kotlin never invokes the host under ours.
        fun eligible() = attempt.phase.load() in 0..2 && sceneVersion == scene &&
            !accountBlocked && audioOwner === audio && originCurrentLocked(audio.binding)
        try {
            awaitHost(onCancelled = {
                // Cancellation/timeout can happen on another thread while the
                // issuer is still entering Swift. Fence the reserved ticket
                // immediately; waiting for this stack's catch would be too late.
                attempt.phase.compareAndSet(0, 3)
                attempt.phase.compareAndSet(1, 3)
            }) { completion ->
                check(eligible() && attempt.phase.compareAndSet(0, 1)) { "Audio start retired before submission." }
                host.startAudioAttempt(owner.value, attempt.id, ::eligible, completion)
            }
            withAdmissionGate {
                check(eligible() && attempt.phase.compareAndSet(1, 2)) { "Calling audio admission changed." }
            }
        } catch (error: Throwable) {
            attempt.phase.store(3)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                end(owner, CallTerminationReason.Failed, CallCleanupResult.Unknown)
            }
            throw error
        }
        withAdmissionGate {
            pruneCleanupLocked()
        }
    }

    override suspend fun markActive() = Unit
    override suspend fun markActive(owner: CallOwner) {
        if ((!foregroundAllowed && !voipCurrent()) || shutdownInProgress) return
        host.markAudioActive(owner.value)
        withAdmissionGate { audioOwner?.takeIf { it.owner == owner && originCurrentLocked(it.binding) }?.markedActive = true }
    }

    override suspend fun requestRoute(route: CallAudioRoute): CallAudioRoute = CallAudioRoute.System

    override suspend fun requestRoute(owner: CallOwner, route: CallAudioRoute): CallAudioRoute {
        val audio = audioOwner?.takeIf { it.owner == owner }
        val previous = audio?.route ?: CallAudioRoute.System
        val version = sceneVersion
        if (!foregroundAllowed || shutdownInProgress) return previous
        val payload = try { awaitHost { completion ->
            if (!foregroundAllowed || sceneVersion != version) throw CancellationException("Route admission expired")
            host.requestAudioRoute(owner.value, route.name.lowercase(), completion)
        } } catch (_: Exception) { return previous }
        if (!foregroundAllowed || sceneVersion != version || audioOwner !== audio) return previous
        return payload?.let { runCatching { json.decodeFromString<AudioSnapshotDto>(it).route.toCallAudioRoute() }.getOrNull() }
            ?.also { audio?.route = it } ?: previous
    }

    override suspend fun end(reason: CallTerminationReason) = Unit

    override suspend fun end(owner: CallOwner, reason: CallTerminationReason, mediaCleanup: CallCleanupResult): CallCleanupResult =
        try {
            closeAudio(owner).also { result -> withAdmissionGate {
                if (result == CallCleanupResult.Succeeded && audioOwner?.owner == owner && backgroundCall == null) audioOwner = null
                pruneCleanupLocked()
            } }
        } catch (_: Throwable) {
            CallCleanupResult.Unknown
        }

    override fun onSignalREvent(name: String, payloadJson: String, connectionGeneration: Long) {
        authorityChanged()
        withAdmissionGate {
        val binding = activeConnection?.takeIf { it.generation == connectionGeneration &&
            (originCurrentLocked(it) && (liveSession == null && !accountBlocked || liveCredential(it, liveSession?.invoke(), 0)) || backgroundCall?.let { cap ->
                maintenanceCurrentLocked(it, cap.audio.callId) ||
                    name in setOf("CallEnded", "CallRejected", "CallDeliveryChanged") && terminalCurrentLocked(it, cap.audio.callId)
            } == true) }
            ?: return@withAdmissionGate
        fun emitVoice(signal: VoiceSignal, room: String, generation: Long) {
            if (foregroundAllowed || voipCurrent(room, binding) && voipTicket?.mediaAllowed() == true || maintenanceCurrentLocked(binding, room, generation)) mutableSignals.tryEmit(signal)
        }
        runCatching {
            when (name) {
                "CallOffered" -> json.decodeFromString<CallOfferedDto>(payloadJson).let { value ->
                    val id = canonicalIncomingId(value.callId) ?: return@let
                    if (value.applicationContext.equals(NqrbApplicationContext, ignoreCase = true) &&
                        value.callerMembershipId.isNotBlank() && value.callerMembershipId != binding.membershipId
                    ) enqueueLocked(binding, value.toOffered(), id)
                }
                "CallPeerJoined" -> json.decodeFromString<PeerEventDto>(payloadJson).let { emitVoice(it.toJoined(), it.callId, it.receiverGeneration) }
                "CallPeerLeft" -> json.decodeFromString<PeerEventDto>(payloadJson).let { emitVoice(it.toLeft(), it.callId, it.receiverGeneration) }
                "CallOffer" -> json.decodeFromString<DescriptionEventDto>(payloadJson).let { emitVoice(it.toOffer(), it.callId, it.receiverGeneration) }
                "CallAnswer" -> json.decodeFromString<DescriptionEventDto>(payloadJson).let { emitVoice(it.toAnswer(), it.callId, it.receiverGeneration) }
                "CallIceCandidate" -> json.decodeFromString<IceCandidateEventDto>(payloadJson).let { emitVoice(it.toSignal(), it.callId, it.receiverGeneration) }
                "CallMuteState" -> json.decodeFromString<MuteEventDto>(payloadJson).let { emitVoice(it.toSignal(), it.callId, it.receiverGeneration) }
                "CallEnded" -> json.decodeFromString<CallEndedDto>(payloadJson).let { value ->
                    val callId = CallId(value.callId)
                    enqueueLocked(binding, when (value.reason.lowercase()) {
                        "cancelled" -> CallSignalingEvent.Cancelled(callId)
                        "rejected" -> CallSignalingEvent.Rejected(callId)
                        "expired" -> CallSignalingEvent.Expired(callId)
                        else -> CallSignalingEvent.RemoteEnded(callId)
                    }, value.callId, terminal = true)
                }
                "CallRejected" -> json.decodeFromString<CallStateDto>(payloadJson).let {
                    enqueueLocked(binding, CallSignalingEvent.Rejected(CallId(it.callId)), it.callId, terminal = true)
                }
                "CallDeliveryChanged" -> json.decodeFromString<CallDeliveryStatusDto>(payloadJson).toDomain().let {
                    enqueueLocked(binding, CallSignalingEvent.DeliveryUpdated(it), it.callId.value, it.terminal)
                }
            }
        }
        }
    }

    override fun onSignalRInterrupted(connectionGeneration: Long) {
        backgroundCall?.takeIf { it.audio.binding.generation == connectionGeneration }?.let { revokeBackground(it); return }
        if (!foregroundAllowed) {
            withAdmissionGate { if (activeConnection?.generation == connectionGeneration) lossActive = true }
            return
        }
        withAdmissionGate {
            val binding = activeConnection?.takeIf { it.generation == connectionGeneration && originCurrentLocked(it) }
                ?: return@withAdmissionGate
            interruptLocked(binding)
        }
    }

    override fun onSignalRRecovered(connectionGeneration: Long) {
        if (!foregroundAllowed) return
        withAdmissionGate {
            val binding = activeConnection?.takeIf { it.generation == connectionGeneration && originCurrentLocked(it) }
                ?: return@withAdmissionGate
            recoverLocked(binding)
        }
    }

    override fun onSignalRClosed(connectionGeneration: Long) {
        val interruptedVoip = withAdmissionGate {
            activeConnection?.takeIf { it.generation == connectionGeneration }?.let { binding ->
                exactVoipOwnerLocked(binding)?.also {
                    binding.closed = true
                    binding.ready = false
                    if (bindingReady.value === binding) bindingReady.value = null
                }
            }
        }
        if (interruptedVoip != null) { onVoipInterrupted(interruptedVoip); return }
        backgroundCall?.takeIf { it.audio.binding.generation == connectionGeneration }?.let {
            withAdmissionGate { it.audio.binding.closed = true }
            revokeBackground(it)
            return
        }
        if (!foregroundAllowed) {
            withAdmissionGate { activeConnection?.takeIf { it.generation == connectionGeneration }?.closed = true }
            return
        }
        val binding = withAdmissionGate {
            activeConnection?.takeIf { it.generation == connectionGeneration && !it.closed &&
                it.shutdownEpoch == shutdownEpoch && it.principalEpoch == principalEpoch &&
                it.accountKey == principalKey && foregroundAllowed && !shutdownInProgress }?.also {
                interruptLocked(it)
                it.closed = true
                bindingReady.value = null
                activeConnection = null
            }
        } ?: return
        pendingOutgoingStart?.takeIf { it.binding == binding && it.callId == null }?.let {
            host.abandonOutgoingStart(it.attemptId, binding.generation)
        }
        val reconnectEpoch = shutdownEpoch
        reconnectJob?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val reconnect = connectionMutex.withLock {
                    val allowed = activeConnection == null &&
                        this@NqrbIosCallingBridge.connectionGeneration == binding.generation &&
                        reconnectEpoch == shutdownEpoch && foregroundAllowed && !shutdownInProgress
                    allowed
                }
                if (!reconnect) return@launch
                for (delayMillis in ReconnectDelaysMillis) {
                    if (delayMillis > 0) delay(delayMillis)
                    val attemptAllowed = connectionMutex.withLock {
                        reconnectEpoch == shutdownEpoch && foregroundAllowed && !shutdownInProgress
                    }
                    if (!attemptAllowed) return@launch
                    val current = runCatching { currentAuthorizedSession() }.getOrNull() ?: return@launch
                    if (current.connectionAccountKey() != binding.credentialKey.substringBeforeLast('\u0000')) return@launch
                    val replacement = runCatching {
                        ensureConnected(reconnectEpoch, recoverInitialFailure = false,
                            expectedAccountKey = binding.credentialKey.substringBeforeLast('\u0000'))
                    }.getOrNull() ?: continue
                    val recoveryAllowed = connectionMutex.withLock {
                        val allowed = reconnectEpoch == shutdownEpoch && activeConnection == replacement &&
                            replacement.shutdownEpoch == reconnectEpoch && foregroundAllowed && !shutdownInProgress
                        if (allowed) withAdmissionGate { recoverLocked(replacement) }
                        allowed
                    }
                    if (!recoveryAllowed) return@launch
                    return@launch
                }
            } finally {
                if (reconnectJob === kotlinx.coroutines.currentCoroutineContext()[Job]) reconnectJob = null
            }
        }
        reconnectJob = job
        job.start()
    }

    override fun onPeerIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int, mediaGeneration: Long) {
        if (mediaCallbackAllowed(mediaGeneration)) mediaListener?.onIceCandidate(candidate, sdpMid, sdpMLineIndex)
    }

    override fun onPeerState(state: String, mediaGeneration: Long) {
        if (this.mediaGeneration != mediaGeneration) return
        if (!foregroundAllowed && state in setOf("disconnected", "failed", "closed")) {
            val interrupted = withAdmissionGate {
                activeConnection?.let(::exactVoipOwnerLocked)?.takeIf {
                    audioOwner?.owner == it.owner && this.mediaGeneration == mediaGeneration
                }
            }
            if (interrupted != null) { onVoipInterrupted(interrupted); return }
        }
        if (!foregroundAllowed && state != "connected") withAdmissionGate { lossActive = true }
        backgroundCall?.takeIf { it.media == mediaGeneration && state != "connected" }?.let {
            revokeBackground(it); return
        }
        if (!mediaCallbackAllowed(mediaGeneration)) return
        state.toVoicePeerState()?.let { mediaListener?.onConnectionState(it) }
    }

    override fun onPeerStats(payloadJson: String, mediaGeneration: Long) {
        if (!mediaCallbackAllowed(mediaGeneration)) return
        runCatching { json.decodeFromString<MediaStatsDto>(payloadJson).toDomain() }
            .getOrNull()?.let { mediaListener?.onStats(it) }
    }

    override fun onAudioAction(owner: String, action: String, value: String?) {
        if (!foregroundAllowed) {
            val cap = backgroundCall
            if (cap == null) {
                if (action == "end") withAdmissionGate { audioOwner?.takeIf { it.owner.value == owner }?.markedActive = false }
                return
            }
            if (cap.audio.owner.value != owner) return
            if (action == "end") revokeBackground(cap)
            return
        }
        val callOwner = runCatching { CallOwner(owner) }.getOrNull() ?: return
        if (action == "route") withAdmissionGate {
            audioOwner?.takeIf { it.owner == callOwner }?.route = value?.toCallAudioRoute() ?: CallAudioRoute.System
        }
        val platformAction = when (action) {
            "end" -> CallPlatformAction.End
            "route" -> CallPlatformAction.RouteChanged(value?.toCallAudioRoute() ?: CallAudioRoute.System)
            "availableRoutes" -> CallPlatformAction.AvailableRoutesChanged(
                value.orEmpty().split(',').mapNotNull(String::toCallAudioRouteOrNull).toSet(),
            )
            else -> return
        }
        mutableTargetedActions.tryEmit(TargetedCallPlatformAction(callOwner, platformAction))
    }

    private fun mediaCallbackAllowed(generation: Long): Boolean {
        authorityChanged()
        return withAdmissionGate {
            mediaGeneration == generation && (foregroundAllowed || voipTicket?.mediaAllowed() == true && voipCurrent() || backgroundCall?.let {
                maintenanceCurrentLocked(it.audio.binding, it.audio.callId, generation)
            } == true)
        }
    }

    /** Local teardown only: no new authority, reconnect or successor adoption.
     * Capture the exact admitted owner before close/loss suppresses projection. */
    private fun exactVoipOwnerLocked(binding: ConnectionBinding): NqrbIosVoipTicket? =
        voipTicket?.takeIf { ticket ->
            ticket.owner != null && ticket.connection == binding.generation &&
                ticket.account == binding.accountKey && activeConnection === binding &&
                binding.shutdownEpoch == shutdownEpoch && binding.principalEpoch == principalEpoch &&
                callSnapshot()?.callId?.value == ticket.callId &&
                incomingTerminalLeases[ticket.callId]?.let {
                    it.binding === binding && it.authority.pushMatches(ticket)
                } == true
        }

    private fun originCurrentLocked(binding: ConnectionBinding) =
        activeConnection === binding && !binding.closed && binding.ready && (foregroundAllowed || voipCurrent(binding = binding)) && !shutdownInProgress &&
            binding.shutdownEpoch == shutdownEpoch && binding.principalEpoch == principalEpoch &&
            binding.accountKey == principalKey

    private fun eventKey(epoch: Long, id: String) = "$epoch:$id"

    private fun rememberBounded(set: LinkedHashSet<String>, key: String) {
        set.remove(key)
        set.add(key)
        if (set.size > 128) set.remove(set.first())
    }

    private fun invalidateEventEpochLocked() {
        // Revocation stops new wire authority, not an authenticated terminal
        // already owed to this exact active owner. Keep its mailbox slot too:
        // refresh can race either before emission or while resolve is suspended.
        receivedTerminals.entries.removeAll { (_, receipt) ->
            (!terminalProjectionCurrent(receipt)).also { if (it) receipt.pending = false }
        }
        pendingTerminals.entries.removeAll { (key, scoped) ->
            receivedTerminals[key]?.sequence != scoped.sequence
        }
        principalEpoch += 1
        eventWatermark += 1
        recoveryEpisode += 1
        lossActive = false
        bindingReady.value = null
        offerAuthorities.forEach { it.discarded = true }
        offerAuthorities.clear()
        incomingOwners.keys.forEach { rememberBounded(retiredIncomingIds, it) }
        incomingOwners.clear()
        pendingOffers.clear()
        pendingDelivery.clear()
        pendingInterrupted = null
        pendingRecovered = null
        protectedCallId = null
    }

    private fun terminalProjectionCurrent(receipt: TerminalReceipt): Boolean {
        val audio = audioOwner ?: backgroundCall?.audio ?: return false
        val snapshot = callSnapshot()
        return receipt.pending && receipt.owner != null && receipt.owner == audio.owner &&
            receipt.callId == audio.callId && receipt.epoch == audio.binding.principalEpoch &&
            // A positively authenticated same-principal replacement socket can
            // deliver the terminal for audio still owned by the original socket.
            // EventAuthority separately pins the actual source connection.
            snapshot?.applicationContext == NqrbApplicationContext && snapshot.callId?.value == receipt.callId &&
            snapshot.state in setOf(CallState.Active, CallState.Ending)
    }

    private fun interruptLocked(binding: ConnectionBinding) {
        if (lossActive) return
        lossActive = true
        recoveryEpisode += 1 // Invalidates an in-flight recovery immediately, before any await.
        pendingRecovered = null
        enqueueLocked(binding, CallSignalingEvent.Interrupted)
    }

    private fun recoverLocked(binding: ConnectionBinding) {
        if (!originCurrentLocked(binding) || !lossActive) return
        lossActive = false
        enqueueLocked(binding, CallSignalingEvent.Recovered)
    }

    private fun enqueueLocked(binding: ConnectionBinding, event: CallSignalingEvent, id: String? = null, terminal: Boolean = false) {
        val key = id?.let { eventKey(binding.principalEpoch, it) }
        if (key in receivedTerminals) return // first terminal is immutable; no second payload can replace its debt
        if (event is CallSignalingEvent.DeliveryUpdated && key != null) {
            val snapshotRevision = callSnapshot()?.takeIf { it.callId == event.status.callId }?.delivery?.revision ?: -1
            val previous = maxOf(deliveryRevisions[key] ?: -1, snapshotRevision)
            if (event.status.revision <= previous) return
            deliveryRevisions[key] = event.status.revision
            while (deliveryRevisions.size > 128) deliveryRevisions.remove(deliveryRevisions.keys.first())
        }
        if (!foregroundAllowed) {
            if (event is CallSignalingEvent.IncomingOffered || !voipCurrent(id, binding) &&
                !(if (terminal || event is CallSignalingEvent.DeliveryUpdated) terminalCurrentLocked(binding, id)
                    else maintenanceCurrentLocked(binding, id))) return
        }
        if (event is CallSignalingEvent.IncomingOffered && (key in terminalIds || key in dismissedIds || id in retiredIncomingIds ||
                pendingOffers.containsKey(key) || incomingOwners.containsKey(id) ||
                offerAuthorities.any { it.incomingId == id && !it.discarded && !it.terminal })) return
        if (terminal && key != null) {
            rememberBounded(terminalIds, key)
            pendingOffers.remove(key)
            pendingDelivery.remove(key)
            offerAuthorities.filter { it.incomingId == id && it.origin.principalEpoch == binding.principalEpoch }
                .forEach { it.terminal = true }
            if (protectedCallId != id) incomingOwners[id]?.terminal = true
            voipTicket?.takeIf { it.callId == id && it.owner == null }?.let { ticket ->
                scope.launch {
                    kotlinx.coroutines.yield() // Never invoke lifecycle cleanup under admissionGate.
                    if (voipTicket === ticket) onVoipRevoked(ticket.callId)
                }
            }
        }
        val sequence = ++eventWatermark
        val receipt = if (terminal && id != null) TerminalReceipt(binding.principalEpoch, id, binding.generation,
            sequence, audioOwner?.takeIf { it.callId == id }?.owner) else null
        val authority = EventAuthority(binding, event, recoveryEpisode, terminalReceipt = receipt,
            pushTicket = voipTicket?.takeIf { it.callId == id })
        val scoped = ScopedCallEvent(event, sequence, authority)
        if (terminal && key != null) {
            // Keep authenticated provenance even after the mailbox has emitted
            // to a consumer suspended in its foreground authority lookup.
            receivedTerminals[key] = checkNotNull(receipt)
            while (receivedTerminals.size > 33) receivedTerminals.keys.firstOrNull {
                val owner = receivedTerminals[it]?.owner
                owner == null || owner != audioOwner?.owner
            }?.let { receivedTerminals.remove(it)?.pending = false } ?: break
            backgroundCall?.takeIf { it.audio.owner == receipt.owner && it.audio.callId == id }?.remoteTerminal = true
        }
        when (event) {
            CallSignalingEvent.Interrupted -> pendingInterrupted = scoped
            CallSignalingEvent.Recovered -> pendingRecovered = scoped
            is CallSignalingEvent.IncomingOffered -> {
                offerAuthorities.add(authority)
                while (offerAuthorities.size > 32) {
                    val obsolete = offerAuthorities.first()
                    obsolete.discarded = true
                    offerAuthorities.remove(obsolete)
                    pendingOffers.remove(eventKey(obsolete.origin.principalEpoch, obsolete.incomingId!!))
                    offerOverflowCount += 1 // Phase counter only; never log payloads or synthesize Busy.
                }
                pendingOffers[key!!] = scoped
            }
            else -> if (key != null) {
                val target = if (terminal) pendingTerminals else pendingDelivery
                val previous = target[key]?.event as? CallSignalingEvent.DeliveryUpdated
                if (event !is CallSignalingEvent.DeliveryUpdated || previous == null ||
                    event.status.revision > previous.status.revision) target[key] = scoped
                // Keep a separate reserved slot for the adopted/active call.
                while (target.size > 33) target.keys.firstOrNull { it != eventKey(principalEpoch, protectedCallId.orEmpty()) }
                    ?.let { target.remove(it) } ?: break
            }
        }
        eventWakeup.trySend(Unit) // Conflation is intentional; all work remains in the mailbox.
    }

    private inner class EventAuthority(
        val origin: ConnectionBinding,
        private val event: CallSignalingEvent,
        private val episode: Long,
        private val mediaCallId: String? = null,
        private val terminalReceipt: TerminalReceipt? = null,
        private val pushTicket: NqrbIosVoipTicket? = null,
    ) : CallEventAuthority {
        val incomingId = (event as? CallSignalingEvent.IncomingOffered)?.callId?.value
        @Volatile var discarded = false
        @Volatile var terminal = false
        @Volatile private var adopted = false
        @Volatile private var answering = false
        @Volatile private var resolvedBinding = origin
        @Volatile private var validated: IncomingCallDto? = null
        private var validatedEvent: CallSignalingEvent.IncomingOffered? = null
        @Volatile private var expiry: Long? = null
        @Volatile var terminalCleanupBinding: ConnectionBinding? = null
        private val admissionScene = sceneVersion
        private var replacementAttempted = false
        private val resolution = Mutex()
        override val quietAdmission = true
        override val offerExpiresAtEpochMillis get() = expiry
        override val incomingPresentationContext: CoroutineContext get() = IncomingPresentationProof(this)

        private fun target(): String? = mediaCallId ?: incomingId?.takeIf { adopted } ?: when (val value = event) {
            is CallSignalingEvent.RemoteEnded -> value.callId.value
            is CallSignalingEvent.Cancelled -> value.callId.value
            is CallSignalingEvent.Rejected -> value.callId.value
            is CallSignalingEvent.Expired -> value.callId.value
            is CallSignalingEvent.DeliveryUpdated -> value.status.callId.value
            else -> null
        }

        private fun cleanupOwner(cap: BackgroundCapability) = cap.audio.binding === origin &&
            target() == cap.audio.callId && (adopted || mediaCallId != null)

        private fun exactTerminalProjection(): Boolean {
            val receipt = terminalReceipt ?: return false
            // This authority holds its own immutable event receipt. The volatile
            // revocation bit avoids an unsynchronized mailbox-map read here. It
            // grants only this event's local projection, never new wire ingress.
            return receipt.connection == origin.generation && receipt.epoch == origin.principalEpoch &&
                receipt.callId == target() && terminalProjectionCurrent(receipt)
        }

        private fun backgroundCurrent(): Boolean {
            val cap = backgroundCall ?: return false
            if (cap.audio.binding !== origin || target() != cap.audio.callId || episode != recoveryEpisode) return false
            // Remote terminal resolution survives its own media retirement. New
            // actions cannot use this authority: their dispatch is foreground-only.
            if (cap.remoteTerminal && incomingId == null && mediaCallId == null)
                return terminalCurrentLocked(origin, target())
            return maintenanceCurrentLocked(origin, target())
        }

        private fun pushCurrent() = pushTicket != null && voipTicket === pushTicket && voipCurrent(incomingId ?: mediaCallId, resolvedBinding)
        fun pushMatches(ticket: NqrbIosVoipTicket) = pushTicket === ticket

        private fun continuous() = !discarded && (foregroundAllowed || pushCurrent()) && !shutdownInProgress &&
            origin.shutdownEpoch == shutdownEpoch && origin.principalEpoch == principalEpoch && origin.accountKey == principalKey &&
            (pushCurrent() || incomingId == null || adopted || admissionScene == sceneVersion)

        override fun stillCurrent(): Boolean {
            if (exactTerminalProjection()) return true
            terminalCleanupBinding?.let { return permitsTerminalCleanup() }
            if (!foregroundAllowed && !pushCurrent()) {
                val cap = backgroundCall
                if (cap != null && sceneMode == SceneMode.Draining && cleanupOwner(cap)) return true
                return !discarded && backgroundCurrent()
            }
            terminalCleanupBinding?.let {
                // This only keeps shared local teardown alive. check() requires
                // the private proof, and wire cleanup separately requires A.
                return permitsTerminalCleanup()
            }
            if (!continuous()) return false
            return when (event) {
                CallSignalingEvent.Interrupted -> episode == recoveryEpisode
                CallSignalingEvent.Recovered -> episode == recoveryEpisode && !lossActive && originCurrentLocked(origin)
                is CallSignalingEvent.IncomingOffered -> !terminal && (adopted || originCurrentLocked(resolvedBinding)) &&
                    (answering || expiry?.let { it > nowEpochMillis() } != false)
                else -> true // Authenticated terminal/delivery may survive a continuous same-principal roll.
            }
        }

        private suspend fun freshPrincipal(): Boolean {
            val current = freshSession()
            return current?.connectionAccountKey() == origin.accountKey && continuous()
        }

        private suspend fun freshSession(): MobileSession? = try { currentAuthorizedSession(pushTicket) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }

        override suspend fun check(): Boolean {
            val localTerminal = currentCoroutineContext()[IncomingTerminalCleanupProof]
            if (localTerminal?.leases?.any { it.authority === this && it.binding === terminalCleanupBinding } == true)
                return stillCurrent()
            if (!foregroundAllowed && !pushCurrent()) {
                if (exactTerminalProjection()) return true
                val cap = currentCoroutineContext()[BackgroundLocalCleanup]?.capability
                if (cap != null && backgroundCall === cap && cleanupOwner(cap)) return true
                return !discarded && backgroundCurrent()
            }
            val cleanup = currentCoroutineContext()[IncomingTerminalCleanupProof]
            if (cleanup?.leases?.any { it.authority === this && it.binding === terminalCleanupBinding } == true)
                return stillCurrent()
            val current = freshSession()
            if (exactTerminalProjection()) return true // recheck AFTER this independent suspension
            if (current?.connectionAccountKey() != origin.accountKey || !continuous()) return false
            if (incomingId != null && !adopted && current.connectionCredentialKey() != resolvedBinding.credentialKey) return false
            return stillCurrent()
        }

        override suspend fun resolve(event: CallSignalingEvent): CallSignalingEvent? {
            resolution.lock()
            var resolved = false
            try { return resolveLocked(event).also { resolved = it != null } }
            finally {
                if (!resolved && incomingId != null) withAdmissionGate {
                    if (!adopted) {
                        discarded = true
                        offerAuthorities.remove(this)
                        val key = eventKey(origin.principalEpoch, incomingId)
                        if (pendingOffers[key]?.authority === this) pendingOffers.remove(key)
                    }
                }
                resolution.unlock()
            }
        }

        private suspend fun resolveLocked(event: CallSignalingEvent): CallSignalingEvent? {
            if (event !== this.event && event !== validatedEvent) return null
            if (!foregroundAllowed && exactTerminalProjection()) return event
            if (!foregroundAllowed && !pushCurrent()) return event.takeIf {
                incomingId == null && !discarded && backgroundCurrent()
            }
            val fresh = freshPrincipal()
            if (exactTerminalProjection()) return event
            if (!foregroundAllowed && !pushCurrent()) return event.takeIf { incomingId == null && !discarded && backgroundCurrent() }
            if (!fresh) return null
            if (incomingId == null) return event.takeIf { stillCurrent() }
            if (terminal || discarded) return null
            if (!originCurrentLocked(resolvedBinding) && !adopted) return replacementIncoming(event as CallSignalingEvent.IncomingOffered)
            if (validated == null && !validateSafely(resolvedBinding)) return replacementIncoming(event as CallSignalingEvent.IncomingOffered)
            return validatedEvent?.takeIf { check() }
        }

        private suspend fun validateOn(binding: ConnectionBinding): Boolean {
            if (freshSession()?.connectionCredentialKey() != binding.credentialKey ||
                !continuous() || !originCurrentLocked(binding) || terminal || discarded) return false
            val payload = awaitHost { completion ->
                withAdmissionGate {
                    check(continuous() && originCurrentLocked(binding) && !terminal && !discarded)
                }
                host.invoke("GetIncomingCall", json.encodeToString(CallIdDto(incomingId!!)), true, binding.generation, completion)
            } ?: return false
            val value = json.decodeFromString<IncomingCallDto>(payload)
            val expires = runCatching { Instant.parse(value.expiresAtUtc).toEpochMilliseconds() }.getOrNull() ?: return false
            if (pushTicket != null && expires != pushTicket.expiresAt) return false
            if (canonicalIncomingId(value.callId) != incomingId || value.applicationContext != NqrbApplicationContext ||
                canonicalIncomingId(value.callerMembershipId) == null || value.callerMembershipId == binding.membershipId) return false
            if (expires <= nowEpochMillis()) {
                withAdmissionGate {
                    if (continuous() && originCurrentLocked(binding) && !discarded) {
                        terminal = true
                        rememberBounded(terminalIds, eventKey(origin.principalEpoch, incomingId!!))
                    }
                }
                return false
            }
            if (freshSession()?.connectionCredentialKey() != binding.credentialKey) return false
            return withAdmissionGate {
                if (!continuous() || !originCurrentLocked(binding) || terminal || discarded) false
                else { resolvedBinding = binding; validated = value; validatedEvent = value.toOffered(); expiry = expires; true }
            }
        }

        private suspend fun validateSafely(binding: ConnectionBinding): Boolean = try { validateOn(binding) }
        catch (_: TimeoutCancellationException) { false }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }

        override suspend fun prepareIncoming(event: CallSignalingEvent.IncomingOffered) =
            resolve(event) as? CallSignalingEvent.IncomingOffered

        override suspend fun replacementIncoming(event: CallSignalingEvent.IncomingOffered): CallSignalingEvent.IncomingOffered? {
            val allowed = withAdmissionGate {
                if (!continuous() || terminal || adopted || replacementAttempted || originCurrentLocked(resolvedBinding)) false
                else { replacementAttempted = true; true }
            }
            if (!allowed || !freshPrincipal()) return null
            // Readiness belongs to an already running same-account replacement.
            // No connect, Start, generic account resolution, retries or polling here.
            val replacement = withTimeoutOrNull(OperationTimeoutMillis) {
                bindingReady.first { it != null || !continuous() }
            } ?: return null
            if (replacement.generation != origin.generation + 1 || replacement.accountKey != origin.accountKey ||
                replacement.principalEpoch != origin.principalEpoch || !validateSafely(replacement)) return null
            return validatedEvent?.takeIf { check() }
        }

        override fun adopted() = withAdmissionGate {
            if (incomingId == null) return@withAdmissionGate
            if ((!foregroundAllowed && !pushCurrent()) || !stillCurrent()) discarded = true else {
                adopted = true
                incomingOwners[incomingId!!] = this
                incomingTerminalLeases[incomingId] = IncomingTerminalLease(this, resolvedBinding, recoveryEpisode)
                while (incomingTerminalLeases.size > 4) incomingTerminalLeases.keys.firstOrNull { it != incomingId }?.let {
                    incomingTerminalLeases.remove(it)
                    rememberBounded(retiredIncomingIds, it)
                } ?: break
                while (incomingOwners.size > 4) incomingOwners.keys.firstOrNull { it != incomingId }?.let {
                    incomingOwners.remove(it)?.discarded = true
                    rememberBounded(retiredIncomingIds, it)
                } ?: break
                protectedCallId = incomingId
            }
            offerAuthorities.remove(this)
            Unit
        }
        override fun answering() { answering = true }
        override fun actionNotDispatched() { answering = false }
        fun permitsTerminalCleanup() = pushTicket?.ending == true || !discarded && !terminal &&
            (answering || expiry?.let { it > nowEpochMillis() } == true)
    }

    private class IncomingPresentationProof(val authority: EventAuthority) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<IncomingPresentationProof>
    }

    private class IncomingTerminalCleanupProof(val leases: List<IncomingTerminalLease>) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<IncomingTerminalCleanupProof>
    }

    private fun canonicalIncomingId(value: String): String? = runCatching {
        Uuid.parse(value).toString().takeIf { it.equals(value, ignoreCase = true) && it != "00000000-0000-0000-0000-000000000000" }
    }.getOrNull()

    private suspend fun ensureConnected(expectedShutdownEpoch: Long = shutdownEpoch, recoverInitialFailure: Boolean = true,
        expectedAccountKey: String? = null, expectedCredentialKey: String? = null,
        expectedEmptyGeneration: Long? = null, voip: NqrbIosVoipTicket? = null): ConnectionBinding {
        fun admission() = foregroundAllowed || voip != null && voipTicket === voip && voip.current() && !accountBlocked
        check(admission())
        val session = currentAuthorizedSession(voip) ?: throw IllegalStateException("Mobile session is unavailable.")
        if (session.identity.applicationKey != NqrbApplicationContext) throw IllegalStateException("Invalid application context.")
        val credentialKey = session.connectionCredentialKey()
        return connectionMutex.withLock {
            val preparation = withAdmissionGate {
                check(expectedShutdownEpoch == shutdownEpoch && admission() && !shutdownInProgress) {
                    "Calling authority changed while resolving the mobile session."
                }
                check((voip == null || !cleanupDebtLocked()) && voipTicket?.let { ticket ->
                    ticket.ending || activeConnection?.let { it.generation == ticket.connection && it.closed } == true
                } != true) { "Previous native cleanup is unresolved." }
                check(expectedAccountKey == null || session.connectionAccountKey() == expectedAccountKey) {
                    "Calling account changed before recovery."
                }
                check(expectedCredentialKey == null || credentialKey == expectedCredentialKey) {
                    "Calling credentials changed before recovery."
                }
                check(expectedEmptyGeneration == null ||
                    (activeConnection == null && connectionGeneration == expectedEmptyGeneration)) {
                    "Calling recovery was superseded."
                }
                activeConnection?.takeIf {
                    originCurrentLocked(it) && it.credentialKey == credentialKey && it.generation > retiredThroughConnectionGeneration &&
                        it.generation > invalidatedThroughAdmissionGeneration
                }?.let { return@withLock it }
                val stale = activeConnection
                // Credential replacement and empty-binding recovery also close all
                // previously issued admissions before minting the next generation.
                invalidateAdmissionLocked()
                pendingOutgoingStart?.takeIf { it.binding == stale && it.callId == null }?.let {
                    host.abandonOutgoingStart(it.attemptId, it.binding.generation)
                    completePendingOutgoingStartLocked(it)
                }
                connectionGeneration += 1
                val generation = connectionGeneration
                activeConnection = null
                bindingReady.value = null
                stale to ConnectionBinding(credentialKey, generation, session.identity.membershipId, expectedShutdownEpoch,
                    session.connectionAccountKey(), principalEpoch)
            }
            val (stale, binding) = preparation
            val generation = binding.generation
            if (voip != null) {
                voip.connection = generation
                voip.ownsConnection = true
                check((host as? NqrbIosVoipCallingHost)?.bindVoipConnection(voip.callId, voip.epoch, generation) == true)
            }
            stale?.let { runCatching { awaitHost { completion -> host.disconnect(it.generation, completion) } } }
            activeConnection = binding
            try {
                awaitConnection(session.accessToken, generation)
                val current = currentAuthorizedSession(voip)
                if (!admission() || shutdownInProgress || shutdownEpoch != expectedShutdownEpoch ||
                    activeConnection != binding || current?.connectionCredentialKey() != credentialKey
                ) {
                    runCatching { awaitHost { completion -> host.disconnect(generation, completion) } }
                    throw IllegalStateException("Calling authority changed while connecting.")
                }
                withAdmissionGate {
                    check(binding.principalEpoch == principalEpoch && binding.accountKey == principalKey && !binding.closed)
                    binding.ready = true
                    bindingReady.value = binding
                }
                binding
            } catch (error: Throwable) {
                if (activeConnection == binding) activeConnection = null
                host.disconnect(generation) {}
                if (recoverInitialFailure && (error !is CancellationException || error is TimeoutCancellationException)) {
                    scheduleInitialRecovery(expectedShutdownEpoch, session)
                }
                throw error
            }
        }
    }

    private inline fun <T> withAdmissionGate(action: () -> T): T {
        while (!admissionGate.compareAndSet(0, 1)) { /* synchronous, bounded critical sections only */ }
        try { return action() } finally { admissionGate.store(0) }
    }

    private fun invalidateAdmissionLocked() {
        invalidatedThroughAdmissionGeneration = maxOf(invalidatedThroughAdmissionGeneration, connectionGeneration)
        host.invalidateOutgoingStartAdmission(connectionGeneration)
    }

    // A failed start retires only its origin. Recover signaling for incoming calls
    // without replaying Start, changing credentials or racing a replacement socket.
    private fun scheduleStartOriginRecovery(binding: ConnectionBinding) {
        if (reconnectJob?.isActive == true || shutdownEpoch != binding.shutdownEpoch ||
            !foregroundAllowed || shutdownInProgress) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var expectedGeneration = binding.generation
            try {
                for (wait in longArrayOf(1_000L, 3_000L, 6_000L)) {
                    delay(wait)
                    val allowed = connectionMutex.withLock {
                        activeConnection == null && connectionGeneration == expectedGeneration &&
                            shutdownEpoch == binding.shutdownEpoch && foregroundAllowed && !shutdownInProgress
                    }
                    if (!allowed) return@launch
                    val replacement = runCatching {
                        withTimeout(OperationTimeoutMillis) {
                            ensureConnected(binding.shutdownEpoch, recoverInitialFailure = false,
                                expectedCredentialKey = binding.credentialKey, expectedEmptyGeneration = expectedGeneration)
                        }
                    }.getOrNull()
                    if (replacement != null) {
                        if (activeConnection == replacement && shutdownEpoch == binding.shutdownEpoch &&
                            foregroundAllowed && !shutdownInProgress) withAdmissionGate { recoverLocked(replacement) }
                        return@launch
                    }
                    val retry = connectionMutex.withLock {
                        activeConnection == null && connectionGeneration == expectedGeneration + 1 &&
                            shutdownEpoch == binding.shutdownEpoch && foregroundAllowed && !shutdownInProgress
                    }
                    if (!retry) return@launch
                    expectedGeneration += 1
                }
            } finally {
                if (reconnectJob === kotlinx.coroutines.currentCoroutineContext()[Job]) reconnectJob = null
            }
        }
        reconnectJob = job
        job.start()
    }

    // Recovery belongs to this authority/foreground epoch, never to a later login.
    // Only connection establishment is retried; outgoing calls are never replayed.
    private fun scheduleInitialRecovery(epoch: Long, captured: MobileSession) {
        if (reconnectJob?.isActive == true) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                for (wait in longArrayOf(1_000L, 3_000L, 6_000L)) {
                    delay(wait)
                    if (epoch != shutdownEpoch || !foregroundAllowed || shutdownInProgress) return@launch
                    val current = runCatching { currentAuthorizedSession() }.getOrNull() ?: return@launch
                    if (current.identity != captured.identity) return@launch
                    val replacement = runCatching {
                        ensureConnected(epoch, recoverInitialFailure = false, expectedAccountKey = captured.connectionAccountKey())
                    }.getOrNull() ?: continue
                    if (activeConnection == replacement && epoch == shutdownEpoch && foregroundAllowed && !shutdownInProgress) {
                        withAdmissionGate { recoverLocked(replacement) }
                    }
                    return@launch
                }
            } finally {
                if (reconnectJob === kotlinx.coroutines.currentCoroutineContext()[Job]) reconnectJob = null
            }
        }
        reconnectJob = job
        job.start()
    }

    private suspend fun currentAuthorizedSession(voip: NqrbIosVoipTicket? = null): MobileSession? {
        fun scoped() = voip != null && voipTicket === voip && voip.current() && !accountBlocked
        if (!foregroundAllowed && !scoped()) return liveSession?.invoke()?.takeUnless { it.accessExpiresSoon() }
        val current = sessionProvider(false)
        val valid = current?.takeUnless(MobileSession::accessExpiresSoon)
        if (!foregroundAllowed && !scoped()) return liveSession?.invoke()?.takeUnless { it.accessExpiresSoon() }
        val result = valid ?: sessionProvider(true)?.takeUnless(MobileSession::accessExpiresSoon)
        if (!foregroundAllowed && !scoped()) return liveSession?.invoke()?.takeUnless { it.accessExpiresSoon() }
        val key = result?.takeIf { it.identity.applicationKey == NqrbApplicationContext }?.connectionAccountKey()
        withAdmissionGate {
            if (principalKey != key) {
                invalidateEventEpochLocked()
                principalKey = key
            }
        }
        return result
    }

    private suspend inline fun <reified T : Any> invokeResult(method: String, argument: Any): T {
        check(foregroundAllowed || voipCurrent() && method in setOf("GetCallIceConfiguration", "JoinCall"))
        val owner = incomingActionOwner(argument)
        val binding = if (owner != null) incomingActionBinding(owner) else ensureConnected()
        val episode = withAdmissionGate { recoveryEpisode }
        val payload = awaitHost { completion ->
            withAdmissionGate {
                check((foregroundAllowed || voipCurrent(binding = binding)) && !shutdownInProgress)
                if (owner != null && (!owner.stillCurrent() || !originCurrentLocked(binding)))
                    throw IncomingActionNotDispatched()
            }
            host.invoke(method, json.encodeToStringArgument(argument), true, binding.generation, completion)
        } ?: throw IllegalStateException("Native calling response was empty.")
        if (owner != null) check(owner.check())
        requireCurrent(binding)
        val value: T = json.decodeFromString(payload)
        if (owner != null && method == "JoinCall") {
            val joined = value as JoinCallResultDto
            val request = argument as JoinCallDto
            withAdmissionGate {
                check(joined.callId == request.callId && joined.generation == request.generation &&
                    incomingOwners[request.callId] === owner && owner.stillCurrent() &&
                    originCurrentLocked(binding) && !lossActive && episode == recoveryEpisode) {
                    "Incoming media rejoin is no longer current."
                }
                incomingTerminalLeases[request.callId]?.takeIf { it.authority === owner && !it.claimed }?.let {
                    // Successful current-account Join is the only way to move
                    // foreground termination to a recovered socket. Cleanup
                    // remains pinned to the original admitted/Answer binding.
                    it.currentBinding = binding
                    it.currentEpisode = episode
                }
            }
        }
        return value
    }

    private fun incomingActionOwner(argument: Any): EventAuthority? = withAdmissionGate {
        val id = when (argument) {
            is CallIdDto -> argument.callId
            is EndCallDto -> argument.callId
            is StringArgumentDto -> argument.value
            is JoinCallDto -> argument.callId
            else -> null
        }
        incomingOwners[id] ?: if (id in retiredIncomingIds) throw IncomingActionNotDispatched() else null
    }

    private suspend fun incomingActionBinding(owner: EventAuthority): ConnectionBinding {
        if (!owner.check()) throw IncomingActionNotDispatched()
        return withAdmissionGate {
            activeConnection?.takeIf { originCurrentLocked(it) && owner.stillCurrent() }
                ?: throw IncomingActionNotDispatched()
        }
    }

    private fun requirePendingOriginLocked(pending: PendingOutgoingStart, current: MobileSession?) {
        check(pendingOutgoingStart === pending && pending.callId != null && activeConnection == pending.binding &&
            lastOutgoingTerminal != pending.callId && pending.binding.generation > retiredThroughConnectionGeneration &&
            pending.binding.shutdownEpoch == shutdownEpoch && foregroundAllowed && !shutdownInProgress &&
            current?.connectionCredentialKey() == pending.binding.credentialKey) {
            "Outgoing call origin is no longer authorized."
        }
    }

    private suspend fun abortPendingOrigin(pending: PendingOutgoingStart) {
        val id = pending.callId ?: return
        // end() leaves a bounded tombstone before dispatch and uses the captured
        // native obligation. Cancellation cannot move compensation to a new hub.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { end(id, CallTerminationReason.Cancelled) }
        }
    }

    private suspend inline fun <reified T : Any> invokePrejoinResult(
        roomId: String, method: String, argument: Any, confirmJoin: Boolean = false,
    ): T {
        val pending = connectionMutex.withLock {
            check(lastOutgoingTerminal?.value != roomId) { "Outgoing call was already terminated." }
            pendingOutgoingStart?.takeIf { it.callId?.value == roomId }
        } ?: return invokeResult(method, argument)
        try {
            val (payload, after) = withTimeout(OperationTimeoutMillis) {
                val before = currentAuthorizedSession()
                val payload = connectionMutex.withLock {
                    requirePendingOriginLocked(pending, before)
                    // Dispatch inside the lock after authority refresh, always on
                    // the captured generation. No generic connection resolution.
                    CompletableDeferred<String?>().also { response ->
                        host.invoke(method, json.encodeToStringArgument(argument), true, pending.binding.generation) {
                            if (it.status == NqrbIosNativeOperationStatus.Success) response.complete(it.payloadJson)
                            else response.completeExceptionally(IllegalStateException("Native calling operation failed."))
                        }
                    }
                }.await()
                // Refresh again after the SDK suspension; a successful native Join
                // callback offers a result but cannot release origin ownership.
                connectionMutex.withLock { requirePendingOriginLocked(pending, before) }
                payload to currentAuthorizedSession()
            }
            // Outside the timeout wrapper: prompt cancellation must win before
            // native confirmation, never between confirmation and this return.
            check(connectionMutex.tryLock()) { "Calling state changed before outgoing adoption." }
            try {
                requirePendingOriginLocked(pending, after)
                val value: T = json.decodeFromString(payload ?: error("Native calling response was empty."))
                if (confirmJoin) {
                    val joined = value as JoinCallResultDto
                    check(joined.callId == roomId && joined.generation == (argument as JoinCallDto).generation) {
                        "Invalid outgoing join response."
                    }
                    check(host.confirmOutgoingJoin(pending.attemptId, pending.binding.generation, roomId)) {
                        "Outgoing join is no longer adoptable."
                    }
                    completePendingOutgoingStartLocked(pending)
                }
                return value
            } finally { connectionMutex.unlock() }
        } catch (error: Throwable) {
            abortPendingOrigin(pending)
            throw error
        }
    }

    private suspend fun invokeUnit(method: String, argument: Any, allowBackgroundTerminal: Boolean = false) {
        if (!foregroundAllowed && !voipCurrent() && !(allowBackgroundTerminal && backgroundCall == null)) {
            if (method in setOf("ConfirmIncomingReceipt", "AnswerIncomingCall", "RejectIncomingCall"))
                throw IncomingActionNotDispatched()
            error("Fresh calling actions require the foreground.")
        }
        val presentation = currentCoroutineContext()[IncomingPresentationProof]?.authority
        val owner = if (presentation != null) {
            if (argument !is CallIdDto || argument.callId != presentation.incomingId) throw IncomingActionNotDispatched()
            presentation
        } else incomingActionOwner(argument)
        if (owner == null && method in setOf("ConfirmIncomingReceipt", "AnswerIncomingCall", "RejectIncomingCall")) {
            throw IncomingActionNotDispatched()
        }
        val dispatchGuard = currentCoroutineContext()[IncomingCallActionDispatchGuard]
        val binding = if (owner != null) incomingActionBinding(owner)
        else if (allowBackgroundTerminal && (!foregroundAllowed || shutdownInProgress)) {
            activeConnection?.takeIf { it.generation == backgroundTerminalGeneration }
                ?: throw IllegalStateException("No current signaling binding is available for terminal cleanup.")
        } else {
            ensureConnected()
        }
        awaitHost { completion ->
            withAdmissionGate {
                if (owner != null && (!owner.stillCurrent() || !originCurrentLocked(binding) ||
                        owner.offerExpiresAtEpochMillis?.let { it <= nowEpochMillis() } == true ||
                        dispatchGuard?.permitsDispatch() == false)) throw IncomingActionNotDispatched()
                if (owner != null && method == "AnswerIncomingCall") {
                    incomingTerminalLeases[owner.incomingId]?.takeIf { it.authority === owner && !it.claimed }
                        ?.let {
                            it.binding = binding
                            it.currentBinding = binding
                            it.currentEpisode = recoveryEpisode
                        }
                }
                if (owner != null && method == "RejectIncomingCall") {
                    incomingTerminalLeases[owner.incomingId]?.takeIf { it.authority === owner }?.let {
                        it.claimed = true
                        it.completed.complete(Unit)
                    }
                }
                host.invoke(method, json.encodeToStringArgument(argument), false, binding.generation, completion)
            }
        }
        requireCurrent(binding, allowBackgroundTerminal)
    }

    private fun requireCurrent(binding: ConnectionBinding, allowBackgroundTerminal: Boolean = false) {
        val terminalAllowed = allowBackgroundTerminal && backgroundTerminalGeneration == binding.generation &&
            (!foregroundAllowed || shutdownInProgress)
        check(activeConnection == binding && (originCurrentLocked(binding) || terminalAllowed)) {
            "Calling authority changed while the operation was in flight."
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun awaitConnection(accessToken: String, generation: Long): String? =
        withTimeout(OperationTimeoutMillis) {
            suspendCancellableCoroutine { continuation ->
                fun completeOnce(result: Result<String?>) {
                    val token = result.fold(
                        onSuccess = continuation::tryResume,
                        onFailure = continuation::tryResumeWithException,
                    ) ?: return
                    continuation.completeResume(token)
                }
                continuation.invokeOnCancellation { host.disconnect(generation) {} }
                try {
                    host.connect(hubUrl, accessToken, generation) { result ->
                        when (result.status) {
                            NqrbIosNativeOperationStatus.Success -> completeOnce(Result.success(result.payloadJson))
                            NqrbIosNativeOperationStatus.Cancelled -> completeOnce(Result.failure(CancellationException("Native calling operation cancelled.")))
                            NqrbIosNativeOperationStatus.Failed -> completeOnce(Result.failure(IllegalStateException("Native calling operation failed.")))
                        }
                    }
                } catch (error: Throwable) {
                    completeOnce(Result.failure(error))
                }
            }
        }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun awaitHost(onCancelled: () -> Unit = {}, start: ((NqrbIosNativeOperationResult) -> Unit) -> Unit): String? =
        withTimeout(OperationTimeoutMillis) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { onCancelled() }
                fun completeOnce(result: Result<String?>) {
                    val token = result.fold(
                        onSuccess = continuation::tryResume,
                        onFailure = continuation::tryResumeWithException,
                    ) ?: return
                    continuation.completeResume(token)
                }
                try {
                    start { result ->
                        when (result.status) {
                            NqrbIosNativeOperationStatus.Success -> completeOnce(Result.success(result.payloadJson))
                            NqrbIosNativeOperationStatus.Cancelled -> completeOnce(Result.failure(CancellationException("Native calling operation cancelled.")))
                            NqrbIosNativeOperationStatus.Failed -> completeOnce(Result.failure(IllegalStateException("Native calling operation failed.")))
                        }
                    }
                } catch (error: Throwable) {
                    completeOnce(Result.failure(error))
                }
            }
        }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun awaitMicrophone(): NqrbIosMicrophoneStatus = suspendCancellableCoroutine { continuation ->
        fun completeOnce(status: NqrbIosMicrophoneStatus) {
            val token = continuation.tryResume(status) ?: return
            continuation.completeResume(token)
        }
        try { host.requestMicrophone(::completeOnce) }
        catch (_: Throwable) { completeOnce(NqrbIosMicrophoneStatus.Unavailable) }
    }

    private inner class NativeVoiceMediaPeer(
        private val generation: Long,
    ) : VoiceMediaPeer {
        override suspend fun createOffer(): String = media("createOffer", null)
        override suspend fun acceptOfferAndCreateAnswer(sessionDescription: String): String =
            media("acceptOffer", json.encodeToString(DescriptionOnlyDto(sessionDescription)))
        override suspend fun acceptAnswer(sessionDescription: String) {
            media("acceptAnswer", json.encodeToString(DescriptionOnlyDto(sessionDescription)))
        }
        override suspend fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
            media("addIceCandidate", json.encodeToString(CandidateOnlyDto(candidate, sdpMid, sdpMLineIndex)))
        }
        override fun setMuted(muted: Boolean) {
            if (mediaGeneration == generation) host.setMediaMuted(muted, generation)
        }
        override suspend fun close() {
            try {
                check(closeMedia(generation) == CallCleanupResult.Succeeded) { "Native media cleanup unresolved." }
            }
            finally {
                if (mediaGeneration == generation) {
                    mediaGeneration = null
                    mediaListener = null
                }
            }
        }
        private suspend fun media(operation: String, payloadJson: String?): String {
            if (operation != "close") check(mediaCallbackAllowed(generation))
            val result = awaitHost { completion ->
                if (operation != "close") check(mediaCallbackAllowed(generation))
                host.mediaOperation(operation, payloadJson, generation, completion)
            }.orEmpty()
            if (operation != "close") check(mediaCallbackAllowed(generation))
            return result
        }
    }

    private fun completePendingOutgoingStartLocked(pending: PendingOutgoingStart) {
        if (pendingOutgoingStart === pending) pendingOutgoingStart = null
        pending.terminalCompleted.complete(Unit)
    }

    private data class ConnectionBinding(
        val credentialKey: String,
        val generation: Long,
        val membershipId: String,
        val shutdownEpoch: Long,
        val accountKey: String,
        val principalEpoch: Long,
        @Volatile var ready: Boolean = false,
        @Volatile var closed: Boolean = false,
    )
    private data class PendingOutgoingStart(
        val binding: ConnectionBinding,
        val attemptId: String,
        val terminalCompleted: CompletableDeferred<Unit> = CompletableDeferred(),
        var callId: CallId? = null,
    )
    private data class ShutdownWork(
        val binding: ConnectionBinding?,
        val pendingTerminal: CompletableDeferred<Unit>?,
        val incoming: List<IncomingTerminalLease>,
        val incomingCompletions: List<CompletableDeferred<Unit>>,
    )

    private class IncomingTerminalLease(
        val authority: EventAuthority,
        var binding: ConnectionBinding,
        var currentEpisode: Long,
        var currentBinding: ConnectionBinding = binding,
        var claimed: Boolean = false,
        val completed: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private companion object {
        const val NqrbApplicationContext = "nqrb"
        const val OperationTimeoutMillis = 7_000L
        val ReconnectDelaysMillis = longArrayOf(0L, 1_000L, 3_000L)
    }
}

private fun MobileSession.connectionCredentialKey() =
    connectionAccountKey() + "\u0000" + accessToken

private fun MobileSession.connectionAccountKey() =
    listOf(identity.applicationKey, identity.membershipId, identity.subjectId).joinToString("\u0000")

private fun MobileSession.accessExpiresSoon(): Boolean = runCatching {
    Instant.parse(accessExpiresAtUtc) <= Clock.System.now() + 1.minutes
}.getOrDefault(true)

private fun NqrbIosMicrophoneStatus.toPermissionState() = when (this) {
    NqrbIosMicrophoneStatus.Undetermined -> PermissionState.Unknown
    NqrbIosMicrophoneStatus.Granted -> PermissionState.Granted
    NqrbIosMicrophoneStatus.Denied -> PermissionState.PermanentlyDenied
    NqrbIosMicrophoneStatus.Unavailable -> PermissionState.Unavailable
}

private fun String.toCallAudioRouteOrNull(): CallAudioRoute? = when (lowercase()) {
    "system" -> CallAudioRoute.System
    "earpiece" -> CallAudioRoute.Earpiece
    "speaker" -> CallAudioRoute.Speaker
    "wiredheadset", "wired_headset" -> CallAudioRoute.WiredHeadset
    "bluetooth" -> CallAudioRoute.Bluetooth
    else -> null
}

private fun String.toCallAudioRoute() = toCallAudioRouteOrNull() ?: CallAudioRoute.System

private fun String.toVoicePeerState(): VoicePeerConnectionState? = when (lowercase()) {
    "new" -> VoicePeerConnectionState.New
    "connecting" -> VoicePeerConnectionState.Connecting
    "connected" -> VoicePeerConnectionState.Connected
    "disconnected" -> VoicePeerConnectionState.Disconnected
    "failed" -> VoicePeerConnectionState.Failed
    "closed" -> VoicePeerConnectionState.Closed
    else -> null
}

private fun Json.encodeToStringArgument(value: Any): String = when (value) {
    is StartCallDto -> encodeToString(value)
    is CallIdDto -> encodeToString(value)
    is EndCallDto -> encodeToString(value)
    is StringArgumentDto -> encodeToString(value)
    is JoinCallDto -> encodeToString(value)
    is DescriptionDto -> encodeToString(value)
    is IceCandidateDto -> encodeToString(value)
    is MuteDto -> encodeToString(value)
    else -> error("Unsupported native calling argument.")
}

@Serializable private data class StartCallDto(val calleeMembershipId: String)
@Serializable private data class CallIdDto(val callId: String)
@Serializable private data class StringArgumentDto(val value: String)
@Serializable private data class EndCallDto(val callId: String, val reason: String)
@Serializable private data class IncomingCallDto(
    val callId: String = "", val applicationContext: String = "", val callerMembershipId: String = "",
    val callerDisplayName: String = "", val expiresAtUtc: String = "",
) { fun toOffered() = CallSignalingEvent.IncomingOffered(CallId(callId), applicationContext, CallParticipant(callerMembershipId, callerDisplayName)) }
@Serializable private data class CallStateDto(val callId: String = "", val state: String = "")
@Serializable private data class StartedCallDto(
    val callId: String = "", val calleeMembershipId: String = "", val calleeDisplayName: String = "",
    val delivery: CallDeliveryStatusDto? = null,
)
@Serializable private data class CallDeliveryStatusDto(
    val callId: String = "", val state: String = "unknown", val revision: Long = 0,
    val updatedAtUtc: String = "", val terminal: Boolean = false, val wasPresented: Boolean = false,
    val terminalReason: String? = null,
) {
    fun toDomain() = CallDeliveryStatus(
        callId = CallId(callId),
        state = when (state.lowercase()) {
            "attempting" -> CallDeliveryState.Attempting
            "presented" -> CallDeliveryState.Presented
            "answered" -> CallDeliveryState.Answered
            "terminal" -> CallDeliveryState.Terminal
            else -> CallDeliveryState.Unknown
        },
        revision = revision,
        terminal = terminal,
        wasPresented = wasPresented,
        terminalReason = terminalReason,
    )
}
@Serializable private data class CallOfferedDto(
    val callId: String = "", val applicationContext: String = "", val callerMembershipId: String = "",
    val callerDisplayName: String = "",
) { fun toOffered() = CallSignalingEvent.IncomingOffered(CallId(callId), applicationContext, CallParticipant(callerMembershipId, callerDisplayName)) }
@Serializable private data class JoinCallDto(val callId: String, val generation: Long)
@Serializable private data class JoinCallResultDto(
    val callId: String = "", val generation: Long = 0, val participantId: String = "",
    val connectionId: String = "", val isInitiator: Boolean = false, val peerPresent: Boolean = false,
    val peerParticipantId: String? = null, val peerConnectionId: String? = null,
)
@Serializable private data class DescriptionDto(val callId: String, val generation: Long, val sessionDescription: String)
@Serializable private data class IceCandidateDto(val callId: String, val generation: Long, val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)
@Serializable private data class MuteDto(val callId: String, val generation: Long, val muted: Boolean)
@Serializable private data class CallEndedDto(val callId: String = "", val reason: String = "")
@Serializable private data class IceServerDto(val urls: List<String> = emptyList(), val username: String? = null, val credential: String? = null)
@Serializable private data class IceConfigurationDto(val servers: List<IceServerDto> = emptyList(), val expiresAtUtc: String = "")
@Serializable private data class PeerEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val isInitiator: Boolean = false,
) {
    fun toJoined() = VoiceSignal.PeerJoined(callId, receiverGeneration, participantId, participantGeneration, isInitiator, participantConnectionId, receiverConnectionId)
    fun toLeft() = VoiceSignal.PeerLeft(callId, receiverGeneration, participantId, participantGeneration, participantConnectionId, receiverConnectionId)
}
@Serializable private data class DescriptionEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val sessionDescription: String = "",
) {
    fun toOffer() = VoiceSignal.Offer(callId, receiverGeneration, participantId, participantGeneration, sessionDescription, participantConnectionId, receiverConnectionId)
    fun toAnswer() = VoiceSignal.Answer(callId, receiverGeneration, participantId, participantGeneration, sessionDescription, participantConnectionId, receiverConnectionId)
}
@Serializable private data class IceCandidateEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val candidate: String = "", val sdpMid: String? = null,
    val sdpMLineIndex: Int = 0,
) { fun toSignal() = VoiceSignal.IceCandidate(callId, receiverGeneration, participantId, participantGeneration, candidate, sdpMid, sdpMLineIndex, participantConnectionId, receiverConnectionId) }
@Serializable private data class MuteEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val muted: Boolean = false,
) { fun toSignal() = VoiceSignal.MuteState(callId, receiverGeneration, participantId, participantGeneration, muted, participantConnectionId, receiverConnectionId) }
@Serializable private data class NativeIceServerDto(val urls: List<String>, val username: String?, val credential: String?)
@Serializable private data class NativeIceConfigurationDto(val servers: List<NativeIceServerDto>, val relayOnly: Boolean)
private fun VoiceIceConfiguration.toNative() = NativeIceConfigurationDto(servers.map { NativeIceServerDto(it.urls, it.username, it.credential) }, policy == VoiceIcePolicy.Relay)
@Serializable private data class DescriptionOnlyDto(val sessionDescription: String)
@Serializable private data class CandidateOnlyDto(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)
@Serializable private data class AudioSnapshotDto(val route: String = "system", val availableRoutes: List<String> = emptyList())
@Serializable private data class MediaStatsDto(
    val outboundPackets: Long = 0, val outboundBytes: Long = 0, val inboundPackets: Long = 0,
    val inboundBytes: Long = 0, val audioLevel: Double? = null, val path: String = "unknown",
    val localCandidateType: String? = null, val remoteCandidateType: String? = null, val available: Boolean = false,
) {
    fun toDomain() = VoiceMediaStats(
        outboundPackets, outboundBytes, inboundPackets, inboundBytes, audioLevel,
        when (path.lowercase()) {
            "host" -> VoiceMediaPath.Host
            "serverreflexive", "server_reflexive" -> VoiceMediaPath.ServerReflexive
            "relay" -> VoiceMediaPath.Relay
            else -> VoiceMediaPath.Unknown
        },
        localCandidateType, remoteCandidateType, available,
    )
}
