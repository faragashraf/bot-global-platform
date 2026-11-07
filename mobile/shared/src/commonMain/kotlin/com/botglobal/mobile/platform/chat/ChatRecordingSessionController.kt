package com.botglobal.mobile.platform.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun interface ChatRecordingFocus { fun abandon() }
internal interface ChatRecordingTarget { fun delete() }
internal interface ChatRecordingNative {
    suspend fun prepareAndStart()
    fun amplitude(): Int
    fun stop()
    fun release()
}

/** All calls and callbacks are confined to the adapter's main dispatcher. Only measure may do IO. */
internal interface ChatRecordingPorts {
    val profileCount: Int
    fun allowed(): Boolean
    fun now(): Long
    fun focus(onLoss: () -> Unit): ChatRecordingFocus?
    fun target(owner: ChatAccountScope, conversationId: String): ChatRecordingTarget
    fun native(target: ChatRecordingTarget, profile: Int, onLimit: () -> Unit, onError: () -> Unit): ChatRecordingNative
    suspend fun measure(target: ChatRecordingTarget, elapsed: Int, amplitudes: List<Float>,
        owner: ChatAccountScope, conversationId: String): ChatVoiceDraft?
}

/** Production lifecycle owner, shared with the deterministic native/focus/disk-port tests. */
internal class ChatRecordingSessionController(
    private val ports: ChatRecordingPorts,
    private val scope: CoroutineScope,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    private enum class Phase { Preparing, Recording, Finalizing, Closed }
    private class Attempt {
        var native: ChatRecordingNative? = null
    }
    private class FocusAttempt { var active = true }
    private class Session(val id: Long, val owner: ChatAccountScope, val conversationId: String) {
        var phase = Phase.Preparing
        var focus: ChatRecordingFocus? = null
        var focusAttempt: FocusAttempt? = null
        var target: ChatRecordingTarget? = null
        var attempt: Attempt? = null
        var job: Job? = null
        var startedAt = 0L
        var measuring = false
        val amplitudes = mutableListOf<Float>()
        var notified = false
    }
    private var sequence = 0L
    private var current: Session? = null
    // A throwing native release is not proof that the microphone is free. Retain the handle
    // and deny new acquisitions for this controller rather than overlap an unproved owner.
    private var failedRelease: ChatRecordingNative? = null
    private val mutableProgress = MutableStateFlow(ChatRecordingProgress())
    val progress = mutableProgress.asStateFlow()
    var automaticStop: (ChatVoiceDraft?) -> Unit = {}

    suspend fun start(owner: ChatAccountScope, conversationId: String): Boolean {
        if (current != null || failedRelease != null || !ports.allowed()) return false
        val session = Session(++sequence, owner, conversationId)
        // Publish Preparing before any acquisition, including focus and draft-directory creation.
        current = session
        mutableProgress.value = ChatRecordingProgress()
        try {
            val focusAttempt = FocusAttempt()
            session.focusAttempt = focusAttempt
            session.focus = ports.focus {
                if (focusAttempt.active && session.focusAttempt === focusAttempt) fail(session)
            }
            if (!owns(session) || session.focus == null) { close(session); return false }
            session.target = ports.target(owner, conversationId)
            if (!owns(session)) { close(session); return false }
            for (profile in 0 until ports.profileCount) {
                val attempt = Attempt()
                session.attempt = attempt
                try {
                    attempt.native = ports.native(checkNotNull(session.target), profile,
                        onLimit = { limit(session, attempt) }, onError = { fail(session, attempt) })
                    if (!owns(session)) { releaseAttempt(session, attempt); close(session); return false }
                    checkNotNull(attempt.native).prepareAndStart()
                    currentCoroutineContext().ensureActive()
                    if (!owns(session) || session.attempt !== attempt) {
                        releaseAttempt(session, attempt); close(session); return false
                    }
                    session.startedAt = ports.now()
                    session.phase = Phase.Recording
                    session.job = scope.launch {
                        while (isActive) {
                            delay(120)
                            if (!owns(session, attempt) || session.phase != Phase.Recording) break
                            try {
                                val level = (checkNotNull(attempt.native).amplitude() / 32767f).coerceIn(0f, 1f)
                                session.amplitudes += level
                                mutableProgress.value = ChatRecordingProgress(elapsed(session), level)
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { fail(session, attempt) }
                        }
                    }
                    return true
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    releaseAttempt(session, attempt)
                    if (!owns(session)) { close(session); return false }
                    if (failedRelease != null) { close(session); return false }
                    // The next profile owns the same private path, but never the failed native instance.
                    if (profile + 1 < ports.profileCount) session.target?.delete()
                }
            }
        } catch (cancel: CancellationException) {
            close(session)
            throw cancel
        } catch (_: Exception) {
            // Focus, directory creation/fsync and native configuration all roll back here.
            close(session)
            currentCoroutineContext().ensureActive()
        }
        close(session)
        return false
    }

    suspend fun stop(): ChatVoiceDraft? {
        val session = current ?: return null
        return finish(session, automatic = false)
    }

    fun cancel() { current?.let(::close) }

    private suspend fun finish(session: Session, automatic: Boolean): ChatVoiceDraft? {
        if (!owns(session) || session.phase != Phase.Recording) return null
        // Main-confined atomic claim; no lock is held over the minimum-duration wait or disk IO.
        session.phase = Phase.Finalizing
        session.job?.cancel(); session.job = null
        val amplitudes = session.amplitudes.toList()
        try {
            val before = elapsed(session)
            if (before < 700) wait(700L - before)
            currentCoroutineContext().ensureActive()
            if (!owns(session)) return null
            val elapsed = elapsed(session)
            val attempt = session.attempt ?: return null
            // Detach before native stop/release, so reentrant native callbacks cannot finalize twice.
            session.attempt = null
            val native = attempt.native
            attempt.native = null
            try { native?.stop() } finally { releaseNative(native) }
            if (failedRelease != null) throw IllegalStateException("native release unproved")
            abandon(session)
            if (!owns(session)) return null
            val target = session.target ?: return null
            // Cancellation may detach the session while disk IO is still using this path.
            // Retain its private target until IO returns; a late fsync must not recreate a deleted file.
            session.measuring = true
            val draft = try {
                ports.measure(target, elapsed, amplitudes, session.owner, session.conversationId)
            } finally { session.measuring = false }
            currentCoroutineContext().ensureActive()
            if (!owns(session)) return null
            if (draft != null) session.target = null // Ownership transfers only at this non-suspending commit.
            close(session)
            if (automatic) notify(session, draft)
            return draft
        } catch (cancel: CancellationException) {
            close(session)
            throw cancel
        } catch (_: Exception) {
            val wasCurrent = owns(session)
            close(session)
            currentCoroutineContext().ensureActive()
            if (automatic && wasCurrent) notify(session, null)
            return null
        } finally {
            // Obsolete completions dispose only their own untransferred resources.
            close(session)
        }
    }

    private fun limit(session: Session, attempt: Attempt) {
        if (!owns(session, attempt) || session.phase != Phase.Recording) return
        scope.launch { if (owns(session, attempt)) finish(session, automatic = true) }
    }

    private fun fail(session: Session, attempt: Attempt? = null) {
        if (!owns(session) || (attempt != null && !owns(session, attempt))) return
        close(session)
        notify(session, null)
    }

    private fun notify(session: Session, draft: ChatVoiceDraft?) {
        if (session.notified) return
        session.notified = true
        automaticStop(draft)
    }

    private fun elapsed(session: Session) = (ports.now() - session.startedAt).coerceIn(0L, 300_000L).toInt()
    private fun owns(session: Session) = current === session && session.phase != Phase.Closed
    private fun owns(session: Session, attempt: Attempt) = owns(session) && session.attempt === attempt && attempt.native != null

    private fun releaseAttempt(session: Session, attempt: Attempt) {
        if (session.attempt === attempt) session.attempt = null
        val native = attempt.native
        attempt.native = null
        releaseNative(native)
    }

    private fun releaseNative(native: ChatRecordingNative?) {
        if (native != null) {
            try { native.release() }
            catch (_: Exception) { failedRelease = native }
        }
    }

    private fun abandon(session: Session) {
        session.focusAttempt?.active = false
        session.focusAttempt = null
        val focus = session.focus
        session.focus = null
        runCatching { focus?.abandon() }
    }

    private fun close(session: Session) {
        session.phase = Phase.Closed
        session.job?.cancel(); session.job = null
        val attempt = session.attempt
        session.attempt = null
        if (attempt != null) {
            val native = attempt.native
            attempt.native = null
            runCatching { native?.stop() }
            releaseNative(native)
        }
        abandon(session)
        if (!session.measuring) {
            val target = session.target
            session.target = null
            runCatching { target?.delete() }
        }
        // Keep the old session installed until its microphone has actually been released.
        if (current === session) {
            current = null
            mutableProgress.value = ChatRecordingProgress()
        }
    }
}
