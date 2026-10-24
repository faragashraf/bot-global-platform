package com.botglobal.mobile.platform.voice

/** Opaque identity for one app-owned audio-routing obligation. */
data class AudioRouteLease(val value: String) {
    init { require(value.isNotBlank()) }
}

enum class AudioRouteCleanupResult { Succeeded, Unknown }

sealed interface AudioRouteOwnershipState {
    data object Idle : AudioRouteOwnershipState
    data class AcquiringPrivate(val owner: AudioRouteLease) : AudioRouteOwnershipState
    data class Private(val owner: AudioRouteLease) : AudioRouteOwnershipState
    data class AcquiringCall(
        val owner: AudioRouteLease,
        val displacedPrivateOwner: AudioRouteLease? = null,
    ) : AudioRouteOwnershipState
    data class Call(val owner: AudioRouteLease) : AudioRouteOwnershipState
    data class PendingCallCleanup(
        val owner: AudioRouteLease,
        val nativeCleanup: AudioRouteCleanupResult = AudioRouteCleanupResult.Unknown,
        val mediaCleanup: AudioRouteCleanupResult = AudioRouteCleanupResult.Unknown,
    ) : AudioRouteOwnershipState
    data class CleanupUnknown(val owner: AudioRouteLease) : AudioRouteOwnershipState
}

sealed interface AudioRouteOwnershipEffect {
    val owner: AudioRouteLease
    data class AcquirePrivate(override val owner: AudioRouteLease) : AudioRouteOwnershipEffect
    data class ReleasePrivate(override val owner: AudioRouteLease) : AudioRouteOwnershipEffect
    data class ReserveCall(override val owner: AudioRouteLease) : AudioRouteOwnershipEffect
    data class ReleaseCall(override val owner: AudioRouteLease) : AudioRouteOwnershipEffect
}

data class AudioRouteOwnershipDecision(
    val accepted: Boolean,
    val effects: List<AudioRouteOwnershipEffect> = emptyList(),
)

/**
 * Pure owner-fenced policy. Platform effects are deliberately explicit: accepting a request is
 * not proof that mode/device cleanup succeeded.
 */
class AudioRouteOwnershipPolicy {
    var state: AudioRouteOwnershipState = AudioRouteOwnershipState.Idle
        private set

    fun requestPrivate(owner: AudioRouteLease, environmentSafe: Boolean): AudioRouteOwnershipDecision {
        if (!environmentSafe || state != AudioRouteOwnershipState.Idle) return AudioRouteOwnershipDecision(false)
        state = AudioRouteOwnershipState.AcquiringPrivate(owner)
        return AudioRouteOwnershipDecision(true, listOf(AudioRouteOwnershipEffect.AcquirePrivate(owner)))
    }

    fun privateAcquired(owner: AudioRouteLease): Boolean {
        if (state != AudioRouteOwnershipState.AcquiringPrivate(owner)) return false
        state = AudioRouteOwnershipState.Private(owner)
        return true
    }

    fun privateAcquisitionFailed(owner: AudioRouteLease, cleanup: AudioRouteCleanupResult): Boolean {
        if (state != AudioRouteOwnershipState.AcquiringPrivate(owner)) return false
        state = if (cleanup == AudioRouteCleanupResult.Succeeded) {
            AudioRouteOwnershipState.Idle
        } else {
            AudioRouteOwnershipState.CleanupUnknown(owner)
        }
        return true
    }

    fun requestPrivateRelease(owner: AudioRouteLease): AudioRouteOwnershipDecision =
        if (state == AudioRouteOwnershipState.Private(owner)) {
            AudioRouteOwnershipDecision(true, listOf(AudioRouteOwnershipEffect.ReleasePrivate(owner)))
        } else {
            AudioRouteOwnershipDecision(false)
        }

