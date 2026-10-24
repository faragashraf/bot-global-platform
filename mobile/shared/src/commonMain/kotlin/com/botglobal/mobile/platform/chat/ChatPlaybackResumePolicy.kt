package com.botglobal.mobile.platform.chat

internal data class ChatPlaybackResumeOwner<Player : Any, RouteToken>(
    val player: Player,
    val key: String,
    val routeToken: RouteToken?,
    val generation: Long,
)

internal enum class ChatPlaybackResumeCleanupProof {
    Released,
    Unproved,
    Stale,
}

/**
 * Owns the paused-to-playing transition without knowing the native player type.
 *
 * The owner snapshot is intentionally captured before native start. Every callback is
 * fenced through [isCurrentOwner], so a synchronous replacement cannot be released or
 * marked failed by the stale resume attempt.
 */
internal class ChatPlaybackResumePolicy<Player : Any, RouteToken>(
    private val nativeStart: (Player) -> Unit,
    private val isCurrentOwner: (ChatPlaybackResumeOwner<Player, RouteToken>) -> Boolean,
    private val cleanupFailedStart: (ChatPlaybackResumeOwner<Player, RouteToken>) -> ChatPlaybackResumeCleanupProof,
    private val publishFailed: (ChatPlaybackResumeOwner<Player, RouteToken>, ChatPlaybackResumeCleanupProof) -> Unit,
    private val publishPlaying: (ChatPlaybackResumeOwner<Player, RouteToken>) -> Unit,
) {
    fun resume(
        blocked: Boolean,
        paused: Boolean,
        owner: ChatPlaybackResumeOwner<Player, RouteToken>?,
    ): Boolean {
        if (blocked || !paused || owner == null || !isCurrentOwner(owner)) return false

        try {
            nativeStart(owner.player)
        } catch (_: Exception) {
            if (!isCurrentOwner(owner)) return false
            val proof = try {
                cleanupFailedStart(owner)
            } catch (_: Exception) {
                ChatPlaybackResumeCleanupProof.Unproved
            }
            if (proof != ChatPlaybackResumeCleanupProof.Stale) publishFailed(owner, proof)
            return false
        }

        if (!isCurrentOwner(owner)) return false
        publishPlaying(owner)
        return true
    }
}
