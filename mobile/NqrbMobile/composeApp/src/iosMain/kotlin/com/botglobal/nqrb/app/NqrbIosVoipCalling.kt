package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.calling.CallOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.collect
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.calling.CallSignalingEvent
import com.botglobal.mobile.platform.calling.CallEventAuthority
import com.botglobal.mobile.platform.calling.CallSessionSnapshot
import com.botglobal.mobile.platform.identity.MobileSession
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A push is only a bounded lookup capability, never call authority. */
@OptIn(ExperimentalAtomicApi::class)
internal class NqrbIosVoipTicket(
    val callId: String,
    val expiresAt: Long,
    val epoch: Long,
    val account: String,
    val currentEpoch: () -> Long,
    val now: () -> Long,
    val authorizationCurrent: () -> Boolean = { true },
) {
    private val retired = AtomicInt(0)
    var connection: Long? = null
    var owner: CallOwner? = null
    var accepted = false
    var systemActive = false
    var presented = false
    var ownsConnection = false
    var ending = false
    val activation = CompletableDeferred<Unit>()
    fun current() = !ending && retired.load() == 0 && currentEpoch() == epoch &&
        authorizationCurrent() && (accepted || now() < expiresAt)
    fun mediaAllowed() = current() && accepted && systemActive
    fun activate() { if (current()) { systemActive = true; activation.complete(Unit) } }
    fun retire() { retired.store(1); systemActive = false; activation.cancel() }
}

/** Separate optional boundary: existing manual-call hosts/fakes remain unchanged. */
interface NqrbIosVoipCallingHost {
    fun reserveVoip(callId: String, epoch: Long, expiresAt: Long): Boolean
    fun bindVoipConnection(callId: String, epoch: Long, connection: Long): Boolean
    fun bindVoipOwner(callId: String, epoch: Long, owner: String): Boolean
    fun retireVoip(callId: String, epoch: Long)
}

interface NqrbIosVoipEvents {
    fun authorityObserved(refreshExpiresAtUtc: String)
    fun accountRetired()
    fun accountAvailable()
    fun callEnded(callId: String)
}

class NqrbIosVoipAuthorization(
    val accessToken: String,
    val account: String,
    val refreshExpiresAtUtc: String,
) {
    internal var session: MobileSession? = null
    internal var epoch: Long = -1
}

/** Freshness is established BEFORE the server registration proof. A proof is
 * then tied to the exact renewed credentials and local retirement epoch; it
 * cannot follow a later refresh/login merely because the account is equal. */
internal class NqrbIosVoipAuthorizationGate(
    private val online: () -> MobileSession?,
    private val renew: suspend () -> MobileSession?,
    private val epoch: () -> Long,
    private val eligible: () -> Boolean,
    private val now: () -> Long,
) {
    private val renewal = Mutex()
    private fun fresh(value: MobileSession) = runCatching {
        value.identity.applicationKey == "nqrb" &&
            Instant.parse(value.accessExpiresAtUtc).toEpochMilliseconds() - now() > 90_000 &&
            Instant.parse(value.refreshExpiresAtUtc).toEpochMilliseconds() > now()
    }.getOrDefault(false)
    suspend fun authorize(): NqrbIosVoipAuthorization? {
        val captured = epoch()
        return withTimeout(6_000) { renewal.withLock {
            if (epoch() != captured || !eligible()) return@withLock null
            val value = online()?.takeIf(::fresh) ?: renew()
            if (value == null || !fresh(value) || online() != value ||
                epoch() != captured || !eligible()) return@withLock null
            NqrbIosVoipAuthorization(value.accessToken,
                listOf(value.identity.applicationKey, value.identity.membershipId, value.identity.subjectId).joinToString("\u0000"),
                value.refreshExpiresAtUtc).also { it.session = value; it.epoch = captured }
        } }
    }
    fun current(proof: NqrbIosVoipAuthorization): Boolean = eligible() && epoch() == proof.epoch &&
        proof.session?.let { it == online() && runCatching {
            Instant.parse(it.accessExpiresAtUtc).toEpochMilliseconds() > now()
        }.getOrDefault(false) } == true
}

/** The process core delegates all incoming lifetime work here. Fake only the
 * native host and session boundary in tests; bridge/shared ownership stay real. */
