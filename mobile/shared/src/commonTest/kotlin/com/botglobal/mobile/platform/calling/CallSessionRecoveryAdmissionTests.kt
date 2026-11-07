package com.botglobal.mobile.platform.calling

import com.botglobal.mobile.platform.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CallSessionRecoveryAdmissionTests {
    private val offer = CallSignalingEvent.IncomingOffered(CallId("synthetic"), "nqrb", CallParticipant("caller", "Caller"))
    private class Signaling : CallSignaling {
        val ended = mutableListOf<CallId>()
        val receipts = mutableListOf<CallId>()
        var answers = 0; var rejections = 0
        override suspend fun answer(callId: CallId) { answers++ }
        override suspend fun reject(callId: CallId) { rejections++ }
        override suspend fun confirmIncomingReceipt(callId: CallId) { receipts += callId }
        override suspend fun startOutgoing(request: OutgoingCallRequest) = StartedCall(CallId("outgoing"), request.callee)
        override suspend fun end(callId: CallId, reason: CallTerminationReason) { ended += callId }
    }
    private class Voice : VoiceRoomController {
        override val snapshot = MutableStateFlow(VoiceRoomSnapshot())
        var joins = 0; var recoveries = 0; var interruptions = 0
        var recoveryGate: CompletableDeferred<Unit>? = null
        var muteGate: CompletableDeferred<Unit>? = null
        var recoveryGeneration: Long? = null
        val mutes = mutableListOf<Boolean>()
        override suspend fun join(roomId: String) { joins++; snapshot.value = VoiceRoomSnapshot(VoiceRoomState.Connected, generation = 4) }
        override suspend fun leave() { snapshot.value = VoiceRoomSnapshot() }
        override suspend fun setMuted(muted: Boolean) { muteGate?.await(); mutes += muted; snapshot.value = snapshot.value.copy(muted = muted) }
        override suspend fun signalingInterrupted() { interruptions++ }
        override suspend fun signalingRecovered() { recoveries++; recoveryGate?.await(); snapshot.value = snapshot.value.copy(state = VoiceRoomState.Connected, generation = recoveryGeneration ?: snapshot.value.generation) }
    }
    @Test fun default_empty_context_authorities_keep_late_media_selection_after_native_start() = runTest {
        for (incoming in listOf(false, true)) {
            var rolled = false
            val early = object : CallEventAuthority { override fun stillCurrent() = !rolled }
            val fresh = object : CallEventAuthority { override fun stillCurrent() = true }
            val signal = object : CallSignaling {
                override fun mediaGenerationAuthority(callId: CallId) = if (rolled) fresh else early
                override suspend fun startOutgoing(request: OutgoingCallRequest) = StartedCall(CallId("outgoing"), request.callee)
                override suspend fun end(callId: CallId, reason: CallTerminationReason) = Unit
            }
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val platform = object : CallPlatformLifecycle {
                override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) = Unit
                override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) { entered.complete(Unit); release.await() }
                override suspend fun markActive() = Unit
                override suspend fun requestRoute(route: CallAudioRoute) = route
                override suspend fun end(reason: CallTerminationReason) = Unit
            }
            val voice = Voice(); val calls = CallSessionController(backgroundScope, signal, voice, platform)
            runCurrent()
            if (incoming) assertTrue(calls.restoreIncomingIfIdle(offer) { true })
            val work = async {
                if (incoming) calls.acceptIncoming(calls.incomingOwner(offer.callId)!!)
                else calls.start(OutgoingCallRequest("nqrb", CallParticipant("peer", "Peer")))
            }
            entered.await(); rolled = true; release.complete(Unit)
            assertIs<StartCallResult.Started>(work.await()); runCurrent()
            assertFalse(early.initialMediaTransportUnbound); assertFalse(fresh.initialMediaTransportUnbound)
            assertEquals(CallState.Active, calls.state.value.state); assertEquals(1, voice.joins)
        }
    }
    @Test fun targeted_mute_requires_owned_media_and_never_replays_across_recovery_generation() = runTest {
        val voice = Voice(); val calls = CallSessionController(backgroundScope, Signaling(), voice)
        runCurrent(); assertTrue(calls.restoreIncomingIfIdle(offer) { true })
        val owner = calls.incomingOwner(offer.callId)!!
        val ringing = calls.state.value
        calls.setMuted(owner, true)
        assertEquals(ringing, calls.state.value); assertTrue(voice.mutes.isEmpty())
        calls.acceptIncoming(owner); runCurrent()
        val gate = CompletableDeferred<Unit>(); voice.muteGate = gate; voice.recoveryGeneration = 5
        val first = launch { calls.setMuted(owner, false) }; runCurrent()
        val recovery = launch { calls.signalingInterrupted(); calls.signalingRecovered() }; runCurrent()
        val obsolete = launch { calls.setMuted(owner, true) }; runCurrent()
        gate.complete(Unit); first.join(); recovery.join(); obsolete.join(); runCurrent()
        assertEquals(listOf(false), voice.mutes)
        assertEquals(5, voice.snapshot.value.generation); assertFalse(calls.state.value.media.muted)
        calls.setMuted(owner, true); calls.setMuted(false)
        assertEquals(listOf(false, true, false), voice.mutes)
        assertFalse(calls.state.value.media.muted)
        calls.end(owner); calls.dismissTerminal()
        assertTrue(calls.restoreIncomingIfIdle(offer.copy(callId = CallId("new-owner"))) { true })
        val replacement = calls.state.value; val beforeVoice = voice.snapshot.value
        calls.setMuted(owner, true)
        assertEquals(replacement, calls.state.value); assertEquals(beforeVoice, voice.snapshot.value)
        assertEquals(listOf(false, true, false), voice.mutes)
    }
    @Test fun pending_offer_stays_ringing_through_episode_and_is_answerable_by_captured_owner() = runTest {
        val signaling = Signaling(); val voice = Voice(); val calls = CallSessionController(backgroundScope, signaling, voice)
        runCurrent(); assertTrue(calls.restoreIncomingIfIdle(offer) { true })
        val owner = calls.incomingOwner(offer.callId)!!
        calls.signalingInterrupted(); calls.signalingRecovered(); runCurrent()
        assertEquals(CallState.Ringing, calls.state.value.state)
        assertEquals(0, voice.interruptions); assertEquals(0, voice.recoveries)
        assertIs<StartCallResult.Started>(calls.acceptIncoming(owner))
    }
    @Test fun restoration_is_quiet_atomic_and_old_captured_owner_cannot_answer_replacement() = runTest {
        val signaling = Signaling(); val calls = CallSessionController(backgroundScope, signaling, Voice())
        assertFalse(calls.restoreIncomingIfIdle(offer) { false })
        assertTrue(calls.restoreIncomingIfIdle(offer) { true })
        val oldOwner = calls.incomingOwner(offer.callId)!!
        assertFalse(calls.restoreIncomingIfIdle(offer.copy(callId = CallId("competing"))) { true })
        calls.end(); assertFalse(calls.restoreIncomingIfIdle(offer) { true })
        calls.dismissTerminal()
        val replacement = offer.copy(callId = CallId("replacement"))
        assertTrue(calls.restoreIncomingIfIdle(replacement) { true })
        assertIs<StartCallResult.Failed>(calls.acceptIncoming(oldOwner))
        assertEquals(CallState.Ringing, calls.state.value.state)
        assertEquals(listOf(offer.callId), signaling.ended)
    }
    @Test fun stale_during_presentation_withdraws_only_own_reservation_without_receipt_or_busy() = runTest {
        val signaling = Signaling(); val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val platform = object : CallPlatformLifecycle {
            override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) { entered.complete(Unit); finish.await() }
            override suspend fun markActive() = Unit
            override suspend fun requestRoute(route: CallAudioRoute) = route
            override suspend fun end(reason: CallTerminationReason) = Unit
        }
        val calls = CallSessionController(backgroundScope, signaling, Voice(), platform)
        var valid = true
        val restoration = async { calls.restoreIncomingIfIdle(offer) { valid } }
        entered.await(); valid = false; finish.complete(Unit)
        assertFalse(restoration.await()); assertEquals(CallState.Idle, calls.state.value.state)
        assertTrue(signaling.ended.isEmpty()); assertNull(calls.incomingOwner(offer.callId))
    }
    @Test fun same_generation_fake_recovery_is_supported_and_old_snapshot_rejected_after_rebinding() = runTest {
        val voice = Voice(); val calls = CallSessionController(backgroundScope, Signaling(), voice)
        runCurrent(); calls.start(OutgoingCallRequest("nqrb", CallParticipant("peer", "Peer"))); runCurrent()
        calls.setMuted(true); calls.signalingInterrupted(); calls.signalingRecovered(); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state); assertTrue(calls.state.value.media.muted)
        assertEquals(1, voice.recoveries)
        calls.signalingRecovered(); assertEquals(1, voice.recoveries)
        voice.snapshot.value = voice.snapshot.value.copy(generation = 3, state = VoiceRoomState.Failed); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state)
        calls.signalingInterrupted(); calls.end(); calls.signalingRecovered()
        assertEquals(1, voice.recoveries)
    }
    @Test fun new_interruption_fences_recovery_already_suspended_in_media_io() = runTest {
        val voice = Voice(); val calls = CallSessionController(backgroundScope, Signaling(), voice)
        runCurrent(); calls.start(OutgoingCallRequest("nqrb", CallParticipant("peer", "Peer"))); runCurrent()
        calls.signalingInterrupted()
        val gate = CompletableDeferred<Unit>(); voice.recoveryGate = gate
        val recovery = launch { calls.signalingRecovered() }; runCurrent()
        val interruption = launch { calls.signalingInterrupted() }; runCurrent()
        gate.complete(Unit); recovery.join(); interruption.join(); runCurrent()
        assertEquals(CallState.Reconnecting, calls.state.value.state)
        voice.recoveryGate = null; calls.signalingRecovered(); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state); assertEquals(2, voice.recoveries)
    }
    @Test fun preparing_outgoing_without_media_stays_preparing_and_old_ticket_cannot_cross_logout() = runTest {
        val started = CompletableDeferred<StartedCall>()
        val signaling = object : CallSignaling {
            override suspend fun startOutgoing(request: OutgoingCallRequest) = started.await()
            override suspend fun end(callId: CallId, reason: CallTerminationReason) = Unit
        }
        val voice = Voice(); val calls = CallSessionController(backgroundScope, signaling, voice)
        val start = async { calls.start(OutgoingCallRequest("nqrb", CallParticipant("peer", "Peer"))) }; runCurrent()
        calls.signalingInterrupted(); calls.signalingRecovered()
        assertEquals(CallState.Preparing, calls.state.value.state); assertEquals(0, voice.recoveries)
        started.complete(StartedCall(CallId("outgoing"), CallParticipant("peer", "Peer"))); start.await(); runCurrent()
        calls.signalingInterrupted(); calls.clearForAccountChange(); calls.signalingRecovered()
        assertEquals(CallState.Idle, calls.state.value.state); assertEquals(0, voice.recoveries)
    }
    @Test fun canceled_cold_presentation_does_not_leave_an_answerable_reservation() = runTest {
        val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        val platform = object : CallPlatformLifecycle {
            override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) { entered.complete(Unit); hold.await() }
            override suspend fun markActive() = Unit
            override suspend fun requestRoute(route: CallAudioRoute) = route
            override suspend fun end(reason: CallTerminationReason) = Unit
        }
        val signaling = Signaling(); val calls = CallSessionController(backgroundScope, signaling, Voice(), platform)
        val restore = launch { calls.restoreIncomingIfIdle(offer) { true } }
        entered.await(); restore.cancelAndJoin()
        assertEquals(CallState.Idle, calls.state.value.state); assertNull(calls.incomingOwner(offer.callId))
        assertTrue(signaling.ended.isEmpty())
    }

    private class Presentation : CallPlatformLifecycle {
        var show: suspend (CallOwner, CallId) -> Unit = { _, _ -> }
        val ended = mutableListOf<CallOwner>()
        override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) { show(owner, callId) }
        override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
        override suspend fun markActive() = Unit
        override suspend fun requestRoute(route: CallAudioRoute) = route
        override suspend fun end(reason: CallTerminationReason) = Unit
        override suspend fun end(owner: CallOwner, reason: CallTerminationReason, mediaCleanup: CallCleanupResult): CallCleanupResult {
            ended += owner; return CallCleanupResult.Succeeded
        }
    }

    @Test fun provisional_is_private_actions_are_denied_even_inside_marker_and_real_proof_is_latched() = runTest {
        val signal = Signaling(); val platform = Presentation(); val entered = CompletableDeferred<CallOwner>(); val finish = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signal, Voice(), platform)
        platform.show = { owner, id ->
            assertEquals(owner, calls.incomingOwner(id)) // B's structured ticket issue path.
            assertEquals(CallState.Idle, calls.state.value.state)
            assertIs<StartCallResult.Failed>(calls.acceptIncoming(owner))
            calls.rejectIncoming(owner); calls.end(owner)
            calls.confirmIncomingPresented(id)
            assertTrue(signal.receipts.isEmpty())
            entered.complete(owner); finish.await()
        }
        val restore = async { calls.restoreIncomingIfIdle(offer) { true } }
        val owner = entered.await()
        assertNull(calls.incomingOwner(offer.callId))
        assertIs<StartCallResult.Failed>(calls.acceptIncoming(owner))
        assertIs<StartCallResult.Failed>(calls.acceptIncoming())
        calls.rejectIncoming(); calls.rejectIncoming(owner); calls.end(owner); calls.end()
        calls.confirmIncomingPresented(offer.callId) // External proof cannot authorize the private slot.
        assertEquals(StartCallResult.ActiveCallExists, calls.start(OutgoingCallRequest("nqrb", offer.caller)))
        assertFalse(calls.restoreIncomingIfIdle(offer.copy(callId = CallId("other"))) { true })
        assertTrue(signal.ended.isEmpty()); assertEquals(0, signal.answers); assertEquals(0, signal.rejections)
        finish.complete(Unit); assertTrue(restore.await())
        assertEquals(owner, calls.incomingOwner(offer.callId)); assertEquals(listOf(offer.callId), signal.receipts)
        calls.confirmIncomingPresented(offer.callId); assertEquals(1, signal.receipts.size)
        assertIs<StartCallResult.Started>(calls.acceptIncoming(owner)); assertEquals(1, signal.answers)
    }

    @Test fun fake_external_proof_is_not_latched_and_stale_real_proof_never_sends_receipt() = runTest {
        for (stale in listOf(false, true)) {
            val signal = Signaling(); val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
            val calls = CallSessionController(backgroundScope, signal, Voice(), platform)
            var valid = true
            platform.show = { _, id -> if (stale) calls.confirmIncomingPresented(id); entered.complete(Unit); finish.await() }
            val restore = async { calls.restoreIncomingIfIdle(offer) { valid } }
            entered.await(); calls.confirmIncomingPresented(offer.callId)
            if (stale) valid = false
            finish.complete(Unit); assertEquals(!stale, restore.await())
            assertTrue(signal.receipts.isEmpty()); assertTrue(signal.ended.isEmpty()); assertEquals(0, signal.answers)
            assertEquals(if (stale) CallState.Idle else CallState.Ringing, calls.state.value.state)
        }
    }

    @Test fun stale_provisional_cleanup_does_not_reset_or_end_new_owner() = runTest {
        val signal = Signaling(); val platform = Presentation(); val entered = CompletableDeferred<CallOwner>(); val finish = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signal, Voice(), platform)
        platform.show = { owner, _ -> entered.complete(owner); finish.await() }
        val restore = async { calls.restoreIncomingIfIdle(offer) { true } }
        val oldOwner = entered.await(); calls.clearForAccountChange()
        platform.show = { _, _ -> }
        val next = offer.copy(callId = CallId("new"))
        assertTrue(calls.restoreIncomingIfIdle(next) { true }); val newOwner = calls.incomingOwner(next.callId)!!
        assertIs<StartCallResult.Started>(calls.acceptIncoming(newOwner))
        finish.complete(Unit); assertFalse(restore.await())
        assertEquals(next.callId, calls.state.value.callId); assertEquals(CallState.Active, calls.state.value.state)
        assertFalse(newOwner in platform.ended); assertTrue(oldOwner in platform.ended)
        assertTrue(signal.ended.isEmpty()); assertEquals(1, signal.answers)
    }

    @Test fun remote_terminal_invalidates_private_slot_without_server_answer_end_or_receipt() = runTest {
        val events = MutableSharedFlow<CallSignalingEvent>(extraBufferCapacity = 2)
        val ended = mutableListOf<CallId>()
        val signal = object : CallSignaling {
            override val events = events
            override suspend fun startOutgoing(request: OutgoingCallRequest) = error("unexpected")
            override suspend fun end(callId: CallId, reason: CallTerminationReason) { ended += callId }
        }
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signal, Voice(), platform)
        platform.show = { _, _ -> entered.complete(Unit); finish.await() }
        runCurrent()
        val restore = async { calls.restoreIncomingIfIdle(offer) { true } }
        entered.await(); events.emit(CallSignalingEvent.RemoteEnded(offer.callId)); runCurrent()
        finish.complete(Unit); assertFalse(restore.await()); assertEquals(CallState.Idle, calls.state.value.state)
        assertNull(calls.incomingOwner(offer.callId)); assertTrue(ended.isEmpty())
    }

    @Test fun legacy_default_scoped_projection_retains_immediately_answerable_normal_offers() = runTest {
        val events = MutableSharedFlow<CallSignalingEvent>(extraBufferCapacity = 2)
        var answers = 0
        val signal = object : CallSignaling {
            override val events = events
            override suspend fun startOutgoing(request: OutgoingCallRequest) = error("unexpected")
            override suspend fun answer(callId: CallId) { answers++ }
            override suspend fun end(callId: CallId, reason: CallTerminationReason) = Unit
        }
        val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, Voice(), platform)
        platform.show = { owner, id ->
            assertEquals(CallState.Ringing, calls.state.value.state)
            assertEquals(owner, calls.incomingOwner(id)); assertIs<StartCallResult.Started>(calls.acceptIncoming(owner))
        }
        runCurrent(); events.emit(offer); runCurrent()
        assertEquals(1, answers); assertEquals(CallState.Active, calls.state.value.state)
    }

    @Test fun legacy_null_expiry_has_no_new_timeout_and_stale_expiry_cannot_clear_new_owner() = runTest {
        val signal = Signaling(); val platform = Presentation()
        val calls = CallSessionController(backgroundScope, signal, Voice(), platform, { testScheduler.currentTime })
        assertTrue(calls.restoreIncomingIfIdle(offer) { true }); val legacyOwner = calls.incomingOwner(offer.callId)!!
        advanceTimeBy(60_000); runCurrent()
        assertEquals(CallState.Ringing, calls.state.value.state); assertFalse(legacyOwner in platform.ended)
        calls.dismissIncoming(offer.callId, CallTerminationReason.Cancelled); calls.dismissTerminal()
        val expiry = testScheduler.currentTime + 1_000
        val authority = object : CallEventAuthority {
            override fun stillCurrent() = testScheduler.currentTime < expiry
            override val offerExpiresAtEpochMillis = expiry
        }
        assertTrue(calls.restoreIncomingIfIdle(offer, authority) { true })
        val expiredOwner = calls.incomingOwner(offer.callId)!!
        calls.dismissIncoming(offer.callId, CallTerminationReason.Cancelled); calls.dismissTerminal()
        val next = offer.copy(callId = CallId("new-owner"))
        assertTrue(calls.restoreIncomingIfIdle(next) { true }); val nextOwner = calls.incomingOwner(next.callId)!!
        advanceTimeBy(1_001); runCurrent()
        assertEquals(next.callId, calls.state.value.callId); assertEquals(CallState.Ringing, calls.state.value.state)
        assertFalse(nextOwner in platform.ended); assertTrue(expiredOwner in platform.ended)
        assertTrue(signal.ended.isEmpty()); assertEquals(0, signal.rejections)
    }

    @Test fun typed_unsent_rollback_cannot_reset_a_new_owner_created_while_transport_waits() = runTest {
        val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        val signal = object : CallSignaling {
            var answers = 0; var ends = 0
            override suspend fun startOutgoing(request: OutgoingCallRequest) = error("unexpected")
            override suspend fun answer(callId: CallId) { entered.complete(Unit); hold.await(); throw IncomingActionNotDispatched() }
            override suspend fun end(callId: CallId, reason: CallTerminationReason) { ends++ }
        }
        val platform = Presentation(); val voice = Voice(); val calls = CallSessionController(backgroundScope, signal, voice, platform)
        assertTrue(calls.restoreIncomingIfIdle(offer) { true }); val oldOwner = calls.incomingOwner(offer.callId)!!
        val action = async { calls.acceptIncoming(oldOwner, { true }) }
        entered.await(); calls.clearForAccountChange()
        val next = offer.copy(callId = CallId("new")); assertTrue(calls.restoreIncomingIfIdle(next) { true })
        val nextOwner = calls.incomingOwner(next.callId)!!
        hold.complete(Unit); assertIs<StartCallResult.Failed>(action.await())
        assertEquals(next.callId, calls.state.value.callId); assertEquals(CallState.Ringing, calls.state.value.state)
        assertEquals(nextOwner, calls.incomingOwner(next.callId)); assertFalse(nextOwner in platform.ended); assertEquals(0, voice.joins)
    }
}
