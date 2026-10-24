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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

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

interface CallSignaling {
    val events: Flow<CallSignalingEvent> get() = emptyFlow()
    suspend fun connect() = Unit
    suspend fun disconnect() = Unit
    suspend fun startOutgoing(request: OutgoingCallRequest): StartedCall
    suspend fun receiveIncoming(callId: CallId) = Unit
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
    private var currentOwner: CallOwner? = null
    private var mediaOwner: CallOwner? = null
    private var voiceGeneration: Long? = null
    private var failedCleanupJob: Job? = null
    private var failedCleanupOwner: CallOwner? = null
    private var platformCleanupOwner: CallOwner? = null
    private var platformCleanupJob: Job? = null
    private var unreachedCallTimeoutJob: Job? = null
    private var receiptInFlight: CallId? = null
    private var confirmedPresentation: CallId? = null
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
            signaling.events.collect { event ->
                when (event) {
                    CallSignalingEvent.Interrupted -> signalingInterrupted()
                    CallSignalingEvent.Recovered -> signalingRecovered()
                    is CallSignalingEvent.RemoteEnded -> terminalFromRemote(
                        event.callId,
                        CallState.Ended,
                        CallTerminationReason.Remote,
                    )
                    is CallSignalingEvent.Cancelled -> terminalFromRemote(event.callId, CallState.Cancelled, CallTerminationReason.Cancelled)
                    is CallSignalingEvent.Rejected -> terminalFromRemote(event.callId, CallState.Rejected, CallTerminationReason.Rejected)
                    is CallSignalingEvent.Expired -> terminalFromRemote(event.callId, CallState.Expired, CallTerminationReason.Expired)
                    is CallSignalingEvent.DeliveryUpdated -> mergeDelivery(event.status)
                    is CallSignalingEvent.IncomingOffered -> onIncomingOffered(event)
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
        // A terminal push is sent to every device on the callee account. The device
        // that answered must keep its connected call while sibling devices clear ringing.
        val current = mutableState.value
        if (current.callId != callId || current.direction != CallDirection.Incoming ||
            current.state != CallState.Ringing) return
        val terminal = when (reason) {
            CallTerminationReason.Cancelled -> CallState.Cancelled
            CallTerminationReason.Expired, CallTerminationReason.Missed -> CallState.Expired
            else -> CallState.Ended
        }
        terminalFromRemote(callId, terminal, reason)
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
            if (mutableState.value.state in ActiveStates) return StartCallResult.ActiveCallExists
            transitionGeneration += 1
            currentOwner = owner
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
                startResult.await().also { startedCallId = it.callId }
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
                withContext(NonCancellable) { runCatching { signaling.end(started.callId, CallTerminationReason.Cancelled) } }
                return StartCallResult.Failed("call_start_cancelled")
            }

            if (!owns(owner, attempt, started.callId)) {
                withContext(NonCancellable) {
                    runCatching { signaling.end(started.callId, CallTerminationReason.Cancelled) }
                }
                return StartCallResult.Failed("call_start_cancelled")
            }
            platform.start(owner, started.callId, started.participant, CallDirection.Outgoing)
            if (!owns(owner, attempt, started.callId)) {
                withContext(NonCancellable) { cleanupDetachedStart(owner, started.callId, CallTerminationReason.Cancelled) }
                return StartCallResult.Failed("call_start_cancelled")
            }
            if (!joinMedia(owner, attempt, started.callId, started.callId.value)) {
                error("call_media_owner_unavailable")
            }
            operation.withLock {
                if (currentOwner == owner && attempt == transitionGeneration && mutableState.value.callId == started.callId) {
                    voiceGeneration = voice.snapshot.value.generation
                }
            }
            if (!owns(owner, attempt, started.callId)) {
                withContext(NonCancellable) { cleanupDetachedStart(owner, started.callId, CallTerminationReason.Cancelled) }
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
                callId?.let { runCatching { signaling.end(it, CallTerminationReason.Cancelled) } }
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
                callId?.let { runCatching { signaling.end(it, CallTerminationReason.Failed) } }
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

    private suspend fun joinMedia(owner: CallOwner, generation: Long, callId: CallId, roomId: String): Boolean = mediaOperation.withLock {
        if (mediaOwner != null && mediaOwner != owner) return@withLock false
        if (!owns(owner, generation, callId)) return@withLock false
        mediaOwner = owner // A thrown/cancelled join is an unresolved obligation for this owner.
        voice.join(roomId)
        owns(owner, generation, callId)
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
                if (mediaOwner == owner) mediaOwner = null
                CallCleanupResult.Succeeded
            } catch (_: Throwable) {
                CallCleanupResult.Unknown
            }
        }
    }

