package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.calling.CallSessionController
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.botglobal.mobile.platform.device.PermissionController
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.device.PermissionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

internal data class AndroidIncomingHostAttempt(val nonce: Long, val target: AndroidIncomingReady,
    val requesting: Boolean = false, val admitted: Boolean = false)

/** UI callbacks capture the displayed owner before any coroutine can suspend or be queued. */
internal class AndroidIncomingMediaControls(
    private val scope: CoroutineScope,
    private val session: CallSessionController,
    private val current: (AndroidIncomingReady) -> Boolean,
) {
    fun mute(ready: AndroidIncomingReady, muted: Boolean) {
        if (current(ready)) scope.launch { session.setMuted(ready.owner, muted) }
    }
    fun route(ready: AndroidIncomingReady, route: com.botglobal.mobile.platform.calling.CallAudioRoute) {
        if (current(ready)) scope.launch { session.requestRoute(ready.owner, route) }
    }
}

/** Call-only host state. Every callback closes over its displayed immutable attempt. */
internal class AndroidIncomingHostActions(
    private val scope: CoroutineScope,
    private val permissions: PermissionController,
    private val resumed: StateFlow<Boolean>,
    private val current: (AndroidIncomingReady) -> Boolean,
    private val accept: suspend (AndroidIncomingReady, () -> Boolean) -> Unit,
) {
    val attempt = MutableStateFlow<AndroidIncomingHostAttempt?>(null)
    val explanation = MutableStateFlow<Long?>(null)
    val blocked = MutableStateFlow(false)
    private var serial = 0L
    fun stop() { attempt.value = null; explanation.value = null; blocked.value = false }
    private fun valid(value: AndroidIncomingHostAttempt) = attempt.value == value && current(value.target)
    fun answer(target: AndroidIncomingReady) {
        if (!current(target)) return
        val value = AndroidIncomingHostAttempt(++serial, target)
        attempt.value = value; explanation.value = null; blocked.value = false
        scope.launch {
            val permission = permissions.state(PermissionKind.Microphone)
            if (!valid(value)) return@launch
            when (permission) {
                PermissionState.Granted -> dispatch(value)
                PermissionState.Unknown, PermissionState.Denied -> explanation.value = value.nonce
                else -> { attempt.value = null; blocked.value = true }
            }
        }
    }
    fun cancel(nonce: Long) {
        if (attempt.value?.nonce == nonce) stop()
    }
    fun continueAttempt(nonce: Long) {
        val shown = attempt.value?.takeIf { it.nonce == nonce && !it.requesting && valid(it) } ?: return
        val requesting = shown.copy(requesting = true)
        if (!attempt.compareAndSet(shown, requesting)) return
        explanation.value = null
        scope.launch {
            val result = permissions.requestAfterExplanation(PermissionKind.Microphone)
            if (!valid(requesting)) return@launch
            if (result == PermissionState.Granted) dispatch(requesting)
            else { attempt.compareAndSet(requesting, null); blocked.value = true }
        }
    }
    private suspend fun dispatch(value: AndroidIncomingHostAttempt) {
        // An original explicit result alone may wait through the permission overlay's pause.
        combine(resumed, attempt) { foreground, pending -> foreground || pending != value }.first { it }
        if (!valid(value) || !resumed.value) return
        if (permissions.state(PermissionKind.Microphone) != PermissionState.Granted || !valid(value) || !resumed.value) return
        val admitted = value.copy(admitted = true)
        if (!attempt.compareAndSet(value, admitted)) return
        try { accept(value.target) { valid(admitted) && resumed.value } }
        finally { attempt.compareAndSet(admitted, null) }
    }
}

/** Only actual denial callbacks contribute evidence. One-time grants and launch failures reset it. */
internal class AndroidIncomingPermissionHistory(private val read: () -> Int, private val write: (Int) -> Unit) {
    fun state(granted: Boolean, rationale: Boolean): PermissionState {
        if (granted) { write(0); return PermissionState.Granted }
        return if (read() >= 2 && !rationale) PermissionState.PermanentlyDenied else PermissionState.Unknown
    }
    fun outcome(granted: Boolean, rationale: Boolean): PermissionState {
        if (granted) { write(0); return PermissionState.Granted }
        val denials = (read() + 1).coerceAtMost(2); write(denials)
        return if (denials >= 2 && !rationale) PermissionState.PermanentlyDenied else PermissionState.Denied
    }
    fun launchFailed() = write(0)
}

