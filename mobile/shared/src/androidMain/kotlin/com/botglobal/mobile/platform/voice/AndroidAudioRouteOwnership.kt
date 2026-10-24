package com.botglobal.mobile.platform.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** NQRB-only API-31+ executor for the pure ownership policy. */
class AndroidAudioRouteOwnership(
    context: Context,
    private val enabled: Boolean,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val lane = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val policy = AudioRouteOwnershipPolicy()
    private var privatePreemptor: (suspend (AudioRouteLease) -> Unit)? = null
    private var playbackPreemptor: (suspend () -> Unit)? = null

    @Volatile
    private var nativePrivateLease: NativePrivateLease? = null

    private data class NativePrivateLease(
        val owner: AudioRouteLease,
        val player: MediaPlayer,
        val earpieceId: Int,
        var preferredAccepted: Boolean = false,
        var modeApplied: Boolean = false,
        var deviceAccepted: Boolean = false,
    )

    fun setPrivatePreemptor(value: suspend (AudioRouteLease) -> Unit) {
        privatePreemptor = value
    }

    fun setPlaybackPreemptor(value: suspend () -> Unit) {
        playbackPreemptor = value
    }

    suspend fun acquirePrivate(
        owner: AudioRouteLease,
        player: MediaPlayer,
        externalOutputConnected: Boolean,
    ): Boolean = lane.withLock {
        if (!supported()) {
            Log.d(LogTag, "private acquire denied reason=unsupported")
            return@withLock false
        }
        val earpiece = audio.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        } ?: run {
            Log.d(LogTag, "private acquire denied reason=no_earpiece")
            return@withLock false
        }
        val currentDevice = audio.communicationDevice
        val safeDevice = currentDevice == null || currentDevice.type in setOf(
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
            AudioDeviceInfo.TYPE_TELEPHONY,
        )
        val safeMode = audio.mode == AudioManager.MODE_NORMAL
        val decision = policy.requestPrivate(
            owner,
            environmentSafe = safeMode && safeDevice && !externalOutputConnected,
        )
        if (!decision.accepted) {
            Log.d(
                LogTag,
                "private acquire denied reason=policy state=${policy.state::class.simpleName} " +
                    "safeMode=$safeMode safeDevice=$safeDevice external=$externalOutputConnected",
            )
            return@withLock false
        }

        val lease = NativePrivateLease(owner, player, earpiece.id)
        nativePrivateLease = lease
        try {
            lease.preferredAccepted = player.setPreferredDevice(earpiece)
            if (!lease.preferredAccepted) {
                Log.d(LogTag, "private acquire denied reason=preferred_device_rejected")
                val cleanup = cleanupPrivateLocked(lease)
                policy.privateAcquisitionFailed(owner, cleanup)
                return@withLock false
            }
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            lease.modeApplied = audio.mode == AudioManager.MODE_IN_COMMUNICATION
            if (!lease.modeApplied) {
                Log.d(LogTag, "private acquire denied reason=mode_rejected")
                val cleanup = cleanupPrivateLocked(lease)
                policy.privateAcquisitionFailed(owner, cleanup)
                return@withLock false
            }
            lease.deviceAccepted = audio.setCommunicationDevice(earpiece)
            if (!lease.deviceAccepted) {
                Log.d(LogTag, "private acquire denied reason=communication_device_rejected")
                val cleanup = cleanupPrivateLocked(lease)
                policy.privateAcquisitionFailed(owner, cleanup)
                return@withLock false
            }
            policy.privateAcquired(owner)
            true
        } catch (error: Throwable) {
            Log.w(LogTag, "private acquire failed type=${error::class.simpleName}")
            val cleanup = cleanupPrivateLocked(lease)
            policy.privateAcquisitionFailed(owner, cleanup)
            false
        }
    }

    suspend fun releasePrivate(owner: AudioRouteLease): AudioRouteCleanupResult = lane.withLock {
        val lease = nativePrivateLease
        if (lease == null || lease.owner != owner) return@withLock AudioRouteCleanupResult.Succeeded
        if (!policy.requestPrivateRelease(owner).accepted) return@withLock AudioRouteCleanupResult.Unknown
        val cleanup = cleanupPrivateLocked(lease)
        policy.privateReleased(owner, cleanup)
        cleanup
    }

    fun releasePrivateAsync(owner: AudioRouteLease) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { releasePrivate(owner) }
    }

    suspend fun reserveCall(owner: AudioRouteLease): Boolean = lane.withLock {
        if (!supported()) {
            runCatching { playbackPreemptor?.invoke() }
            return@withLock true
        }
        val decision = policy.requestCall(owner)
        if (!decision.accepted) return@withLock false
        if (decision.effects.isEmpty()) return@withLock true
        val displaced = (policy.state as? AudioRouteOwnershipState.AcquiringCall)?.displacedPrivateOwner
        if (displaced != null) {
            val lease = nativePrivateLease
            val cleanup = if (lease?.owner == displaced) cleanupPrivateLocked(lease) else AudioRouteCleanupResult.Succeeded
            policy.privateReleased(displaced, cleanup)
            if (cleanup != AudioRouteCleanupResult.Succeeded) return@withLock false
            try {
                privatePreemptor?.invoke(displaced)
            } catch (error: Throwable) {
                Log.w(LogTag, "private preemption failed type=${error::class.simpleName}")
                policy.markCleanupUnknown(displaced)
                return@withLock false
            }
        } else {
            try {
                playbackPreemptor?.invoke()
            } catch (error: Throwable) {
                Log.w(LogTag, "media preemption failed type=${error::class.simpleName}")
                policy.markCleanupUnknown(owner)
                return@withLock false
            }
        }
        policy.callAcquired(owner)
    }

    suspend fun completeCall(
        owner: AudioRouteLease,
        nativeCleanup: AudioRouteCleanupResult,
        mediaCleanup: AudioRouteCleanupResult,
    ): AudioRouteCleanupResult = lane.withLock {
        if (!supported()) return@withLock AudioRouteCleanupResult.Succeeded
        val decision = policy.completeCall(owner, nativeCleanup, mediaCleanup)
        if (decision.accepted) AudioRouteCleanupResult.Succeeded else AudioRouteCleanupResult.Unknown
    }

    fun isPrivateRouteConfirmed(owner: AudioRouteLease, player: MediaPlayer): Boolean {
        val lease = nativePrivateLease ?: return false
        if (lease.owner != owner || lease.player !== player || !lease.deviceAccepted) return false
        return runCatching { player.routedDevice?.id == lease.earpieceId }.getOrDefault(false)
    }

    fun isPrivateLeaseCurrent(owner: AudioRouteLease, player: MediaPlayer): Boolean {
        val lease = nativePrivateLease ?: return false
        if (lease.owner != owner || lease.player !== player) return false
        val modeCurrent = !lease.modeApplied || audio.mode == AudioManager.MODE_IN_COMMUNICATION
        val deviceCurrent = !lease.deviceAccepted || audio.communicationDevice?.id == lease.earpieceId
        return modeCurrent && deviceCurrent
    }

    fun ownsPrivate(owner: AudioRouteLease): Boolean = nativePrivateLease?.owner == owner

    fun isEnabled(): Boolean = supported()

    private fun cleanupPrivateLocked(lease: NativePrivateLease): AudioRouteCleanupResult {
        if (nativePrivateLease !== lease) return AudioRouteCleanupResult.Succeeded
        var cleanupAccepted = true
        if (lease.deviceAccepted) {
            runCatching {
                if (audio.communicationDevice?.id == lease.earpieceId) {
                    audio.clearCommunicationDevice()
                    if (audio.communicationDevice?.id == lease.earpieceId) {
                        Log.d(LogTag, "private communication-device cleanup pending")
                    }
                }
            }.onFailure { cleanupAccepted = false }
        }
        if (lease.modeApplied) {
            runCatching {
                if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    audio.mode = AudioManager.MODE_NORMAL
                    if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
                        Log.d(LogTag, "private mode cleanup pending")
                    }
                }
            }.onFailure { cleanupAccepted = false }
        }
        if (lease.preferredAccepted) {
            runCatching {
                if (!lease.player.setPreferredDevice(null)) {
                    Log.d(LogTag, "private preferred-device cleanup rejected; global cleanup accepted=$cleanupAccepted")
                }
            }.onFailure {
                Log.d(LogTag, "private preferred-device cleanup failed; global cleanup accepted=$cleanupAccepted")
            }
        }
        if (cleanupAccepted) nativePrivateLease = null
        return if (cleanupAccepted) AudioRouteCleanupResult.Succeeded else AudioRouteCleanupResult.Unknown
    }

    private fun supported() = enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private companion object { const val LogTag = "NqrbAudioOwnership" }
}