    private suspend fun interruptMedia(owner: CallOwner, recovered: Boolean): Boolean = mediaOperation.withLock {
        if (mediaOwner != owner || operation.withLock { currentOwner != owner }) return@withLock false
        if (recovered) voice.signalingRecovered() else voice.signalingInterrupted()
        mediaOwner == owner && operation.withLock { currentOwner == owner }
    }

    private suspend fun cleanupDetachedStart(owner: CallOwner, callId: CallId, reason: CallTerminationReason) {
        val mediaCleanup = leaveMedia(owner)
        runCatching { signaling.end(callId, reason) }
        endPlatform(owner, reason, mediaCleanup)
    }

    private data class IncomingPlan(
        val owner: CallOwner,
        val snapshot: CallSessionSnapshot,
        val callId: CallId,
        val participant: CallParticipant,
        val generation: Long,
    )

    private data class TerminalPlan(
        val owner: CallOwner,
        val snapshot: CallSessionSnapshot,
        val callId: CallId?,
        val generation: Long,
    )

    private data class FailurePlan(
        val owner: CallOwner,
        val callId: CallId?,
        val generation: Long,
        val voiceGeneration: Long,
        val snapshot: CallSessionSnapshot,
    )

    suspend fun acceptIncoming(): StartCallResult {
        val owner = operation.withLock { currentOwner }
            ?: return StartCallResult.Failed("call_offer_unavailable")
        return acceptIncoming(owner)
    }