internal data class AndroidIncomingEndTarget(val owner: CallOwner, val callId: CallId, val account: AndroidIncomingAccount)

/** Process-local, single live slot. Redrawing cannot invalidate the already displayed End. */
internal class AndroidIncomingEndCapabilities(private val random: () -> String) {
    private var target: AndroidIncomingEndTarget? = null
    private var capability: String? = null
    private var consumed = false
    @Synchronized fun issue(value: AndroidIncomingEndTarget): String {
        if (target != value) { target = value; capability = random(); consumed = false }
        return requireNotNull(capability)
    }
    @Synchronized fun consume(value: String?, current: AndroidIncomingEndTarget?): AndroidIncomingEndTarget? {
        if (value == null || value != capability || current == null || target != current || consumed) return null
        consumed = true
        return current
    }
    @Synchronized fun clear() { target = null; capability = null; consumed = false }
}

/** Timer is an application sibling, never a child waiting for uncooperative native cleanup. */
internal fun startAndroidIncomingReceiverWork(
    scope: CoroutineScope,
    finish: () -> Unit,
    timeoutMillis: Long = 7_000,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
    action: suspend (admitted: () -> Boolean) -> Unit,
): Job {
    val sealed = AtomicBoolean(false)
    val finished = AtomicBoolean(false)
    val deadline = now() + timeoutMillis
    fun admitted() = !sealed.get() && now() < deadline
    fun finishOnce() { if (finished.compareAndSet(false, true)) finish() }
    val timer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try { delay(timeoutMillis) }
        finally { sealed.set(true); finishOnce() }
    }
    val worker = try {
        scope.launch {
            try { if (admitted()) action(::admitted) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* No target fallback. */ }
            finally { sealed.set(true); finishOnce(); timer.cancel() }
        }
    } catch (failure: Throwable) {
        sealed.set(true); finishOnce(); timer.cancel(); throw failure
    }
    worker.invokeOnCompletion { sealed.set(true); finishOnce(); timer.cancel() }
    return worker
}

/** Server ACK, rather than media setup, wins this one monotonic deadline. */
internal class AndroidIncomingAnswerDeadline(private val now: () -> Long, timeoutMillis: Long = 2_000) {
    private enum class State { Pending, Accepted, Expired }
    private val state = AtomicReference(State.Pending)
    private val deadline = now() + timeoutMillis
    val result = CompletableDeferred<Boolean>()
    fun remainingMillis() = (deadline - now()).coerceAtLeast(0)
    fun maySend(): Boolean {
        if (state.get() == State.Pending && now() >= deadline) expire()
        return state.get() == State.Pending
    }
    fun serverAccepted(): Boolean {
        if (now() >= deadline) expire()
        val accepted = state.compareAndSet(State.Pending, State.Accepted)
        if (accepted) result.complete(true)
        return accepted
    }
    fun expire() {
        if (state.compareAndSet(State.Pending, State.Expired)) result.complete(false)
    }
    fun failed() = expire()
    fun accepted() = state.get() == State.Accepted
}

