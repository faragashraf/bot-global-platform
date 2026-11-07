package com.botglobal.nqrb.app.ui

import com.botglobal.mobile.platform.chat.ChatMessage
import com.botglobal.mobile.platform.chat.ChatConversation
import com.botglobal.mobile.platform.chat.ChatPendingActivity
import com.botglobal.mobile.platform.chat.PendingChatText
import com.botglobal.mobile.platform.chat.ChatRealtimeActivity
import com.botglobal.mobile.platform.chat.ChatRealtimeActivityIndicator
import com.botglobal.mobile.platform.chat.ChatSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals

class NqrbChatUiTests {
    @Test
    fun receiptGlyphsPreserveDeliveredReadAndClockSemantics() {
        assertEquals(NqrbGlyph.DoubleCheck, chatMessageStatusGlyph(ChatMessageStatus.Delivered))
        assertEquals(NqrbGlyph.DoubleCheck, chatMessageStatusGlyph(ChatMessageStatus.Read))
        listOf(ChatMessageStatus.Pending, ChatMessageStatus.RetryPending, ChatMessageStatus.Failed).forEach {
            assertEquals(NqrbGlyph.Clock, chatMessageStatusGlyph(it))
        }
        assertEquals(null, chatMessageStatusGlyph(null))
        assertEquals(androidx.compose.ui.graphics.Color(0xFF5B7CFF), NqrbReadReceiptAccent)
    }

    @Test
    fun home_excludes_locally_blocked_members_even_when_failed_refresh_retains_online_directory() {
        val participant = com.botglobal.mobile.platform.calling.CallableParticipant(
            "member", "Peer", com.botglobal.mobile.platform.calling.CallingParticipantAvailability.Online,
            presenceObservedAtEpochMillis = 100_000,
        )
        val retained = com.botglobal.mobile.platform.calling.CallingDirectorySnapshot(
            com.botglobal.mobile.platform.calling.CallingDirectoryStatus.Ready, listOf(participant), refreshFailed = true,
        )
        val contacts = com.botglobal.nqrb.app.state.NqrbContactBookSnapshot(
            contactsState = com.botglobal.nqrb.app.state.NqrbContactBookLoadState.Ready,
            contacts = listOf(com.botglobal.nqrb.app.data.NqrbContact("member", "Peer")),
        )
        assertEquals(listOf(participant), privateCallingDirectory(retained, contacts).participants)
        val blocked = contacts.copy(blockedAccounts = listOf(com.botglobal.nqrb.app.data.NqrbBlockedAccount("member", "Peer")))
        assertEquals(emptyList(), privateCallingDirectory(retained, blocked).participants)
        assertEquals(NqrbPresenceState.Unavailable,
            nqrbPresencePresentation(nqrbStrings("en"), participant, blocked = true, nowEpochMillis = 100_000).state)
        assertEquals(true, shouldStartCallFromSwipe(81f, 80f))
        assertEquals(false, shouldStartCallFromSwipe(-81f, 80f))
    }

    @Test
    fun canonicalOutgoingTextShowsDeliveredUntilCounterpartReads() {
        val strings = nqrbChatStrings("en")
        val message = textMessage(sequence = 7)

        val delivered = chatMessageMetadata(
            mine = true,
            time = "2:31 PM",
            message = message,
            counterpartReadSequence = 6,
            strings = strings,
        )
        val read = chatMessageMetadata(
            mine = true,
            time = "2:31 PM",
            message = message,
            counterpartReadSequence = 7,
            strings = strings,
        )

        assertEquals(ChatMessageStatus.Delivered, delivered.status)
        assertEquals("Delivered", delivered.statusLabel)
        assertEquals(ChatMessageStatus.Read, read.status)
        assertEquals("Read", read.statusLabel)
    }

    @Test
    fun retryPendingOutgoingTextKeepsRetryStatus() {
        val metadata = chatMessageMetadata(
            mine = true,
            time = "2:31 PM",
            message = textMessage(sequence = 7).copy(deliveryState = "RetryPending"),
            counterpartReadSequence = 0,
            strings = nqrbChatStrings("en"),
        )

        assertEquals(ChatMessageStatus.RetryPending, metadata.status)
        assertEquals("Waiting to retry", metadata.statusLabel)
    }

    @Test
    fun latestMessageSequenceIncludesOutgoingMessagesToClearThreadUnreadState() {
        val rows = listOf(
            ChatThreadRow("mine", message = textMessage(sequence = 8).copy(senderSubjectId = "me")),
            ChatThreadRow("incoming-old", message = textMessage(sequence = 9).copy(senderSubjectId = "peer")),
            ChatThreadRow("incoming-new", message = textMessage(sequence = 10).copy(senderSubjectId = "peer")),
            ChatThreadRow("mine-new", message = textMessage(sequence = 11).copy(senderSubjectId = "me")),
        )

        assertEquals(11, latestMessageSequence(rows))
    }

