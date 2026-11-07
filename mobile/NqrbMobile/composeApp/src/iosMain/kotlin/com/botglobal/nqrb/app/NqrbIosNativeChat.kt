package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.chat.*
import com.botglobal.mobile.platform.identity.MobileSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.concurrent.Volatile

/** Nqrb-only native facilities. Transfer, cursor, retry and receipt rules stay in ChatController. */
interface NqrbIosChatHost {
    fun attachChatSink(sink: NqrbIosChatSink)
    fun storage(operation: String, requestJson: String): String?
    fun media(operation: String, requestJson: String): String?
    fun updateChatAccount(scopeJson: String?)
    fun setChatForeground(allowed: Boolean)
    fun connectChat(hubUrl: String, accessToken: String, generation: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit)
    fun disconnectChat(generation: Long)
    fun chatPresence(requestJson: String, generation: Long,
        completion: (NqrbIosNativeOperationResult) -> Unit)
}

interface NqrbIosChatSink {
    fun onChatEvent(name: String, payloadJson: String, generation: Long)
    fun onChatClosed(generation: Long)
    fun onChatMediaEvent(name: String, payloadJson: String)
}

@Serializable
internal data class IosChatDraft(
    val token: String, val durationMilliseconds: Int, val length: Long,
    val amplitudes: List<Float> = emptyList(), val owner: ChatAccountScope,
    val conversationId: String, val sha256: String,
) {
    fun domain() = ChatVoiceDraft(token, durationMilliseconds, length, amplitudes, owner, conversationId, sha256)
}

@Serializable
internal data class IosChatRequest(
    val scope: ChatAccountScope? = null,
    val identityKey: String? = null,
    val state: ChatDurableState? = null,
    val draft: IosChatDraft? = null,
    val transferId: String? = null,
    val sha256: String? = null,
    val length: Long? = null,
    val content: String? = null,
    val localKey: String? = null,
    val conversationId: String? = null,
    val locator: IosChatDraftLocator? = null,
)
@Serializable internal data class IosChatDraftLocator(val token: String, val owner: ChatAccountScope, val conversationId: String)
@Serializable private data class IosDraftRead(val status: String, val content: String? = null)
@Serializable private data class IosStoredVoice(val localKey: String, val length: Long, val sha256: String)
@Serializable private data class IosPresence(val conversationId: String, val state: String)
@Serializable private data class IosRecordingProgress(val elapsedMilliseconds: Int, val level: Float)
@Serializable private data class IosPlayback(val key: String? = null, val phase: String,
    val elapsedMilliseconds: Int = 0, val durationMilliseconds: Int = 0)

private fun ChatVoiceDraft.native(): IosChatDraft? {
    return IosChatDraft(token, durationMilliseconds, length, amplitudes, owner ?: return null,
        conversationId ?: return null, sha256 ?: return null)
}
private fun ChatVoiceDraft.locator(): IosChatDraftLocator? =
    IosChatDraftLocator(token, owner ?: return null, conversationId ?: return null)

