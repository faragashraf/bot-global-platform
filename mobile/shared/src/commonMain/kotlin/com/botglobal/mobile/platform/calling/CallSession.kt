package com.botglobal.mobile.platform.calling

import com.botglobal.mobile.platform.voice.VoiceRoomController
import com.botglobal.mobile.platform.voice.VoiceRoomSnapshot
import com.botglobal.mobile.platform.voice.VoiceRoomState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

data class CallId(val value: String)

/** Local opaque ownership identity. It is intentionally unrelated to server call ids. */
data class CallOwner(val value: String) {
    init { require(value.isNotBlank()) }
}

enum class CallCleanupResult { Succeeded, Unknown }

data class CallParticipant(val membershipId: String, val displayName: String)

enum class CallDirection { Outgoing, Incoming }

enum class CallState { Idle, Preparing, Connecting, Ringing, Answering, Active, Reconnecting, Ending, Rejected, Cancelled, Missed, Expired, Ended, Failed }

enum class CallAudioRoute { System, Earpiece, Speaker, WiredHeadset, Bluetooth }

enum class CallTerminationReason { Local, Remote, Rejected, Busy, Cancelled, Missed, Expired, Failed }

enum class CallDeliveryState { Attempting, Presented, Answered, Terminal, Unknown }

data class CallDeliveryStatus(
    val callId: CallId,
    val state: CallDeliveryState = CallDeliveryState.Unknown,
    val revision: Long = 0,
    val updatedAtEpochMillis: Long? = null,
    val terminal: Boolean = false,
    val wasPresented: Boolean = false,
    val terminalReason: String? = null,
)

private fun CallDeliveryStatus?.permitsWaitingRingback(): Boolean =
    this?.state == CallDeliveryState.Presented

data class CallNetworkUsage(
    val bytesSent: Long = 0,
    val bytesReceived: Long = 0,
    val measurementAvailable: Boolean = false,
    val isFinal: Boolean = false,
    val connectedAtEpochMillis: Long? = null,
    val endedAtEpochMillis: Long? = null,
    val connectedDurationSeconds: Long? = null,
) {
    val totalBytes: Long get() = bytesSent + bytesReceived

    /** Average WebRTC media bytes per connected minute; unavailable without measured media or duration. */
    val bytesPerConnectedMinute: Double?
        get() {
            val durationSeconds = connectedDurationSeconds ?: return null
            if (!measurementAvailable || durationSeconds <= 0) return null
            return totalBytes.toDouble() * 60.0 / durationSeconds.toDouble()
        }
}

data class CallMediaState(
    val muted: Boolean = false,
    val route: CallAudioRoute = CallAudioRoute.System,
    val availableRoutes: Set<CallAudioRoute> = emptySet(),
)

fun CallMediaState.speakerControlTarget(): CallAudioRoute? = when {
    route != CallAudioRoute.Speaker && CallAudioRoute.Speaker in availableRoutes -> CallAudioRoute.Speaker
    route == CallAudioRoute.Speaker -> listOf(
        CallAudioRoute.Earpiece,
        CallAudioRoute.WiredHeadset,
        CallAudioRoute.Bluetooth,
        CallAudioRoute.System,
    ).firstOrNull(availableRoutes::contains)
    else -> null
}

data class CallSessionSnapshot(
    val callId: CallId? = null,
    val applicationContext: String? = null,
    val participant: CallParticipant? = null,
    val direction: CallDirection? = null,
    val state: CallState = CallState.Idle,
    val media: CallMediaState = CallMediaState(),
    val activeSinceEpochMillis: Long? = null,
    val elapsedSeconds: Long = 0,
    val terminationReason: CallTerminationReason? = null,
    val networkUsage: CallNetworkUsage = CallNetworkUsage(),
    val error: String? = null,
    val delivery: CallDeliveryStatus? = null,
)

data class OutgoingCallRequest(
    val applicationContext: String,
    val callee: CallParticipant,
)

data class StartedCall(
    val callId: CallId,
    val participant: CallParticipant,
    val delivery: CallDeliveryStatus? = null,
)

sealed interface CallSignalingEvent {
    data object Interrupted : CallSignalingEvent
    data object Recovered : CallSignalingEvent
    data class RemoteEnded(val callId: CallId) : CallSignalingEvent
    data class Cancelled(val callId: CallId) : CallSignalingEvent
    data class Rejected(val callId: CallId) : CallSignalingEvent
    data class Expired(val callId: CallId) : CallSignalingEvent
    data class DeliveryUpdated(val status: CallDeliveryStatus) : CallSignalingEvent
    data class IncomingOffered(
        val callId: CallId,
        val applicationContext: String,
        val caller: CallParticipant,
    ) : CallSignalingEvent
}

sealed interface StartCallResult {
    data class Started(val callId: CallId) : StartCallResult
    data object ActiveCallExists : StartCallResult
    data class Failed(val reason: String) : StartCallResult
}

/** Fresh authority is checked outside session locks; the cheap fence is checked at commit. */
interface CallEventAuthority {
    suspend fun check(): Boolean = stillCurrent()
    fun stillCurrent(): Boolean
    val quietAdmission: Boolean get() = false
    val offerExpiresAtEpochMillis: Long? get() = null
    /** Optional opaque proof available only to structured native presentation work. */
    val incomingPresentationContext: CoroutineContext get() = EmptyCoroutineContext
    /** Optional per-attempt transport binding; legacy and iOS authorities need no context. */
    val mediaGenerationContext: CoroutineContext get() = EmptyCoroutineContext
    /** An explicit attempt-local fact; an unhealthy formerly bound transport is not unbound. */
    val initialMediaTransportUnbound: Boolean get() = false
    fun adopted() = Unit
    fun answering() = Unit
    fun actionNotDispatched() = Unit
    suspend fun resolve(event: CallSignalingEvent): CallSignalingEvent? = if (check()) event else null
    suspend fun prepareIncoming(event: CallSignalingEvent.IncomingOffered): CallSignalingEvent.IncomingOffered? =
        resolve(event) as? CallSignalingEvent.IncomingOffered
    suspend fun replacementIncoming(event: CallSignalingEvent.IncomingOffered): CallSignalingEvent.IncomingOffered? = null
}

/** The adapter proved that no SDK command was created or subscribed. Never used for unknown outcomes. */
class IncomingActionNotDispatched : IllegalStateException("Incoming action not dispatched.")

/** Only the shared controller can mint this exact-reservation dispatch fence. */
class IncomingCallActionDispatchGuard internal constructor(private val allowed: () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<IncomingCallActionDispatchGuard>
    fun permitsDispatch(): Boolean = allowed()
}

/** Exact initial join reservation, invalidated by every owner transition. */
class InitialCallMediaDispatchGuard internal constructor(private val allowed: () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<InitialCallMediaDispatchGuard>
    fun permitsDispatch(): Boolean = allowed()
}

private object LegacyCallEventAuthority : CallEventAuthority {
    override fun stillCurrent() = true
}

class ScopedCallEvent(
    val event: CallSignalingEvent,
    val sequence: Long? = null,
    val authority: CallEventAuthority = LegacyCallEventAuthority,
)

interface CallSignaling {
    val events: Flow<CallSignalingEvent> get() = emptyFlow()
    val scopedEvents: Flow<ScopedCallEvent> get() = events.map { ScopedCallEvent(it) }
    val eventWatermark: Long get() = 0L
    suspend fun connect() = Unit
    suspend fun disconnect() = Unit
    suspend fun startOutgoing(request: OutgoingCallRequest): StartedCall
    suspend fun receiveIncoming(callId: CallId) = Unit
    fun noteIncomingDismissed(callId: CallId) = Unit
    fun mediaGenerationAuthority(callId: CallId): CallEventAuthority? = null
    suspend fun confirmIncomingReceipt(callId: CallId) = Unit
    suspend fun deliveryStatus(callId: CallId): CallDeliveryStatus? = null
    suspend fun answer(callId: CallId) = Unit
    suspend fun reject(callId: CallId) = Unit
    suspend fun end(callId: CallId, reason: CallTerminationReason)
}

sealed interface CallPlatformAction {
    data object Answer : CallPlatformAction
    data object Reject : CallPlatformAction
    data object End : CallPlatformAction
    data class RouteChanged(val route: CallAudioRoute) : CallPlatformAction
    data class AvailableRoutesChanged(val routes: Set<CallAudioRoute>) : CallPlatformAction
}

/** Separate envelope keeps the legacy sealed action hierarchy source-compatible. */
data class TargetedCallPlatformAction(
    val owner: CallOwner,
    val action: CallPlatformAction,
)

interface CallPlatformLifecycle {
    val actions: Flow<CallPlatformAction> get() = emptyFlow()
    val targetedActions: Flow<TargetedCallPlatformAction> get() = emptyFlow()
    val strictOwnerTargeting: Boolean get() = false
    val confirmsIncomingPresentation: Boolean get() = false
    suspend fun presentIncoming(callId: CallId, participant: CallParticipant) {
        start(callId, participant, CallDirection.Incoming)
    }
    suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection)
    fun setRingback(active: Boolean) = Unit
    suspend fun markActive()
    suspend fun requestRoute(route: CallAudioRoute): CallAudioRoute
    suspend fun end(reason: CallTerminationReason)

    suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) =
        presentIncoming(callId, participant)
    suspend fun start(owner: CallOwner, callId: CallId, participant: CallParticipant, direction: CallDirection) =
        start(callId, participant, direction)
    fun setRingback(owner: CallOwner, active: Boolean) = setRingback(active)
    suspend fun markActive(owner: CallOwner) = markActive()
    suspend fun requestRoute(owner: CallOwner, route: CallAudioRoute): CallAudioRoute = requestRoute(route)
    suspend fun end(
        owner: CallOwner,
        reason: CallTerminationReason,
        mediaCleanup: CallCleanupResult,
    ): CallCleanupResult {
        end(reason)
        return CallCleanupResult.Succeeded
    }
}

