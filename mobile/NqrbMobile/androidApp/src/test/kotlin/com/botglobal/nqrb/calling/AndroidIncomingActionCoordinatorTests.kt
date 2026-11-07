package com.botglobal.nqrb.calling

import com.botglobal.mobile.platform.calling.*
import com.botglobal.mobile.platform.voice.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AndroidIncomingActionCoordinatorTests {
    private class IncomingWireHub : AndroidCallingSignalingHub {
        override var connected = false
        var starts = 0
        val wire = mutableListOf<String>()
        var beforeGet: () -> Unit = {}
        var respond: (response: () -> Unit) -> Unit = { it() }
        val handlers = mutableMapOf<String, Pair<Class<*>, (Any) -> Unit>>()
        var expiry = "2099-01-01T00:00:00Z"
        override fun start(): Completable = Completable.fromAction { connected = true; starts++ }
        override fun stop(): Completable = Completable.fromAction { connected = false }
        override fun command(method: String, argument: Any): Completable = Completable.fromAction { wire += method }
        override fun <T : Any> request(type: Class<T>, method: String, argument: Any): Single<T> = Single.create { result ->
            beforeGet()
            wire += method
            val id = argument.javaClass.getDeclaredField("callId").apply { isAccessible = true }.get(argument) as String
            val constructor = type.declaredConstructors.single { it.parameterTypes.toList() == List(5) { String::class.java } }
                .apply { isAccessible = true }
            respond { result.onSuccess(type.cast(constructor.newInstance(id, "nqrb", "aaaaaaaa-1234-1234-1234-123456789abc", "Synthetic", expiry))) }
        }
        override fun <T : Any> on(method: String, type: Class<T>, callback: (T) -> Unit) {
            handlers[method] = type to { callback(type.cast(it)) }
        }
        fun event(method: String, vararg values: String) {
            val (type, callback) = handlers.getValue(method)
            val ctor = type.declaredConstructors.single { it.parameterTypes.toList() == List(values.size) { String::class.java } }
                .apply { isAccessible = true }
            callback(ctor.newInstance(*values))
        }
        override fun onClosed(callback: () -> Unit) = Unit
    }

    @Test fun cold_reject_real_adapter_sends_one_exact_rpc_without_local_call_presentation_or_media() = runTest {
        for (expireBeforeSubmit in listOf(false, true)) {
            val account = AccountFixture()
            val key = account.saved.androidCallingSignalingPrincipalKey()
            account.authority.replace(account.authority.revision(), key)
            val calling = AndroidIncomingCallingVault(account.raw, account.authority, MobilePrincipal)
            val hub = IncomingWireHub()
            var admitted = true
            val adapter = AndroidCallingSignaling("https://synthetic.invalid", calling, { calling.restore() != null }, backgroundScope,
                { _, _ -> hub }, { 100L }, {})
            val voice = Voice(); val session = CallSessionController(backgroundScope, adapter, voice, Platform())
            class Proof(val offer: AndroidCallingSignalingIncomingOffer) : AndroidIncomingProof {
                override val callId get() = offer.callId
                override val application get() = offer.applicationContext
                override val principal get() = offer.principalKey
                override val expiresAt get() = offer.expiresAtEpochMillis
            }
            var publishes = 0
            val authority = object : AndroidIncomingAuthority {
                override suspend fun validate(callId: CallId) = Proof(adapter.validateIncoming(callId))
                override suspend fun isCurrent(proof: AndroidIncomingProof) = adapter.isCurrent((proof as Proof).offer)
                override suspend fun publish(proof: AndroidIncomingProof): Boolean {
                    publishes++; return adapter.publishValidatedIncoming((proof as Proof).offer, session)
                }
                override suspend fun reject(proof: AndroidIncomingProof) { adapter.reject(proof.callId) }
                override suspend fun <T> withAction(proof: AndroidIncomingProof, maySend: () -> Boolean, action: suspend () -> T): T {
                    if (expireBeforeSubmit) admitted = false
                    return adapter.withIncomingActionAuthority((proof as Proof).offer, maySend, action)
                }
            }
            val store = Store().apply { current = AndroidIncomingAccount(key, account.authority.revision().revision) }
            val ticket = AndroidIncomingTicket("cold", AndroidIncomingAction.Reject, CallOwner("old"),
                CallId("12345678-1234-1234-1234-123456789abc"), "nqrb", key, store.current!!.epoch, 1_000, "old-process")
            store.put(ticket)
            val coordinator = AndroidIncomingActionCoordinator(session, authority, store, "new-process", { 100L }, { "unused" })
            runCatching { coordinator.consume(ticket.capability, ticket.action) { admitted } }
            assertEquals(if (expireBeforeSubmit) 0 else 1, hub.wire.count { it == "RejectIncomingCall" })
            assertEquals(listOf("GetIncomingCall") + if (expireBeforeSubmit) emptyList() else listOf("RejectIncomingCall"), hub.wire)
            assertEquals(0, publishes); assertEquals(0, voice.joins); assertEquals(CallState.Idle, session.state.value.state)
        }
    }

    private val MobilePrincipal: (com.botglobal.mobile.platform.identity.MobileSession) -> String = { it.androidCallingSignalingPrincipalKey() }

    private class RealProof(val offer: AndroidCallingSignalingIncomingOffer) : AndroidIncomingProof {
        override val callId get() = offer.callId
        override val application get() = offer.applicationContext
        override val principal get() = offer.principalKey
        override val expiresAt get() = offer.expiresAtEpochMillis
    }

    /** Real adapter, real shared session, production B readiness/coordinator/gate; only OS/wire are fake. */
    private inner class WarmIntegration(val scope: kotlinx.coroutines.CoroutineScope, val clock: () -> Long,
        val action: AndroidIncomingAction, val currentProcess: Boolean = true) {
        val id = CallId("12345678-1234-1234-1234-123456789abc")
        val account = AccountFixture()
        val key = MobilePrincipal(account.saved)
        val calling = AndroidIncomingCallingVault(account.raw, account.authority, MobilePrincipal)
        val hub = IncomingWireHub()
        var restores = 0
        var versionAllowed = true
        val readiness = AndroidIncomingCallReadiness(object : com.botglobal.mobile.platform.identity.FederatedIdentityGateway {
            override suspend fun restore(): com.botglobal.mobile.platform.identity.MobileSession? { restores++; return account.saved }
            override suspend fun authenticate(credential: com.botglobal.mobile.platform.identity.FederatedCredential) =
                com.botglobal.mobile.platform.identity.FederatedSignInResult.Rejected
            override suspend fun logout() = Unit
        }, calling) { versionAllowed }
        val adapter = AndroidCallingSignaling("https://synthetic.invalid", calling, { calling.restore() != null }, scope,
            { _, _ -> hub }, clock, {})
        val voice = Voice()
        var nativeOwner: CallOwner? = null
        val posted = CompletableDeferred<AndroidIncomingTicket>()
        val presented = CompletableDeferred<CallOwner>()
        val telecom = CompletableDeferred<Unit>()
        val platform = object : CallPlatformLifecycle {
            override val strictOwnerTargeting = true
            override val confirmsIncomingPresentation = false
            override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
            override suspend fun markActive() = Unit
            override suspend fun requestRoute(route: CallAudioRoute) = route
            override suspend fun end(reason: CallTerminationReason) = Unit
            override suspend fun end(owner: CallOwner, reason: CallTerminationReason, mediaCleanup: CallCleanupResult): CallCleanupResult {
                if (nativeOwner == owner) nativeOwner = null
                return CallCleanupResult.Succeeded
            }
            override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) {
                nativeOwner = owner
                if (callId == id) {
                    if (currentProcess && !posted.isCompleted) posted.complete(assertNotNull(coordinator.issue(owner, callId, action)))
                    presented.complete(owner)
                    telecom.await() // Notification is published before optional Telecom returns.
                }
            }
        }
        val session: CallSessionController = CallSessionController(scope, adapter, voice, platform)
        val store = Store()
        var admitted = true
        var rejected = 0
        val authority = object : AndroidIncomingAuthority {
            override suspend fun validate(callId: CallId) = RealProof(adapter.validateIncoming(callId))
            override suspend fun isCurrent(proof: AndroidIncomingProof) = adapter.isCurrent((proof as RealProof).offer)
            override suspend fun publish(proof: AndroidIncomingProof) = adapter.publishValidatedIncoming((proof as RealProof).offer, session)
            override suspend fun reject(proof: AndroidIncomingProof) { adapter.reject(proof.callId) }
            override suspend fun <T> withAction(proof: AndroidIncomingProof, maySend: () -> Boolean, action: suspend () -> T) =
                adapter.withIncomingActionAuthority((proof as RealProof).offer, maySend, action)
        }
        val coordinator = AndroidIncomingActionCoordinator(session, authority, store, "warm", clock,
            { "ticket" }, rejected = { rejected++ }, isPresentedOwner = { nativeOwner == it })
        val gate = AndroidIncomingAnswerGate(session, authority, store::account, clock, { true }, { this })
        init {
            account.authority.replace(account.authority.revision(), key)
            store.current = AndroidIncomingAccount(key, account.authority.revision().revision)
        }
        fun offer(callId: CallId = id) = hub.event("CallOffered", callId.value, "nqrb",
            "aaaaaaaa-1234-1234-1234-123456789abc", "Synthetic")
        suspend fun deliver(ticket: AndroidIncomingTicket, admission: () -> Boolean = { admitted }): AndroidIncomingReady? {
            // Same ordering as the private Activity: trusted ticket -> readiness -> consume.
            if (readiness.session(currentProcess = ticket.processInstance == "warm") == null) return null
            val ready = coordinator.consume(ticket.capability, ticket.action, admission)
            if (ready != null && action == AndroidIncomingAction.Answer)
                gate.accept(ready.ticket.callId, ready.owner, admission)
            return ready
        }
    }

    @Test fun exact_commit_between_null_owner_lookup_and_state_sample_keeps_original_delivery_for_each_action() = runTest {
        for (action in AndroidIncomingAction.entries) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
            val ticket = f.posted.await()
            var checks = 0
            var committedAtBarrier = false
            // The fifth admission check is immediately after the public incomingOwner read.
            // No production hook or shadow session is used: the native presentation really commits.
            val ready = f.deliver(ticket) {
                if (++checks == 5) {
                    assertEquals(CallState.Idle, f.session.state.value.state)
                    assertEquals(ticket, f.store.peek(ticket.capability, action))
                    f.telecom.complete(Unit)
                    // Resume the separate, real presentation coroutine while this action is
                    // exactly between its null owner read and first state sample.
                    testScheduler.runCurrent()
                    assertEquals(CallState.Ringing, f.session.state.value.state)
                    committedAtBarrier = true
                }
                f.admitted
            }
            assertTrue(committedAtBarrier)
            if (action == AndroidIncomingAction.Reject) assertNull(ready) else assertEquals(ticket.owner, assertNotNull(ready).owner)
            assertNull(f.coordinator.consume(ticket.capability, action))
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "AnswerIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Reject) 1 else 0, f.hub.wire.count { it == "RejectIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Reject) 1 else 0, f.rejected)
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.voice.joins)
            assertEquals(0, f.restores)
        }
    }

    @Test fun warm_activity_open_and_answer_wait_past_receiver_budget_until_real_commit_once() = runTest {
        for (action in listOf(AndroidIncomingAction.Open, AndroidIncomingAction.Answer)) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
            val ticket = f.posted.await()
            val deliveries = List(2) { async { f.deliver(ticket) } }
            runCurrent(); advanceTimeBy(8_000); runCurrent()
            assertTrue(deliveries.none { it.isCompleted })
            assertEquals(ticket, f.store.peek(ticket.capability, action))
            assertEquals(0, f.voice.joins)
            assertTrue(f.hub.wire.all { it == "GetIncomingCall" })
            f.telecom.complete(Unit); runCurrent()
            assertEquals(listOf(ticket.owner), deliveries.mapNotNull { it.await()?.owner })
            assertNull(f.coordinator.consume(ticket.capability, action))
            assertEquals(3 + if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "GetIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "AnswerIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.voice.joins)
            assertEquals(0, f.restores)
        }
    }

    @Test fun same_id_committed_replacement_cannot_inherit_the_known_pending_ticket() = runTest {
        for (action in AndroidIncomingAction.entries) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
            val ticket = f.posted.await()
            var checks = 0
            var replacement: CallOwner? = null
            val ready = f.deliver(ticket) {
                if (++checks == 5) {
                    // Abandon the actual provisional session, then commit a new real presentation
                    // of the same server ID. Keep the original capability and account untouched.
                    backgroundScope.launch { f.session.clearForAccountChange() }
                    testScheduler.runCurrent()
                    f.telecom.complete(Unit); testScheduler.runCurrent()
                    f.offer(); testScheduler.runCurrent()
                    assertEquals(CallState.Ringing, f.session.state.value.state)
                    replacement = f.nativeOwner
                }
                f.admitted
            }
            assertNotNull(replacement); assertNotEquals(ticket.owner, replacement)
            assertEquals(replacement, f.session.incomingOwner(f.id))
            assertNull(ready); assertEquals(ticket, f.store.peek(ticket.capability, action))
            assertNull(f.coordinator.consume(ticket.capability, action))
            assertEquals(0, f.voice.joins)
            assertTrue(f.hub.wire.all { it == "GetIncomingCall" })
        }
    }

    @Test fun cold_activity_open_and_answer_allow_separately_bounded_lookup_and_telecom_past_seven_seconds() = runTest {
        for (action in listOf(AndroidIncomingAction.Open, AndroidIncomingAction.Answer)) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action, currentProcess = false)
            f.hub.respond = { response -> backgroundScope.launch { delay(4_500); response() } }
            val ticket = AndroidIncomingTicket("cold", action, CallOwner("previous-process-owner"), f.id, "nqrb", f.key,
                f.store.current!!.epoch, kotlin.time.Instant.parse(f.hub.expiry).toEpochMilliseconds(), "previous-process")
            f.store.put(ticket)
            val delivery = async { f.deliver(ticket) }
            runCurrent(); advanceTimeBy(4_500); runCurrent()
            assertTrue(f.presented.isCompleted)
            f.hub.respond = { it() } // The final Answer proof check is independent of cold bootstrap.
            assertFalse(delivery.isCompleted); assertNull(f.session.incomingOwner(f.id)); assertEquals(0, f.voice.joins)
            advanceTimeBy(4_500); runCurrent()
            assertFalse(delivery.isCompleted)
            f.telecom.complete(Unit); runCurrent()
            val ready = assertNotNull(delivery.await())
            assertEquals(f.presented.await(), ready.owner); assertNotEquals(ticket.owner, ready.owner)
            assertEquals(ticket.expiresAt, ready.ticket.expiresAt)
            assertEquals(1 + if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "GetIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "AnswerIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.voice.joins)
            assertEquals(1, f.restores)
            assertNull(f.coordinator.consume(ticket.capability, action))
        }
    }

    @Test fun real_activity_wait_still_stops_at_offer_expiry_or_host_stop_for_warm_and_cold() = runTest {
        for (warm in listOf(true, false)) for (expire in listOf(true, false))
            for (action in listOf(AndroidIncomingAction.Open, AndroidIncomingAction.Answer)) {
                val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action, currentProcess = warm)
                f.hub.expiry = kotlin.time.Instant.fromEpochMilliseconds(testScheduler.currentTime + 8_600).toString()
                val ticket = if (warm) {
                    runCurrent(); f.adapter.connect(); f.offer(); runCurrent(); f.posted.await()
                } else AndroidIncomingTicket("cold", action, CallOwner("previous"), f.id, "nqrb", f.key, f.store.current!!.epoch,
                    kotlin.time.Instant.parse(f.hub.expiry).toEpochMilliseconds(), "previous").also(f.store::put)
                val delivery = async { runCatching { f.deliver(ticket) }.getOrNull() }
                runCurrent(); advanceTimeBy(8_000); runCurrent(); assertFalse(delivery.isCompleted)
                if (expire) { advanceTimeBy(601); runCurrent() } else { f.admitted = false; advanceTimeBy(101); runCurrent() }
                if (warm || expire) { assertTrue(delivery.isCompleted); assertNull(delivery.await()) }
                f.telecom.complete(Unit); runCurrent()
                assertNull(delivery.await())
                assertEquals(0, f.voice.joins)
                assertTrue(f.hub.wire.all { it == "GetIncomingCall" })
            }
    }

    @Test fun receiver_reject_finishes_at_seven_seconds_and_original_delivery_cannot_act_after_late_commit() = runTest {
        val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, AndroidIncomingAction.Reject)
        runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
        val ticket = f.posted.await()
        var finishes = 0
        val worker = startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }, now = { testScheduler.currentTime }) { admitted ->
            f.coordinator.consume(ticket.capability, ticket.action, admitted)
        }
        runCurrent(); advanceTimeBy(7_000); runCurrent()
        assertEquals(1, finishes); assertTrue(worker.isCompleted)
        assertEquals(ticket, f.store.peek(ticket.capability, ticket.action))
        f.telecom.complete(Unit); runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertEquals(ticket.owner, f.session.incomingOwner(f.id))
        assertEquals(ticket, f.store.peek(ticket.capability, ticket.action))
        assertEquals(1, finishes); assertEquals(0, f.voice.joins)
        assertTrue(f.hub.wire.all { it == "GetIncomingCall" })
    }

    @Test fun activity_wait_uses_earlier_original_ticket_or_current_server_proof_expiry_without_extension() = runTest {
        for (proofShorter in listOf(true, false)) for (action in listOf(AndroidIncomingAction.Open, AndroidIncomingAction.Answer)) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            val shortExpiry = testScheduler.currentTime + 8_600
            val farExpiry = f.hub.expiry
            if (!proofShorter) f.hub.expiry = kotlin.time.Instant.fromEpochMilliseconds(shortExpiry).toString()
            runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
            val ticket = f.posted.await()
            f.hub.expiry = if (proofShorter) kotlin.time.Instant.fromEpochMilliseconds(shortExpiry).toString() else farExpiry
            val delivery = async { f.deliver(ticket) }
            runCurrent(); advanceTimeBy(8_000); runCurrent(); assertFalse(delivery.isCompleted)
            assertEquals(ticket, f.store.peek(ticket.capability, action))
            advanceTimeBy(601); runCurrent(); assertTrue(delivery.isCompleted); assertNull(delivery.await())
            f.telecom.complete(Unit); runCurrent()
            assertEquals(ticket, f.store.peek(ticket.capability, action))
            assertEquals(0, f.voice.joins)
            assertEquals(2, f.hub.wire.count { it == "GetIncomingCall" })
            assertTrue(f.hub.wire.all { it == "GetIncomingCall" })
        }
    }

    @Test fun same_explicit_os_delivery_survives_real_provisional_commit_for_open_answer_and_warm_reject() = runTest {
        for (previousTerminal in listOf(false, true)) for (action in AndroidIncomingAction.entries) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            runCurrent(); f.adapter.connect()
            if (previousTerminal) {
                val previous = CallId("12345678-1234-1234-1234-123456789abd")
                f.offer(previous); runCurrent()
                f.session.rejectIncoming(assertNotNull(f.session.incomingOwner(previous)))
                assertEquals(CallState.Rejected, f.session.state.value.state)
                f.hub.wire.clear()
            }
            f.offer(); runCurrent()
            val ticket = f.posted.await()
            assertNull(f.session.incomingOwner(f.id)) // External coroutine has no private presentation marker.
            val delivery = async { f.deliver(ticket) }
            runCurrent()
            val lookups = f.hub.wire.count { it == "GetIncomingCall" }
            assertEquals(2, lookups) // Initial authoritative offer + explicit delivery, no ticket-issue lookup.
            assertEquals(ticket, f.store.peek(ticket.capability, action))
            advanceTimeBy(4_000); runCurrent()
            assertFalse(delivery.isCompleted); assertEquals(ticket, f.store.peek(ticket.capability, action))
            assertEquals(lookups, f.hub.wire.count { it == "GetIncomingCall" })
            assertEquals(0, f.voice.joins)
            assertTrue(f.hub.wire.all { it == "GetIncomingCall" })
            f.telecom.complete(Unit); runCurrent()
            val ready = delivery.await()
            if (action == AndroidIncomingAction.Reject) assertNull(ready) else assertEquals(ticket.owner, assertNotNull(ready).owner)
            assertNull(f.store.peek(ticket.capability, action))
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "AnswerIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Reject) 1 else 0, f.hub.wire.count { it == "RejectIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.voice.joins)
            assertEquals(0, f.restores)
            assertFalse(f.hub.wire.contains("ConfirmIncomingReceipt")); assertFalse(f.hub.wire.contains("EndCall"))
            assertEquals(java.time.Instant.parse(f.hub.expiry).toEpochMilli(), ticket.expiresAt)
        }
    }

    @Test fun duplicate_pending_real_deliveries_have_one_atomic_winner_after_commit() = runTest {
        for (action in AndroidIncomingAction.entries) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
            val ticket = f.posted.await()
            val deliveries = List(2) { async { f.deliver(ticket) } }
            runCurrent(); advanceTimeBy(4_000); runCurrent()
            assertTrue(deliveries.none { it.isCompleted }); assertEquals(ticket, f.store.peek(ticket.capability, action))
            f.telecom.complete(Unit); runCurrent()
            val results = deliveries.map { it.await() }
            assertEquals(if (action == AndroidIncomingAction.Reject) 0 else 1, results.count { it != null })
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, f.hub.wire.count { it == "AnswerIncomingCall" })
            assertEquals(if (action == AndroidIncomingAction.Reject) 1 else 0, f.hub.wire.count { it == "RejectIncomingCall" })
            assertEquals(0, f.restores)
        }
    }

    @Test fun pending_real_delivery_revocation_terminal_expiry_host_account_roll_or_competing_owner_never_dispatches() = runTest {
        for (hazard in 0..7) for (action in AndroidIncomingAction.entries) {
            val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, action)
            if (hazard == 2) f.hub.expiry = java.time.Instant.ofEpochMilli(testScheduler.currentTime + 3_100).toString()
            runCurrent(); f.adapter.connect(); f.offer(); runCurrent()
            val ticket = f.posted.await()
            val delivery = async { runCatching { f.deliver(ticket) }.getOrNull() }
            runCurrent(); assertFalse(delivery.isCompleted)
            when (hazard) {
                0 -> { f.account.authority.revoke(); f.store.current = null }
                1 -> f.hub.event("CallEnded", f.id.value, "remote")
                2 -> advanceTimeBy(3_001)
                3 -> f.admitted = false
                4 -> { f.store.current = f.store.current!!.copy(epoch = "new-epoch"); f.account.saved = accountSession("other") }
                5 -> f.nativeOwner = CallOwner("competing-same-id")
                6 -> { f.account.saved = f.account.saved.copy(accessToken = "rolled"); f.adapter.connect() }
                7 -> delivery.cancel()
            }
            advanceTimeBy(101); runCurrent()
            if (hazard != 7) assertNull(delivery.await())
            f.telecom.complete(Unit); runCurrent()
            assertEquals(0, f.voice.joins)
            assertFalse(f.hub.wire.any { it in setOf("AnswerIncomingCall", "RejectIncomingCall", "EndCall", "ConfirmIncomingReceipt") })
            assertEquals(0, f.restores)
        }
    }

    @Test fun warm_readiness_keeps_update_and_revocation_gates_without_forced_restore() = runTest {
        val f = WarmIntegration(backgroundScope, { testScheduler.currentTime + 100 }, AndroidIncomingAction.Open)
        assertNotNull(f.readiness.session(currentProcess = true)); assertEquals(0, f.restores)
        f.versionAllowed = false
        assertNull(f.readiness.session(currentProcess = true)); assertEquals(0, f.restores)
        f.versionAllowed = true; f.account.authority.revoke()
        assertNull(f.readiness.session(currentProcess = true)); assertEquals(1, f.restores)
        assertEquals(AndroidIncomingBinding.Revoked, f.account.authority.revision().binding)
    }

    @Test fun warm_credential_expiry_parser_accepts_fresh_bound_only_and_requires_restore_for_expired_or_corrupt() = runTest {
        val f = AccountFixture()
        val key = MobilePrincipal(f.saved)
        f.authority.replace(f.authority.revision(), key)
        val calling = AndroidIncomingCallingVault(f.raw, f.authority, MobilePrincipal)
        var restores = 0
        val readiness = AndroidIncomingCallReadiness(object : com.botglobal.mobile.platform.identity.FederatedIdentityGateway {
            override suspend fun restore(): com.botglobal.mobile.platform.identity.MobileSession? { restores++; return null }
            override suspend fun authenticate(credential: com.botglobal.mobile.platform.identity.FederatedCredential) =
                com.botglobal.mobile.platform.identity.FederatedSignInResult.Rejected
            override suspend fun logout() = Unit
        }, calling) { true }
        assertEquals(f.saved, readiness.session(currentProcess = true)); assertEquals(0, restores)
        for (expiry in listOf("2000-01-01T00:00:00Z", "invalid", "")) {
            f.saved = f.saved.copy(accessExpiresAtUtc = expiry)
            assertNull(readiness.session(currentProcess = true))
        }
        assertEquals(3, restores)
        f.saved = accountSession("other")
        assertNull(readiness.session(currentProcess = true)); assertEquals(4, restores)
        f.saved = accountSession("a")
        f.onRead = { f.authority.revoke() }
        assertNull(readiness.session(currentProcess = true)); assertEquals(5, restores)
    }

    @Test fun actual_private_media_handlers_capture_owner_before_queue_and_shared_media_lock() = runTest {
        val signal = Signal(); val voice = Voice(); val routes = mutableListOf<CallOwner>()
        val platform = object : CallPlatformLifecycle {
            override val strictOwnerTargeting = true
            override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
            override suspend fun markActive() = Unit
            override suspend fun end(reason: CallTerminationReason) = Unit
            override suspend fun requestRoute(route: CallAudioRoute) = route
            override suspend fun requestRoute(owner: CallOwner, route: CallAudioRoute): CallAudioRoute { routes += owner; return route }
        }
        val session = CallSessionController(backgroundScope, signal, voice, platform)
        suspend fun ring(id: String): AndroidIncomingReady {
            val callId = CallId(id)
            assertTrue(session.restoreIncomingIfIdle(CallSignalingEvent.IncomingOffered(callId, "nqrb", CallParticipant("caller", "Caller"))) { true })
            val owner = assertNotNull(session.incomingOwner(callId))
            val ticket = AndroidIncomingTicket(id, AndroidIncomingAction.Open, owner, callId, "nqrb", "p", "e", Long.MAX_VALUE, "warm")
            return AndroidIncomingReady(ticket, owner, object : AndroidIncomingProof {
                override val callId = callId
                override val application = "nqrb"
                override val principal = "p"
                override val expiresAt = Long.MAX_VALUE
            })
        }
        val a = ring("a"); session.acceptIncoming(a.owner); runCurrent()
        val queue = java.util.ArrayDeque<Runnable>()
        val dispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
        }
        val handlerScope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + dispatcher)
        val handlers = AndroidIncomingMediaControls(handlerScope, session) { true }
        handlers.mute(a, false); handlers.route(a, CallAudioRoute.Earpiece)
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf(false), voice.mutes); assertEquals(listOf(a.owner), routes)
        voice.mutes.clear(); routes.clear()
        val mediaLock = CallSessionController::class.java.getDeclaredField("mediaOperation").apply { isAccessible = true }
            .get(session) as kotlinx.coroutines.sync.Mutex
        mediaLock.lock()
        handlers.mute(a, true); queue.removeFirst().run() // Actual shared owner overload is now waiting on media IO.
        handlers.route(a, CallAudioRoute.Speaker) // Captured A remains queued while A ends and B starts.
        val end = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { session.end(a.owner) }
        mediaLock.unlock()
        queue.removeLast().run() // Resume only the mute waiter; route stays queued until B owns the call.
        end.await(); session.dismissTerminal()
        assertTrue(voice.mutes.isEmpty()); assertTrue(routes.isEmpty())
        val b = ring("b"); session.acceptIncoming(b.owner); runCurrent()
        // This is the exact handler scheduling gap: accepted UI callback A, resumed after B.
        handlers.mute(a, true); handlers.route(a, CallAudioRoute.Speaker)
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertTrue(voice.mutes.isEmpty()); assertTrue(routes.isEmpty()); assertFalse(session.state.value.media.muted)
        handlers.mute(b, true); handlers.route(b, CallAudioRoute.Speaker)
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf(true), voice.mutes); assertEquals(listOf(b.owner), routes)
        assertTrue(session.state.value.media.muted); assertEquals(CallAudioRoute.Speaker, session.state.value.media.route)
    }

    @Test fun revoked_calling_vault_blocks_real_adapter_factory_and_verified_login_restores_only_new_authority() = runTest {
        val f = AccountFixture(); f.gateway.restore()
        val calling = AndroidIncomingCallingVault(f.raw, f.authority) { it.identity.subjectId }
        val hubs = mutableListOf<IncomingWireHub>()
        val adapter = AndroidCallingSignaling("https://synthetic.invalid", calling, { calling.restore() != null }, backgroundScope,
            { _, _ -> IncomingWireHub().also { hubs += it } }, { 100L }, {})
        f.authority.revoke() // Process dies here, while old credentials remain on disk.
        assertNull(calling.restore()); assertFails { adapter.connect() }
        assertTrue(hubs.isEmpty())
        assertIs<com.botglobal.mobile.platform.identity.FederatedSignInResult.Authenticated>(f.gateway.authenticate(f.credential))
        adapter.connect()
        assertEquals(1, hubs.size); assertEquals(1, hubs.single().starts)
        adapter.validateIncoming(CallId("12345678-1234-1234-1234-123456789abc"))
        assertEquals(listOf("GetIncomingCall"), hubs.single().wire)
        val revision = f.authority.revision(); f.gateway.restore()
        assertEquals(revision, f.authority.revision())
        f.authority.revoke(); assertNull(calling.restore()); assertFails { adapter.connect() }
        assertEquals(1, hubs.size)
    }

    @Test fun calling_raw_read_delayed_across_revoke_returns_null_and_cannot_rebind() = runTest {
        val f = AccountFixture(); f.gateway.restore()
        val release = CompletableDeferred<Unit>(); f.onRead = { release.await() }
        val calling = AndroidIncomingCallingVault(f.raw, f.authority) { it.identity.subjectId }
        val reading = async { calling.restore() }; runCurrent()
        f.authority.revoke(); val tombstone = f.authority.revision()
        release.complete(Unit)
        assertNull(reading.await()); assertEquals(tombstone, f.authority.revision())
    }

    @Test fun call_readiness_does_not_await_unrelated_chat_and_required_update_or_revoke_blocks_it() = runTest {
        val f = AccountFixture(); val unrelatedChat = CompletableDeferred<Unit>()
        val chat = backgroundScope.launch { unrelatedChat.await() }
        var allowedVersion = true
        val readiness = AndroidIncomingCallReadiness(f.gateway,
            AndroidIncomingCallingVault(f.raw, f.authority) { it.identity.subjectId }) { allowedVersion }
        assertNotNull(readiness.session()); assertTrue(chat.isActive)
        advanceTimeBy(30_000); assertTrue(chat.isActive)
        allowedVersion = false; assertNull(readiness.session())
        allowedVersion = true; f.authority.revoke(); assertNull(readiness.session())
        unrelatedChat.complete(Unit)
    }

    @Test fun delayed_commit_beyond_four_second_telecom_then_notification_starts_receipt_once() = runTest {
        val f = Fixture(backgroundScope); val owner = f.ring(); var committed = false; var observed = false; var ringtone = 0
        backgroundScope.launch {
            observeAndroidIncomingPresentation({ testScheduler.currentTime }, 10_000, { true }, { true }, { committed }, { observed }, {
                AndroidIncomingPresentationGate(f.session).confirm(owner, CallId("a")) { observed }; ringtone++
            })
        }
        runCurrent(); advanceTimeBy(4_100); runCurrent(); committed = true
        advanceTimeBy(500); runCurrent(); assertEquals(0, ringtone)
        observed = true; advanceTimeBy(150); runCurrent()
        assertEquals(1, ringtone); assertEquals(1, f.signal.receipts.size)
        advanceTimeBy(5_000); runCurrent(); assertEquals(1, ringtone)
    }

    @Test fun telecom_entry_budget_covers_blocked_owner_and_slow_no_host_proof_without_handoff() = runTest {
        for (blockedOwner in listOf(true, false)) {
            var sends = 0; var answers = 0
            val result = async {
                runAndroidIncomingTelecomAnswer(backgroundScope, { testScheduler.currentTime },
                    { if (blockedOwner) delay(3_000); true }, { false }, { answers++ },
                    { deadline -> delay(3_000); if (deadline.maySend()) sends++ })
            }
            runCurrent(); advanceTimeBy(2_001); runCurrent()
            assertFalse(result.await()); assertEquals(0, sends); assertEquals(0, answers)
        }
    }

    @Test fun telecom_timely_real_shared_ack_keeps_four_second_media_job_alive() = runTest {
        val f = Fixture(backgroundScope); val owner = f.ring()
        f.signal.answerAck = { delay(1_900) }; f.voice.joinHook = { delay(4_000) }
        val result = async { runAndroidIncomingTelecomAnswer(backgroundScope, { testScheduler.currentTime },
            { f.session.incomingOwner(CallId("a")) == owner }, { true },
            { deadline -> f.gate.accept(CallId("a"), owner, deadline::maySend, deadline::serverAccepted) }, {}) }
        runCurrent(); advanceTimeBy(1_901); runCurrent(); assertTrue(result.await())
        advanceTimeBy(4_100); runCurrent()
        assertTrue(f.signal.ends.isEmpty()); assertEquals(1, f.voice.joins)
        assertEquals(CallState.Connecting, f.session.state.value.state) // Synthetic voice has not emitted Connected.
    }

    @Test fun call_only_permission_attempt_keeps_original_nonce_and_stops_on_host_replacement() = runTest {
        val f = Fixture(backgroundScope); val owner = f.ring(); val ticket = f.coordinator.issue(owner, CallId("a"), AndroidIncomingAction.Answer)!!
        val ready = f.coordinator.consume(ticket.capability, ticket.action)!!
        val resumed = MutableStateFlow(true); val result = CompletableDeferred<com.botglobal.mobile.platform.device.PermissionState>()
        var requests = 0; var granted = false; var current = true
        val permissions = object : com.botglobal.mobile.platform.device.PermissionController {
            override suspend fun state(permission: com.botglobal.mobile.platform.device.PermissionKind) =
                if (granted) com.botglobal.mobile.platform.device.PermissionState.Granted else com.botglobal.mobile.platform.device.PermissionState.Denied
            override suspend fun requestAfterExplanation(permission: com.botglobal.mobile.platform.device.PermissionKind): com.botglobal.mobile.platform.device.PermissionState {
                requests++; return result.await().also { granted = it == com.botglobal.mobile.platform.device.PermissionState.Granted }
            }
        }
        val actions = AndroidIncomingHostActions(backgroundScope, permissions, resumed, { current }) { value, guard ->
            f.gate.accept(value.ticket.callId, value.owner, guard)
        }
        actions.answer(ready); runCurrent(); val nonce = actions.explanation.value!!
        actions.continueAttempt(nonce); actions.continueAttempt(nonce); runCurrent(); assertEquals(1, requests)
        resumed.value = false; result.complete(com.botglobal.mobile.platform.device.PermissionState.Granted); runCurrent()
        assertTrue(f.signal.answers.isEmpty())
        resumed.value = true; runCurrent(); assertEquals(listOf(CallId("a")), f.signal.answers)
        actions.stop(); current = false; actions.continueAttempt(nonce); runCurrent(); assertEquals(1, f.signal.answers.size)
    }

    @Test fun actual_permission_denial_evidence_does_not_confuse_one_time_grant_or_launch_failure_with_permanent_denial() {
        var denials = 0; val history = AndroidIncomingPermissionHistory({ denials }, { denials = it })
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.Granted, history.outcome(true, false))
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.Unknown, history.state(false, false)) // Auto reset.
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.Denied, history.outcome(false, false))
        history.launchFailed()
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.Unknown, history.state(false, false))
        history.outcome(false, true)
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.PermanentlyDenied, history.outcome(false, false))
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.Granted, history.state(true, false))
        assertEquals(0, denials)
    }

    @Test fun ongoing_end_capability_is_reusable_for_redraw_but_one_use_for_exact_current_owner_and_epoch() = runTest {
        val f = Fixture(backgroundScope); val owner = f.ring()
        val target = AndroidIncomingEndTarget(owner, CallId("a"), f.store.account()!!)
        val capabilities = AndroidIncomingEndCapabilities { "synthetic-end" }
        val capability = capabilities.issue(target)
        assertEquals(capability, capabilities.issue(target))
        assertNull(capabilities.consume("forged", target)); assertNull(capabilities.consume(capability, target.copy(owner = CallOwner("other"))))
        assertNull(capabilities.consume(capability, target.copy(account = target.account.copy(epoch = "revoked"))))
        assertNull(capabilities.consume(capability, null))
        capabilities.consume(capability, target)?.let { f.session.end(it.owner, CallTerminationReason.Local) }
        assertEquals(listOf(CallId("a")), f.signal.ends)
        assertNull(capabilities.consume(capability, target))
        capabilities.clear(); assertNull(capabilities.consume(capability, target))
    }
    private class Store : AndroidIncomingTicketStore {
        var current: AndroidIncomingAccount? = AndroidIncomingAccount("principal", "epoch")
        val values = mutableMapOf<String, AndroidIncomingTicket>()
        override fun account() = current
        override fun put(ticket: AndroidIncomingTicket) { values[ticket.capability] = ticket }
        override fun peek(capability: String, action: AndroidIncomingAction) = values[capability]?.takeIf { it.action == action }
        override fun consume(capability: String, action: AndroidIncomingAction): AndroidIncomingTicket? =
            values[capability]?.takeIf { it.action == action }?.also { values.remove(capability) }
    }
    private class Signal : CallSignaling {
        val answers = mutableListOf<CallId>()
        val rejects = mutableListOf<CallId>()
        val receipts = mutableListOf<CallId>()
        val ends = mutableListOf<CallId>()
        var answerAck: suspend () -> Unit = {}
        override suspend fun startOutgoing(request: OutgoingCallRequest) = StartedCall(CallId("out"), request.callee)
        override suspend fun end(callId: CallId, reason: CallTerminationReason) { ends += callId }
        override suspend fun answer(callId: CallId) { answers += callId; answerAck() }
        override suspend fun reject(callId: CallId) { rejects += callId }
        override suspend fun confirmIncomingReceipt(callId: CallId) { receipts += callId }
    }
    private class Voice : VoiceRoomController {
        var joinHook: suspend () -> Unit = {}
        var joins = 0
        val mutes = mutableListOf<Boolean>()
        override val snapshot = MutableStateFlow(VoiceRoomSnapshot())
        override suspend fun join(roomId: String) { joins++; joinHook() }
        override suspend fun leave() = Unit
        override suspend fun setMuted(muted: Boolean) { mutes += muted }
        override suspend fun signalingInterrupted() = Unit
        override suspend fun signalingRecovered() = Unit
    }
    private class Platform : CallPlatformLifecycle {
        override val strictOwnerTargeting = true
        override val confirmsIncomingPresentation = false
        override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
        override suspend fun presentIncoming(callId: CallId, participant: CallParticipant) = Unit
        override suspend fun markActive() = Unit
        override suspend fun end(reason: CallTerminationReason) = Unit
        override suspend fun requestRoute(route: CallAudioRoute) = route
    }
    private class Fixture(scope: kotlinx.coroutines.CoroutineScope) {
        val signal = Signal()
        val voice = Voice()
        val session = CallSessionController(scope, signal, voice, Platform())
        val store = Store()
        var now = 100L
        var valid = true
        var granted = true
        var host: Any? = Any()
        var allowed = true
        var afterValidation: suspend () -> Unit = {}
        var afterCurrent: suspend () -> Unit = {}
        var beforeSubmit: suspend () -> Unit = {}
        val authority = object : AndroidIncomingAuthority {
            override suspend fun validate(callId: CallId): AndroidIncomingProof {
                afterValidation()
                return object : AndroidIncomingProof {
                    override val callId = callId
                    override val application = "nqrb"
                    override val principal = "principal"
                    override val expiresAt = 1000L
                }
            }
            override suspend fun isCurrent(proof: AndroidIncomingProof): Boolean { afterCurrent(); return valid }
            override suspend fun publish(proof: AndroidIncomingProof) = session.restoreIncomingIfIdle(
                CallSignalingEvent.IncomingOffered(proof.callId, "nqrb", CallParticipant("fixture", "Fixture")), { valid })
            override suspend fun reject(proof: AndroidIncomingProof) { signal.reject(proof.callId) }
            override suspend fun <T> withAction(proof: AndroidIncomingProof, maySend: () -> Boolean, action: suspend () -> T): T {
                beforeSubmit()
                check(valid && maySend()) { "synthetic_pre_submit_refusal" }
                return action()
            }
        }
        var serial = 0
        val coordinator = AndroidIncomingActionCoordinator(session, authority, store, "new-process", { now }, { "cap-${++serial}" }, { allowed })
        val gate = AndroidIncomingAnswerGate(session, authority, store::account, { now }, { granted }, { host })
        suspend fun ring(id: String = "a"): CallOwner {
            session.restoreIncomingIfIdle(CallSignalingEvent.IncomingOffered(CallId(id), "nqrb", CallParticipant("fixture", "Fixture")), { true })
            return requireNotNull(session.incomingOwner(CallId(id)))
        }
        fun cold(action: AndroidIncomingAction, callId: String = "a") = AndroidIncomingTicket("cold", action, CallOwner("old-owner"), CallId(callId), "nqrb", "principal", "epoch", 1000, "old-process").also(store::put)
    }

    private class AccountAuthority : AndroidIncomingAccountMutations {
        private var current = AndroidIncomingAccountRevision(AndroidIncomingBinding.Uninitialized, "")
        private var serial = 0
        var ticketPresent = false
        override fun revision() = current
        override fun replace(expected: AndroidIncomingAccountRevision, principal: String?): AndroidIncomingAccountRevision? {
            if (current != expected) return null
            ticketPresent = false
            current = AndroidIncomingAccountRevision(if (principal == null) AndroidIncomingBinding.Revoked else AndroidIncomingBinding.Bound,
                "revision-${++serial}", principal)
            return current
        }
        override fun revoke() { replace(current, null) }
    }
    private fun accountSession(subject: String) = com.botglobal.mobile.platform.identity.MobileSession("fixture", "2099-01-01T00:00:00Z", "fixture", "2099-01-01T00:00:00Z",
        com.botglobal.mobile.platform.identity.ApplicationIdentity("member", subject, "Fixture", com.botglobal.mobile.platform.identity.IdentityKind.Registered, "nqrb"))
    private inner class AccountFixture {
        val authority = AccountAuthority()
        var saved = accountSession("a")
        var loginSession = saved
        var saveFailure = false
        var loginFailure = false
        var onRead: suspend () -> Unit = {}
        var afterRead: suspend () -> Unit = {}
        var beforeLoginSave: suspend () -> Unit = {}
        val raw = object : com.botglobal.mobile.platform.identity.SessionVault {
            override suspend fun restore() = saved.also { onRead() }
            override suspend fun save(session: com.botglobal.mobile.platform.identity.MobileSession) {
                if (session != saved && session.identity.subjectId != saved.identity.subjectId) assertFalse(authority.ticketPresent)
                saved = session
                if (saveFailure) error("synthetic_partial_write")
            }
            override suspend fun clear() { assertEquals(AndroidIncomingBinding.Revoked, authority.revision().binding) }
        }
        val vault = AndroidIncomingSessionVault(raw, authority) { it.identity.subjectId }
        private val api = object : com.botglobal.mobile.platform.identity.FederatedIdentityGateway {
            override suspend fun restore(): com.botglobal.mobile.platform.identity.MobileSession? {
                val old = vault.restore() ?: return null
                afterRead()
                vault.save(old)
                return old
            }
            override suspend fun authenticate(credential: com.botglobal.mobile.platform.identity.FederatedCredential): com.botglobal.mobile.platform.identity.FederatedSignInResult {
                if (loginFailure) return com.botglobal.mobile.platform.identity.FederatedSignInResult.Rejected
                beforeLoginSave()
                vault.save(loginSession)
                return com.botglobal.mobile.platform.identity.FederatedSignInResult.Authenticated(loginSession)
            }
            override suspend fun logout() { vault.clear() }
        }
        val gateway = vault.gateway(api)
        val credential = com.botglobal.mobile.platform.identity.FederatedCredential(com.botglobal.mobile.platform.identity.FederatedIdentityProvider.Google,
            com.botglobal.mobile.platform.identity.FederatedCredentialType.IdToken, "synthetic-fixture")
    }

    @Test fun suppressed_presentation_has_no_receipt_and_matching_observed_proof_has_one() = runTest {
        val f = Fixture(backgroundScope)
        val owner = f.ring()
        assertTrue(f.signal.receipts.isEmpty())
        val gate = AndroidIncomingPresentationGate(f.session)
        gate.confirm(owner, CallId("a")) { false }
        gate.confirm(CallOwner("stale"), CallId("a")) { true }
        assertTrue(f.signal.receipts.isEmpty())
        gate.confirm(owner, CallId("a")) { true }
        assertEquals(listOf(CallId("a")), f.signal.receipts)
    }

    @Test fun warm_open_and_answer_are_one_use_and_do_not_answer_before_permission_gate() = runTest {
        for (action in listOf(AndroidIncomingAction.Open, AndroidIncomingAction.Answer)) {
            val f = Fixture(backgroundScope)
            val owner = f.ring()
            val ticket = assertNotNull(f.coordinator.issue(owner, CallId("a"), action))
            val ready = assertNotNull(f.coordinator.consume(ticket.capability, action))
            assertTrue(f.signal.answers.isEmpty())
            assertNull(f.coordinator.consume(ticket.capability, action))
            if (action == AndroidIncomingAction.Answer) f.gate.accept(CallId("a"), ready.owner) { true }
            assertEquals(if (action == AndroidIncomingAction.Answer) listOf(CallId("a")) else emptyList(), f.signal.answers)
        }
    }

    @Test fun cold_open_answer_and_reject_restore_only_their_validated_target() = runTest {
        for (action in AndroidIncomingAction.entries) {
            val f = Fixture(backgroundScope)
            val ticket = f.cold(action)
            val ready = f.coordinator.consume(ticket.capability, action)
            if (action == AndroidIncomingAction.Reject) {
                assertNull(ready)
                assertEquals(listOf(CallId("a")), f.signal.rejects)
            } else {
                assertNotNull(ready)
                assertNotEquals(ticket.owner, ready.owner)
                assertTrue(f.signal.answers.isEmpty())
                if (action == AndroidIncomingAction.Answer) f.gate.accept(CallId("a"), ready.owner) { true }
            }
        }
    }

    @Test fun forged_wrong_action_expired_cross_account_and_revoked_epoch_fail_closed() = runTest {
        val f = Fixture(backgroundScope)
        assertNull(f.coordinator.consume("forged", AndroidIncomingAction.Answer))
        val ticket = f.cold(AndroidIncomingAction.Open)
        assertNull(f.coordinator.consume(ticket.capability, AndroidIncomingAction.Answer))
        for (account in listOf(AndroidIncomingAccount("other", "epoch"), AndroidIncomingAccount("principal", "renewed"), null)) {
            f.store.put(ticket)
            f.store.current = account
            assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        }
        f.store.current = AndroidIncomingAccount("principal", "epoch")
        f.store.put(ticket)
        f.now = 1000
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        assertEquals(CallState.Idle, f.session.state.value.state)
    }

    @Test fun competing_live_owner_and_same_process_missing_owner_never_restore() = runTest {
        val f = Fixture(backgroundScope)
        f.ring("b")
        val ticket = f.cold(AndroidIncomingAction.Reject)
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        assertEquals(CallId("b"), f.session.state.value.callId)
        assertTrue(f.signal.rejects.isEmpty())
        f.session.rejectIncoming(requireNotNull(f.session.incomingOwner(CallId("b"))))
        f.session.dismissTerminal()
        f.store.put(ticket.copy(processInstance = "new-process"))
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        assertEquals(CallState.Idle, f.session.state.value.state)
    }

    @Test fun warm_old_owner_and_late_authority_or_account_change_cannot_dispatch() = runTest {
        val f = Fixture(backgroundScope)
        val owner = f.ring()
        val ticket = assertNotNull(f.coordinator.issue(owner, CallId("a"), AndroidIncomingAction.Answer))
        f.store.put(ticket.copy(owner = CallOwner("other")))
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        f.store.put(ticket)
        f.afterValidation = { f.store.current = AndroidIncomingAccount("principal", "changed") }
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        assertTrue(f.signal.answers.isEmpty())
    }

    @Test fun microphone_host_expiry_stamp_and_ui_checks_cover_fast_and_suspended_answer() = runTest {
        for (hazard in 0..5) {
            val f = Fixture(backgroundScope)
            val owner = f.ring()
            when (hazard) {
                0 -> f.granted = false
                1 -> f.host = null
                2 -> f.now = 1000
                3 -> f.valid = false
                4 -> f.afterValidation = { f.host = Any() }
                5 -> f.afterValidation = { f.store.current = AndroidIncomingAccount("principal", "new") }
            }
            f.gate.accept(CallId("a"), owner) { true }
            assertTrue(f.signal.answers.isEmpty(), "hazard $hazard")
        }
        val f = Fixture(backgroundScope)
        val owner = f.ring()
        val validation = CompletableDeferred<Unit>()
        f.afterValidation = { validation.await() }
        var current = true
        backgroundScope.launch { f.gate.accept(CallId("a"), owner) { current } }
        runCurrent()
        current = false
        validation.complete(Unit)
        runCurrent()
        assertTrue(f.signal.answers.isEmpty())
    }

    @Test fun transient_authority_failure_does_not_rotate_durable_account_but_blocks_action() = runTest {
        val f = Fixture(backgroundScope)
        val ticket = f.cold(AndroidIncomingAction.Open)
        f.valid = false
        val account = f.store.account()
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        assertEquals(account, f.store.account())
        assertEquals(ticket, f.store.peek(ticket.capability, ticket.action))
        f.valid = true
        f.store.put(ticket)
        f.allowed = false
        assertNull(f.coordinator.consume(ticket.capability, ticket.action))
        assertEquals(account, f.store.account())
        assertEquals(ticket, f.store.peek(ticket.capability, ticket.action))
    }

    @Test fun expiry_and_microphone_revocation_during_final_stamp_check_cannot_accept() = runTest {
        for (expire in listOf(true, false)) {
            val f = Fixture(backgroundScope)
            val owner = f.ring()
            f.afterCurrent = { if (expire) f.now = 1000 else f.granted = false }
            f.gate.accept(CallId("a"), owner) { true }
            assertTrue(f.signal.answers.isEmpty())
        }
    }

    @Test fun bounded_receiver_finishes_exactly_once_on_success_failure_timeout_and_cancellation() = runTest {
        var finishes = 0
        startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }) { }; runCurrent()
        startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }) { error("synthetic") }; runCurrent()
        startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }, timeoutMillis = 10, now = { testScheduler.currentTime }) { kotlinx.coroutines.delay(100) }
        runCurrent(); advanceTimeBy(11); runCurrent()
        val work = startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }) { kotlinx.coroutines.awaitCancellation() }
        runCurrent(); work.cancel(); runCurrent()
        assertEquals(4, finishes)
    }

    @Test fun durable_epoch_preserves_same_principal_renewal_and_rotates_before_vault_mutation() = runTest {
        val f = AccountFixture()
        assertEquals(AndroidIncomingBinding.Uninitialized, f.authority.revision().binding)
        f.vault.restore()
        assertEquals(AndroidIncomingBinding.Uninitialized, f.authority.revision().binding)
        assertNotNull(f.gateway.restore())
        val original = f.authority.revision()
        f.authority.ticketPresent = true
        f.vault.save(f.saved.copy(accessToken = "renewed-fixture"))
        assertNotNull(f.gateway.restore())
        assertEquals(original, f.authority.revision())
        assertTrue(f.authority.ticketPresent)
        assertFails { f.vault.save(accountSession("b")) }
        f.loginSession = accountSession("b")
        assertIs<com.botglobal.mobile.platform.identity.FederatedSignInResult.Authenticated>(f.gateway.authenticate(f.credential))
        assertNotEquals(original.revision, f.authority.revision().revision)
        assertFalse(f.authority.ticketPresent)
        f.vault.clear()
        assertEquals(AndroidIncomingBinding.Revoked, f.authority.revision().binding)
        assertFails { f.vault.save(f.saved) }
    }

    @Test fun rendered_frame_focus_foreground_and_owner_are_all_required_for_foreground_receipt() = runTest {
        val f = Fixture(backgroundScope)
        val owner = f.ring()
        val gate = AndroidIncomingPresentationGate(f.session)
        var frame = false
        var resumed = false
        var focus = false
        suspend fun confirm() = gate.confirm(owner, CallId("a")) { frame && resumed && focus }
        confirm(); frame = true; confirm(); resumed = true; confirm()
        assertTrue(f.signal.receipts.isEmpty())
        focus = true; frame = false; confirm()
        assertTrue(f.signal.receipts.isEmpty())
        frame = true; confirm()
        assertEquals(listOf(CallId("a")), f.signal.receipts)
    }

    @Test fun concurrent_validated_actions_have_a_single_atomic_consumption_winner() = runTest {
        val f = Fixture(backgroundScope)
        val owner = f.ring()
        val ticket = assertNotNull(f.coordinator.issue(owner, CallId("a"), AndroidIncomingAction.Answer))
        val release = CompletableDeferred<Unit>()
        f.afterValidation = { release.await() }
        var readyCount = 0
        repeat(2) { backgroundScope.launch {
            if (f.coordinator.consume(ticket.capability, ticket.action) != null) readyCount++
        } }
        runCurrent(); release.complete(Unit); runCurrent()
        assertEquals(1, readyCount)
        assertTrue(f.signal.answers.isEmpty())
    }

    @Test fun permission_port_serializes_call_and_chat_os_requests_without_replacing_callbacks() = runTest {
        var launches = 0
        val firstResult = CompletableDeferred<com.botglobal.mobile.platform.device.PermissionState>()
        val permission = AndroidIncomingPermissionController(object : AndroidIncomingPermissionHost {
            override fun state(permission: com.botglobal.mobile.platform.device.PermissionKind) = com.botglobal.mobile.platform.device.PermissionState.Unknown
            override fun launch(key: String, permission: com.botglobal.mobile.platform.device.PermissionKind, result: (com.botglobal.mobile.platform.device.PermissionState) -> Unit): () -> Unit {
                launches++
                if (launches == 1) backgroundScope.launch { result(firstResult.await()) }
                else result(com.botglobal.mobile.platform.device.PermissionState.Denied)
                return {}
            }
        }, main = UnconfinedTestDispatcher(testScheduler))
        val results = mutableListOf<com.botglobal.mobile.platform.device.PermissionState>()
        repeat(2) { backgroundScope.launch { results += permission.requestAfterExplanation(com.botglobal.mobile.platform.device.PermissionKind.Microphone) } }
        runCurrent(); assertEquals(1, launches)
        firstResult.complete(com.botglobal.mobile.platform.device.PermissionState.Granted); runCurrent()
        assertEquals(2, launches)
        assertEquals(listOf(com.botglobal.mobile.platform.device.PermissionState.Granted, com.botglobal.mobile.platform.device.PermissionState.Denied), results)
    }

    @Test fun revoke_then_process_death_before_credential_clear_cannot_rearm_by_read_or_refresh() = runTest {
        val f = AccountFixture()
        f.gateway.restore()
        f.authority.revoke()
        val tombstone = f.authority.revision()
        val restarted = AndroidIncomingSessionVault(f.raw, f.authority) { it.identity.subjectId }
        assertNotNull(restarted.restore()) // Credentials can outlive revocation; they have no action authority.
        assertEquals(tombstone, f.authority.revision())
        assertNull(f.gateway.restore())
        assertFails { restarted.save(f.saved) }
        assertEquals(tombstone, f.authority.revision())
        assertIs<com.botglobal.mobile.platform.identity.FederatedSignInResult.Authenticated>(f.gateway.authenticate(f.credential))
        assertEquals(AndroidIncomingBinding.Bound, f.authority.revision().binding)
        assertNotEquals(tombstone.revision, f.authority.revision().revision)
    }

    @Test fun delayed_old_refresh_or_login_cannot_overwrite_new_login_or_rearm_revocation() = runTest {
        val f = AccountFixture()
        f.gateway.restore()
        val oldRead = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.afterRead = { oldRead.complete(Unit); release.await() }
        var oldRefused = false
        val old = backgroundScope.launch { try { f.gateway.restore() } catch (_: Exception) { oldRefused = true } }
        runCurrent(); oldRead.await()
        f.authority.revoke()
        f.loginSession = accountSession("b")
        assertIs<com.botglobal.mobile.platform.identity.FederatedSignInResult.Authenticated>(f.gateway.authenticate(f.credential))
        val newRevision = f.authority.revision()
        release.complete(Unit); old.join()
        assertTrue(oldRefused)
        assertEquals("b", f.saved.identity.subjectId)
        assertEquals(newRevision, f.authority.revision())

        val loginRelease = CompletableDeferred<Unit>()
        f.beforeLoginSave = { loginRelease.await() }
        var loginRefused = false
        val login = backgroundScope.launch { try { f.gateway.authenticate(f.credential) } catch (_: Exception) { loginRefused = true } }
        runCurrent(); f.authority.revoke(); val revoked = f.authority.revision()
        loginRelease.complete(Unit); login.join()
        assertTrue(loginRefused)
        assertEquals(revoked, f.authority.revision())
    }

    @Test fun failed_login_preserves_bound_authority_but_partial_save_failure_leaves_tombstone() = runTest {
        val f = AccountFixture(); f.gateway.restore()
        val original = f.authority.revision()
        f.authority.ticketPresent = true
        f.loginFailure = true
        assertIs<com.botglobal.mobile.platform.identity.FederatedSignInResult.Rejected>(f.gateway.authenticate(f.credential))
        assertEquals(original, f.authority.revision()); assertTrue(f.authority.ticketPresent)
        f.loginFailure = false; f.saveFailure = true; f.loginSession = accountSession("b")
        assertFails { f.gateway.authenticate(f.credential) }
        assertEquals(AndroidIncomingBinding.Revoked, f.authority.revision().binding)
        assertFalse(f.authority.ticketPresent)
    }

    @Test fun old_authoritative_restore_result_cannot_migrate_after_revoke() = runTest {
        val f = AccountFixture()
        val release = CompletableDeferred<Unit>()
        f.onRead = { release.await() }
        var refused = false
        val read = backgroundScope.launch { try { f.gateway.restore() } catch (_: Exception) { refused = true } }
        runCurrent(); f.authority.revoke(); val revoked = f.authority.revision()
        release.complete(Unit); read.join()
        assertTrue(refused)
        assertEquals(revoked, f.authority.revision())
    }

    @Test fun explicit_cold_answer_waits_five_seconds_for_matching_startup_once_and_open_never_answers() = runTest {
        for (action in listOf(AndroidIncomingAction.Answer, AndroidIncomingAction.Open)) {
            val f = Fixture(backgroundScope)
            val ready = assertNotNull(f.coordinator.consume(f.cold(action).capability, action))
            val delivery = AndroidIncomingReadyDelivery { f.now }
            val host = Any(); var identityReady = false; var answers = 0; var opens = 0
            delivery.install(ready, host)
            suspend fun deliver() = delivery.deliver(host, { true }, { identityReady }, f.coordinator::refreshReady) {
                if (it.ticket.action == AndroidIncomingAction.Answer) answers++ else opens++
                true
            }
            deliver(); advanceTimeBy(5_000); deliver()
            assertEquals(0, answers); assertTrue(delivery.pending())
            identityReady = true; deliver(); deliver()
            assertEquals(if (action == AndroidIncomingAction.Answer) 1 else 0, answers)
            assertEquals(if (action == AndroidIncomingAction.Open) 1 else 0, opens)
        }
    }

    @Test fun ready_answer_logout_expiry_host_stop_or_replacement_has_zero_dispatch() = runTest {
        for (hazard in 0..3) {
            val f = Fixture(backgroundScope)
            val ready = assertNotNull(f.coordinator.consume(f.cold(AndroidIncomingAction.Answer).capability, AndroidIncomingAction.Answer))
            val delivery = AndroidIncomingReadyDelivery { f.now }; val host = Any()
            delivery.install(ready, host)
            when (hazard) {
                0 -> f.store.current = null
                1 -> f.now = 1000
                2 -> delivery.clear()
                3 -> { f.session.rejectIncoming(ready.owner); f.session.dismissTerminal(); f.ring("b") }
            }
            var dispatched = 0
            delivery.deliver(host, { true }, { true }, f.coordinator::refreshReady) { dispatched++; true }
            assertEquals(0, dispatched)
        }
    }

    @Test fun refresh_rebinds_only_consumed_target_and_clear_during_suspend_cannot_dispatch() = runTest {
        val f = Fixture(backgroundScope)
        val ready = assertNotNull(f.coordinator.consume(f.cold(AndroidIncomingAction.Answer).capability, AndroidIncomingAction.Answer))
        val delivery = AndroidIncomingReadyDelivery { f.now }; val host = Any(); delivery.install(ready, host)
        val release = CompletableDeferred<Unit>(); f.afterValidation = { release.await() }
        var dispatched = 0
        val job = backgroundScope.launch {
            delivery.deliver(host, { true }, { true }, f.coordinator::refreshReady) { dispatched++; true }
        }
        runCurrent(); delivery.clear(); release.complete(Unit); job.join()
        assertEquals(0, dispatched)
    }

    @Test fun notification_ledger_adoption_expiry_and_revoke_cancel_only_exact_persisted_records() {
        val old = AndroidIncomingNotificationRecord(CallOwner("old"), CallId("a"), AndroidIncomingAccount("principal", "epoch"), 1000, "old")
        val newer = old.copy(owner = CallOwner("new"), callId = CallId("b"), process = "new")
        val records = mutableListOf(old, newer); val canceled = mutableListOf<AndroidIncomingNotificationRecord>()
        val ledger = AndroidIncomingNotificationLedger({ records.toList() }, { records.remove(it) }, { canceled += it })
        ledger.reconcile(newer.account, 100)
        assertTrue(canceled.isEmpty()); assertEquals(listOf(old, newer), records)
        val adopted = old.copy(owner = CallOwner("adopted"), process = "new")
        ledger.adopt(adopted)
        assertEquals(listOf(old), canceled); assertEquals(listOf(newer), records)
        ledger.clear(old.owner)
        assertEquals(listOf(newer), records)
        ledger.revoke()
        assertEquals(listOf(old, newer), canceled); assertTrue(records.isEmpty())
    }

    @Test fun late_notification_observation_confirms_once_only_after_matching_commit() = runTest {
        val f = Fixture(backgroundScope); val owner = f.ring(); var active = false; var committed = false
        backgroundScope.launch {
            observeAndroidIncomingPresentation({ testScheduler.currentTime }, 3000, { true }, { true }, { committed }, { active },
                { AndroidIncomingPresentationGate(f.session).confirm(owner, CallId("a")) { active } })
        }
        runCurrent(); active = true; advanceTimeBy(150); runCurrent(); assertTrue(f.signal.receipts.isEmpty())
        committed = true; advanceTimeBy(150); runCurrent()
        assertEquals(listOf(CallId("a")), f.signal.receipts)
        advanceTimeBy(3000); runCurrent(); assertEquals(1, f.signal.receipts.size)
    }

    @Test fun suppressed_or_revoked_or_unusable_or_expired_notification_never_confirms() = runTest {
        for (hazard in 0..3) {
            var confirms = 0
            val job = backgroundScope.launch {
                observeAndroidIncomingPresentation({ testScheduler.currentTime }, if (hazard == 3) 0 else testScheduler.currentTime + 1000,
                    { hazard != 1 }, { hazard != 2 }, { true }, { hazard != 0 }, { confirms++ })
            }
            runCurrent(); advanceTimeBy(4000); runCurrent(); job.join()
            assertEquals(0, confirms)
        }
    }

    @Test fun receiver_deadline_finishes_while_non_cancellable_cleanup_remains_blocked() = runTest {
        var finishes = 0; var dispatched = 0
        val release = CompletableDeferred<Unit>()
        val worker = startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }, 7000, { testScheduler.currentTime }) { admitted ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
            if (admitted()) dispatched++
        }
        runCurrent(); advanceTimeBy(7000); runCurrent()
        assertEquals(1, finishes); assertFalse(worker.isCompleted); assertEquals(0, dispatched)
        release.complete(Unit); runCurrent()
        assertTrue(worker.isCompleted); assertEquals(1, finishes); assertEquals(0, dispatched)
    }

    @Test fun receiver_admission_expiry_during_validation_never_sends_reject() = runTest {
        val f = Fixture(backgroundScope); val ticket = f.cold(AndroidIncomingAction.Reject)
        val release = CompletableDeferred<Unit>(); f.afterValidation = { release.await() }
        var finishes = 0
        startAndroidIncomingReceiverWork(backgroundScope, { finishes++ }, 7000, { testScheduler.currentTime }) { admitted ->
            f.coordinator.consume(ticket.capability, ticket.action, admitted)
        }
        runCurrent(); advanceTimeBy(7000); runCurrent(); release.complete(Unit); runCurrent()
        assertEquals(1, finishes); assertTrue(f.signal.rejects.isEmpty()); assertTrue(f.signal.ends.isEmpty())
    }

    @Test fun telecom_ack_before_deadline_keeps_slow_media_and_late_ack_never_starts_media() = runTest {
        for (ack in listOf(1900L, 2100L)) {
            val f = Fixture(backgroundScope); val owner = f.ring()
            val deadline = AndroidIncomingAnswerDeadline({ testScheduler.currentTime })
            f.signal.answerAck = { kotlinx.coroutines.delay(ack) }
            f.voice.joinHook = { kotlinx.coroutines.delay(4000) }
            val job = backgroundScope.launch { f.gate.accept(CallId("a"), owner, deadline::maySend, deadline::serverAccepted) }
            runCurrent(); advanceTimeBy(2000); runCurrent()
            deadline.expire()
            assertEquals(ack < 2000, deadline.accepted())
            if (ack < 2000) { assertTrue(f.signal.ends.isEmpty()); assertFalse(job.isCompleted) }
            advanceTimeBy(5000); runCurrent()
            assertEquals(if (ack < 2000) 1 else 0, f.voice.joins)
            assertEquals(if (ack < 2000) 0 else 1, f.signal.ends.size)
        }
    }

    @Test fun missing_ack_deadline_seals_future_submission_without_fake_acceptance() = runTest {
        val deadline = AndroidIncomingAnswerDeadline({ testScheduler.currentTime })
        assertTrue(deadline.maySend())
        advanceTimeBy(2000)
        assertFalse(deadline.maySend()); assertFalse(deadline.serverAccepted()); assertFalse(deadline.accepted())
        assertFalse(deadline.result.await())
    }

    @Test fun held_shared_mutex_then_host_or_permission_revocation_prevents_wire_answer() = runTest {
        for (revoke in 0..2) {
            val f = Fixture(backgroundScope); val owner = f.ring()
            val field = CallSessionController::class.java.getDeclaredField("operation").apply { isAccessible = true }
            val mutex = field.get(f.session) as kotlinx.coroutines.sync.Mutex
            // Gate has already checked the owner when the adapter reaches this test transport hook.
            f.beforeSubmit = { mutex.lock() }
            val job = backgroundScope.launch { f.gate.accept(CallId("a"), owner) { true } }
            runCurrent()
            when (revoke) { 0 -> f.host = null; 1 -> f.granted = false; 2 -> f.now = 1000 }
            mutex.unlock(); job.join()
            assertTrue(f.signal.answers.isEmpty()); assertTrue(f.signal.ends.isEmpty())
        }
    }

    @Test fun permission_unique_callback_identity_survives_cancellation_stray_result_and_destroy() = runTest {
        val callbacks = mutableListOf<(com.botglobal.mobile.platform.device.PermissionState) -> Unit>()
        val keys = mutableListOf<String>(); var unregisters = 0
        val permission = AndroidIncomingPermissionController(object : AndroidIncomingPermissionHost {
            override fun state(permission: com.botglobal.mobile.platform.device.PermissionKind) = com.botglobal.mobile.platform.device.PermissionState.Unknown
            override fun launch(key: String, permission: com.botglobal.mobile.platform.device.PermissionKind,
                result: (com.botglobal.mobile.platform.device.PermissionState) -> Unit): () -> Unit {
                keys += key; callbacks += result; return { unregisters++ }
            }
        }, UnconfinedTestDispatcher(testScheduler), "host-a")
        var first: com.botglobal.mobile.platform.device.PermissionState? = null
        var second: com.botglobal.mobile.platform.device.PermissionState? = null
        val one = backgroundScope.launch { first = permission.requestAfterExplanation(com.botglobal.mobile.platform.device.PermissionKind.Microphone) }
        runCurrent(); one.cancel(); runCurrent()
        backgroundScope.launch { second = permission.requestAfterExplanation(com.botglobal.mobile.platform.device.PermissionKind.Microphone) }; runCurrent()
        callbacks[0](com.botglobal.mobile.platform.device.PermissionState.Granted); runCurrent()
        assertNull(first); assertNull(second); assertNotEquals(keys[0], keys[1])
        permission.destroy(); callbacks[1](com.botglobal.mobile.platform.device.PermissionState.Granted); runCurrent()
        assertNull(second); assertEquals(2, unregisters)
    }

    @Test fun reject_waiting_for_shared_mutex_is_refused_after_receiver_deadline_without_wire_end() = runTest {
        val f = Fixture(backgroundScope); val owner = f.ring()
        val ticket = assertNotNull(f.coordinator.issue(owner, CallId("a"), AndroidIncomingAction.Reject))
        val field = CallSessionController::class.java.getDeclaredField("operation").apply { isAccessible = true }
        val mutex = field.get(f.session) as kotlinx.coroutines.sync.Mutex
        f.beforeSubmit = { mutex.lock() }
        var admitted = true
        val job = backgroundScope.launch { f.coordinator.consume(ticket.capability, ticket.action) { admitted } }
        runCurrent(); admitted = false; mutex.unlock(); job.join()
        assertTrue(f.signal.rejects.isEmpty()); assertTrue(f.signal.ends.isEmpty())
    }

    @Test fun answer_or_reject_blocked_at_adapter_authority_boundary_cannot_submit_after_revoke() = runTest {
        for (answer in listOf(true, false)) {
            val f = Fixture(backgroundScope); val owner = f.ring()
            val ticket = assertNotNull(f.coordinator.issue(owner, CallId("a"), AndroidIncomingAction.Reject))
            val release = CompletableDeferred<Unit>(); f.beforeSubmit = { release.await() }
            var refused = false
            val job = backgroundScope.launch {
                try {
                    if (answer) f.gate.accept(CallId("a"), owner) { true }
                    else f.coordinator.consume(ticket.capability, ticket.action)
                } catch (_: IllegalStateException) { refused = true }
            }
            runCurrent(); f.store.current = null; release.complete(Unit); job.join()
            assertTrue(refused); assertTrue(f.signal.answers.isEmpty()); assertTrue(f.signal.rejects.isEmpty()); assertTrue(f.signal.ends.isEmpty())
        }
    }
}
