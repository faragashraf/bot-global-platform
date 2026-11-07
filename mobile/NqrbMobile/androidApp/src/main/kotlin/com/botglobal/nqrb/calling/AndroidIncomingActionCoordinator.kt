package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallDirection
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.calling.CallSessionSnapshot
import com.botglobal.mobile.platform.calling.CallState
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class AndroidIncomingColdAdmission(val allowed: () -> Boolean,
    val current: suspend () -> Boolean = { allowed() }) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AndroidIncomingColdAdmission>
}

internal enum class AndroidIncomingAction { Open, Answer, Reject }

internal object AndroidIncomingProcessInstance {
    val value: String = java.util.UUID.randomUUID().toString()
}

/** Kept in private storage. Intent fields only locate this random, one-use capability. */
internal data class AndroidIncomingTicket(
    val capability: String,
    val action: AndroidIncomingAction,
    val owner: CallOwner,
    val callId: CallId,
    val application: String,
    val principal: String,
    val accountEpoch: String,
    val expiresAt: Long,
    val processInstance: String,
)

internal data class AndroidIncomingAccount(val principal: String, val epoch: String)

internal interface AndroidIncomingTicketStore {
    fun account(): AndroidIncomingAccount?
    fun put(ticket: AndroidIncomingTicket)
    fun peek(capability: String, action: AndroidIncomingAction): AndroidIncomingTicket?
    fun consume(capability: String, action: AndroidIncomingAction): AndroidIncomingTicket?
}

internal interface AndroidIncomingProof {
    val callId: CallId
    val application: String
    val principal: String
    val expiresAt: Long
}

internal interface AndroidIncomingAuthority {
    suspend fun validate(callId: CallId): AndroidIncomingProof
    suspend fun isCurrent(proof: AndroidIncomingProof): Boolean
    suspend fun publish(proof: AndroidIncomingProof): Boolean
    suspend fun reject(proof: AndroidIncomingProof)
    suspend fun <T> withAction(proof: AndroidIncomingProof, maySend: () -> Boolean, action: suspend () -> T): T
}

internal class AndroidIncomingReady(
    val ticket: AndroidIncomingTicket,
    val owner: CallOwner,
    val proof: AndroidIncomingProof,
)

