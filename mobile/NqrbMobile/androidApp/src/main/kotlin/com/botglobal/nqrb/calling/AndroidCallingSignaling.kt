package com.botglobal.nqrb.calling

import android.util.Log
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallParticipant
import com.botglobal.mobile.platform.calling.CallSignaling
import com.botglobal.mobile.platform.calling.CallSignalingEvent
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.calling.CallDeliveryState
import com.botglobal.mobile.platform.calling.CallDeliveryStatus
import com.botglobal.mobile.platform.calling.OutgoingCallRequest
import com.botglobal.mobile.platform.calling.StartedCall
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.calling.CallEventAuthority
import com.botglobal.mobile.platform.calling.ScopedCallEvent
import com.botglobal.mobile.platform.calling.IncomingActionNotDispatched
import com.botglobal.mobile.platform.calling.IncomingCallActionDispatchGuard
import com.botglobal.mobile.platform.calling.InitialCallMediaDispatchGuard
import com.botglobal.mobile.platform.identity.SessionVault
import com.botglobal.mobile.platform.voice.IceServer
import com.botglobal.mobile.platform.voice.VoiceIceConfiguration
import com.botglobal.mobile.platform.voice.VoiceJoinResult
import com.botglobal.mobile.platform.voice.VoiceSignal
import com.botglobal.mobile.platform.voice.VoiceSignalingTransport
import com.botglobal.mobile.platform.identity.MobileSession
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.Collections
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.schedulers.Schedulers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class AndroidCallingSignaling internal constructor(
    apiBaseUrl: String,
    private val sessionVault: SessionVault,
    private val restoreSession: suspend () -> Boolean,
    private val scope: CoroutineScope,
    private val hubFactory: (String, String) -> AndroidCallingSignalingHub,
    private val now: () -> Long,
    private val logger: (String) -> Unit,
    private val retentionScheduler: Scheduler = Schedulers.computation(),
) : CallSignaling, VoiceSignalingTransport {
    constructor(apiBaseUrl: String, sessionVault: SessionVault,
        restoreSession: suspend () -> Boolean = { sessionVault.restore() != null },
    ) : this(apiBaseUrl, sessionVault, restoreSession, CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ::androidCallingSignalingHub, System::currentTimeMillis, { Log.i(LogTag, it) })

    private val connectionMutex = Mutex()
    private val connecting = Mutex()
    private val mutableSignals = MutableSharedFlow<VoiceSignal>(extraBufferCapacity = 64)
    private val mutableEvents = MutableSharedFlow<ScopedCallEvent>(extraBufferCapacity = 8)
    override val scopedEvents = mutableEvents.asSharedFlow()
    override val events = scopedEvents.map { it.event }
    override val signals = mutableSignals.asSharedFlow()
    // A single consumer preserves episode order even when a session suspends on media IO.
    private val eventQueue = Channel<QueuedEvent>(Channel.UNLIMITED)
    // SDK callbacks use this short non-suspending gate. They never launch per event.
    private val ingress = Any()
    @Volatile override var eventWatermark = 0L
        private set
    private val bindingReady = MutableStateFlow<ConnectionBinding?>(null)
    private val hubUrl = "${apiBaseUrl.trimEnd('/')}/hubs/calling"
    @Volatile private var disconnectRequested = false
    private var reconnectJob: Job? = null
    private var connectionGeneration = 0L
    @Volatile private var activeBinding: ConnectionBinding? = null
    @Volatile private var lifecycleEpoch = 0L
    @Volatile private var principalKey: String? = null
    @Volatile private var recoveryEpisode = 0L
    @Volatile private var lossActive = false
    @Volatile private var terminalIds: Set<String> = emptySet()
    @Volatile private var dismissedIds: Set<String> = emptySet()
    private class IncomingLookup(val binding: ConnectionBinding, val id: String) { @Volatile var discarded = false }
    private val incomingLookups = LinkedHashSet<IncomingLookup>()
    // Pending envelopes retain terminal proof even after ordinary tombstones age out.
    // Overflow quietly invalidates the oldest unadopted admission, never resurrects it.
    private val pendingOffers = LinkedHashMap<EventAuthority, String>()
    private var startSerial = 0L
    private var pendingStarts = 0
    private class StartedBinding(val origin: ConnectionBinding, val serial: Long, var joined: Boolean = false)
    private val startBindings = Collections.synchronizedMap(mutableMapOf<String, StartedBinding>())
    private val incomingBindings = Collections.synchronizedMap(LinkedHashMap<String, ConnectionBinding>())
    private val joinedIncoming = Collections.synchronizedSet(mutableSetOf<String>())
    private val incomingActions = Collections.synchronizedMap(mutableMapOf<String, IncomingActionScope>())
    private val endedStarts = LinkedHashSet<String>()
    private class QueuedEvent(val scoped: ScopedCallEvent, val binding: ConnectionBinding, val callId: String? = null, val terminal: Boolean = false)
    init { scope.launch {
        for (queued in eventQueue) {
            connectionMutex.withLock {
                if (queued.binding.epoch == lifecycleEpoch && queued.binding.principalKey == principalKey) {
                    queued.callId?.let { id ->
                        if (queued.terminal) { startBindings.remove(id); incomingBindings.remove(id); joinedIncoming.remove(id); rememberEnded(id) }
                        else if (queued.scoped.event is CallSignalingEvent.IncomingOffered) rememberIncoming(queued.binding, id)
                    }
                }
            }
            mutableEvents.emit(queued.scoped)
        }
    } }

    override suspend fun connect() {
        connectionMutex.withLock { disconnectRequested = false }
        ensureConnected()
    }

    override suspend fun disconnect() {
        connectionMutex.withLock {
            disconnectRequested = true
            synchronized(ingress) {
                // Startup disconnect with no authority must not invalidate a cold ticket.
                if (principalKey != null || activeBinding != null) lifecycleEpoch += 1
                principalKey = null
                dismissedIds = emptySet()
                incomingLookups.forEach { it.discarded = true }
                pendingOffers.keys.forEach { it.discard() }
                pendingOffers.clear()
                lossActive = false
                recoveryEpisode += 1
                bindingReady.value = null
            }
            startSerial += 1
            reconnectJob?.cancel()
            connectionGeneration += 1
            activeBinding.also { activeBinding = null; it?.let(::retire) }
        }
    }

    override suspend fun startOutgoing(request: OutgoingCallRequest): StartedCall {
        val binding = ensureConnected()
        val serial = connectionMutex.withLock {
            requireCurrent(binding)
            check(startBindings.size < 16 && pendingStarts < 4) { "Calling start capacity unavailable." }
            binding.leases += 1
            pendingStarts += 1
            ++startSerial
        }
        val knownId = AtomicReference<String?>(null)
        val subscribed = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        fun finish(cleanup: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            scope.launch {
                try { if (cleanup) knownId.get()?.let { compensate(binding, it) } }
                finally { release(binding) }
            }
        }
        try {
            val started = withTimeout(OperationTimeoutSeconds * 1_000) {
                suspendCancellableCoroutine { continuation ->
                    // Disposing Rx is not server cancellation. Keep this exact transport
                    // for bounded late-result cleanup; a missing result remains UNKNOWN.
                    binding.hub.request(StartedCallDto::class.java, "StartOutgoingCall", StartCallDto(request.callee.membershipId))
                    .timeout(StartRetentionSeconds, TimeUnit.SECONDS, retentionScheduler)
                    .subscribe({ result -> scope.launch {
                        val id = canonicalCallId(result.callId)
                        knownId.set(id)
                        try {
                            val adopted = connectionMutex.withLock {
                                val current = sessionVault.restore()
                                val valid = id != null && continuation.isActive && serial == startSerial &&
                                    isBindingCurrent(binding, current) && !binding.retired
                                if (valid) startBindings[id] = StartedBinding(binding, serial)
                                valid
                            }
                            if (adopted) {
                                continuation.resume(StartedCall(CallId(id!!), CallParticipant(result.calleeMembershipId,
                                    result.calleeDisplayName), result.delivery?.toDomain()), onCancellation = { _, _, _ ->
                                    finish(cleanup = true)
                                })
                            } else {
                                finish(cleanup = true)
                                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Calling start superseded."))
                            }
                        } catch (_: Exception) {
                            finish(cleanup = true)
                            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Calling start outcome unknown."))
                        }
                    } }, { _ ->
                        finish(cleanup = false)
                        if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Calling start outcome unknown."))
                    })
                    subscribed.set(true)
                }
            }
            finish(cleanup = false)
            return started
        } catch (error: Throwable) {
            // The withTimeout boundary also has prompt cancellation semantics. Keep
            // the known ID outside it so that this boundary cannot discard cleanup.
            if (knownId.get() != null) finish(cleanup = true)
            else if (!subscribed.get()) finish(cleanup = false)
            throw error
        }
    }

    override suspend fun receiveIncoming(callId: CallId) {
        val offer = try { validateIncoming(callId) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: IllegalStateException) { return }
        if (!isCurrent(offer)) return
        synchronized(ingress) {
            val binding = offer.stamp as ConnectionBinding
            if (originCurrent(binding) && !terminal(offer.callId.value)) enqueueLocked(binding, offer.event(), offer.callId.value,
                validated = offer)
        }
    }

    internal suspend fun validateIncoming(callId: CallId): AndroidCallingSignalingIncomingOffer {
        try {
            val requested = canonicalCallId(callId.value) ?: error("invalid")
            currentCoroutineContext()[IncomingPresentationProof]?.takeIf { it.adapter === this && it.offer.callId.value == requested }?.let {
                // Ticket issue may run several times in the same native presentation.
                // Reuse only that structured, already validated proof on its exact hub.
                check(isCurrent(it.offer))
                return it.offer
            }
            return validateOnBinding(ensureConnected(), requested)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { throw IllegalStateException("Incoming call unavailable.") }
    }

    private suspend fun validateOnBinding(binding: ConnectionBinding, requested: String): AndroidCallingSignalingIncomingOffer {
        val lookup = IncomingLookup(binding, requested)
        synchronized(ingress) {
            check(originCurrent(binding) && !offerSuppressed(requested))
            incomingLookups.add(lookup)
            if (incomingLookups.size > 64) incomingLookups.first().let { it.discarded = true; incomingLookups.remove(it) }
        }
        try {
        val value = binding.hub.request(IncomingCallDto::class.java, "GetIncomingCall", CallIdDto(requested))
            .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
        val expiry = kotlin.time.Instant.parse(value.expiresAtUtc).toEpochMilliseconds()
        val session = sessionVault.restore()
        val caller = canonicalCallId(value.callerMembershipId)
        check(canonicalCallId(value.callId) == requested && value.applicationContext == "nqrb" &&
            session?.identity?.applicationKey == "nqrb" && caller != null &&
            caller != "00000000-0000-0000-0000-000000000000" && expiry > now() && !offerSuppressed(requested) && !lookup.discarded)
        check(isBindingCurrent(binding, session))
        return AndroidCallingSignalingIncomingOffer(CallId(requested), value.applicationContext,
            CallParticipant(caller, value.callerDisplayName), expiry, binding.principalKey, this, binding)
        } finally { synchronized(ingress) { incomingLookups.remove(lookup) } }
    }

    internal suspend fun isCurrent(offer: AndroidCallingSignalingIncomingOffer): Boolean {
        val session = sessionVault.restore()
        return connectionMutex.withLock {
            offer.adapter === this && offer.stamp === activeBinding && offer.expiresAtEpochMillis > now() && !offerSuppressed(offer.callId.value) &&
                activeBinding?.let { isBindingCurrent(it, session) && it.principalKey == offer.principalKey } == true
        }
    }

    internal suspend fun publishValidatedIncoming(offer: AndroidCallingSignalingIncomingOffer, session: CallSessionController): Boolean {
        if (!isCurrent(offer)) return false
        connectionMutex.withLock { rememberIncoming(offer.stamp as ConnectionBinding, offer.callId.value) }
        val authority = EventAuthority(offer.stamp as ConnectionBinding, offer.event(), recoveryEpisode, offer, allowReplacement = false)
        return session.restoreIncomingIfIdle(offer.event(), authority) { isCurrent(offer) }
    }

    override suspend fun confirmIncomingReceipt(callId: CallId) =
        invokeForCall(callId.value, "ConfirmIncomingReceipt", CallIdDto(callId.value))

    override suspend fun deliveryStatus(callId: CallId): CallDeliveryStatus? {
        val binding = ensureConnected()
        return binding.hub.request(CallDeliveryStatusDto::class.java, "GetCallDeliveryStatus", CallIdDto(callId.value))
                .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS)
                .callingAwait().also { requireCurrent(binding) }.toDomain().also { status ->
                    if (status.terminal) connectionMutex.withLock {
                        startBindings.remove(status.callId.value)
                        incomingBindings.remove(status.callId.value)
                        joinedIncoming.remove(status.callId.value)
                        rememberEnded(status.callId.value)
                    }
                }
    }

    override suspend fun answer(callId: CallId) = invokeForCall(callId.value, "AnswerIncomingCall", CallIdDto(callId.value))
    override suspend fun reject(callId: CallId) = invokeForCall(callId.value, "RejectIncomingCall", CallIdDto(callId.value))

    override suspend fun end(callId: CallId, reason: CallTerminationReason) {
        val pinned = currentCoroutineContext()[IncomingActionScope]?.takeIf { it.adapter === this && it.offer.callId == callId }
            ?: connectionMutex.withLock { incomingActions[callId.value] }
        pinned?.let {
            if (it.dispatched.get()) compensateIncoming(it)
            return
        }
        currentCoroutineContext()[InitialMediaContext]?.authority?.takeIf { it.adapter === this && it.id == callId.value }?.let {
            it.endOriginal(reason)
            return
        }
        val old = connectionMutex.withLock {
            if (callId.value in endedStarts) return
            val started = startBindings.remove(callId.value)
            val incoming = incomingBindings.remove(callId.value)
            val incomingWasJoined = joinedIncoming.remove(callId.value)
            val origin = started?.origin ?: incoming
                ?: throw IllegalStateException("Calling end outcome unknown.")
            rememberEnded(callId.value)
            if (started != null) {
                // Once media has adopted this call, normal same-principal recovery
                // owns it. Unadopted starts always clean up on their exact origin.
                activeBinding?.takeIf {
                    started.joined && started.serial == startSerial && !disconnectRequested &&
                        started.origin.epoch == lifecycleEpoch && it.principalKey == started.origin.principalKey
                } ?: started.origin
            } else activeBinding?.takeIf {
                incomingWasJoined && !disconnectRequested && origin.epoch == lifecycleEpoch && it.principalKey == origin.principalKey
            } ?: origin
        }
        old.hub.command("EndCall", EndCallDto(callId.value, reason.name.lowercase()))
            .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
    }

    override suspend fun iceConfiguration(roomId: String): VoiceIceConfiguration {
        val binding = initialMediaBinding(roomId)
        return binding.hub.request(IceConfigurationDto::class.java, "GetCallIceConfiguration", roomId)
                .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS)
                .callingAwait().also { requireCurrent(binding) }.let { configuration ->
            VoiceIceConfiguration(
                configuration.servers.map { IceServer(it.urls, it.username, it.credential) },
                configuration.expiresAtUtc,
            )
        }
    }

    override suspend fun join(roomId: String, generation: Long): VoiceJoinResult {
        val binding = initialMediaBinding(roomId)
        return binding.hub.request(JoinCallResultDto::class.java, "JoinCall", JoinCallDto(roomId, generation))
                .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS)
                .callingAwait().also { requireCurrent(binding) }.let {
            connectionMutex.withLock {
                startBindings[roomId]?.takeIf { it.origin.principalKey == binding.principalKey && it.origin.epoch == lifecycleEpoch }
                    ?.joined = true
                incomingBindings[roomId]?.takeIf { it.principalKey == binding.principalKey && it.epoch == lifecycleEpoch }
                    ?.let { joinedIncoming.add(roomId) }
            }
            VoiceJoinResult(
                it.callId, it.generation, it.participantId, it.isInitiator, it.peerPresent,
                it.connectionId, it.peerParticipantId, it.peerConnectionId,
            )
        }
    }

    override suspend fun leave(roomId: String, generation: Long) = Unit
    override suspend fun offer(roomId: String, generation: Long, sessionDescription: String) =
        invoke("CallOffer", DescriptionDto(roomId, generation, sessionDescription))
    override suspend fun answer(roomId: String, generation: Long, sessionDescription: String) =
        invoke("CallAnswer", DescriptionDto(roomId, generation, sessionDescription))
    override suspend fun iceCandidate(roomId: String, generation: Long, candidate: String, sdpMid: String?, sdpMLineIndex: Int) =
        invoke("CallIceCandidate", IceCandidateDto(roomId, generation, candidate, sdpMid, sdpMLineIndex))
    override suspend fun muted(roomId: String, generation: Long, muted: Boolean) =
        invoke("CallMuteState", MuteDto(roomId, generation, muted))

    private suspend fun ensureConnected(expectedEpoch: Long? = null, expectedPrincipal: String? = null): ConnectionBinding {
        val epoch = connectionMutex.withLock {
            check(!disconnectRequested && (expectedEpoch == null || expectedEpoch == lifecycleEpoch)) { "Calling disconnected." }
            lifecycleEpoch
        }
        if (!restoreSession()) throw IllegalStateException("Mobile session is unavailable.")
        val session = sessionVault.restore() ?: throw IllegalStateException("Mobile session is unavailable.")
        val key = session.connectionCredentialKey()
        val principal = session.androidCallingSignalingPrincipalKey()
        check(expectedPrincipal == null || expectedPrincipal == principal) { "Calling session changed." }
        return connecting.withLock {
            val fresh = sessionVault.restore()
            val binding = connectionMutex.withLock {
                check(epoch == lifecycleEpoch && !disconnectRequested && fresh?.connectionCredentialKey() == key) {
                    "Calling session changed."
                }
                activeBinding?.takeIf { it.epoch == lifecycleEpoch && it.credentialKey == key && it.hub.connected && !it.retired && !it.lost }?.let { return@withLock it }
                val stale = activeBinding
                synchronized(ingress) {
                    check(epoch == lifecycleEpoch && !disconnectRequested) { "Calling session changed." }
                    if (principalKey != null && principalKey != principal) {
                        lifecycleEpoch += 1
                        recoveryEpisode += 1
                        lossActive = false
                        terminalIds = emptySet()
                        dismissedIds = emptySet()
                        incomingLookups.forEach { it.discarded = true }
                        startSerial += 1
                    }
                    if (stale != null && stale.principalKey == principal) interruptedLocked(stale)
                    principalKey = principal
                    activeBinding = null
                    bindingReady.value = null
                    stale?.let(::retire)
                }
                ConnectionBinding(key, principal, lifecycleEpoch, ++connectionGeneration, hubFactory(hubUrl, session.accessToken)).also {
                    register(it)
                    synchronized(ingress) {
                        if (it.epoch != lifecycleEpoch || principalKey != principal || disconnectRequested) {
                            retire(it)
                            error("Calling session changed.")
                        }
                        activeBinding = it
                    }
                }
            }
            if (binding.hub.connected) return@withLock binding
            try {
                binding.hub.start().timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
                val afterStart = sessionVault.restore()
                connectionMutex.withLock {
                    check(isBindingCurrent(binding, afterStart)) { "Calling session changed." }
                    synchronized(ingress) {
                        check(isBindingCurrent(binding, afterStart)) { "Calling session changed." }
                        bindingReady.value = binding
                        if (lossActive) {
                            lossActive = false
                            enqueueLocked(binding, CallSignalingEvent.Recovered)
                        }
                    }
                }
                logger("calling realtime connected")
                binding
            } catch (error: Throwable) {
                withContext(NonCancellable) { connectionMutex.withLock {
                    synchronized(ingress) {
                        if (activeBinding === binding) { activeBinding = null; bindingReady.value = null }
                        retire(binding)
                    }
                } }
                throw error
            }
        }
    }

    private suspend fun invoke(method: String, argument: Any) {
        val binding = ensureConnected()
        binding.hub.command(method, argument).timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
        requireCurrent(binding)
    }

    private suspend fun invokeForCall(id: String, method: String, argument: Any) {
        val actionScope = currentCoroutineContext()[IncomingActionScope]
        if (actionScope != null && method in setOf("AnswerIncomingCall", "RejectIncomingCall")) {
            invokeIncomingAction(actionScope, id, method, argument)
            return
        }
        val origin = connectionMutex.withLock {
            incomingBindings[id] ?: startBindings[id]?.origin ?: error("Calling owner unavailable.")
        }
        val binding = ensureConnected(origin.epoch, origin.principalKey)
        requireCurrent(binding)
        check(origin.epoch == lifecycleEpoch && binding.principalKey == origin.principalKey && !terminal(id)) { "Calling owner unavailable." }
        val reservation = currentCoroutineContext()[IncomingCallActionDispatchGuard]
        Completable.defer {
            if (reservation?.permitsDispatch() == false) Completable.error(IncomingActionNotDispatched())
            else binding.hub.command(method, argument)
        }.timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
        requireCurrent(binding)
    }

    private class IncomingActionScope(
        val adapter: AndroidCallingSignaling,
        val offer: AndroidCallingSignalingIncomingOffer,
        val binding: ConnectionBinding,
        val maySend: () -> Boolean,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<IncomingActionScope>
        val dispatched = AtomicBoolean(false)
        val cleanup = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        val transportFinished = AtomicBoolean(false)
        val wrapperFinished = AtomicBoolean(false)
    }

    private class IncomingPresentationProof(val adapter: AndroidCallingSignaling, val offer: AndroidCallingSignalingIncomingOffer) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<IncomingPresentationProof>
    }

    internal suspend fun <T> withIncomingActionAuthority(
        offer: AndroidCallingSignalingIncomingOffer,
        maySend: () -> Boolean,
        action: suspend () -> T,
    ): T {
        val binding = offer.stamp as? ConnectionBinding ?: throw IncomingActionNotDispatched()
        val authority = IncomingActionScope(this, offer, binding, maySend)
        connectionMutex.withLock {
            if (offer.adapter !== this || !originCurrent(binding) || offer.expiresAtEpochMillis <= now() ||
                offerSuppressed(offer.callId.value) || !maySend()) throw IncomingActionNotDispatched()
            if (binding.leases >= 20 || incomingActions.size >= 16) throw IncomingActionNotDispatched()
            if (incomingActions.containsKey(offer.callId.value)) throw IncomingActionNotDispatched()
            binding.leases += 1
            incomingActions[offer.callId.value] = authority
        }
        // Bound retention even if the caller or SDK never completes. This is not
        // a promise of remote cancellation and does not extend server expiry.
        val retention = scope.launch { delay(StartRetentionSeconds * 1_000); releaseIncomingAction(authority) }
        try { return withContext(authority) { action() } }
        finally {
            authority.wrapperFinished.set(true)
            if (!authority.dispatched.get() || authority.transportFinished.get()) {
                withContext(NonCancellable) { releaseIncomingAction(authority) }
                retention.cancel()
            }
        }
    }

    private suspend fun releaseIncomingAction(action: IncomingActionScope) {
        if (!action.released.compareAndSet(false, true)) return
        connectionMutex.withLock {
            if (incomingActions[action.offer.callId.value] === action) incomingActions.remove(action.offer.callId.value)
            action.binding.leases -= 1
            if (action.binding.retired && action.binding.leases == 0) stopRetired(action.binding)
        }
    }

    private suspend fun compensateIncoming(action: IncomingActionScope) {
        if (!action.dispatched.get() || !action.cleanup.compareAndSet(false, true)) return
        connectionMutex.withLock {
            incomingBindings[action.offer.callId.value]?.takeIf { it === action.binding }?.let { incomingBindings.remove(action.offer.callId.value) }
            joinedIncoming.remove(action.offer.callId.value)
            rememberEnded(action.offer.callId.value)
        }
        runCatching {
            Completable.defer { action.binding.hub.command("EndCall", EndCallDto(action.offer.callId.value, "cancelled")) }
                .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
        }
    }

    private suspend fun invokeIncomingAction(action: IncomingActionScope, id: String, method: String, argument: Any) {
        val reservation = currentCoroutineContext()[IncomingCallActionDispatchGuard]
        fun permitted(): Boolean = action.adapter === this && action.offer.adapter === this && action.offer.callId.value == id &&
            action.offer.principalKey == principalKey && action.binding.epoch == lifecycleEpoch && originCurrent(action.binding) &&
            action.binding.hub.connected && action.offer.expiresAtEpochMillis > now() && !terminal(id) &&
            !action.released.get() && reservation?.permitsDispatch() != false && action.maySend()
        try {
            val fresh = sessionVault.restore()
            currentCoroutineContext().ensureActive()
            if (!isBindingCurrent(action.binding, fresh) || !permitted()) throw IncomingActionNotDispatched()
            withTimeout(OperationTimeoutSeconds * 1_000) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    // defer encloses BOTH eager SDK factory creation and its cold
                    // Rx subscription. There is no suspension after the final fence.
                    Completable.defer {
                        if (!continuation.isActive || !permitted() || !action.dispatched.compareAndSet(false, true)) {
                            Completable.error(IncomingActionNotDispatched())
                        } else action.binding.hub.command(method, argument)
                    }.timeout(StartRetentionSeconds, TimeUnit.SECONDS, retentionScheduler).subscribe({
                        action.transportFinished.set(true)
                        if (continuation.isActive) continuation.resume(Unit, onCancellation = { _, _, _ ->
                            scope.launch { compensateIncoming(action); releaseIncomingAction(action) }
                        }) else scope.launch { compensateIncoming(action); releaseIncomingAction(action) }
                        if (action.wrapperFinished.get()) scope.launch { releaseIncomingAction(action) }
                    }, { error ->
                        action.transportFinished.set(true)
                        if (continuation.isActive) continuation.resumeWithException(error)
                        if (action.wrapperFinished.get()) scope.launch { releaseIncomingAction(action) }
                    })
                }
            }
            // A known successful ACK is preserved even if the original binding
            // retired while waiting. The shared checkpoint decides adoption and
            // end() in this structured context compensates only on that origin.
        } catch (error: Throwable) {
            if (!action.dispatched.get()) throw IncomingActionNotDispatched()
            throw error
        }
    }

    private fun originCurrent(binding: ConnectionBinding): Boolean =
        activeBinding === binding && !binding.retired && !binding.lost && !disconnectRequested &&
            binding.epoch == lifecycleEpoch && binding.principalKey == principalKey

    private fun terminal(id: String) = "$lifecycleEpoch:$id" in terminalIds
    private fun offerSuppressed(id: String) = terminal(id) || "$lifecycleEpoch:$id" in dismissedIds

    override fun noteIncomingDismissed(callId: CallId) {
        val id = canonicalCallId(callId.value) ?: return
        synchronized(ingress) {
            // Unbound startup pushes cannot confer authority on a later login.
            if (principalKey == null || disconnectRequested) return
            dismissedIds = (dismissedIds + "$lifecycleEpoch:$id").toList().takeLast(256).toSet()
            pendingOffers.filterValues { it == id }.keys.toList().forEach { it.discard(); pendingOffers.remove(it) }
            incomingLookups.filter { it.id == id && it.binding.epoch == lifecycleEpoch && it.binding.principalKey == principalKey }
                .forEach { it.discarded = true }
        }
    }

    override fun mediaGenerationAuthority(callId: CallId): CallEventAuthority = synchronized(ingress) {
        val started = startBindings[callId.value]
        val origin = incomingActions[callId.value]?.binding ?: started?.origin ?: incomingBindings[callId.value]
        InitialMediaAuthority(callId.value, origin, started?.serial)
    }

    private class InitialMediaContext(val authority: AndroidCallingSignaling.InitialMediaAuthority) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<InitialMediaContext>
    }

    /** One exact call attempt binds once, at its first actual ICE/Join transport.
     * A completed roll is captured immediately; an unfinished roll may complete
     * before that first request. No later transport may retarget this guard. */
    private inner class InitialMediaAuthority(
        val id: String, private val origin: ConnectionBinding?, private val serial: Long?,
    ) : CallEventAuthority {
        val adapter get() = this@AndroidCallingSignaling
        private val epoch = origin?.epoch
        private val principal = origin?.principalKey
        private var mediaSelected = false
        private var provenanceRevoked = false
        private var binding: ConnectionBinding? = activeBinding?.takeIf {
            origin != null && it.epoch == origin.epoch && it.principalKey == origin.principalKey &&
                originCurrent(it) && it.hub.connected && !lossActive
        }
        private var episode = recoveryEpisode
        private val cleanupClaimed = AtomicBoolean(false)
        private fun continuous(): Boolean = !provenanceRevoked && origin != null && principal != null && epoch == lifecycleEpoch &&
            principal == principalKey && !disconnectRequested && !terminal(id) &&
            (serial == null || serial == startSerial)
        override val mediaGenerationContext: CoroutineContext = InitialMediaContext(this)
        override fun adopted() {
            synchronized(ingress) {
                check(continuous()) { "Calling media origin revoked." }
                if (!mediaSelected) {
                    // Selection is late, but its lease was pinned before native start.
                    // A known binding remains bound even if raw loss arrives before ICE.
                    binding = activeBinding?.takeIf { originCurrent(it) && it.hub.connected && !lossActive }
                    episode = recoveryEpisode
                    mediaSelected = true
                }
            }
        }
        override val initialMediaTransportUnbound: Boolean
            get() = synchronized(ingress) { mediaSelected && binding == null }
        override suspend fun check(): Boolean {
            val session = sessionVault.restore()
            return synchronized(ingress) {
                if (session?.identity?.applicationKey != "nqrb" || session.androidCallingSignalingPrincipalKey() != principal) {
                    provenanceRevoked = true
                }
                stillCurrent()
            }
        }
        override fun stillCurrent(): Boolean = synchronized(ingress) {
            continuous() && binding?.let { originCurrent(it) && it.hub.connected && episode == recoveryEpisode && !lossActive } == true
        }
        suspend fun endOriginal(reason: CallTerminationReason) {
            val exact = origin ?: return
            if (!cleanupClaimed.compareAndSet(false, true)) return
            val first = connectionMutex.withLock {
                if (id in endedStarts) false
                else {
                    val replaced = startBindings[id]?.let { it.origin !== exact || it.serial != serial } == true ||
                        incomingBindings[id]?.let { it !== exact } == true
                    startBindings[id]?.takeIf { it.origin === exact && it.serial == serial }?.let { startBindings.remove(id) }
                    incomingBindings[id]?.takeIf { it === exact }?.let { incomingBindings.remove(id); joinedIncoming.remove(id) }
                    if (!replaced) rememberEnded(id)
                    true
                }
            }
            if (first) exact.hub.command("EndCall", EndCallDto(id, reason.name.lowercase()))
                .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
        }
        suspend fun transport(roomId: String): ConnectionBinding {
            check(roomId == id && principal != null && epoch != null) { "Calling media attempt unavailable." }
            currentCoroutineContext().ensureActive()
            val reservation = currentCoroutineContext()[InitialCallMediaDispatchGuard]
            check(reservation?.permitsDispatch() == true) { "Calling media attempt abandoned." }
            val actual = ensureConnected(epoch, principal)
            currentCoroutineContext().ensureActive()
            return synchronized(ingress) {
                check(reservation.permitsDispatch() && continuous() &&
                    !terminal(id) && originCurrent(actual) && actual.hub.connected && !lossActive) { "Calling media attempt unavailable." }
                if (binding == null) { binding = actual; episode = recoveryEpisode }
                check(binding === actual && episode == recoveryEpisode) { "Calling media transport changed." }
                actual
            }
        }
    }

    private suspend fun initialMediaBinding(roomId: String): ConnectionBinding {
        val attempt = currentCoroutineContext()[InitialMediaContext]?.authority
        return if (attempt?.adapter === this) attempt.transport(roomId) else ensureConnected()
    }

    /** Called only under ingress; terminal knowledge precedes any suspended reader. */
    private fun enqueueLocked(
        binding: ConnectionBinding,
        event: CallSignalingEvent,
        callId: String? = null,
        terminal: Boolean = false,
        validated: AndroidCallingSignalingIncomingOffer? = null,
    ) {
        if (terminal && callId != null) {
            terminalIds = (terminalIds + "${binding.epoch}:$callId").toList().takeLast(256).toSet()
            pendingOffers.filterValues { it == callId }.keys.toList().forEach { it.discard(); pendingOffers.remove(it) }
        }
        val authority = EventAuthority(binding, event, recoveryEpisode, validated)
        eventQueue.trySend(QueuedEvent(ScopedCallEvent(event, ++eventWatermark, authority), binding, callId, terminal))
    }

    private inner class EventAuthority(
        private val origin: ConnectionBinding,
        private val event: CallSignalingEvent,
        private val episode: Long,
        private var validated: AndroidCallingSignalingIncomingOffer? = null,
        private val allowReplacement: Boolean = true,
    ) : CallEventAuthority {
        @Volatile private var resolvedBinding = origin
        @Volatile private var adopted = false
        @Volatile private var answering = false
        @Volatile private var discarded = false
        private var replacementAttempted = false
        override val quietAdmission get() = replacementAttempted || (incomingId != null && !originCurrent(origin))
        override val offerExpiresAtEpochMillis get() = validated?.expiresAtEpochMillis
        override val incomingPresentationContext: CoroutineContext
            get() = validated?.let { IncomingPresentationProof(this@AndroidCallingSignaling, it) }
                ?: kotlin.coroutines.EmptyCoroutineContext
        private val incomingId = (event as? CallSignalingEvent.IncomingOffered)?.callId?.value

        init {
            if (incomingId != null) synchronized(ingress) {
                pendingOffers[this] = incomingId
                if (pendingOffers.size > 64) pendingOffers.keys.first().let { it.discard(); pendingOffers.remove(it) }
            }
        }

        fun discard() { discarded = true }

        private fun continuous(): Boolean = !discarded && !disconnectRequested && origin.epoch == lifecycleEpoch &&
            origin.principalKey == principalKey

        override fun stillCurrent(): Boolean {
            if (!continuous()) return false
            return when (event) {
                CallSignalingEvent.Interrupted -> episode == recoveryEpisode
                CallSignalingEvent.Recovered -> episode == recoveryEpisode && !lossActive && originCurrent(origin) && origin.hub.connected
                is CallSignalingEvent.IncomingOffered -> !terminal(event.callId.value) && (answering || !offerSuppressed(event.callId.value)) &&
                    (adopted || originCurrent(resolvedBinding)) &&
                    (answering || validated?.let { it.expiresAtEpochMillis > now() } != false)
                else -> true // Authenticated terminal/delivery ingress survives a same-account transport roll.
            }
        }

        private suspend fun freshPrincipal(): Boolean {
            val session = try { sessionVault.restore() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { discarded = true; return false }
            if (session?.identity?.applicationKey == "nqrb" && session.androidCallingSignalingPrincipalKey() == origin.principalKey) {
                return continuous()
            }
            discarded = true
            synchronized(ingress) {
                if (origin.epoch == lifecycleEpoch && principalKey == origin.principalKey) {
                    lifecycleEpoch += 1
                    principalKey = null
                    recoveryEpisode += 1
                    lossActive = false
                    bindingReady.value = null
                }
            }
            return false
        }

        override suspend fun check(): Boolean {
            if (!freshPrincipal()) return false
            return stillCurrent()
        }

        override suspend fun resolve(event: CallSignalingEvent): CallSignalingEvent? {
            if (!freshPrincipal()) return null
            if (incomingId != null && validated != null && originCurrent(resolvedBinding)) {
                return if (stillCurrent()) validated?.event() else null
            }
            if (incomingId == null || adopted || originCurrent(origin)) return if (stillCurrent()) event else null
            // The ingress offer was authenticated on the continuously same account.
            // Only its first replacement may revalidate it; never connect or retry here.
            if (!allowReplacement || replacementAttempted || terminal(incomingId) ||
                (!lossActive && activeBinding?.generation != origin.generation + 1)) return null
            replacementAttempted = true
            try {
                val replacement = withTimeoutOrNull(OperationTimeoutSeconds * 1_000) {
                    bindingReady.first { it != null || !continuous() }.takeIf { continuous() }
                } ?: return null
                if (replacement.generation != origin.generation + 1 || !originCurrent(replacement) ||
                    !freshPrincipal() || offerSuppressed(incomingId) || discarded) return null
                val offer = validateOnBinding(replacement, incomingId)
                if (!freshPrincipal() || !originCurrent(replacement) || offerSuppressed(incomingId) || discarded) return null
                resolvedBinding = replacement
                validated = offer
                connectionMutex.withLock {
                    if (!stillCurrent()) return null
                    rememberIncoming(replacement, incomingId)
                }
                return offer.event()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return null }
        }

        override suspend fun prepareIncoming(event: CallSignalingEvent.IncomingOffered): CallSignalingEvent.IncomingOffered? {
            val resolved = resolve(event) as? CallSignalingEvent.IncomingOffered ?: return null
            if (validated == null) {
                try { validated = validateOnBinding(resolvedBinding, resolved.callId.value) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { return null }
            }
            return if (check()) validated?.event() else null
        }

        override suspend fun replacementIncoming(event: CallSignalingEvent.IncomingOffered): CallSignalingEvent.IncomingOffered? {
            if (adopted || originCurrent(resolvedBinding)) return null
            return resolve(event) as? CallSignalingEvent.IncomingOffered
        }

        override fun adopted() {
            synchronized(ingress) {
                if (!stillCurrent()) discarded = true else adopted = true
                pendingOffers.remove(this)
            }
        }
        override fun answering() { answering = true }
        override fun actionNotDispatched() { answering = false }
    }

    private fun register(binding: ConnectionBinding) {
        val connection = binding.hub
        fun terminal(callId: CallId, event: CallSignalingEvent) {
            synchronized(ingress) {
                if (originCurrent(binding)) enqueueLocked(binding, event, callId.value, terminal = true)
            }
        }
        fun signal(value: VoiceSignal) = synchronized(ingress) { if (originCurrent(binding)) mutableSignals.tryEmit(value) else false }
        connection.on("CallPeerJoined", PeerEventDto::class.java) { signal(it.toJoined()) }
        connection.on("CallOffered", CallOfferedDto::class.java) { value -> synchronized(ingress) {
            if (!originCurrent(binding)) return@synchronized
            val id = canonicalCallId(value.callId) ?: return@synchronized
            val caller = canonicalCallId(value.callerMembershipId) ?: return@synchronized
            if (caller == "00000000-0000-0000-0000-000000000000" || value.applicationContext != "nqrb" || terminal(id)) return@synchronized
            enqueueLocked(binding, CallSignalingEvent.IncomingOffered(CallId(id), value.applicationContext,
                CallParticipant(caller, value.callerDisplayName)), id)
        } }
        connection.on("CallPeerLeft", PeerEventDto::class.java) { signal(it.toLeft()) }
        connection.on("CallOffer", DescriptionEventDto::class.java) { signal(it.toOffer()) }
        connection.on("CallAnswer", DescriptionEventDto::class.java) { signal(it.toAnswer()) }
        connection.on("CallIceCandidate", IceCandidateEventDto::class.java) { signal(it.toSignal()) }
        connection.on("CallMuteState", MuteEventDto::class.java) { signal(it.toSignal()) }
        connection.on("CallEnded", CallEndedDto::class.java) { value ->
            logger("call ended by peer")
            val callId = CallId(value.callId)
            terminal(callId, when (value.reason) {
                "cancelled" -> CallSignalingEvent.Cancelled(callId)
                "rejected" -> CallSignalingEvent.Rejected(callId)
                "expired" -> CallSignalingEvent.Expired(callId)
                else -> CallSignalingEvent.RemoteEnded(callId)
            })
        }
        connection.on("CallRejected", CallStateDto::class.java) { value -> terminal(CallId(value.callId), CallSignalingEvent.Rejected(CallId(value.callId))) }
        connection.on("CallDeliveryChanged", CallDeliveryStatusDto::class.java) { value -> synchronized(ingress) {
            if (!originCurrent(binding)) return@synchronized
            val status = value.toDomain()
            enqueueLocked(binding, CallSignalingEvent.DeliveryUpdated(status), status.callId.value, status.terminal)
        } }
        connection.onClosed {
            val accepted = synchronized(ingress) {
                if (!originCurrent(binding)) false
                else { interruptedLocked(binding); binding.lost = true; bindingReady.value = null; true }
            }
            if (accepted) scope.launch {
            connectionMutex.withLock {
                if (binding.epoch != lifecycleEpoch || disconnectRequested || activeBinding !== binding) return@launch
                if (reconnectJob?.isActive != true) {
                    val epoch = lifecycleEpoch
                    reconnectJob = scope.launch {
                        var retryDelayMs = 1_000L
                        while (!disconnectRequested && lifecycleEpoch == epoch) {
                            delay(retryDelayMs)
                            if (disconnectRequested || lifecycleEpoch != epoch) break
                            if (sessionVault.restore()?.androidCallingSignalingPrincipalKey() != binding.principalKey) break
                            try { ensureConnected(epoch, binding.principalKey); break } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* bounded exponential retry, no Start retry */ }
                            retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
                        }
                    }
                }
            }
        } }
    }

    private suspend fun requireCurrent(binding: ConnectionBinding) {
        check(isBindingCurrent(binding, sessionVault.restore())) {
            "Calling credential changed while the operation was in flight."
        }
    }

    private fun isBindingCurrent(binding: ConnectionBinding, session: MobileSession?): Boolean =
        activeBinding === binding && !binding.retired && !binding.lost && binding.epoch == lifecycleEpoch && !disconnectRequested &&
            binding.hub.connected && session?.connectionCredentialKey() == binding.credentialKey

    private fun interruptedLocked(binding: ConnectionBinding) {
        if (lossActive) return
        lossActive = true
        recoveryEpisode += 1
        enqueueLocked(binding, CallSignalingEvent.Interrupted)
    }

    private fun retire(binding: ConnectionBinding) {
        binding.retired = true
        if (binding.leases == 0) stopRetired(binding)
    }

    private fun stopRetired(binding: ConnectionBinding) {
        if (binding.stopScheduled) return
        binding.stopScheduled = true
        scope.launch { runCatching { binding.hub.stop().timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait() } }
    }

    private suspend fun release(binding: ConnectionBinding) = connectionMutex.withLock {
        binding.leases -= 1
        pendingStarts -= 1
        if (binding.retired && binding.leases == 0) stopRetired(binding)
    }

    private suspend fun compensate(binding: ConnectionBinding, id: String) {
        val first = connectionMutex.withLock {
            val first = id !in endedStarts
            startBindings.remove(id)
            rememberEnded(id)
            first
        }
        if (first) runCatching {
            binding.hub.command("EndCall", EndCallDto(id, "cancelled"))
                .timeout(OperationTimeoutSeconds, TimeUnit.SECONDS).callingAwait()
        }
    }

    private fun rememberEnded(id: String) {
        endedStarts.add(id)
        if (endedStarts.size > 256) endedStarts.remove(endedStarts.first())
    }

    private fun rememberIncoming(binding: ConnectionBinding, id: String) {
        incomingBindings[id] = binding
        if (incomingBindings.size > 64) incomingBindings.keys.first().let { incomingBindings.remove(it); joinedIncoming.remove(it) }
    }

    private companion object {
        const val LogTag = "NqrbCalling"
        const val OperationTimeoutSeconds = 5L
        const val StartRetentionSeconds = 15L
    }

    private class ConnectionBinding(
        val credentialKey: String,
        val principalKey: String,
        val epoch: Long,
        val generation: Long,
        val hub: AndroidCallingSignalingHub,
    ) {
        @Volatile var retired = false
        @Volatile var lost = false
        var leases = 0
        var stopScheduled = false
    }
}