object UnavailableCallPlatformLifecycle : CallPlatformLifecycle {
    override suspend fun presentIncoming(callId: CallId, participant: CallParticipant) = Unit
    override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
    override suspend fun markActive() = Unit
    override suspend fun requestRoute(route: CallAudioRoute) = CallAudioRoute.System
    override suspend fun end(reason: CallTerminationReason) = Unit
}

class CallSessionController(
    private val scope: CoroutineScope,
    private val signaling: CallSignaling,
    private val voice: VoiceRoomController,
    private val platform: CallPlatformLifecycle = UnavailableCallPlatformLifecycle,
    private val nowEpochMillis: () -> Long = { 0L },
    private val logger: (String) -> Unit = {},
    private val requirePresentationForRingback: Boolean = false,
    private val ownerFactory: () -> CallOwner = {
        CallOwner("${Random.nextLong().toString(16)}-${Random.nextLong().toString(16)}")
    },
) {
    private val operation = Mutex()
    private val mediaOperation = Mutex()
    private val mutableState = MutableStateFlow(CallSessionSnapshot())
    private val presentedIncomingCallId = MutableStateFlow<CallId?>(null)
    private var durationJob: Job? = null
    private val usage = CallNetworkUsageAccumulator()
    private var transitionGeneration = 0L
        set(value) {
            field = value
            // Every end, account clear, and owner replacement invalidates recovery.
            recoveryTicket = null
            voiceRecoveryAuthority = null
            cancelIncomingExpiry()
            incomingActionReservation.value = null
            initialMediaReservation.value = null
        }
    private var currentOwner: CallOwner? = null
    private var ownerBirthWatermark = 0L
    private var accountClearWatermark = -1L
    private var ownerAuthority: CallEventAuthority? = null
    private val incomingActionReservation = MutableStateFlow<Any?>(null)
    private val initialMediaReservation = MutableStateFlow<Any?>(null)
    private var pendingCold: PendingColdAdmission? = null
    private var mediaOwner: CallOwner? = null
    private var voiceGeneration: Long? = null
    private var voiceRecoveryAuthority: CallEventAuthority? = null
    private var failedCleanupJob: Job? = null
    private var failedCleanupOwner: CallOwner? = null
    private var platformCleanupOwner: CallOwner? = null
    private var platformCleanupJob: Job? = null
    private var unreachedCallTimeoutJob: Job? = null
    private var incomingExpiryJob: Job? = null
    private var receiptInFlight: CallId? = null
    private var confirmedPresentation: CallId? = null
    private var recoverySerial = 0L
    private var recoveryTicket: RecoveryTicket? = null
    val state: StateFlow<CallSessionSnapshot> = mutableState.asStateFlow()

    init {
        scope.launch { voice.snapshot.collect { snapshot -> operation.withLock { onVoiceChangedLocked(snapshot) } } }
        if (!platform.strictOwnerTargeting) scope.launch {
            platform.actions.collect { action ->
                val owner = operation.withLock { currentOwner } ?: return@collect
                handlePlatformAction(owner, action)
            }
        }
        scope.launch {
            platform.targetedActions.collect { targeted ->
                handlePlatformAction(targeted.owner, targeted.action)
            }
        }
        scope.launch {
            signaling.scopedEvents.collect { scoped ->
                if (operation.withLock { scoped.sequence?.let { it <= accountClearWatermark } == true }) return@collect
                if (scoped.event is CallSignalingEvent.IncomingOffered) {
                    onIncomingOffered(scoped.event, authority = scoped.authority, sequence = scoped.sequence)
                    return@collect
                }
                val event = scoped.authority.resolve(scoped.event) ?: return@collect
                if (operation.withLock { scoped.sequence?.let { it <= accountClearWatermark } == true }) return@collect
                if (!scoped.authority.stillCurrent()) return@collect
                when (event) {
                    CallSignalingEvent.Interrupted -> signalingInterrupted(scoped)
                    CallSignalingEvent.Recovered -> signalingRecovered(scoped)
                    is CallSignalingEvent.RemoteEnded -> terminalFromRemote(
                        event.callId,
                        CallState.Ended,
                        CallTerminationReason.Remote,
                        scoped.authority,
                    )
                    is CallSignalingEvent.Cancelled -> terminalFromRemote(event.callId, CallState.Cancelled, CallTerminationReason.Cancelled, scoped.authority)
                    is CallSignalingEvent.Rejected -> terminalFromRemote(event.callId, CallState.Rejected, CallTerminationReason.Rejected, scoped.authority)
                    is CallSignalingEvent.Expired -> terminalFromRemote(event.callId, CallState.Expired, CallTerminationReason.Expired, scoped.authority)
                    is CallSignalingEvent.DeliveryUpdated -> mergeDelivery(event.status, scoped.authority)
                    is CallSignalingEvent.IncomingOffered -> onIncomingOffered(event, authority = scoped.authority)
                }
            }
        }
    }

    private suspend fun handlePlatformAction(owner: CallOwner, action: CallPlatformAction) {
        logger("call platform action=${action::class.simpleName}")
        when (action) {
            CallPlatformAction.Answer -> acceptIncoming(owner)
            CallPlatformAction.Reject -> rejectIncoming(owner)
            CallPlatformAction.End -> end(owner, CallTerminationReason.Local)
            is CallPlatformAction.RouteChanged -> operation.withLock {
                if (currentOwner == owner && mutableState.value.state in ActiveStates) {
                    updateMedia(route = action.route)
                }
            }
            is CallPlatformAction.AvailableRoutesChanged -> operation.withLock {
                if (currentOwner == owner && mutableState.value.state in ActiveStates) {
                    updateMedia(availableRoutes = action.routes)
                }
            }
        }
    }

    suspend fun connectSignaling() = signaling.connect()
    suspend fun receiveIncoming(callId: CallId) {
        if (presentedIncomingCallId.value != callId) {
            signaling.receiveIncoming(callId)
            // Keep the FCM callback alive until the system notification and Telecom
            // presentation have completed, rather than only queueing the event.
            withTimeout(6_000) { presentedIncomingCallId.first { it == callId } }
        }
    }
    suspend fun dismissIncoming(callId: CallId, reason: CallTerminationReason) {
        signaling.noteIncomingDismissed(callId)
        val owner = operation.withLock {
            pendingCold?.takeIf { it.offer.callId == callId }?.let {
                pendingCold = null
                transitionGeneration += 1
                return@withLock it.owner
            }
            val current = mutableState.value
            if (current.callId != callId || current.direction != CallDirection.Incoming ||
                current.state != CallState.Ringing || mediaOwner == currentOwner && mediaOwner != null) return
            val owner = currentOwner ?: return
            transitionGeneration += 1
            cancelIncomingExpiry()
            mutableState.value = current.copy(state = when (reason) {
                CallTerminationReason.Cancelled -> CallState.Cancelled
                CallTerminationReason.Expired, CallTerminationReason.Missed -> CallState.Expired
                else -> CallState.Ended
            }, terminationReason = reason)
            owner
        }
        // The exact pending owner is captured atomically. A sibling terminal push
        // has no wire or media authority over an Answering/Active local call.
        endPlatform(owner, reason, CallCleanupResult.Succeeded)
    }

    suspend fun disconnectSignaling() {
        if (mutableState.value.state in ActiveStates) end(CallTerminationReason.Local)
        signaling.disconnect()
    }

    suspend fun start(request: OutgoingCallRequest): StartCallResult {
        val owner = ownerFactory()
        val baselineGeneration = operation.withLock { transitionGeneration }
        failedCleanupJob?.join()
        if (operation.withLock { platformCleanupOwner != null }) return StartCallResult.ActiveCallExists
        if (operation.withLock { transitionGeneration != baselineGeneration }) {
            return StartCallResult.Failed("call_start_cancelled")
        }
        if (mediaOperation.withLock { mediaOwner != null }) return StartCallResult.ActiveCallExists
        val attempt = operation.withLock {
            if (pendingCold != null || mutableState.value.state in ActiveStates) return StartCallResult.ActiveCallExists
            transitionGeneration += 1
            currentOwner = owner
            ownerBirthWatermark = signaling.eventWatermark
            ownerAuthority = null
            voiceGeneration = Long.MIN_VALUE
            usage.reset()
            mutableState.value = CallSessionSnapshot(
                applicationContext = request.applicationContext,
                participant = request.callee,
                direction = CallDirection.Outgoing,
                state = CallState.Preparing,
            )
            transitionGeneration
        }
        var startedCallId: CallId? = null
        var initialAuthority: CallEventAuthority? = null
        val startResult = CompletableDeferred<StartedCall>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatching { signaling.startOutgoing(request) }
                .onSuccess { startResult.complete(it) }
                .onFailure { startResult.completeExceptionally(it) }
        }
        try {
            // Do not let cancellation discard a successfully-created server call id.
            // Once the bounded start returns, the cancelled attempt is fenced below and
            // explicitly ended before the original cancellation is rethrown.
            val started = withContext(NonCancellable) {
                startResult.await().also {
                    startedCallId = it.callId
                    initialAuthority = signaling.mediaGenerationAuthority(it.callId)
                }
            }
            currentCoroutineContext().ensureActive()
            val adopted = operation.withLock {
                if (attempt != transitionGeneration || mutableState.value.state != CallState.Preparing) false
                else {
                mutableState.value = mutableState.value.copy(
                    callId = started.callId,
                    participant = started.participant,
                    state = CallState.Connecting,
                    delivery = started.delivery,
                )
                    true
                }
            }
            if (!adopted) {
                withContext(NonCancellable) { runCatching { endInitialCall(started.callId, CallTerminationReason.Cancelled, initialAuthority) } }
                return StartCallResult.Failed("call_start_cancelled")
            }

            if (!owns(owner, attempt, started.callId)) {
                withContext(NonCancellable) {
                    runCatching { endInitialCall(started.callId, CallTerminationReason.Cancelled, initialAuthority) }
                }
                return StartCallResult.Failed("call_start_cancelled")
            }
            platform.start(owner, started.callId, started.participant, CallDirection.Outgoing)
            if (!owns(owner, attempt, started.callId)) {
                withContext(NonCancellable) { cleanupDetachedStart(owner, started.callId, CallTerminationReason.Cancelled, initialAuthority) }
                return StartCallResult.Failed("call_start_cancelled")
            }
            if (!joinMedia(owner, attempt, started.callId, started.callId.value, initialAuthority)) {
                error("call_media_owner_unavailable")
            }
            if (!owns(owner, attempt, started.callId)) {
                withContext(NonCancellable) { cleanupDetachedStart(owner, started.callId, CallTerminationReason.Cancelled, initialAuthority) }
                return StartCallResult.Failed("call_start_cancelled")
            }
            if (requirePresentationForRingback) scheduleUnreachedCallTimeout(owner, started.callId, attempt)
            // Delivery status is an additive protocol. An older server or a
            // transient query failure must not tear down an otherwise valid call.
            runCatching { signaling.deliveryStatus(started.callId) }.getOrNull()?.let { mergeDelivery(it) }
            logger("call state=connecting")
            return if (owns(owner, attempt, started.callId)) StartCallResult.Started(started.callId)
            else StartCallResult.Failed("call_start_cancelled")
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                val callId = startedCallId ?: runCatching { startResult.await().callId }.getOrNull()
                callId?.let { runCatching { endInitialCall(it, CallTerminationReason.Cancelled, initialAuthority) } }
                val mediaCleanup = leaveMedia(owner)
                endPlatform(owner, CallTerminationReason.Cancelled, mediaCleanup)
                operation.withLock {
                    if (currentOwner == owner && attempt == transitionGeneration) {
                        transitionGeneration += 1
                        mutableState.value = mutableState.value.copy(
                            state = CallState.Cancelled,
                            terminationReason = CallTerminationReason.Cancelled,
                            media = CallMediaState(),
                            networkUsage = usage.finish(nowEpochMillis()),
                            error = "call_start_cancelled",
                        )
                    }
                }
            }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                val callId = startedCallId ?: runCatching { startResult.await().callId }.getOrNull()
                callId?.let { runCatching { endInitialCall(it, CallTerminationReason.Failed, initialAuthority) } }
                val mediaCleanup = leaveMedia(owner)
                endPlatform(owner, CallTerminationReason.Failed, mediaCleanup)
                operation.withLock {
                    if (currentOwner == owner && attempt == transitionGeneration) {
                        transitionGeneration += 1
                        mutableState.value = mutableState.value.copy(
                            state = CallState.Failed,
                            terminationReason = CallTerminationReason.Failed,
                            media = CallMediaState(),
                            networkUsage = usage.finish(nowEpochMillis()),
                            error = safeCallError(error),
                        )
                    }
                }
            }
            logger("call state=failed phase=start type=${error::class.simpleName}")
            return StartCallResult.Failed(safeCallError(error))
        }
    }

    private suspend fun owns(owner: CallOwner, attempt: Long, callId: CallId): Boolean = operation.withLock {
        currentOwner == owner && attempt == transitionGeneration && mutableState.value.callId == callId &&
            mutableState.value.state in ActiveStates
    }

    private suspend fun joinMedia(
        owner: CallOwner, generation: Long, callId: CallId, roomId: String, initialAuthority: CallEventAuthority?,
    ): Boolean = mediaOperation.withLock {
        if (mediaOwner != null && mediaOwner != owner) return@withLock false
        if (!owns(owner, generation, callId)) return@withLock false
        val reservation = Any()
        var authority: CallEventAuthority? = null
        val reserved = operation.withLock {
            if (currentOwner != owner || transitionGeneration != generation || mutableState.value.callId != callId ||
                mutableState.value.state !in ActiveStates) false
            else {
                mediaOwner = owner // A thrown/cancelled join is an unresolved obligation for this owner.
                voiceGeneration = Long.MIN_VALUE
                // Opaque attempt contexts opt into pinned initial provenance. Existing
                // iOS/fake authorities keep their original late-selection behavior.
                val pinned = initialAuthority?.takeIf { it.mediaGenerationContext != EmptyCoroutineContext }
                pinned?.adopted()
                voiceRecoveryAuthority = pinned ?: signaling.mediaGenerationAuthority(callId)
                authority = voiceRecoveryAuthority
                initialMediaReservation.value = reservation
                true
            }
        }
        if (!reserved) return@withLock false
        try {
            withContext((authority?.mediaGenerationContext ?: EmptyCoroutineContext) + InitialCallMediaDispatchGuard {
                initialMediaReservation.value === reservation
            }) { voice.join(roomId) }
            // Revalidate pinned provenance after suspended media work. Android
            // denies revoked original provenance here, independently of raw loss.
            authority?.takeIf { it.mediaGenerationContext != EmptyCoroutineContext }?.let {
                it.check()
                it.adopted()
            }
        } finally {
            operation.withLock { if (initialMediaReservation.value === reservation) initialMediaReservation.value = null }
        }
        operation.withLock {
            if (currentOwner != owner || transitionGeneration != generation || mutableState.value.callId != callId ||
                mediaOwner != owner || voiceRecoveryAuthority !== authority || mutableState.value.state !in ActiveStates) false
            else {
                val snapshot = voice.snapshot.value
                if (authority?.initialMediaTransportUnbound == true &&
                    snapshot.state in setOf(VoiceRoomState.Failed, VoiceRoomState.Unavailable)) {
                    // Claim this exact failed reservation before releasing mediaOperation.
                    // The caller owns the single detached native/media/end obligation.
                    transitionGeneration += 1
                    recoveryTicket = null
                    recoverySerial += 1
                    incomingActionReservation.value = null
                    cancelIncomingExpiry()
                    cancelUnreachedCallTimeout()
                    durationJob?.cancel()
                    durationJob = null
                    voiceGeneration = null
                    platform.setRingback(owner, false)
                    mutableState.value = mutableState.value.copy(
                        state = CallState.Failed,
                        terminationReason = CallTerminationReason.Failed,
                        media = CallMediaState(),
                        networkUsage = usage.finish(nowEpochMillis()),
                        error = snapshot.error ?: "call_media_failed",
                    )
                    return@withLock false
                }
                // A raw loss already invalidated the installed guard. Leave the sentinel
                // for its queued recovery, rather than adopting a snapshot from that loss.
                if (authority?.stillCurrent() != false) {
                    voiceGeneration = voice.snapshot.value.generation
                    if (authority != null) onVoiceChangedLocked(voice.snapshot.value)
                }
                true
            }
        }
    }

    private suspend fun leaveMedia(
        owner: CallOwner,
        cleanupIdleOwner: Boolean = false,
    ): CallCleanupResult = withContext(NonCancellable) {
        mediaOperation.withLock {
            val activeOwner = mediaOwner
            if (activeOwner != null && activeOwner != owner) return@withLock CallCleanupResult.Succeeded
            if (activeOwner == null && (!cleanupIdleOwner || operation.withLock { currentOwner != owner })) {
                return@withLock CallCleanupResult.Succeeded
            }
            try {
                voice.leave()
                operation.withLock { if (mediaOwner == owner) mediaOwner = null }
                CallCleanupResult.Succeeded
            } catch (_: Throwable) {
                CallCleanupResult.Unknown
            }
        }
    }

    private data class RecoveryTicket(
        val owner: CallOwner, val callId: CallId, val generation: Long, val serial: Long,
        val authority: CallEventAuthority?,
    )

    private fun matchesRecoveryLocked(ticket: RecoveryTicket): Boolean =
        recoveryTicket == ticket && ticket.authority?.stillCurrent() != false && currentOwner == ticket.owner && transitionGeneration == ticket.generation &&
            mutableState.value.callId == ticket.callId && mutableState.value.state == CallState.Reconnecting

    private suspend fun endInitialCall(callId: CallId, reason: CallTerminationReason, authority: CallEventAuthority?) {
        withContext(authority?.mediaGenerationContext ?: EmptyCoroutineContext) { signaling.end(callId, reason) }
    }

    private suspend fun cleanupDetachedStart(
        owner: CallOwner, callId: CallId, reason: CallTerminationReason, authority: CallEventAuthority? = null,
    ) {
        val mediaCleanup = leaveMedia(owner)
        runCatching { endInitialCall(callId, reason, authority) }
        endPlatform(owner, reason, mediaCleanup)
    }

    private data class IncomingPlan(
        val owner: CallOwner,
        val snapshot: CallSessionSnapshot,
        val callId: CallId,
        val participant: CallParticipant,
        val generation: Long,
        val acknowledgementAuthority: CallEventAuthority?,
        val dispatch: Any = Any(),
    )

    private data class TerminalPlan(
        val owner: CallOwner,
        val snapshot: CallSessionSnapshot,
        val callId: CallId?,
        val generation: Long,
        val dispatch: Any = Any(),
    )

    private data class FailurePlan(
        val owner: CallOwner,
        val callId: CallId?,
        val generation: Long,
        val voiceGeneration: Long,
        val snapshot: CallSessionSnapshot,
        val authority: CallEventAuthority?,
    )

    suspend fun acceptIncoming(): StartCallResult {
        val owner = operation.withLock { currentOwner }
            ?: return StartCallResult.Failed("call_offer_unavailable")
        return acceptIncoming(owner)
    }

    suspend fun acceptIncoming(owner: CallOwner): StartCallResult {
        return acceptIncoming(owner, { true })
    }

    suspend fun acceptIncoming(
        owner: CallOwner,
        canAccept: () -> Boolean,
        onServerAccepted: () -> Boolean = { true },
    ): StartCallResult {
        if (!ownerCurrent(owner)) return StartCallResult.Failed("call_offer_unavailable")
        val plan = operation.withLock {
            val current = mutableState.value
            val callId = current.callId
            val participant = current.participant
            if (ownerAuthority?.stillCurrent() == false || currentOwner != owner || current.direction != CallDirection.Incoming || current.state != CallState.Ringing ||
                callId == null || participant == null || !canAccept()) return StartCallResult.Failed("call_offer_unavailable")
            cancelIncomingExpiry()
            ownerAuthority?.answering()
            val acknowledgementAuthority = signaling.mediaGenerationAuthority(callId)
            mutableState.value = current.copy(state = CallState.Answering)
            logger("call state=answering")
            IncomingPlan(owner, current, callId, participant, transitionGeneration, acknowledgementAuthority).also { incomingActionReservation.value = it.dispatch }
        }
        return try {
            withContext(IncomingCallActionDispatchGuard {
                incomingActionReservation.value === plan.dispatch && mutableState.value.state == CallState.Answering && canAccept()
            }) { signaling.answer(plan.callId) }
            // This checkpoint precedes native/media IO; Telecom's bounded action
            // deadline must not include an arbitrarily slow ICE/join operation.
            val accepted = operation.withLock {
                if (currentOwner != plan.owner || transitionGeneration != plan.generation ||
                    mutableState.value.callId != plan.callId || mutableState.value.state != CallState.Answering ||
                    plan.acknowledgementAuthority?.stillCurrent() == false) false
                else runCatching { onServerAccepted() }.getOrDefault(false)
            }
            if (!accepted) {
                withContext(NonCancellable) { cleanupDetachedStart(plan.owner, plan.callId, CallTerminationReason.Cancelled, plan.acknowledgementAuthority) }
                retireAcceptedReservation(plan)
                return StartCallResult.Failed("call_accept_cancelled")
            }
            platform.start(plan.owner, plan.callId, plan.participant, CallDirection.Incoming)
            val connecting = operation.withLock {
                if (currentOwner != plan.owner || plan.generation != transitionGeneration || mutableState.value.callId != plan.callId ||
                    mutableState.value.state != CallState.Answering) false
                else {
                    incomingActionReservation.value = null
                    mutableState.value = mutableState.value.copy(state = CallState.Connecting)
                    true
                }
            }
            if (!connecting) {
                withContext(NonCancellable) { cleanupDetachedStart(plan.owner, plan.callId, CallTerminationReason.Cancelled, plan.acknowledgementAuthority) }
                return StartCallResult.Failed("call_accept_cancelled")
            }
            if (!joinMedia(plan.owner, plan.generation, plan.callId, plan.callId.value, plan.acknowledgementAuthority)) {
                val reason = operation.withLock {
                    if (currentOwner == plan.owner && mutableState.value.callId == plan.callId && mutableState.value.state == CallState.Failed)
                        CallTerminationReason.Failed else CallTerminationReason.Cancelled
                }
                withContext(NonCancellable) { cleanupDetachedStart(plan.owner, plan.callId, reason, plan.acknowledgementAuthority) }
                return StartCallResult.Failed(if (reason == CallTerminationReason.Failed) "call_media_failed" else "call_accept_cancelled")
            }
            StartCallResult.Started(plan.callId)
        } catch (_: IncomingActionNotDispatched) {
            withContext(NonCancellable) { rollbackIncomingAction(plan.owner, plan.callId, plan.generation, plan.snapshot) }
            StartCallResult.Failed("call_action_not_dispatched")
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { endInitialCall(plan.callId, CallTerminationReason.Cancelled, plan.acknowledgementAuthority) }
                val mediaCleanup = leaveMedia(plan.owner)
                endPlatform(plan.owner, CallTerminationReason.Cancelled, mediaCleanup)
                operation.withLock {
                    if (currentOwner == plan.owner && plan.generation == transitionGeneration && mutableState.value.callId == plan.callId) {
                        transitionGeneration += 1
                        mutableState.value = plan.snapshot.copy(
                            state = CallState.Cancelled,
                            terminationReason = CallTerminationReason.Cancelled,
                            media = CallMediaState(),
                            networkUsage = usage.finish(nowEpochMillis()),
                            error = "call_accept_cancelled",
                        )
                    }
                }
            }
            throw cancelled
        } catch (error: Throwable) {
            runCatching { endInitialCall(plan.callId, CallTerminationReason.Failed, plan.acknowledgementAuthority) }
            val mediaCleanup = leaveMedia(plan.owner)
            endPlatform(plan.owner, CallTerminationReason.Failed, mediaCleanup)
            operation.withLock {
                if (currentOwner == plan.owner && plan.generation == transitionGeneration && mutableState.value.callId == plan.callId) {
                    transitionGeneration += 1
                    mutableState.value = plan.snapshot.copy(
                        state = CallState.Failed,
                        terminationReason = CallTerminationReason.Failed,
                        media = CallMediaState(),
                        networkUsage = usage.finish(nowEpochMillis()),
                        error = "call_accept_failed",
                    )
                }
            }
            StartCallResult.Failed("call_accept_failed")
        }
    }

    suspend fun rejectIncoming() {
        val owner = operation.withLock { currentOwner } ?: return
        rejectIncoming(owner)
    }

    suspend fun rejectIncoming(owner: CallOwner) {
        rejectIncoming(owner) { true }
    }

    suspend fun rejectIncoming(owner: CallOwner, canReject: () -> Boolean) {
        if (!ownerCurrent(owner)) return
        val plan = operation.withLock {
            val current = mutableState.value
            val callId = current.callId ?: return
            if (ownerAuthority?.stillCurrent() == false || currentOwner != owner || current.direction != CallDirection.Incoming || current.state != CallState.Ringing || !canReject()) return
            transitionGeneration += 1
            mutableState.value = current.copy(state = CallState.Ending)
            TerminalPlan(owner, current, callId, transitionGeneration).also { incomingActionReservation.value = it.dispatch }
        }
        try {
            withContext(IncomingCallActionDispatchGuard {
                incomingActionReservation.value === plan.dispatch && mutableState.value.state == CallState.Ending && canReject()
            }) { signaling.reject(plan.callId!!) }
        } catch (_: IncomingActionNotDispatched) {
            withContext(NonCancellable) { rollbackIncomingAction(plan.owner, plan.callId!!, plan.generation, plan.snapshot) }
            return
        } catch (cancelled: CancellationException) {
            // Submitted cancellation is an unknown outcome; never project Rejected.
            withContext(NonCancellable) { retireUnknownRejection(plan) }
            throw cancelled
        } catch (_: Exception) {
            retireUnknownRejection(plan)
            return
        }
        val mediaCleanup = leaveMedia(plan.owner)
        endPlatform(plan.owner, CallTerminationReason.Rejected, mediaCleanup)
        operation.withLock {
            if (currentOwner == plan.owner && transitionGeneration == plan.generation && mutableState.value.callId == plan.callId) {
                mutableState.value = plan.snapshot.copy(
                    state = CallState.Rejected,
                    terminationReason = CallTerminationReason.Rejected,
                    media = CallMediaState(),
                    networkUsage = usage.finish(nowEpochMillis()),
                )
            }
        }
    }

    private suspend fun retireAcceptedReservation(plan: IncomingPlan) = operation.withLock {
        if (currentOwner == plan.owner && transitionGeneration == plan.generation && mutableState.value.callId == plan.callId) {
            transitionGeneration += 1
            mutableState.value = plan.snapshot.copy(state = CallState.Cancelled, terminationReason = CallTerminationReason.Cancelled)
        }
    }

    private suspend fun retireUnknownRejection(plan: TerminalPlan) {
        endPlatform(plan.owner, CallTerminationReason.Failed, CallCleanupResult.Succeeded)
        operation.withLock {
            if (currentOwner == plan.owner && transitionGeneration == plan.generation && mutableState.value.callId == plan.callId) {
                mutableState.value = plan.snapshot.copy(state = CallState.Failed,
                    terminationReason = CallTerminationReason.Failed, error = "call_reject_outcome_unknown")
            }
        }
    }

    private suspend fun rollbackIncomingAction(owner: CallOwner, callId: CallId, generation: Long, snapshot: CallSessionSnapshot) {
        val authority = operation.withLock {
            if (currentOwner != owner || transitionGeneration != generation || mutableState.value.callId != callId) return
            ownerAuthority?.also { it.actionNotDispatched() }
        }
        val valid = authority?.check() != false
        val clean = operation.withLock {
            if (currentOwner != owner || transitionGeneration != generation || mutableState.value.callId != callId) return
            if (valid && authority?.stillCurrent() != false) {
                incomingActionReservation.value = null
                mutableState.value = snapshot
                voiceRecoveryAuthority = null
                scheduleIncomingExpiryLocked(owner, callId, generation, authority)
                false
            } else {
                transitionGeneration += 1
                mutableState.value = snapshot.copy(state = CallState.Expired, terminationReason = CallTerminationReason.Expired)
                true
            }
        }
        if (clean) endPlatform(owner, CallTerminationReason.Expired, CallCleanupResult.Succeeded)
    }

    suspend fun setMuted(muted: Boolean) {
        val owner = operation.withLock { currentOwner } ?: return
        setMuted(owner, muted)
    }

    suspend fun setMuted(owner: CallOwner, muted: Boolean) {
        val plan = operation.withLock {
            val current = mutableState.value
            val bound = voiceGeneration
            if (currentOwner != owner || mediaOwner != owner || current.state !in ActiveStates || current.callId == null ||
                bound == null || bound == Long.MIN_VALUE || bound != voice.snapshot.value.generation ||
                voiceRecoveryAuthority?.stillCurrent() == false) return
            Triple(current.callId, transitionGeneration, bound)
        }
        mediaOperation.withLock {
            val valid = operation.withLock {
                currentOwner == owner && mediaOwner == owner && mutableState.value.callId == plan.first &&
                    transitionGeneration == plan.second && voiceGeneration == plan.third &&
                    voice.snapshot.value.generation == plan.third && mutableState.value.state in ActiveStates &&
                    voiceRecoveryAuthority?.stillCurrent() != false
            }
            if (!valid) return@withLock
            voice.setMuted(muted)
            operation.withLock {
                if (currentOwner == owner && mediaOwner == owner && mutableState.value.callId == plan.first &&
                    transitionGeneration == plan.second && voiceGeneration == plan.third &&
                    voice.snapshot.value.generation == plan.third && mutableState.value.state in ActiveStates &&
                    voiceRecoveryAuthority?.stillCurrent() != false) updateMedia(muted = muted)
            }
        }
        logger("call muted=$muted")
    }

    suspend fun requestRoute(route: CallAudioRoute) {
        val owner = operation.withLock { currentOwner } ?: return
        requestRoute(owner, route)
    }

    suspend fun requestRoute(owner: CallOwner, route: CallAudioRoute) {
        val plan = operation.withLock {
            val current = mutableState.value
            if (currentOwner != owner || current.state !in ActiveStates || current.callId == null) return
            current.callId to transitionGeneration
        }
        val applied = platform.requestRoute(owner, route)
        operation.withLock {
            if (currentOwner == owner && mutableState.value.callId == plan.first && transitionGeneration == plan.second) {
                updateMedia(route = applied)
            }
        }
        logger("call route=${applied.name.lowercase()}")
    }

    suspend fun signalingInterrupted() = signalingInterrupted(null)

    private suspend fun signalingInterrupted(scoped: ScopedCallEvent?) {
        // Capture the affected owner before waiting on media IO. A delayed loss must
        // never capture whichever new owner happens to exist after that wait.
        val candidate = operation.withLock {
            if (scoped?.authority?.stillCurrent() == false ||
                scoped?.sequence?.let { it <= ownerBirthWatermark } == true) return
            recoveryTicket = null
            val serial = ++recoverySerial
            val current = mutableState.value
            val owner = currentOwner ?: return
            if (mediaOwner != owner || current.state !in ActiveStates || current.state == CallState.Ending || current.callId == null) return
            RecoveryTicket(owner, current.callId, transitionGeneration, serial, scoped?.authority)
        }
        mediaOperation.withLock {
            val ticket = operation.withLock {
                if (candidate.serial != recoverySerial || currentOwner != candidate.owner ||
                    transitionGeneration != candidate.generation || mutableState.value.callId != candidate.callId ||
                    candidate.authority?.stillCurrent() == false) return
                val current = mutableState.value
                if (mediaOwner != candidate.owner || current.state !in ActiveStates ||
                    current.state == CallState.Ending || current.callId == null) return
                recoveryTicket = candidate
                // Only a trusted recovery may bind a replacement media generation.
                voiceGeneration = Long.MIN_VALUE
                mutableState.value = current.copy(state = CallState.Reconnecting)
                candidate
            }
            if (operation.withLock { matchesRecoveryLocked(ticket) }) voice.signalingInterrupted()
        }
    }

    suspend fun signalingRecovered() = signalingRecovered(null)

    private suspend fun signalingRecovered(scoped: ScopedCallEvent?) {
        if (scoped?.authority?.check() == false) return
        val ticket = mediaOperation.withLock {
            val ticket = operation.withLock {
                if (scoped?.authority?.stillCurrent() == false ||
                    scoped?.sequence?.let { it <= ownerBirthWatermark } == true) return
                recoveryTicket?.takeIf { matchesRecoveryLocked(it) && mediaOwner == it.owner }
            } ?: return
            voice.signalingRecovered()
            // Android invalidates this guard synchronously at raw loss ingress,
            // even while this sequential collector is blocked inside recovery.
            if (scoped?.authority?.check() == false) return
            operation.withLock {
                if (!matchesRecoveryLocked(ticket) || mediaOwner != ticket.owner || scoped?.authority?.stillCurrent() == false) return
                recoveryTicket = null
                voiceGeneration = voice.snapshot.value.generation
                voiceRecoveryAuthority = scoped?.authority ?: ticket.authority
                onVoiceChangedLocked(voice.snapshot.value)
            }
            ticket
        }
        if (!owns(ticket.owner, ticket.generation, ticket.callId)) return
        runCatching { signaling.deliveryStatus(ticket.callId) }.getOrNull()?.let { mergeDelivery(it, scoped?.authority) }
    }

    suspend fun end(reason: CallTerminationReason = CallTerminationReason.Local) {
        val owner = operation.withLock { currentOwner } ?: return
        end(owner, reason)
    }

    suspend fun end(owner: CallOwner, reason: CallTerminationReason = CallTerminationReason.Local) {
        if (!ownerCurrent(owner)) return
        val plan = operation.withLock {
            val current = mutableState.value
            if (ownerAuthority?.stillCurrent() == false || currentOwner != owner || current.state !in ActiveStates) return
            transitionGeneration += 1
            cancelUnreachedCallTimeout()
            mutableState.value = current.copy(state = CallState.Ending)
            TerminalPlan(owner, current, current.callId, transitionGeneration)
        }
        val mediaCleanup = leaveMedia(plan.owner)
        if (reason != CallTerminationReason.Remote) {
            plan.callId?.let { callId -> runCatching { signaling.end(callId, reason) } }
        }
        endPlatform(plan.owner, reason, mediaCleanup)
        operation.withLock {
            if (currentOwner != plan.owner || transitionGeneration != plan.generation || mutableState.value.callId != plan.callId) return@withLock
            durationJob?.cancel()
            durationJob = null
            voiceGeneration = null
            mutableState.value = plan.snapshot.copy(
                state = CallState.Ended,
                terminationReason = reason,
                media = CallMediaState(),
                networkUsage = usage.finish(nowEpochMillis()),
            )
        }
        logger("call state=ended reason=${reason.name.lowercase()}")
    }

    private fun onVoiceChangedLocked(voice: VoiceRoomSnapshot) {
        val current = mutableState.value
        val owner = currentOwner ?: return
        if (current.state !in ActiveStates) return
        if (voiceRecoveryAuthority?.stillCurrent() == false) return
        if (voiceGeneration?.let { it != voice.generation } == true) return
        val next = when (voice.state) {
            VoiceRoomState.Idle, VoiceRoomState.PermissionRequired -> current.state
            VoiceRoomState.Joining, VoiceRoomState.Negotiating -> CallState.Connecting
            VoiceRoomState.WaitingForPeer -> {
                if (current.direction == CallDirection.Outgoing && requirePresentationForRingback &&
                    !current.delivery.permitsWaitingRingback()) {
                    CallState.Connecting
                } else {
                    CallState.Ringing
                }
            }
            VoiceRoomState.Connected -> CallState.Active
            VoiceRoomState.Reconnecting -> CallState.Reconnecting
            VoiceRoomState.Failed, VoiceRoomState.Unavailable -> CallState.Failed
        }
        if (next != current.state) {
            platform.setRingback(owner,
                current.direction == CallDirection.Outgoing && next == CallState.Ringing &&
                    (!requirePresentationForRingback || current.delivery.permitsWaitingRingback()),
            )
        }
        val becameActive = next == CallState.Active && current.state != CallState.Active
        val activeTransitionAtEpochMillis = if (becameActive) nowEpochMillis() else null
        val activeSinceEpochMillis = if (becameActive) {
            current.activeSinceEpochMillis ?: activeTransitionAtEpochMillis
        } else {
            current.activeSinceEpochMillis
        }
        if (activeTransitionAtEpochMillis != null) {
            usage.markConnected(activeTransitionAtEpochMillis)
        } else if (current.state == CallState.Active && next != CallState.Active) {
            usage.markMediaInactive(nowEpochMillis())
        }
        mutableState.value = current.copy(
            state = next,
            media = current.media.copy(muted = voice.muted),
            activeSinceEpochMillis = activeSinceEpochMillis,
            terminationReason = if (next == CallState.Failed) CallTerminationReason.Failed else current.terminationReason,
            error = if (next == CallState.Failed) voice.error ?: "call_media_failed" else current.error,
            networkUsage = usage.update(voice),
        )
        if (becameActive) {
            cancelUnreachedCallTimeout()
            logger("call state=active")
            durationJob?.cancel()
            val activeGeneration = transitionGeneration
            val activeCallId = current.callId
            durationJob = scope.launch {
                while (true) {
                    delay(1_000)
                    val keepRunning = operation.withLock {
                        val snapshot = mutableState.value
                        if (currentOwner != owner || transitionGeneration != activeGeneration || snapshot.callId != activeCallId ||
                            snapshot.state != CallState.Active) return@withLock false
                        val activeSince = snapshot.activeSinceEpochMillis ?: return@withLock false
                        mutableState.value = snapshot.copy(
                            elapsedSeconds = ((nowEpochMillis() - activeSince) / 1_000).coerceAtLeast(0),
                        )
                        true
                    }
                    if (!keepRunning) break
                }
            }
            scope.launch {
                if (activeCallId != null && owns(owner, activeGeneration, activeCallId)) platform.markActive(owner)
            }
        }
        if (next == CallState.Failed && current.state != CallState.Failed) {
            val failed = FailurePlan(owner, current.callId, transitionGeneration, voice.generation, mutableState.value, voiceRecoveryAuthority)
            val cleanup = scope.launch(start = CoroutineStart.LAZY) { releaseFailedCall(failed) }
            failedCleanupJob = cleanup
            failedCleanupOwner = owner
            cleanup.start()
        }
    }

    private suspend fun releaseFailedCall(failed: FailurePlan) {
        try {
            if (failed.authority?.check() == false) return
            if (!matchesFailure(failed)) return
            val mediaCleanup = leaveMedia(failed.owner)
            if (failed.authority?.check() == false || !matchesFailure(failed)) return
            failed.callId?.let { callId -> runCatching { signaling.end(callId, CallTerminationReason.Failed) } }
            endPlatform(failed.owner, CallTerminationReason.Failed, mediaCleanup)
            operation.withLock {
                if (!matchesFailureLocked(failed)) return@withLock
                durationJob?.cancel()
                durationJob = null
                voiceGeneration = null
                mutableState.value = failed.snapshot.copy(
                    media = CallMediaState(),
                    networkUsage = usage.finish(nowEpochMillis()),
                )
            }
        } finally {
            operation.withLock {
                if (failedCleanupOwner == failed.owner) {
                    failedCleanupJob = null
                    failedCleanupOwner = null
                }
            }
        }
    }

    private suspend fun matchesFailure(failed: FailurePlan): Boolean = operation.withLock { matchesFailureLocked(failed) }

    private fun matchesFailureLocked(failed: FailurePlan): Boolean =
        failed.authority?.stillCurrent() != false && currentOwner == failed.owner && transitionGeneration == failed.generation && voiceGeneration == failed.voiceGeneration &&
            mutableState.value.callId == failed.callId && mutableState.value.state == CallState.Failed

    private class PendingColdAdmission(
        val owner: CallOwner,
        val offer: CallSignalingEvent.IncomingOffered,
        val generation: Long,
        val authority: CallEventAuthority?,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PendingColdAdmission>
        var observedPresentation = false // Only accessed under operation.
    }

    suspend fun incomingOwner(callId: CallId): CallOwner? {
        val presentation = currentCoroutineContext()[PendingColdAdmission]
        return operation.withLock {
            pendingCold?.takeIf {
                it === presentation && it.offer.callId == callId && it.authority?.stillCurrent() != false
            }?.let { return@withLock it.owner }
            currentOwner?.takeIf {
                ownerAuthority?.stillCurrent() != false && mutableState.value.callId == callId &&
                    mutableState.value.direction == CallDirection.Incoming && mutableState.value.state == CallState.Ringing
            }
        }
    }

    suspend fun restoreIncomingIfIdle(
        offer: CallSignalingEvent.IncomingOffered,
        isCurrent: suspend () -> Boolean,
    ): Boolean = onIncomingOffered(offer, isCurrent)

    suspend fun restoreIncomingIfIdle(
        offer: CallSignalingEvent.IncomingOffered,
        authority: CallEventAuthority,
        isCurrent: suspend () -> Boolean,
    ): Boolean = onIncomingOffered(offer, isCurrent, authority)

    private suspend fun onIncomingOffered(
        event: CallSignalingEvent.IncomingOffered,
        restorationCurrent: (suspend () -> Boolean)? = null,
        authority: CallEventAuthority? = null,
        sequence: Long? = null,
    ): Boolean {
        if (restorationCurrent == null && authority === LegacyCallEventAuthority) return onLegacyIncomingOffered(event, sequence)
        var admissionGeneration = operation.withLock { transitionGeneration }
        if (restorationCurrent?.invoke() == false || !incomingSequenceCurrent(sequence)) return false
        val initiallyCurrent = authority?.check() != false
        if (!incomingSequenceCurrent(sequence)) return false
        val competing = operation.withLock {
            pendingCold != null || mutableState.value.state in ActiveStates || platformCleanupOwner != null
        }
        if (competing) {
            if (restorationCurrent == null && initiallyCurrent && authority?.quietAdmission != true && authority?.check() != false) {
                if (operation.withLock { sequence?.let { it <= accountClearWatermark } != true && authority?.stillCurrent() != false && mutableState.value.callId != event.callId && pendingCold?.offer?.callId != event.callId }) {
                    runCatching { signaling.end(event.callId, CallTerminationReason.Busy) }
                }
            }
            return false
        }
        var replacementAttempted = false
        suspend fun replacement(): CallSignalingEvent.IncomingOffered? {
            if (replacementAttempted || restorationCurrent != null || operation.withLock {
                    transitionGeneration != admissionGeneration || sequence?.let { it <= accountClearWatermark } == true || pendingCold != null ||
                        mutableState.value.state in ActiveStates || platformCleanupOwner != null
                }) return null
            replacementAttempted = true
            val fresh = authority?.replacementIncoming(event)
            return fresh?.takeIf { incomingSequenceCurrent(sequence) }
        }
        val initial = if (!initiallyCurrent) null else if (authority == null) event else authority.prepareIncoming(event)
        if (!incomingSequenceCurrent(sequence)) return false
        val prepared = initial ?: replacement() ?: return false
        if (onIncomingOfferedOnce(prepared, restorationCurrent, authority, sequence, { admissionGeneration }, { admissionGeneration = it })) return true
        val fresh = replacement() ?: return false
        return onIncomingOfferedOnce(fresh, null, authority, sequence, { admissionGeneration }, { admissionGeneration = it })
    }

    private suspend fun incomingSequenceCurrent(sequence: Long?): Boolean = operation.withLock {
        sequence?.let { it <= accountClearWatermark } != true
    }

    private suspend fun onIncomingOfferedOnce(
        event: CallSignalingEvent.IncomingOffered,
        restorationCurrent: (suspend () -> Boolean)?,
        authority: CallEventAuthority?,
        sequence: Long? = null,
        expectedGeneration: () -> Long,
        reservedGeneration: (Long) -> Unit,
    ): Boolean {
        if (restorationCurrent == null && authority === LegacyCallEventAuthority) return onLegacyIncomingOffered(event, sequence)
        // Never await adapter/vault authority under the session mutex.
        if (restorationCurrent?.invoke() == false || !incomingSequenceCurrent(sequence)) return false
        if (authority?.check() == false || !incomingSequenceCurrent(sequence)) return false
        val offeredOwner = ownerFactory()
        val plan = operation.withLock {
            val current = mutableState.value
            if (transitionGeneration != expectedGeneration() || sequence?.let { it <= accountClearWatermark } == true || authority?.stillCurrent() == false) return false
            if (current.callId == event.callId || pendingCold?.offer?.callId == event.callId) {
                logger("duplicate incoming call ignored")
                return false
            }
            if (restorationCurrent != null && (current.state != CallState.Idle ||
                    failedCleanupJob != null || platformCleanupOwner != null || currentOwner != null)) return false
            if (pendingCold != null || current.state in ActiveStates || platformCleanupOwner != null) return@withLock null
            transitionGeneration += 1
            reservedGeneration(transitionGeneration)
            PendingColdAdmission(offeredOwner, event, transitionGeneration, authority).also { pendingCold = it }
        }
        if (plan == null) {
            if (restorationCurrent == null && authority?.quietAdmission != true &&
                authority?.check() != false && incomingSequenceCurrent(sequence) && authority?.stillCurrent() != false) {
                runCatching { signaling.end(event.callId, CallTerminationReason.Busy) }
            }
            return false
        }
        var committed = false
        var presentationCompleted = false
        try {
            withContext(plan + (authority?.incomingPresentationContext ?: EmptyCoroutineContext)) {
                if (restorationCurrent?.invoke() == false || authority?.check() == false ||
                    operation.withLock { sequence?.let { it <= accountClearWatermark } == true || pendingCold !== plan || transitionGeneration != plan.generation || authority?.stillCurrent() == false }) return@withContext
                platform.presentIncoming(plan.owner, event.callId, event.caller)
                if (platform.confirmsIncomingPresentation) confirmIncomingPresented(event.callId)
                presentationCompleted = true
            }
            if (!presentationCompleted || restorationCurrent?.invoke() == false || authority?.check() == false || !incomingSequenceCurrent(sequence)) return false
            currentCoroutineContext().ensureActive()
            operation.withLock {
                if (sequence?.let { it <= accountClearWatermark } == true || pendingCold !== plan || transitionGeneration != plan.generation || authority?.stillCurrent() == false) return false
                authority?.adopted()
                if (authority?.stillCurrent() == false) return false
                currentOwner = plan.owner
                ownerBirthWatermark = signaling.eventWatermark
                ownerAuthority = authority
                voiceGeneration = Long.MIN_VALUE
                receiptInFlight = null
                confirmedPresentation = null
                usage.reset()
                mutableState.value = CallSessionSnapshot(event.callId, event.applicationContext, event.caller,
                    CallDirection.Incoming, CallState.Ringing)
                pendingCold = null
                committed = true
                presentedIncomingCallId.value = event.callId
                scheduleIncomingExpiryLocked(plan.owner, event.callId, plan.generation, authority)
            }
            if (plan.observedPresentation) confirmIncomingPresented(event.callId)
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            operation.withLock {
                if (pendingCold === plan && restorationCurrent == null && authority?.stillCurrent() != false) {
                    mutableState.value = CallSessionSnapshot(
                        state = CallState.Failed,
                        terminationReason = CallTerminationReason.Failed,
                        error = "call_presentation_failed",
                    )
                }
            }
            return false
        } finally {
            if (!committed) withContext(NonCancellable) {
                operation.withLock { if (pendingCold === plan) pendingCold = null }
                // Exact native owner only. A provisional slot never owns media or
                // a server Answer/End obligation, and cannot undo a committed call.
                endPlatform(plan.owner, CallTerminationReason.Cancelled, CallCleanupResult.Succeeded)
            }
        }
    }

    /** Existing iOS/fake transports retain their normal, immediately answerable offer flow. */
    private suspend fun onLegacyIncomingOffered(event: CallSignalingEvent.IncomingOffered, sequence: Long? = null): Boolean {
        val owner = ownerFactory()
        val generation = operation.withLock {
            if (sequence?.let { it <= accountClearWatermark } == true) return false
            if (mutableState.value.callId == event.callId) return false
            if (pendingCold != null || mutableState.value.state in ActiveStates || platformCleanupOwner != null) return@withLock null
            transitionGeneration += 1
            currentOwner = owner
            ownerAuthority = null
            ownerBirthWatermark = signaling.eventWatermark
            voiceGeneration = Long.MIN_VALUE
            receiptInFlight = null
            confirmedPresentation = null
            usage.reset()
            mutableState.value = CallSessionSnapshot(event.callId, event.applicationContext, event.caller,
                CallDirection.Incoming, CallState.Ringing)
            transitionGeneration
        }
        if (generation == null) {
            runCatching { signaling.end(event.callId, CallTerminationReason.Busy) }
            return false
        }
        try {
            platform.presentIncoming(owner, event.callId, event.caller)
            val presented = operation.withLock {
                (currentOwner == owner && transitionGeneration == generation && mutableState.value.callId == event.callId &&
                    mutableState.value.state in setOf(CallState.Ringing, CallState.Answering, CallState.Connecting)).also {
                    if (it) presentedIncomingCallId.value = event.callId
                }
            }
            if (presented && platform.confirmsIncomingPresentation) confirmIncomingPresented(event.callId)
            return presented
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            val cleanup = leaveMedia(owner)
            endPlatform(owner, CallTerminationReason.Failed, cleanup)
            operation.withLock {
                if (currentOwner == owner && transitionGeneration == generation && mutableState.value.callId == event.callId) {
                    mutableState.value = mutableState.value.copy(state = CallState.Failed,
                        terminationReason = CallTerminationReason.Failed, media = CallMediaState(),
                        networkUsage = usage.finish(nowEpochMillis()), error = "call_presentation_failed")
                }
            }
            return false
        }
    }

    suspend fun confirmIncomingPresented(callId: CallId) {
        val presentation = currentCoroutineContext()[PendingColdAdmission]
        val authority = operation.withLock {
            pendingCold?.let {
                if (it === presentation && it.offer.callId == callId && it.authority?.stillCurrent() != false) {
                    it.observedPresentation = true
                }
                return
            }
            ownerAuthority
        }
        if (authority?.check() == false) return
        val plan = operation.withLock {
            if (authority?.stillCurrent() == false) return
            val current = mutableState.value
            val owner = currentOwner ?: return
            if (current.callId != callId || current.direction != CallDirection.Incoming ||
                current.state !in setOf(CallState.Ringing, CallState.Answering, CallState.Connecting) ||
                confirmedPresentation == callId || receiptInFlight == callId) return
            receiptInFlight = callId
            owner to transitionGeneration
        }
        try {
            signaling.confirmIncomingReceipt(callId)
            operation.withLock {
                if (currentOwner == plan.first && transitionGeneration == plan.second && mutableState.value.callId == callId) {
                    confirmedPresentation = callId
                }
                if (receiptInFlight == callId) receiptInFlight = null
            }
        } catch (cancelled: CancellationException) {
            operation.withLock { if (receiptInFlight == callId) receiptInFlight = null }
            throw cancelled
        } catch (error: Exception) {
            operation.withLock { if (receiptInFlight == callId) receiptInFlight = null }
            logger("call receipt confirmation failed type=${error::class.simpleName}")
        }
    }

    suspend fun clearForAccountChange() {
        val provisional: PendingColdAdmission?
        val (owner, current, cleanup) = operation.withLock {
            provisional = pendingCold
            pendingCold = null
            accountClearWatermark = signaling.eventWatermark
            transitionGeneration += 1
            cancelUnreachedCallTimeout()
            val snapshot = mutableState.value
            durationJob?.cancel()
            durationJob = null
            voiceGeneration = null
            receiptInFlight = null
            confirmedPresentation = null
            presentedIncomingCallId.value = null
            val owned = currentOwner
            currentOwner = null
            mutableState.value = CallSessionSnapshot()
            Triple(owned, snapshot, failedCleanupJob)
        }
        cleanup?.cancelAndJoin()
        operation.withLock {
            if (failedCleanupJob === cleanup) {
                failedCleanupJob = null
                failedCleanupOwner = null
            }
        }
        val mediaCleanup = owner?.let { leaveMedia(it) } ?: CallCleanupResult.Succeeded
        current.callId?.let { runCatching { signaling.end(it, CallTerminationReason.Cancelled) } }
        owner?.let { endPlatform(it, CallTerminationReason.Cancelled, mediaCleanup) }
        provisional?.let { endPlatform(it.owner, CallTerminationReason.Cancelled, CallCleanupResult.Succeeded) }
    }

    suspend fun dismissTerminal(): Unit = operation.withLock {
        if (pendingCold != null) return
        if (mutableState.value.state in ActiveStates) return
        transitionGeneration += 1
        cancelUnreachedCallTimeout()
        currentOwner = null
        mutableState.value = CallSessionSnapshot()
    }

    private suspend fun mergeDelivery(status: CallDeliveryStatus, authority: CallEventAuthority? = null) {
        if (authority?.check() == false) return
        if (status.terminal) invalidateProvisional(status.callId, authority)
        val cleanupPlan = operation.withLock {
            if (authority?.stillCurrent() == false) return
            val current = mutableState.value
            val owner = currentOwner ?: return
            if (current.callId != status.callId || status.revision <= (current.delivery?.revision ?: -1)) return
            if (status.state in setOf(CallDeliveryState.Presented, CallDeliveryState.Answered) ||
                status.wasPresented || status.terminal) {
                cancelUnreachedCallTimeout()
            }
            if (!status.terminal) {
                val nextState = if (
                    current.direction == CallDirection.Outgoing &&
                    current.state == CallState.Connecting &&
                    voice.snapshot.value.state == VoiceRoomState.WaitingForPeer &&
                    (!requirePresentationForRingback || status.permitsWaitingRingback())
                ) {
                    CallState.Ringing
                } else {
                    current.state
                }
                mutableState.value = current.copy(delivery = status, state = nextState)
                if (current.direction == CallDirection.Outgoing && nextState == CallState.Ringing) {
                    platform.setRingback(owner,
                        status.state != CallDeliveryState.Answered &&
                            (!requirePresentationForRingback || status.permitsWaitingRingback()),
                    )
                }
                return
            }
            val (terminalState, reason) = terminalProjection(status.terminalReason)
            transitionGeneration += 1
            durationJob?.cancel()
            durationJob = null
            voiceGeneration = null
            platform.setRingback(owner, false)
            mutableState.value = current.copy(
                state = terminalState,
                terminationReason = reason,
                media = CallMediaState(),
                networkUsage = usage.finish(nowEpochMillis()),
                delivery = status,
            )
            owner to reason
        }
        val mediaCleanup = leaveMedia(cleanupPlan.first)
        endPlatform(cleanupPlan.first, cleanupPlan.second, mediaCleanup)
    }

    private fun scheduleUnreachedCallTimeout(owner: CallOwner, callId: CallId, generation: Long) {
        cancelUnreachedCallTimeout()
        unreachedCallTimeoutJob = scope.launch {
            delay(UnreachedCallTimeoutMillis)
            val shouldEnd = operation.withLock {
                val current = mutableState.value
                currentOwner == owner && transitionGeneration == generation &&
                    current.callId == callId &&
                    current.direction == CallDirection.Outgoing &&
                    current.state in setOf(CallState.Connecting, CallState.Ringing) &&
                    current.activeSinceEpochMillis == null &&
                    current.delivery?.wasPresented != true &&
                    current.delivery?.state !in setOf(CallDeliveryState.Presented, CallDeliveryState.Answered)
            }
            if (shouldEnd) end(owner, CallTerminationReason.Missed)
        }
    }

    private fun cancelUnreachedCallTimeout() {
        unreachedCallTimeoutJob?.cancel()
        unreachedCallTimeoutJob = null
    }

    private fun cancelIncomingExpiry() {
        incomingExpiryJob?.cancel()
        incomingExpiryJob = null
    }

    private fun scheduleIncomingExpiryLocked(owner: CallOwner, callId: CallId, generation: Long, authority: CallEventAuthority?) {
        cancelIncomingExpiry()
        val expiry = authority?.offerExpiresAtEpochMillis ?: return
        incomingExpiryJob = scope.launch {
            while (true) {
                val remaining = expiry - nowEpochMillis()
                if (remaining > 0) { delay(remaining); continue }
                // check() may be false because the offer expired offline. This is
                // local projection cleanup only, bound to the same immutable proof.
                withTimeoutOrNull(5_000) {
                    try { authority.check() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                }
                val expired = operation.withLock {
                    if (currentOwner != owner || transitionGeneration != generation || ownerAuthority !== authority ||
                        mutableState.value.callId != callId || mutableState.value.direction != CallDirection.Incoming ||
                        mutableState.value.state != CallState.Ringing || mediaOwner == owner ||
                        authority.offerExpiresAtEpochMillis != expiry || nowEpochMillis() < expiry) false
                    else {
                        incomingExpiryJob = null
                        transitionGeneration += 1
                        mutableState.value = mutableState.value.copy(state = CallState.Expired,
                            terminationReason = CallTerminationReason.Expired)
                        true
                    }
                }
                if (expired) endPlatform(owner, CallTerminationReason.Expired, CallCleanupResult.Succeeded)
                return@launch
            }
        }
    }

    private fun terminalProjection(value: String?): Pair<CallState, CallTerminationReason> = when (value?.lowercase()) {
        "expired" -> CallState.Expired to CallTerminationReason.Expired
        "missed" -> CallState.Missed to CallTerminationReason.Missed
        "rejected" -> CallState.Rejected to CallTerminationReason.Rejected
        "cancelled" -> CallState.Cancelled to CallTerminationReason.Cancelled
        "busy" -> CallState.Ended to CallTerminationReason.Busy
        "failed" -> CallState.Failed to CallTerminationReason.Failed
        else -> CallState.Ended to CallTerminationReason.Remote
    }

    private fun safeCallError(error: Throwable): String = when {
        error.message?.contains("call_peer_unavailable", ignoreCase = true) == true -> "call_peer_unavailable"
        error.message?.contains("call_active_exists", ignoreCase = true) == true -> "call_active_exists"
        else -> "call_start_failed"
    }

    private suspend fun terminalFromRemote(
        callId: CallId, state: CallState, reason: CallTerminationReason, authority: CallEventAuthority? = null,
    ) {
        if (authority?.check() == false) return
        invalidateProvisional(callId, authority)
        val plan = operation.withLock {
            if (authority?.stillCurrent() == false) return
            val current = mutableState.value
            val owner = currentOwner ?: return
            if (current.callId != callId || current.state !in ActiveStates) return
            transitionGeneration += 1
            cancelUnreachedCallTimeout()
            mutableState.value = current.copy(state = CallState.Ending)
            TerminalPlan(owner, current, callId, transitionGeneration)
        }
        val mediaCleanup = leaveMedia(plan.owner, cleanupIdleOwner = true)
        endPlatform(plan.owner, reason, mediaCleanup)
        operation.withLock {
            if (currentOwner != plan.owner || transitionGeneration != plan.generation || mutableState.value.callId != plan.callId) return@withLock
            durationJob?.cancel()
            durationJob = null
            voiceGeneration = null
            mutableState.value = plan.snapshot.copy(
                state = state,
                terminationReason = reason,
                media = CallMediaState(),
                networkUsage = usage.finish(nowEpochMillis()),
            )
        }
    }

    private suspend fun invalidateProvisional(callId: CallId, authority: CallEventAuthority?) {
        val provisional = operation.withLock {
            if (authority?.stillCurrent() == false) return
            pendingCold?.takeIf { it.offer.callId == callId }?.also {
                pendingCold = null
                transitionGeneration += 1
            }
        }
        provisional?.let { endPlatform(it.owner, CallTerminationReason.Remote, CallCleanupResult.Succeeded) }
    }

    private suspend fun ownerCurrent(owner: CallOwner): Boolean {
        val authority = operation.withLock {
            if (currentOwner != owner || pendingCold?.owner == owner) return false
            ownerAuthority
        }
        return authority?.check() != false && operation.withLock {
            currentOwner == owner && authority === ownerAuthority && authority?.stillCurrent() != false
        }
    }

    private fun updateMedia(
        muted: Boolean = mutableState.value.media.muted,
        route: CallAudioRoute = mutableState.value.media.route,
        availableRoutes: Set<CallAudioRoute> = mutableState.value.media.availableRoutes,
    ) {
        mutableState.value = mutableState.value.copy(media = CallMediaState(muted, route, availableRoutes))
    }

    private suspend fun endPlatform(
        owner: CallOwner,
        reason: CallTerminationReason,
        mediaCleanup: CallCleanupResult,
    ): CallCleanupResult {
        val cleanup = runCatching {
            platform.end(owner, reason, mediaCleanup)
        }.getOrDefault(CallCleanupResult.Unknown)
        operation.withLock {
            if (cleanup == CallCleanupResult.Unknown || mediaCleanup == CallCleanupResult.Unknown) {
                if (platformCleanupOwner == null || platformCleanupOwner == owner) {
                    platformCleanupOwner = owner
                    schedulePlatformCleanupRetry(owner, reason, mediaCleanup)
                }
            } else if (platformCleanupOwner == owner) {
                platformCleanupOwner = null
                platformCleanupJob?.cancel()
                platformCleanupJob = null
            }
        }
        return cleanup
    }

    private fun schedulePlatformCleanupRetry(
        owner: CallOwner,
        reason: CallTerminationReason,
        mediaCleanup: CallCleanupResult,
    ) {
        if (platformCleanupJob?.isActive == true && platformCleanupOwner == owner) return
        platformCleanupJob?.cancel()
        platformCleanupJob = scope.launch {
            repeat(PlatformCleanupRetryAttempts) {
                delay(PlatformCleanupRetryDelayMillis)
                if (operation.withLock { platformCleanupOwner != owner }) return@launch
                val retriedMediaCleanup = if (mediaCleanup == CallCleanupResult.Unknown) {
                    leaveMedia(owner, cleanupIdleOwner = true)
                } else {
                    mediaCleanup
                }
                val cleanup = runCatching {
                    withTimeoutOrNull(PlatformCleanupRetryTimeoutMillis) {
                        platform.end(owner, reason, retriedMediaCleanup)
                    } ?: CallCleanupResult.Unknown
                }.getOrDefault(CallCleanupResult.Unknown)
                if (cleanup == CallCleanupResult.Succeeded && retriedMediaCleanup == CallCleanupResult.Succeeded) {
                    operation.withLock {
                        if (platformCleanupOwner == owner) {
                            platformCleanupOwner = null
                            platformCleanupJob = null
                        }
                    }
                    return@launch
                }
            }
        }
    }

    private companion object {
        val ActiveStates = setOf(
            CallState.Preparing,
            CallState.Connecting,
            CallState.Ringing,
            CallState.Answering,
            CallState.Active,
            CallState.Reconnecting,
            CallState.Ending,
        )
        private const val UnreachedCallTimeoutMillis = 20_000L
        private const val PlatformCleanupRetryAttempts = 12
        private const val PlatformCleanupRetryDelayMillis = 250L
        private const val PlatformCleanupRetryTimeoutMillis = 750L
    }
}