/** The budget starts at entry, ahead of owner-lock and proof awaits, including handoff paths. */
internal suspend fun runAndroidIncomingTelecomAnswer(
    scope: CoroutineScope,
    now: () -> Long,
    exactOwner: suspend () -> Boolean,
    foregroundPermission: () -> Boolean,
    answer: suspend (AndroidIncomingAnswerDeadline) -> Unit,
    handoff: suspend (AndroidIncomingAnswerDeadline) -> Unit,
): Boolean {
    val deadline = AndroidIncomingAnswerDeadline(now)
    val timer = scope.launch { delay(deadline.remainingMillis()); deadline.expire() }
    try {
        if (withTimeoutOrNull(deadline.remainingMillis()) { exactOwner() } != true || !deadline.maySend()) return false
        if (foregroundPermission()) {
            // This application child owns RPC/media, rather than the bounded Telecom callback.
            scope.launch {
                try { answer(deadline) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { }
                finally { deadline.failed() }
            }
            withTimeoutOrNull(deadline.remainingMillis()) { deadline.result.await() }
            if (!deadline.accepted()) deadline.expire()
            return deadline.accepted()
        }
        withTimeoutOrNull(deadline.remainingMillis()) { if (deadline.maySend()) handoff(deadline) }
        return false // Handoff is never a server ACK.
    } finally { timer.cancel(); if (!deadline.accepted()) deadline.expire() }
}

internal class AndroidIncomingAnswerGate(
    private val session: CallSessionController,
    private val authority: AndroidIncomingAuthority,
    private val account: () -> AndroidIncomingAccount?,
    private val now: () -> Long,
    private val microphoneGranted: () -> Boolean,
    private val resumedHost: () -> Any?,
) {
    suspend fun accept(callId: CallId, owner: CallOwner, uiCurrent: () -> Boolean) = accept(callId, owner, uiCurrent, { true })
    suspend fun accept(callId: CallId, owner: CallOwner, uiCurrent: () -> Boolean,
        onServerAccepted: () -> Boolean) {
        val host = resumedHost() ?: return
        val original = account() ?: return
        fun permitted() = resumedHost() === host && microphoneGranted() && uiCurrent() && account() == original
        if (!permitted()) return
        val proof = authority.validate(callId)
        fun maySend() = permitted() && proof.callId == callId && proof.principal == original.principal &&
            proof.application == "nqrb" && now() < proof.expiresAt
        if (!maySend()) return
        if (session.incomingOwner(callId) != owner || !maySend()) return
        if (!authority.isCurrent(proof) || !maySend()) return
        authority.withAction(proof, ::maySend) {
            session.acceptIncoming(owner, ::maySend) { maySend() && onServerAccepted() }
        }
    }
}

internal class AndroidIncomingPresentationGate(private val session: CallSessionController) {
    suspend fun confirm(owner: CallOwner, callId: CallId, observed: () -> Boolean) {
        if (session.incomingOwner(callId) == owner && observed()) session.confirmIncomingPresented(callId)
    }
}

internal data class AndroidIncomingNotificationRecord(val owner: CallOwner, val callId: CallId,
    val account: AndroidIncomingAccount, val expiresAt: Long, val process: String)

/** Persist before notify; cancel exact records before forgetting, so a crash can retry cleanup. */
internal class AndroidIncomingNotificationLedger(
    private val records: () -> List<AndroidIncomingNotificationRecord>,
    private val forget: (AndroidIncomingNotificationRecord) -> Unit,
    private val cancel: (AndroidIncomingNotificationRecord) -> Unit,
) {
    fun reconcile(account: AndroidIncomingAccount?, now: Long) {
        records().filter { it.account != account || it.expiresAt <= now }.forEach { cancel(it); forget(it) }
    }
    fun adopt(record: AndroidIncomingNotificationRecord) {
        records().filter { it.callId == record.callId && it.owner != record.owner }.forEach { cancel(it); forget(it) }
    }
    fun revoke() { records().forEach { cancel(it); forget(it) } }
    fun clear(owner: CallOwner) { records().filter { it.owner == owner }.forEach { cancel(it); forget(it) } }
}

/** Bounded post-commit observation; notify() and Telecom readiness never count as evidence. */
internal suspend fun observeAndroidIncomingPresentation(
    now: () -> Long,
    expiresAt: Long,
    authorized: () -> Boolean,
    usable: () -> Boolean,
    exactCommittedOwner: suspend () -> Boolean,
    observed: () -> Boolean,
    confirm: suspend () -> Unit,
    attempts: Int = 20,
    intervalMillis: Long = 150,
) {
    // Telecom can hold provisional presentation for five seconds. Polling's bounded observation
    // window begins only after the actual shared Ringing commit, never at notify().
    while (authorized() && usable() && now() < expiresAt) {
        if (exactCommittedOwner()) break
        delay(intervalMillis)
    }
    repeat(attempts) {
        if (!authorized() || !usable() || now() >= expiresAt) return
        if (exactCommittedOwner() && authorized() && usable() && now() < expiresAt && observed()) {
            confirm()
            return
        }
        delay(intervalMillis)
    }
}
