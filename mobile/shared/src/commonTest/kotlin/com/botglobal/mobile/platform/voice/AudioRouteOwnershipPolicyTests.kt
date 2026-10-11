package com.botglobal.mobile.platform.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AudioRouteOwnershipPolicyTests {
    private val privateOwner = AudioRouteLease("private-a")
    private val callA = AudioRouteLease("call-a")
    private val callB = AudioRouteLease("call-b")

    @Test fun unsafe_or_busy_environment_denies_private_without_an_effect() {
        val policy = AudioRouteOwnershipPolicy()
        assertFalse(policy.requestPrivate(privateOwner, environmentSafe = false).accepted)
        assertEquals(AudioRouteOwnershipState.Idle, policy.state)

        assertTrue(policy.requestCall(callA).accepted)
        assertFalse(policy.requestPrivate(privateOwner, environmentSafe = true).accepted)
        assertIs<AudioRouteOwnershipState.AcquiringCall>(policy.state)
    }

    @Test fun call_preemption_orders_private_release_before_call_reservation() {
        val policy = AudioRouteOwnershipPolicy()
        assertTrue(policy.requestPrivate(privateOwner, environmentSafe = true).accepted)
        assertTrue(policy.privateAcquired(privateOwner))

        val decision = policy.requestCall(callA)

        assertEquals(
            listOf(
                AudioRouteOwnershipEffect.ReleasePrivate(privateOwner),
                AudioRouteOwnershipEffect.ReserveCall(callA),
            ),
            decision.effects,
        )
        assertIs<AudioRouteOwnershipState.AcquiringCall>(policy.state)
    }

    @Test fun normal_private_release_is_owner_tagged_and_a_stale_owner_is_denied() {
        val policy = AudioRouteOwnershipPolicy()
        policy.requestPrivate(privateOwner, environmentSafe = true)
        policy.privateAcquired(privateOwner)

        assertFalse(policy.requestPrivateRelease(AudioRouteLease("private-b")).accepted)
        assertEquals(
            listOf(AudioRouteOwnershipEffect.ReleasePrivate(privateOwner)),
            policy.requestPrivateRelease(privateOwner).effects,
        )
        assertTrue(policy.privateReleased(privateOwner, AudioRouteCleanupResult.Succeeded))
        assertEquals(AudioRouteOwnershipState.Idle, policy.state)
    }

    @Test fun uncertain_partial_private_cleanup_latches_and_denies_every_new_owner() {
        val policy = AudioRouteOwnershipPolicy()
        policy.requestPrivate(privateOwner, environmentSafe = true)
        policy.privateAcquisitionFailed(privateOwner, AudioRouteCleanupResult.Unknown)

        assertEquals(AudioRouteOwnershipState.CleanupUnknown(privateOwner), policy.state)
        assertFalse(policy.requestPrivate(AudioRouteLease("private-b"), environmentSafe = true).accepted)
        assertFalse(policy.requestCall(callA).accepted)
    }

    @Test fun call_release_requires_both_native_and_media_proof_for_the_same_owner() {
        val nativeUnknown = AudioRouteOwnershipPolicy()
        nativeUnknown.requestCall(callA)
        nativeUnknown.callAcquired(callA)
        assertFalse(nativeUnknown.completeCall(
            callA,
            AudioRouteCleanupResult.Unknown,
            AudioRouteCleanupResult.Succeeded,
        ).accepted)
        assertEquals(
            AudioRouteOwnershipState.PendingCallCleanup(
                callA,
                nativeCleanup = AudioRouteCleanupResult.Unknown,
                mediaCleanup = AudioRouteCleanupResult.Succeeded,
            ),
            nativeUnknown.state,
        )

        val mediaUnknown = AudioRouteOwnershipPolicy()
        mediaUnknown.requestCall(callA)
        mediaUnknown.callAcquired(callA)
        assertFalse(mediaUnknown.completeCall(
            callA,
            AudioRouteCleanupResult.Succeeded,
            AudioRouteCleanupResult.Unknown,
        ).accepted)
        assertEquals(
            AudioRouteOwnershipState.PendingCallCleanup(
                callA,
                nativeCleanup = AudioRouteCleanupResult.Succeeded,
                mediaCleanup = AudioRouteCleanupResult.Unknown,
            ),
            mediaUnknown.state,
        )
    }

    @Test fun pending_call_cleanup_accepts_later_same_owner_proof_without_clearing_another_owner() {
        val policy = AudioRouteOwnershipPolicy()
        policy.requestCall(callA)
        policy.callAcquired(callA)
        assertFalse(policy.completeCall(
            callA,
            AudioRouteCleanupResult.Succeeded,
            AudioRouteCleanupResult.Unknown,
        ).accepted)
        assertFalse(policy.requestCall(callB).accepted)

        val completed = policy.completeCall(
            callA,
            AudioRouteCleanupResult.Unknown,
            AudioRouteCleanupResult.Succeeded,
        )

        assertTrue(completed.accepted)
        assertEquals(AudioRouteOwnershipState.Idle, policy.state)
    }

    @Test fun explicit_unknown_cleanup_latch_is_not_settled_by_later_unrelated_owner() {
        val policy = AudioRouteOwnershipPolicy()
        policy.requestCall(callA)
        policy.callAcquired(callA)
        policy.markCleanupUnknown(callA)

        assertFalse(policy.completeCall(
            callB,
            AudioRouteCleanupResult.Succeeded,
            AudioRouteCleanupResult.Succeeded,
        ).accepted)
        assertEquals(AudioRouteOwnershipState.CleanupUnknown(callA), policy.state)
    }

    @Test fun old_owner_completion_cannot_release_a_new_call_lease() {
        val policy = AudioRouteOwnershipPolicy()
        policy.requestCall(callB)
        policy.callAcquired(callB)

        assertFalse(policy.completeCall(
            callA,
            AudioRouteCleanupResult.Succeeded,
            AudioRouteCleanupResult.Succeeded,
        ).accepted)
        assertEquals(AudioRouteOwnershipState.Call(callB), policy.state)
    }

    @Test fun exact_owner_with_both_proofs_returns_to_idle() {
        val policy = AudioRouteOwnershipPolicy()
        policy.requestCall(callA)
        policy.callAcquired(callA)

        val completed = policy.completeCall(
            callA,
            AudioRouteCleanupResult.Succeeded,
            AudioRouteCleanupResult.Succeeded,
        )

        assertTrue(completed.accepted)
        assertEquals(listOf(AudioRouteOwnershipEffect.ReleaseCall(callA)), completed.effects)
        assertEquals(AudioRouteOwnershipState.Idle, policy.state)
    }
}
