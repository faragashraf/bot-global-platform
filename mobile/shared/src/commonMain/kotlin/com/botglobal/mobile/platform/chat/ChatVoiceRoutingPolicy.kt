package com.botglobal.mobile.platform.chat

internal enum class ChatVoiceOutputMode { Media, Private }

internal data class ChatVoiceRouteToken(
    val sessionGeneration: Long,
    val playerGeneration: Long,
    val origin: Any,
)

internal data class ChatVoiceRegistrationToken(
    val sessionGeneration: Long,
    val registrationGeneration: Long,
)

internal fun interface ChatVoiceMonotonicClock {
    fun nowMilliseconds(): Long
}

internal fun interface ChatVoiceScheduledTask {
    fun cancel()
}

internal fun interface ChatVoiceRoutingScheduler {
    fun schedule(delayMilliseconds: Long, callback: () -> Unit): ChatVoiceScheduledTask
}

internal interface ChatVoiceRoutingPort {
    fun position(origin: Any): Int?
    fun reload(mode: ChatVoiceOutputMode, position: Int, autoplay: Boolean)
    fun stop()
}

/** Stateful lifecycle/transition policy; a preferred output is never proof of an actual route. */
internal class ChatVoiceRoutingPolicy(
    private val port: ChatVoiceRoutingPort,
    private val stableRoutingEnabled: Boolean,
    private val clock: ChatVoiceMonotonicClock,
    private val scheduler: ChatVoiceRoutingScheduler,
) {
    private var sessionGeneration = 0L
    private var playerGeneration = 0L
    private var registrationGeneration = 0L
    private var sessionActive = false
    private var token: ChatVoiceRouteToken? = null
    private var registrationToken: ChatVoiceRegistrationToken? = null
    var mode = ChatVoiceOutputMode.Media
        private set
    var privateRouteConfirmed = false
        private set
    private var playing = false
    private var near: Boolean? = null
    private var supported = false
    private var external = false
    private var environmentKnown = false
    private var privateRefused = false
    private var transitioning = false
    private var farDeadlineMilliseconds: Long? = null
    private var farExpired = false
    private var farTask: ChatVoiceScheduledTask? = null

    fun beginPlayback() {
        stop()
        sessionActive = true
    }

    fun bind(origin: Any, output: ChatVoiceOutputMode): ChatVoiceRouteToken {
        check(sessionActive)
        mode = output
        playing = false
        transitioning = false
        privateRouteConfirmed = false
        if (!stableRoutingEnabled) {
            near = null
            supported = false
            external = false
            environmentKnown = false
            cancelFarStability()
        }
        return ChatVoiceRouteToken(sessionGeneration, ++playerGeneration, origin).also { token = it }
    }

    fun accepts(value: ChatVoiceRouteToken): Boolean =
        sessionActive && token?.sessionGeneration == value.sessionGeneration &&
            token?.playerGeneration == value.playerGeneration && token?.origin === value.origin

    fun beginRegistration(value: ChatVoiceRouteToken): ChatVoiceRegistrationToken? {
        if (!accepts(value)) return null
        invalidateRegistration()
        near = null
        supported = false
        external = false
        return ChatVoiceRegistrationToken(sessionGeneration, registrationGeneration).also { registrationToken = it }
    }

    fun accepts(value: ChatVoiceRegistrationToken): Boolean =
        sessionActive && registrationToken == value && value.sessionGeneration == sessionGeneration

    fun endRegistration(value: ChatVoiceRegistrationToken) {
        if (accepts(value)) invalidateRegistration()
    }

    fun started(value: ChatVoiceRouteToken) {
        if (!accepts(value)) return
        playing = true
        reconcile()
    }

    fun sample(
        value: ChatVoiceRegistrationToken,
        isNear: Boolean,
        isSupported: Boolean,
        hasExternalOutput: Boolean,
        call: Boolean,
    ) {
        if (!accepts(value)) return
        supported = isSupported
        external = hasExternalOutput
        environmentKnown = true
        if (call) { stop(); port.stop(); return }
        if (!stableRoutingEnabled) {
            near = isNear
            reconcile()
            return
        }
        if (isNear) {
            near = true
            cancelFarStability()
            reconcile()
        } else {
            if (near != false) {
                near = false
                startFarStability(value)
            }
            reconcile()
        }
    }

    fun environment(
        value: ChatVoiceRegistrationToken,
        isSupported: Boolean,
        hasExternalOutput: Boolean,
        call: Boolean,
    ) {
        if (!accepts(value)) return
        updateEnvironment(isSupported, hasExternalOutput, call)
    }

    fun environment(
        value: ChatVoiceRouteToken,
        isSupported: Boolean,
        hasExternalOutput: Boolean,
        call: Boolean,
    ) {
        if (!accepts(value)) return
        updateEnvironment(isSupported, hasExternalOutput, call)
    }

    fun observed(value: ChatVoiceRouteToken, routedToPrivate: Boolean) {
        if (accepts(value)) privateRouteConfirmed = mode == ChatVoiceOutputMode.Private && routedToPrivate
    }

    fun refused(value: ChatVoiceRouteToken) {
        if (!accepts(value)) return
        privateRefused = true // One private attempt per playback; no route-callback retry loop.
        transition(ChatVoiceOutputMode.Media, playing)
    }

    fun disablePrivate() { privateRefused = true }

    fun pause(value: ChatVoiceRouteToken) {
        if (!accepts(value)) return
        playing = false
        invalidateRegistration()
        transition(ChatVoiceOutputMode.Media, false)
    }

    private fun updateEnvironment(isSupported: Boolean, hasExternalOutput: Boolean, call: Boolean) {
        supported = isSupported
        external = hasExternalOutput
        environmentKnown = true
        if (call) { stop(); port.stop(); return }
        reconcile()
    }

    private fun reconcile() {
        if (!playing || transitioning || !environmentKnown) return
        val deadline = farDeadlineMilliseconds
        if (stableRoutingEnabled && near == false && deadline != null && clock.nowMilliseconds() >= deadline) {
            farExpired = true
            farDeadlineMilliseconds = null
            farTask?.cancel()
            farTask = null
        }
        val privateAllowed = supported && !external && !privateRefused
        val desired = when {
            !privateAllowed -> ChatVoiceOutputMode.Media
            near == true -> ChatVoiceOutputMode.Private
            near == false && (!stableRoutingEnabled || farExpired) -> ChatVoiceOutputMode.Media
            else -> mode
        }
        transition(desired, true)
    }

    private fun startFarStability(value: ChatVoiceRegistrationToken) {
        if (farDeadlineMilliseconds != null || farExpired) return
        farDeadlineMilliseconds = clock.nowMilliseconds() + FarStabilityMilliseconds
        scheduleFarCheck(value)
    }

    private fun scheduleFarCheck(value: ChatVoiceRegistrationToken) {
        val deadline = farDeadlineMilliseconds ?: return
        farTask?.cancel()
        farTask = scheduler.schedule((deadline - clock.nowMilliseconds()).coerceAtLeast(0L)) {
            if (!accepts(value) || near != false || farDeadlineMilliseconds != deadline) return@schedule
            val remaining = deadline - clock.nowMilliseconds()
            if (remaining > 0L) {
                scheduleFarCheck(value)
            } else {
                farTask = null
                farDeadlineMilliseconds = null
                farExpired = true
                reconcile()
            }
        }
    }

    private fun cancelFarStability() {
        farTask?.cancel()
        farTask = null
        farDeadlineMilliseconds = null
        farExpired = false
    }

    private fun invalidateRegistration() {
        registrationGeneration++
        registrationToken = null
        near = null
        supported = false
        external = false
        environmentKnown = false
        cancelFarStability()
    }

    private fun transition(desired: ChatVoiceOutputMode, autoplay: Boolean) {
        if (desired == mode || transitioning) return
        val origin = token?.origin ?: return
        val position = port.position(origin)
        if (position == null) { stop(); port.stop(); return } // No failed read may restart at zero.
        transitioning = true
        playing = false
        token = null // Reject old preparation/route/player events before replacing the player.
        privateRouteConfirmed = false
        port.reload(desired, position.coerceAtLeast(0), autoplay)
    }

    fun stop() {
        sessionGeneration++
        playerGeneration++
        sessionActive = false
        token = null
        invalidateRegistration()
        playing = false
        transitioning = false
        privateRouteConfirmed = false
        privateRefused = false
        mode = ChatVoiceOutputMode.Media
    }

    private companion object {
        const val FarStabilityMilliseconds = 750L
    }
}
