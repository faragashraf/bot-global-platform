package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.calling.CallSignalingEvent
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.calling.CallAudioRoute
import com.botglobal.mobile.platform.calling.CallCleanupResult
import com.botglobal.mobile.platform.calling.CallPlatformLifecycle
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.calling.IncomingActionNotDispatched
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.calling.CallParticipant
import com.botglobal.mobile.platform.calling.OutgoingCallRequest
import com.botglobal.mobile.platform.calling.StartCallResult
import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.identity.IdentityKind
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.FederatedIdentityGateway
import com.botglobal.mobile.platform.identity.FederatedCredential
import com.botglobal.mobile.platform.identity.FederatedCredentialType
import com.botglobal.mobile.platform.identity.FederatedIdentityProvider
import com.botglobal.mobile.platform.identity.FederatedSignInResult
import com.botglobal.mobile.platform.identity.FederatedIdentityController
import com.botglobal.mobile.platform.identity.FederatedCredentialProvider
import com.botglobal.mobile.platform.identity.FederatedCredentialResult
import com.botglobal.mobile.platform.identity.SessionVault
import com.botglobal.nqrb.app.data.NqrbIdentityApi
import com.botglobal.nqrb.app.data.NqrbSessionAvailability
import com.botglobal.nqrb.app.data.NqrbAccountDeletionApi
import com.botglobal.nqrb.app.state.NqrbAppState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import com.botglobal.mobile.platform.voice.VoiceIceConfiguration
import com.botglobal.mobile.platform.voice.VoiceMediaPeerListener
import com.botglobal.mobile.platform.voice.VoiceMediaStats
import com.botglobal.mobile.platform.voice.VoicePeerConnectionState
import com.botglobal.mobile.platform.voice.VoiceRoomController
import com.botglobal.mobile.platform.voice.ManagedVoiceRoomController
import com.botglobal.mobile.platform.voice.VoiceRoomSnapshot
import com.botglobal.mobile.platform.voice.VoiceRoomState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Instant

class NqrbIosNativeCallingTests {
    @Test fun foregroundBorrowedVoipCloseReplacesDeadHubAfterExactCleanup() = runTest {
        foregroundBorrowedVoipSuccessor(definitiveClose = true, outgoing = false, unknownCleanup = false)
    }

    @Test fun foregroundBorrowedVoipCloseAllowsFreshOutgoingWithoutSceneReset() = runTest {
        foregroundBorrowedVoipSuccessor(definitiveClose = true, outgoing = true, unknownCleanup = false)
    }

    @Test fun foregroundBorrowedVoipCloseKeepsUnknownCleanupDebtUntilCallback() = runTest {
        foregroundBorrowedVoipSuccessor(definitiveClose = true, outgoing = false, unknownCleanup = true)
    }

    @Test fun foregroundBorrowedVoipNormalHangupPreservesHealthyHub() = runTest {
        foregroundBorrowedVoipSuccessor(definitiveClose = false, outgoing = false, unknownCleanup = false)
    }

