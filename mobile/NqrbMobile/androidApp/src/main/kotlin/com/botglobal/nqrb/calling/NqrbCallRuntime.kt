package com.botglobal.nqrb.calling

import android.util.Log
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.identity.SessionVault
import com.botglobal.mobile.platform.voice.AndroidVoiceMediaPeerFactory
import com.botglobal.mobile.platform.voice.ManagedVoiceRoomController
import com.botglobal.mobile.platform.voice.VoiceIcePolicy
import com.botglobal.nqrb.NqrbApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class NqrbCallRuntime(
    private val application: NqrbApplication,
    apiBaseUrl: String,
    private val sessionVault: SessionVault,
    restoreSession: suspend () -> Boolean,
) {
    private val processInstance = AndroidIncomingProcessInstance.value
    @Volatile private var resumedHost: Any? = null
    private class Rendered(val callId: CallId)
    private val renderedHosts = java.util.IdentityHashMap<Any, Rendered>()
    @Volatile private var windowFocused = false
    @Volatile internal var incomingActionsAllowed: () -> Boolean = { true }
    private val unlockedView = java.util.concurrent.atomic.AtomicReference<AndroidIncomingEndTarget?>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val signaling = AndroidCallingSignaling(apiBaseUrl, sessionVault, restoreSession)
    private val voice = ManagedVoiceRoomController(
        scope = scope,
        signaling = signaling,
        mediaFactory = AndroidVoiceMediaPeerFactory(
            context = application,
            icePolicy = VoiceIcePolicy.All,
            mediaIdPrefix = "nqrb",
            logTag = "NqrbVoice",
            manageAudioRouting = false,
        ),
        logger = { message -> Log.i("NqrbVoice", message) },
        logTopologyIdentifiers = false,
    )
    val session = CallSessionController(
        scope = scope,
        signaling = signaling,
        voice = voice,
        platform = AndroidCallPlatformLifecycle(application),
        nowEpochMillis = System::currentTimeMillis,
        logger = { message -> Log.i("NqrbCalling", message) },
        requirePresentationForRingback = true,
    )

    private class Proof(val offer: AndroidCallingSignalingIncomingOffer) : AndroidIncomingProof {
        override val callId get() = offer.callId
        override val application get() = offer.applicationContext
        override val principal get() = offer.principalKey
        override val expiresAt get() = offer.expiresAtEpochMillis
    }

    private val authority = object : AndroidIncomingAuthority {
        override suspend fun validate(callId: CallId): AndroidIncomingProof {
            return Proof(signaling.validateIncoming(callId))
        }
        override suspend fun isCurrent(proof: AndroidIncomingProof) =
            proof is Proof && signaling.isCurrent(proof.offer)
        override suspend fun publish(proof: AndroidIncomingProof) =
            proof is Proof && signaling.publishValidatedIncoming(proof.offer, session)
        override suspend fun reject(proof: AndroidIncomingProof) {
            check(proof is Proof) { "incoming_proof_unavailable" }
            signaling.reject(proof.offer.callId)
        }
        override suspend fun <T> withAction(proof: AndroidIncomingProof, maySend: () -> Boolean, action: suspend () -> T): T {
            check(proof is Proof) { "incoming_proof_unavailable" }
            return signaling.withIncomingActionAuthority(proof.offer, maySend, action)
        }
    }
    private val incoming by lazy {
        AndroidIncomingActionCoordinator(session, authority, application.incomingTickets, processInstance,
            System::currentTimeMillis, { java.util.UUID.randomUUID().toString() }, { incomingActionsAllowed() },
            { !AndroidCallPlatformLifecycle.hasCurrentOwner() }, { ticket ->
                NqrbIncomingCallNotification.clear(application, ticket.owner)
                signaling.noteIncomingDismissed(ticket.callId)
            }, AndroidCallPlatformLifecycle::isOwnerCurrent)
    }
    private val answerGate by lazy {
        AndroidIncomingAnswerGate(session, authority, application.incomingTickets::account, System::currentTimeMillis,
            { ContextCompat.checkSelfPermission(application, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            { resumedHost })
    }
    private val presentationGate by lazy { AndroidIncomingPresentationGate(session) }

    internal suspend fun issueIncoming(owner: CallOwner, callId: CallId, action: AndroidIncomingAction): AndroidIncomingTicket? {
        val admission = kotlinx.coroutines.currentCoroutineContext()[AndroidIncomingColdAdmission]
        if (admission?.allowed?.invoke() == false) return null
        val ticket = incoming.issue(owner, callId, action)
        return ticket?.takeIf { admission?.allowed?.invoke() != false }
    }

    private val telecomAnswers = linkedMapOf<CallOwner, AndroidIncomingAnswerDeadline>()
    internal suspend fun answerFromTelecom(owner: CallOwner, callId: CallId) {
        val acknowledged = runAndroidIncomingTelecomAnswer(scope, { android.os.SystemClock.elapsedRealtime() },
            { session.incomingOwner(callId) == owner },
            { resumedHost != null && ContextCompat.checkSelfPermission(application, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            answer = { deadline ->
                synchronized(telecomAnswers) {
                    check(telecomAnswers.isEmpty()) { "incoming_answer_already_pending" }
                    telecomAnswers[owner] = deadline
                }
                try { answerGate.accept(callId, owner, { incomingActionsAllowed() && deadline.maySend() }, deadline::serverAccepted) }
                finally { synchronized(telecomAnswers) { telecomAnswers.remove(owner, deadline) } }
            }, handoff = { deadline ->
            val ticket = issueIncoming(owner, callId, AndroidIncomingAction.Answer)
            ticket?.let {
                // The OS remains responsible for whether this foreground handoff is lawful.
                val exact = session.incomingOwner(callId) == owner
                if (exact && deadline.maySend() && incomingActionsAllowed() && System.currentTimeMillis() < it.expiresAt &&
                    application.incomingTickets.account() == AndroidIncomingAccount(it.principal, it.accountEpoch))
                    runCatching { AndroidIncomingIntents.pending(application, it).send() }
            }
        })
        if (!acknowledged) error("call_answer_requires_foreground_permission")
    }

    internal suspend fun consumeIncoming(capability: String, action: AndroidIncomingAction, admitted: () -> Boolean = { true }): AndroidIncomingReady? =
        incoming.consume(capability, action, admitted)

    internal suspend fun incomingCurrent(ready: AndroidIncomingReady) = incoming.isCurrent(ready)
    internal suspend fun refreshIncomingReady(ready: AndroidIncomingReady) = incoming.refreshReady(ready)

    internal fun offerUnlockedView(ready: AndroidIncomingReady) {
        val account = application.incomingTickets.account() ?: return
        if (account == AndroidIncomingAccount(ready.ticket.principal, ready.ticket.accountEpoch) && AndroidCallPlatformLifecycle.isOwnerCurrent(ready.owner))
            unlockedView.set(AndroidIncomingEndTarget(ready.owner, ready.ticket.callId, account))
    }
    internal fun takeUnlockedView(): CallId? {
        val target = unlockedView.getAndSet(null) ?: return null
        return target.callId.takeIf { application.incomingTickets.account() == target.account &&
            AndroidCallPlatformLifecycle.isOwnerCurrent(target.owner) && session.state.value.callId == it }
    }

    internal suspend fun rejectIncoming(callId: CallId, owner: CallOwner, admitted: () -> Boolean = { true }) {
        val account = application.incomingTickets.account() ?: return
        val proof = authority.validate(callId)
        fun maySend() = incomingActionsAllowed() && admitted() && application.incomingTickets.account() == account &&
            proof.callId == callId && proof.application == "nqrb" && proof.principal == account.principal && System.currentTimeMillis() < proof.expiresAt
        if (!maySend() || !authority.isCurrent(proof) || !maySend() || session.incomingOwner(callId) != owner || !maySend()) return
        authority.withAction(proof, ::maySend) { session.rejectIncoming(owner, ::maySend) }
    }

    internal fun resumeHost(host: Any) { resumedHost = host; windowFocused = false }
    internal fun pauseHost(host: Any) {
        if (resumedHost === host) { resumedHost = null; windowFocused = false }
    }
    internal fun focusHost(host: Any, focused: Boolean) {
        if (resumedHost === host) {
            windowFocused = focused
            if (focused) synchronized(renderedHosts) { renderedHosts[host]?.callId }?.let { scope.launch { confirmForegroundPresentation(it) } }
        }
    }
    internal fun renderedIncoming(host: Any, callId: CallId, visible: Boolean) {
        synchronized(renderedHosts) {
            if (visible) {
                if (renderedHosts.size < 2 || renderedHosts.containsKey(host)) renderedHosts[host] = Rendered(callId)
            } else if (renderedHosts[host]?.callId == callId) renderedHosts.remove(host)
        }
        if (visible && resumedHost === host) scope.launch { confirmForegroundPresentation(callId) }
    }
    internal fun forgetHost(host: Any) { pauseHost(host); synchronized(renderedHosts) { renderedHosts.remove(host) } }

    internal suspend fun confirmForegroundPresentation(callId: CallId) {
        val host = resumedHost ?: return
        val account = application.incomingTickets.account() ?: return
        val rendered = synchronized(renderedHosts) { renderedHosts[host] } ?: return
        if (rendered.callId != callId) return
        val proof = try { authority.validate(callId) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return }
        if (proof.principal != account.principal || !authority.isCurrent(proof)) return
        val owner = session.incomingOwner(callId) ?: return
        presentationGate.confirm(owner, callId) { incomingActionsAllowed() && application.incomingTickets.account() == account &&
            System.currentTimeMillis() < proof.expiresAt && resumedHost === host && windowFocused &&
            synchronized(renderedHosts) { renderedHosts[host] } === rendered }
    }

    internal suspend fun confirmNotificationPresentation(owner: CallOwner, callId: CallId, observed: () -> Boolean) {
        presentationGate.confirm(owner, callId, observed)
    }

    /** Used by both grant-fast and delayed UI permission paths. No native Answer event bypass. */
    internal suspend fun acceptIncoming(callId: CallId, owner: CallOwner, uiCurrent: () -> Boolean) {
        try { answerGate.accept(callId, owner) { incomingActionsAllowed() && uiCurrent() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Unavailable proof cannot authorize an answer. */ }
    }
}
