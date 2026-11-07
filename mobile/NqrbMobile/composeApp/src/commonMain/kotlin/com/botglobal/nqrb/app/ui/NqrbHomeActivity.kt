package com.botglobal.nqrb.app.ui

import com.botglobal.mobile.platform.calling.CallHistoryItem
import com.botglobal.mobile.platform.calling.CallableParticipant
import com.botglobal.mobile.platform.calling.CallingDirectorySnapshot
import com.botglobal.mobile.platform.chat.ChatConversationActivity
import com.botglobal.mobile.platform.chat.ChatSnapshot
import com.botglobal.nqrb.app.state.NqrbContactBookSnapshot
import kotlin.time.Instant

internal enum class NqrbHomeFilter { All, Chats, Calls }

internal data class NqrbHomeActivityRow(
    val participant: CallableParticipant,
    val displayName: String,
    val chat: ChatConversationActivity?,
    val call: CallHistoryItem?,
    val timestamp: Instant?,
    val showCall: Boolean,
)

private fun activityInstant(value: String?): Instant? = value?.let { runCatching { Instant.parse(it) }.getOrNull() }

/** Independent from canonical chat ordering. Unknown recency stays unknown, especially for local drafts. */
internal fun nqrbHomeActivity(
    directory: CallingDirectorySnapshot,
    book: NqrbContactBookSnapshot,
    chat: ChatSnapshot,
    calls: List<CallHistoryItem>,
    filter: NqrbHomeFilter = NqrbHomeFilter.All,
    search: String = "",
): List<NqrbHomeActivityRow> {
    val activities = chat.conversationActivity.groupBy { it.conversation.counterpartReference }
    val recentCalls = calls.take(50).filter { !it.isGuestCall && !it.counterpartMembershipId.isNullOrBlank() }
        .groupBy { it.counterpartMembershipId }
    fun chatTime(row: ChatConversationActivity): Instant? = listOfNotNull(
        activityInstant(row.conversation.updatedAtUtc), activityInstant(row.latestMessage?.createdAtUtc),
        activityInstant(row.pending?.createdAtUtc),
    ).maxOrNull()
    return privateCallingDirectory(directory, book).participants.distinctBy { it.membershipId }.mapNotNull { participant ->
        val name = privateContactDisplayName(book, participant.membershipId, participant.displayName)
        if (!name.contains(search.trim(), ignoreCase = true) && !participant.displayName.contains(search.trim(), ignoreCase = true)) return@mapNotNull null
        val message = activities[participant.membershipId]?.maxWithOrNull(
            compareBy<ChatConversationActivity> { chatTime(it) }.thenBy { it.activityOrdinal }.thenBy { it.conversation.conversationId },
        )
        val call = recentCalls[participant.membershipId]?.maxWithOrNull(
            compareBy<CallHistoryItem> { activityInstant(it.startedAtUtc) }.thenBy { it.callId },
        )
        if (filter == NqrbHomeFilter.Chats && message == null || filter == NqrbHomeFilter.Calls && call == null) return@mapNotNull null
        val messageTime = message?.let(::chatTime)
        val callTime = call?.let { activityInstant(it.startedAtUtc) }
        val showCall = when (filter) {
            NqrbHomeFilter.Calls -> true
            NqrbHomeFilter.Chats -> false
            NqrbHomeFilter.All -> callTime != null && (messageTime == null || callTime > messageTime) || call != null && message == null
        }
        val time = when (filter) {
            NqrbHomeFilter.Chats -> messageTime
            NqrbHomeFilter.Calls -> callTime
            NqrbHomeFilter.All -> listOfNotNull(messageTime, callTime).maxOrNull()
        }
        NqrbHomeActivityRow(participant, name, message, call, time, showCall)
    }.sortedWith(compareByDescending<NqrbHomeActivityRow> { it.timestamp }.thenBy { it.participant.membershipId })
}
