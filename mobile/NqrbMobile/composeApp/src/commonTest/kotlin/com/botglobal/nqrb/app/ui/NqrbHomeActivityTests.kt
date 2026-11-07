package com.botglobal.nqrb.app.ui

import com.botglobal.mobile.platform.calling.*
import com.botglobal.mobile.platform.chat.*
import com.botglobal.nqrb.app.data.NqrbBlockedAccount
import com.botglobal.nqrb.app.data.NqrbContact
import com.botglobal.nqrb.app.state.*
import kotlin.test.*
import kotlin.time.Instant

class NqrbHomeActivityTests {
    private val directory = CallingDirectorySnapshot(CallingDirectoryStatus.Ready,
        listOf(CallableParticipant("b", "Beta"), CallableParticipant("a", "Alpha"), CallableParticipant("c", "Gamma")))
    private val book = NqrbContactBookSnapshot(contactsState = NqrbContactBookLoadState.Ready,
        contacts = directory.participants.map { NqrbContact(it.membershipId, it.displayName) })
    private fun conversation(id: String, time: String) = ChatConversation("chat-$id", "subject-$id", id, id, 1, 0, updatedAtUtc = time)
    private fun call(id: String, time: String, key: String = id) = CallHistoryItem(key, "incoming", id, "completed", time, 20, 10,
        counterpartMembershipId = id)
    private fun rows(chat: ChatSnapshot = ChatSnapshot(), calls: List<CallHistoryItem> = emptyList(),
        filter: NqrbHomeFilter = NqrbHomeFilter.All, search: String = "") = nqrbHomeActivity(directory, book, chat, calls, filter, search)

    @Test fun messagesAndCallsUseLatestKnownInstantAndUnknownLast() {
        val chat = ChatSnapshot(conversations = listOf(conversation("a", "2026-11-06T09:00:00Z")))
        val rows = rows(chat, listOf(call("b", "2026-11-06T10:00:00Z")))
        assertEquals(listOf("b", "a", "c"), rows.map { it.participant.membershipId })
        assertTrue(rows.first().showCall)
        assertFalse(rows[1].showCall)
        assertNull(rows.last().timestamp)
    }

    @Test fun offsetsAreComparedAsInstantsInsteadOfText() {
        val rows = rows(calls = listOf(call("a", "2026-11-06T10:00:00+03:00"), call("b", "2026-11-06T08:00:00Z")))
        assertEquals("b", rows.first().participant.membershipId)
        assertEquals(Instant.parse("2026-11-06T07:00:00Z"), rows[1].timestamp)
    }

    @Test fun invalidTimesStayUnknownAndMembershipBreaksTies() {
        val calls = listOf(call("b", "invalid"), call("a", ""))
        assertEquals(listOf("a", "b", "c"), rows(calls = calls).map { it.participant.membershipId })
        assertEquals(rows(calls = calls).map { it.participant.membershipId },
            nqrbHomeActivity(directory.copy(participants = directory.participants.reversed()), book, ChatSnapshot(), calls).map { it.participant.membershipId })
    }

    @Test fun equalChatAndCallTimestampAlwaysUsesChatPreview() {
        val time = "2026-11-06T08:00:00Z"
        val row = rows(ChatSnapshot(conversations = listOf(conversation("a", time))), listOf(call("a", time))).first()
        assertFalse(row.showCall)
        assertNotNull(row.chat)
    }

    @Test fun duplicateCallsSelectMaximumPerCounterpartDeterministically() {
        val row = rows(calls = listOf(call("a", "2026-11-06T08:00:00Z", "old"),
            call("a", "2026-11-06T10:00:00Z", "b"), call("a", "2026-11-06T10:00:00Z", "a"))).first()
        assertEquals("b", row.call?.callId)
        assertEquals(3, rows(calls = listOf(call("a", "bad"), call("a", "bad"))).size)
    }

    @Test fun firstFiftyCallsAreTheOnlyCallCoverage() {
        val calls = (1..50).map { call("a", "2026-11-06T08:00:00Z", "call-$it") } + call("b", "2026-11-06T12:00:00Z")
        assertEquals("a", rows(calls = calls).first().participant.membershipId)
        assertNull(rows(calls = calls).first { it.participant.membershipId == "b" }.call)
    }

    @Test fun privateSavedUnblockedMembershipIsTheOnlySourceOfRows() {
        val privateBook = book.copy(contacts = book.contacts.filter { it.membershipId != "c" }, blockedAccounts = listOf(NqrbBlockedAccount("b", "Beta")))
        val calls = listOf(call("c", "2026-11-06T12:00:00Z"), call("b", "2026-11-06T11:00:00Z"), call("a", "2026-11-06T10:00:00Z").copy(isGuestCall = true))
        val result = nqrbHomeActivity(directory, privateBook, ChatSnapshot(), calls)
        assertEquals(listOf("a"), result.map { it.participant.membershipId })
        assertNull(result.single().call)
        assertTrue(nqrbHomeActivity(directory, privateBook.copy(contactsState = NqrbContactBookLoadState.Error), ChatSnapshot(), calls).isEmpty())
    }

    @Test fun localPendingTextUsesItsRealTimestampAndDoesNotReorderChat() {
        val chat = ChatSnapshot(account = ChatAccountScope("nqrb", "self"), conversations = listOf(conversation("a", "2026-11-06T08:00:00Z").copy(lastSequence = 0), conversation("b", "2026-11-06T09:00:00Z")),
            pendingTexts = listOf(PendingChatText("chat-a", "pending", "Draft", 10, "2026-11-06T11:00:00Z")))
        val canonical = chat.conversationActivity
        val result = rows(chat)
        assertEquals("a", result.first().participant.membershipId)
        assertEquals(Instant.parse("2026-11-06T11:00:00Z"), result.first().timestamp)
        assertEquals(canonical, chat.conversationActivity)
    }

    @Test fun pendingVoiceDoesNotInventNowForMissingTimestamp() {
        val chat = ChatSnapshot(account = ChatAccountScope("nqrb", "self"), conversations = listOf(conversation("a", "bad").copy(lastSequence = 0)),
            pendingVoices = listOf(PendingChatVoice("chat-a", "pending", "draft", 100, 5, enqueueOrdinal = 999)))
        assertNull(rows(chat).first { it.participant.membershipId == "a" }.timestamp)
        assertNotNull(rows(chat).first { it.participant.membershipId == "a" }.chat?.pending?.voice)
    }

    @Test fun filtersHaveSeparateRecencyAndSearchUsesLocalNickname() {
        val chat = ChatSnapshot(conversations = listOf(conversation("a", "2026-11-06T08:00:00Z"), conversation("b", "2026-11-06T09:00:00Z")))
        val calls = listOf(call("a", "2026-11-06T10:00:00Z"))
        assertEquals(listOf("b", "a"), rows(chat, calls, NqrbHomeFilter.Chats).map { it.participant.membershipId })
        assertEquals(listOf("a"), rows(chat, calls, NqrbHomeFilter.Calls).map { it.participant.membershipId })
        assertEquals(listOf("a"), rows(chat, calls, search = " ALP ").map { it.participant.membershipId })
        val nicknamed = book.copy(contacts = book.contacts.map { if (it.membershipId == "a") it.copy(nickname = "Family") else it })
        assertEquals("a", nqrbHomeActivity(directory, nicknamed, chat, calls, search = "family").single().participant.membershipId)
    }
}
