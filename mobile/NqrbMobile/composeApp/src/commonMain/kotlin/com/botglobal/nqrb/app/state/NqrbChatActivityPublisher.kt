package com.botglobal.nqrb.app.state

import com.botglobal.mobile.platform.chat.ChatAccountScope
import com.botglobal.mobile.platform.chat.ChatRealtimeActivity
import com.botglobal.mobile.platform.chat.ChatSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class NqrbChatActivityBinding(
    val account: ChatAccountScope,
    val accountGeneration: Long,
    val conversationId: String,
)

internal class NqrbChatActivityPublisher(
    scope: CoroutineScope,
    private val currentSnapshot: () -> ChatSnapshot,
    private val refreshIntervalMillis: Long = RecordingRefreshIntervalMillis,
    private val publish: suspend (NqrbChatActivityBinding, ChatRealtimeActivity) -> Unit,
) {
    private data class Intent(
        val binding: NqrbChatActivityBinding? = null,
        val typing: Boolean = false,
        val recording: Boolean = false,
        val revision: Long = 0,
    ) {
        val activity: ChatRealtimeActivity
            get() = when {
                recording -> ChatRealtimeActivity.Recording
                typing -> ChatRealtimeActivity.Typing
                else -> ChatRealtimeActivity.Idle
            }
    }

    private data class Published(
        val binding: NqrbChatActivityBinding,
        val activity: ChatRealtimeActivity,
    )

    private data class Command(
        val completion: CompletableDeferred<Unit>? = null,
        val forceRecordingRefresh: Boolean = false,
    )

    private val scope = scope
    private val intent = MutableStateFlow(Intent())
    private val commands = Channel<Command>(Channel.UNLIMITED)

    init {
        require(refreshIntervalMillis in 1..MaximumRecordingRefreshIntervalMillis)
        scope.launch { publishLoop() }
    }

    fun bind(binding: NqrbChatActivityBinding) {
        updateIntent { previous ->
            if (previous.binding == binding) previous
            else Intent(binding = binding, revision = previous.revision + 1)
        }
    }

    fun setTyping(binding: NqrbChatActivityBinding, active: Boolean) {
        updateIntent { previous ->
            if (previous.binding != binding || previous.typing == active) previous
            else previous.copy(typing = active, revision = previous.revision + 1)
        }
    }

    fun startRecording(binding: NqrbChatActivityBinding) {
        updateIntent { previous ->
            if (previous.binding == binding && previous.recording) previous
            else Intent(
                binding = binding,
                typing = previous.typing.takeIf { previous.binding == binding } ?: false,
                recording = true,
                revision = previous.revision + 1,
            )
        }
    }

    fun stopRecording() {
        updateIntent { previous ->
            if (!previous.recording) previous
            else previous.copy(recording = false, revision = previous.revision + 1)
        }
    }

    fun release() {
        updateIntent { previous ->
            if (previous.binding == null) previous
            else Intent(revision = previous.revision + 1)
        }
    }

    suspend fun releaseAndAwait() {
        mutateIntent { previous ->
            if (previous.binding == null) previous
            else Intent(revision = previous.revision + 1)
        }
        CompletableDeferred<Unit>().also { completion ->
            commands.send(Command(completion))
            completion.await()
        }
    }

    private fun updateIntent(transform: (Intent) -> Intent) {
        if (mutateIntent(transform)) commands.trySend(Command())
    }

    private fun mutateIntent(transform: (Intent) -> Intent): Boolean {
        while (true) {
            val previous = intent.value
            val next = transform(previous)
            if (next == previous) return false
            if (intent.compareAndSet(previous, next)) return true
        }
    }

    private suspend fun publishLoop() {
        var published: Published? = null
        var refreshJob: Job? = null
        var activeCommand: Command? = null
        try {
            while (kotlin.coroutines.coroutineContext.isActive) {
                val command = commands.receive().also { activeCommand = it }
                val previous = published
                published = reconcile(
                    published = published,
                    forceRecordingRefresh = command.forceRecordingRefresh,
                )
                val target = intent.value
                val recordingIsCurrent = published?.activity == ChatRealtimeActivity.Recording &&
                    target.binding == published.binding && target.recording
                if (!recordingIsCurrent) {
                    refreshJob?.cancel()
                    refreshJob = null
                } else if (refreshJob?.isActive != true || published != previous || command.forceRecordingRefresh) {
                    refreshJob?.cancel()
                    refreshJob = scope.launch {
                        delay(refreshIntervalMillis)
                        commands.send(Command(forceRecordingRefresh = true))
                    }
                }
                command.completion?.complete(Unit)
                activeCommand = null
            }
        } catch (cancelled: CancellationException) {
            activeCommand?.completion?.completeExceptionally(cancelled)
            commands.close(cancelled)
            while (true) {
                val pending = commands.tryReceive().getOrNull() ?: break
                pending.completion?.completeExceptionally(cancelled)
            }
            throw cancelled
        } finally {
            refreshJob?.cancel()
        }
    }

    private suspend fun reconcile(
        published: Published?,
        forceRecordingRefresh: Boolean,
    ): Published? {
        var currentPublished = published
        val target = intent.value
        if (currentPublished != null && currentPublished.binding != target.binding) {
            if (accountIsCurrent(currentPublished.binding)) {
                publishSafely(currentPublished.binding, ChatRealtimeActivity.Idle)
            }
            currentPublished = null
        }
        val binding = target.binding ?: return currentPublished
        if (!conversationIsCurrent(binding)) return currentPublished
        val shouldPublish = currentPublished?.binding != binding ||
            currentPublished.activity != target.activity ||
            forceRecordingRefresh && target.activity == ChatRealtimeActivity.Recording
        if (!shouldPublish) return currentPublished
        publishSafely(binding, target.activity)
        return Published(binding, target.activity)
    }

    private suspend fun publishSafely(
        binding: NqrbChatActivityBinding,
        activity: ChatRealtimeActivity,
    ) {
        try {
            publish(binding, activity)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Activity is ephemeral. The next intent change or recording refresh retries it.
        }
    }

    private fun accountIsCurrent(binding: NqrbChatActivityBinding): Boolean {
        val snapshot = currentSnapshot()
        return snapshot.account == binding.account && snapshot.accountGeneration == binding.accountGeneration
    }

    private fun conversationIsCurrent(binding: NqrbChatActivityBinding): Boolean {
        val snapshot = currentSnapshot()
        return snapshot.account == binding.account &&
            snapshot.accountGeneration == binding.accountGeneration &&
            snapshot.selectedConversationId == binding.conversationId
    }

    internal companion object {
        const val RecordingRefreshIntervalMillis = 3_500L
        private const val MaximumRecordingRefreshIntervalMillis = 4_000L
    }
}
