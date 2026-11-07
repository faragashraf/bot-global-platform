package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.chat.*
import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.identity.IdentityKind
import com.botglobal.mobile.platform.identity.MobileSession
import kotlinx.coroutines.test.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.*

class NqrbIosNativeChatTests {
    private val account = ChatAccountScope("synthetic-app", "synthetic-subject")
    @Test fun nqrb_owned_fixture_has_the_canonical_length_and_duration() {
        assertEquals(ChatAacFixture.length, ChatAacFixture.bytes.size.toLong())
        assertEquals(ChatAacFixture.duration, ChatVoiceDuration.milliseconds(ChatAacFixture.bytes))
    }
    @OptIn(ExperimentalEncodingApi::class)
    @Test fun protected_draft_preserves_shared_outbox_id_then_unlock_retries_the_same_id() = runTest {
        val host = Host()
        val store = NqrbIosChatStorage(host)
        val pending = PendingChatVoice("synthetic-thread", "original-id", "opaque.m4a", ChatAacFixture.duration,
            ChatAacFixture.length, ChatAacFixture.hash, encodedDurationVerified = true)
        store.save(account, ChatDurableState(voiceOutbox = listOf(pending)))
        host.draftRead = """{"status":"temporary"}"""
        val sentIds = mutableListOf<String>()
        val gateway = object : ChatGateway by UnavailableChatGateway {
            override suspend fun snapshot(): ChatGateway = this
            override suspend fun sendVoice(conversationId: String, clientMessageId: String, draft: ChatVoiceDraft, bytes: ByteArray): ChatGatewayResult<ChatMessage> {
                assertContentEquals(ChatAacFixture.bytes, bytes)
                sentIds += clientMessageId
                return ChatGatewayResult.RetryableFailure
            }
        }
        val controller = ChatController(gateway = gateway, durableStore = store, voiceStore = store)
        controller.bind(account)
        assertTrue(controller.state.value.retryableFailure)
        assertNull(store.load(account).voiceOutbox.single().failure)
        assertEquals("original-id", store.load(account).voiceOutbox.single().clientMessageId)
        assertTrue(sentIds.isEmpty())
        host.draftRead = buildJsonObject {
            put("status", "available"); put("content", Base64.Default.encode(ChatAacFixture.bytes))
        }.toString()
        controller.flush()
        assertEquals(listOf("original-id"), sentIds)
        assertNull(store.load(account).voiceOutbox.single().failure)
        host.draftRead = null // A failed native bridge is temporary too.
        val draft = ChatVoiceDraft(pending.draftToken, pending.durationMilliseconds, pending.length,
            owner = account, conversationId = pending.conversationId, sha256 = pending.sha256)
        assertIs<ChatDraftRead.TemporaryFailure>(store.inspectDraft(draft))
        host.draftRead = """{"status":"missing"}"""
        assertIs<ChatDraftRead.MissingOrCorrupt>(store.inspectDraft(draft))
    }
    @Test fun shared_remove_failed_voice_uses_a_hashless_scoped_removal_locator() = runTest {
        val host = Host(); val store = NqrbIosChatStorage(host)
        store.save(account, ChatDurableState(voiceOutbox = listOf(PendingChatVoice(
            "synthetic-thread", "failed-id", "opaque.m4a", 2024, 1525,
            failure = ChatVoiceFailure.Rejected, encodedDurationVerified = true))))
        val controller = ChatController(durableStore = store, voiceStore = store)
        controller.bind(account)
        controller.removeFailedVoice("failed-id")
        assertTrue(store.load(account).voiceOutbox.isEmpty())
        val locator = host.deletedLocators.single()
        assertEquals("opaque.m4a", locator.token)
        assertEquals(account, locator.owner)
        assertEquals("synthetic-thread", locator.conversationId)
    }
    @Test fun production_lifecycle_preserves_recording_during_shared_rebind_and_fences_old_transport() = runTest {
        val host = Host(); var session: MobileSession? = session()
        val media = NqrbIosChatMedia(host)
        val realtime = NqrbIosChatRealtime(backgroundScope, host, "https://synthetic.invalid/hubs/chat", { session }, media)
        val lifecycle = NqrbIosChatLifecycle(host, realtime)
        val controller = ChatController(durableStore = NqrbIosChatStorage(host), realtime = realtime)
        backgroundScope.launch {
            controller.state.collect { lifecycle.reconcile(session, session != null, it.account) }
        }
        controller.bind(account); runCurrent()
        assertTrue(media.recorder.start(account, "synthetic-thread"))
        assertTrue(host.recording)
        realtime.connect({}); runCurrent()
        val old = host.attempts.last()
        session = session!!.copy(accessToken = "synthetic-renewed-token")
        lifecycle.reconcile(session, true, null) // temporary clearBinding, same account authority
        assertTrue(host.recording)
        controller.bind(account); runCurrent() // invokes PRODUCTION realtime.disconnect
        assertTrue(host.recording)
        assertFalse("shutdown" in host.mediaOperations)
        realtime.connect({}); runCurrent()
        val current = host.attempts.last()
        assertTrue(current.generation > old.generation)
        old.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        host.sink.onChatClosed(old.generation); runCurrent()
        current.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        assertTrue(host.recording)
        assertTrue(old.generation in host.disconnected)
        // Shared reconnect can win the race with the factory's availability observer.
        // Reconciliation of CURRENT authority must not disconnect its new generation.
        session = session!!.copy(accessToken = "synthetic-third-token")
        realtime.connect({}); runCurrent()
        val alreadyRebound = host.attempts.last()
        alreadyRebound.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        lifecycle.reconcile(session, true, account)
        assertFalse(alreadyRebound.generation in host.disconnected)
        assertTrue(host.recording)
        // Authoritative logout discards microphone state even with a stale bound snapshot.
        session = null; lifecycle.reconcile(null, false, account)
        assertFalse(host.recording); assertNull(host.owner)
        old.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success)); runCurrent()
        assertNull(host.owner)
        session = session(membership = "other").copy(identity = session().identity.copy(subjectId = "other-subject"))
        lifecycle.reconcile(session, true, account) // old account snapshot cannot bind new authority
        assertNull(host.owner)
        lifecycle.reconcile(session, true, ChatAccountScope(account.applicationId, "other-subject"))
        assertEquals("other-subject", host.owner?.subjectId)
        host.media("record", "{}"); assertTrue(host.recording)
        realtime.setForeground(false); runCurrent()
        assertFalse(host.recording)
    }
    @Test fun durable_outbox_is_shared_serialized_and_reloads_without_new_message_ids() = runTest {
        val host = Host()
        val store = NqrbIosChatStorage(host)
        val first = ChatController(durableStore = store, ids = ChatIdGenerator { "synthetic-original-id" })
        first.bind(account)
        first.enqueueText("synthetic-thread", "pending", account)
        val restored = ChatController(durableStore = NqrbIosChatStorage(host))
        restored.bind(account)
        val pending = restored.state.value.pendingTexts.single()
        assertEquals("synthetic-original-id", pending.clientMessageId)
        assertEquals("pending", pending.text)
        val other = ChatAccountScope("synthetic-app", "other")
        assertTrue(store.load(other).textOutbox.isEmpty())
        store.rememberScope("synthetic-identity", account)
        assertEquals(account, store.rememberedScope("synthetic-identity"))
        host.failStorage = true
        assertFailsWith<IllegalStateException> { store.save(account, ChatDurableState()) }
    }
    @Test fun voice_promotion_rejects_a_different_account_without_native_reads_or_writes() = runTest {
        val host = Host()
        val store = NqrbIosChatStorage(host)
        assertNull(store.promoteDraft(account, "transfer", "hash", 3,
            ChatVoiceDraft("token", 1, 3, owner = ChatAccountScope("synthetic-app", "other"), conversationId = "thread", sha256 = "hash")))
        assertEquals(0, host.storageReads)
    }
    @Test fun native_progress_playback_and_automatic_stop_reach_existing_shared_models() = runTest {
        val host = Host(); val media = NqrbIosChatMedia(host)
        var automatic = 0
        media.recorder.onAutomaticStop { assertNull(it); automatic++ }
        media.event("progress", """{"elapsedMilliseconds":1200,"level":0.4}""")
        assertEquals(1200, media.recorder.progress.value.elapsedMilliseconds)
        media.event("playback", """{"key":"opaque.m4a","phase":"Completed","elapsedMilliseconds":2000,"durationMilliseconds":2000}""")
        assertEquals(ChatPlaybackPhase.Completed, media.player.state.value.phase)
        media.event("automaticStop", "null")
        assertEquals(1, automatic)
        media.recorder.cancel(); media.player.stop()
        assertEquals(listOf("cancel", "stop"), host.mediaOperations)
    }
    @Test fun initial_realtime_failure_retries_but_old_hints_cannot_cross_account_or_background() = runTest {
        val host = Host(); var session: MobileSession? = session()
        val media = NqrbIosChatMedia(host)
        val realtime = NqrbIosChatRealtime(backgroundScope, host, "https://synthetic.invalid/hubs/chat", { session }, media)
        var hints = 0; var connected = 0
        realtime.connect({ hints++ }, {}, { connected++ })
        runCurrent()
        val stale = host.attempts.single()
        stale.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        runCurrent(); advanceTimeBy(1_001); runCurrent()
        assertEquals(2, host.attempts.size)
        val current = host.attempts.last()
        current.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        runCurrent(); assertEquals(1, connected)
        val hint = Json.encodeToString(ChatMessageHint(account.applicationId, "thread", "message", 1, "voice", "2026-11-04T00:00:00Z"))
        host.sink.onChatEvent("chat_message", hint, stale.generation)
        runCurrent(); assertEquals(0, hints)
        host.sink.onChatEvent("chat_message", hint, current.generation)
        runCurrent(); assertEquals(1, hints)
        session = session(membership = "other")
        host.sink.onChatEvent("chat_message", hint, current.generation)
        runCurrent(); assertEquals(1, hints)
        realtime.setForeground(false)
        stale.callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Success))
        host.sink.onChatClosed(current.generation)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, host.attempts.size)
        assertTrue(current.generation in host.disconnected)
        assertFalse(host.foreground)
    }
    @Test fun realtime_retries_are_bounded_and_presence_failures_do_not_throw() = runTest {
        val host = Host()
        val realtime = NqrbIosChatRealtime(backgroundScope, host, "https://synthetic.invalid/hubs/chat", { session() }, NqrbIosChatMedia(host))
        realtime.connect({})
        runCurrent()
        repeat(3) {
            host.attempts.last().callback(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
            runCurrent(); advanceTimeBy(3_001); runCurrent()
        }
        assertEquals(3, host.attempts.size)
        realtime.setPresence("synthetic-thread", ChatRealtimeActivity.Recording)
        realtime.disconnect()
    }
    private fun session(membership: String = "synthetic-self") = MobileSession(
        accessToken = "synthetic-token", accessExpiresAtUtc = "2099-01-01T00:00:00Z",
        refreshToken = "synthetic-refresh", refreshExpiresAtUtc = "2099-01-01T00:00:00Z",
        identity = ApplicationIdentity(membership, "synthetic-subject", "Synthetic", IdentityKind.Registered, "nqrb"),
    )
    private class Host : NqrbIosChatHost {
        data class Attempt(val generation: Long, val callback: (NqrbIosNativeOperationResult) -> Unit)
        lateinit var sink: NqrbIosChatSink
        val attempts = mutableListOf<Attempt>()
        val disconnected = mutableListOf<Long>()
        val mediaOperations = mutableListOf<String>()
        val states = mutableMapOf<String, String>()
        val bindings = mutableMapOf<String, String>()
        val deletedLocators = mutableListOf<IosChatDraftLocator>()
        var draftRead: String? = null
        var owner: ChatAccountScope? = null
        var recording = false
        var foreground = true
        var failStorage = false; var storageReads = 0
        override fun attachChatSink(sink: NqrbIosChatSink) { this.sink = sink }
        override fun storage(operation: String, requestJson: String): String? {
            storageReads++
            if (failStorage) return null
            val request = Json.parseToJsonElement(requestJson).jsonObject
            val key = request["scope"].toString()
            return when (operation) {
                "load" -> states[key] ?: "{}"
                "save" -> { states[key] = request.getValue("state").toString(); "{}" }
                "remember" -> { bindings[request.getValue("identityKey").toString()] = key; "{}" }
                "remembered" -> bindings[request.getValue("identityKey").toString()]
                "deleteAccount" -> { states.remove(key); "{}" }
                "readDraft" -> draftRead
                "deleteDraft" -> {
                    deletedLocators += Json.decodeFromString<IosChatRequest>(requestJson).locator!!; "{}"
                }
                else -> null
            }
        }
        override fun media(operation: String, requestJson: String): String? {
            mediaOperations += operation
            if (operation == "record" && owner != null && foreground) { recording = true; return "{}" }
            if (operation in listOf("cancel", "shutdown")) recording = false
            return null
        }
        override fun updateChatAccount(scopeJson: String?) {
            val next = scopeJson?.let { Json.decodeFromString<ChatAccountScope>(it) }
            if (owner != next) recording = false
            owner = next
        }
        override fun setChatForeground(allowed: Boolean) { foreground = allowed; if (!allowed) recording = false }
        override fun connectChat(hubUrl: String, accessToken: String, generation: Long, completion: (NqrbIosNativeOperationResult) -> Unit) {
            attempts += Attempt(generation, completion)
        }
        override fun disconnectChat(generation: Long) { disconnected += generation }
        override fun chatPresence(requestJson: String, generation: Long, completion: (NqrbIosNativeOperationResult) -> Unit) {
            completion(NqrbIosNativeOperationResult(NqrbIosNativeOperationStatus.Failed))
        }
    }
}