/** No generic call fallback. All continuation checks retain the consumed capability's target. */
internal class AndroidIncomingActionCoordinator(
    private val session: CallSessionController,
    private val authority: AndroidIncomingAuthority,
    private val tickets: AndroidIncomingTicketStore,
    private val processInstance: String,
    private val now: () -> Long,
    private val random: () -> String,
    private val actionsAllowed: () -> Boolean = { true },
    private val noNativeOwner: () -> Boolean = { true },
    private val rejected: (AndroidIncomingTicket) -> Unit = {},
    // Native presentation permits waiting only. It never grants shared action authority.
    private val isPresentedOwner: ((CallOwner) -> Boolean)? = null,
) {
    private enum class IncomingCommit { ALREADY_MATCHING, PENDING, CONFLICT }

    private fun accountCurrent(ticket: AndroidIncomingTicket): Boolean =
        actionsAllowed() && ticket.application == "nqrb" && now() < ticket.expiresAt &&
            tickets.account() == AndroidIncomingAccount(ticket.principal, ticket.accountEpoch)

    suspend fun issue(owner: CallOwner, callId: CallId, action: AndroidIncomingAction): AndroidIncomingTicket? {
        if (!actionsAllowed()) return null
        val account = tickets.account() ?: return null
        val proof = authority.validate(callId)
        if (proof.callId != callId || proof.application != "nqrb" || proof.principal != account.principal || now() >= proof.expiresAt) return null
        if (!authority.isCurrent(proof) || !actionsAllowed() || tickets.account() != account) return null
        if (session.incomingOwner(callId) != owner || !actionsAllowed() || tickets.account() != account || now() >= proof.expiresAt) return null
        return AndroidIncomingTicket(random(), action, owner, callId, "nqrb", account.principal, account.epoch, proof.expiresAt, processInstance)
            .also(tickets::put).takeIf { tickets.peek(it.capability, action) == it && actionsAllowed() && tickets.account() == account }
    }

    suspend fun consume(capability: String, action: AndroidIncomingAction, admission: () -> Boolean = { true }): AndroidIncomingReady? {
        val ticket = tickets.peek(capability, action) ?: return null
        // Only Reject is delivered by the bounded broadcast receiver. Activity Open/Answer
        // retain the original offer lifetime and the host's cancellation/admission fence.
        val lifetime = ticket.expiresAt - now()
        return withTimeoutOrNull((if (action == AndroidIncomingAction.Reject) minOf(7_000L, lifetime) else lifetime).coerceAtLeast(1)) {
            consumeTicket(ticket, capability, action, admission)
        }
    }

    private suspend fun consumeTicket(ticket: AndroidIncomingTicket, capability: String, action: AndroidIncomingAction,
        admission: () -> Boolean): AndroidIncomingReady? {
        fun current(ticket: AndroidIncomingTicket) = admission() && accountCurrent(ticket)
        if (!admission() || !actionsAllowed()) return null
        if (!current(ticket)) return null
        val proof = authority.validate(ticket.callId)
        if (!current(ticket) || proof.callId != ticket.callId || proof.application != ticket.application ||
            proof.principal != ticket.principal || now() >= proof.expiresAt) return null
        return withTimeoutOrNull((minOf(ticket.expiresAt, proof.expiresAt) - now()).coerceAtLeast(1)) {
            consumeValidatedTicket(ticket, proof, capability, action, admission)
        }
    }

    private suspend fun consumeValidatedTicket(ticket: AndroidIncomingTicket, proof: AndroidIncomingProof,
        capability: String, action: AndroidIncomingAction, admission: () -> Boolean): AndroidIncomingReady? {
        fun current(ticket: AndroidIncomingTicket) = admission() && accountCurrent(ticket) && now() < proof.expiresAt &&
            (ticket.processInstance != processInstance || isPresentedOwner?.invoke(ticket.owner) != false)
        if (!authority.isCurrent(proof) || !current(ticket)) return null
        var owner = session.incomingOwner(ticket.callId)
        if (!current(ticket)) return null
        if (ticket.processInstance == processInstance) {
            if (owner == null) {
                val pendingSnapshot = session.state.value
                val waitingStates = setOf(CallState.Idle, CallState.Rejected, CallState.Cancelled, CallState.Missed,
                    CallState.Expired, CallState.Ended, CallState.Failed)
                fun classify(snapshot: CallSessionSnapshot): IncomingCommit = when {
                    snapshot.callId == ticket.callId && snapshot.direction == CallDirection.Incoming &&
                        snapshot.state == CallState.Ringing -> IncomingCommit.ALREADY_MATCHING
                    snapshot == pendingSnapshot && snapshot.callId != ticket.callId && snapshot.state in waitingStates -> IncomingCommit.PENDING
                    else -> IncomingCommit.CONFLICT
                }
                fun waitingCurrent() = current(ticket) && now() < proof.expiresAt && isPresentedOwner?.invoke(ticket.owner) == true &&
                    tickets.peek(capability, action) == ticket
                // StateFlow observes the real shared commit from a different coroutine. Local wakes
                // only fence revocation/expiry/host loss when no state is emitted; no offer polling.
                while (owner == null) {
                    if (!waitingCurrent() || !authority.isCurrent(proof) || !waitingCurrent()) return null
                    when (classify(session.state.value)) {
                        IncomingCommit.CONFLICT -> return null
                        IncomingCommit.ALREADY_MATCHING -> {
                            // Commit may have happened between the original null owner read and
                            // the state sample. Only the public committed owner can authorize it.
                            owner = session.incomingOwner(ticket.callId)
                            if (owner != ticket.owner || !waitingCurrent() || !authority.isCurrent(proof) || !waitingCurrent()) return null
                        }
                        IncomingCommit.PENDING -> session.state.combine(flow {
                            emit(Unit)
                            while (true) { delay(100); emit(Unit) }
                        }) { state, _ -> state }.first { state ->
                            !waitingCurrent() || !authority.isCurrent(proof) || !waitingCurrent() ||
                                classify(state) != IncomingCommit.PENDING
                        }
                    }
                }
            }
            if (owner != ticket.owner) return null
            if (!authority.isCurrent(proof) || !current(ticket) || now() >= proof.expiresAt ||
                session.incomingOwner(ticket.callId) != ticket.owner || !current(ticket)) return null
            // The exact committed owner and proof precede atomic one-use consumption.
            if (tickets.consume(capability, action) != ticket || !current(ticket)) return null
        } else {
            // Restoration is restricted to genuine previous-process capabilities and an idle controller.
            if (owner != null || session.state.value.state != CallState.Idle || !noNativeOwner()) return null
            if (!authority.isCurrent(proof) || !current(ticket)) return null
            if (tickets.consume(capability, action) != ticket || !current(ticket)) return null
            if (action == AndroidIncomingAction.Reject) {
                // A cold rejection never publishes Ringing or acquires Telecom/audio/UI resources.
                fun maySend() = current(ticket) && now() < proof.expiresAt &&
                    session.state.value.state == CallState.Idle && noNativeOwner()
                if (!maySend()) return null
                authority.withAction(proof, ::maySend) { authority.reject(proof) }
                if (current(ticket)) rejected(ticket)
                return null
            }
            if (!withContext(AndroidIncomingColdAdmission({ current(ticket) },
                    { current(ticket) && authority.isCurrent(proof) && current(ticket) })) { authority.publish(proof) } || !current(ticket)) return null
            owner = session.incomingOwner(ticket.callId)
        }
        val ready = AndroidIncomingReady(ticket, owner ?: return null, proof)
        if (!isCurrent(ready) || !current(ticket)) return null
        if (action == AndroidIncomingAction.Reject) {
            // This pure phase-independent fence survives our own Ending reservation. A2 checks
            // the exact Ringing owner inside its operation mutex and the adapter checks on submit.
            fun maySend() = current(ticket) && now() < proof.expiresAt
            authority.withAction(proof, ::maySend) { session.rejectIncoming(ready.owner, ::maySend) }
            // Our own successful rejection releases the native owner. Exact-ticket cleanup
            // must still run after that teardown; it grants no further action authority.
            if (admission() && accountCurrent(ticket) && now() < proof.expiresAt) rejected(ticket)
            return null
        }
        return ready
    }

    suspend fun isCurrent(ready: AndroidIncomingReady): Boolean {
        fun current() = accountCurrent(ready.ticket) && now() < ready.proof.expiresAt && isPresentedOwner?.invoke(ready.owner) != false
        if (!current()) return false
        if (!authority.isCurrent(ready.proof) || !current()) return false
        return session.incomingOwner(ready.ticket.callId) == ready.owner && current()
    }

    suspend fun refreshReady(ready: AndroidIncomingReady): AndroidIncomingReady? {
        if (!accountCurrent(ready.ticket) || session.incomingOwner(ready.ticket.callId) != ready.owner || !accountCurrent(ready.ticket)) return null
        val proof = authority.validate(ready.ticket.callId)
        if (!accountCurrent(ready.ticket) || proof.callId != ready.ticket.callId || proof.application != ready.ticket.application ||
            proof.principal != ready.ticket.principal || now() >= proof.expiresAt) return null
        val refreshed = AndroidIncomingReady(ready.ticket, ready.owner, proof)
        return refreshed.takeIf { isCurrent(it) }
    }
}

/** Retains only an explicitly consumed capability; startup/resume itself can never create intent. */
internal class AndroidIncomingReadyDelivery(private val now: () -> Long) {
    private var ready: AndroidIncomingReady? = null
    private var host: Any? = null
    private var busy = false
    fun install(value: AndroidIncomingReady, host: Any) { this.ready = value; this.host = host }
    fun clear() { ready = null; host = null }
    fun pending() = ready != null
    suspend fun deliver(host: Any, resumed: () -> Boolean, identityReady: (AndroidIncomingTicket) -> Boolean,
        refresh: suspend (AndroidIncomingReady) -> AndroidIncomingReady?,
        dispatch: (AndroidIncomingReady) -> Boolean) {
        if (busy) return
        val original = ready ?: return
        if (this.host !== host || now() >= original.ticket.expiresAt) { clear(); return }
        if (!resumed() || !identityReady(original.ticket)) return
        busy = true
        try {
            val current = refresh(original) ?: run { if (ready === original) clear(); return }
            if (ready !== original || this.host !== host || !resumed() || now() >= current.ticket.expiresAt || !identityReady(current.ticket)) return
            if (dispatch(current) && ready === original) clear()
        } finally { busy = false }
    }
}
