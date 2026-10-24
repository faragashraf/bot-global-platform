package com.botglobal.nqrb.app.state

import com.botglobal.mobile.platform.chat.ChatAccountScope
import com.botglobal.mobile.platform.chat.ChatRealtimeActivity
import com.botglobal.mobile.platform.chat.ChatSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class NqrbChatActivityPublisherTests {
    private val account = ChatAccountScope("nqrb", "subject")
    private val binding = NqrbChatActivityBinding(account, 7, "thread")

    @Test
    fun recordingWinsWhenDelayedTypingIdleCompletesLate() = runTest {
        val snapshot = snapshot(binding)
        val events = mutableListOf<ChatRealtimeActivity>()
        val idleStarted = CompletableDeferred<Unit>()
        val releaseIdle = CompletableDeferred<Unit>()
        var delayIdle = false
        val publisher = NqrbChatActivityPublisher(backgroundScope, { snapshot }) { _, activity ->
            if (delayIdle && activity == ChatRealtimeActivity.Idle) {
                idleStarted.complete(Unit)
                releaseIdle.await()
            }
            events += activity
        }

        publisher.bind(binding)
        publisher.setTyping(binding, true)
        runCurrent()
        assertEquals(listOf(ChatRealtimeActivity.Typing), events)

        delayIdle = true
        publisher.setTyping(binding, false)
        runCurrent()
        idleStarted.await()
        publisher.startRecording(binding)
        runCurrent()
        releaseIdle.complete(Unit)
        runCurrent()

        assertEquals(
            listOf(ChatRealtimeActivity.Typing, ChatRealtimeActivity.Idle, ChatRealtimeActivity.Recording),
            events,
        )
    }

    @Test
    fun recordingRenewsBeforeLeaseExpiryAndStopsWithoutAnotherRefresh() = runTest {
        val events = mutableListOf<ChatRealtimeActivity>()
        val publisher = NqrbChatActivityPublisher(backgroundScope, { snapshot(binding) }) { _, activity ->
            events += activity
        }

        publisher.bind(binding)
        publisher.startRecording(binding)
        runCurrent()
        assertEquals(1, events.count { it == ChatRealtimeActivity.Recording })
        advanceTimeBy(3_000)
        publisher.setTyping(binding, true)
        runCurrent()
        assertEquals(1, events.count { it == ChatRealtimeActivity.Recording })
        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, events.count { it == ChatRealtimeActivity.Recording })
        advanceTimeBy(2_500)
        publisher.setTyping(binding, false)
        runCurrent()
        assertEquals(2, events.count { it == ChatRealtimeActivity.Recording })
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, events.count { it == ChatRealtimeActivity.Recording })
        advanceTimeBy(3_500)
        runCurrent()
        assertEquals(4, events.count { it == ChatRealtimeActivity.Recording })

        publisher.stopRecording()
        runCurrent()
        assertEquals(ChatRealtimeActivity.Idle, events.last())
        val stoppedCount = events.size
        advanceTimeBy(7_000)
        runCurrent()
        assertEquals(stoppedCount, events.size)
    }

    @Test
    fun conversationAndAccountTransitionsClearOldBindingAndRejectStaleIntent() = runTest {
        var current = snapshot(binding)
        val events = mutableListOf<Pair<NqrbChatActivityBinding, ChatRealtimeActivity>>()
        val publisher = NqrbChatActivityPublisher(backgroundScope, { current }) { target, activity ->
            events += target to activity
        }

        publisher.bind(binding)
        publisher.startRecording(binding)
        runCurrent()

        val nextConversation = binding.copy(conversationId = "next-thread")
        current = current.copy(selectedConversationId = nextConversation.conversationId)
        publisher.bind(nextConversation)
        publisher.startRecording(nextConversation)
        runCurrent()
        assertEquals(binding to ChatRealtimeActivity.Idle, events[1])
        assertEquals(nextConversation to ChatRealtimeActivity.Recording, events[2])

        val release = async { publisher.releaseAndAwait() }
        runCurrent()
        release.await()
        val nextAccount = ChatAccountScope("nqrb", "other-subject")
        current = ChatSnapshot(account = nextAccount, accountGeneration = 8, selectedConversationId = "other-thread")
        publisher.setTyping(nextConversation, true)
        val replacement = NqrbChatActivityBinding(nextAccount, 8, "other-thread")
        publisher.bind(replacement)
        publisher.setTyping(replacement, true)
        runCurrent()

        assertEquals(nextConversation to ChatRealtimeActivity.Idle, events[3])
        assertEquals(replacement to ChatRealtimeActivity.Typing, events[4])
        assertEquals(5, events.size)
    }

    @Test
    fun wireCancellationIsPropagatedToAwaitedCleanup() = runTest {
        val publisher = NqrbChatActivityPublisher(backgroundScope, { snapshot(binding) }) { _, _ ->
            throw CancellationException("synthetic wire cancellation")
        }

        publisher.bind(binding)
        publisher.startRecording(binding)
        runCurrent()

        val release = async { runCatching { publisher.releaseAndAwait() }.exceptionOrNull() }
        runCurrent()
        val failure = release.await()
        assertIs<CancellationException>(failure)
    }

    private fun snapshot(value: NqrbChatActivityBinding) = ChatSnapshot(
        account = value.account,
        accountGeneration = value.accountGeneration,
        selectedConversationId = value.conversationId,
    )
}
