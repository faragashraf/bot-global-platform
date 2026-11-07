package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.calling.*
import com.botglobal.mobile.platform.identity.*
import com.botglobal.mobile.platform.voice.*
import com.google.gson.Gson
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.subjects.SingleSubject
import io.reactivex.rxjava3.schedulers.TestScheduler
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.sync.Mutex
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidCallingSignalingRecoveryTests {
    private val id = "12345678-1234-1234-1234-123456789abc"
    private val otherId = "12345678-1234-1234-1234-123456789abd"
    private fun session(token: String = "synthetic-1", subject: String = "subject") = MobileSession(token, "", "", "",
        ApplicationIdentity("callee", subject, "Synthetic", IdentityKind.Registered, "nqrb"))
    private class Vault(var value: MobileSession?) : SessionVault {
        var beforeRestore: suspend () -> Unit = {}
        override suspend fun restore(): MobileSession? { beforeRestore(); return value }
        override suspend fun save(session: MobileSession) { value = session }
        override suspend fun clear() { value = null }
    }
    private class Hub : AndroidCallingSignalingHub {
        override var connected = false
        var stops = 0
        var starts = 0
        var closed: () -> Unit = {}
        var starting = Completable.complete()
        var incoming = ""
        var incomingResult: Single<Any>? = null
        var incomingType: Class<*>? = null
        var iceResult: Single<Any>? = null
        var deliveryTerminal = false
        var deliveryTimestamp = ""
        var startResult = SingleSubject.create<Any>()
        var startType: Class<*>? = null
        var commandFactory: ((String) -> Unit)? = null
        var commandResult: ((String) -> Completable)? = null
        private val offered = mutableMapOf<String, String>()
        val commands = mutableListOf<Pair<String, String>>()
        val methods = mutableListOf<String>()
        val handlers = mutableMapOf<String, Pair<Class<*>, (Any) -> Unit>>()
        val gson = Gson()
        override fun start(): Completable = starting.doOnComplete { starts++; connected = true }
        override fun stop(): Completable = Completable.fromAction { stops++; connected = false; closed() }
        override fun command(method: String, argument: Any): Completable {
            commandFactory?.invoke(method)
            return Completable.defer {
                commands += method to gson.toJson(argument)
                commandResult?.invoke(method) ?: Completable.complete()
            }
        }
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> request(type: Class<T>, method: String, argument: Any): Single<T> {
            methods += method
            return when (method) {
                "StartOutgoingCall" -> { startType = type; startResult as Single<T> }
                "GetIncomingCall" -> {
                    incomingType = type
                    val id = gson.toJsonTree(argument).asJsonObject["callId"].asString
                    (incomingResult as Single<T>?) ?: Single.just(gson.fromJson(offered[id] ?: incoming, type))
                }
                "GetCallDeliveryStatus" -> {
                    val callId = gson.toJsonTree(argument).asJsonObject["callId"].asString
                    Single.just(gson.fromJson("""{"callId":"$callId","state":"terminal","terminal":$deliveryTerminal,"revision":2,"updatedAtUtc":"$deliveryTimestamp"}""", type))
                }
                "GetCallIceConfiguration" -> (iceResult as Single<T>?) ?: Single.just(gson.fromJson("""{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}""", type))
                "JoinCall" -> {
                    val request = gson.toJsonTree(argument).asJsonObject
                    Single.just(gson.fromJson("""{"callId":"${request["callId"].asString}","generation":${request["generation"].asLong},"participantId":"callee","isInitiator":false,"peerPresent":true,"connectionId":"synthetic-local","peerParticipantId":"caller","peerConnectionId":"synthetic-peer"}""", type))
                }
                else -> Single.error(UnsupportedOperationException())
            }
        }
        override fun <T : Any> on(method: String, type: Class<T>, callback: (T) -> Unit) {
            handlers[method] = type to { callback(requireNotNull(type.cast(it))) }
        }
        override fun onClosed(callback: () -> Unit) { closed = callback }
        fun started(id: String) { startResult.onSuccess(gson.fromJson("""{"callId":"$id","calleeMembershipId":"peer","calleeDisplayName":"Peer"}""", startType)) }
        fun event(method: String, json: String) {
            if (method == "CallOffered") offered[gson.fromJson(json, com.google.gson.JsonObject::class.java)["callId"].asString] = json
            val (type, callback) = handlers.getValue(method); callback(gson.fromJson(json, type))
        }
    }
    private fun offerJson(value: String = id, app: String = "nqrb", expiry: String = "2099-01-01T00:00:00Z", caller: String = "aaaaaaaa-1234-1234-1234-123456789abc") =
        """{"callId":"$value","applicationContext":"$app","callerMembershipId":"$caller","callerDisplayName":"Caller","expiresAtUtc":"$expiry"}"""
    private fun adapter(vault: Vault, hubs: MutableList<Hub>, scope: CoroutineScope, restore: suspend () -> Boolean = { true }) =
        AndroidCallingSignaling("https://synthetic.invalid", vault, restore, scope, { _, _ -> Hub().also { hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
    private fun request() = OutgoingCallRequest("nqrb", CallParticipant("peer", "Peer"))

    @Test fun same_principal_roll_emits_ordered_episode_and_old_closed_is_fenced() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val events = mutableListOf<CallSignalingEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { signaling.events.collect { events += it } }
        signaling.connect(); vault.value = session("synthetic-2"); signaling.connect(); runCurrent()
        assertEquals(listOf(CallSignalingEvent.Interrupted, CallSignalingEvent.Recovered), events)
        hubs.first().closed(); runCurrent()
        assertEquals(2, events.size); assertTrue(hubs.last().connected)
    }

    @Test fun timeout_keeps_original_transport_until_late_id_is_compensated_once() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val start = async { runCatching { signaling.startOutgoing(request()) } }; runCurrent()
        advanceTimeBy(5_001); runCurrent(); assertTrue(start.await().isFailure)
        vault.value = session("synthetic-2"); signaling.connect(); runCurrent()
        assertEquals(0, hubs.first().stops)
        hubs.first().started(id); runCurrent()
        assertEquals(1, hubs.first().commands.count { it.first == "EndCall" && it.second.contains(id) })
        assertEquals(1, hubs.first().stops); assertEquals(0, hubs.last().stops)
        signaling.end(CallId(id), CallTerminationReason.Cancelled)
        assertEquals(1, hubs.first().commands.size); assertEquals(0, hubs.last().commands.size)
    }

    @Test fun superseded_start_and_disconnect_new_account_never_clean_on_new_hub() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val old = async { runCatching { signaling.startOutgoing(request()) } }; runCurrent()
        signaling.disconnect(); vault.value = session(subject = "new-subject"); signaling.connect()
        val fresh = async { signaling.startOutgoing(request()) }; runCurrent()
        hubs.last().started(otherId); runCurrent(); assertEquals(CallId(otherId), fresh.await().callId)
        hubs.first().started(id); runCurrent(); assertTrue(old.await().isFailure)
        assertEquals(1, hubs.first().commands.size); assertEquals(0, hubs.last().commands.size)
        assertTrue(hubs.last().connected)
    }

    @Test fun cancellation_before_success_does_not_drop_known_id() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val start = launch { signaling.startOutgoing(request()) }; runCurrent(); start.cancel(); runCurrent()
        hubs.first().started(id); runCurrent()
        assertEquals(1, hubs.first().commands.size)
    }

    @Test fun unresolved_sdk_work_releases_retired_transport_at_bounded_retention_without_claiming_end() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val rxClock = TestScheduler()
        val signaling = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
            { _, _ -> Hub().also { hubs += it } }, { 1_000L }, {}, rxClock)
        val start = async { runCatching { signaling.startOutgoing(request()) } }; runCurrent()
        signaling.disconnect(); runCurrent(); assertEquals(0, hubs.first().stops)
        advanceTimeBy(5_001); runCurrent(); assertTrue(start.await().isFailure)
        rxClock.advanceTimeBy(15, TimeUnit.SECONDS); runCurrent()
        assertEquals(1, hubs.first().stops); assertEquals(0, hubs.first().commands.size)
        assertFalse(hubs.first().startResult.hasObservers())
    }

    @Test fun same_hub_new_start_supersedes_old_and_prompt_result_cancellation_compensates() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val old = async { runCatching { signaling.startOutgoing(request()) } }; runCurrent()
        val hub = hubs.first(); val oldSubject = hub.startResult; val type = hub.startType
        hub.startResult = SingleSubject.create()
        val fresh = async { signaling.startOutgoing(request()) }; runCurrent()
        oldSubject.onSuccess(hub.gson.fromJson("""{"callId":"$id","calleeMembershipId":"peer","calleeDisplayName":"Peer"}""", type))
        runCurrent(); assertTrue(old.await().isFailure)
        hub.started(otherId)
        // Run the production result callback, then cancel before the awaiting task is dispatched.
        fresh.cancel(); runCurrent()
        assertEquals(2, hub.commands.count { it.first == "EndCall" })
        assertTrue(hub.connected)
    }

    @Test fun terminal_results_release_start_records_and_total_unresolved_work_is_capped() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        repeat(20) { index ->
            val callId = "12345678-1234-1234-1234-${index.toString().padStart(12, '0')}"
            val start = async { signaling.startOutgoing(request()) }; runCurrent()
            hubs.last().started(callId); runCurrent(); start.await()
            if (index % 2 == 0) {
                hubs.last().deliveryTerminal = true; signaling.deliveryStatus(CallId(callId))
            } else hubs.last().event("CallEnded", """{"callId":"$callId","reason":"remote"}""")
            runCurrent(); hubs.last().startResult = SingleSubject.create()
        }
        val unresolved = (1..4).map { async { runCatching { signaling.startOutgoing(request()) } }.also { runCurrent() } }
        assertFailsWith<IllegalStateException> { signaling.startOutgoing(request()) }
        assertEquals(24, hubs.sumOf { it.methods.count { it == "StartOutgoingCall" } })
        unresolved.forEach { it.cancel() }
    }

    @Test fun unknown_cleanup_never_connects_or_uses_a_new_principal() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        assertFailsWith<IllegalStateException> { signaling.end(CallId(id), CallTerminationReason.Cancelled) }
        assertTrue(hubs.isEmpty())
        signaling.connect(); signaling.disconnect(); vault.value = session(subject = "new-account"); signaling.connect()
        assertFailsWith<IllegalStateException> { signaling.end(CallId(id), CallTerminationReason.Cancelled) }
        assertTrue(hubs.all { it.commands.isEmpty() })
    }

    @Test fun canceled_connect_cannot_adopt_and_restore_cannot_reopen_after_disconnect() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>()
        val restored = CompletableDeferred<Unit>()
        val signaling = adapter(vault, hubs, backgroundScope) { restored.await(); true }
        val connecting = async { runCatching { signaling.connect() } }; runCurrent()
        signaling.disconnect(); restored.complete(Unit); runCurrent()
        assertTrue(connecting.await().isFailure); assertEquals(0, hubs.size)
    }

    @Test fun canceled_hub_start_is_retired_and_old_close_retry_cannot_connect_new_principal() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>()
        val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
        val signaling = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
            { _, _ -> Hub().also { hubs += it; if (hubs.size == 1) it.starting = ready } }, { 1_000L }, {})
        val connecting = launch { signaling.connect() }; runCurrent(); connecting.cancel(); runCurrent()
        ready.onComplete(); runCurrent(); assertEquals(1, hubs.first().stops)
        signaling.connect(); hubs.last().connected = false; hubs.last().closed(); runCurrent()
        vault.value = session(subject = "new-account")
        advanceTimeBy(2_000); runCurrent(); assertEquals(2, hubs.size)
    }

    @Test fun closed_same_principal_recovers_once_and_active_outgoing_ends_on_recovered_media_binding() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val events = mutableListOf<CallSignalingEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { signaling.events.collect { events += it } }
        val start = async { signaling.startOutgoing(request()) }; runCurrent(); hubs.first().started(id); runCurrent(); start.await()
        signaling.join(id, 1)
        hubs.first().connected = false; hubs.first().closed(); runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertEquals(listOf(CallSignalingEvent.Interrupted, CallSignalingEvent.Recovered), events)
        signaling.join(id, 3); signaling.end(CallId(id), CallTerminationReason.Local)
        assertTrue(hubs.first().commands.isEmpty()); assertEquals(1, hubs.last().commands.size)
    }

    @Test fun post_io_vault_change_rejects_incoming_without_publish_or_receipt() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        signaling.connect(); val result = SingleSubject.create<Any>(); hubs.first().incomingResult = result
        val incoming = async { runCatching { signaling.validateIncoming(CallId(id)) } }; runCurrent()
        vault.value = session(subject = "new-principal")
        result.onSuccess(hubs.first().gson.fromJson(offerJson(), hubs.first().incomingType)); runCurrent()
        assertTrue(incoming.await().isFailure); assertTrue(hubs.first().commands.isEmpty())
    }

    @Test fun validated_offer_rejects_invalid_ids_app_expiry_and_later_principal() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        signaling.connect()
        val ticket = signaling.validateIncoming(CallId(id.uppercase()))
        assertEquals(CallId(id), ticket.callId); assertTrue(signaling.isCurrent(ticket))
        assertFalse(ticket.toString().contains(id))
        for (json in listOf(offerJson(otherId), offerJson(app = "enpo"), offerJson(expiry = "bad"),
            offerJson(expiry = "1970-01-01T00:00:00Z"), offerJson(caller = ""), offerJson(caller = "not-a-membership"),
            offerJson(caller = "00000000-0000-0000-0000-000000000000"))) {
            hubs.first().incoming = json
            val error = assertFailsWith<IllegalStateException> { signaling.validateIncoming(CallId(id)) }
            assertEquals("Incoming call unavailable.", error.message)
        }
        assertFailsWith<IllegalStateException> { signaling.validateIncoming(CallId("1-1-1-1-1")) }
        vault.value = session(subject = "another")
        assertFalse(signaling.isCurrent(ticket)); assertEquals(0, hubs.first().commands.size)
    }

    @Test fun late_publication_after_credential_roll_is_quiet_and_regular_busy_behavior_is_retained() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val voice = object : VoiceRoomController {
            override val snapshot = MutableStateFlow(VoiceRoomSnapshot())
            override suspend fun join(roomId: String) = Unit
            override suspend fun leave() = Unit
            override suspend fun setMuted(muted: Boolean) = Unit
            override suspend fun signalingInterrupted() = Unit
            override suspend fun signalingRecovered() = Unit
        }
        val calls = CallSessionController(backgroundScope, signaling, voice)
        runCurrent(); val ticket = signaling.validateIncoming(CallId(id))
        vault.value = session("synthetic-2"); signaling.connect(); runCurrent()
        assertFalse(signaling.publishValidatedIncoming(ticket, calls)); assertEquals(CallState.Idle, calls.state.value.state)
        assertTrue(hubs.all { it.commands.isEmpty() })
        signaling.receiveIncoming(CallId(id)); runCurrent()
        assertEquals(CallState.Ringing, calls.state.value.state)
        hubs.last().incoming = offerJson(otherId)
        signaling.receiveIncoming(CallId(otherId)); runCurrent()
        assertEquals(1, hubs.last().commands.count { it.first == "EndCall" && it.second.contains("busy") })
    }

    @Test fun real_managed_voice_rollover_rejoins_higher_generation_retains_mute_and_both_active() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>()
        val voice = ManagedVoiceRoomController(backgroundScope, signaling, VoiceMediaPeerFactory { _, _, listener ->
            listeners += listener
            object : VoiceMediaPeer {
                override suspend fun createOffer() = "synthetic"
                override suspend fun acceptOfferAndCreateAnswer(sessionDescription: String) = "synthetic"
                override suspend fun acceptAnswer(sessionDescription: String) = Unit
                override suspend fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
                override fun setMuted(muted: Boolean) = Unit
                override suspend fun close() = Unit
            }
        }, logTopologyIdentifiers = false)
        val calls = CallSessionController(backgroundScope, signaling, voice)
        runCurrent(); signaling.connect()
        assertTrue(signaling.publishValidatedIncoming(signaling.validateIncoming(CallId(id)), calls))
        calls.acceptIncoming(calls.incomingOwner(CallId(id))!!); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        calls.setMuted(true); val generation = voice.snapshot.value.generation
        assertEquals(CallState.Active, calls.state.value.state)
        vault.value = session("synthetic-2"); signaling.connect(); runCurrent()
        assertTrue(voice.snapshot.value.generation > generation)
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(VoiceRoomState.Connected, voice.snapshot.value.state); assertEquals(CallState.Active, calls.state.value.state)
        assertTrue(calls.state.value.media.muted)
        val joins = hubs.sumOf { it.methods.count { it == "JoinCall" } }
        calls.signalingRecovered(); assertEquals(joins, hubs.sumOf { it.methods.count { it == "JoinCall" } })
    }

    private fun managed(scope: CoroutineScope, signaling: AndroidCallingSignaling, listeners: MutableList<VoiceMediaPeerListener>) =
        ManagedVoiceRoomController(scope, signaling, VoiceMediaPeerFactory { _, _, listener ->
            listeners += listener
            object : VoiceMediaPeer {
                override suspend fun createOffer() = "synthetic"
                override suspend fun acceptOfferAndCreateAnswer(sessionDescription: String) = "synthetic"
                override suspend fun acceptAnswer(sessionDescription: String) = Unit
                override suspend fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
                override fun setMuted(muted: Boolean) = Unit
                override suspend fun close() = Unit
            }
        }, logTopologyIdentifiers = false)

    private class Presentation : CallPlatformLifecycle {
        val shown = mutableListOf<CallId>()
        val owners = mutableListOf<CallOwner>()
        val callers = mutableListOf<CallParticipant>()
        val ended = mutableListOf<CallOwner>()
        var starts = 0
        var starting: suspend () -> Unit = {}
        var show: suspend (CallOwner, CallId) -> Unit = { _, _ -> }
        override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) {
            shown += callId; owners += owner; callers += participant; show(owner, callId)
        }
        override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) { starts++; starting() }
        override suspend fun markActive() = Unit
        override suspend fun requestRoute(route: CallAudioRoute) = route
        override suspend fun end(reason: CallTerminationReason) = Unit
        override suspend fun end(owner: CallOwner, reason: CallTerminationReason, mediaCleanup: CallCleanupResult): CallCleanupResult {
            ended += owner; return CallCleanupResult.Succeeded
        }
    }

    private class CountedVoice(private val actual: VoiceRoomController) : VoiceRoomController by actual {
        var leaves = 0
        override suspend fun leave() { leaves++; actual.leave() }
    }

    @Test fun raw_second_loss_during_real_recovery_ice_cannot_adopt_failed_generation_or_end_call() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signaling, listeners)
        val calls = CallSessionController(backgroundScope, signaling, voice)
        val callStates = mutableListOf<CallState>(); val voiceStates = mutableListOf<VoiceRoomState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { calls.state.collect { callStates += it.state } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { voice.snapshot.collect { voiceStates += it.state } }
        runCurrent(); assertTrue(signaling.publishValidatedIncoming(signaling.validateIncoming(CallId(id)), calls))
        calls.acceptIncoming(calls.incomingOwner(CallId(id))!!); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent(); calls.setMuted(true)
        val firstGeneration = voice.snapshot.value.generation
        vault.value = session("synthetic-2"); signaling.connect()
        val recoveryHub = hubs.last(); val blocked = SingleSubject.create<Any>(); recoveryHub.iceResult = blocked
        runCurrent(); assertEquals(1, recoveryHub.methods.count { it == "GetCallIceConfiguration" })
        // This callback occurs while the *sequential production collector* is suspended in ICE.
        recoveryHub.connected = false; recoveryHub.closed()
        blocked.onError(IllegalStateException("synthetic retired ICE failure")); runCurrent()
        assertTrue(VoiceRoomState.Failed in voiceStates); assertFalse(CallState.Failed in callStates)
        assertEquals(CallState.Connecting, calls.state.value.state)
        assertTrue(hubs.all { hub -> hub.commands.none { it.first == "EndCall" } })
        advanceTimeBy(1_001); runCurrent()
        assertEquals(3, hubs.size); assertEquals(1, hubs.last().methods.count { it == "JoinCall" })
        assertTrue(voice.snapshot.value.generation > firstGeneration); assertTrue(voice.snapshot.value.muted)
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state); assertEquals(VoiceRoomState.Connected, voice.snapshot.value.state)
        assertTrue(calls.state.value.media.muted)
        val joins = hubs.sumOf { hub -> hub.methods.count { it == "JoinCall" } }
        calls.signalingRecovered(); runCurrent(); assertEquals(joins, hubs.sumOf { hub -> hub.methods.count { it == "JoinCall" } })
        assertTrue(hubs.all { hub -> hub.commands.none { it.first == "EndCall" } })
    }

    @Test fun callback_fifo_and_ingressed_terminal_suppress_offer_before_presentation_and_lookup() = runTest {
        val hubs = mutableListOf<Hub>(); val signaling = adapter(Vault(session()), hubs, backgroundScope)
        val voice = managed(backgroundScope, signaling, mutableListOf()); val platform = Presentation()
        val calls = CallSessionController(backgroundScope, signaling, voice, platform)
        val events = mutableListOf<CallSignalingEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { signaling.events.collect { events += it } }
        runCurrent(); signaling.connect(); val hub = hubs.single()
        hub.event("CallOffered", offerJson()); hub.event("CallEnded", """{"callId":"$id","reason":"cancelled"}""")
        runCurrent()
        assertIs<CallSignalingEvent.IncomingOffered>(events[0]); assertIs<CallSignalingEvent.Cancelled>(events[1])
        assertTrue(platform.shown.isEmpty()); assertEquals(CallState.Idle, calls.state.value.state)
        assertFalse("GetIncomingCall" in hub.methods); assertTrue(hub.commands.isEmpty())
    }

    @Test fun buffered_old_account_offer_terminal_and_recovery_cannot_cross_logout_relogin() = runTest {
        for (newSubject in listOf("subject", "different-subject")) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
            val platform = Presentation(); val hold = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
            val voice = managed(backgroundScope, signaling, mutableListOf()); val calls = CallSessionController(backgroundScope, signaling, voice, platform)
            platform.show = { _, call -> if (call.value == id) { entered.complete(Unit); hold.await() } }
            runCurrent(); signaling.connect(); val old = hubs.single()
            old.event("CallOffered", offerJson()); entered.await()
            old.event("CallOffered", offerJson(otherId)); old.event("CallEnded", """{"callId":"$otherId","reason":"remote"}""")
            old.connected = false; old.closed(); runCurrent()
            calls.clearForAccountChange(); signaling.disconnect(); vault.value = null
            vault.value = session("new-login", newSubject); signaling.connect()
            hold.complete(Unit); runCurrent()
            assertEquals(listOf(CallId(id)), platform.shown); assertEquals(CallState.Idle, calls.state.value.state)
            assertTrue(hubs.all { it.commands.isEmpty() }); assertFalse("GetIncomingCall" in hubs.last().methods)
            hubs.last().event("CallOffered", offerJson(otherId)); runCurrent()
            assertEquals(CallId(otherId), calls.state.value.callId); assertEquals(CallState.Ringing, calls.state.value.state)
            assertTrue(hubs.all { it.commands.isEmpty() })
        }
    }

    @Test fun queued_same_account_offer_uses_one_fresh_replacement_read_and_quiet_admission() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val platform = Presentation(); val hold = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signaling, managed(backgroundScope, signaling, mutableListOf()), platform)
        platform.show = { _, call -> if (call.value == id) { entered.complete(Unit); hold.await() } }
        runCurrent(); signaling.connect(); val old = hubs.single()
        old.event("CallOffered", offerJson()); entered.await(); old.event("CallOffered", offerJson(otherId))
        calls.dismissIncoming(CallId(id), CallTerminationReason.Cancelled)
        vault.value = session("synthetic-2"); signaling.connect(); hubs.last().incoming = offerJson(otherId)
        hold.complete(Unit); runCurrent()
        assertEquals(listOf(CallId(id), CallId(otherId)), platform.shown)
        assertEquals(CallState.Ringing, calls.state.value.state); assertEquals(CallId(otherId), calls.state.value.callId)
        assertEquals(1, hubs.last().methods.count { it == "GetIncomingCall" }); assertEquals(1, old.methods.count { it == "GetIncomingCall" })
        assertTrue(hubs.all { it.commands.isEmpty() })
        // Pending media-free incoming remains answerable after another ordinary credential roll.
        val owner = calls.incomingOwner(CallId(otherId))!!
        vault.value = session("synthetic-3"); signaling.connect(); runCurrent()
        assertEquals(CallState.Ringing, calls.state.value.state)
        assertIs<StartCallResult.Started>(calls.acceptIncoming(owner))
    }

    @Test fun queued_offer_terminal_before_or_during_probe_and_second_roll_never_publish_or_second_lookup() = runTest {
        for (hazard in listOf("before", "during", "second-roll")) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
            val platform = Presentation(); val hold = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
            val calls = CallSessionController(backgroundScope, signaling, managed(backgroundScope, signaling, mutableListOf()), platform)
            platform.show = { _, call -> if (call.value == id) { entered.complete(Unit); hold.await() } }
            runCurrent(); signaling.connect(); hubs.first().event("CallOffered", offerJson()); entered.await()
            hubs.first().event("CallOffered", offerJson(otherId))
            calls.dismissIncoming(CallId(id), CallTerminationReason.Cancelled)
            if (hazard == "before") hubs.first().event("CallEnded", """{"callId":"$otherId","reason":"remote"}""")
            vault.value = session("synthetic-2"); signaling.connect()
            val replacement = hubs.last(); val probe = SingleSubject.create<Any>(); replacement.incomingResult = probe
            hold.complete(Unit); runCurrent()
            if (hazard != "before") {
                assertEquals(1, replacement.methods.count { it == "GetIncomingCall" })
                if (hazard == "during") replacement.event("CallEnded", """{"callId":"$otherId","reason":"remote"}""")
                else { vault.value = session("synthetic-3"); signaling.connect() }
                probe.onSuccess(replacement.gson.fromJson(offerJson(otherId), replacement.incomingType)); runCurrent()
            }
            assertEquals(listOf(CallId(id)), platform.shown); assertEquals(CallState.Idle, calls.state.value.state)
            assertEquals(if (hazard == "before") 1 else 2, hubs.sumOf { it.methods.count { method -> method == "GetIncomingCall" } })
            assertTrue(hubs.all { it.commands.isEmpty() })
        }
    }

    @Test fun public_incoming_late_vault_switch_is_quiet_and_timestamp_parsers_accept_utc_and_offset() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        signaling.connect(); val hub = hubs.single()
        for (timestamp in listOf("2099-01-01T00:00:00Z", "2099-01-01T02:00:00+02:00")) {
            hub.incoming = offerJson(expiry = timestamp)
            assertEquals(4_070_908_800_000L, signaling.validateIncoming(CallId(id)).expiresAtEpochMillis)
            hub.deliveryTimestamp = timestamp
            assertEquals(4_070_908_800_000L, signaling.deliveryStatus(CallId(id))?.updatedAtEpochMillis)
        }
        hub.deliveryTimestamp = "bad"; assertNull(signaling.deliveryStatus(CallId(id))?.updatedAtEpochMillis)
        hub.deliveryTimestamp = "1970-01-01T00:00:00Z"; assertEquals(0L, signaling.deliveryStatus(CallId(id))?.updatedAtEpochMillis)
        val probe = SingleSubject.create<Any>(); hub.incomingResult = probe
        val incoming = async { signaling.receiveIncoming(CallId(id)) }; runCurrent()
        vault.value = session(subject = "new-account")
        probe.onSuccess(hub.gson.fromJson(offerJson(), hub.incomingType)); incoming.await(); runCurrent()
        assertTrue(hub.commands.isEmpty())
    }

    @Test fun hundreds_of_late_canceled_starts_finish_once_release_capacity_and_bound_cleanup_state() = runTest {
        val hubs = mutableListOf<Hub>(); val signaling = adapter(Vault(session()), hubs, backgroundScope)
        repeat(300) { index ->
            val start = launch { signaling.startOutgoing(request()) }; runCurrent()
            start.cancelAndJoin()
            val hub = hubs.single(); val callId = "12345678-1234-1234-1234-${index.toString().padStart(12, '0')}"
            hub.started(callId); runCurrent()
            signaling.end(CallId(callId), CallTerminationReason.Cancelled)
            assertEquals(index + 1, hub.commands.count { it.first == "EndCall" })
            assertFalse(hub.startResult.hasObservers()); hub.startResult = SingleSubject.create()
        }
        fun field(name: String) = AndroidCallingSignaling::class.java.getDeclaredField(name).apply { isAccessible = true }.get(signaling)
        assertEquals(0, field("pendingStarts")); assertEquals(256, (field("endedStarts") as Set<*>).size)
        assertTrue((field("startBindings") as Map<*, *>).isEmpty())
        assertEquals(0, hubs.single().stops); assertTrue(hubs.single().connected)
    }

    @Test fun queued_old_episode_cannot_reconnect_a_new_owner_born_after_its_watermark() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signaling, listeners)
        val calls = CallSessionController(backgroundScope, signaling, voice)
        runCurrent(); assertTrue(signaling.publishValidatedIncoming(signaling.validateIncoming(CallId(id)), calls))
        calls.acceptIncoming(calls.incomingOwner(CallId(id))!!); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        // Queue a complete old episode without dispatching the session's collector.
        vault.value = session("synthetic-2"); signaling.connect()
        calls.end(); calls.dismissTerminal()
        val start = async(start = CoroutineStart.UNDISPATCHED) { calls.start(request()) }
        runCurrent(); hubs.last().started(otherId); assertIs<StartCallResult.Started>(start.await()); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallId(otherId), calls.state.value.callId); assertEquals(CallState.Active, calls.state.value.state)
        assertEquals(2, hubs.sumOf { it.methods.count { method -> method == "JoinCall" } })
        assertEquals(1, hubs.sumOf { it.commands.count { command -> command.first == "EndCall" } })
    }

    @Test fun queued_offer_waits_for_already_starting_replacement_without_deadlocking_event_reader() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
        val signaling = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
            { _, _ -> Hub().also { hubs += it; it.incoming = offerJson(otherId); if (hubs.size == 2) it.starting = ready } }, { 1_000L }, {})
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        platform.show = { _, call -> if (call.value == id) { entered.complete(Unit); hold.await() } }
        val calls = CallSessionController(backgroundScope, signaling, managed(backgroundScope, signaling, mutableListOf()), platform)
        runCurrent(); signaling.connect(); hubs.first().event("CallOffered", offerJson()); entered.await()
        hubs.first().event("CallOffered", offerJson(otherId)); vault.value = session("synthetic-2")
        calls.dismissIncoming(CallId(id), CallTerminationReason.Cancelled)
        val connecting = async { signaling.connect() }; runCurrent()
        hold.complete(Unit); runCurrent()
        assertEquals(CallState.Idle, calls.state.value.state); assertFalse("GetIncomingCall" in hubs.last().methods)
        ready.onComplete(); connecting.await(); runCurrent()
        assertEquals(CallState.Ringing, calls.state.value.state); assertEquals(CallId(otherId), calls.state.value.callId)
        assertEquals(1, hubs.last().methods.count { it == "GetIncomingCall" })
    }

    @Test fun competing_owner_during_revalidation_wins_without_busy_or_cleanup_on_new_call() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        platform.show = { _, call -> if (call.value == id) { entered.complete(Unit); hold.await() } }
        val calls = CallSessionController(backgroundScope, signaling, managed(backgroundScope, signaling, mutableListOf()), platform)
        runCurrent(); signaling.connect(); hubs.first().event("CallOffered", offerJson()); entered.await()
        hubs.first().event("CallOffered", offerJson(otherId)); vault.value = session("synthetic-2"); signaling.connect()
        calls.dismissIncoming(CallId(id), CallTerminationReason.Cancelled)
        val replacement = hubs.last(); val probe = SingleSubject.create<Any>(); replacement.incomingResult = probe
        hold.complete(Unit); runCurrent()
        val newId = "12345678-1234-1234-1234-123456789abe"
        val start = async { calls.start(request()) }; runCurrent(); replacement.started(newId); start.await(); runCurrent()
        probe.onSuccess(replacement.gson.fromJson(offerJson(otherId), replacement.incomingType)); runCurrent()
        assertEquals(CallId(newId), calls.state.value.callId); assertEquals(listOf(CallId(id)), platform.shown)
        assertTrue(hubs.all { it.commands.none { command -> command.first == "EndCall" || command.first == "ConfirmIncomingReceipt" } })
    }

    @Test fun ingressed_terminal_proof_survives_ordinary_tombstone_retention_while_offer_is_buffered() = runTest {
        val hubs = mutableListOf<Hub>(); val signaling = adapter(Vault(session()), hubs, backgroundScope)
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        platform.show = { _, call -> if (call.value == id) { entered.complete(Unit); hold.await() } }
        val calls = CallSessionController(backgroundScope, signaling, managed(backgroundScope, signaling, mutableListOf()), platform)
        runCurrent(); signaling.connect(); val hub = hubs.single()
        hub.event("CallOffered", offerJson()); entered.await()
        hub.event("CallOffered", offerJson(otherId)); hub.event("CallEnded", """{"callId":"$otherId","reason":"remote"}""")
        repeat(300) { index ->
            hub.event("CallEnded", """{"callId":"12345678-1234-1234-1234-${index.toString().padStart(12, '0')}","reason":"remote"}""")
        }
        hold.complete(Unit); runCurrent()
        assertEquals(listOf(CallId(id)), platform.shown); assertEquals(CallId(id), calls.state.value.callId)
        assertTrue(hub.commands.isEmpty()); assertEquals(1, hub.methods.count { it == "GetIncomingCall" })
    }

    @Test fun failed_snapshot_after_raw_loss_cannot_end_previously_recovered_generation_before_loss_dispatch() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signaling = adapter(vault, hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signaling, listeners)
        val immediateSession = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val calls = CallSessionController(immediateSession, signaling, voice)
        assertTrue(signaling.publishValidatedIncoming(signaling.validateIncoming(CallId(id)), calls))
        calls.acceptIncoming(calls.incomingOwner(CallId(id))!!)
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        vault.value = session("synthetic-2"); signaling.connect(); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state)
        hubs.last().connected = false; hubs.last().closed()
        // Media snapshots are consumed immediately; the adapter's ordered dispatcher
        // deliberately has not run yet. The source guard must already be invalid.
        listeners.last().onConnectionState(VoicePeerConnectionState.Failed)
        assertEquals(CallState.Active, calls.state.value.state)
        assertTrue(hubs.all { it.commands.none { command -> command.first == "EndCall" } })
        runCurrent(); advanceTimeBy(1_001); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state)
        assertEquals(3, hubs.sumOf { it.methods.count { method -> method == "JoinCall" } })
        assertTrue(hubs.all { it.commands.none { command -> command.first == "EndCall" } })
    }

    @Test fun first_raw_loss_fences_initial_outgoing_and_incoming_media_before_ordered_interruption_dispatch() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
            val immediate = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
            val calls = CallSessionController(immediate, signal, voice)
            if (incoming) {
                assertTrue(signal.publishValidatedIncoming(signal.validateIncoming(CallId(id)), calls))
                assertIs<StartCallResult.Started>(calls.acceptIncoming(calls.incomingOwner(CallId(id))!!))
            } else {
                val start = async { calls.start(request()) }; runCurrent(); hubs.single().started(id)
                assertIs<StartCallResult.Started>(start.await())
            }
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent(); calls.setMuted(true)
            val initial = voice.snapshot.value.generation
            hubs.single().connected = false; hubs.single().closed()
            listeners.last().onConnectionState(VoicePeerConnectionState.Failed)
            assertEquals(CallState.Active, calls.state.value.state)
            assertTrue(hubs.single().commands.none { it.first == "EndCall" })
            runCurrent(); advanceTimeBy(1_001); runCurrent()
            assertTrue(voice.snapshot.value.generation > initial)
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            assertEquals(CallState.Active, calls.state.value.state); assertTrue(calls.state.value.media.muted)
            assertEquals(2, hubs.sumOf { it.methods.count { method -> method == "JoinCall" } })
            assertTrue(hubs.all { it.commands.none { command -> command.first == "EndCall" } })
        }
    }

    @Test fun genuine_current_initial_peer_failure_still_cleans_exactly_once() = runTest {
        val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners))
        runCurrent(); assertTrue(signal.publishValidatedIncoming(signal.validateIncoming(CallId(id)), calls))
        calls.acceptIncoming(calls.incomingOwner(CallId(id))!!); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Failed); runCurrent()
        assertEquals(CallState.Failed, calls.state.value.state)
        assertEquals(1, hubs.single().commands.count { it.first == "EndCall" })
    }

    @Test fun direct_terminal_push_cancels_private_cold_and_warm_presentation_even_after_tombstone_eviction() = runTest {
        for (cold in listOf(false, true)) {
            val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
            val platform = Presentation(); val entered = CompletableDeferred<CallOwner>(); val hold = CompletableDeferred<Unit>()
            val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
            platform.show = { owner, call ->
                assertEquals(owner, calls.incomingOwner(call)); calls.confirmIncomingPresented(call)
                entered.complete(owner); hold.await()
            }
            runCurrent(); signal.connect()
            val publication = if (cold) async { signal.publishValidatedIncoming(signal.validateIncoming(CallId(id)), calls) } else null
            if (!cold) hubs.single().event("CallOffered", offerJson())
            val owner = entered.await(); calls.dismissIncoming(CallId(id), CallTerminationReason.Cancelled)
            repeat(300) { signal.noteIncomingDismissed(CallId("12345678-1234-1234-1234-${it.toString().padStart(12, '0')}")) }
            hold.complete(Unit); if (cold) assertFalse(publication!!.await()); runCurrent()
            assertEquals(CallState.Idle, calls.state.value.state); assertNull(calls.incomingOwner(CallId(id)))
            assertTrue(owner in platform.ended); assertEquals(0, platform.starts); assertTrue(hubs.single().commands.isEmpty())
        }
    }

    @Test fun direct_push_suppresses_queued_offer_and_late_lookup_without_transferring_unbound_authority() = runTest {
        val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
        signal.noteIncomingDismissed(CallId(id)) // No binding/lookup: no authority.
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
        platform.show = { _, _ -> entered.complete(Unit); hold.await() }
        runCurrent(); signal.connect(); val hub = hubs.single()
        hub.event("CallOffered", offerJson()); entered.await() // Unbound push did not poison first login.
        hub.event("CallOffered", offerJson(otherId)); calls.dismissIncoming(CallId(otherId), CallTerminationReason.Cancelled)
        calls.dismissIncoming(CallId(id), CallTerminationReason.Cancelled); hold.complete(Unit); runCurrent()
        assertEquals(listOf(CallId(id)), platform.shown); assertEquals(CallState.Idle, calls.state.value.state)
        val probe = SingleSubject.create<Any>(); hub.incomingResult = probe
        val lateId = "12345678-1234-1234-1234-123456789abe"
        val lookup = async { signal.receiveIncoming(CallId(lateId)) }; runCurrent()
        calls.dismissIncoming(CallId(lateId), CallTerminationReason.Cancelled)
        repeat(300) { signal.noteIncomingDismissed(CallId("12345678-1234-1234-1234-${it.toString().padStart(12, '0')}")) }
        probe.onSuccess(hub.gson.fromJson(offerJson(lateId), hub.incomingType)); lookup.await(); runCurrent()
        assertEquals(listOf(CallId(id)), platform.shown); assertTrue(hub.commands.isEmpty())
    }

    @Test fun sibling_terminal_push_does_not_end_reserved_answer_or_active_media() = runTest {
        val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners))
        runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
        val ack = io.reactivex.rxjava3.subjects.CompletableSubject.create(); hubs.single().commandResult = { if (it == "AnswerIncomingCall") ack else Completable.complete() }
        val answer = async { signal.withIncomingActionAuthority(offer, { true }) { calls.acceptIncoming(calls.incomingOwner(CallId(id))!!, { true }) } }
        runCurrent(); assertEquals(CallState.Answering, calls.state.value.state)
        calls.dismissIncoming(CallId(id), CallTerminationReason.Remote); ack.onComplete(); assertIs<StartCallResult.Started>(answer.await()); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        calls.dismissIncoming(CallId(id), CallTerminationReason.Remote); calls.dismissIncoming(CallId(otherId), CallTerminationReason.Cancelled)
        assertEquals(CallState.Active, calls.state.value.state); assertTrue(hubs.single().commands.none { it.first == "EndCall" })
    }

    @Test fun own_blocked_presentation_rolls_once_to_fresh_caller_and_exact_native_owner_then_one_receipt() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
        platform.show = { _, call ->
            calls.confirmIncomingPresented(call)
            if (platform.shown.size == 1) { entered.complete(Unit); hold.await() }
            repeat(3) { assertEquals(call, signal.validateIncoming(call).callId) } // Real native ticket issue reuses its structured proof.
        }
        runCurrent(); signal.connect(); hubs.single().event("CallOffered", offerJson()); entered.await()
        vault.value = session("synthetic-2"); signal.connect()
        val freshCaller = "bbbbbbbb-1234-1234-1234-123456789abc"; hubs.last().incoming = offerJson(caller = freshCaller)
        hold.complete(Unit); runCurrent()
        assertEquals(listOf(CallId(id), CallId(id)), platform.shown)
        assertNotEquals(platform.owners.first(), platform.owners.last()); assertTrue(platform.owners.first() in platform.ended)
        assertFalse(platform.owners.last() in platform.ended); assertEquals(freshCaller, calls.state.value.participant?.membershipId)
        assertEquals(CallState.Ringing, calls.state.value.state); assertEquals(1, hubs.last().methods.count { it == "GetIncomingCall" })
        assertEquals(1, hubs.sumOf { it.commands.count { command -> command.first == "ConfirmIncomingReceipt" } })
        assertTrue(hubs.all { it.commands.none { command -> command.first in setOf("EndCall", "AnswerIncomingCall", "RejectIncomingCall") } })
    }

    @Test fun own_presentation_replacement_never_survives_terminal_second_roll_or_competing_owner() = runTest {
        for (hazard in listOf("terminal", "second-roll", "competition")) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>()
            val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
            platform.show = { _, _ -> entered.complete(Unit); hold.await() }
            runCurrent(); signal.connect(); hubs.single().event("CallOffered", offerJson()); entered.await()
            vault.value = session("synthetic-2"); signal.connect(); val replacement = hubs.last()
            val probe = SingleSubject.create<Any>(); replacement.incomingResult = probe
            hold.complete(Unit); runCurrent(); assertEquals(1, replacement.methods.count { it == "GetIncomingCall" })
            when (hazard) {
                "terminal" -> calls.dismissIncoming(CallId(id), CallTerminationReason.Remote)
                "second-roll" -> { vault.value = session("synthetic-3"); signal.connect() }
                else -> { val start = async { calls.start(request()) }; runCurrent(); replacement.started(otherId); start.await() }
            }
            probe.onSuccess(replacement.gson.fromJson(offerJson(), replacement.incomingType)); runCurrent()
            assertEquals(listOf(CallId(id)), platform.shown)
            assertEquals(1, hubs.drop(1).sumOf { it.methods.count { method -> method == "GetIncomingCall" } })
            assertTrue(hubs.all { it.commands.isEmpty() })
            assertEquals(if (hazard == "competition") CallId(otherId) else null, calls.state.value.callId)
        }
    }

    @Test fun real_server_expiry_retires_offline_ringing_locally_and_cannot_expire_answered_or_new_call() = runTest {
        for (answer in listOf(false, true)) {
            val hubs = mutableListOf<Hub>(); val vault = Vault(session())
            val clockBase = testScheduler.currentTime
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also { hubs += it; it.incoming = offerJson(expiry = "1970-01-01T00:00:02Z") } }, { 1_000L + testScheduler.currentTime - clockBase }, {})
            val platform = Presentation(); val listeners = mutableListOf<VoiceMediaPeerListener>()
            val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners), platform, { 1_000L + testScheduler.currentTime - clockBase })
            runCurrent(); signal.connect(); hubs.single().event("CallOffered", offerJson(expiry = "1970-01-01T00:00:02Z")); runCurrent()
            val owner = calls.incomingOwner(CallId(id))!!
            if (answer) { calls.acceptIncoming(owner); runCurrent(); listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent() }
            else { hubs.single().connected = false } // No hub terminal or loss callback.
            advanceTimeBy(1_001); runCurrent()
            assertEquals(if (answer) CallState.Active else CallState.Expired, calls.state.value.state)
            assertEquals(!answer, owner in platform.ended)
            assertTrue(hubs.single().commands.none { it.first in setOf("EndCall", "RejectIncomingCall") })
            if (!answer) {
                hubs.single().connected = true; hubs.single().event("CallOffered", offerJson(otherId)); runCurrent()
                assertEquals(CallId(otherId), calls.state.value.callId); assertEquals(CallState.Ringing, calls.state.value.state)
                assertFalse(platform.owners.last() in platform.ended)
            }
        }
    }

    @Test fun checked_answer_and_reject_dispatch_actual_sdk_once_in_their_reserved_phase() = runTest {
        for (answer in listOf(false, true)) {
            val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners))
            runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
            val owner = calls.incomingOwner(CallId(id))!!; var factories = 0; var acknowledgements = 0
            val method = if (answer) "AnswerIncomingCall" else "RejectIncomingCall"
            hubs.single().commandFactory = { command -> if (command == method) {
                factories++; assertEquals(if (answer) CallState.Answering else CallState.Ending, calls.state.value.state)
            } }
            signal.withIncomingActionAuthority(offer, { true }) {
                if (answer) assertIs<StartCallResult.Started>(calls.acceptIncoming(owner, { true }) { acknowledgements++; true })
                else calls.rejectIncoming(owner) { true }
            }
            assertEquals(1, factories); assertEquals(1, hubs.single().commands.count { it.first == method })
            assertEquals(if (answer) 1 else 0, acknowledgements)
            assertEquals(if (answer) 1 else 0, hubs.single().methods.count { it == "JoinCall" })
            assertTrue(hubs.single().commands.none { it.first == "EndCall" })
        }
    }

    @Test fun checked_actions_recheck_pure_caller_guard_after_waiting_for_session_mutex() = runTest {
        for (answer in listOf(false, true)) {
            val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
            val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()))
            runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
            val owner = calls.incomingOwner(CallId(id))!!; var allowed = true; var factories = 0
            hubs.single().commandFactory = { factories++ }
            val mutex = CallSessionController::class.java.getDeclaredField("operation").apply { isAccessible = true }.get(calls) as kotlinx.coroutines.sync.Mutex
            mutex.lock()
            val attempt = async { signal.withIncomingActionAuthority(offer, { true }) {
                if (answer) calls.acceptIncoming(owner, { allowed }) else calls.rejectIncoming(owner) { allowed }
            } }
            runCurrent(); allowed = false; mutex.unlock(); attempt.await(); runCurrent()
            assertEquals(0, factories); assertTrue(hubs.single().commands.isEmpty()); assertEquals(CallState.Ringing, calls.state.value.state)
        }
    }

    @Test fun refusal_or_cancellation_at_vault_wait_is_unsent_without_eager_sdk_or_cleanup_and_rearms_valid_offer() = runTest {
        for (answer in listOf(false, true)) for (hazard in listOf("host", "expiry", "account", "cancel", "terminal")) {
            var clock = 1_000L
            val vault = Vault(session()); val hubs = mutableListOf<Hub>()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also { hubs += it; it.incoming = offerJson(expiry = "1970-01-01T00:00:03Z") } }, { clock }, {})
            val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform, { clock })
            runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
            val owner = calls.incomingOwner(CallId(id))!!; var allowed = true; var factories = 0
            hubs.single().commandFactory = { factories++ }
            val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>(); var first = true
            vault.beforeRestore = {
                if (first && calls.state.value.state in setOf(CallState.Answering, CallState.Ending)) {
                    first = false; entered.complete(Unit); hold.await()
                }
            }
            val attempt = async { runCatching { signal.withIncomingActionAuthority(offer, { allowed }) {
                if (answer) calls.acceptIncoming(owner, { allowed }) else calls.rejectIncoming(owner) { allowed }
            } } }
            entered.await()
            when (hazard) {
                "host" -> allowed = false
                "expiry" -> clock = 3_001L
                "account" -> vault.value = session(subject = "new-subject")
                "cancel" -> attempt.cancel()
                else -> hubs.single().event("CallEnded", """{"callId":"$id","reason":"cancelled"}""")
            }
            hold.complete(Unit); if (hazard == "cancel") attempt.join() else attempt.await(); runCurrent()
            assertEquals(0, factories, "$answer/$hazard"); assertTrue(hubs.single().commands.isEmpty(), "$answer/$hazard")
            assertFalse("JoinCall" in hubs.single().methods); assertEquals(0, platform.starts)
            if (hazard in setOf("host", "cancel")) {
                assertEquals(CallState.Ringing, calls.state.value.state)
                clock = 3_001L; advanceTimeBy(2_001); runCurrent()
                assertEquals(CallState.Expired, calls.state.value.state)
            } else assertFalse(calls.state.value.state in setOf(CallState.Ringing, CallState.Answering, CallState.Ending))
        }
    }

    @Test fun successful_answer_checkpoint_precedes_slow_media_and_survives_telecom_deadline() = runTest {
        val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
        val platform = Presentation(); val listeners = mutableListOf<VoiceMediaPeerListener>()
        val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners), platform)
        runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
        val owner = calls.incomingOwner(CallId(id))!!; val ice = SingleSubject.create<Any>(); val hub = hubs.single(); hub.iceResult = ice
        var checkpoint = false; var callsToCheckpoint = 0
        val applicationWork = async { signal.withIncomingActionAuthority(offer, { true }) {
            calls.acceptIncoming(owner, { true }) {
                assertEquals(0, platform.starts); assertFalse("GetCallIceConfiguration" in hub.methods)
                callsToCheckpoint++; checkpoint = true; true
            }
        } }
        runCurrent(); assertTrue(checkpoint); assertFalse(applicationWork.isCompleted)
        advanceTimeBy(2_001); runCurrent(); assertTrue(hub.commands.none { it.first == "EndCall" })
        val iceType = Class.forName("com.botglobal.nqrb.calling.IceConfigurationDto")
        ice.onSuccess(hub.gson.fromJson("""{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}""", iceType))
        assertIs<StartCallResult.Started>(applicationWork.await()); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state); assertEquals(1, callsToCheckpoint)
        assertTrue(hub.commands.none { it.first == "EndCall" })
    }

    @Test fun refused_throwing_or_retired_answer_ack_compensates_once_only_on_original_transport_without_media() = runTest {
        for (hazard in listOf("false", "throw", "roll", "cancel-after-submit", "late-ack")) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
            runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
            val owner = calls.incomingOwner(CallId(id))!!; val old = hubs.single()
            val ack = io.reactivex.rxjava3.subjects.CompletableSubject.create()
            old.commandResult = { if (it == "AnswerIncomingCall") ack else Completable.complete() }
            var checkpoints = 0
            val answer = async { runCatching { signal.withIncomingActionAuthority(offer, { true }) {
                calls.acceptIncoming(owner, { true }) { checkpoints++; if (hazard == "throw") error("synthetic"); false }
            } } }
            runCurrent(); assertEquals(1, old.commands.count { it.first == "AnswerIncomingCall" })
            if (hazard in setOf("roll", "cancel-after-submit", "late-ack")) {
                vault.value = session("synthetic-2"); signal.connect(); runCurrent()
                assertEquals(0, old.stops) // Command's bounded lease retains its origin.
            }
            if (hazard == "cancel-after-submit") { answer.cancel(); answer.join() }
            if (hazard == "late-ack") { advanceTimeBy(5_001); runCurrent(); answer.await() }
            ack.onComplete(); if (hazard != "cancel-after-submit") answer.await(); runCurrent()
            assertEquals(1, old.commands.count { it.first == "EndCall" && it.second.contains(id) })
            assertEquals(0, platform.starts); assertTrue(hubs.all { "JoinCall" !in it.methods })
            if (hubs.size > 1) { assertTrue(hubs.last().commands.isEmpty()); assertEquals(0, hubs.last().stops) }
            assertEquals(if (hazard in setOf("false", "throw")) 1 else 0, checkpoints)
        }
    }

    @Test fun owner_lost_before_known_ack_keeps_new_account_call_and_compensates_original_only_once() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
        val platform = Presentation(); val listeners = mutableListOf<VoiceMediaPeerListener>()
        val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners), platform)
        runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
        val owner = calls.incomingOwner(CallId(id))!!; val original = hubs.single()
        val ack = io.reactivex.rxjava3.subjects.CompletableSubject.create()
        original.commandResult = { if (it == "AnswerIncomingCall") ack else Completable.complete() }
        var checkpoints = 0
        val action = async { signal.withIncomingActionAuthority(offer, { true }) { calls.acceptIncoming(owner, { true }) { checkpoints++; true } } }
        runCurrent(); calls.clearForAccountChange(); signal.disconnect(); vault.value = session(subject = "new-account"); signal.connect()
        val replacement = hubs.last(); val start = async { calls.start(request()) }; runCurrent(); replacement.started(otherId); start.await(); runCurrent()
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        ack.onComplete(); assertIs<StartCallResult.Failed>(action.await()); runCurrent()
        assertEquals(CallId(otherId), calls.state.value.callId); assertEquals(CallState.Active, calls.state.value.state)
        assertEquals(0, checkpoints); assertEquals(1, original.commands.count { it.first == "EndCall" })
        assertTrue(replacement.commands.none { it.first == "EndCall" }); assertEquals(0, replacement.stops)
        assertEquals(1, replacement.methods.count { it == "JoinCall" }); assertEquals(1, platform.starts)
    }

    @Test fun native_ticket_validation_reuses_only_its_exact_structured_presentation_proof() = runTest {
        val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
        val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
        platform.show = { _, call ->
            repeat(3) { assertEquals(call, signal.validateIncoming(call).callId) }
            calls.confirmIncomingPresented(call)
        }
        runCurrent(); signal.connect(); hubs.single().event("CallOffered", offerJson()); runCurrent()
        assertEquals(CallState.Ringing, calls.state.value.state)
        assertEquals(1, hubs.single().methods.count { it == "GetIncomingCall" })
        signal.validateIncoming(CallId(id)) // Outside presentation, an action must freshly validate.
        assertEquals(2, hubs.single().methods.count { it == "GetIncomingCall" })
        assertEquals(1, hubs.single().commands.count { it.first == "ConfirmIncomingReceipt" })
    }

    @Test fun revoked_exact_shared_reservation_cannot_dispatch_after_wait_or_touch_replacement_owner() = runTest {
        for (answer in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
            runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
            val owner = calls.incomingOwner(CallId(id))!!; val entered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>(); var first = true
            vault.beforeRestore = {
                if (first && calls.state.value.state in setOf(CallState.Answering, CallState.Ending)) {
                    first = false; entered.complete(Unit); hold.await()
                }
            }
            var factories = 0; hubs.single().commandFactory = { factories++ }
            val action = async { signal.withIncomingActionAuthority(offer, { true }) {
                if (answer) calls.acceptIncoming(owner, { true }) else calls.rejectIncoming(owner) { true }
            } }
            entered.await(); calls.clearForAccountChange()
            hubs.single().event("CallOffered", offerJson(otherId)); runCurrent()
            val newOwner = calls.incomingOwner(CallId(otherId))!!
            hold.complete(Unit); action.await(); runCurrent()
            assertEquals(0, factories); assertTrue(hubs.single().commands.isEmpty())
            assertEquals(newOwner, calls.incomingOwner(CallId(otherId))); assertEquals(CallState.Ringing, calls.state.value.state)
            assertFalse(newOwner in platform.ended)
        }
    }

    private suspend fun TestScope.beginInitial(
        incoming: Boolean, signal: AndroidCallingSignaling, calls: CallSessionController, hubs: MutableList<Hub>,
    ): Deferred<StartCallResult> {
        runCurrent()
        val work = if (incoming) {
            val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
            val owner = calls.incomingOwner(CallId(id))!!
            async { signal.withIncomingActionAuthority(offer, { true }) { calls.acceptIncoming(owner) } }
        } else async { calls.start(request()) }
        runCurrent()
        if (!incoming) { hubs.single().started(id); runCurrent() }
        return work
    }

    @Test fun held_native_start_cannot_escape_its_original_principal_or_auth_epoch() = runTest {
        for (incoming in listOf(false, true)) for (relogin in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            if (relogin) { vault.value = null; signal.disconnect(); vault.value = session("relogin") }
            else vault.value = session("different-account", "different-subject")
            signal.connect(); runCurrent(); val fresh = hubs.last()
            release.complete(Unit); assertIs<StartCallResult.Failed>(work.await()); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state, "$incoming/$relogin")
            assertEquals(VoiceRoomState.Idle, voice.snapshot.value.state)
            assertTrue(listeners.isEmpty()); assertEquals(1, platform.ended.size)
            assertEquals(1, old.commands.count { it.first == "EndCall" })
            assertTrue(fresh.methods.none { it in setOf("GetCallIceConfiguration", "JoinCall") })
            assertTrue(fresh.commands.none { it.first == "EndCall" })
            assertEquals(if (incoming) 1 else 0, old.commands.count { it.first == "AnswerIncomingCall" })
            signal.connect(); runCurrent(); assertEquals(CallState.Failed, calls.state.value.state)
            assertEquals(1, platform.ended.size); assertEquals(1, old.commands.count { it.first == "EndCall" })
        }
    }

    @Test fun never_bound_rejected_initial_connection_is_terminal_and_recovery_cannot_resurrect_it() = runTest {
        for (incoming in listOf(false, true)) for (consumeLoss in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also {
                    if (hubs.size == 1) it.starting = Completable.error(IllegalStateException("synthetic offline"))
                    hubs += it; it.incoming = offerJson()
                } }, { 1_000L }, {})
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            old.connected = false; old.closed()
            if (consumeLoss) runCurrent()
            release.complete(Unit); assertIs<StartCallResult.Failed>(work.await()); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state, "$incoming/$consumeLoss")
            assertEquals(CallTerminationReason.Failed, calls.state.value.terminationReason)
            assertEquals(VoiceRoomState.Idle, voice.snapshot.value.state); assertTrue(listeners.isEmpty())
            assertEquals(1, platform.ended.size); assertEquals(1, old.commands.count { it.first == "EndCall" })
            assertTrue(hubs.all { "JoinCall" !in it.methods && "GetCallIceConfiguration" !in it.methods })
            advanceTimeBy(1_001); runCurrent(); assertTrue(hubs.last().connected)
            calls.signalingRecovered(); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state)
            assertEquals(1, platform.starts); assertEquals(1, platform.ended.size)
            assertTrue(hubs.all { "JoinCall" !in it.methods })
            assertEquals(if (incoming) 1 else 0, hubs.sumOf { it.commands.count { c -> c.first == "AnswerIncomingCall" } })
            assertEquals(if (incoming) 0 else 1, hubs.sumOf { it.methods.count { m -> m == "StartOutgoingCall" } })
            calls.dismissTerminal(); platform.starting = {}
            val next = async { calls.start(request()) }; runCurrent(); hubs.last().started(otherId)
            assertIs<StartCallResult.Started>(next.await()); runCurrent()
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            assertEquals(CallState.Active, calls.state.value.state)
            assertEquals(CallId(otherId), calls.state.value.callId)
            assertEquals(1, hubs.last().methods.count { it == "JoinCall" }); assertEquals(2, platform.starts)
        }
    }

    @Test fun missing_call_origin_is_a_non_null_deny_guard() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
        signal.connect()
        val denied = signal.mediaGenerationAuthority(CallId(id))
        assertFalse(denied.stillCurrent())
        assertFailsWith<IllegalStateException> { denied.adopted() }
        assertTrue(hubs.single().methods.isEmpty()); assertTrue(hubs.single().commands.isEmpty())
    }

    @Test fun principal_revoked_while_initial_transport_waits_never_dispatches_or_returns_started() = runTest {
        for (incoming in listOf(false, true)) for (relogin in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also { if (hubs.size == 1) it.starting = ready; hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val actual = managed(backgroundScope, signal, listeners)
            val voice = CountedVoice(actual)
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            old.connected = false; old.closed(); runCurrent(); release.complete(Unit); runCurrent()
            assertFalse(work.isCompleted); assertEquals(2, hubs.size)
            if (relogin) { vault.value = null; signal.disconnect(); vault.value = session("relogin") }
            else vault.value = session("different", "different-subject")
            val connecting = async { signal.connect() }; runCurrent(); ready.onComplete()
            assertIs<StartCallResult.Failed>(work.await()); connecting.await(); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state)
            assertEquals(1, voice.leaves); assertEquals(VoiceRoomState.Idle, actual.snapshot.value.state)
            assertEquals(1, platform.ended.size); assertTrue(listeners.isEmpty())
            assertEquals(1, old.commands.count { it.first == "EndCall" })
            assertTrue(hubs.drop(1).all { h -> h.methods.none { it in setOf("JoinCall", "GetCallIceConfiguration") } && h.commands.none { it.first == "EndCall" } })
        }
    }

    @Test fun actual_bound_initial_ice_raw_loss_keeps_bound_fact_and_one_trusted_recovery_in_both_directions() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = CountedVoice(managed(backgroundScope, signal, listeners))
            val platform = Presentation()
            val immediate = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
            val calls = CallSessionController(immediate, signal, voice, platform)
            signal.connect(); val old = hubs.single(); val ice = SingleSubject.create<Any>(); old.iceResult = ice
            val work = beginInitial(incoming, signal, calls, hubs)
            assertEquals(1, old.methods.count { it == "GetCallIceConfiguration" })
            val guard = CallSessionController::class.java.getDeclaredField("voiceRecoveryAuthority").apply { isAccessible = true }.get(calls) as CallEventAuthority
            assertFalse(guard.initialMediaTransportUnbound)
            old.connected = false; old.closed()
            assertFalse(guard.initialMediaTransportUnbound); assertFalse(guard.stillCurrent())
            vault.value = session("roll"); signal.connect(); runCurrent()
            ice.onSuccess(old.gson.fromJson("""{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}""", Class.forName("com.botglobal.nqrb.calling.IceConfigurationDto")))
            assertIs<StartCallResult.Started>(work.await()); runCurrent()
            assertFalse(guard.initialMediaTransportUnbound); assertFalse(guard.stillCurrent())
            assertEquals(1, hubs.last().methods.count { it == "JoinCall" }); assertFalse("JoinCall" in old.methods)
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            assertEquals(CallState.Active, calls.state.value.state); assertEquals(0, voice.leaves)
            assertTrue(hubs.all { it.commands.none { c -> c.first == "EndCall" } })
            listeners.last().onConnectionState(VoicePeerConnectionState.Failed); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state); assertEquals(1, voice.leaves)
            assertEquals(1, hubs.last().commands.count { it.first == "EndCall" })
        }
    }

    @Test fun raw_loss_queued_after_known_binding_selection_never_reclassifies_it_as_unbound() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = CountedVoice(managed(backgroundScope, signal, listeners))
            val platform = Presentation(); val nativeEntered = CompletableDeferred<Unit>(); val nativeRelease = CompletableDeferred<Unit>()
            platform.starting = { nativeEntered.complete(Unit); nativeRelease.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); nativeEntered.await(); val old = hubs.single()
            val transportEntered = CompletableDeferred<Unit>(); val transportRelease = CompletableDeferred<Unit>(); var holdNext = true
            vault.beforeRestore = { if (holdNext) { holdNext = false; transportEntered.complete(Unit); transportRelease.await() } }
            nativeRelease.complete(Unit); runCurrent(); transportEntered.await()
            val guard = CallSessionController::class.java.getDeclaredField("voiceRecoveryAuthority").apply { isAccessible = true }.get(calls) as CallEventAuthority
            assertFalse(guard.initialMediaTransportUnbound); assertTrue(guard.stillCurrent())
            old.connected = false; old.closed()
            // No collector turn has consumed this raw loss yet.
            assertFalse(guard.initialMediaTransportUnbound); assertFalse(guard.stillCurrent())
            transportRelease.complete(Unit); assertIs<StartCallResult.Started>(work.await()); runCurrent()
            assertFalse(guard.initialMediaTransportUnbound); assertFalse(guard.stillCurrent())
            assertFalse("JoinCall" in old.methods); assertEquals(1, hubs.last().methods.count { it == "JoinCall" })
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            assertEquals(CallState.Active, calls.state.value.state); assertEquals(0, voice.leaves)
            assertTrue(platform.ended.isEmpty()); assertTrue(hubs.all { it.commands.none { c -> c.first == "EndCall" } })
        }
    }

    @Test fun owner_replaced_while_initial_transport_waits_is_not_overwritten_by_failed_old_join() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also { if (hubs.size == 1) it.starting = ready; hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = CountedVoice(managed(backgroundScope, signal, listeners))
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            old.connected = false; old.closed(); runCurrent(); release.complete(Unit); runCurrent()
            assertFalse(work.isCompleted)
            val clearing = launch { calls.clearForAccountChange() }; runCurrent()
            val replacement = CallSignalingEvent.IncomingOffered(CallId(otherId), "nqrb", CallParticipant("new-peer", "New"))
            assertTrue(calls.restoreIncomingIfIdle(replacement) { true })
            val owner = calls.incomingOwner(CallId(otherId))!!; val snapshot = calls.state.value
            ready.onComplete(); assertIs<StartCallResult.Failed>(work.await()); clearing.join(); runCurrent()
            assertEquals(snapshot, calls.state.value); assertEquals(owner, calls.incomingOwner(CallId(otherId)))
            assertFalse(owner in platform.ended); assertEquals(1, voice.leaves)
            assertTrue(listeners.isEmpty()); assertTrue(hubs.all { "JoinCall" !in it.methods })
            assertEquals(1, old.commands.count { it.first == "EndCall" })
            assertTrue(hubs.drop(1).all { it.commands.none { c -> c.first == "EndCall" } })
        }
    }

    @Test fun cancellation_while_initial_transport_waits_releases_once_and_cannot_rejoin_later() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also { if (hubs.size == 1) it.starting = ready; hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
            val voice = CountedVoice(managed(backgroundScope, signal, mutableListOf()))
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            old.connected = false; old.closed(); runCurrent(); release.complete(Unit); runCurrent()
            work.cancel(); runCurrent(); ready.onComplete(); work.join(); runCurrent()
            advanceTimeBy(1_001); runCurrent()
            assertEquals(CallState.Cancelled, calls.state.value.state)
            assertEquals(1, voice.leaves); assertEquals(1, platform.ended.size)
            assertEquals(1, old.commands.count { it.first == "EndCall" })
            assertTrue(hubs.all { "JoinCall" !in it.methods && "GetCallIceConfiguration" !in it.methods })
        }
    }

    @Test fun server_terminal_while_initial_authority_waits_wins_and_recovery_cannot_resurrect_call() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also { if (hubs.size == 1) it.starting = ready; hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
            val voice = CountedVoice(managed(backgroundScope, signal, mutableListOf()))
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            old.connected = false; old.closed(); runCurrent(); release.complete(Unit); runCurrent()
            assertFalse(work.isCompleted)
            hubs.last().event("CallEnded", """{"callId":"$id","reason":"remote"}"""); runCurrent()
            ready.onComplete(); assertIs<StartCallResult.Failed>(work.await()); runCurrent()
            advanceTimeBy(1_001); runCurrent(); calls.signalingRecovered(); runCurrent()
            assertEquals(CallState.Ended, calls.state.value.state)
            assertEquals(CallTerminationReason.Remote, calls.state.value.terminationReason)
            assertEquals(1, voice.leaves)
            assertTrue(hubs.all { "JoinCall" !in it.methods && "GetCallIceConfiguration" !in it.methods })
            assertTrue(hubs.drop(1).all { it.commands.none { c -> c.first == "EndCall" } })
        }
    }

    @Test fun unknown_original_terminal_cleanup_is_not_retried_on_a_recovered_hub() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>()
            val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
                { _, _ -> Hub().also {
                    if (hubs.size == 1) it.starting = Completable.error(IllegalStateException("synthetic offline"))
                    hubs += it; it.incoming = offerJson()
                } }, { 1_000L }, {})
            val voice = CountedVoice(managed(backgroundScope, signal, mutableListOf()))
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            val work = beginInitial(incoming, signal, calls, hubs); entered.await(); val old = hubs.single()
            old.commandResult = { if (it == "EndCall") Completable.error(IllegalStateException("unknown remote outcome")) else Completable.complete() }
            old.connected = false; old.closed(); runCurrent(); release.complete(Unit)
            assertIs<StartCallResult.Failed>(work.await()); runCurrent()
            advanceTimeBy(5_001); runCurrent(); calls.signalingRecovered(); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state)
            assertEquals(1, voice.leaves); assertEquals(1, platform.ended.size)
            assertEquals(1, old.commands.count { it.first == "EndCall" })
            assertTrue(hubs.drop(1).all { it.commands.none { c -> c.first == "EndCall" } && "JoinCall" !in it.methods })
        }
    }

    @Test fun slow_platform_start_uses_completed_roll_for_initial_media_and_preserves_ack() = runTest {
        for (incoming in listOf(false, true)) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
            val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            platform.starting = { entered.complete(Unit); release.await() }
            val calls = CallSessionController(backgroundScope, signal, voice, platform)
            var acknowledgements = 0
            runCurrent()
            val work = if (incoming) {
                val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
                val owner = calls.incomingOwner(CallId(id))!!
                async { signal.withIncomingActionAuthority(offer, { true }) {
                    calls.acceptIncoming(owner, { true }) { acknowledgements++; true }
                } }
            } else async { calls.start(request()) }
            runCurrent(); if (!incoming) { hubs.single().started(id); runCurrent() }
            entered.await(); val old = hubs.single()
            assertTrue(listeners.isEmpty()); assertEquals(0, voice.snapshot.value.generation)
            if (incoming) assertEquals(1, acknowledgements)
            vault.value = session("synthetic-2"); signal.connect(); runCurrent()
            assertEquals(2, hubs.size); assertTrue(listeners.isEmpty())
            release.complete(Unit); assertIs<StartCallResult.Started>(work.await()); runCurrent()
            val fresh = hubs.last()
            assertEquals(1, fresh.methods.count { it == "GetCallIceConfiguration" })
            assertEquals(1, fresh.methods.count { it == "JoinCall" }); assertFalse("JoinCall" in old.methods)
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            assertEquals(CallState.Active, calls.state.value.state)
            old.event("CallEnded", """{"callId":"$id","reason":"remote"}"""); old.closed(); runCurrent()
            assertEquals(CallState.Active, calls.state.value.state)
            assertTrue(hubs.all { it.commands.none { c -> c.first == "EndCall" } })
            listeners.last().onConnectionState(VoicePeerConnectionState.Failed); runCurrent()
            assertEquals(CallState.Failed, calls.state.value.state)
            assertEquals(1, fresh.commands.count { it.first == "EndCall" })
            assertEquals(if (incoming) 1 else 0, old.commands.count { it.first == "AnswerIncomingCall" })
            assertEquals(if (incoming) 0 else 1, hubs.sumOf { it.methods.count { m -> m == "StartOutgoingCall" } })
        }
    }

    @Test fun initial_media_attempt_binds_first_actual_transport_when_recovery_was_not_ready_at_reservation() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>()
        val reconnect = io.reactivex.rxjava3.subjects.CompletableSubject.create()
        val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
            { _, _ -> Hub().also { if (hubs.isNotEmpty()) it.starting = reconnect; hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        platform.starting = { entered.complete(Unit); release.await() }
        val calls = CallSessionController(backgroundScope, signal, voice, platform)
        runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
        val answer = async { calls.acceptIncoming(calls.incomingOwner(CallId(id))!!) }; entered.await()
        hubs.single().connected = false; hubs.single().closed(); runCurrent()
        vault.value = session("synthetic-2"); val connect = async { signal.connect() }; runCurrent()
        release.complete(Unit); runCurrent(); assertFalse(answer.isCompleted); assertTrue(listeners.isEmpty())
        reconnect.onComplete(); connect.await(); assertIs<StartCallResult.Started>(answer.await()); runCurrent()
        assertEquals(1, hubs.last().methods.count { it == "JoinCall" })
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state)
        hubs.last().connected = false; hubs.last().closed()
        listeners.last().onConnectionState(VoicePeerConnectionState.Failed)
        runCurrent(); assertTrue(hubs.all { it.commands.none { c -> c.first == "EndCall" } })
        advanceTimeBy(1_001); runCurrent(); listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state)
    }

    @Test fun original_resolve_and_entry_check_roll_boundaries_use_one_replacement_and_real_receipt() = runTest {
        for (boundary in listOf("resolve", "entry")) for (hazard in listOf("roll", "terminal", "logout", "relogin", "new-owner", "two-rolls", "expired", "clear")) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val wrapped = object : CallSignaling by signal {
                override val scopedEvents = signal.scopedEvents.map { envelope ->
                    if (envelope.event !is CallSignalingEvent.IncomingOffered) envelope else {
                        var checks = 0
                        ScopedCallEvent(envelope.event, envelope.sequence, object : CallEventAuthority by envelope.authority {
                            override suspend fun prepareIncoming(event: CallSignalingEvent.IncomingOffered) =
                                envelope.authority.prepareIncoming(event).also {
                                    if (boundary == "resolve") { entered.complete(Unit); release.await() }
                                }
                            override suspend fun check(): Boolean {
                                val valid = envelope.authority.check()
                                if (++checks == 2 && boundary == "entry") { entered.complete(Unit); release.await() }
                                return valid
                            }
                        })
                    }
                }
            }
            val platform = Presentation(); val calls = CallSessionController(backgroundScope, wrapped, managed(backgroundScope, signal, mutableListOf()), platform)
            platform.show = { _, call -> calls.confirmIncomingPresented(call) }
            runCurrent(); signal.connect(); val old = hubs.single(); old.event("CallOffered", offerJson()); entered.await()
            val lock = CallSessionController::class.java.getDeclaredField("operation").apply { isAccessible = true }.get(calls) as Mutex
            if (boundary == "resolve") lock.lock()
            vault.value = session("synthetic-2"); signal.connect()
            val fresh = hubs.last(); val caller = "bbbbbbbb-1234-1234-1234-123456789abc"
            fresh.incoming = offerJson(caller = caller, expiry = if (hazard == "expired") "1970-01-01T00:00:00Z" else "2099-01-01T00:00:00Z")
            when (hazard) {
                "terminal" -> fresh.event("CallEnded", """{"callId":"$id","reason":"remote"}""")
                "logout" -> { vault.value = null; signal.disconnect() }
                "relogin" -> { signal.disconnect(); vault.value = session("synthetic-3"); signal.connect() }
                "two-rolls" -> { vault.value = session("synthetic-3"); signal.connect() }
                "clear" -> {
                    if (boundary == "resolve") lock.unlock()
                    calls.clearForAccountChange()
                }
            }
            if (hazard == "new-owner") {
                // Reserve a newer outgoing owner before the suspended offer proceeds.
                if (boundary == "resolve") lock.unlock()
                val start = async(start = CoroutineStart.UNDISPATCHED) { calls.start(request()) }
                runCurrent(); hubs.last().started(otherId); start.await()
            }
            release.complete(Unit); runCurrent()
            if (boundary == "resolve" && hazard !in setOf("new-owner", "clear")) lock.unlock()
            runCurrent()
            if (hazard == "roll") {
                assertEquals(listOf(CallId(id)), platform.shown, boundary)
                assertEquals(caller, calls.state.value.participant?.membershipId)
                assertEquals(CallState.Ringing, calls.state.value.state)
                assertEquals(1, fresh.methods.count { it == "GetIncomingCall" })
                assertEquals(1, fresh.commands.count { it.first == "ConfirmIncomingReceipt" })
            } else {
                assertTrue(platform.shown.isEmpty(), "$boundary/$hazard")
                assertEquals(if (hazard == "expired") 1 else 0, fresh.methods.count { it == "GetIncomingCall" }, "$boundary/$hazard")
                assertTrue(hubs.all { it.commands.none { c -> c.first == "ConfirmIncomingReceipt" || c.first == "EndCall" } }, "$boundary/$hazard")
            }
        }
    }

    @Test fun strict_cold_ticket_never_hops_after_its_original_presentation_guard_rolls() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
        platform.show = { _, _ -> entered.complete(Unit); release.await() }
        runCurrent(); val offer = signal.validateIncoming(CallId(id))
        val publication = async { signal.publishValidatedIncoming(offer, calls) }; entered.await()
        val oldOwner = platform.owners.single()
        vault.value = session("synthetic-2"); signal.connect(); runCurrent()
        release.complete(Unit); assertFalse(publication.await()); runCurrent()
        assertEquals(listOf(CallId(id)), platform.shown); assertEquals(listOf(oldOwner), platform.ended)
        assertEquals(CallState.Idle, calls.state.value.state)
        assertFalse("GetIncomingCall" in hubs.last().methods); assertTrue(hubs.all { it.commands.isEmpty() })
    }

    @Test fun raw_loss_after_initial_ice_binding_cannot_retarget_that_guard_or_adopt_its_failure() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
        val immediate = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val calls = CallSessionController(immediate, signal, voice)
        val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
        val old = hubs.single(); val ice = SingleSubject.create<Any>(); old.iceResult = ice
        val answer = async { calls.acceptIncoming(calls.incomingOwner(CallId(id))!!) }; runCurrent()
        assertEquals(1, old.methods.count { it == "GetCallIceConfiguration" })
        old.connected = false; old.closed(); vault.value = session("synthetic-2"); signal.connect(); runCurrent()
        ice.onSuccess(old.gson.fromJson("""{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}""", Class.forName("com.botglobal.nqrb.calling.IceConfigurationDto")))
        assertIs<StartCallResult.Started>(answer.await()); runCurrent()
        assertFalse("JoinCall" in old.methods); assertEquals(1, hubs.last().methods.count { it == "JoinCall" })
        assertTrue(hubs.all { it.commands.none { c -> c.first == "EndCall" } })
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        assertEquals(CallState.Active, calls.state.value.state)
        assertEquals(1, hubs.sumOf { it.commands.count { c -> c.first == "AnswerIncomingCall" } })
    }

    @Test fun abandoned_unbound_initial_media_attempt_cannot_send_ice_or_join_when_transport_becomes_ready() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val ready = io.reactivex.rxjava3.subjects.CompletableSubject.create()
        val signal = AndroidCallingSignaling("https://synthetic.invalid", vault, { true }, backgroundScope,
            { _, _ -> Hub().also { if (hubs.isNotEmpty()) it.starting = ready; hubs += it; it.incoming = offerJson() } }, { 1_000L }, {})
        val platform = Presentation(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        platform.starting = { entered.complete(Unit); release.await() }
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, listeners), platform)
        runCurrent(); val offer = signal.validateIncoming(CallId(id)); assertTrue(signal.publishValidatedIncoming(offer, calls))
        val answer = async { calls.acceptIncoming(calls.incomingOwner(CallId(id))!!) }; entered.await()
        hubs.single().connected = false; hubs.single().closed(); runCurrent()
        vault.value = session("synthetic-2"); val connect = async { signal.connect() }; runCurrent()
        release.complete(Unit); runCurrent(); assertFalse(answer.isCompleted)
        val clear = launch { calls.clearForAccountChange() }; runCurrent()
        assertEquals(CallState.Idle, calls.state.value.state)
        ready.onComplete(); connect.await(); assertIs<StartCallResult.Failed>(answer.await()); clear.join(); runCurrent()
        assertTrue(listeners.isEmpty()); assertTrue(hubs.last().methods.none { it in setOf("GetCallIceConfiguration", "JoinCall") })
        assertEquals(CallState.Idle, calls.state.value.state)
    }

    @Test fun targeted_mute_waiting_on_media_cannot_replay_to_recovered_generation_or_new_owner() = runTest {
        for (hazard in listOf("recovery", "replacement")) {
            val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
            val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
            val calls = CallSessionController(backgroundScope, signal, voice)
            runCurrent(); assertTrue(signal.publishValidatedIncoming(signal.validateIncoming(CallId(id)), calls))
            val owner = calls.incomingOwner(CallId(id))!!; calls.acceptIncoming(owner)
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            calls.setMuted(owner, true); assertTrue(calls.state.value.media.muted)
            calls.setMuted(false); assertFalse(calls.state.value.media.muted)
            val media = CallSessionController::class.java.getDeclaredField("mediaOperation").apply { isAccessible = true }.get(calls) as Mutex
            media.lock()
            val mutation = if (hazard == "recovery") {
                launch { calls.signalingInterrupted(); calls.signalingRecovered() }.also { runCurrent() }
            } else launch { calls.end(owner) }.also { runCurrent() }
            val mute = launch { calls.setMuted(owner, true) }; runCurrent()
            media.unlock(); mutation.join(); mute.join(); runCurrent()
            if (hazard == "replacement") {
                calls.dismissTerminal(); val start = async { calls.start(request()) }; runCurrent(); hubs.last().started(otherId); start.await()
            }
            listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
            val before = calls.state.value; val voiceBefore = voice.snapshot.value
            val wireBefore = hubs.sumOf { it.commands.count { c -> c.first == "CallMuteState" } }
            calls.setMuted(owner, true); runCurrent()
            if (hazard == "replacement") { assertEquals(before, calls.state.value); assertEquals(voiceBefore, voice.snapshot.value) }
            assertEquals(if (hazard == "replacement") wireBefore else wireBefore + 1, hubs.sumOf { it.commands.count { c -> c.first == "CallMuteState" } })
            if (hazard == "recovery") {
                // Only the explicit current-generation toggle above may reach the replacement.
                assertEquals(3, hubs.last().commands.count { it.first == "CallMuteState" })
            }
        }
    }

    @Test fun captured_old_owner_mute_stays_inert_when_new_incoming_owner_wins_before_media_lock_release() = runTest {
        val hubs = mutableListOf<Hub>(); val signal = adapter(Vault(session()), hubs, backgroundScope)
        val listeners = mutableListOf<VoiceMediaPeerListener>(); val voice = managed(backgroundScope, signal, listeners)
        val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, voice, platform)
        runCurrent(); assertTrue(signal.publishValidatedIncoming(signal.validateIncoming(CallId(id)), calls))
        val oldOwner = calls.incomingOwner(CallId(id))!!; calls.acceptIncoming(oldOwner)
        listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        val media = CallSessionController::class.java.getDeclaredField("mediaOperation").apply { isAccessible = true }.get(calls) as Mutex
        media.lock()
        val staleMute = launch { calls.setMuted(oldOwner, true) }; runCurrent()
        assertFalse(staleMute.isCompleted) // Captured A/call/transition/voice generation before this wait.
        val clearing = launch { calls.clearForAccountChange() }; runCurrent()
        hubs.single().incoming = offerJson(otherId)
        assertTrue(signal.publishValidatedIncoming(signal.validateIncoming(CallId(otherId)), calls))
        val newOwner = calls.incomingOwner(CallId(otherId))!!; val before = calls.state.value
        val wire = hubs.single().commands.count { it.first == "CallMuteState" }
        media.unlock(); staleMute.join(); clearing.join(); runCurrent()
        assertEquals(before, calls.state.value); assertFalse(voice.snapshot.value.muted)
        assertEquals(wire, hubs.single().commands.count { it.first == "CallMuteState" })
        assertFalse(newOwner in platform.ended)
        calls.acceptIncoming(newOwner); listeners.last().onConnectionState(VoicePeerConnectionState.Connected); runCurrent()
        val active = calls.state.value; val currentVoice = voice.snapshot.value
        val operation = CallSessionController::class.java.getDeclaredField("operation").apply { isAccessible = true }.get(calls) as Mutex
        operation.lock(); val obsolete = launch { calls.setMuted(oldOwner, true) }; runCurrent()
        assertFalse(obsolete.isCompleted); operation.unlock(); obsolete.join(); runCurrent()
        assertEquals(active, calls.state.value); assertEquals(currentVoice, voice.snapshot.value)
        assertEquals(wire, hubs.single().commands.count { it.first == "CallMuteState" })
    }

    @Test fun initial_offer_lookup_straddling_first_roll_uses_the_same_single_replacement_budget() = runTest {
        val vault = Vault(session()); val hubs = mutableListOf<Hub>(); val signal = adapter(vault, hubs, backgroundScope)
        val platform = Presentation(); val calls = CallSessionController(backgroundScope, signal, managed(backgroundScope, signal, mutableListOf()), platform)
        runCurrent(); signal.connect(); val old = hubs.single(); val probe = SingleSubject.create<Any>(); old.incomingResult = probe
        old.event("CallOffered", offerJson()); runCurrent(); assertEquals(1, old.methods.count { it == "GetIncomingCall" })
        vault.value = session("synthetic-2"); signal.connect()
        val freshCaller = "bbbbbbbb-1234-1234-1234-123456789abc"; hubs.last().incoming = offerJson(caller = freshCaller)
        probe.onSuccess(old.gson.fromJson(offerJson(), old.incomingType)); runCurrent()
        assertEquals(listOf(CallId(id)), platform.shown); assertEquals(freshCaller, calls.state.value.participant?.membershipId)
        assertEquals(1, hubs.last().methods.count { it == "GetIncomingCall" }); assertEquals(CallState.Ringing, calls.state.value.state)
        assertTrue(hubs.all { it.commands.isEmpty() })
    }
}