    suspend fun acceptIncoming(owner: CallOwner): StartCallResult {
        val plan = operation.withLock {
            val current = mutableState.value
            val callId = current.callId
            val participant = current.participant
            if (currentOwner != owner || current.direction != CallDirection.Incoming || current.state != CallState.Ringing ||
                callId == null || participant == null) return StartCallResult.Failed("call_offer_unavailable")
            mutableState.value = current.copy(state = CallState.Answering)
            logger("call state=answering")
            IncomingPlan(owner, current, callId, participant, transitionGeneration)
        }
        return try {
            signaling.answer(plan.callId)
            if (!owns(plan.owner, plan.generation, plan.callId)) {
                withContext(NonCancellable) { cleanupDetachedStart(plan.owner, plan.callId, CallTerminationReason.Cancelled) }
                return StartCallResult.Failed("call_accept_cancelled")
            }
            platform.start(plan.owner, plan.callId, plan.participant, CallDirection.Incoming)
            val connecting = operation.withLock {
                if (currentOwner != plan.owner || plan.generation != transitionGeneration || mutableState.value.callId != plan.callId ||
                    mutableState.value.state != CallState.Answering) false
                else {
                    mutableState.value = mutableState.value.copy(state = CallState.Connecting)
                    true
                }
            }
            if (!connecting) {
                withContext(NonCancellable) { cleanupDetachedStart(plan.owner, plan.callId, CallTerminationReason.Cancelled) }
                return StartCallResult.Failed("call_accept_cancelled")
            }
            if (!joinMedia(plan.owner, plan.generation, plan.callId, plan.callId.value)) {
                withContext(NonCancellable) { cleanupDetachedStart(plan.owner, plan.callId, CallTerminationReason.Cancelled) }
                return StartCallResult.Failed("call_accept_cancelled")
            }
            operation.withLock {
                if (currentOwner == plan.owner && plan.generation == transitionGeneration && mutableState.value.callId == plan.callId) {
                    voiceGeneration = voice.snapshot.value.generation
                }
            }
            StartCallResult.Started(plan.callId)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching { signaling.end(plan.callId, CallTerminationReason.Cancelled) }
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
            runCatching { signaling.end(plan.callId, CallTerminationReason.Failed) }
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
        val plan = operation.withLock {
            val current = mutableState.value
            val callId = current.callId ?: return
            if (currentOwner != owner || current.direction != CallDirection.Incoming || current.state != CallState.Ringing) return
            transitionGeneration += 1
            mutableState.value = current.copy(state = CallState.Ending)
            TerminalPlan(owner, current, callId, transitionGeneration)
        }
        runCatching { signaling.reject(plan.callId!!) }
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

    suspend fun setMuted(muted: Boolean) {
        val plan = operation.withLock {
            val current = mutableState.value
            val owner = currentOwner
            if (owner == null || current.state !in ActiveStates || current.callId == null) return
            Triple(owner, current.callId, transitionGeneration)
        }
        mediaOperation.withLock {
            if (mediaOwner != plan.first) return@withLock
            voice.setMuted(muted)
        }
        operation.withLock {
            if (currentOwner == plan.first && mutableState.value.callId == plan.second && transitionGeneration == plan.third) {
                updateMedia(muted = muted)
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

    suspend fun signalingInterrupted() {
        val plan = operation.withLock {
            val current = mutableState.value
            val owner = currentOwner
            if (owner == null || current.state !in ActiveStates || current.callId == null) return
            mutableState.value = current.copy(state = CallState.Reconnecting)
            owner to transitionGeneration
        }
        interruptMedia(plan.first, recovered = false)
    }

    suspend fun signalingRecovered() {
        val plan = operation.withLock {
            val current = mutableState.value
            val owner = currentOwner
            if (owner == null || current.state != CallState.Reconnecting || current.callId == null) return
            Triple(owner, current.callId, transitionGeneration)
        }
        if (!interruptMedia(plan.first, recovered = true)) return
        if (!owns(plan.first, plan.third, plan.second)) return
        runCatching { signaling.deliveryStatus(plan.second) }.getOrNull()?.let { mergeDelivery(it) }
    }

    suspend fun end(reason: CallTerminationReason = CallTerminationReason.Local) {
        val owner = operation.withLock { currentOwner } ?: return
        end(owner, reason)
    }

    suspend fun end(owner: CallOwner, reason: CallTerminationReason = CallTerminationReason.Local) {
        val plan = operation.withLock {
            val current = mutableState.value
            if (currentOwner != owner || current.state !in ActiveStates) return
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
            val failed = FailurePlan(owner, current.callId, transitionGeneration, voice.generation, mutableState.value)
            val cleanup = scope.launch(start = CoroutineStart.LAZY) { releaseFailedCall(failed) }
            failedCleanupJob = cleanup
            failedCleanupOwner = owner
            cleanup.start()
        }
    }

    private suspend fun releaseFailedCall(failed: FailurePlan) {
        try {
            if (!matchesFailure(failed)) return
            val mediaCleanup = leaveMedia(failed.owner)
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
        currentOwner == failed.owner && transitionGeneration == failed.generation && voiceGeneration == failed.voiceGeneration &&
            mutableState.value.callId == failed.callId && mutableState.value.state == CallState.Failed

    private suspend fun onIncomingOffered(event: CallSignalingEvent.IncomingOffered) {
        val offeredOwner = ownerFactory()
        val plan = operation.withLock {
            val current = mutableState.value
            if (current.callId == event.callId) {
                logger("duplicate incoming call ignored")
                return
            }
            if (current.state in ActiveStates || platformCleanupOwner != null) return@withLock null
            transitionGeneration += 1
            currentOwner = offeredOwner
            mutableState.value = CallSessionSnapshot(
                callId = event.callId,
                applicationContext = event.applicationContext,
                participant = event.caller,
                direction = CallDirection.Incoming,
                state = CallState.Ringing,
            )
            voiceGeneration = Long.MIN_VALUE
            receiptInFlight = null
            confirmedPresentation = null
            usage.reset()
            Triple(offeredOwner, event.callId, transitionGeneration)
        }
        if (plan == null) {
            runCatching { signaling.end(event.callId, CallTerminationReason.Busy) }
            return
        }
        try {
            platform.presentIncoming(plan.first, event.callId, event.caller)
            var presented = false
            operation.withLock {
                if (currentOwner == plan.first && transitionGeneration == plan.third && mutableState.value.callId == plan.second &&
                    mutableState.value.state in setOf(CallState.Ringing, CallState.Answering, CallState.Connecting)) {
                    presentedIncomingCallId.value = event.callId
                    presented = true
                }
            }
            if (presented && platform.confirmsIncomingPresentation) {
                confirmIncomingPresented(event.callId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val mediaCleanup = leaveMedia(plan.first)
            endPlatform(plan.first, CallTerminationReason.Failed, mediaCleanup)
            operation.withLock {
                if (currentOwner == plan.first && transitionGeneration == plan.third && mutableState.value.callId == plan.second) {
                    mutableState.value = mutableState.value.copy(
                        state = CallState.Failed,
                        terminationReason = CallTerminationReason.Failed,
                        media = CallMediaState(),
                        networkUsage = usage.finish(nowEpochMillis()),
                        error = "call_presentation_failed",
                    )
                }
            }
        }
    }

    suspend fun confirmIncomingPresented(callId: CallId) {
        val plan = operation.withLock {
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
        val (owner, current, cleanup) = operation.withLock {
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
    }

    suspend fun dismissTerminal(): Unit = operation.withLock {
        if (mutableState.value.state in ActiveStates) return
        transitionGeneration += 1
        cancelUnreachedCallTimeout()
        currentOwner = null
        mutableState.value = CallSessionSnapshot()
    }

    private suspend fun mergeDelivery(status: CallDeliveryStatus) {
        val cleanupPlan = operation.withLock {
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

    private suspend fun terminalFromRemote(callId: CallId, state: CallState, reason: CallTerminationReason) {
        val plan = operation.withLock {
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