    fun requestCall(owner: AudioRouteLease): AudioRouteOwnershipDecision = when (val current = state) {
        AudioRouteOwnershipState.Idle -> {
            state = AudioRouteOwnershipState.AcquiringCall(owner)
            AudioRouteOwnershipDecision(true, listOf(AudioRouteOwnershipEffect.ReserveCall(owner)))
        }
        is AudioRouteOwnershipState.Private -> {
            state = AudioRouteOwnershipState.AcquiringCall(owner, current.owner)
            AudioRouteOwnershipDecision(
                true,
                listOf(
                    AudioRouteOwnershipEffect.ReleasePrivate(current.owner),
                    AudioRouteOwnershipEffect.ReserveCall(owner),
                ),
            )
        }
        is AudioRouteOwnershipState.AcquiringCall -> AudioRouteOwnershipDecision(current.owner == owner)
        is AudioRouteOwnershipState.Call -> AudioRouteOwnershipDecision(current.owner == owner)
        else -> AudioRouteOwnershipDecision(false)
    }

    fun callAcquired(owner: AudioRouteLease): Boolean {
        val current = state as? AudioRouteOwnershipState.AcquiringCall ?: return false
        if (current.owner != owner) return false
        state = AudioRouteOwnershipState.Call(owner)
        return true
    }

    fun privateReleased(owner: AudioRouteLease, cleanup: AudioRouteCleanupResult): Boolean {
        val current = state
        return when {
            current == AudioRouteOwnershipState.Private(owner) -> {
                state = if (cleanup == AudioRouteCleanupResult.Succeeded) {
                    AudioRouteOwnershipState.Idle
                } else AudioRouteOwnershipState.CleanupUnknown(owner)
                true
            }
            current is AudioRouteOwnershipState.AcquiringCall && current.displacedPrivateOwner == owner -> {
                if (cleanup == AudioRouteCleanupResult.Unknown) {
                    state = AudioRouteOwnershipState.CleanupUnknown(owner)
                }
                true
            }
            else -> false
        }
    }

    fun completeCall(
        owner: AudioRouteLease,
        nativeCleanup: AudioRouteCleanupResult,
        mediaCleanup: AudioRouteCleanupResult,
    ): AudioRouteOwnershipDecision {
        val pending = when (val current = state) {
            is AudioRouteOwnershipState.Call -> {
                if (current.owner != owner) return AudioRouteOwnershipDecision(false)
                AudioRouteOwnershipState.PendingCallCleanup(owner)
            }
            is AudioRouteOwnershipState.AcquiringCall -> {
                if (current.owner != owner) return AudioRouteOwnershipDecision(false)
                AudioRouteOwnershipState.PendingCallCleanup(owner)
            }
            is AudioRouteOwnershipState.PendingCallCleanup -> {
                if (current.owner != owner) return AudioRouteOwnershipDecision(false)
                current
            }
            else -> return AudioRouteOwnershipDecision(false)
        }
        val merged = pending.copy(
            nativeCleanup = if (nativeCleanup == AudioRouteCleanupResult.Succeeded) {
                AudioRouteCleanupResult.Succeeded
            } else pending.nativeCleanup,
            mediaCleanup = if (mediaCleanup == AudioRouteCleanupResult.Succeeded) {
                AudioRouteCleanupResult.Succeeded
            } else pending.mediaCleanup,
        )
        if (merged.nativeCleanup != AudioRouteCleanupResult.Succeeded ||
            merged.mediaCleanup != AudioRouteCleanupResult.Succeeded
        ) {
            state = merged
            return AudioRouteOwnershipDecision(false)
        }
        state = AudioRouteOwnershipState.Idle
        return AudioRouteOwnershipDecision(true, listOf(AudioRouteOwnershipEffect.ReleaseCall(owner)))
    }

    fun markCleanupUnknown(owner: AudioRouteLease): Boolean {
        val belongs = when (val current = state) {
            is AudioRouteOwnershipState.AcquiringPrivate -> current.owner == owner
            is AudioRouteOwnershipState.Private -> current.owner == owner
            is AudioRouteOwnershipState.AcquiringCall -> current.owner == owner || current.displacedPrivateOwner == owner
            is AudioRouteOwnershipState.Call -> current.owner == owner
            is AudioRouteOwnershipState.PendingCallCleanup -> current.owner == owner
            is AudioRouteOwnershipState.CleanupUnknown -> current.owner == owner
            AudioRouteOwnershipState.Idle -> false
        }
        if (belongs) state = AudioRouteOwnershipState.CleanupUnknown(owner)
        return belongs
    }
}