internal class NqrbIosVoipCallController(
    private val scope: CoroutineScope,
    private val bridge: NqrbIosCallingBridge?,
    private val calling: CallSessionController,
    private val account: suspend () -> String?,
    private val now: () -> Long,
    private val ended: (String) -> Unit,
) {
    private var revision = 0L
    private var pending: String? = null
    internal var ticket: NqrbIosVoipTicket? = null
        private set
    private var prepared: Pair<CallSignalingEvent.IncomingOffered, CallEventAuthority>? = null
    private var settledBackground: CallSessionSnapshot? = null
    private fun rememberTerminal(active: NqrbIosVoipTicket) {
        val state = calling.state.value
        if (active.owner != null && active.ownsConnection && bridge?.sceneForegroundAllowed() == false &&
            state.callId?.value == active.callId && state.state in
            setOf(CallState.Ended, CallState.Cancelled, CallState.Rejected, CallState.Expired, CallState.Failed)) {
            settledBackground = state
        }
    }
    init {
        bridge?.onVoipRevoked = { end(it) }
        bridge?.onVoipInterrupted = { active ->
            if (ticket === active) end(active.callId)
        }
        scope.launch { calling.state.collect { state ->
            val active = ticket
            if (active != null && !active.ending && state.callId?.value == active.callId &&
                state.state == CallState.Reconnecting) {
                // A cold system call has no unbounded reconnect lifetime. Keep
                // its exact authority until shared media/platform teardown ends.
                end(active.callId)
            } else if (active != null && !active.ending && state.callId?.value == active.callId &&
                state.state in setOf(CallState.Ended, CallState.Cancelled, CallState.Rejected, CallState.Missed, CallState.Expired, CallState.Failed)) {
                rememberTerminal(active)
                bridge?.retireVoip(active); ticket = null; prepared = null; pending = null
                ended(active.callId)
            }
        } }
    }
    fun receive(callId: String, expiresAt: Long, presented: Boolean,
        isAuthorized: () -> Boolean = { true }, completion: (Boolean) -> Unit) {
        if (pending != null || ticket != null || expiresAt <= now()) { completion(false); return }
        pending = callId
        val captured = ++revision
        scope.launch {
            val result = runCatching { withTimeout(7_000) {
                val ownerAccount = account() ?: return@withTimeout false
                if (revision != captured || pending != callId || ticket != null || !isAuthorized()) return@withTimeout false
                val active = NqrbIosVoipTicket(callId, expiresAt, captured, ownerAccount, { revision }, now, isAuthorized)
                active.presented = presented; ticket = active
                val offer = bridge?.prepareVoip(active) ?: return@withTimeout false
                if (!active.current() || ticket !== active || !isAuthorized()) return@withTimeout false
                prepared = offer
                true
            } }.getOrDefault(false)
            if (!result) ticket?.takeIf { it.epoch == captured }?.let {
                bridge?.retireVoip(it); ticket = null; prepared = null
            }
            if (!result && revision == captured) pending = null
            completion(result)
        }
    }
    fun present(callId: String, completion: (Boolean) -> Unit) {
        val active = ticket?.takeIf { it.callId == callId && it.current() }
        val offer = prepared
        if (active == null || offer == null) { completion(false); return }
        prepared = null; active.presented = true
        scope.launch {
            val predecessor = settledBackground?.takeIf { it === calling.state.value }
            val restored = runCatching {
                if (predecessor != null) bridge?.adoptVoipAfterTerminal(active, offer.first, offer.second, predecessor, calling) == true
                else calling.restoreIncomingIfIdle(offer.first, offer.second) { active.current() && ticket === active }
            }.getOrDefault(false)
            if (restored) settledBackground = null
            if (restored && active.current()) calling.confirmIncomingPresented(CallId(callId))
            completion(restored && active.current())
        }
    }
    fun answer(callId: String, acknowledgement: (Boolean) -> Unit) {
        val active = ticket?.takeIf { it.callId == callId && it.current() }
        val owner = active?.owner
        if (active == null || owner == null) { acknowledgement(false); return }
        var completed = false
        fun complete(value: Boolean) { if (!completed) { completed = true; acknowledgement(value) } }
        scope.launch {
            try {
                calling.acceptIncoming(owner, { active.current() && ticket === active }, {
                    if (!active.current() || ticket !== active) false else {
                        active.accepted = true; complete(true); true
                    }
                })
            } finally { complete(false) }
        }
    }
    fun activate(callId: String) { ticket?.takeIf { it.callId == callId }?.activate() }
    fun end(callId: String) {
        val active = ticket?.takeIf { it.callId == callId }
        if (pending == callId) { pending = null; revision += 1 }
        if (active == null || active.ending) return
        active.ending = true; prepared = null
        val endingRevision = revision
        scope.launch {
            bridge?.endVoip(active) {
                active.owner?.let { runCatching { calling.end(it, CallTerminationReason.Cancelled) } }
            }
            if (revision == endingRevision) rememberTerminal(active)
            if (ticket === active) ticket = null
            ended(active.callId)
        }
    }
    fun reset() {
        pending?.let(::end)
        ticket?.let { end(it.callId) }
        revision += 1; pending = null; prepared = null
        settledBackground = null
    }
}
