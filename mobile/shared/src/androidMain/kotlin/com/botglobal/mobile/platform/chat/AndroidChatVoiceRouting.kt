package com.botglobal.mobile.platform.chat

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.botglobal.mobile.platform.voice.AndroidAudioRouteOwnership
import com.botglobal.mobile.platform.voice.AudioRouteLease

/** Per-player routing plus the optional NQRB-owned API-31 communication lease. */
internal class AndroidChatVoiceRouting(
    context: Context,
    private val enabled: Boolean,
    private val calls: ChatActiveCallGuard,
    port: ChatVoiceRoutingPort,
    private val ownership: AndroidAudioRouteOwnership? = null,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val proximity = sensors?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val handler = Handler(Looper.getMainLooper())
    private val persistentRegistration = enabled && Build.VERSION.SDK_INT >= 31
    private val policy = ChatVoiceRoutingPolicy(
        port = port,
        stableRoutingEnabled = persistentRegistration,
        clock = ChatVoiceMonotonicClock { SystemClock.elapsedRealtime() },
        scheduler = ChatVoiceRoutingScheduler { delayMilliseconds, callback ->
            val runnable = Runnable { callback() }
            handler.postDelayed(runnable, delayMilliseconds)
            ChatVoiceScheduledTask { handler.removeCallbacks(runnable) }
        },
    )
    private var registration: Registration? = null
    private var playerRegistration: PlayerRegistration? = null
    private var token: ChatVoiceRouteToken? = null
    private var privateDeviceId: Int? = null
    private var routeTimeout: Runnable? = null
    private var ownershipLease: AudioRouteLease? = null

    private class Registration(
        val token: ChatVoiceRegistrationToken,
        val sensor: SensorEventListener,
        val devices: AudioDeviceCallback,
    )

    private class PlayerRegistration(
        val token: ChatVoiceRouteToken,
        val routing: AudioRouting.OnRoutingChangedListener,
    )

    fun beginPlayback() {
        detachPlayerCallbacks()
        detachRegistration()
        token = null
        privateDeviceId = null
        ownershipLease?.let { ownership?.releasePrivateAsync(it) }
        ownershipLease = null
        policy.beginPlayback()
    }

    fun attach(active: MediaPlayer, mode: ChatVoiceOutputMode): ChatVoiceRouteToken {
        detachPlayerCallbacks()
        if (!persistentRegistration) detachRegistration()
        privateDeviceId = null
        if (enabled) Log.d("ChatVoiceRouting", "mode=$mode preference=${if (mode == ChatVoiceOutputMode.Media) "default" else "pending"}")
        return policy.bind(active, mode).also { token = it }
    }

    fun accepts(value: ChatVoiceRouteToken) = policy.accepts(value)

    /** Called before prepare. API 24–27 and absent hardware keep the entire feature disabled. */
    suspend fun configurePrivate(active: MediaPlayer): Boolean {
        if (!supported() || calls.isCallActive() || externalOutputConnected()) return false
        val routeOwner = token?.let {
            AudioRouteLease("chat-${it.sessionGeneration}-${it.playerGeneration}")
        } ?: return false
        ownership?.takeIf { it.isEnabled() }?.let { coordinator ->
            return coordinator.acquirePrivate(routeOwner, active, externalOutputConnected()).also { acquired ->
                if (acquired) ownershipLease = routeOwner
                Log.d("ChatVoiceRouting", "private_ownership_acquired=$acquired")
            }
        }
        if (Build.VERSION.SDK_INT < 28) return false
        val device = earpiece() ?: return false
        return runCatching { active.setPreferredDevice(device) }.getOrDefault(false).also {
            Log.d("ChatVoiceRouting", "private_preference_accepted=$it")
            if (it) privateDeviceId = device.id
        }
    }

    fun onPlaying(value: ChatVoiceRouteToken) {
        if (!policy.accepts(value)) return
        detachPlayerCallbacks()
        policy.started(value)
        if (!policy.accepts(value)) return
        if (calls.isCallActive()) { policy.environment(value, false, false, true); return }
        val available = supported()
        val external = externalOutputConnected()
        if (!available || (policy.mode == ChatVoiceOutputMode.Private && external)) {
            policy.environment(value, available, external, false)
            return
        }
        if (registration == null && !attachRegistration(value)) {
            policy.refused(value)
            return
        }
        if (!policy.accepts(value) || !attachPlayerCallback(value)) return
        if (policy.mode == ChatVoiceOutputMode.Private) {
            observe(value)
            // A preferred-device hint is not acceptance. Allow one bounded hardware observation.
            val timeout = Runnable {
                if (policy.accepts(value) && token == value) {
                    observe(value)
                    if (!policy.privateRouteConfirmed) {
                        Log.d("ChatVoiceRouting", "private_route_unconfirmed media_fallback")
                        policy.refused(value)
                    }
                }
            }
            routeTimeout = timeout
            handler.postDelayed(timeout, 1_000)
        }
    }

    fun onPaused(value: ChatVoiceRouteToken) {
        if (!policy.accepts(value)) return
        detachPlayerCallbacks()
        detachRegistration()
        ownershipLease?.let { ownership?.releasePrivateAsync(it) }
        ownershipLease = null
        policy.pause(value)
    }

    fun refused(value: ChatVoiceRouteToken) = policy.refused(value)
    fun disablePrivate() = policy.disablePrivate()

    fun detachForReplacement() {
        detachPlayerCallbacks()
        if (!persistentRegistration) detachRegistration()
        ownershipLease?.let { ownership?.releasePrivateAsync(it) }
        ownershipLease = null
        token = null
    }

    fun release() {
        detachPlayerCallbacks()
        detachRegistration()
        token = null
        privateDeviceId = null
        ownershipLease?.let { ownership?.releasePrivateAsync(it) }
        ownershipLease = null
        policy.stop()
        // The owning player is released by AndroidChatVoicePlayer. No other audio actor is touched.
    }

    private fun supported() = enabled && Build.VERSION.SDK_INT >= 28 && proximity != null && earpiece() != null

    private fun attachRegistration(value: ChatVoiceRouteToken): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val registrationToken = policy.beginRegistration(value) ?: return false
        val registeredAfter = SystemClock.elapsedRealtimeNanos()
        lateinit var current: Registration
        fun valid() = registration === current && policy.accepts(registrationToken)
        val sensor = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!valid() || event.timestamp < registeredAfter || event.values.isEmpty()) return
                policy.sample(
                    registrationToken,
                    event.values[0] < (proximity?.maximumRange ?: return),
                    supported(),
                    externalOutputConnected(),
                    calls.isCallActive(),
                )
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (valid()) environment(registrationToken)
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (valid()) environment(registrationToken)
            }
        }
        current = Registration(registrationToken, sensor, devices)
        registration = current
        val sensorRegistered = runCatching {
            sensors?.registerListener(sensor, proximity, SensorManager.SENSOR_DELAY_NORMAL, handler) == true
        }.getOrDefault(false)
        val devicesRegistered = sensorRegistered && runCatching {
            audio.registerAudioDeviceCallback(devices, handler)
            true
        }.getOrDefault(false)
        if (!devicesRegistered) detachRegistration()
        return devicesRegistered
    }

    private fun attachPlayerCallback(value: ChatVoiceRouteToken): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val origin = value.origin as MediaPlayer
        lateinit var current: PlayerRegistration
        fun valid() = playerRegistration === current && policy.accepts(value) && token == value
        val routing = AudioRouting.OnRoutingChangedListener { source ->
            if (valid() && source === origin) {
                val wasConfirmed = policy.privateRouteConfirmed
                observe(value)
                // Only environmental changes trigger a transition, never repeat a preferred request.
                if (externalOutputConnected() || calls.isCallActive()) {
                    policy.environment(value, supported(), externalOutputConnected(), calls.isCallActive())
                } else if (wasConfirmed && !policy.privateRouteConfirmed) {
                    policy.refused(value)
                }
            }
        }
        current = PlayerRegistration(value, routing)
        playerRegistration = current
        val attached = runCatching {
            origin.addOnRoutingChangedListener(routing, handler)
            true
        }.getOrDefault(false)
        if (!attached) {
            detachPlayerCallbacks()
            if (!persistentRegistration) detachRegistration()
            policy.refused(value)
        }
        return attached
    }

    private fun environment(value: ChatVoiceRegistrationToken) =
        policy.environment(value, supported(), externalOutputConnected(), calls.isCallActive())

    private fun observe(value: ChatVoiceRouteToken) {
        if (Build.VERSION.SDK_INT < 28 || !policy.accepts(value)) return
        val active = value.origin as MediaPlayer
        ownershipLease?.let { lease ->
            if (ownership?.isPrivateLeaseCurrent(lease, active) == false) {
                ownership.releasePrivateAsync(lease)
                ownershipLease = null
                policy.refused(value)
                return
            }
        }
        val confirmed = ownershipLease?.let { ownership?.isPrivateRouteConfirmed(it, active) }
            ?: run {
                val routedId = runCatching { active.routedDevice?.id }.getOrNull()
                privateDeviceId != null && routedId == privateDeviceId
            }
        if (confirmed != policy.privateRouteConfirmed) Log.d("ChatVoiceRouting", "private_route_observed=$confirmed")
        policy.observed(value, confirmed)
    }

    private fun detachPlayerCallbacks() {
        routeTimeout?.let(handler::removeCallbacks)
        routeTimeout = null
        val old = playerRegistration ?: return
        playerRegistration = null // Invalidate this player's callback before removing it.
        if (Build.VERSION.SDK_INT >= 28) {
            runCatching { (old.token.origin as MediaPlayer).removeOnRoutingChangedListener(old.routing) }
        }
    }

    private fun detachRegistration() {
        val old = registration ?: return
        registration = null // Invalidate this logical registration before unregistering either listener.
        policy.endRegistration(old.token)
        runCatching { sensors?.unregisterListener(old.sensor) }
        runCatching { audio.unregisterAudioDeviceCallback(old.devices) }
    }

    private fun outputs(): List<AudioDeviceInfo> = runCatching {
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(AudioDeviceInfo::isSink)
    }.getOrDefault(emptyList())
    private fun earpiece() = outputs().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
    private fun externalOutputConnected() = outputs().any {
        it.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE && it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
            it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE && it.type != AudioDeviceInfo.TYPE_TELEPHONY
    }

    fun owns(owner: AudioRouteLease): Boolean = ownershipLease == owner

    fun revokeFromCoordinator(owner: AudioRouteLease): Boolean {
        if (ownershipLease != owner) return false
        detachPlayerCallbacks()
        detachRegistration()
        ownershipLease = null
        token = null
        policy.stop()
        return true
    }
}