private fun com.botglobal.mobile.platform.identity.MobileSession.connectionCredentialKey(): String {
    val binding = listOf(identity.applicationKey, identity.membershipId, identity.subjectId, accessToken)
        .joinToString("\u0000")
        .toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(binding).joinToString("") { byte ->
        "%02x".format(byte.toInt() and 0xff)
    }
}

private data class StartCallDto(val calleeMembershipId: String)
private data class CallIdDto(val callId: String)
private data class IncomingCallDto(
    val callId: String = "", val applicationContext: String = "", val callerMembershipId: String = "",
    val callerDisplayName: String = "", val expiresAtUtc: String = "",
)
private data class CallStateDto(val callId: String = "", val state: String = "")
private data class StartedCallDto(
    val callId: String = "",
    val calleeMembershipId: String = "",
    val calleeDisplayName: String = "",
    val delivery: CallDeliveryStatusDto? = null,
)
private data class CallDeliveryStatusDto(
    val callId: String = "",
    val state: String = "unknown",
    val revision: Long = 0,
    val updatedAtUtc: String = "",
    val terminal: Boolean = false,
    val wasPresented: Boolean = false,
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
        updatedAtEpochMillis = runCatching { kotlin.time.Instant.parse(updatedAtUtc).toEpochMilliseconds() }.getOrNull(),
        terminal = terminal,
        wasPresented = wasPresented,
        terminalReason = terminalReason,
    )
}
private data class CallOfferedDto(
    val callId: String = "", val applicationContext: String = "",
    val callerMembershipId: String = "", val callerDisplayName: String = "",
)
private data class JoinCallDto(val callId: String, val generation: Long)
private data class JoinCallResultDto(
    val callId: String = "", val generation: Long = 0, val participantId: String = "",
    val connectionId: String = "", val isInitiator: Boolean = false, val peerPresent: Boolean = false,
    val peerParticipantId: String? = null, val peerConnectionId: String? = null,
)
private data class DescriptionDto(val callId: String, val generation: Long, val sessionDescription: String)
private data class IceCandidateDto(val callId: String, val generation: Long, val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)
private data class MuteDto(val callId: String, val generation: Long, val muted: Boolean)
private data class EndCallDto(val callId: String, val reason: String)
private data class CallEndedDto(val callId: String = "", val reason: String = "")
private data class IceServerDto(val urls: List<String> = emptyList(), val username: String? = null, val credential: String? = null)
private data class IceConfigurationDto(val servers: List<IceServerDto> = emptyList(), val expiresAtUtc: String = "")
private data class PeerEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val isInitiator: Boolean = false,
) {
    fun toJoined() = VoiceSignal.PeerJoined(callId, receiverGeneration, participantId, participantGeneration, isInitiator, participantConnectionId, receiverConnectionId)
    fun toLeft() = VoiceSignal.PeerLeft(callId, receiverGeneration, participantId, participantGeneration, participantConnectionId, receiverConnectionId)
}
private data class DescriptionEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val sessionDescription: String = "",
) {
    fun toOffer() = VoiceSignal.Offer(callId, receiverGeneration, participantId, participantGeneration, sessionDescription, participantConnectionId, receiverConnectionId)
    fun toAnswer() = VoiceSignal.Answer(callId, receiverGeneration, participantId, participantGeneration, sessionDescription, participantConnectionId, receiverConnectionId)
}
private data class IceCandidateEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val candidate: String = "", val sdpMid: String? = null, val sdpMLineIndex: Int = 0,
) {
    fun toSignal() = VoiceSignal.IceCandidate(callId, receiverGeneration, participantId, participantGeneration, candidate, sdpMid, sdpMLineIndex, participantConnectionId, receiverConnectionId)
}
private data class MuteEventDto(
    val callId: String = "", val receiverGeneration: Long = 0, val participantId: String = "",
    val participantConnectionId: String = "", val receiverConnectionId: String = "",
    val participantGeneration: Long = 0, val muted: Boolean = false,
) {
    fun toSignal() = VoiceSignal.MuteState(callId, receiverGeneration, participantId, participantGeneration, muted, participantConnectionId, receiverConnectionId)
}