    @Test
    fun replySwipeDirectionFollowsLayoutDirection() {
        assertEquals(true, shouldStartReplyFromSwipe(72f, 64f, isRtl = false))
        assertEquals(false, shouldStartReplyFromSwipe(-72f, 64f, isRtl = false))
        assertEquals(false, shouldStartReplyFromSwipe(40f, 64f, isRtl = false))
        assertEquals(true, shouldStartReplyFromSwipe(-72f, 64f, isRtl = true))
        assertEquals(false, shouldStartReplyFromSwipe(72f, 64f, isRtl = true))
        assertEquals(false, shouldStartReplyFromSwipe(-40f, 64f, isRtl = true))
    }

    @Test
    fun upwardVoiceDragLocksRecordingInsteadOfSendingOnRelease() {
        assertEquals(true, shouldLockVoiceRecordingFromDrag(-80f, 72f))
        assertEquals(false, shouldLockVoiceRecordingFromDrag(-40f, 72f))
        assertEquals(false, shouldLockVoiceRecordingFromDrag(80f, 72f))
    }

    @Test
    fun conversationThreadKeepsServerDisplayName() {
        val strings = nqrbChatStrings("en")
        val conversation = ChatConversation(
            conversationId = "conversation",
            counterpartSubjectId = "subject",
            counterpartReference = "saved-local-contact",
            counterpartDisplayName = "Ashraf Farag",
            lastSequence = 1,
            lastReadSequence = 1,
            updatedAtUtc = "2026-10-10T16:00:00Z",
        )

        assertEquals("Ashraf Farag", chatConversationDisplayName(conversation, strings))
        assertEquals("This person is currently unavailable", chatConversationDisplayName(conversation.copy(counterpartDisplayName = ""), strings))
    }

    @Test
    fun realtimeActivityLabelsFollowChatLanguage() {
        assertEquals("Typing…", chatRealtimeActivityLabel(ChatRealtimeActivity.Typing, nqrbChatStrings("en")))
        assertEquals("يسجل رسالة صوتية…", chatRealtimeActivityLabel(ChatRealtimeActivity.Recording, nqrbChatStrings("ar")))
        assertEquals(null, chatRealtimeActivityLabel(ChatRealtimeActivity.Idle, nqrbChatStrings("en")))
    }

    @Test
    fun list_message_preview_remains_independent_from_presence_or_realtime_status() {
        val strings = nqrbChatStrings("en")
        assertEquals("hello", chatConversationPreview(textMessage(sequence = 1), null, strings))
        assertEquals(
            "queued text",
            chatConversationPreview(
                null,
                ChatPendingActivity(text = PendingChatText("conversation", "client", "queued text")),
                strings,
            ),
        )
        assertEquals("Voice note", chatConversationPreview(textMessage(sequence = 2).copy(kind = "voice", text = null), null, strings))
    }

    @Test
    fun realtimeActivityLabelFollowsCounterpartReference() {
        val snapshot = ChatSnapshot(
            conversations = listOf(
                ChatConversation(
                    conversationId = "conversation-ashraf",
                    counterpartSubjectId = "subject-ashraf",
                    counterpartReference = "membership-ashraf",
                    counterpartDisplayName = "Ashraf",
                    lastSequence = 1,
                    lastReadSequence = 1,
                    updatedAtUtc = "2026-10-10T16:00:00Z",
                ),
                ChatConversation(
                    conversationId = "conversation-bero",
                    counterpartSubjectId = "subject-bero",
                    counterpartReference = "membership-bero",
                    counterpartDisplayName = "Bero",
                    lastSequence = 1,
                    lastReadSequence = 1,
                    updatedAtUtc = "2026-10-10T16:00:00Z",
                ),
            ),
            realtimeActivities = mapOf(
                "conversation-bero" to ChatRealtimeActivityIndicator(
                    conversationId = "conversation-bero",
                    subjectId = "subject-bero",
                    activity = ChatRealtimeActivity.Recording,
                    changedAtUtc = "2026-10-10T16:01:00Z",
                    expiresAtUtc = "2026-10-10T16:01:05Z",
                ),
            ),
        )

        assertEquals("Recording a voice note…", chatRealtimeActivityLabelForCounterpart(snapshot, "membership-bero", nqrbChatStrings("en")))
        assertEquals(null, chatRealtimeActivityLabelForCounterpart(snapshot, "membership-ashraf", nqrbChatStrings("en")))
    }

    private fun textMessage(sequence: Long) = ChatMessage(
        messageId = "message-$sequence",
        conversationId = "conversation",
        sequence = sequence,
        senderSubjectId = "sender",
        clientMessageId = "client-$sequence",
        kind = "text",
        text = "hello",
        deliveryState = "Delivered",
        createdAtUtc = "2026-10-10T11:31:00Z",
    )
}