@OptIn(ExperimentalEncodingApi::class)
internal class NqrbIosChatStorage(private val host: NqrbIosChatHost) : ChatDurableStore, ChatVoiceStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun request(op: String, value: IosChatRequest) = host.storage(op, json.encodeToString(value))
    override suspend fun rememberedScope(identityKey: String): ChatAccountScope? =
        request("remembered", IosChatRequest(identityKey = identityKey))?.let { json.decodeFromString(it) }
    override suspend fun rememberScope(identityKey: String, scope: ChatAccountScope) {
        checkNotNull(request("remember", IosChatRequest(scope, identityKey))) { "chat_storage_unavailable" }
    }
    override suspend fun load(scope: ChatAccountScope): ChatDurableState =
        json.decodeFromString(checkNotNull(request("load", IosChatRequest(scope))) { "chat_storage_unavailable" })
    override suspend fun save(scope: ChatAccountScope, state: ChatDurableState) {
        checkNotNull(request("save", IosChatRequest(scope, state = state))) { "chat_storage_unavailable" }
    }
    override suspend fun deleteAccount(scope: ChatAccountScope) {
        checkNotNull(request("deleteAccount", IosChatRequest(scope))) { "chat_storage_unavailable" }
    }
    override suspend fun readDraft(draft: ChatVoiceDraft): ByteArray? = when (val result = inspectDraft(draft)) {
        is ChatDraftRead.Available -> result.bytes
        ChatDraftRead.MissingOrCorrupt -> null
        ChatDraftRead.TemporaryFailure -> error("chat_draft_temporarily_unavailable")
    }
    override suspend fun inspectDraft(draft: ChatVoiceDraft): ChatDraftRead = try {
        val native = draft.native()
        if (native == null) ChatDraftRead.MissingOrCorrupt else {
            val response = request("readDraft", IosChatRequest(draft = native))?.let { json.decodeFromString<IosDraftRead>(it) }
            when (response?.status) {
                "available" -> response.content?.let { ChatDraftRead.Available(Base64.Default.decode(it), draft.sha256) }
                    ?: ChatDraftRead.TemporaryFailure
                "missing" -> ChatDraftRead.MissingOrCorrupt
                else -> ChatDraftRead.TemporaryFailure
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { ChatDraftRead.TemporaryFailure }
    override suspend fun promoteDraft(scope: ChatAccountScope, transferId: String, expectedSha256: String,
        expectedLength: Long, draft: ChatVoiceDraft): StoredChatVoice? {
        if (draft.owner != scope) return null
        val bytes = readDraft(draft) ?: return null
        return storeVerified(scope, transferId, expectedSha256, expectedLength, bytes)
    }
    override suspend fun deleteDraft(draft: ChatVoiceDraft) {
        val locator = draft.locator() ?: return
        checkNotNull(request("deleteDraft", IosChatRequest(locator = locator))) { "chat_storage_unavailable" }
    }
    override suspend fun storeVerified(scope: ChatAccountScope, transferId: String, expectedSha256: String,
        expectedLength: Long, content: ByteArray): StoredChatVoice? {
        if (expectedLength !in 1..ChatVoiceDuration.MaxBytes.toLong() || content.size.toLong() != expectedLength ||
            ChatVoiceDuration.milliseconds(content) == null) return null
        val result = request("storeVoice", IosChatRequest(scope, transferId = transferId,
            sha256 = expectedSha256, length = expectedLength, content = Base64.Default.encode(content))) ?: return null
        val stored = json.decodeFromString<IosStoredVoice>(result)
        return StoredChatVoice(stored.localKey, stored.length, stored.sha256)
    }
    override suspend fun read(scope: ChatAccountScope, localKey: String): ByteArray? =
        request("readVoice", IosChatRequest(scope, localKey = localKey))?.let(Base64.Default::decode)
}

internal class NqrbIosChatMedia(private val host: NqrbIosChatHost) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val progress = MutableStateFlow(ChatRecordingProgress())
    private val playback = MutableStateFlow(ChatPlayback())
    private var automaticStop: (ChatVoiceDraft?) -> Unit = {}
    val recorder = object : ChatVoiceRecorder {
        override val available = true
        override val progress = this@NqrbIosChatMedia.progress.asStateFlow()
        override suspend fun start() = false
        override suspend fun start(scope: ChatAccountScope, conversationId: String) =
            host.media("record", json.encodeToString(IosChatRequest(scope, conversationId = conversationId))) != null
        override fun onAutomaticStop(callback: (ChatVoiceDraft?) -> Unit) { automaticStop = callback }
        override suspend fun stop(): ChatVoiceDraft? = host.media("finish", "{}")?.let { json.decodeFromString<IosChatDraft>(it).domain() }
        override suspend fun cancel() { host.media("cancel", "{}") }
        override suspend fun discard(draft: ChatVoiceDraft) {
            draft.locator()?.let { host.storage("deleteDraft", json.encodeToString(IosChatRequest(locator = it))) }
        }
    }
    val player = object : ChatVoicePlayer {
        override val available = true
        override val state = playback.asStateFlow()
        override suspend fun play(scope: ChatAccountScope, localKey: String) =
            host.media("play", json.encodeToString(IosChatRequest(scope, localKey = localKey))) != null
        override suspend fun playDraft(draft: ChatVoiceDraft) = draft.native()?.let {
            host.media("playDraft", json.encodeToString(IosChatRequest(draft = it))) != null
        } ?: false
        override suspend fun stop() { host.media("stop", "{}") }
        override suspend fun pause() { host.media("pause", "{}") }
        override suspend fun resume() = host.media("resume", "{}") != null
    }
    fun event(name: String, payload: String) {
        runCatching {
            when (name) {
                "progress" -> json.decodeFromString<IosRecordingProgress>(payload).let {
                    progress.value = ChatRecordingProgress(it.elapsedMilliseconds, it.level)
                }
                "automaticStop" -> automaticStop(payload.takeUnless { it == "null" }?.let { json.decodeFromString<IosChatDraft>(it).domain() })
                "playback" -> json.decodeFromString<IosPlayback>(payload).let {
                    playback.value = ChatPlayback(it.key, ChatPlaybackPhase.valueOf(it.phase), it.elapsedMilliseconds, it.durationMilliseconds)
                }
            }
        }
    }
}

/** Stable media authority survives ChatController's temporary null during rebind.
 * The factory supplies CURRENT authority and snapshot on one serial dispatcher.
 * A null authority is an authoritative logout, never a binding observation. */
internal class NqrbIosChatLifecycle(
    private val host: NqrbIosChatHost,
    private val realtime: NqrbIosChatRealtime,
) {
    private var identity: List<String>? = null
    private var transport: MobileSession? = null
    private var owner: ChatAccountScope? = null
    fun reconcile(session: MobileSession?, online: Boolean, boundAccount: ChatAccountScope?) {
        val authorized = session?.takeIf { it.identity.applicationKey == "nqrb" }
        val nextIdentity = authorized?.identity?.let { listOf(it.applicationKey, it.membershipId, it.subjectId) }
        val nextTransport = authorized?.takeIf { online }
        if (identity != nextIdentity) {
            realtime.invalidateAuthority(nextTransport)
            owner = null
            host.updateChatAccount(null)
        } else if (transport != nextTransport) realtime.invalidateAuthority(nextTransport)
        identity = nextIdentity; transport = nextTransport
        // Never adopt a previous account snapshot while authority has switched.
        if (authorized != null && boundAccount?.subjectId == authorized.identity.subjectId) owner = boundAccount
        if (authorized == null) owner = null
        host.updateChatAccount(owner?.let { Json.encodeToString(it) })
    }
}

/** Optional hint transport. All received message hints go through authoritative REST sync. */
@OptIn(InternalCoroutinesApi::class)
internal class NqrbIosChatRealtime(
    // A serial dispatcher (iOS Main in production); callbacks enqueue onto it.
    private val scope: CoroutineScope,
    private val host: NqrbIosChatHost,
    private val hubUrl: String,
    private val sessionProvider: suspend () -> MobileSession?,
    private val media: NqrbIosChatMedia,
) : ChatRealtime, NqrbIosChatSink {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var epoch = 0L
    private var generation = 0L
    private var activeGeneration: Long? = null
    private var job: Job? = null
    @Volatile private var foreground = true
    private var hint: suspend (ChatMessageHint) -> Unit = {}
    private var presence: suspend (ChatPresenceHint) -> Unit = {}
    private var connected: suspend () -> Unit = {}
    private var captured: MobileSession? = null
    init { host.attachChatSink(this) }
    fun setForeground(allowed: Boolean) {
        foreground = allowed
        host.setChatForeground(allowed)
        if (!allowed) scope.launch { if (!foreground) invalidateOwned() }
    }
    fun invalidateAuthority(current: MobileSession?) {
        // Called on the same serial scope as connect/disconnect. Credential epochs
        // own sockets only; authoritative account/background changes own media.
        // The shared controller may already have rebound before this observer ran.
        // Never let an older observed credential change tear down that newer socket.
        if (current == null || captured != current) invalidateOwned()
    }
    private fun invalidateOwned() {
        epoch++
        job?.cancel(); job = null
        activeGeneration?.let(host::disconnectChat); activeGeneration = null
        captured = null
    }
    override suspend fun connect(onHint: suspend (ChatMessageHint) -> Unit) = connect(onHint, {}, {})
    override suspend fun connect(onHint: suspend (ChatMessageHint) -> Unit, onConnected: suspend () -> Unit) = connect(onHint, {}, onConnected)
    override suspend fun connect(onHint: suspend (ChatMessageHint) -> Unit,
        onPresence: suspend (ChatPresenceHint) -> Unit, onConnected: suspend () -> Unit) = withContext(scope.coroutineContext.minusKey(Job)) {
        if (!foreground) return@withContext
        val session = sessionProvider()?.takeIf { it.identity.applicationKey == "nqrb" } ?: return@withContext
        if (job?.isActive == true && captured == session) return@withContext
        invalidateOwned()
        captured = session; hint = onHint; presence = onPresence; connected = onConnected
        val ticket = epoch
        job = scope.launch {
            var failures = 0
            while (isActive && ticket == epoch && foreground && sessionProvider() == session) {
                if (activeGeneration == null) {
                    if (failures >= 3) break
                    if (failures > 0) delay(if (failures == 1) 1_000 else 3_000)
                    val attempt = ++generation
                    activeGeneration = attempt
                    val success = try {
                        withTimeout(7_000) {
                            suspendCancellableCoroutine<Boolean> { continuation ->
                                continuation.invokeOnCancellation { host.disconnectChat(attempt) }
                                host.connectChat(hubUrl, session.accessToken, attempt) { result ->
                                    val token = continuation.tryResume(result.status == NqrbIosNativeOperationStatus.Success)
                                    if (token != null) continuation.completeResume(token)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        if (cancelled !is TimeoutCancellationException) throw cancelled
                        false
                    } catch (_: Exception) { false }
                    if (ticket != epoch || !foreground || sessionProvider() != session) { host.disconnectChat(attempt); break }
                    if (!success || activeGeneration != attempt) {
                        host.disconnectChat(attempt); activeGeneration = null; failures++
                        continue
                    }
                    failures = 0
                    runCatching { connected() }
                }
                delay(1_000)
            }
            if (ticket == epoch) { activeGeneration?.let(host::disconnectChat); activeGeneration = null }
        }
    }
    override suspend fun disconnect() = withContext(scope.coroutineContext.minusKey(Job)) {
        invalidateOwned()
    }
    override suspend fun setPresence(conversationId: String, activity: ChatRealtimeActivity) = withContext(scope.coroutineContext.minusKey(Job)) {
        val current = activeGeneration ?: return@withContext
        if (!foreground || sessionProvider() != captured) return@withContext
        // Presence is ephemeral; failure cannot fail or replay a voice transfer.
        host.chatPresence(json.encodeToString(IosPresence(conversationId, activity.name.lowercase())), current) {}
    }
    override fun onChatClosed(generation: Long) {
        scope.launch { if (activeGeneration == generation) activeGeneration = null }
    }
    override fun onChatEvent(name: String, payloadJson: String, generation: Long) {
        val ticket = epoch
        if (!foreground) return
        scope.launch {
            if (ticket != epoch || activeGeneration != generation || !foreground || sessionProvider() != captured) return@launch
            runCatching {
                when (name) {
                    "chat_message" -> hint(json.decodeFromString(payloadJson))
                    "chat_presence" -> presence(json.decodeFromString(payloadJson))
                }
            }
        }
    }
    override fun onChatMediaEvent(name: String, payloadJson: String) = media.event(name, payloadJson)
}