    private suspend fun TestScope.foregroundBorrowedVoipSuccessor(
        definitiveClose: Boolean, outgoing: Boolean, unknownCleanup: Boolean,
    ) {
        val host = FakeCallingHost().apply { mediaCreationSucceeds = true }
        host.incomingPayload = { argument, _ ->
            val id = argument.substringAfter("\"callId\":\"").substringBefore('"')
            """{"callId":"$id","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"1970-01-01T00:00:46Z"}"""
        }
        val session = session()
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
            sessionProvider = { session }, liveSession = { session }, nowEpochMillis = { 1_000 })
        val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
        val calling = CallSessionController(backgroundScope, bridge, voice, bridge, nowEpochMillis = { 1_000 })
        bridge.callSnapshot = { calling.state.value }
        // This hub is already ready and foreground-owned BEFORE any push exists.
        // Never beginHeadless or toggle scene/credentials to repair this trace.
        val connected = async { bridge.connect() }; runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        assertEquals(CallState.Idle, calling.state.value.state)
        assertTrue(bridge.sceneForegroundAllowed())
        val oldConnection = host.lastConnectionGeneration
        val ended = mutableListOf<String>()
        val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
            { "nqrb\u0000self\u0000subject" }, { 1_000 }, {
                assertEquals(CallState.Ended, calling.state.value.state)
                assertTrue(host.audioEnds.isNotEmpty())
                assertTrue(host.mediaCloseGenerations.isNotEmpty())
                ended += it
            })
        suspend fun accept(id: String, newConnection: Boolean) {
            host.useIncomingJoinResponse(id)
            var received: Boolean? = null
            controller.receive(id, 46_000, false) { received = it }; runCurrent()
            if (newConnection) {
                assertEquals(null, received)
                host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            }
            assertEquals(true, received)
            var presented: Boolean? = null
            controller.present(id) { presented = it }; runCurrent()
            assertEquals(true, presented)
            val acknowledgements = mutableListOf<Boolean>()
            controller.answer(id) { acknowledgements += it }; runCurrent()
            assertEquals(listOf(true), acknowledgements)
            controller.activate(id); runCurrent()
            host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
            assertEquals(CallState.Active, calling.state.value.state)
        }
        accept(IncomingId, newConnection = false)
        val oldTicket = checkNotNull(controller.ticket)
        assertEquals(false, oldTicket.ownsConnection)
        assertEquals(oldConnection, oldTicket.connection)
        assertEquals(1, host.connectCount)
        val oldMedia = voice.snapshot.value.generation
        val oldOwner = checkNotNull(oldTicket.owner)
        // Model the native system lease remaining held until didDeactivate.
        // This is a fake OS boundary; actual CallKit delivery is a device gate.
        host.systemAudioAwaitingDeactivation = true
        host.deferMediaClose = true
        host.deferAudioEnd = unknownCleanup
        if (definitiveClose) host.closeConnection(oldConnection)
        else controller.end(IncomingId)
        runCurrent()
        assertEquals(CallState.Ending, calling.state.value.state)
        assertTrue(controller.ticket === oldTicket && oldTicket.ending)
        assertTrue(ended.isEmpty())
        var premature: Boolean? = null
        controller.receive(NextIncomingId, 46_000, false) { premature = it }
        assertEquals(false, premature)
        assertFailsWith<IllegalStateException> { bridge.connect() }
        if (definitiveClose) host.eventSink.onSignalRClosed(oldConnection)
        host.eventSink.onPeerState("disconnected", oldMedia); runCurrent()
        val oldMediaCompletion = checkNotNull(host.mediaCloseCompletion)
        host.deferMediaClose = false
        oldMediaCompletion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        if (unknownCleanup) {
            // The waiter expires, but the callback-owned hardware debt remains.
            advanceTimeBy(7_001); runCurrent()
        }
        assertEquals(CallState.Ended, calling.state.value.state)
        assertEquals(null, controller.ticket)
        assertEquals(listOf(IncomingId), ended)
        assertEquals(listOf(oldOwner.value), host.audioEnds)
        assertEquals(listOf(oldMedia), host.mediaCloseGenerations)
        assertEquals(if (definitiveClose) listOf(oldConnection) else emptyList(), host.disconnectedGenerations)
        calling.dismissTerminal(); runCurrent()
        // Kotlin retirement does not synthesize an OS didDeactivate callback.
        controller.receive(NextIncomingId, 46_000, false) { premature = it }; runCurrent()
        assertEquals(false, premature)
        host.systemAudioAwaitingDeactivation = false
        if (unknownCleanup) {
            controller.receive(NextIncomingId, 46_000, false) { premature = it }; runCurrent()
            assertEquals(false, premature)
            assertEquals(1, host.connectCount)
            host.deferAudioEnd = false
            checkNotNull(host.audioEndCompletion)(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            advanceTimeBy(1_501); runCurrent()
            calling.dismissTerminal(); runCurrent()
        }
        if (outgoing) {
            host.startPayload = """{"callId":"$NextIncomingId","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
            host.useIncomingJoinResponse(NextIncomingId)
            val started = async { calling.start(outgoing()) }; runCurrent()
            assertEquals(2, host.connectCount)
            host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            assertIs<StartCallResult.Started>(started.await())
            host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
        } else accept(NextIncomingId, newConnection = definitiveClose)
        val successor = host.lastConnectionGeneration
        assertEquals(if (definitiveClose) 2 else 1, host.connectCount)
        assertEquals(definitiveClose, successor > oldConnection)
        assertTrue(host.invokedGenerations.any { it == (if (outgoing) "StartOutgoingCall" else "GetIncomingCall") to successor })
        val disconnects = host.disconnectedGenerations.toList()
        // A stale ticket retirement and late cleanup cannot touch B, including
        // when healthy A and B borrowed the SAME foreground connection.
        bridge.retireVoip(oldTicket)
        controller.end(IncomingId)
        if (definitiveClose) {
            host.eventSink.onSignalRClosed(oldConnection)
            host.eventSink.onSignalRClosed(oldConnection)
            host.eventSink.onSignalRRecovered(oldConnection)
        }
        host.eventSink.onPeerState("disconnected", oldMedia)
        oldMediaCompletion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        host.audioEndCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        assertEquals(CallId(NextIncomingId), calling.state.value.callId)
        assertEquals(CallState.Active, calling.state.value.state)
        assertEquals(disconnects, host.disconnectedGenerations)
        assertEquals(listOf(oldOwner.value), host.audioEnds)
        bridge.connect() // Must return B's ready binding without reconnecting.
        assertEquals(if (definitiveClose) 2 else 1, host.connectCount)
        if (outgoing) calling.end() else controller.end(NextIncomingId)
        runCurrent()
        assertEquals(CallState.Ended, calling.state.value.state)
        if (!definitiveClose) assertTrue(host.disconnectedGenerations.isEmpty())
    }

    @Test fun coldAcceptedInterruptionSettlesSharedOwnerBeforeSystemEndAndNextCall() = runTest {
        for (failure in listOf("closed-hidden", "peer-hidden", "peer-hidden-loss", "peer-foreground", "signal-foreground")) {
            val host = FakeCallingHost().apply { mediaCreationSucceeds = true }
            host.incomingPayload = { argument, _ ->
                val id = argument.substringAfter("\"callId\":\"").substringBefore('"')
                """{"callId":"$id","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"1970-01-01T00:00:46Z"}"""
            }
            val session = session()
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { session }, liveSession = { session }, nowEpochMillis = { 1_000 })
            bridge.beginHeadless()
            val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
            val calling = CallSessionController(backgroundScope, bridge, voice, bridge, nowEpochMillis = { 1_000 })
            bridge.callSnapshot = { calling.state.value }
            val ended = mutableListOf<String>()
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
                { "nqrb\u0000self\u0000subject" }, { 1_000 }, {
                    assertEquals(CallState.Ended, calling.state.value.state)
                    assertTrue(host.audioEnds.isNotEmpty())
                    assertTrue(host.mediaCloseGenerations.isNotEmpty())
                    ended += it
                })
            suspend fun accept(id: String) {
                host.useIncomingJoinResponse(id)
                var received: Boolean? = null
                controller.receive(id, 46_000, false) { received = it }; runCurrent()
                host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
                assertEquals(true, received, failure)
                var presented: Boolean? = null
                controller.present(id) { presented = it }; runCurrent()
                assertEquals(true, presented, failure)
                controller.activate(id)
                controller.answer(id) { assertTrue(it) }; runCurrent()
                host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
                assertEquals(CallState.Active, calling.state.value.state, failure)
            }
            accept(IncomingId)
            val oldConnection = host.lastConnectionGeneration
            val oldMedia = voice.snapshot.value.generation
            if (failure.endsWith("-foreground")) assertTrue(bridge.moveVoipScene(true))
            host.deferMediaClose = true
            // Unrelated close and peer callbacks cannot claim this owner.
            host.eventSink.onSignalRClosed(oldConnection + 100)
            host.eventSink.onPeerState("disconnected", oldMedia + 100); runCurrent()
            assertEquals(CallState.Active, calling.state.value.state)
            if (failure == "peer-hidden-loss") {
                host.eventSink.onSignalRInterrupted(oldConnection); runCurrent()
                assertEquals(CallState.Active, calling.state.value.state)
            }
            if (failure == "closed-hidden") host.eventSink.onSignalRClosed(oldConnection)
            else if (failure == "signal-foreground") host.eventSink.onSignalRInterrupted(oldConnection)
            else host.eventSink.onPeerState("disconnected", oldMedia)
            runCurrent()
            assertEquals(CallState.Ending, calling.state.value.state, failure)
            assertTrue(controller.ticket?.ending == true)
            assertTrue(ended.isEmpty(), failure)
            var premature: Boolean? = null
            controller.receive(NextIncomingId, 46_000, false) { premature = it }
            assertEquals(false, premature)
            // Repeated interruption while cleanup is in flight is idempotent.
            host.eventSink.onSignalRClosed(oldConnection)
            host.eventSink.onPeerState("disconnected", oldMedia); runCurrent()
            host.deferMediaClose = false
            host.mediaCloseCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            runCurrent()
            assertEquals(CallState.Ended, calling.state.value.state, failure)
            assertEquals(null, controller.ticket)
            assertEquals(listOf(IncomingId), ended)
            assertEquals(1, host.audioEnds.size)
            assertEquals(listOf(oldMedia), host.mediaCloseGenerations)
            assertEquals(listOf(oldConnection), host.disconnectedGenerations)
            if (failure.endsWith("-foreground")) {
                // Foreground terminal dismissal remains an explicit UI action.
                calling.dismissTerminal()
                bridge.beginHeadless()
            }
            accept(NextIncomingId)
            host.eventSink.onSignalRClosed(oldConnection)
            host.eventSink.onSignalRRecovered(oldConnection)
            host.eventSink.onPeerState("disconnected", oldMedia)
            host.mediaCloseCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            controller.end(IncomingId); runCurrent()
            assertEquals(CallId(NextIncomingId), calling.state.value.callId)
            assertEquals(CallState.Active, calling.state.value.state, failure)
            assertEquals(1, host.audioEnds.size)
            controller.end(NextIncomingId); runCurrent()
            assertEquals(listOf(IncomingId, NextIncomingId), ended)
            assertEquals(2, host.audioEnds.size)
            assertEquals(2, host.mediaCloseGenerations.size)
        }
    }

    @Test fun freshVoipProofUsesRealIdentityRenewalBeforeHiddenLookup() = runTest {
        for (mode in listOf("expired", "near", "revoked", "denied", "rotated")) {
            var saved: MobileSession? = session()
            val vault = object : SessionVault {
                override suspend fun restore() = saved
                override suspend fun save(session: MobileSession) { saved = session }
                override suspend fun clear() { saved = null }
            }
            var refreshes = 0
            val near = Instant.fromEpochMilliseconds(kotlin.time.Clock.System.now().toEpochMilliseconds() + 30_000).toString()
            val client = HttpClient(MockEngine {
                refreshes++
                if (refreshes == 2 && mode in listOf("revoked", "denied")) {
                    respond("", if (mode == "revoked") HttpStatusCode.Unauthorized else HttpStatusCode.Forbidden)
                } else {
                    if (refreshes == 2 && mode == "rotated") saved = saved!!.copy(refreshToken = "another-login")
                    respond("""{"accessToken":"synthetic-$refreshes","accessExpiresAtUtc":"${if (refreshes > 1) "2099-01-01T00:00:00Z" else if (mode == "near") near else "2000-01-01T00:00:00Z"}",
                        "refreshToken":"synthetic-refresh-$refreshes","refreshExpiresAtUtc":"2099-02-01T00:00:00Z",
                        "identity":{"membershipId":"self","subjectId":"subject","displayName":"Synthetic","isGuest":false,"applicationKey":"nqrb"}}""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            })
            val api = NqrbIdentityApi(client, "https://synthetic.invalid", vault)
            api.restore() // Suspended process retains Online even past access expiry.
            fun online() = (api.availability.value as? NqrbSessionAvailability.Online)?.session
            val gate = NqrbIosVoipAuthorizationGate(::online, { api.refreshAuthority() }, { 1 }, { true },
                { kotlin.time.Clock.System.now().toEpochMilliseconds() })
            // MockEngine dispatches off the virtual scheduler. Keep this real
            // HTTP-adapter check on real time; deadline races are tested with
            // the fully virtual authorization gate in NqrbIosVoipCallingTests.
            val proof = kotlinx.coroutines.withContext(Dispatchers.Default) { gate.authorize() }
            assertEquals(2, refreshes)
            if (mode in listOf("revoked", "denied", "rotated")) {
                assertEquals(null, proof); client.close(); continue
            }
            checkNotNull(proof)
            assertEquals("synthetic-2", proof.accessToken)
            val host = FakeCallingHost()
            host.incomingPayload = { _, _ -> """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"1970-01-01T00:00:46Z"}""" }
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { refresh -> if (refresh) api.refreshAuthority() else online() },
                liveSession = ::online, nowEpochMillis = { 1_000 })
            bridge.beginHeadless()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, nowEpochMillis = { 1_000 })
            bridge.callSnapshot = { calling.state.value }
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling, { proof.account }, { 1_000 }, {})
            var received: Boolean? = null
            controller.receive(IncomingId, 46_000, false, { gate.current(proof) }) { received = it }; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            assertEquals(true, received)
            assertEquals(proof.accessToken, host.connectAttempts.single().accessToken)
            controller.present(IncomingId) {}; runCurrent()
            assertEquals(CallState.Ringing, calling.state.value.state)
            assertEquals(2, refreshes) // No self-invalidating refresh during lookup.
            assertEquals(1, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            client.close()
        }
    }
    @Test fun twoValidatedCallsUseOneLockedProcessAfterLocalOrRemoteEnd() = runTest {
        for (remote in listOf(false, true)) {
            val host = FakeCallingHost()
            host.incomingPayload = { argument, _ ->
                val id = argument.substringAfter("\"callId\":\"").substringBefore('"')
                """{"callId":"$id","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"1970-01-01T00:00:46Z"}"""
            }
            val session = session()
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { session }, liveSession = { session }, nowEpochMillis = { 1_000 })
            bridge.beginHeadless()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, nowEpochMillis = { 1_000 })
            bridge.callSnapshot = { calling.state.value }
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
                { "nqrb\u0000self\u0000subject" }, { 1_000 }, {})
            for (id in listOf(IncomingId, NextIncomingId)) {
                var received: Boolean? = null
                controller.receive(id, 46_000, false) { received = it }; runCurrent()
                host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
                assertEquals(true, received)
                var presented: Boolean? = null
                controller.present(id) { presented = it }; runCurrent()
                assertEquals(true, presented)
                assertEquals(CallId(id), calling.state.value.callId)
                assertEquals(CallState.Ringing, calling.state.value.state)
                if (id == NextIncomingId) {
                    controller.end(IncomingId); runCurrent()
                    assertEquals(CallId(NextIncomingId), calling.state.value.callId)
                    assertEquals(CallState.Ringing, calling.state.value.state)
                }
                if (remote) host.eventSink.onSignalREvent("CallEnded", """{"callId":"$id","reason":"remote"}""", host.lastConnectionGeneration)
                else controller.end(id)
                runCurrent()
                assertEquals(CallState.Ended, calling.state.value.state)
                assertEquals(null, controller.ticket)
            }
            assertEquals(2, host.operationOrder.count { it == "GetIncomingCall" })
            assertEquals(2, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            assertEquals(2, host.disconnectedGenerations.size)
            assertEquals(false, bridge.sceneForegroundAllowed())
        }
    }
    @Test fun sequentialAdoptionNeverClearsForegroundTerminalOrCleanupDebt() = runTest {
        for (blocked in listOf("foreground", "debt", "interruption-debt", "live", "reset")) {
            val host = FakeCallingHost().apply { mediaCreationSucceeds = true; useIncomingJoinResponse() }
            host.incomingPayload = { argument, _ ->
                val id = argument.substringAfter("\"callId\":\"").substringBefore('"')
                """{"callId":"$id","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"1970-01-01T00:00:46Z"}"""
            }
            val session = session()
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { session }, liveSession = { session }, nowEpochMillis = { 1_000 })
            bridge.beginHeadless()
            val calling = CallSessionController(backgroundScope, bridge,
                ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false), bridge, nowEpochMillis = { 1_000 })
            bridge.callSnapshot = { calling.state.value }
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
                { "nqrb\u0000self\u0000subject" }, { 1_000 }, {})
            controller.receive(IncomingId, 46_000, false) {}; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            controller.present(IncomingId) {}; runCurrent()
            if (blocked == "foreground") bridge.moveVoipScene(true)
            if (blocked.endsWith("debt")) {
                controller.activate(IncomingId); controller.answer(IncomingId) {}; runCurrent()
                assertEquals(1, host.audioStarts.size)
                host.audioEndStatus = NqrbIosNativeOperationStatus.Failed
            }
            if (blocked == "interruption-debt") {
                host.eventSink.onSignalRClosed(host.lastConnectionGeneration); runCurrent()
                assertEquals(CallState.Ended, calling.state.value.state)
                assertEquals(null, controller.ticket)
            } else if (blocked != "live") { controller.end(IncomingId); runCurrent() }
            if (blocked == "reset") controller.reset()
            val before = calling.state.value
            var received: Boolean? = null
            controller.receive(NextIncomingId, 46_000, false) { received = it }; runCurrent()
            if (received == null) { host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent() }
            var presented: Boolean? = null
            controller.present(NextIncomingId) { presented = it }; runCurrent()
            assertEquals(false, presented, blocked)
            assertEquals(before, calling.state.value, blocked)
            assertEquals(1, host.operationOrder.count { it == "ConfirmIncomingReceipt" }, blocked)
            if (blocked.endsWith("debt")) {
                controller.end(NextIncomingId); runCurrent()
                host.audioEndStatus = NqrbIosNativeOperationStatus.Success
                advanceTimeBy(1_501); runCurrent()
                controller.receive(NextIncomingId, 46_000, false) { received = it }; runCurrent()
                host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
                assertEquals(true, received)
                controller.present(NextIncomingId) { presented = it }; runCurrent()
                assertEquals(true, presented)
                assertEquals(CallId(NextIncomingId), calling.state.value.callId)
                assertEquals(2, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            }
        }
    }
    @Test fun voipAnswerAcknowledgesBeforeAudioInBothOrdersAndRetiresAfterAuthLoss() = runTest {
        for (activationFirst in listOf(false, true)) {
            val host = FakeCallingHost().apply { mediaCreationSucceeds = true; useIncomingJoinResponse() }
            var online: MobileSession? = session()
            val now = { 1_000L + testScheduler.currentTime }
            val expiry = now() + 45_000
            host.incomingPayload = { _, _ -> """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","callerDisplayName":"Bero","expiresAtUtc":"${Instant.fromEpochMilliseconds(expiry)}"}""" }
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { online }, liveSession = { online }, nowEpochMillis = now)
            bridge.beginHeadless()
            val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
            val calling = CallSessionController(backgroundScope, bridge, voice, bridge, nowEpochMillis = now)
            bridge.callSnapshot = { calling.state.value }
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
                { "nqrb\u0000self\u0000subject" }, now, {})
            controller.receive(IncomingId, expiry, false) {}; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            controller.present(IncomingId) {}; runCurrent()
            if (activationFirst) controller.activate(IncomingId)
            val acknowledgements = mutableListOf<Boolean>()
            controller.answer(IncomingId) { acknowledgements += it }; runCurrent()
            assertEquals(listOf(true), acknowledgements)
            assertEquals(if (activationFirst) 1 else 0, host.audioStarts.size)
            if (!activationFirst) { controller.activate(IncomingId); runCurrent() }
            assertEquals(1, host.audioStarts.size)
            assertEquals(1, host.operationOrder.count { it == "AnswerIncomingCall" })
            online = null; bridge.authorityChanged(); runCurrent()
            assertEquals(CallState.Ended, calling.state.value.state)
            assertEquals(1, host.disconnectedGenerations.size)
            controller.activate(IncomingId); runCurrent()
            assertEquals(1, host.audioStarts.size)
            assertEquals(listOf(true), acknowledgements)
        }
    }
    @Test fun voipLateRegistrationAuthorityCannotValidateUnderAnotherCredential() = runTest {
        val host = FakeCallingHost()
        val session = session()
        var verified = true
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
            sessionProvider = { session }, liveSession = { session }, nowEpochMillis = { 1_000 })
        bridge.beginHeadless()
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, nowEpochMillis = { 1_000 })
        val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
            { "nqrb\u0000self\u0000subject" }, { 1_000 }, {})
        host.deferredMethod = "GetIncomingCall"
        var accepted: Boolean? = null
        controller.receive(IncomingId, 46_000, false, isAuthorized = { verified }) { accepted = it }; runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
        verified = false
        host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
            """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"1970-01-01T00:00:46Z"}"""))
        runCurrent()
        assertEquals(false, accepted)
        assertEquals(1, host.disconnectedGenerations.size)
        assertEquals(null, controller.ticket)
    }
    @Test fun voipProductionControllerAdoptsExactValidatedEventInBothPresentationOrders() = runTest {
        for (reportedFirst in listOf(false, true)) {
            val host = FakeCallingHost()
            val session = session()
            val now = { 1_000L + testScheduler.currentTime }
            val expiry = now() + 45_000
            val wireExpiry = Instant.fromEpochMilliseconds(expiry).toString().removeSuffix("Z").let {
                if ('.' in it) it + "4567Z" else it + ".0004567Z"
            }
            host.incomingPayload = { _, _ -> """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","callerDisplayName":"Bero","expiresAtUtc":"$wireExpiry"}""" }
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { session }, liveSession = { session }, nowEpochMillis = now)
            bridge.beginHeadless()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, nowEpochMillis = now)
            bridge.callSnapshot = { calling.state.value }
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
                { "nqrb\u0000self\u0000subject" }, now, {})
            var received: Boolean? = null
            controller.receive(IncomingId, expiry, reportedFirst) { received = it }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            assertEquals(true, received)
            assertEquals(0, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            var presented: Boolean? = null
            controller.present(IncomingId) { presented = it }; runCurrent()
            assertEquals(true, presented)
            assertEquals(CallState.Ringing, calling.state.value.state)
            assertEquals(1, host.operationOrder.count { it == "GetIncomingCall" })
            assertEquals(1, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            controller.present(IncomingId) {}; runCurrent()
            assertEquals(1, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            controller.end(NextIncomingId); runCurrent()
            assertEquals(CallState.Ringing, calling.state.value.state)
            controller.end(IncomingId); runCurrent()
            assertEquals(CallState.Ended, calling.state.value.state)
            assertEquals(1, host.endGenerations.size)
            assertEquals(listOf(host.lastConnectionGeneration), host.disconnectedGenerations)
            assertEquals(null, controller.ticket)
        }
    }
    @Test fun voipEndBeforeAuthOrLookupNeverRevivesAndReclaimsOnlyOwnedSocket() = runTest {
        for (barrier in listOf("auth", "lookup", "failed", "foreground")) {
            val host = FakeCallingHost()
            val session = session()
            val auth = CompletableDeferred<Unit>()
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { session }, liveSession = { session }, nowEpochMillis = { 1_000 })
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, nowEpochMillis = { 1_000 })
            bridge.callSnapshot = { calling.state.value }
            if (barrier == "foreground") {
                val connected = async { bridge.connect() }; runCurrent()
                host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
            } else bridge.beginHeadless()
            host.deferredMethod = "GetIncomingCall"
            val controller = NqrbIosVoipCallController(backgroundScope, bridge, calling,
                { if (barrier == "auth") auth.await(); "nqrb\u0000self\u0000subject" }, { 1_000 }, {})
            var result: Boolean? = null
            controller.receive(IncomingId, 46_000, false) { result = it }; runCurrent()
            if (barrier != "auth" && barrier != "foreground") {
                host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            }
            if (barrier != "failed" && barrier != "foreground") controller.end(IncomingId)
            auth.complete(Unit)
            host.methodCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            runCurrent()
            assertEquals(false, result)
            assertEquals(CallState.Idle, calling.state.value.state)
            assertEquals(0, host.operationOrder.count { it == "ConfirmIncomingReceipt" || it == "AnswerIncomingCall" })
            assertEquals(if (barrier == "auth" || barrier == "foreground") 0 else 1, host.disconnectedGenerations.size)
        }
    }
    @Test fun headlessDefaultBridgeCannotOpenGeneralCallingOrPrompt() = runTest {
        val host = FakeCallingHost()
        var authReads = 0
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid/hubs/calling", host,
            sessionProvider = { authReads++; session() })
        bridge.beginHeadless()
        assertTrue(runCatching { bridge.connect() }.isFailure)
        assertEquals(0, authReads)
        assertEquals(com.botglobal.mobile.platform.device.PermissionState.Unavailable,
            bridge.requestAfterExplanation(com.botglobal.mobile.platform.device.PermissionKind.Microphone))
    }
    private class BackgroundFixture(
        val host: FakeCallingHost, val bridge: NqrbIosCallingBridge,
        val calling: CallSessionController, val voice: ManagedVoiceRoomController,
        val lifecycle: NqrbIosLifecycleController,
        var online: MobileSession?,
    ) {
        var authorityGate: CompletableDeferred<Unit>? = null
        var liveRead: (() -> MobileSession?)? = null
        var readsUntilBarrier: Int? = null
        var refreshed: MobileSession? = null
        var refreshRequests = 0
        var hiddenRefreshRequests = 0
        var afterRefresh: (() -> Unit)? = null
    }

    private suspend fun TestScope.activeBackgroundFixture(incoming: Boolean, lifetimeMillis: Long = 600_000,
        markGate: CompletableDeferred<Unit>? = null): BackgroundFixture {
        val host = FakeCallingHost().apply {
            mediaCreationSucceeds = true
            startPayload = """{"callId":"$IncomingId","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
            useIncomingJoinResponse()
        }
        val base = kotlin.time.Clock.System.now().toEpochMilliseconds()
        var fixture: BackgroundFixture? = null
        val initial = session(accessExpiresAtUtc = Instant.fromEpochMilliseconds(base + testScheduler.currentTime + lifetimeMillis).toString())
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid/hubs/calling", host,
            sessionProvider = { force ->
                val f = fixture
                if (force) {
                    checkNotNull(f).refreshRequests++
                    if (!f.bridge.sceneForegroundAllowed()) f.hiddenRefreshRequests++
                    f.online = f.refreshed
                    f.afterRefresh?.invoke()
                    return@NqrbIosCallingBridge f.online
                }
                if (f?.readsUntilBarrier != null) f.readsUntilBarrier = f.readsUntilBarrier!! - 1
                if (f?.readsUntilBarrier == null || f.readsUntilBarrier!! <= 0) f?.authorityGate?.await()
                if (f == null) initial else f.online
            },
            nowEpochMillis = { base + testScheduler.currentTime }, liveSession = { fixture?.let { it.liveRead?.invoke() ?: it.online } })
        val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
        val platform = object : CallPlatformLifecycle by bridge {
            override suspend fun markActive(owner: CallOwner) { markGate?.await(); bridge.markActive(owner) }
        }
        var ownerSequence = 0
        val calling = CallSessionController(backgroundScope, bridge, voice, platform,
            nowEpochMillis = { base + testScheduler.currentTime }, ownerFactory = {
                CallOwner(if (++ownerSequence == 1) "retained-$incoming" else "successor-$incoming-$ownerSequence")
            })
        val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
        val result = BackgroundFixture(host, bridge, calling, voice, lifecycle, initial)
        fixture = result
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        runCurrent()
        if (incoming) {
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
            assertIs<StartCallResult.Started>(calling.acceptIncoming())
        } else assertIs<StartCallResult.Started>(calling.start(outgoing()))
        runCurrent(); host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
        assertEquals(CallState.Active, calling.state.value.state)
        return result
    }

    @Test
    fun audio_start_handoff_is_owned_before_host_submission_and_retired_on_every_exit() = runTest {
        for (barrier in listOf("before-registration", "queued", "committed")) {
            for (exit in listOf("home", "logout", "cancel", "timeout")) {
                val host = FakeCallingHost().apply { deferAudioStart = true; audioStartBarrier = barrier }
                val bridge = bridge(host, this)
                val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
                val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
                val connected = async { bridge.connect() }; runCurrent()
                host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
                val started = async { calling.start(outgoing()) }; runCurrent()
                assertEquals(1, host.audioStarts.size)
                val old = host.audioStarts.single()
                when (exit) {
                    "home" -> lifecycle.onBackground()
                    "logout" -> bridge.beforeAccountTeardown()
                    "cancel" -> started.cancel()
                    else -> advanceTimeBy(7_001)
                }
                runCurrent()
                if (exit in listOf("home", "logout")) { advanceTimeBy(7_001); runCurrent() }
                assertTrue(!old.eligible(), "$barrier/$exit must fence queued native registration")
                host.completeAudioStart(old)
                runCurrent()
                assertTrue(host.audioEnds.contains(old.owner), "$barrier/$exit must issue exact cleanup")
                assertTrue(host.nativeAudioOwner == null)
                assertEquals(1, host.audioEnds.count { it == old.owner })
                if (exit != "logout") {
                    lifecycle.onForeground(); runCurrent()
                    val reconnect = async { bridge.connect() }; runCurrent()
                    host.completeConnect(NqrbIosNativeOperationStatus.Success); reconnect.await()
                    host.deferAudioStart = false
                    val successor = CallOwner("successor-$barrier-$exit")
                    bridge.start(successor, CallId("successor"), CallParticipant("bero", "Bero"), com.botglobal.mobile.platform.calling.CallDirection.Outgoing)
                    host.completeAudioStart(old) // old callback cannot retire the new attempt
                    assertEquals(successor.value, host.nativeAudioOwner)
                    bridge.end(successor, CallTerminationReason.Local, CallCleanupResult.Succeeded)
                }
            }
        }
    }

    @Test
    fun visible_near_expiry_terminal_survives_refresh_and_home_without_echo() = runTest {
        for (incoming in listOf(false, true)) for (delivery in listOf(false, true))
        for (refresh in listOf("same", "denied", "rotated", "home")) for (homeAtRefresh in listOf(false, true)) {
            val label = "incoming=$incoming/delivery=$delivery/refresh=$refresh/homeAtRefresh=$homeAtRefresh"
            val f = activeBackgroundFixture(incoming)
            f.online = f.online!!.copy(accessExpiresAtUtc = Instant.fromEpochMilliseconds(kotlin.time.Clock.System.now().toEpochMilliseconds() + 30_000).toString())
            f.refreshed = when (refresh) {
                "denied" -> null
                "rotated" -> session(membershipId = "different")
                else -> session(accessToken = "renewed")
            }
            if (refresh == "home") f.authorityGate = CompletableDeferred()
            if (homeAtRefresh) f.afterRefresh = { f.lifecycle.onBackground() }
            f.host.eventSink.onSignalREvent(if (delivery) "CallDeliveryChanged" else "CallEnded",
                if (delivery) """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}"""
                else """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
            runCurrent()
            if (refresh == "home") { f.lifecycle.onBackground(); runCurrent(); f.authorityGate!!.complete(Unit); runCurrent() }
            assertEquals(if (delivery) CallState.Expired else CallState.Ended, f.calling.state.value.state, label)
            assertEquals(if (delivery) CallTerminationReason.Expired else CallTerminationReason.Remote, f.calling.state.value.terminationReason, label)
            assertTrue(f.host.endGenerations.isEmpty(), label)
            assertEquals(1, f.host.audioEnds.size, label)
            if (refresh != "home") assertTrue(f.refreshRequests > 0, label)
            assertEquals(0, f.hiddenRefreshRequests, label)
            val terminalState = f.calling.state.value
            val starts = f.host.audioStarts.size
            // Receipt retention must never reopen the old wire for new offers.
            f.host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, NextIncomingId), f.host.lastConnectionGeneration)
            runCurrent()
            assertEquals(terminalState, f.calling.state.value, label)
            assertEquals(starts, f.host.audioStarts.size, label)
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    @Test
    fun concurrent_audio_issuer_is_revoked_before_native_registration_and_cannot_touch_successor() = runTest {
        // Keep this truly concurrent schedule on the real dispatcher throughout;
        // mixing virtual background timers with a blocked real issuer can expire
        // StartOutgoingCall before the fixture reaches the intended audio seam.
        kotlinx.coroutines.withContext(Dispatchers.Default) {
        for (exit in listOf("home", "logout", "cancel", "timeout")) {
            val host = FakeCallingHost()
            host.onConnect = { host.completeConnect(NqrbIosNativeOperationStatus.Success) }
            val workJob = kotlinx.coroutines.SupervisorJob()
            val workScope = kotlinx.coroutines.CoroutineScope(workJob + Dispatchers.Default)
            val entered = CompletableDeferred<() -> Boolean>()
            val release = AtomicInt(0)
            try {
            host.beforeAudioRegistration = { eligible ->
                entered.complete(eligible)
                val deadline = kotlin.time.Clock.System.now().toEpochMilliseconds() + 15_000
                while (release.load() == 0) {
                    check(kotlin.time.Clock.System.now().toEpochMilliseconds() < deadline) { "registration barrier deadline" }
                }
            }
            val bridge = bridge(host, workScope)
            val calling = CallSessionController(workScope, bridge, TestVoiceRoom(), bridge)
            val lifecycle = NqrbIosLifecycleController(workScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
            bridge.connect()
            val started = async(Dispatchers.Default) { calling.start(outgoing()) }
            started.invokeOnCompletion { error ->
                if (!entered.isCompleted) entered.completeExceptionally(error ?: IllegalStateException("issuer did not reach audio registration"))
            }
            val eligible = entered.await()
            try {
                assertTrue(host.audioStarts.isEmpty(), exit)
                when (exit) {
                    "home" -> lifecycle.onBackground()
                    "logout" -> bridge.beforeAccountTeardown()
                    "cancel" -> started.cancel()
                    else -> kotlinx.coroutines.withContext(Dispatchers.Default) { kotlinx.coroutines.delay(7_050) }
                }
                assertTrue(!eligible(), "$exit must revoke a truly concurrent pre-registration issuer")
            } finally { release.store(1) }
            runCatching { started.await() }
            kotlinx.coroutines.withTimeout(15_000) {
                while (bridge.hasCleanupReservation()) kotlinx.coroutines.delay(1)
            }
            assertEquals(1, host.audioStarts.size, exit)
            val old = host.audioStarts.single()
            assertTrue(host.nativeAudioOwner == null, exit)
            assertEquals(1, host.audioEnds.count { it == old.owner }, exit)
            host.beforeAudioRegistration = {}
            if (exit != "logout") {
                lifecycle.onForeground()
                kotlinx.coroutines.withTimeout(15_000) {
                    while (!bridge.sceneForegroundAllowed()) kotlinx.coroutines.delay(1)
                }
                bridge.connect()
                assertIs<StartCallResult.Started>(calling.start(outgoing()), exit)
                val successor = host.audioStarts.last()
                assertTrue(successor.id != old.id, exit)
                host.completeAudioStart(old)
                assertEquals(successor.owner, host.nativeAudioOwner, exit)
                assertEquals(1, host.audioEnds.count { it == old.owner }, exit)
                calling.end()
            }
            } finally {
                release.store(1)
                workJob.cancelAndJoin()
            }
        }
        }
    }

    @Test
    fun queued_exact_terminal_keeps_its_sequence_across_refresh_revocation_before_mailbox_emission() = runTest {
        for (incoming in listOf(false, true)) for (expired in listOf(false, true)) for (rotated in listOf(false, true)) {
            val label = "queued/incoming=$incoming/expired=$expired/rotated=$rotated"
            val f = activeBackgroundFixture(incoming)
            val authority = checkNotNull(f.bridge.mediaGenerationAuthority(CallId(IncomingId)))
            f.online = f.online!!.copy(accessExpiresAtUtc = Instant.fromEpochMilliseconds(
                kotlin.time.Clock.System.now().toEpochMilliseconds() + 30_000).toString())
            f.refreshed = if (rotated) session(membershipId = "different") else null
            val generation = f.host.lastConnectionGeneration
            f.host.eventSink.onSignalREvent("CallEnded",
                """{"callId":"$IncomingId","reason":"${if (expired) "expired" else "remote"}"}""", generation)
            val sequence = f.bridge.eventWatermark
            // No runCurrent yet: an unrelated foreground fresh validation revokes
            // the epoch while the first terminal is still in the bridge mailbox.
            assertTrue(!authority.check(), label)
            assertTrue(f.bridge.eventWatermark > sequence, label)
            f.host.eventSink.onSignalREvent("CallEnded",
                """{"callId":"$IncomingId","reason":"rejected"}""", generation)
            runCurrent()
            assertEquals(if (expired) CallState.Expired else CallState.Ended, f.calling.state.value.state, label)
            assertEquals(if (expired) CallTerminationReason.Expired else CallTerminationReason.Remote,
                f.calling.state.value.terminationReason, label)
            assertEquals(1, f.host.audioEnds.size, label)
            assertTrue(f.host.endGenerations.isEmpty(), label)
            assertEquals(0, f.hiddenRefreshRequests, label)
        }
    }

    @Test
    fun never_answered_reject_or_expiry_has_no_native_debt_and_allows_fresh_calls() = runTest {
        for (reject in listOf(false, true)) for (outgoingNext in listOf(false, true)) {
            val label = "reject=$reject/outgoingNext=$outgoingNext"
            val host = FakeCallingHost().apply {
                startPayload = """{"callId":"$NextIncomingId","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
            }
            val epoch = 1_000_000L
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host, { session() },
                { epoch + testScheduler.currentTime })
            val connected = async { bridge.connect() }; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
            val expires = Instant.fromEpochMilliseconds(epoch + testScheduler.currentTime + 1_000)
            host.incomingPayload = { argument, _ ->
                val id = argument.substringAfter("\"callId\":\"").substringBefore('"')
                val expiry = if (id == IncomingId) expires.toString() else "2099-01-01T00:00:00Z"
                """{"callId":"$id","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"$expiry"}"""
            }
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge,
                nowEpochMillis = { epoch + testScheduler.currentTime })
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state, label)
            if (reject) calling.rejectIncoming() else { advanceTimeBy(1_001); runCurrent() }
            assertEquals(if (reject) CallState.Rejected else CallState.Expired, calling.state.value.state, label)
            assertTrue(host.audioStarts.isEmpty(), label)
            assertTrue(host.audioEnds.isEmpty(), label)
            if (outgoingNext) {
                assertIs<StartCallResult.Started>(calling.start(outgoing()), label)
                assertEquals(1, host.audioStarts.size, label)
            } else {
                host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, NextIncomingId), host.lastConnectionGeneration)
                runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state, label)
                assertTrue(host.audioStarts.isEmpty(), label)
            }
            assertEquals(NextIncomingId, calling.state.value.callId?.value, label)
            assertTrue(host.audioEnds.isEmpty(), label)
            calling.clearForAccountChange(); bridge.disconnect()
        }
    }

    @Test
    fun issued_failed_audio_start_keeps_exact_debt_and_three_attempt_cleanup_bound() = runTest {
        val host = FakeCallingHost().apply {
            deferAudioStart = true; audioStartBarrier = "committed"
            audioEndStatus = NqrbIosNativeOperationStatus.Failed
        }
        val bridge = bridge(host, backgroundScope)
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        val connected = async { bridge.connect() }; runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val started = async { calling.start(outgoing()) }; runCurrent()
        val attempt = host.audioStarts.single()
        assertEquals(attempt.owner, host.nativeAudioOwner)
        attempt.completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        runCurrent(); assertIs<StartCallResult.Failed>(started.await())
        repeat(5) {
            assertEquals(CallCleanupResult.Unknown,
                bridge.end(CallOwner(attempt.owner), CallTerminationReason.Failed, CallCleanupResult.Unknown))
        }
        advanceTimeBy(40_000); runCurrent()
        assertEquals(3, host.audioEnds.size)
        assertTrue(host.audioEnds.all { it == attempt.owner })
        assertFailsWith<IllegalStateException> {
            bridge.start(CallOwner("blocked-successor"), CallId(NextIncomingId), CallParticipant("bero", "Bero"),
                com.botglobal.mobile.platform.calling.CallDirection.Outgoing)
        }
        assertEquals(1, host.audioStarts.size)
        assertEquals(3, host.audioEnds.size)
    }

    @Test
    fun visible_near_expiry_offer_still_requires_fresh_validation_and_actual_expiry_blocks_ingress() = runTest {
        for (actuallyExpired in listOf(false, true)) {
            val host = FakeCallingHost()
            var current: MobileSession? = session()
            var refreshes = 0
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { force -> if (force) { refreshes++; current = session() }; current },
                liveSession = { current })
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            val connected = async { bridge.connect() }; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
            current = current!!.copy(accessExpiresAtUtc = Instant.fromEpochMilliseconds(
                kotlin.time.Clock.System.now().toEpochMilliseconds() + if (actuallyExpired) -1_000 else 30_000).toString())
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent()
            assertEquals(if (actuallyExpired) CallState.Idle else CallState.Ringing, calling.state.value.state)
            assertEquals(if (actuallyExpired) 0 else 1, refreshes)
            assertEquals(if (actuallyExpired) 0 else 1, host.invokedGenerations.count { it.first == "GetIncomingCall" })
            assertTrue(host.audioStarts.isEmpty())
        }
    }

    @Test
    fun near_expiry_media_ingress_keeps_foreground_validation_and_actual_expiry_fence() = runTest {
        for (incoming in listOf(false, true)) {
            val f = activeBackgroundFixture(incoming)
            var signals = 0
            backgroundScope.launch { f.bridge.signals.collect { signals++ } }; runCurrent()
            f.online = f.online!!.copy(accessExpiresAtUtc = Instant.fromEpochMilliseconds(
                kotlin.time.Clock.System.now().toEpochMilliseconds() + 30_000).toString())
            f.refreshed = session()
            val payload = """{"callId":"$IncomingId","receiverGeneration":${f.voice.snapshot.value.generation},"muted":true}"""
            f.host.eventSink.onSignalREvent("CallMuteState", payload, f.host.lastConnectionGeneration); runCurrent()
            assertEquals(1, signals)
            assertTrue(checkNotNull(f.bridge.mediaGenerationAuthority(CallId(IncomingId))).check())
            assertEquals(1, f.refreshRequests)
            f.online = f.online!!.copy(accessExpiresAtUtc = "2000-01-01T00:00:00Z")
            f.host.eventSink.onSignalREvent("CallMuteState", payload, f.host.lastConnectionGeneration)
            f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
            runCurrent()
            assertEquals(1, signals)
            assertEquals(CallState.Active, f.calling.state.value.state)
            assertEquals(0, f.bridge.terminalReceiptCount)
            assertEquals(0, f.hiddenRefreshRequests)
        }
    }

    @Test
    fun idle_terminal_receipts_are_bounded_and_burst_preserves_exact_active_debt() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }; runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        fun burst(target: NqrbIosCallingBridge, generation: Long, count: Int) {
            repeat(count) { target.onSignalREvent("CallEnded", """{"callId":"unrelated-$count-$it","reason":"remote"}""", generation) }
        }
        burst(bridge, host.lastConnectionGeneration, 34); assertEquals(33, bridge.terminalReceiptCount)
        burst(bridge, host.lastConnectionGeneration, 1000); assertEquals(33, bridge.terminalReceiptCount)
        val f = activeBackgroundFixture(false)
        f.authorityGate = CompletableDeferred()
        f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
        runCurrent()
        burst(f.bridge, f.host.lastConnectionGeneration, 1000)
        assertEquals(33, f.bridge.terminalReceiptCount)
        f.lifecycle.onBackground(); runCurrent(); f.authorityGate!!.complete(Unit); runCurrent()
        assertEquals(CallTerminationReason.Remote, f.calling.state.value.terminationReason)
        assertEquals(1, f.host.audioEnds.size)
        assertTrue(f.host.endGenerations.isEmpty())
    }

    private fun BackgroundFixture.identityGateway() = bridge.identityGateway(object : FederatedIdentityGateway {
        override suspend fun restore() = online
        override suspend fun logout() { online = null; bridge.authorityChanged() }
        override suspend fun authenticate(credential: FederatedCredential): FederatedSignInResult {
            online = session()
            bridge.authorityChanged()
            return FederatedSignInResult.Authenticated(online!!)
        }
    })

    private suspend fun TestScope.connectSuccessor(f: BackgroundFixture) {
        val next = async { f.bridge.connect() }; runCurrent()
        f.host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
    }

    private suspend fun TestScope.startSuccessor(host: FakeCallingHost, calling: CallSessionController,
        voice: ManagedVoiceRoomController) {
        host.deferredMethod = null
        host.startPayload = """{"callId":"$NextIncomingId","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
        host.useIncomingJoinResponse(NextIncomingId)
        calling.dismissTerminal()
        assertIs<StartCallResult.Started>(calling.start(outgoing()))
        runCurrent(); host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
        assertEquals(CallState.Active, calling.state.value.state)
        assertEquals(CallId(NextIncomingId), calling.state.value.callId)
    }

    @Test
    fun actual_app_logout_and_deletion_then_identity_api_online_signin_recover_in_same_visible_scene() = runTest {
        for (deletion in listOf(false, true)) for (phase in listOf("idle", "active", "pre-peer")) {
            var saved: MobileSession? = null
            val vault = object : SessionVault {
                override suspend fun restore() = saved
                override suspend fun save(session: MobileSession) { saved = session }
                override suspend fun clear() { saved = null }
            }
            var authentications = 0
            val client = HttpClient(MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/mobile/nqrb/identity/federated" -> {
                        authentications++
                        respond("""{"accessToken":"same-synthetic-token","accessExpiresAtUtc":"2099-01-01T00:00:00Z",
                            "refreshToken":"synthetic-refresh","refreshExpiresAtUtc":"2099-02-01T00:00:00Z",
                            "identity":{"membershipId":"self","subjectId":"subject","displayName":"Synthetic",
                            "isGuest":false,"applicationKey":"nqrb"}}""", HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                    "/api/mobile/nqrb/identity/logout", "/api/mobile/nqrb/account" -> respond("", HttpStatusCode.NoContent)
                    else -> error("Unplanned synthetic HTTP request")
                }
            })
            val api = NqrbIdentityApi(client, "https://synthetic.invalid", vault)
            val host = FakeCallingHost().apply {
                mediaCreationSucceeds = true; useIncomingJoinResponse()
                onConnect = { completeConnect(NqrbIosNativeOperationStatus.Success) }
            }
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host,
                sessionProvider = { check(!it); (api.availability.value as? NqrbSessionAvailability.Online)?.session },
                liveSession = { (api.availability.value as? NqrbSessionAvailability.Online)?.session })
            val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
            var ownerSequence = 0
            val calling = CallSessionController(backgroundScope, bridge, voice, bridge,
                ownerFactory = { CallOwner("real-path-${++ownerSequence}") })
            val credentials = object : FederatedCredentialProvider {
                override suspend fun acquire(provider: FederatedIdentityProvider) = FederatedCredentialResult.Acquired(
                    FederatedCredential(provider, FederatedCredentialType.IdToken, "synthetic-google"))
            }
            val teardownEntered = CompletableDeferred<Unit>()
            val app = NqrbAppState(identity = FederatedIdentityController(credentials, bridge.identityGateway(api)),
                calling = calling, callActionScope = backgroundScope, sessionAvailability = api,
                accountDeletion = NqrbAccountDeletionApi(client, "https://synthetic.invalid", vault),
                onBeforeAccountTeardown = { bridge.beforeAccountTeardown(); teardownEntered.complete(Unit) })
            NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
            backgroundScope.launch { api.availability.collect { bridge.authorityChanged() } }
            app.signInWithGoogle(); runCurrent()
            assertIs<NqrbSessionAvailability.Online>(api.availability.value)
            var acceptance: kotlinx.coroutines.Deferred<StartCallResult>? = null
            if (phase != "idle") {
                host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
                runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
                if (phase == "pre-peer") host.deferredMethod = "GetCallIceConfiguration"
                acceptance = async { calling.acceptIncoming() }; runCurrent()
                if (phase == "active") {
                    assertIs<StartCallResult.Started>(acceptance.await())
                    host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
                    assertEquals(CallState.Active, calling.state.value.state)
                }
            }
            val teardown = async { if (deletion) app.deleteAccount() else app.logout() }; runCurrent()
            teardownEntered.await(); runCurrent()
            if (phase == "pre-peer") {
                assertEquals(listOf("real-path-1"), host.audioEnds)
                assertTrue(host.mediaCloseGenerations.isEmpty())
                host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
                    """{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}"""))
                runCurrent(); acceptance!!.await()
            }
            teardown.await(); runCurrent()
            assertIs<NqrbSessionAvailability.Unavailable>(api.availability.value)
            assertFailsWith<IllegalStateException> { bridge.connect() }
            val connects = host.connectCount
            app.signInWithGoogle(); runCurrent()
            assertEquals(2, authentications)
            assertIs<NqrbSessionAvailability.Online>(api.availability.value)
            assertTrue(bridge.sceneForegroundAllowed())
            assertTrue(host.connectCount > connects, "$deletion/$phase must connect without Home-return")
            assertEquals(if (phase == "idle") 0 else 1, host.audioEnds.size)
            startSuccessor(host, calling, voice)
            client.close()
        }
    }

    @Test
    fun second_terminal_check_crosses_home_and_fallback_then_recovers_without_another_scene_edge() = runTest {
        for (delivery in listOf(false, true)) {
            val f = activeBackgroundFixture(true)
            f.authorityGate = CompletableDeferred(); f.readsUntilBarrier = 2
            f.host.eventSink.onSignalREvent(if (delivery) "CallDeliveryChanged" else "CallEnded",
                if (delivery) """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}"""
                else """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
            runCurrent(); assertEquals(0, f.readsUntilBarrier)
            f.lifecycle.onBackground(); runCurrent(); advanceTimeBy(7_001); runCurrent()
            assertEquals(1, f.host.audioEnds.size)
            f.lifecycle.onForeground(); runCurrent()
            assertFailsWith<IllegalStateException> { f.bridge.connect() }
            f.authorityGate!!.complete(Unit); advanceTimeBy(7_001); runCurrent()
            assertEquals(if (delivery) CallState.Expired else CallState.Ended, f.calling.state.value.state)
            assertEquals(if (delivery) CallTerminationReason.Expired else CallTerminationReason.Remote, f.calling.state.value.terminationReason)
            assertTrue(f.host.endGenerations.isEmpty())
            connectSuccessor(f)
            assertEquals(0, f.bridge.terminalReceiptCount)
            startSuccessor(f.host, f.calling, f.voice)
        }
    }

    @Test
    fun authenticated_terminal_on_replacement_or_before_inflight_roll_retires_all_sockets() = runTest {
        for (inFlight in listOf(false, true)) {
            val f = activeBackgroundFixture(true)
            val original = f.host.lastConnectionGeneration
            f.authorityGate = CompletableDeferred(); f.readsUntilBarrier = 1
            if (inFlight) {
                f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", original)
                runCurrent()
            }
            // Only the admitted consumer remains suspended; replacement reads run.
            f.readsUntilBarrier = 100
            f.online = f.online!!.copy(accessToken = "rotated")
            val connecting = async { runCatching { f.bridge.connect() } }; runCurrent()
            val replacement = f.host.lastConnectionGeneration
            if (!inFlight) {
                f.host.completeConnect(NqrbIosNativeOperationStatus.Success); assertTrue(connecting.await().isSuccess)
                f.readsUntilBarrier = 1
                f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", replacement)
                runCurrent()
            }
            f.lifecycle.onBackground(); runCurrent(); advanceTimeBy(7_001); runCurrent()
            assertTrue(replacement in f.host.disconnectedGenerations)
            if (inFlight) {
                f.host.completeConnect(NqrbIosNativeOperationStatus.Success)
                assertTrue(connecting.await().isFailure)
            }
            f.lifecycle.onForeground(); runCurrent()
            f.authorityGate!!.complete(Unit); advanceTimeBy(7_001); runCurrent()
            assertEquals(CallTerminationReason.Remote, f.calling.state.value.terminationReason)
            assertTrue(f.host.endGenerations.isEmpty())
            assertTrue(original in f.host.disconnectedGenerations)
            assertTrue(!f.bridge.hasCleanupReservation())
            connectSuccessor(f)
            startSuccessor(f.host, f.calling, f.voice)
        }
    }

    @Test
    fun previously_committed_proof_cannot_cover_a_later_failed_home_proof() = runTest {
        for (timeout in listOf(false, true)) {
            val f = activeBackgroundFixture(true)
            f.lifecycle.onBackground(); runCurrent()
            assertEquals(CallState.Active, f.calling.state.value.state)
            // A second Home/inactive edge starts a distinct proof while the
            // previously committed cap still exists. Foreground queues behind it.
            f.host.deferBackgroundProof = true
            f.lifecycle.onBackground(); runCurrent()
            f.lifecycle.onForeground()
            if (timeout) advanceTimeBy(501)
            else f.host.backgroundProofCallback!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            runCurrent()
            assertEquals(CallState.Ended, f.calling.state.value.state)
            assertEquals(1, f.host.audioEnds.size)
            assertEquals(1, f.host.mediaCloseGenerations.size)
            connectSuccessor(f)
        }
    }

    @Test
    fun revoked_wire_cannot_replace_the_first_terminal_receipt() = runTest {
        for (logout in listOf(false, true)) {
            val f = activeBackgroundFixture(true, lifetimeMillis = 80_000)
            val generation = f.host.lastConnectionGeneration
            f.authorityGate = CompletableDeferred(); f.readsUntilBarrier = 2
            f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", generation)
            runCurrent()
            if (logout) { f.bridge.beforeAccountTeardown(); f.online = null }
            else {
                f.lifecycle.onBackground(); runCurrent()
                f.online = f.online!!.copy(accessExpiresAtUtc = "2000-01-01T00:00:00Z")
                f.bridge.authorityChanged()
            }
            runCurrent()
            assertTrue(generation !in f.host.disconnectedGenerations)
            val watermark = f.bridge.eventWatermark
            for (name in listOf("CallRejected", "CallEnded", "CallDeliveryChanged")) {
                f.host.eventSink.onSignalREvent(name, when (name) {
                    "CallRejected" -> """{"callId":"$IncomingId"}"""
                    "CallEnded" -> """{"callId":"$IncomingId","reason":"expired"}"""
                    else -> """{"callId":"$IncomingId","revision":999,"state":"expired","terminal":true,"terminalReason":"expired"}"""
                }, generation)
            }
            assertEquals(watermark, f.bridge.eventWatermark)
            f.authorityGate!!.complete(Unit); advanceTimeBy(7_001); runCurrent()
            assertEquals(CallTerminationReason.Remote, f.calling.state.value.terminationReason)
            assertTrue(f.host.endGenerations.isEmpty())
            assertEquals(0, f.bridge.terminalReceiptCount)
        }
    }

    @Test
    fun foreground_account_teardown_releases_adopted_owner_before_availability_or_chat_changes() = runTest {
        for (deletion in listOf(false, true)) {
            val f = activeBackgroundFixture(true)
            val original = f.host.lastConnectionGeneration
            // Keep Online and any later account/chat teardown deliberately paused.
            f.authorityGate = CompletableDeferred()
            f.bridge.beforeAccountTeardown(); runCurrent()
            assertEquals(listOf("retained-true"), f.host.audioEnds, "deletion=$deletion")
            assertEquals(1, f.host.mediaCloseGenerations.size)
            assertEquals(CallState.Ended, f.calling.state.value.state)
            assertTrue(f.host.endGenerations.isEmpty()) // no post-fence old-account wire
            f.online = f.online!!.copy()
            f.host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertEquals(CallState.Ended, f.calling.state.value.state)
            assertFailsWith<IllegalStateException> { f.bridge.connect() }
            f.authorityGate!!.complete(Unit)
            val gateway = f.identityGateway()
            gateway.logout()
            assertIs<FederatedSignInResult.Authenticated>(gateway.authenticate(FederatedCredential(FederatedIdentityProvider.Google, FederatedCredentialType.IdToken, "synthetic")))
            runCurrent(); connectSuccessor(f) // same visible scene, no manual onForeground
        }
    }

    @Test
    fun idle_and_pre_peer_incoming_teardown_reopen_only_on_new_authenticated_online_session() = runTest {
        for (deletion in listOf(false, true)) for (prePeer in listOf(false, true)) {
            val host = FakeCallingHost().apply { mediaCreationSucceeds = true; useIncomingJoinResponse() }
            var online: MobileSession? = session()
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host, { online }, liveSession = { online })
            val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
            val calling = CallSessionController(backgroundScope, bridge, voice, bridge, ownerFactory = { CallOwner("pre-peer") })
            NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
            val connect = async { bridge.connect() }; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await(); runCurrent()
            var accept: kotlinx.coroutines.Deferred<StartCallResult>? = null
            if (prePeer) {
                host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
                runCurrent(); host.deferredMethod = "GetCallIceConfiguration"
                accept = async { calling.acceptIncoming() }; runCurrent()
                assertTrue(host.methodCompletion != null)
            }
            bridge.beforeAccountTeardown(); runCurrent()
            assertEquals(if (prePeer) listOf("pre-peer") else emptyList(), host.audioEnds, "deletion=$deletion")
            assertTrue(host.mediaCloseGenerations.isEmpty())
            assertFailsWith<IllegalStateException> { bridge.connect() }
            // Finish the already-issued ICE lookup; its revoked result cannot publish a peer.
            host.methodCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
                """{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}"""))
            runCurrent(); accept?.await(); advanceTimeBy(7_001); runCurrent()
            val gateway = bridge.identityGateway(object : FederatedIdentityGateway {
                override suspend fun restore() = online
                override suspend fun logout() { online = null; bridge.authorityChanged() }
                override suspend fun authenticate(credential: FederatedCredential): FederatedSignInResult {
                    online = session(); bridge.authorityChanged()
                    return FederatedSignInResult.Authenticated(online!!)
                }
            })
            gateway.logout()
            gateway.authenticate(FederatedCredential(FederatedIdentityProvider.Google, FederatedCredentialType.IdToken, "synthetic")); runCurrent()
            val next = async { bridge.connect() }; runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
            assertTrue(bridge.sceneForegroundAllowed())
            assertEquals(if (prePeer) 1 else 0, host.audioEnds.size)
        }
    }

    @Test
    fun many_retired_calls_and_accounts_keep_bounded_records_and_late_callbacks_cannot_close_successor() = runTest {
        val f = activeBackgroundFixture(false)
        // Reuse one bridge across generations/accounts, rather than creating new
        // fixtures that would hide process-lifetime retention.
        f.lifecycle.onBackground(); runCurrent()
        f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
        runCurrent(); f.lifecycle.onForeground(); runCurrent(); connectSuccessor(f)
        val gateway = f.identityGateway()
        var earliestPeer: com.botglobal.mobile.platform.voice.VoiceMediaPeer? = null
        var earliestCallback: ((NqrbIosNativeOperationResult) -> Unit)? = null
        repeat(80) { index ->
            val owner = CallOwner("bounded-$index")
            f.bridge.start(owner, CallId(NextIncomingId), CallParticipant("other", "Other"), com.botglobal.mobile.platform.calling.CallDirection.Outgoing)
            val peer = f.bridge.create(VoiceIceConfiguration(emptyList(), ""), index + 100L, NoopPeerListener)
            f.host.deferMediaClose = true
            val closing = async { peer.close() }; runCurrent()
            val old = checkNotNull(f.host.mediaCloseCompletion)
            if (index == 0) { earliestPeer = peer; earliestCallback = old }
            old(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); closing.await()
            f.host.deferMediaClose = false
            assertEquals(CallCleanupResult.Succeeded, f.bridge.end(owner, CallTerminationReason.Local, CallCleanupResult.Succeeded))
            if (index % 4 == 0) {
                f.bridge.beforeAccountTeardown(); runCurrent()
                gateway.logout(); gateway.authenticate(FederatedCredential(FederatedIdentityProvider.Google, FederatedCredentialType.IdToken, "synthetic")); runCurrent()
                connectSuccessor(f)
            }
            val issued = f.host.mediaCloseGenerations.size
            old(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            peer.close() // evicted stale generation remains retired
            assertEquals(issued, f.host.mediaCloseGenerations.size)
            assertTrue(f.bridge.cleanupBookkeepingSize <= 18, "iteration $index: ${f.bridge.cleanupBookkeepingSize}")
            assertEquals(0, f.bridge.terminalReceiptCount)
        }
        f.bridge.start(CallOwner("bounded-successor"), CallId(NextIncomingId), CallParticipant("other", "Other"),
            com.botglobal.mobile.platform.calling.CallDirection.Outgoing)
        val successor = f.bridge.create(VoiceIceConfiguration(emptyList(), ""), 999, NoopPeerListener)
        val mediaIssues = f.host.mediaCloseGenerations.size
        val audioIssues = f.host.audioEnds.size
        earliestCallback!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        earliestPeer!!.close()
        f.bridge.end(CallOwner("bounded-0"), CallTerminationReason.Local, CallCleanupResult.Succeeded)
        assertEquals(mediaIssues, f.host.mediaCloseGenerations.size)
        assertEquals(audioIssues, f.host.audioEnds.size)
        successor.close()
        assertEquals(999L, f.host.mediaCloseGenerations.last())
    }

    @Test
    fun delayed_active_acknowledgment_and_route_completion_are_safe_across_home_and_return() = runTest {
        val mark = CompletableDeferred<Unit>()
        val f = activeBackgroundFixture(true, markGate = mark)
        f.lifecycle.onBackground(); runCurrent(); mark.complete(Unit); runCurrent()
        assertEquals(CallState.Ended, f.calling.state.value.state)
        assertTrue(f.host.backgroundProofs.isEmpty())
        val g = activeBackgroundFixture(false)
        assertEquals(CallAudioRoute.Earpiece, g.bridge.requestRoute(CallOwner("retained-false"), CallAudioRoute.Earpiece))
        g.host.deferRoute = true
        val route = async { g.bridge.requestRoute(CallOwner("retained-false"), CallAudioRoute.Speaker) }
        runCurrent(); g.lifecycle.onBackground(); runCurrent(); g.lifecycle.onForeground(); runCurrent()
        g.host.routeCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        assertEquals(CallAudioRoute.Earpiece, route.await())
        g.lifecycle.onBackground(); runCurrent()
        assertEquals(CallAudioRoute.Earpiece, g.bridge.requestRoute(CallOwner("retained-false"), CallAudioRoute.Speaker))
    }

    @Test
    fun foreground_during_failed_or_timed_out_proof_never_promotes_cleanup_reservation() = runTest {
        for (timeout in listOf(false, true)) {
            val f = activeBackgroundFixture(true)
            f.host.deferBackgroundProof = true
            f.lifecycle.onBackground(); runCurrent(); f.lifecycle.onForeground()
            if (timeout) advanceTimeBy(501)
            else f.host.backgroundProofCallback!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            runCurrent()
            assertEquals(CallState.Ended, f.calling.state.value.state)
            assertEquals(1, f.host.audioEnds.size)
            assertEquals(1, f.host.mediaCloseGenerations.size)
            assertEquals(1, f.host.disconnectedGenerations.size)
        }
    }

    @Test
    fun changing_nullable_malformed_and_expired_live_authority_cannot_publish_native_proof() = runTest {
        for (mode in listOf("null", "malformed", "expired", "changed")) {
            val f = activeBackgroundFixture(true)
            f.host.deferBackgroundProof = true
            f.lifecycle.onBackground(); runCurrent()
            f.online = when (mode) {
                "null" -> null
                "malformed" -> f.online!!.copy(accessExpiresAtUtc = "invalid")
                "expired" -> f.online!!.copy(accessExpiresAtUtc = "2000-01-01T00:00:00Z")
                else -> session("changed")
            }
            f.host.backgroundProofCallback!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            runCurrent()
            assertEquals(CallState.Ended, f.calling.state.value.state, mode)
            assertEquals(1, f.host.audioEnds.size, mode)
        }
    }

    @Test
    fun pre_edge_suspended_terminal_consumer_preserves_remote_and_expired_semantics() = runTest {
        for (incoming in listOf(false, true)) for (delivery in listOf(false, true)) {
            val f = activeBackgroundFixture(incoming)
            f.authorityGate = CompletableDeferred()
            f.host.eventSink.onSignalREvent(if (delivery) "CallDeliveryChanged" else "CallEnded",
                if (delivery) """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}"""
                else """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
            runCurrent(); assertEquals(CallState.Active, f.calling.state.value.state)
            f.lifecycle.onBackground(); runCurrent()
            f.authorityGate!!.complete(Unit); runCurrent()
            assertEquals(if (delivery) CallState.Expired else CallState.Ended, f.calling.state.value.state)
            assertEquals(if (delivery) CallTerminationReason.Expired else CallTerminationReason.Remote,
                f.calling.state.value.terminationReason)
            assertTrue(f.host.endGenerations.isEmpty())
            assertEquals(1, f.host.audioEnds.size)
        }
    }

    @Test
    fun stale_and_equal_terminal_delivery_do_not_disable_retained_media() = runTest {
        val f = activeBackgroundFixture(true)
        f.host.eventSink.onSignalREvent("CallDeliveryChanged",
            """{"callId":"$IncomingId","revision":100,"state":"answered","terminal":false}""", f.host.lastConnectionGeneration)
        runCurrent(); f.lifecycle.onBackground(); runCurrent()
        for (revision in listOf(99, 100)) {
            f.host.eventSink.onSignalREvent("CallDeliveryChanged",
                """{"callId":"$IncomingId","revision":$revision,"state":"expired","terminal":true,"terminalReason":"expired"}""", f.host.lastConnectionGeneration)
            runCurrent()
            f.bridge.iceCandidate(IncomingId, f.voice.snapshot.value.generation, "synthetic", null, 0)
            assertEquals(CallState.Active, f.calling.state.value.state)
        }
        assertTrue(f.host.audioEnds.isEmpty() && f.host.endGenerations.isEmpty())
    }

    @Test
    fun terminal_delivery_joins_individually_pending_media_and_audio_cleanup_without_duplicate_issue() = runTest {
        for (audio in listOf(false, true)) for (outcome in listOf("success", "unknown", "timeout")) {
            val f = activeBackgroundFixture(true)
            f.host.deferMediaClose = !audio; f.host.deferAudioEnd = audio
            f.lifecycle.onBackground(); runCurrent()
            f.host.eventSink.onSignalREvent("CallDeliveryChanged",
                """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}""", f.host.lastConnectionGeneration)
            runCurrent()
            assertEquals(CallState.Expired, f.calling.state.value.state)
            if (outcome == "timeout") { advanceTimeBy(30_001); runCurrent() }
            assertEquals(1, if (audio) f.host.audioEnds.size else f.host.mediaCloseGenerations.size)
            val callback = if (audio) f.host.audioEndCompletion!! else f.host.mediaCloseCompletion!!
            f.host.deferAudioEnd = false; f.host.deferMediaClose = false
            callback(NqrbIosNativeOperationResult(if (outcome == "unknown") NqrbIosNativeOperationStatus.Failed else NqrbIosNativeOperationStatus.Success))
            advanceTimeBy(40_001); runCurrent()
            assertEquals(if (outcome == "unknown") 2 else 1,
                if (audio) f.host.audioEnds.size else f.host.mediaCloseGenerations.size)
            assertTrue(f.host.endGenerations.isEmpty())
            assertTrue(f.host.disconnectedGenerations.isNotEmpty())
            assertEquals(CallState.Expired, f.calling.state.value.state)
        }
    }

    @Test
    fun failed_retention_after_foreground_rotation_retires_current_socket_and_original_audio() = runTest {
        for (inFlight in listOf(false, true)) {
        val f = activeBackgroundFixture(true)
        val original = f.host.lastConnectionGeneration
        f.online = f.online!!.copy(accessToken = "rotated")
        val connect = async { runCatching { f.bridge.connect() } }; runCurrent()
        if (!inFlight) { f.host.completeConnect(NqrbIosNativeOperationStatus.Success); assertTrue(connect.await().isSuccess) }
        val replacement = f.host.lastConnectionGeneration
        assertTrue(replacement != original)
        f.lifecycle.onBackground(); runCurrent()
        if (inFlight) {
            f.host.completeConnect(NqrbIosNativeOperationStatus.Success)
            assertTrue(connect.await().isFailure); runCurrent()
        }
        assertTrue(replacement in f.host.disconnectedGenerations)
        assertEquals(listOf("retained-true"), f.host.audioEnds)
        assertTrue(f.host.endGenerations.none { it == replacement })
        f.lifecycle.onForeground(); runCurrent()
        val next = async { f.bridge.connect() }; runCurrent()
        f.host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        assertTrue(f.host.lastConnectionGeneration > replacement)
        }
    }

    @Test
    fun persistent_native_cleanup_unknown_has_bounded_retries_and_blocks_fresh_audio() = runTest {
        val f = activeBackgroundFixture(true)
        f.host.audioEndStatus = NqrbIosNativeOperationStatus.Failed
        f.lifecycle.onBackground(); runCurrent()
        f.host.eventSink.onSignalREvent("CallDeliveryChanged",
            """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}""", f.host.lastConnectionGeneration)
        advanceTimeBy(40_000); runCurrent()
        assertEquals(3, f.host.audioEnds.size)
        assertTrue(f.host.endGenerations.isEmpty())
        f.lifecycle.onForeground(); runCurrent()
        val connect = async { f.bridge.connect() }; runCurrent()
        f.host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        assertFailsWith<IllegalStateException> {
            f.bridge.start(CallOwner("successor"), CallId(NextIncomingId), CallParticipant("other", "Other"),
                com.botglobal.mobile.platform.calling.CallDirection.Outgoing)
        }
        assertEquals(3, f.host.audioEnds.size)
    }

    @Test
    fun terminal_projection_survives_consumer_beyond_cleanup_deadline_without_reopening_admission() = runTest {
        val f = activeBackgroundFixture(true)
        f.authorityGate = CompletableDeferred()
        f.host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
        runCurrent(); f.lifecycle.onBackground(); runCurrent()
        advanceTimeBy(7_001); runCurrent()
        assertEquals(1, f.host.audioEnds.size)
        assertEquals(1, f.host.mediaCloseGenerations.size)
        assertEquals(1, f.host.disconnectedGenerations.size)
        f.lifecycle.onForeground(); runCurrent()
        assertFailsWith<IllegalStateException> { f.bridge.connect() }
        f.authorityGate!!.complete(Unit); advanceTimeBy(7_001); runCurrent()
        assertEquals(CallState.Ended, f.calling.state.value.state)
        assertEquals(CallTerminationReason.Remote, f.calling.state.value.terminationReason)
        assertTrue(f.host.endGenerations.isEmpty())
        assertEquals(1, f.host.mediaCloseGenerations.size)
        assertEquals(1, f.host.audioEnds.size)
        assertEquals(1, f.host.disconnectedGenerations.size)
    }

    @Test
    fun home_during_join_after_peer_creation_compensates_original_start_and_allows_clean_successor() = runTest {
        val host = FakeCallingHost().apply {
            mediaCreationSucceeds = true
            startPayload = """{"callId":"$IncomingId","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
            useIncomingJoinResponse(); deferredMethod = "JoinCall"
        }
        val online = session()
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host, { online }, liveSession = { online })
        val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
        var serial = 0
        val calling = CallSessionController(backgroundScope, bridge, voice, bridge, ownerFactory = { CallOwner("join-${++serial}") })
        val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
        val connection = async { bridge.connect() }; runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success); connection.await()
        val starting = async { calling.start(outgoing()) }; runCurrent()
        val oldJoin = checkNotNull(host.methodCompletion)
        val origin = host.lastConnectionGeneration
        lifecycle.onBackground(); runCurrent()
        // Native retirement is independent of the shared media mutex held by Join.
        assertEquals(listOf("join-1"), host.audioEnds)
        assertEquals(1, host.mediaCloseGenerations.size)
        oldJoin(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
            host.joinResponse!!("""{"generation":1}""", origin)))
        runCurrent(); starting.await(); advanceTimeBy(7_001); runCurrent()
        assertEquals(listOf(origin), host.endGenerations)
        assertTrue(origin in host.disconnectedGenerations)
        host.deferredMethod = null
        host.startPayload = host.startPayload.replace(IncomingId, NextIncomingId)
        host.useIncomingJoinResponse(NextIncomingId)
        lifecycle.onForeground(); runCurrent()
        val next = async { bridge.connect() }; runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        calling.dismissTerminal()
        assertIs<StartCallResult.Started>(calling.start(outgoing()))
        runCurrent(); host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
        assertEquals(CallId(NextIncomingId), calling.state.value.callId)
        assertEquals(CallState.Active, calling.state.value.state)
        oldJoin(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, "{}")); runCurrent()
        assertEquals(CallState.Active, calling.state.value.state)
        assertEquals(listOf(origin), host.endGenerations)
    }

    @Test
    fun active_caller_and_callee_keep_exact_resources_across_repeated_scene_edges_and_deny_new_work() = runTest {
        for (incoming in listOf(false, true)) {
            val f = activeBackgroundFixture(incoming)
            val original = f.calling.state.value
            val generation = f.voice.snapshot.value.generation
            repeat(3) {
                f.lifecycle.onBackground(); runCurrent()
                assertEquals(CallState.Active, f.calling.state.value.state)
                assertEquals(original.activeSinceEpochMillis, f.calling.state.value.activeSinceEpochMillis)
                assertEquals(1, f.host.connectCount)
                assertTrue(f.host.audioEnds.isEmpty() && f.host.disconnectedGenerations.isEmpty() && f.host.mediaCloseGenerations.isEmpty())
                assertTrue(f.host.endGenerations.isEmpty())
                assertFailsWith<IllegalStateException> { f.bridge.connect() }
                assertFailsWith<IncomingActionNotDispatched> { f.bridge.answer(CallId(IncomingId)) }
                assertFailsWith<IllegalStateException> { f.bridge.join(IncomingId, generation) }
                assertFailsWith<IllegalStateException> { f.bridge.startOutgoing(outgoing()) }
                assertFailsWith<IllegalStateException> { f.bridge.create(VoiceIceConfiguration(emptyList(), ""), generation + 1, NoopPeerListener) }
                val before = f.host.invokedGenerations.size
                f.host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, NextIncomingId), f.host.lastConnectionGeneration)
                f.host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), f.host.lastConnectionGeneration)
                runCurrent(); assertEquals(before, f.host.invokedGenerations.size)
                f.bridge.iceCandidate(IncomingId, generation, "synthetic", null, 0)
                assertFailsWith<IllegalStateException> { f.bridge.iceCandidate(NextIncomingId, generation, "synthetic", null, 0) }
                assertFailsWith<IllegalStateException> { f.bridge.iceCandidate(IncomingId, generation + 1, "synthetic", null, 0) }
                f.lifecycle.onForeground(); runCurrent()
                f.bridge.connect()
                assertEquals(original.callId, f.calling.state.value.callId)
                assertEquals(CallState.Active, f.calling.state.value.state)
                assertEquals(generation, f.voice.snapshot.value.generation)
                assertEquals(1, f.host.connectCount)
                assertEquals(1, f.host.invokedGenerations.count { it.first == "JoinCall" })
            }
            assertEquals(3, f.host.backgroundProofs.size)
        }
    }

    @Test
    fun retained_remote_terminal_and_delivery_expiry_apply_shared_semantics_without_end_echo() = runTest {
        for (incoming in listOf(false, true)) for (delivery in listOf(false, true)) {
            val f = activeBackgroundFixture(incoming)
            f.lifecycle.onBackground(); runCurrent()
            val payload = if (delivery)
                """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}"""
                else """{"callId":"$IncomingId","reason":"remote"}"""
            f.host.eventSink.onSignalREvent(if (delivery) "CallDeliveryChanged" else "CallEnded", payload, f.host.lastConnectionGeneration)
            runCurrent()
            assertEquals(if (delivery) CallState.Expired else CallState.Ended, f.calling.state.value.state)
            assertTrue(f.host.endGenerations.isEmpty())
            assertEquals(1, f.host.audioEnds.size)
            assertEquals(1, f.host.mediaCloseGenerations.size)
            assertEquals(listOf(f.host.lastConnectionGeneration), f.host.disconnectedGenerations)
            assertEquals(1, f.host.connectCount)
            f.lifecycle.onForeground(); runCurrent()
            val nextConnection = async { f.bridge.connect() }
            runCurrent(); f.host.completeConnect(NqrbIosNativeOperationStatus.Success); nextConnection.await()
            f.host.startPayload = f.host.startPayload.replace(IncomingId, NextIncomingId)
            f.host.useIncomingJoinResponse(NextIncomingId)
            f.calling.dismissTerminal()
            assertIs<StartCallResult.Started>(f.calling.start(outgoing()))
            runCurrent(); f.host.eventSink.onPeerState("connected", f.voice.snapshot.value.generation); runCurrent()
            assertEquals(CallId(NextIncomingId), f.calling.state.value.callId)
            assertEquals(CallState.Active, f.calling.state.value.state)
            assertEquals(2, f.host.connectCount)
        }
    }

    @Test
    fun retained_loss_expiry_and_identical_relogin_release_original_resources_in_both_directions() = runTest {
        for (incoming in listOf(false, true)) for (failure in listOf("closed", "interrupted", "peer", "audio", "logout", "rotation", "expiry", "identical-relogin")) {
            val f = activeBackgroundFixture(incoming, 120_000)
            f.lifecycle.onBackground(); runCurrent()
            val original = f.host.lastConnectionGeneration
            when (failure) {
                "closed" -> f.host.eventSink.onSignalRClosed(original)
                "interrupted" -> f.host.eventSink.onSignalRInterrupted(original)
                "peer" -> f.host.eventSink.onPeerState("disconnected", f.voice.snapshot.value.generation)
                "audio" -> f.host.eventSink.onAudioAction("retained-$incoming", "end", null)
                "logout" -> { f.online = null; f.bridge.authorityChanged() }
                "rotation" -> { f.online = session("rotated"); f.bridge.authorityChanged() }
                "identical-relogin" -> { f.bridge.beforeAccountTeardown(); f.online = f.online?.copy() }
                "expiry" -> advanceTimeBy(60_001)
            }
            runCurrent()
            assertEquals(CallState.Ended, f.calling.state.value.state, "$incoming/$failure")
            assertEquals(listOf("retained-$incoming"), f.host.audioEnds, "$incoming/$failure")
            assertEquals(1, f.host.mediaCloseGenerations.size, "$incoming/$failure")
            assertEquals(listOf(original), f.host.disconnectedGenerations, "$incoming/$failure")
            assertEquals(1, f.host.connectCount, "$incoming/$failure")
            f.host.eventSink.onSignalRRecovered(original)
            f.host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertEquals(1, f.host.connectCount)
        }
    }

    @Test
    fun unknown_or_stale_native_proof_drains_and_old_scene_proof_cannot_publish() = runTest {
        for (failure in listOf("proof", "epoch", "credential", "media")) {
            val f = activeBackgroundFixture(true)
            f.host.deferBackgroundProof = true
            f.lifecycle.onBackground(); runCurrent()
            when (failure) {
                "proof" -> Unit
                "epoch" -> f.bridge.beforeAccountTeardown()
                "credential" -> f.online = session("changed")
                "media" -> f.host.eventSink.onPeerState("disconnected", f.voice.snapshot.value.generation)
            }
            f.host.backgroundProofCallback!!(NqrbIosNativeOperationResult(if (failure == "proof")
                NqrbIosNativeOperationStatus.Failed else NqrbIosNativeOperationStatus.Success))
            runCurrent()
            assertTrue(f.host.audioEnds.isNotEmpty(), failure)
            assertEquals(1, f.host.connectCount, failure)
        }
        val f = activeBackgroundFixture(false)
        f.host.deferBackgroundProof = true
        f.lifecycle.onBackground(); runCurrent()
        val stale = f.host.backgroundProofCallback!!
        f.lifecycle.onForeground(); f.lifecycle.onBackground()
        stale(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        assertEquals(2, f.host.backgroundProofs.size)
        f.host.backgroundProofCallback!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        assertEquals(CallState.Active, f.calling.state.value.state)
        assertTrue(f.host.audioEnds.isEmpty() && f.host.endGenerations.isEmpty())
    }

    @Test
    fun delayed_validated_offer_cannot_reappear_after_retained_call_returns_to_foreground() = runTest {
        val f = activeBackgroundFixture(false)
        f.host.deferredMethod = "GetIncomingCall"
        val resolving = backgroundScope.async {
            f.bridge.scopedEvents.first { it.event is CallSignalingEvent.IncomingOffered }.let { it.authority.resolve(it.event) }
        }
        runCurrent()
        f.host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, NextIncomingId), f.host.lastConnectionGeneration)
        runCurrent()
        val pending = checkNotNull(f.host.methodCompletion)
        val receipts = f.host.operationOrder.count { it == "ConfirmIncomingReceipt" || it == "RejectIncomingCall" }
        f.lifecycle.onBackground(); runCurrent()
        f.lifecycle.onForeground(); runCurrent()
        pending(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
            f.host.incomingPayload("""{"callId":"$NextIncomingId"}""", f.host.lastConnectionGeneration)))
        runCurrent()
        assertEquals(null, resolving.await())
        assertEquals(CallId(IncomingId), f.calling.state.value.callId)
        assertEquals(CallState.Active, f.calling.state.value.state)
        assertEquals(receipts, f.host.operationOrder.count { it == "ConfirmIncomingReceipt" || it == "RejectIncomingCall" })
        assertTrue(f.host.audioEnds.isEmpty())
    }

    @Test
    fun remote_end_during_native_proof_and_scene_reordering_keeps_remote_semantics() = runTest {
        for (incoming in listOf(false, true)) for (delivery in listOf(false, true)) {
            val f = activeBackgroundFixture(incoming)
            f.host.deferBackgroundProof = true
            f.lifecycle.onBackground(); runCurrent()
            val proof = checkNotNull(f.host.backgroundProofCallback)
            f.host.eventSink.onSignalREvent(if (delivery) "CallDeliveryChanged" else "CallEnded",
                if (delivery) """{"callId":"$IncomingId","revision":100,"state":"expired","terminal":true,"terminalReason":"expired"}"""
                else """{"callId":"$IncomingId","reason":"remote"}""", f.host.lastConnectionGeneration)
            f.lifecycle.onForeground(); f.lifecycle.onBackground()
            proof(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
            assertEquals(if (delivery) CallState.Expired else CallState.Ended, f.calling.state.value.state)
            assertEquals(if (delivery) CallTerminationReason.Expired else CallTerminationReason.Remote, f.calling.state.value.terminationReason)
            assertTrue(f.host.endGenerations.isEmpty())
            assertEquals(1, f.host.audioEnds.size)
            assertEquals(1, f.host.mediaCloseGenerations.size)
            assertEquals(1, f.host.disconnectedGenerations.size)
        }
    }

    @Test
    fun non_active_shared_phases_and_unacknowledged_start_use_full_shutdown() = runTest {
        for (phase in listOf("idle", "preparing", "ringing", "answering", "connecting", "reconnecting")) {
            val host = FakeCallingHost().apply {
                mediaCreationSucceeds = true
                startPayload = """{"callId":"$IncomingId","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
                useIncomingJoinResponse()
            }
            val online = session()
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid/hubs/calling", host,
                sessionProvider = { online }, liveSession = { online })
            val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
            val calling = CallSessionController(backgroundScope, bridge, voice, bridge)
            val connected = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await(); runCurrent()
            var pending: kotlinx.coroutines.Deferred<*>? = null
            when (phase) {
                "preparing" -> { host.deferStartOutgoing = true; pending = backgroundScope.async { calling.start(outgoing()) }; runCurrent() }
                "ringing", "answering" -> {
                    host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration); runCurrent()
                    if (phase == "answering") {
                        host.deferredMethod = "AnswerIncomingCall"
                        pending = backgroundScope.async { calling.acceptIncoming() }; runCurrent()
                    }
                }
                "connecting", "reconnecting" -> {
                    calling.start(outgoing()); runCurrent()
                    if (phase == "reconnecting") {
                        host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
                        host.eventSink.onSignalRInterrupted(host.lastConnectionGeneration); runCurrent()
                    }
                }
            }
            assertTrue(calling.state.value.state != CallState.Active, phase)
            val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling, calling.state)
            lifecycle.onBackground(); runCurrent()
            if (phase == "preparing") host.completePendingStart()
            if (phase == "answering") host.methodCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            advanceTimeBy(7_001); runCurrent()
            assertTrue(host.backgroundProofs.isEmpty(), phase)
            assertTrue(host.disconnectedGenerations.isNotEmpty(), phase)
            assertEquals(1, host.connectCount, phase)
            pending?.cancelAndJoin()
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    @Test
    fun generation_issuance_winning_gate_is_included_in_concurrent_lifecycle_invalidation() = runTest {
        val host = FakeCallingHost()
        val enteredIssueGate = CompletableDeferred<Unit>()
        val enteredBackground = CompletableDeferred<Unit>()
        val nativeConnectEntered = CompletableDeferred<Unit>()
        val releaseIssue = AtomicInt(0)
        val interceptOnce = AtomicInt(0)
        host.beforeAdmissionInvalidation = {
            if (interceptOnce.compareAndSet(0, 1)) {
                // Production ensureConnected is inside its admission gate,
                // immediately before incrementing/publishing the generation.
                enteredIssueGate.complete(Unit)
                while (releaseIssue.load() == 0) { /* controlled synchronous seam */ }
            }
        }
        host.onConnect = { nativeConnectEntered.complete(Unit) }
        val bridge = bridge(host, backgroundScope)
        val connecting = async(Dispatchers.Default) { runCatching { bridge.connect() } }
        enteredIssueGate.await()
        val background = async(Dispatchers.Default) {
            enteredBackground.complete(Unit)
            bridge.beginBackgroundCleanup()
        }
        try { enteredBackground.await() } finally { releaseIssue.store(1) }
        background.await(); nativeConnectEntered.await()
        assertEquals(1L, host.admissionInvalidations.last())
        assertEquals(1L, host.lastConnectionGeneration)
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        assertTrue(connecting.await().isFailure)
        assertTrue(host.starts.isEmpty())
        assertTrue(host.operationOrder.none { it == "StartOutgoingCall" || it == "EndCall" })
    }

    @Test
    fun caller_cancellation_before_pending_publication_never_starts_and_next_generation_is_fresh() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, backgroundScope)
        val start = async { bridge.startOutgoing(outgoing()) }
        runCurrent()
        val old = host.lastConnectionGeneration
        start.cancelAndJoin()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        assertTrue(host.starts.isEmpty())
        assertTrue(host.operationOrder.none { it == "StartOutgoingCall" || it == "EndCall" })
        val next = async { bridge.startOutgoing(outgoing()) }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        assertTrue(host.lastConnectionGeneration > old)
        assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
    }

    @Test
    fun lifecycle_before_generation_issuance_prevents_unfenced_generation_and_pending_publication() = runTest {
        val host = FakeCallingHost()
        lateinit var bridge: NqrbIosCallingBridge
        var backgroundOnResolve = true
        bridge = bridge(host, backgroundScope) {
            if (backgroundOnResolve) { backgroundOnResolve = false; bridge.beginBackgroundCleanup() }
            session()
        }
        assertFailsWith<IllegalStateException> { bridge.startOutgoing(outgoing()) }
        assertEquals(0, host.connectCount)
        assertEquals(listOf(0L), host.admissionInvalidations)
        assertTrue(host.starts.isEmpty())
        bridge.finishBackgroundCleanup()
        val next = async { bridge.startOutgoing(outgoing()) }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success)
        assertEquals("call-1", next.await().callId.value)
        assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
        assertTrue(host.lastConnectionGeneration > 0)
    }

    @Test
    fun background_before_pending_publication_fences_existing_binding_and_reopens_only_newer_generation() = runTest {
        val host = FakeCallingHost()
        lateinit var bridge: NqrbIosCallingBridge
        var backgroundOnResolve = false
        bridge = bridge(host, backgroundScope) {
            if (backgroundOnResolve) { backgroundOnResolve = false; bridge.beginBackgroundCleanup() }
            session()
        }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val old = host.lastConnectionGeneration
        backgroundOnResolve = true
        assertFailsWith<IllegalStateException> { bridge.startOutgoing(outgoing()) }
        assertTrue(host.starts.isEmpty())
        assertTrue(host.operationOrder.none { it == "StartOutgoingCall" || it == "EndCall" })
        assertEquals(old, host.admissionInvalidations.last())
        bridge.finishBackgroundCleanup()
        val next = async { bridge.startOutgoing(outgoing()) }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success)
        next.await()
        assertTrue(host.lastConnectionGeneration > old)
        assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
    }

    @Test
    fun background_between_pending_publication_and_native_registration_blocks_delayed_begin() = runTest {
        val host = FakeCallingHost().apply { deferStartRegistration = true }
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val old = host.lastConnectionGeneration
        val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
        runCurrent()
        assertTrue(host.starts.isEmpty()) // pending is published, native has not registered
        bridge.beginBackgroundCleanup()
        host.queuedStartRegistration!!(); host.queuedStartRegistration = null
        runCurrent()
        assertTrue(start.await().isFailure)
        assertEquals(1, host.startCompletionCount)
        assertTrue(host.operationOrder.none { it == "StartOutgoingCall" || it == "EndCall" })
        bridge.finishBackgroundCleanup()
        host.deferStartRegistration = false
        val next = async { bridge.startOutgoing(outgoing()) }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        advanceTimeBy(45_001); runCurrent()
        assertTrue(host.lastConnectionGeneration > old)
        assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun background_after_registration_before_sdk_dispatch_is_unsent_and_next_foreground_starts_once() = runTest {
        val host = FakeCallingHost().apply { deferStartDispatch = true }
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val old = host.lastConnectionGeneration
        val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
        runCurrent(); assertEquals(1, host.starts.size)
        bridge.beginBackgroundCleanup()
        host.queuedStartDispatch!!(); host.queuedStartDispatch = null
        runCurrent(); assertTrue(start.await().isFailure)
        assertEquals(1, host.startCompletionCount)
        assertTrue(host.operationOrder.none { it == "StartOutgoingCall" || it == "EndCall" })
        bridge.finishBackgroundCleanup(); host.deferStartDispatch = false
        val next = async { bridge.startOutgoing(outgoing()) }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        advanceTimeBy(45_001); runCurrent()
        assertTrue(host.lastConnectionGeneration > old)
        assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun disconnect_fences_latest_issued_generation_while_connection_mutex_is_suspended() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, backgroundScope)
        val connecting = async { runCatching { bridge.connect() } }
        runCurrent()
        val issued = host.lastConnectionGeneration
        val disconnect = async { bridge.disconnect() }
        runCurrent()
        assertEquals(issued, host.admissionInvalidations.last())
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        runCurrent(); assertTrue(connecting.await().isFailure); disconnect.await()
        assertTrue(host.operationOrder.none { it == "StartOutgoingCall" || it == "EndCall" })
    }

    @Test
    fun failed_start_recovers_signaling_for_incoming_without_navigation_or_start_retry() = runTest {
        for (failure in listOf("timeout", "backend_decline", "native_deadline")) {
            val host = FakeCallingHost().apply { deferStartOutgoing = true }
            val bridge = bridge(host, backgroundScope)
            val connected = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
            val original = host.lastConnectionGeneration
            val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
            runCurrent()
            if (failure == "timeout") advanceTimeBy(7_001) else host.failPendingStart()
            runCurrent(); assertTrue(start.await().isFailure)
            advanceTimeBy(1_001); runCurrent()
            assertEquals(2, host.connectCount)
            host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            assertTrue(host.lastConnectionGeneration > original)
            val incoming = async { bridge.events.first { it is CallSignalingEvent.IncomingOffered } }
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent()
            assertIs<CallSignalingEvent.IncomingOffered>(incoming.await())
            assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
            bridge.disconnect()
        }
    }

    @Test
    fun circuit_refusal_keeps_usable_binding_and_incoming_without_reconnect() = runTest {
        val host = FakeCallingHost().apply { refuseStartOnUsableOrigin = true }
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        assertFailsWith<IllegalStateException> { bridge.startOutgoing(outgoing()) }
        advanceTimeBy(45_001); runCurrent()
        assertEquals(1, host.connectCount)
        val incoming = async { bridge.events.first { it is CallSignalingEvent.IncomingOffered } }
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent(); assertIs<CallSignalingEvent.IncomingOffered>(incoming.await())
        assertTrue(host.disconnectedGenerations.isEmpty())
    }

    @Test
    fun failed_start_recovery_is_suppressed_by_shutdown_authority_change_or_replacement() = runTest {
        for (transition in listOf("background", "logout", "new_principal", "new_token", "supersession")) {
            val host = FakeCallingHost().apply { deferStartOutgoing = true }
            var current = session()
            val bridge = bridge(host, backgroundScope) { current }
            val connected = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
            val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
            runCurrent(); host.failPendingStart(); runCurrent(); assertTrue(start.await().isFailure)
            when (transition) {
                "background" -> bridge.beginBackgroundCleanup()
                "logout" -> bridge.disconnect()
                "new_principal" -> current = session(membershipId = "replacement")
                "new_token" -> current = session(accessToken = "rotated")
                "supersession" -> {
                    val replacement = async { bridge.connect() }
                    runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
                }
            }
            advanceTimeBy(45_001); runCurrent()
            assertEquals(if (transition == "supersession") 2 else 1, host.connectCount, transition)
            assertEquals(1, host.operationOrder.count { it == "StartOutgoingCall" })
        }
    }

    @Test
    fun token_rotation_during_ice_authority_refresh_aborts_without_resolving_a_new_hub() = runTest {
        val host = FakeCallingHost()
        var current = session()
        var gate: CompletableDeferred<MobileSession?>? = null
        val bridge = bridge(host, backgroundScope) { gate?.await() ?: current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        val refresh = CompletableDeferred<MobileSession?>(); gate = refresh
        val ice = async { runCatching { bridge.iceConfiguration("call-1") } }
        runCurrent(); current = session(accessToken = "rotated"); refresh.complete(current); runCurrent()
        assertTrue(ice.await().isFailure)
        assertTrue(host.invokedGenerations.none { it.first == "GetCallIceConfiguration" })
        assertEquals(listOf(original), host.endGenerations)
        assertFailsWith<IllegalStateException> { bridge.join("call-1", 1) }
        advanceTimeBy(45_001); runCurrent()
        assertEquals(1, host.connectCount)
        assertTrue(host.confirmedJoins.isEmpty())
    }

    @Test
    fun token_rotation_between_ice_and_join_never_joins_on_replacement_credentials() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        bridge.iceConfiguration("call-1")
        current = session(accessToken = "rotated")
        assertFailsWith<IllegalStateException> { bridge.join("call-1", 1) }
        assertTrue(host.invokedGenerations.none { it.first == "JoinCall" })
        assertEquals(listOf(original), host.endGenerations)
        assertEquals(1, host.connectCount)
    }

    @Test
    fun replacement_hub_connected_before_join_cannot_adopt_old_claim() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        bridge.iceConfiguration("call-1")
        current = session(accessToken = "rotated")
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        val newer = host.lastConnectionGeneration
        assertFailsWith<IllegalStateException> { bridge.join("call-1", 1) }
        advanceTimeBy(45_001); runCurrent()
        assertTrue(host.invokedGenerations.none { it.first == "JoinCall" })
        assertEquals(listOf(original), host.endGenerations)
        assertTrue(newer !in host.disconnectedGenerations)
        assertTrue(host.confirmedJoins.isEmpty())
    }

    @Test
    fun join_success_before_cancelled_resume_keeps_old_obligation_and_compensates_once() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "JoinCall" }
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        val join = async { bridge.join("call-1", 1) }
        runCurrent()
        host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, host.joinPayload))
        join.cancel(); runCurrent(); join.join()
        assertTrue(join.isCancelled)
        assertTrue(host.confirmedJoins.isEmpty())
        assertEquals(listOf(original), host.endGenerations)
        assertFailsWith<IllegalStateException> { bridge.join("call-1", 1) }
    }

    @Test
    fun token_rotation_after_sdk_join_success_cannot_adopt_or_end_newer_call() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "JoinCall" }
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        val join = async { runCatching { bridge.join("call-1", 1) } }
        runCurrent()
        host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, host.joinPayload))
        current = session(accessToken = "rotated")
        runCurrent(); assertTrue(join.await().isFailure)
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        val newer = host.lastConnectionGeneration
        host.startPayload = """{"callId":"call-2","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
        bridge.startOutgoing(outgoing())
        advanceTimeBy(45_001); runCurrent()
        assertTrue(host.confirmedJoins.isEmpty())
        assertEquals(listOf(original), host.endGenerations)
        assertTrue(host.endGenerations.none { it == newer })
        assertEquals(listOf(original), host.invokedGenerations.filter { it.first == "JoinCall" }.map { it.second })
    }

    @Test
    fun late_join_after_kotlin_timeout_cannot_release_native_origin() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "JoinCall" }
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        val join = async { runCatching { bridge.join("call-1", 1) } }
        runCurrent(); advanceTimeBy(7_001); runCurrent(); assertTrue(join.await().isFailure)
        host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, host.joinPayload))
        runCurrent()
        assertTrue(host.confirmedJoins.isEmpty())
        assertEquals(listOf(original), host.endGenerations)
    }

    @Test
    fun successful_join_confirms_exact_origin_only_after_safe_kotlin_adoption() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        bridge.iceConfiguration("call-1")
        bridge.join("call-1", 1)
        advanceTimeBy(45_001); runCurrent()
        assertEquals(listOf(host.lastConnectionGeneration), host.confirmedJoins)
        assertTrue(host.endGenerations.isEmpty())
        assertTrue(host.abandonedStarts.isEmpty())
    }

    @Test
    fun refused_join_confirmation_retains_origin_for_exact_compensation() = runTest {
        val host = FakeCallingHost().apply { permitJoinConfirmation = false }
        val bridge = bridge(host, backgroundScope)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        bridge.startOutgoing(outgoing())
        assertFailsWith<IllegalStateException> { bridge.join("call-1", 1) }
        assertEquals(listOf(host.lastConnectionGeneration), host.endGenerations)
        assertTrue(host.confirmedJoins.isEmpty())
    }

    @Test
    fun outgoing_timeout_abandons_native_ownership_and_next_start_uses_fresh_generation() = runTest {
        val host = FakeCallingHost().apply { deferStartOutgoing = true }
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val original = host.lastConnectionGeneration
        val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
        runCurrent(); advanceTimeBy(7_001); runCurrent()
        assertTrue(start.await().isFailure)
        assertEquals(1, host.abandonedStarts.size)
        host.completePendingStart(); runCurrent()
        assertEquals(listOf(original), host.nativeCleanupGenerations)
        assertEquals(0, host.claimedStarts.size)
        val next = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        assertTrue(host.lastConnectionGeneration > original)
    }

    @Test
    fun native_deadline_first_cannot_offer_late_result_to_kotlin() = runTest {
        val host = FakeCallingHost().apply { deferStartOutgoing = true }
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
        runCurrent(); host.failPendingStart(); runCurrent()
        assertTrue(start.await().isFailure)
        host.completePendingStart(); runCurrent()
        assertEquals(0, host.claimedStarts.size)
        assertEquals(1, host.nativeCleanupGenerations.size)
    }

    @Test
    fun callback_accepted_immediately_before_prompt_cancellation_is_abandoned_without_claim() = runTest {
        val host = FakeCallingHost().apply { deferStartOutgoing = true }
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val start = async { bridge.startOutgoing(outgoing()) }
        runCurrent(); host.completePendingStart(); start.cancel(); runCurrent()
        assertTrue(start.isCancelled)
        assertEquals(0, host.claimedStarts.size)
        assertEquals(1, host.nativeCleanupGenerations.size)
    }

    @Test
    fun claim_is_after_timeout_wrapper_and_success_keeps_origin_for_compensation_after_account_switch() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, this) { current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val started = bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        assertEquals(1, host.claimedStarts.size)
        // ICE acquisition is not adoption; failed setup still needs old-origin End.
        runCatching { bridge.iceConfiguration(started.callId.value) }
        current = session(membershipId = "replacement", accessToken = "replacement")
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        bridge.end(started.callId, com.botglobal.mobile.platform.calling.CallTerminationReason.Cancelled)
        bridge.end(started.callId, com.botglobal.mobile.platform.calling.CallTerminationReason.Cancelled)
        assertEquals(original, host.endGenerations.last())
        assertEquals(1, host.endGenerations.size)
        assertTrue(host.lastConnectionGeneration > original)
        assertEquals(2, host.connectCount)
    }

    @Test
    fun authority_resolution_after_offer_is_within_start_deadline_and_never_claims_on_timeout() = runTest {
        val host = FakeCallingHost().apply { deferStartOutgoing = true }
        var deferAuthority = false
        val authority = CompletableDeferred<MobileSession?>()
        val bridge = bridge(host, this) { if (deferAuthority) authority.await() else session() }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
        runCurrent(); deferAuthority = true; host.completePendingStart(); runCurrent()
        advanceTimeBy(7_001); runCurrent()
        assertTrue(start.await().isFailure)
        assertEquals(0, host.claimedStarts.size)
        assertEquals(1, host.nativeCleanupGenerations.size)
    }

    @Test
    fun disconnect_and_account_supersession_abandon_old_start_without_adopting_late_id() = runTest {
        for (disconnect in listOf(true, false)) {
            val host = FakeCallingHost().apply { deferStartOutgoing = true }
            var current = session()
            val bridge = bridge(host, this) { current }
            val connected = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
            val original = host.lastConnectionGeneration
            val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
            runCurrent()
            if (disconnect) bridge.disconnect()
            current = session(membershipId = "replacement", accessToken = "replacement")
            val replacement = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
            host.completePendingStart(); runCurrent()
            assertTrue(start.await().isFailure)
            assertEquals(0, host.claimedStarts.size)
            assertEquals(listOf(original), host.nativeCleanupGenerations)
            assertTrue(host.lastConnectionGeneration > original)
        }
    }

    @Test
    fun invalid_start_payload_is_not_claimed() = runTest {
        val host = FakeCallingHost().apply { startPayload = """{"callId":"call-1","calleeMembershipId":"wrong","calleeDisplayName":"Bero"}""" }
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        assertFailsWith<IllegalStateException> { bridge.startOutgoing(outgoing()) }
        assertEquals(0, host.claimedStarts.size)
        assertEquals(1, host.nativeCleanupGenerations.size)
    }

    private fun outgoing() = OutgoingCallRequest("nqrb", CallParticipant("bero", "Bero"))

    @Test
    fun ending_claimed_unjoined_start_retires_its_generation_before_next_work() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val started = bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        bridge.end(started.callId, com.botglobal.mobile.platform.calling.CallTerminationReason.Cancelled)
        val replacement = async { bridge.connect() }
        runCurrent()
        assertEquals(2, host.connectCount)
        host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        assertTrue(host.lastConnectionGeneration > original)
    }

    @Test
    fun shutdown_wait_expiry_keeps_claimed_origin_for_later_shared_controller_compensation() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, this) { current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val started = bridge.startOutgoing(outgoing())
        val original = host.lastConnectionGeneration
        val shutdown = async { bridge.disconnect() }
        runCurrent(); advanceTimeBy(7_001); runCurrent(); shutdown.await()
        current = session(membershipId = "replacement", accessToken = "replacement")
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        bridge.end(started.callId, com.botglobal.mobile.platform.calling.CallTerminationReason.Cancelled)
        assertEquals(listOf(original), host.endGenerations)
        assertEquals(2, host.connectCount)
    }

    @Test
    fun failed_start_does_not_wait_for_superseding_connect_to_release_the_connection_lock() = runTest {
        val host = FakeCallingHost().apply { deferStartOutgoing = true }
        var current = session()
        val bridge = bridge(host, this) { current }
        val connected = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connected.await()
        val start = async { runCatching { bridge.startOutgoing(outgoing()) } }
        runCurrent()
        current = session(membershipId = "replacement", accessToken = "replacement")
        val replacement = async { bridge.connect() }
        runCurrent()
        assertTrue(!replacement.isCompleted)
        assertTrue(start.isCompleted)
        assertTrue(start.await().isFailure)
        host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        host.completePendingStart(); runCurrent()
        assertEquals(0, host.claimedStarts.size)
        assertEquals(1, host.nativeCleanupGenerations.size)
    }
    @Test
    fun account_switch_between_retry_preflight_and_connect_cannot_start_a_socket() = runTest {
        val host = FakeCallingHost()
        var reads = 0
        val bridge = bridge(host, backgroundScope) {
            reads++
            if (reads >= 3) session(membershipId = "other") else session()
        }
        val first = async { runCatching { bridge.connect() } }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Failed); runCurrent()
        assertTrue(first.await().isFailure)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, host.connectCount)
    }

    @Test
    fun initial_failed_connect_has_owned_bounded_recovery_without_replaying_a_call() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val first = async { runCatching { bridge.connect() } }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Failed)
        runCurrent()
        assertTrue(first.await().isFailure)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(2, host.connectCount)
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        runCurrent()
        assertTrue("StartCall" !in host.operationOrder)
        bridge.disconnect()
        current = session(membershipId = "other")
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, host.connectCount)
    }

    @Test
    fun initial_failure_recovery_cannot_connect_a_switched_account() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val first = async { runCatching { bridge.connect() } }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Failed); runCurrent()
        assertTrue(first.await().isFailure)
        current = session(membershipId = "other")
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1, host.connectCount)
    }

    @Test
    fun duplicate_and_late_native_callbacks_complete_connect_only_once() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent()

        val callback = host.latestConnectCallback
        callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))

        connected.await()
        assertEquals(1, host.connectCount)
    }

    @Test
    fun cancelled_connect_ignores_late_callback_and_next_generation_can_connect() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val cancelled = async { bridge.connect() }
        runCurrent()

        val lateCallback = host.latestConnectCallback
        cancelled.cancelAndJoin()
        lateCallback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        assertTrue(cancelled.isCancelled)
        assertTrue(host.disconnectedGenerations.contains(host.connectAttempts.first().generation))

        val replacement = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        replacement.await()
        assertEquals(2, host.connectCount)
    }

    @Test
    fun timed_out_connect_invalidates_generation_and_late_success_cannot_replace_newer_connection() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val timedOut = async { runCatching { bridge.connect() } }
        runCurrent()
        val lateCallback = host.latestConnectCallback
        val staleGeneration = host.connectAttempts.single().generation

        advanceTimeBy(7_001)
        runCurrent()
        assertTrue(timedOut.await().isFailure)
        assertTrue(host.disconnectedGenerations.contains(staleGeneration))

        lateCallback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        val replacement = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        replacement.await()
        assertTrue(host.lastConnectionGeneration > staleGeneration)
    }

    @Test
    fun expired_access_session_is_refreshed_before_native_connect() = runTest {
        val host = FakeCallingHost()
        var refreshRequests = 0
        var current = session(accessToken = "expired-token", accessExpiresAtUtc = "2000-01-01T00:00:00Z")
        val bridge = bridge(host, this) { forceRefresh ->
            if (forceRefresh) {
                refreshRequests++
                current = session(accessToken = "renewed-token")
            }
            current
        }

        val connected = async { bridge.connect() }
        runCurrent()
        assertEquals(listOf("renewed-token"), host.connectAttempts.map { it.accessToken })
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        connected.await()
        assertEquals(1, refreshRequests)
    }

    @Test
    fun stale_or_cross_application_incoming_events_are_ignored() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        connected.await()

        val incoming = async { bridge.events.first() }
        host.eventSink.onSignalREvent(
            "CallOffered",
            offeredPayload("enpo", "other"),
            host.lastConnectionGeneration,
        )
        host.eventSink.onSignalREvent(
            "CallOffered",
            offeredPayload("nqrb", "self"),
            host.lastConnectionGeneration,
        )
        host.eventSink.onSignalREvent(
            "CallOffered",
            offeredPayload("nqrb", "other"),
            host.lastConnectionGeneration - 1,
        )
        runCurrent()
        assertTrue(!incoming.isCompleted)

        host.eventSink.onSignalREvent(
            "CallOffered",
            offeredPayload("nqrb", "other"),
            host.lastConnectionGeneration,
        )
        advanceUntilIdle()
        val event = incoming.await() as CallSignalingEvent.IncomingOffered
        assertEquals(IncomingId, event.callId.value)
        assertEquals(IncomingCaller, event.caller.membershipId)
    }

    @Test
    fun background_uses_real_shared_controller_to_send_end_call_before_disconnect() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        connected.await()
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        assertIs<StartCallResult.Started>(
            calling.start(OutgoingCallRequest("nqrb", CallParticipant("bero", "Bero"))),
        )
        var foregroundCalls = 0
        var backgroundCalls = 0
        val lifecycle = NqrbIosLifecycleController(
            scope = this,
            bridge = bridge,
            onForegroundAction = { foregroundCalls++ },
            onBackgroundAction = { backgroundCalls++ },
            disconnectCalling = calling::disconnectSignaling,
        )

        lifecycle.onBackground()
        advanceUntilIdle()
        assertEquals(1, backgroundCalls)
        assertTrue(host.operationOrder.indexOf("EndCall") in 0 until host.operationOrder.indexOf("disconnect"))
        assertFailsWith<IllegalStateException> { bridge.connect() }

        lifecycle.onForeground()
        val reconnected = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        reconnected.await()
        assertEquals(1, foregroundCalls)
    }

    @Test
    fun rapid_foreground_waits_for_background_cleanup_before_reconnecting() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val cleanupGate = CompletableDeferred<Unit>()
        var foregroundCalls = 0
        val lifecycle = NqrbIosLifecycleController(
            scope = this,
            bridge = bridge,
            onForegroundAction = { foregroundCalls++ },
            onBackgroundAction = {},
            disconnectCalling = { cleanupGate.await() },
        )

        lifecycle.onBackground()
        lifecycle.onForeground()
        runCurrent()
        assertEquals(0, foregroundCalls)
        assertFailsWith<IllegalStateException> { bridge.connect() }

        cleanupGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, foregroundCalls)
        val reconnected = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        reconnected.await()
    }

    @Test
    fun disconnect_cancels_retry_epoch_and_stale_recovery_cannot_mutate_replacement() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, this) { current }
        val events = mutableListOf<CallSignalingEvent>()
        backgroundScope.launch { bridge.events.collect { events += it } }
        val connected = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        connected.await()
        val originalGeneration = host.lastConnectionGeneration

        host.eventSink.onSignalRClosed(originalGeneration)
        runCurrent()
        assertEquals(2, host.connectCount)
        host.completeConnect(NqrbIosNativeOperationStatus.Failed)
        runCurrent()

        current = session(accessToken = "replacement-token", membershipId = "replacement")
        bridge.disconnect()
        advanceTimeBy(4_001)
        runCurrent()
        assertEquals(2, host.connectCount)

        val replacement = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        replacement.await()
        host.eventSink.onSignalRRecovered(originalGeneration)
        runCurrent()

        assertEquals("replacement-token", host.connectAttempts.last().accessToken)
        assertEquals(0, events.count { it == CallSignalingEvent.Recovered })
    }

    @Test
    fun suspended_session_resolution_is_fenced_by_disconnect_and_background() = runTest {
        val disconnectedHost = FakeCallingHost()
        val disconnectedSession = CompletableDeferred<MobileSession?>()
        val disconnectedBridge = bridge(disconnectedHost, this) { disconnectedSession.await() }
        val disconnectedConnect = async { runCatching { disconnectedBridge.connect() } }
        runCurrent()
        disconnectedBridge.disconnect()
        disconnectedSession.complete(session())
        runCurrent()
        assertTrue(disconnectedConnect.await().isFailure)
        assertEquals(0, disconnectedHost.connectCount)

        val backgroundHost = FakeCallingHost()
        val backgroundSession = CompletableDeferred<MobileSession?>()
        val backgroundBridge = bridge(backgroundHost, this) { backgroundSession.await() }
        val backgroundConnect = async { runCatching { backgroundBridge.connect() } }
        runCurrent()
        backgroundBridge.beginBackgroundCleanup()
        backgroundSession.complete(session())
        runCurrent()
        assertTrue(backgroundConnect.await().isFailure)
        assertEquals(0, backgroundHost.connectCount)
        backgroundBridge.finishBackgroundCleanup(allowForeground = false)
    }

    @Test
    fun pending_outgoing_start_is_compensated_before_background_disconnect_without_adoption() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, this)
        val connected = async { bridge.connect() }
        runCurrent()
        host.completeConnect(NqrbIosNativeOperationStatus.Success)
        connected.await()
        host.deferStartOutgoing = true
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        val start = async {
            calling.start(OutgoingCallRequest("nqrb", CallParticipant("bero", "Bero")))
        }
        runCurrent()
        val lifecycle = NqrbIosLifecycleController(
            scope = this,
            bridge = bridge,
            onForegroundAction = {},
            onBackgroundAction = {},
            disconnectCalling = calling::disconnectSignaling,
        )

        lifecycle.onBackground()
        runCurrent()
        host.completePendingStart()
        advanceUntilIdle()

        assertIs<StartCallResult.Failed>(start.await())
        assertEquals(0, host.claimedStarts.size)
        assertEquals(1, host.nativeCleanupGenerations.size)
        assertTrue(calling.state.value.callId?.value != "call-1")
        assertTrue(calling.state.value.state != CallState.Active)
    }

    @Test
    fun repeated_media_close_is_successful_and_old_owner_cannot_clear_newer_peer() = runTest {
        val host = FakeCallingHost().apply { mediaCreationSucceeds = true }
        val bridge = bridge(host, this)
        val first = bridge.create(VoiceIceConfiguration(emptyList(), ""), 1, NoopPeerListener)
        val second = bridge.create(VoiceIceConfiguration(emptyList(), ""), 2, NoopPeerListener)

        first.close()
        first.close()
        second.setMuted(true)
        second.close()
        second.close()

        // Repeated successful close joins the same completed operation; the
        // exact-once invariant is stronger than replaying an idempotent SDK call.
        assertEquals(listOf(1L, 2L), host.mediaCloseGenerations)
        assertEquals(listOf(2L), host.mutedGenerations)
    }

    @Test
    fun raw_queued_offer_cannot_cross_clear_account_switch_or_identical_relogin() = runTest {
        for (identical in listOf(false, true)) {
            val host = FakeCallingHost()
            var current: MobileSession? = session()
            val bridge = bridge(host, backgroundScope) { current }
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val blocked = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val subscription = backgroundScope.launch {
                bridge.scopedEvents.collect { entered.complete(Unit); blocked.await() }
            }
            runCurrent()
            host.eventSink.onSignalREvent("CallDeliveryChanged", """{"callId":"$IncomingId","revision":1}""", host.lastConnectionGeneration)
            runCurrent(); entered.await()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent() // The drainer is now suspended emitting behind the blocked collector.
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            calling.clearForAccountChange()
            current = null
            bridge.disconnect()
            current = if (identical) session() else session(membershipId = "next-account")
            val nextConnect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); nextConnect.await()
            blocked.complete(Unit); subscription.cancelAndJoin(); runCurrent()
            assertEquals(CallState.Idle, calling.state.value.state)
            assertEquals(0, host.operationOrder.count { it == "EndCall" || it == "ConfirmIncomingReceipt" })
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, NextIncomingId), host.lastConnectionGeneration)
            runCurrent()
            assertEquals(NextIncomingId, calling.state.value.callId?.value)
            assertEquals(CallState.Ringing, calling.state.value.state)
            calling.clearForAccountChange()
            bridge.disconnect()
        }
    }

    @Test
    fun deferred_lookup_switch_never_publishes_or_queries_new_account() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "GetIncomingCall" }
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        runCurrent()
        val original = host.lastConnectionGeneration
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent()
        val callback = checkNotNull(host.methodCompletion)
        calling.clearForAccountChange(); bridge.disconnect()
        current = session(membershipId = "other-account")
        val next = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
        callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
            host.incomingPayload("""{"callId":"$IncomingId"}""", original)))
        runCurrent()
        assertEquals(CallState.Idle, calling.state.value.state)
        assertEquals(listOf(original), host.invokedGenerations.filter { it.first == "GetIncomingCall" }.map { it.second })
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun same_principal_roll_before_or_during_presentation_has_one_replacement_payload_and_receipt() = runTest {
        for (duringPresentation in listOf(false, true)) {
            val host = FakeCallingHost()
            var current = session()
            val bridge = bridge(host, backgroundScope) { current }
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val old = host.lastConnectionGeneration
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val presentations = mutableListOf<String>()
            val platform = object : CallPlatformLifecycle by bridge {
                override val confirmsIncomingPresentation = true
                override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) {
                    presentations += participant.displayName
                    if (duringPresentation && presentations.size == 1) { entered.complete(Unit); release.await() }
                    bridge.presentIncoming(owner, callId, participant)
                }
            }
            host.incomingPayload = { argument, generation ->
                """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","callerDisplayName":"generation-$generation","expiresAtUtc":"2099-01-01T00:00:00Z"}"""
            }
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), platform)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), old)
            if (duringPresentation) { runCurrent(); entered.await() }
            current = session(accessToken = "renewed-token")
            val renewed = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); renewed.await()
            release.complete(Unit); runCurrent()
            assertEquals(CallState.Ringing, calling.state.value.state)
            assertEquals("generation-${host.lastConnectionGeneration}", calling.state.value.participant?.displayName)
            assertEquals(if (duringPresentation) listOf(old, old + 1) else listOf(old + 1),
                host.invokedGenerations.filter { it.first == "GetIncomingCall" }.map { it.second })
            assertEquals(1, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
            assertTrue(host.endGenerations.isEmpty())
            calling.clearForAccountChange(); bridge.disconnect()
        }
    }

    @Test
    fun terminal_before_or_during_lookup_and_late_callbacks_cannot_resurrect() = runTest {
        for (duringLookup in listOf(false, true)) {
            val host = FakeCallingHost().apply { if (duringLookup) deferredMethod = "GetIncomingCall" }
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            if (duringLookup) runCurrent()
            host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"cancelled"}""", host.lastConnectionGeneration)
            if (duringLookup) host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success,
                host.incomingPayload("""{"callId":"$IncomingId"}""", host.lastConnectionGeneration)))
            host.deferredMethod = null
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent()
            assertTrue(calling.state.value.state != CallState.Ringing)
            assertEquals(0, host.operationOrder.count { it == "ConfirmIncomingReceipt" || it == "EndCall" })
        }
    }

    @Test
    fun exact_server_expiry_clears_ringing_locally_without_sdk_end() = runTest {
        val host = FakeCallingHost()
        val epoch = 1_000_000L
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host, { session() },
            { epoch + testScheduler.currentTime })
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        host.incomingPayload = { _, _ ->
            """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"${Instant.fromEpochMilliseconds(epoch + 1000)}"}"""
        }
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge,
            nowEpochMillis = { epoch + testScheduler.currentTime })
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
        advanceTimeBy(999); runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
        advanceTimeBy(1); runCurrent(); assertEquals(CallState.Expired, calling.state.value.state)
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun second_roll_or_terminal_during_private_replacement_stays_quiet() = runTest {
        for (terminal in listOf(false, true)) {
            val host = FakeCallingHost()
            var current = session()
            val bridge = bridge(host, backgroundScope) { current }
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val releases = List(2) { CompletableDeferred<Unit>() }
            var presentations = 0
            val platform = object : CallPlatformLifecycle by bridge {
                override val confirmsIncomingPresentation = true
                override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) {
                    val index = presentations++
                    releases[index].await()
                }
            }
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), platform)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent(); assertEquals(1, presentations)
            current = session(accessToken = "renewal-one")
            val renewal = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); renewal.await()
            releases[0].complete(Unit); runCurrent(); assertEquals(2, presentations)
            if (terminal) host.eventSink.onSignalREvent("CallEnded", """{"callId":"$IncomingId","reason":"cancelled"}""", host.lastConnectionGeneration)
            else {
                current = session(accessToken = "renewal-two")
                val second = async { bridge.connect() }
                runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); second.await()
            }
            releases[1].complete(Unit); runCurrent()
            assertTrue(calling.state.value.state != CallState.Ringing)
            assertEquals(2, host.operationOrder.count { it == "GetIncomingCall" })
            assertEquals(0, host.operationOrder.count { it == "ConfirmIncomingReceipt" || it == "EndCall" })
            assertEquals(2, presentations)
        }
    }

    @Test
    fun malformed_expiry_wrong_id_wrong_application_and_self_caller_are_never_admitted() = runTest {
        val valid = """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"2099-01-01T00:00:00Z"}"""
        for (payload in listOf(valid.replace("2099-01-01T00:00:00Z", ""),
                valid.replace("2099", "2000"), valid.replace(IncomingId, NextIncomingId),
                valid.replace("nqrb", "enpo"), valid.replace(IncomingCaller, "self"))) {
            val host = FakeCallingHost().apply { incomingPayload = { _, _ -> payload } }
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent()
            assertEquals(CallState.Idle, calling.state.value.state)
            assertEquals(0, host.operationOrder.count { it == "EndCall" || it == "ConfirmIncomingReceipt" })
        }
    }

    @Test
    fun bounded_lookup_timeout_keeps_real_controller_collector_alive_for_next_offer() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "GetIncomingCall" }
        val bridge = bridge(host, backgroundScope)
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent(); advanceTimeBy(7_001); runCurrent()
        assertEquals(CallState.Idle, calling.state.value.state)
        host.deferredMethod = null
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, NextIncomingId), host.lastConnectionGeneration)
        runCurrent()
        assertEquals(NextIncomingId, calling.state.value.callId?.value)
        assertEquals(CallState.Ringing, calling.state.value.state)
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun adopted_offer_survives_credential_roll_but_not_account_reset() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
        current = session(accessToken = "renewed")
        val renewal = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); renewal.await()
        calling.rejectIncoming()
        assertEquals(1, host.operationOrder.count { it == "RejectIncomingCall" })
        assertEquals(host.lastConnectionGeneration, host.invokedGenerations.last { it.first == "RejectIncomingCall" }.second)
        calling.clearForAccountChange(); bridge.disconnect()
        val before = host.invokedGenerations.size
        assertFailsWith<IllegalStateException> { bridge.answer(CallId(IncomingId)) }
        assertEquals(before, host.invokedGenerations.size)
    }

    @Test
    fun bounded_offer_pressure_keeps_active_terminal_and_recovery_pair_ordered() = runTest {
        val host = FakeCallingHost()
        val bridge = bridge(host, backgroundScope)
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val voice = TestVoiceRoom()
        val calling = CallSessionController(backgroundScope, bridge, voice, bridge)
        assertIs<StartCallResult.Started>(calling.start(outgoing()))
        runCurrent()
        val proof = checkNotNull(bridge.mediaGenerationAuthority(CallId("call-1")))
        repeat(500) { index ->
            val id = "11111111-1111-4111-8111-${(index + 1).toString().padStart(12, '0')}"
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, id), host.lastConnectionGeneration)
        }
        host.eventSink.onSignalRInterrupted(host.lastConnectionGeneration)
        assertTrue(!proof.stillCurrent())
        host.eventSink.onSignalRRecovered(host.lastConnectionGeneration)
        assertTrue(bridge.pendingCandidateCount <= 32)
        assertTrue(bridge.offerOverflowCount > 0)
        runCurrent()
        assertEquals(listOf("interrupted", "recovered"), voice.transitions)
        assertEquals(1, voice.joins)
        assertTrue(host.endGenerations.isEmpty()) // No overflow Busy/receipt traffic.
        host.eventSink.onSignalREvent("CallEnded", """{"callId":"call-1","reason":"cancelled"}""", host.lastConnectionGeneration)
        runCurrent(); assertEquals(CallState.Cancelled, calling.state.value.state)
    }

    @Test
    fun incoming_background_real_controller_drains_one_original_terminal_before_disconnect_and_never_replays() = runTest {
        for (outcome in listOf("success", "failed", "timeout")) {
            val host = FakeCallingHost()
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val original = host.lastConnectionGeneration
            val voice = TestVoiceRoom()
            val calling = CallSessionController(backgroundScope, bridge, voice, bridge)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
            assertIs<StartCallResult.Started>(calling.acceptIncoming())
            runCurrent(); assertEquals(CallState.Active, calling.state.value.state)
            host.deferredMethod = "EndCall"
            val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling)
            lifecycle.onBackground(); runCurrent()
            assertEquals(listOf(original), host.endGenerations)
            assertTrue(original !in host.disconnectedGenerations)
            // The local teardown proof cannot authorize any user action, even
            // while its original-hub terminal callback is suspended.
            assertFailsWith<IncomingActionNotDispatched> { bridge.answer(CallId(IncomingId)) }
            assertFailsWith<IncomingActionNotDispatched> { bridge.reject(CallId(IncomingId)) }
            assertFailsWith<IncomingActionNotDispatched> { bridge.confirmIncomingReceipt(CallId(IncomingId)) }
            assertEquals(StartCallResult.Failed("call_offer_unavailable"), calling.acceptIncoming())
            val terminalCallback = checkNotNull(host.methodCompletion)
            if (outcome == "timeout") { advanceTimeBy(7_001); runCurrent() }
            else {
                terminalCallback(NqrbIosNativeOperationResult(if (outcome == "success")
                    NqrbIosNativeOperationStatus.Success else NqrbIosNativeOperationStatus.Failed))
                runCurrent()
            }
            assertTrue(host.operationOrder.indexOf("EndCall") in 0 until host.operationOrder.indexOf("disconnect"))
            assertEquals(listOf(original), host.disconnectedGenerations)
            assertEquals(CallState.Ended, calling.state.value.state)
            assertEquals(VoiceRoomState.Idle, voice.snapshot.value.state)
            assertFailsWith<IncomingActionNotDispatched> { bridge.answer(CallId(IncomingId)) }
            assertFailsWith<IncomingActionNotDispatched> { bridge.reject(CallId(IncomingId)) }
            assertFailsWith<IncomingActionNotDispatched> { bridge.confirmIncomingReceipt(CallId(IncomingId)) }
            lifecycle.onBackground(); runCurrent()
            lifecycle.onForeground(); runCurrent()
            val next = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); next.await()
            host.deferredMethod = null
            val lookups = host.operationOrder.count { it == "GetIncomingCall" }
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            bridge.end(CallId(IncomingId), CallTerminationReason.Local)
            terminalCallback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            lifecycle.onBackground(); runCurrent()
            assertEquals(listOf(original), host.endGenerations)
            assertEquals(lookups, host.operationOrder.count { it == "GetIncomingCall" })
            assertEquals(1, host.operationOrder.count { it == "AnswerIncomingCall" })
            assertEquals(0, host.operationOrder.count { it == "RejectIncomingCall" || it == "ConfirmIncomingReceipt" })
        }
    }

    @Test
    fun queued_logout_cleanup_retains_original_incoming_lease_after_principal_revocation() = runTest {
        val host = FakeCallingHost()
        var current: MobileSession? = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val original = host.lastConnectionGeneration
        val leaveGate = CompletableDeferred<Unit>()
        val voice = object : VoiceRoomController by TestVoiceRoom() {
            override suspend fun leave() { leaveGate.await() }
        }
        val calling = CallSessionController(backgroundScope, bridge, voice, bridge)
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
        current = null
        val logout = async { calling.clearForAccountChange() }
        runCurrent()
        assertFailsWith<IncomingActionNotDispatched> { bridge.answer(CallId(IncomingId)) }
        assertFailsWith<IncomingActionNotDispatched> { bridge.reject(CallId(IncomingId)) }
        assertFailsWith<IncomingActionNotDispatched> { bridge.confirmIncomingReceipt(CallId(IncomingId)) }
        leaveGate.complete(Unit); runCurrent(); logout.await()
        bridge.disconnect()
        assertEquals(listOf(original), host.endGenerations)
        assertEquals(1, host.connectCount)
        assertTrue(host.operationOrder.indexOf("EndCall") in 0 until host.operationOrder.indexOf("disconnect"))
        assertEquals(CallState.Idle, calling.state.value.state)
    }

    @Test
    fun incoming_cleanup_without_original_socket_is_unsent_and_cannot_hop_to_replacement() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val original = host.lastConnectionGeneration
        val voice = TestVoiceRoom()
        val calling = CallSessionController(backgroundScope, bridge, voice, bridge)
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
        current = session(accessToken = "replacement-token")
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        // This is actual structured background teardown, not a foreground tap.
        val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling)
        lifecycle.onBackground(); runCurrent()
        assertTrue(host.endGenerations.isEmpty())
        assertEquals(CallState.Ended, calling.state.value.state)
        assertEquals(VoiceRoomState.Idle, voice.snapshot.value.state)
        assertEquals(1, host.audioEnds.size)
        lifecycle.onForeground(); runCurrent()
        bridge.end(CallId(IncomingId), CallTerminationReason.Local)
        assertEquals(2, host.connectCount)
        assertTrue(original in host.disconnectedGenerations)
    }

    @Test
    fun recovered_incoming_normal_hangup_uses_verified_rejoined_B_once_with_real_shared_controllers() = runTest {
        val host = FakeCallingHost().apply { mediaCreationSucceeds = true; useIncomingJoinResponse() }
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val original = host.lastConnectionGeneration
        val voice = ManagedVoiceRoomController(backgroundScope, bridge, bridge, logTopologyIdentifiers = false)
        val owner = CallOwner("recovered-incoming")
        val calling = CallSessionController(backgroundScope, bridge, voice, bridge, ownerFactory = { owner })
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
        runCurrent(); host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
        assertEquals(CallState.Active, calling.state.value.state)
        current = session(accessToken = "continuously-renewed")
        host.eventSink.onSignalRClosed(original); runCurrent()
        val recovered = host.lastConnectionGeneration
        assertTrue(recovered > original)
        assertEquals(CallState.Reconnecting, calling.state.value.state)
        host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
        host.eventSink.onPeerState("connected", voice.snapshot.value.generation); runCurrent()
        assertEquals(CallState.Active, calling.state.value.state)
        assertEquals(listOf(original, recovered), host.invokedGenerations.filter { it.first == "JoinCall" }.map { it.second })
        assertEquals(1, host.operationOrder.count { it == "GetIncomingCall" })
        calling.end(owner); runCurrent()
        assertEquals(listOf(recovered), host.endGenerations)
        assertEquals(CallState.Ended, calling.state.value.state)
        assertEquals(VoiceRoomState.Idle, voice.snapshot.value.state)
        assertEquals(1, host.audioEnds.size)
        calling.end(owner); bridge.end(CallId(IncomingId), CallTerminationReason.Local)
        host.eventSink.onSignalRRecovered(recovered); runCurrent()
        bridge.disconnect()
        assertEquals(listOf(recovered), host.endGenerations)
        assertEquals(1, host.audioEnds.size)
    }

    @Test
    fun foreground_and_real_background_arbitrate_one_terminal_even_with_suspended_sdk_outcome() = runTest {
        for (foregroundFirst in listOf(true, false)) {
            val host = FakeCallingHost()
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val original = host.lastConnectionGeneration
            val owner = CallOwner("racing-incoming")
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, ownerFactory = { owner })
            runCurrent(); host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
            host.deferredMethod = "EndCall"
            val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling)
            val foreground = if (foregroundFirst) async { calling.end(owner) }.also { runCurrent() } else null
            lifecycle.onBackground(); runCurrent()
            val late = if (!foregroundFirst) async { calling.end(owner) }.also { runCurrent() } else null
            assertEquals(listOf(original), host.endGenerations)
            assertTrue(original !in host.disconnectedGenerations)
            host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
            runCurrent(); foreground?.await(); late?.await()
            assertEquals(listOf(original), host.endGenerations)
            assertEquals(CallState.Ended, calling.state.value.state)
            assertEquals(1, host.audioEnds.size)
            assertTrue(host.operationOrder.indexOf("EndCall") < host.operationOrder.indexOf("disconnect"))
        }
    }

    @Test
    fun revoked_or_temporarily_denied_ordinary_end_cannot_consume_original_cleanup_lease() = runTest {
        for (revocation in listOf("temporary", "logout", "switch", "identical-relogin")) {
            val host = FakeCallingHost()
            var current: MobileSession? = session()
            var deny = false
            val bridge = bridge(host, backgroundScope) { if (deny) error("Synthetic session read failure") else current }
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val original = host.lastConnectionGeneration
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent(); host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
            when (revocation) {
                "temporary" -> deny = true
                "switch" -> current = session(membershipId = "new-user")
                else -> current = null
            }
            assertFailsWith<IncomingActionNotDispatched> { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }
            deny = false
            if (revocation == "identical-relogin") {
                current = session()
                assertFailsWith<IncomingActionNotDispatched> { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }
            }
            assertTrue(host.endGenerations.isEmpty())
            // Only the real lifecycle/disconnect context may now claim A.
            val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling)
            lifecycle.onBackground(); runCurrent()
            assertEquals(listOf(original), host.endGenerations)
            assertTrue(host.operationOrder.indexOf("EndCall") < host.operationOrder.indexOf("disconnect"))
            bridge.end(CallId(IncomingId), CallTerminationReason.Local)
            assertEquals(listOf(original), host.endGenerations)
        }
    }

    @Test
    fun replacement_without_successful_rejoin_cannot_authorize_foreground_end_or_steal_cleanup() = runTest {
        val host = FakeCallingHost()
        var current = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val original = host.lastConnectionGeneration
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        runCurrent(); host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
        current = session(accessToken = "replacement-token")
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        assertFailsWith<IncomingActionNotDispatched> { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }
        assertFailsWith<IncomingActionNotDispatched> { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }
        bridge.disconnect()
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun foreground_end_sdk_failure_and_timeout_are_unknown_and_never_replayed() = runTest {
        for (timeout in listOf(false, true)) {
            val host = FakeCallingHost()
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val original = host.lastConnectionGeneration
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent(); host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
            host.deferredMethod = "EndCall"
            val ending = async {
                val failure = runCatching { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }.exceptionOrNull()
                assertTrue(failure != null && failure !is IncomingActionNotDispatched)
            }
            runCurrent(); assertEquals(listOf(original), host.endGenerations)
            val callback = checkNotNull(host.methodCompletion)
            if (timeout) advanceTimeBy(7_001)
            else callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            runCurrent(); ending.await()
            bridge.end(CallId(IncomingId), CallTerminationReason.Local)
            val lifecycle = NqrbIosLifecycleController(backgroundScope, bridge, {}, {}, calling::disconnectSignaling)
            lifecycle.onBackground(); runCurrent()
            callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
            assertEquals(listOf(original), host.endGenerations)
        }
    }

    @Test
    fun stale_owner_and_old_same_id_after_relogin_cannot_end_or_consume_new_normal_call() = runTest {
        val host = FakeCallingHost()
        var current: MobileSession? = session()
        val bridge = bridge(host, backgroundScope) { current }
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val original = host.lastConnectionGeneration
        val oldOwner = CallOwner("old-owner")
        val newOwner = CallOwner("new-owner")
        var issuedOwner = oldOwner
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge, ownerFactory = { issuedOwner })
        runCurrent(); host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
        current = null
        assertFailsWith<IncomingActionNotDispatched> { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }
        calling.clearForAccountChange(); bridge.disconnect()
        assertEquals(listOf(original), host.endGenerations)
        current = session() // Identical account identifiers in a new auth epoch.
        val replacement = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); replacement.await()
        val newer = host.lastConnectionGeneration
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), newer)
        runCurrent(); assertEquals(CallState.Idle, calling.state.value.state) // Tombstoned UUID stays retired.
        issuedOwner = newOwner
        val freshId = "44444444-4444-4444-8444-444444444444"
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other").replace(IncomingId, freshId), newer)
        runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming(newOwner))
        calling.end(oldOwner)
        bridge.end(CallId(IncomingId), CallTerminationReason.Local)
        assertEquals(CallState.Active, calling.state.value.state)
        assertEquals(listOf(original), host.endGenerations)
        calling.end(newOwner); runCurrent()
        assertEquals(listOf(original, newer), host.endGenerations)
        assertEquals(CallState.Ended, calling.state.value.state)
        assertEquals(2, host.audioEnds.size)
    }

    @Test
    fun late_or_invalid_incoming_rejoin_cannot_rebind_foreground_terminal_authority() = runTest {
        for (invalid in listOf("wrong-call", "wrong-media-generation", "second-loss", "revoke")) {
            val host = FakeCallingHost().apply { useIncomingJoinResponse() }
            var current: MobileSession? = session()
            val bridge = bridge(host, backgroundScope) { current }
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val original = host.lastConnectionGeneration
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent(); host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
            runCurrent(); assertIs<StartCallResult.Started>(calling.acceptIncoming())
            current = session(accessToken = "renewed")
            host.eventSink.onSignalRClosed(original); runCurrent()
            host.completeConnect(NqrbIosNativeOperationStatus.Success); runCurrent()
            val recovered = host.lastConnectionGeneration
            host.deferredMethod = "JoinCall"
            val rejoin = async { runCatching { bridge.join(IncomingId, 7) } }
            runCurrent()
            if (invalid == "second-loss") host.eventSink.onSignalRInterrupted(recovered)
            if (invalid == "revoke") current = null
            val payload = """{"callId":"${if (invalid == "wrong-call") "other" else IncomingId}","generation":${if (invalid == "wrong-media-generation") 8 else 7},"participantId":"self","isInitiator":false,"peerPresent":false,"connectionId":"B"}"""
            host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, payload))
            runCurrent(); assertTrue(rejoin.await().isFailure)
            assertFailsWith<IncomingActionNotDispatched> { bridge.end(CallId(IncomingId), CallTerminationReason.Local) }
            bridge.disconnect()
            assertTrue(host.endGenerations.isEmpty())
        }
    }

    @Test
    fun fresh_same_uuid_after_lookup_timeout_gets_one_new_attempt_and_old_callback_cannot_clear_it() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "GetIncomingCall" }
        val bridge = bridge(host, backgroundScope)
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val platform = object : CallPlatformLifecycle by bridge { override val confirmsIncomingPresentation = true }
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), platform)
        runCurrent()
        val original = host.lastConnectionGeneration
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent()
        val oldCallback = checkNotNull(host.methodCompletion)
        advanceTimeBy(7_001); runCurrent()
        assertEquals(CallState.Idle, calling.state.value.state)
        assertEquals(0, bridge.pendingCandidateCount)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, host.operationOrder.count { it == "GetIncomingCall" }) // No timer retry.
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent()
        val newCallback = checkNotNull(host.methodCompletion)
        assertTrue(oldCallback !== newCallback)
        assertEquals(1, bridge.pendingCandidateCount)
        val payload = host.incomingPayload("""{"callId":"$IncomingId"}""", original)
        oldCallback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, payload))
        runCurrent(); assertEquals(CallState.Idle, calling.state.value.state)
        assertEquals(1, bridge.pendingCandidateCount)
        newCallback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, payload))
        runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
        assertEquals(IncomingId, calling.state.value.callId?.value)
        oldCallback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, payload))
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
        runCurrent()
        assertEquals(2, host.operationOrder.count { it == "GetIncomingCall" })
        assertEquals(1, host.operationOrder.count { it == "ConfirmIncomingReceipt" })
        assertTrue(host.endGenerations.isEmpty())
    }

    @Test
    fun failed_lookup_releases_only_provisional_authority_for_fresh_same_uuid_ingress() = runTest {
        val host = FakeCallingHost().apply { deferredMethod = "GetIncomingCall" }
        val bridge = bridge(host, backgroundScope)
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent()
        host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        runCurrent(); assertEquals(0, bridge.pendingCandidateCount)
        host.deferredMethod = null
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent()
        assertEquals(CallState.Ringing, calling.state.value.state)
        assertEquals(2, host.operationOrder.count { it == "GetIncomingCall" })
    }

    @Test
    fun terminal_dismissed_and_server_expired_same_uuid_never_receive_a_fresh_lookup() = runTest {
        for (terminal in listOf("remote", "dismissed", "expired")) {
            val host = FakeCallingHost()
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent()
            val original = host.lastConnectionGeneration
            if (terminal == "remote") host.eventSink.onSignalREvent("CallEnded",
                """{"callId":"$IncomingId","reason":"cancelled"}""", original)
            if (terminal == "dismissed") bridge.noteIncomingDismissed(CallId(IncomingId))
            if (terminal == "expired") host.incomingPayload = { _, _ ->
                """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"2000-01-01T00:00:00Z"}"""
            }
            repeat(3) {
                host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), original)
                runCurrent()
            }
            advanceTimeBy(30_000); runCurrent()
            assertEquals(if (terminal == "expired") 1 else 0, host.operationOrder.count { it == "GetIncomingCall" })
            assertEquals(CallState.Idle, calling.state.value.state)
            assertTrue(host.endGenerations.isEmpty())
        }
    }

    @Test
    fun temporary_pre_dispatch_authority_denial_rolls_back_real_answer_and_reject_and_rearms_original_expiry() = runTest {
        for (reject in listOf(false, true)) {
            val host = FakeCallingHost()
            var denyRead = 0
            val epoch = 1_000_000L
            val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host, {
                if (denyRead > 0 && --denyRead == 0) error("Synthetic temporary session read failure")
                session()
            }, { epoch + testScheduler.currentTime })
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val expires = epoch + testScheduler.currentTime + 1_000
            host.incomingPayload = { _, _ ->
                """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"${Instant.fromEpochMilliseconds(expires)}"}"""
            }
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge,
                nowEpochMillis = { epoch + testScheduler.currentTime })
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
            denyRead = 2 // ownerCurrent succeeds; admission fails only after the controller reservation.
            if (reject) calling.rejectIncoming()
            else assertEquals(StartCallResult.Failed("call_action_not_dispatched"), calling.acceptIncoming())
            assertEquals(0, denyRead)
            assertEquals(CallState.Ringing, calling.state.value.state)
            assertEquals(0, host.operationOrder.count { it == "AnswerIncomingCall" || it == "RejectIncomingCall" || it == "EndCall" })
            advanceTimeBy(999); runCurrent(); assertEquals(CallState.Ringing, calling.state.value.state)
            advanceTimeBy(1); runCurrent(); assertEquals(CallState.Expired, calling.state.value.state)
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent(); assertEquals(CallState.Expired, calling.state.value.state)
            assertTrue(host.endGenerations.isEmpty())
        }
    }

    @Test
    fun logout_at_pre_dispatch_denial_revokes_real_controller_offer_without_unsent_answer_or_reject() = runTest {
        for (reject in listOf(false, true)) {
            val host = FakeCallingHost()
            var logoutRead = 0
            var loggedOut = false
            val bridge = bridge(host, backgroundScope) {
                if (logoutRead > 0 && --logoutRead == 0) loggedOut = true
                if (loggedOut) null else session()
            }
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent()
            logoutRead = 2
            if (reject) calling.rejectIncoming()
            else assertEquals(StartCallResult.Failed("call_action_not_dispatched"), calling.acceptIncoming())
            assertTrue(loggedOut)
            assertEquals(CallState.Expired, calling.state.value.state)
            assertEquals(0, host.operationOrder.count { it == "AnswerIncomingCall" || it == "RejectIncomingCall" || it == "EndCall" })
        }
    }

    @Test
    fun expiry_while_pre_dispatch_session_read_waits_never_sends_or_revives_real_answer() = runTest {
        val host = FakeCallingHost()
        var waitRead = 0
        val release = CompletableDeferred<Unit>()
        val epoch = 1_000_000L
        val bridge = NqrbIosCallingBridge(backgroundScope, "https://synthetic.invalid", host, {
            if (waitRead > 0 && --waitRead == 0) release.await()
            session()
        }, { epoch + testScheduler.currentTime })
        val connect = async { bridge.connect() }
        runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
        host.incomingPayload = { _, _ ->
            """{"callId":"$IncomingId","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","expiresAtUtc":"${Instant.fromEpochMilliseconds(epoch + 1_000)}"}"""
        }
        val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge,
            nowEpochMillis = { epoch + testScheduler.currentTime })
        runCurrent()
        host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
        runCurrent(); waitRead = 2
        val answer = async { calling.acceptIncoming() }
        runCurrent(); assertEquals(CallState.Answering, calling.state.value.state)
        advanceTimeBy(1_000); release.complete(Unit); runCurrent()
        assertEquals(StartCallResult.Failed("call_action_not_dispatched"), answer.await())
        assertEquals(CallState.Expired, calling.state.value.state)
        assertEquals(0, host.operationOrder.count { it == "AnswerIncomingCall" || it == "EndCall" })
    }

    @Test
    fun sdk_answer_and_reject_failure_after_issuance_remain_ambiguous_and_never_roll_back_ringing() = runTest {
        for (reject in listOf(false, true)) {
            val host = FakeCallingHost()
            val bridge = bridge(host, backgroundScope)
            val connect = async { bridge.connect() }
            runCurrent(); host.completeConnect(NqrbIosNativeOperationStatus.Success); connect.await()
            val calling = CallSessionController(backgroundScope, bridge, TestVoiceRoom(), bridge)
            runCurrent()
            host.eventSink.onSignalREvent("CallOffered", offeredPayload("nqrb", "other"), host.lastConnectionGeneration)
            runCurrent()
            val method = if (reject) "RejectIncomingCall" else "AnswerIncomingCall"
            host.deferredMethod = method
            val action = async { if (reject) calling.rejectIncoming() else calling.acceptIncoming() }
            runCurrent(); assertEquals(1, host.operationOrder.count { it == method })
            host.methodCompletion!!(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            runCurrent(); action.await()
            assertEquals(CallState.Failed, calling.state.value.state)
            assertEquals(if (reject) "call_reject_outcome_unknown" else "call_accept_failed", calling.state.value.error)
            bridge.disconnect()
            assertEquals(1, host.operationOrder.count { it == method })
            assertEquals(if (reject) 0 else 1, host.endGenerations.size)
        }
    }

    private fun bridge(
        host: FakeCallingHost,
        scope: kotlinx.coroutines.CoroutineScope,
        sessionProvider: suspend (Boolean) -> MobileSession? = { session() },
    ) = NqrbIosCallingBridge(
        scope = if (scope is kotlinx.coroutines.test.TestScope) scope.backgroundScope else scope,
        hubUrl = "https://synthetic.invalid/hubs/calling",
        host = host,
        sessionProvider = sessionProvider,
    )

    private fun session(
        accessToken: String = "access-token",
        accessExpiresAtUtc: String = "2099-01-01T00:00:00Z",
        membershipId: String = "self",
    ) = MobileSession(
        accessToken = accessToken,
        accessExpiresAtUtc = accessExpiresAtUtc,
        refreshToken = "refresh-token",
        refreshExpiresAtUtc = "2099-02-01T00:00:00Z",
        identity = ApplicationIdentity(
            membershipId = membershipId,
            subjectId = "subject",
            displayName = "Nqrb User",
            kind = IdentityKind.Registered,
            applicationKey = "nqrb",
        ),
    )

    private fun offeredPayload(application: String, caller: String) =
        """{"callId":"$IncomingId","applicationContext":"$application","callerMembershipId":"${if (caller == "other") IncomingCaller else caller}","callerDisplayName":"Bero"}"""

    private companion object {
        const val IncomingId = "11111111-1111-4111-8111-111111111111"
        const val NextIncomingId = "22222222-2222-4222-8222-222222222222"
        const val IncomingCaller = "33333333-3333-4333-8333-333333333333"
    }

    private class FakeCallingHost : NqrbIosCallingHost, NqrbIosVoipCallingHost {
        private var voip: Pair<String, Long>? = null
        var systemAudioAwaitingDeactivation = false
        override fun reserveVoip(callId: String, epoch: Long, expiresAt: Long): Boolean {
            if (voip != null || systemAudioAwaitingDeactivation) return false
            voip = callId to epoch; return true
        }
        override fun bindVoipConnection(callId: String, epoch: Long, connection: Long) = voip == callId to epoch
        override fun bindVoipOwner(callId: String, epoch: Long, owner: String) = voip == callId to epoch
        override fun retireVoip(callId: String, epoch: Long) { if (voip == callId to epoch) voip = null }
        data class ConnectAttempt(
            val accessToken: String,
            val generation: Long,
            val callback: (NqrbIosNativeOperationResult) -> Unit,
        )

        lateinit var eventSink: NqrbIosCallingEventSink
        val connectAttempts = mutableListOf<ConnectAttempt>()
        val disconnectedGenerations = mutableListOf<Long>()
        val operationOrder = mutableListOf<String>()
        val mediaCloseGenerations = mutableListOf<Long>()
        val mutedGenerations = mutableListOf<Long>()
        var mediaCreationSucceeds = false
        var deferStartOutgoing = false
        var deferStartRegistration = false
        var deferStartDispatch = false
        var queuedStartRegistration: (() -> Unit)? = null
        var queuedStartDispatch: (() -> Unit)? = null
        var startCompletionCount = 0
        val admissionInvalidations = mutableListOf<Long>()
        var beforeAdmissionInvalidation: (Long) -> Unit = {}
        var onConnect: () -> Unit = {}
        private var invalidatedThroughAdmission = -1L
        var refuseStartOnUsableOrigin = false
        var deferredMethod: String? = null
        var methodCompletion: ((NqrbIosNativeOperationResult) -> Unit)? = null
        var beforeMethodCallback: (String) -> Unit = {}
        var joinResponse: ((String, Long) -> String)? = null
        val audioEnds = mutableListOf<String>()
        fun useIncomingJoinResponse(callId: String = IncomingId) {
            joinResponse = { argument, generation ->
                val media = argument.substringAfter("\"generation\":").substringBefore('}').toLong()
                """{"callId":"$callId","generation":$media,"participantId":"self","isInitiator":false,"peerPresent":false,"connectionId":"connection-$generation"}"""
            }
        }
        var incomingPayload: (String, Long) -> String = { argument, _ ->
            val id = argument.substringAfter("\"callId\":\"").substringBefore('"')
            """{"callId":"$id","applicationContext":"nqrb","callerMembershipId":"$IncomingCaller","callerDisplayName":"Bero","expiresAtUtc":"2099-01-01T00:00:00Z"}"""
        }
        val invokedGenerations = mutableListOf<Pair<String, Long>>()
        private val closedConnections = mutableSetOf<Long>()
        fun closeConnection(generation: Long) {
            // Swift removes the hub before delivering this definitive callback.
            closedConnections += generation
            eventSink.onSignalRClosed(generation)
        }
        val confirmedJoins = mutableListOf<Long>()
        var permitJoinConfirmation = true
        var startPayload = """{"callId":"call-1","calleeMembershipId":"bero","calleeDisplayName":"Bero"}"""
        data class StartAttempt(val id: String, val generation: Long,
            val completion: (NqrbIosNativeOperationResult) -> Unit, var resolved: Boolean = false,
            var claimed: Boolean = false, var abandoned: Boolean = false, var cleaned: Boolean = false)
        val starts = mutableListOf<StartAttempt>()
        val claimedStarts get() = starts.filter { it.claimed }
        val abandonedStarts get() = starts.filter { it.abandoned }
        val nativeCleanupGenerations = mutableListOf<Long>()
        val endGenerations = mutableListOf<Long>()
        private var pendingStartCompletion: ((NqrbIosNativeOperationResult) -> Unit)? = null
        var connectCount = 0
        var lastConnectionGeneration = -1L
        val latestConnectCallback get() = connectAttempts.last().callback

        override fun attachEventSink(sink: NqrbIosCallingEventSink) { eventSink = sink }
        override fun attachLifecycleController(controller: NqrbIosLifecycleController) = Unit
        override fun connect(hubUrl: String, accessToken: String, connectionGeneration: Long, completion: (NqrbIosNativeOperationResult) -> Unit) {
            connectCount++
            lastConnectionGeneration = connectionGeneration
            connectAttempts += ConnectAttempt(accessToken, connectionGeneration, completion)
            onConnect()
        }
        fun completeConnect(status: NqrbIosNativeOperationStatus) {
            latestConnectCallback(NqrbIosNativeOperationResult(status))
        }
        fun completePendingStart() {
            val completion = checkNotNull(pendingStartCompletion)
            pendingStartCompletion = null
            completion(
                NqrbIosNativeOperationResult(
                    NqrbIosNativeOperationStatus.Success,
                    startPayload,
                ),
            )
        }
        fun failPendingStart() {
            pendingStartCompletion?.invoke(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        }
        override fun beginOutgoingStart(attemptId: String, connectionGeneration: Long, argumentJson: String,
            completion: (NqrbIosNativeOperationResult) -> Unit) {
            var completed = false
            fun completeOnce(result: NqrbIosNativeOperationResult) {
                if (!completed) { completed = true; startCompletionCount++; completion(result) }
            }
            val register = register@ {
                if (refuseStartOnUsableOrigin || connectionGeneration <= invalidatedThroughAdmission) {
                    completeOnce(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
                    return@register
                }
                val attempt = StartAttempt(attemptId, connectionGeneration, ::completeOnce)
                starts += attempt
                val dispatch = {
                    if (!attempt.abandoned && connectionGeneration > invalidatedThroughAdmission) {
                        invoke("StartOutgoingCall", argumentJson, true, connectionGeneration) { result ->
                            if (result.status == NqrbIosNativeOperationStatus.Success) attempt.resolved = true
                            cleanup(attempt)
                            if (!attempt.abandoned) completeOnce(result)
                        }
                    }
                }
                if (deferStartDispatch) queuedStartDispatch = dispatch else dispatch()
            }
            if (deferStartRegistration) queuedStartRegistration = register else register()
        }
        override fun invalidateOutgoingStartAdmission(throughGeneration: Long) {
            beforeAdmissionInvalidation(throughGeneration)
            invalidatedThroughAdmission = maxOf(invalidatedThroughAdmission, throughGeneration)
            admissionInvalidations += throughGeneration
            starts.filter { it.generation <= invalidatedThroughAdmission && !it.claimed }.forEach {
                abandonOutgoingStart(it.id, it.generation)
            }
        }
        override fun claimOutgoingStart(attemptId: String, connectionGeneration: Long, callId: String): Boolean {
            val attempt = starts.single { it.id == attemptId && it.generation == connectionGeneration }
            if (attempt.abandoned || !attempt.resolved || attempt.claimed) return false
            attempt.claimed = true
            return true
        }
        override fun abandonOutgoingStart(attemptId: String, connectionGeneration: Long): NqrbIosStartOriginDisposition {
            val attempt = starts.find { it.id == attemptId && it.generation == connectionGeneration }
            attempt?.let {
                if (!it.claimed && !it.abandoned) {
                    it.abandoned = true; cleanup(it)
                    it.completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
                }
            }
            return when {
                lastConnectionGeneration > connectionGeneration -> NqrbIosStartOriginDisposition.Superseded
                attempt != null || connectionGeneration in disconnectedGenerations ||
                    connectionGeneration <= invalidatedThroughAdmission -> NqrbIosStartOriginDisposition.Retired
                else -> NqrbIosStartOriginDisposition.Usable
            }
        }
        override fun confirmOutgoingJoin(attemptId: String, connectionGeneration: Long, callId: String): Boolean {
            val attempt = starts.find { it.id == attemptId && it.generation == connectionGeneration }
            if (!permitJoinConfirmation || attempt?.claimed != true || attempt.abandoned ||
                connectionGeneration != lastConnectionGeneration) return false
            confirmedJoins += connectionGeneration
            return true
        }
        private fun cleanup(attempt: StartAttempt) {
            if (attempt.abandoned && attempt.resolved && !attempt.cleaned) {
                attempt.cleaned = true; nativeCleanupGenerations += attempt.generation
                operationOrder += "EndCall"
            }
        }
        override fun disconnect(connectionGeneration: Long, completion: (NqrbIosNativeOperationResult) -> Unit) {
            disconnectedGenerations += connectionGeneration
            operationOrder += "disconnect"
            completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        }
        override fun invoke(method: String, argumentJson: String, expectsResult: Boolean, connectionGeneration: Long, completion: (NqrbIosNativeOperationResult) -> Unit) {
            operationOrder += method
            invokedGenerations += method to connectionGeneration
            if (connectionGeneration in closedConnections) {
                completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
                return
            }
            if (method == "EndCall") endGenerations += connectionGeneration
            if (method == "StartOutgoingCall" && deferStartOutgoing) {
                check(pendingStartCompletion == null)
                pendingStartCompletion = completion
                return
            }
            if (method == deferredMethod) {
                methodCompletion = completion
                return
            }
            val payload = when (method) {
                "StartOutgoingCall" -> startPayload
                "GetIncomingCall" -> incomingPayload(argumentJson, connectionGeneration)
                "GetCallIceConfiguration" -> """{"servers":[],"expiresAtUtc":"2099-01-01T00:00:00Z"}"""
                "JoinCall" -> joinResponse?.invoke(argumentJson, connectionGeneration) ?: joinPayload
                else -> null
            }
            val succeeds = payload != null || method in listOf("EndCall", "ConfirmIncomingReceipt", "AnswerIncomingCall", "RejectIncomingCall",
                "CallOffer", "CallAnswer", "CallIceCandidate", "CallMuteState")
            beforeMethodCallback(method)
            completion(
                NqrbIosNativeOperationResult(
                    if (succeeds) NqrbIosNativeOperationStatus.Success else NqrbIosNativeOperationStatus.Failed,
                    payload,
                ),
            )
        }
        val joinPayload = """{"callId":"call-1","generation":1,"participantId":"self","isInitiator":true,"peerPresent":false,"connectionId":"connection-A"}"""
        var deferMediaClose = false
        var deferAudioEnd = false
        var audioEndStatus = NqrbIosNativeOperationStatus.Success
        var mediaCloseCompletion: ((NqrbIosNativeOperationResult) -> Unit)? = null
        var audioEndCompletion: ((NqrbIosNativeOperationResult) -> Unit)? = null
        var deferRoute = false
        var routeCompletion: ((NqrbIosNativeOperationResult) -> Unit)? = null
        override fun createMediaPeer(configurationJson: String, mediaGeneration: Long) = mediaCreationSucceeds
        override fun mediaOperation(operation: String, payloadJson: String?, mediaGeneration: Long, completion: (NqrbIosNativeOperationResult) -> Unit) {
            if (operation == "close") {
                mediaCloseGenerations += mediaGeneration
                if (deferMediaClose) { mediaCloseCompletion = completion; return }
            }
            completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        }
        override fun setMediaMuted(muted: Boolean, mediaGeneration: Long) { mutedGenerations += mediaGeneration }
        override fun microphoneStatus() = NqrbIosMicrophoneStatus.Undetermined
        override fun requestMicrophone(completion: (NqrbIosMicrophoneStatus) -> Unit) = completion(NqrbIosMicrophoneStatus.Undetermined)
        override fun openApplicationSettings() = Unit
        override fun startAudio(owner: String, completion: (NqrbIosNativeOperationResult) -> Unit) =
            completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        data class AudioAttempt(val owner: String, val id: String, val eligible: () -> Boolean,
            val completion: (NqrbIosNativeOperationResult) -> Unit)
        val audioStarts = mutableListOf<AudioAttempt>()
        var deferAudioStart = false
        var audioStartBarrier = "queued"
        var nativeAudioOwner: String? = null
        private var nativeAudioAttempt: String? = null
        var beforeAudioRegistration: (() -> Boolean) -> Unit = {}
        override fun startAudioAttempt(owner: String, attemptId: String, eligible: () -> Boolean,
            completion: (NqrbIosNativeOperationResult) -> Unit) {
            beforeAudioRegistration(eligible)
            val attempt = AudioAttempt(owner, attemptId, eligible, completion)
            audioStarts += attempt
            if (deferAudioStart) {
                if (audioStartBarrier == "committed" && eligible()) { nativeAudioOwner = owner; nativeAudioAttempt = attemptId }
            } else completeAudioStart(attempt)
        }
        fun completeAudioStart(attempt: AudioAttempt) {
            if (attempt.eligible()) { nativeAudioOwner = attempt.owner; nativeAudioAttempt = attempt.id }
            attempt.completion(NqrbIosNativeOperationResult(if (attempt.eligible()) NqrbIosNativeOperationStatus.Success else NqrbIosNativeOperationStatus.Failed))
        }
        override fun endAudioAttempt(owner: String, attemptId: String, completion: (NqrbIosNativeOperationResult) -> Unit) {
            if (nativeAudioAttempt == attemptId) { nativeAudioOwner = null; nativeAudioAttempt = null }
            endAudio(owner, completion)
        }
        override fun markAudioActive(owner: String) = Unit
        var backgroundProofSucceeds = true
        var backgroundProofCallback: ((NqrbIosNativeOperationResult) -> Unit)? = null
        var deferBackgroundProof = false
        val backgroundProofs = mutableListOf<Triple<String, String, Long>>()
        override fun proveBackgroundAudio(owner: String, callId: String, mediaGeneration: Long, connectionGeneration: Long,
            completion: (NqrbIosNativeOperationResult) -> Unit) {
            backgroundProofs += Triple(owner, callId, mediaGeneration)
            if (deferBackgroundProof) backgroundProofCallback = completion
            else completion(NqrbIosNativeOperationResult(if (backgroundProofSucceeds)
                NqrbIosNativeOperationStatus.Success else NqrbIosNativeOperationStatus.Failed))
        }
        override fun revokeBackgroundAudio(owner: String, mediaGeneration: Long, connectionGeneration: Long) = Unit
        override fun requestAudioRoute(owner: String, route: String, completion: (NqrbIosNativeOperationResult) -> Unit) {
            if (deferRoute) routeCompletion = completion
            else completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success, "{\"route\":\"$route\"}"))
        }
        override fun endAudio(owner: String, completion: (NqrbIosNativeOperationResult) -> Unit) {
            audioEnds += owner
            if (deferAudioEnd) { audioEndCompletion = completion; return }
            completion(NqrbIosNativeOperationResult(audioEndStatus))
        }
    }

    private class TestVoiceRoom : VoiceRoomController {
        var joins = 0
        val transitions = mutableListOf<String>()
        private val mutable = MutableStateFlow(VoiceRoomSnapshot())
        override val snapshot = mutable
        override suspend fun join(roomId: String) {
            joins++
            mutable.value = mutable.value.copy(
                generation = mutable.value.generation + 1,
                state = VoiceRoomState.Connected,
            )
        }
        override suspend fun leave() { mutable.value = VoiceRoomSnapshot() }
        override suspend fun setMuted(muted: Boolean) = Unit
        override suspend fun signalingInterrupted() { transitions += "interrupted" }
        override suspend fun signalingRecovered() { transitions += "recovered" }
    }

    private object NoopPeerListener : VoiceMediaPeerListener {
        override fun onIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
        override fun onConnectionState(state: VoicePeerConnectionState) = Unit
        override fun onStats(stats: VoiceMediaStats) = Unit
    }
}
