package com.botglobal.nqrb.app.state

import com.botglobal.mobile.platform.calling.*
import com.botglobal.mobile.platform.device.*
import com.botglobal.mobile.platform.identity.*
import com.botglobal.mobile.platform.voice.*
import com.botglobal.mobile.platform.notifications.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NqrbIncomingMicrophoneTests {
    private class Permission : PermissionController {
        var granted = false
        var requests = 0
        val result = CompletableDeferred<PermissionState>()
        override suspend fun state(permission: PermissionKind) = if (granted) PermissionState.Granted else PermissionState.Denied
        override suspend fun requestAfterExplanation(permission: PermissionKind): PermissionState {
            requests++
            return result.await().also { granted = it == PermissionState.Granted }
        }
    }
    private class Signal : CallSignaling {
        var beforeAck: suspend () -> Unit = {}
        val answers = mutableListOf<CallId>()
        val rejects = mutableListOf<CallId>()
        val outgoing = mutableListOf<String>()
        override suspend fun answer(callId: CallId) { answers += callId; beforeAck() }
        override suspend fun reject(callId: CallId) { rejects += callId }
        override suspend fun end(callId: CallId, reason: CallTerminationReason) = Unit
        override suspend fun startOutgoing(request: OutgoingCallRequest): StartedCall {
            outgoing += request.callee.membershipId
            return StartedCall(CallId("out"), request.callee)
        }
    }
    private class Voice : VoiceRoomController {
        override val snapshot = MutableStateFlow(VoiceRoomSnapshot())
        override suspend fun join(roomId: String) = Unit
        override suspend fun leave() = Unit
        override suspend fun setMuted(muted: Boolean) = Unit
        override suspend fun signalingInterrupted() = Unit
        override suspend fun signalingRecovered() = Unit
    }
    private class Platform : CallPlatformLifecycle {
        override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
        override suspend fun presentIncoming(callId: CallId, participant: CallParticipant) = Unit
        override suspend fun markActive() = Unit
        override suspend fun end(reason: CallTerminationReason) = Unit
        override suspend fun requestRoute(route: CallAudioRoute) = route
    }
    private class Fixture(scope: kotlinx.coroutines.CoroutineScope) {
        val permission = Permission()
        val signal = Signal()
        val session = CallSessionController(scope, signal, Voice(), Platform())
        var teardownCount = 0
        var allowUnpair = true
        var durableEpoch = "epoch-a"
        var admittedCurrent: (() -> Boolean)? = null
        var pushActivation: suspend () -> Unit = {}
        val identity = FederatedIdentityController(UnavailableFederatedCredentialProvider, object : FederatedIdentityGateway {
            override suspend fun restore() = MobileSession("fixture", "2099-01-01T00:00:00Z", "fixture", "2099-01-01T00:00:00Z",
                ApplicationIdentity("self", "subject", "Fixture", IdentityKind.Registered, "nqrb"))
            override suspend fun authenticate(credential: FederatedCredential) = FederatedSignInResult.Failed
            override suspend fun logout() = Unit
        })
        val state = NqrbAppState(identity = identity, calling = session, permissions = permission, callActionScope = scope,
            push = object : PushRegistrationLifecycle {
                override suspend fun activate() = pushActivation()
                override suspend fun deactivate() = if (allowUnpair) PushRegistrationOutcome.Unregistered else PushRegistrationOutcome.RetryableFailure
                override suspend fun clearLocalState() = Unit
            }, onBeforeAccountTeardown = { teardownCount++ }, callAccountAuthorityEpoch = { durableEpoch },
            onAcceptIncomingCall = { _, owner, current ->
                admittedCurrent = current
                session.acceptIncoming(owner, current) { current() }
            })
        suspend fun ring(id: String = "a") {
            session.restoreIncomingIfIdle(CallSignalingEvent.IncomingOffered(CallId(id), "nqrb", CallParticipant("caller", "Fixture")), { true })
        }
    }

    @Test fun minimal_call_readiness_precedes_unrelated_startup_and_answer_is_not_lost() = runTest {
        val f = Fixture(backgroundScope)
        val unrelated = CompletableDeferred<Unit>()
        f.pushActivation = { unrelated.await() }
        backgroundScope.launch { f.state.startup() }
        runCurrent()
        assertTrue(f.state.callReady.value)
        assertEquals(NqrbStartupState.RestoringSession, f.state.startupState.value)
        advanceTimeBy(30_000); runCurrent()
        f.ring(); f.permission.granted = true
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        assertEquals(listOf(CallId("a")), f.signal.answers)
        unrelated.complete(Unit); runCurrent()
        assertEquals(1, f.signal.answers.size)
    }

    @Test fun signed_out_compatibility_reject_cannot_authorize_an_incoming_action() = runTest {
        val f = Fixture(backgroundScope); f.ring(); runCurrent()
        f.state.rejectIncomingCall(); runCurrent()
        assertTrue(f.signal.rejects.isEmpty())
        assertEquals(CallState.Ringing, f.session.state.value.state)
    }

    @Test fun delayed_grant_for_a_cannot_answer_b_or_change_b_explanation() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); f.ring(); runCurrent()
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        val a = f.state.microphoneAttemptNonce.value
        f.state.continueAfterMicrophoneExplanation(a); runCurrent()
        f.session.rejectIncoming(requireNotNull(f.session.incomingOwner(CallId("a"))))
        f.session.dismissTerminal(); f.ring("b"); runCurrent()
        f.state.requestAcceptIncomingCall(CallId("b")); runCurrent()
        val b = f.state.microphoneAttemptNonce.value
        assertNotEquals(a, b)
        f.permission.result.complete(PermissionState.Granted); runCurrent()
        assertTrue(f.signal.answers.isEmpty())
        assertTrue(f.state.microphoneExplanationVisible.value)
        assertEquals(b, f.state.microphoneAttemptNonce.value)
        f.state.cancelMicrophoneExplanation(a)
        assertEquals(b, f.state.microphoneAttemptNonce.value)
    }

    @Test fun duplicate_continue_cancel_and_denial_are_bound_to_displayed_nonce() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); f.ring(); runCurrent()
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        val nonce = f.state.microphoneAttemptNonce.value
        f.state.continueAfterMicrophoneExplanation(nonce)
        f.state.continueAfterMicrophoneExplanation(nonce); runCurrent()
        assertEquals(1, f.permission.requests)
        f.state.cancelMicrophoneExplanation(nonce)
        f.permission.result.complete(PermissionState.Granted); runCurrent()
        assertTrue(f.signal.answers.isEmpty())
        assertFalse(f.state.microphonePermissionBlocked.value)
    }

    @Test fun brief_permission_pause_waits_for_same_host_resume_without_generic_autoanswer() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); f.ring(); runCurrent()
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        f.state.continueAfterMicrophoneExplanation(f.state.microphoneAttemptNonce.value); runCurrent()
        f.state.onCallHostPaused()
        f.state.onBackground(preserveMicrophoneAttempt = true)
        f.permission.result.complete(PermissionState.Granted); runCurrent()
        assertTrue(f.signal.answers.isEmpty())
        f.state.onCallHostResumed(); runCurrent()
        assertEquals(listOf(CallId("a")), f.signal.answers)
        f.state.onCallHostResumed(); runCurrent()
        assertEquals(1, f.signal.answers.size)
    }

    @Test fun true_background_or_recreation_invalidates_delayed_grant() = runTest {
        for (stop in listOf(true, false)) {
            val f = Fixture(backgroundScope)
            f.state.startup(); f.ring(); runCurrent()
            f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
            f.state.continueAfterMicrophoneExplanation(); runCurrent()
            if (stop) f.state.onCallHostStopped() else f.state.onBackground()
            f.permission.result.complete(PermissionState.Granted)
            f.state.onCallHostResumed(); runCurrent()
            assertTrue(f.signal.answers.isEmpty())
        }
    }

    @Test fun logout_relogin_and_outgoing_replacement_do_not_reuse_old_grant() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); runCurrent()
        f.state.requestOutgoingCall(CallableParticipant("a", "Fixture")); runCurrent()
        val nonce = f.state.microphoneAttemptNonce.value
        f.state.continueAfterMicrophoneExplanation(nonce); runCurrent()
        f.state.requestOutgoingCall(CallableParticipant("b", "Fixture")); runCurrent()
        val replacement = f.state.microphoneAttemptNonce.value
        f.permission.result.complete(PermissionState.Granted); runCurrent()
        assertTrue(f.signal.outgoing.isEmpty())
        assertEquals(replacement, f.state.microphoneAttemptNonce.value)
        f.state.logout(); f.state.startup(); runCurrent()
        f.state.continueAfterMicrophoneExplanation(replacement); runCurrent()
        assertTrue(f.signal.outgoing.isEmpty())
        assertEquals(1, f.teardownCount)
    }

    @Test fun rejection_targets_displayed_call_and_never_requests_microphone() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); f.ring("b"); runCurrent()
        f.state.rejectIncomingCall(CallId("a")); runCurrent()
        assertTrue(f.signal.rejects.isEmpty())
        f.state.rejectIncomingCall(CallId("b")); runCurrent()
        assertEquals(listOf(CallId("b")), f.signal.rejects)
        assertEquals(0, f.permission.requests)
    }

    @Test fun failed_unpair_does_not_durably_revoke_and_grant_fast_path_is_targeted() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); runCurrent()
        f.allowUnpair = false
        f.state.logout()
        assertEquals(0, f.teardownCount)
        f.ring(); runCurrent()
        f.permission.granted = true
        f.state.requestAcceptIncomingCall(CallId("stale")); runCurrent()
        assertTrue(f.signal.answers.isEmpty())
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        assertEquals(listOf(CallId("a")), f.signal.answers)
    }

    @Test fun permission_denial_sets_only_its_own_blocked_state() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); f.ring(); runCurrent()
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        f.state.continueAfterMicrophoneExplanation(); runCurrent()
        f.permission.result.complete(PermissionState.PermanentlyDenied); runCurrent()
        assertTrue(f.state.microphonePermissionBlocked.value)
        assertTrue(f.signal.answers.isEmpty())
    }

    @Test fun same_principal_durable_epoch_change_invalidates_the_original_permission_attempt() = runTest {
        val f = Fixture(backgroundScope)
        f.state.startup(); f.ring(); runCurrent()
        f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
        f.state.continueAfterMicrophoneExplanation(); runCurrent()
        f.durableEpoch = "epoch-b"
        f.permission.result.complete(PermissionState.Granted); runCurrent()
        assertTrue(f.signal.answers.isEmpty())
        assertFalse(f.state.microphonePermissionBlocked.value)
    }

    @Test fun admitted_answer_survives_own_answering_but_not_host_stop_or_replacement() = runTest {
        for (stop in listOf(false, true)) {
            val f = Fixture(backgroundScope)
            f.state.startup(); f.ring(); runCurrent()
            f.permission.granted = true
            val release = CompletableDeferred<Unit>(); f.signal.beforeAck = { release.await() }
            f.state.requestAcceptIncomingCall(CallId("a")); runCurrent()
            assertEquals(CallState.Answering, f.session.state.value.state)
            assertTrue(requireNotNull(f.admittedCurrent).invoke())
            if (stop) {
                f.state.onCallHostStopped()
                assertFalse(requireNotNull(f.admittedCurrent).invoke())
            }
            release.complete(Unit); runCurrent()
            if (stop) assertTrue(f.session.state.value.state !in setOf(CallState.Connecting, CallState.Active))
            else assertEquals(CallState.Connecting, f.session.state.value.state)
        }
    }
}
