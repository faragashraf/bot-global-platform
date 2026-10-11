package com.botglobal.nqrb.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import com.botglobal.mobile.platform.calling.CallDeliveryState
import com.botglobal.mobile.platform.calling.CallDirection
import com.botglobal.mobile.platform.calling.CallSessionSnapshot
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.mobile.platform.calling.CallableParticipant
import com.botglobal.mobile.platform.calling.CallingParticipantAvailability
import com.botglobal.mobile.platform.calling.CallingDirectorySnapshot
import com.botglobal.mobile.platform.chat.ChatConversation
import com.botglobal.mobile.platform.presence.PresenceEvidence

data class NqrbCallPresentation(
    val status: String,
    val announcePolitely: Boolean = true,
    val terminal: Boolean = false,
)

enum class NqrbPresenceState { Online, Reachable, Unavailable, Unverified }

data class NqrbPresencePresentation(
    val label: String,
    val state: NqrbPresenceState,
) {
    val isOnline: Boolean get() = state == NqrbPresenceState.Online
}

fun nqrbCallPresentation(strings: NqrbStrings, call: CallSessionSnapshot): NqrbCallPresentation {
    val wasPresentedOrAnswered = call.delivery?.wasPresented == true ||
        call.delivery?.state in setOf(CallDeliveryState.Presented, CallDeliveryState.Answered)
    val wasConnected = call.activeSinceEpochMillis != null || call.networkUsage.connectedAtEpochMillis != null
    val status = when {
        call.state == CallState.Active -> strings.activeCall
        call.state == CallState.Reconnecting -> strings.reconnecting
        call.state == CallState.Answering -> strings.connecting
        call.direction == CallDirection.Incoming && call.state == CallState.Ringing -> strings.incomingCall
        call.direction == CallDirection.Incoming && call.state == CallState.Connecting -> strings.connecting
        call.state == CallState.Preparing -> strings.checkingAvailability
        call.delivery?.state == CallDeliveryState.Answered && call.state in setOf(CallState.Connecting, CallState.Ringing) ->
            strings.connecting
        call.direction == CallDirection.Outgoing && call.state in setOf(CallState.Connecting, CallState.Ringing) ->
            if (wasPresentedOrAnswered) {
                strings.waitingAfterReceipt
            } else strings.tryingToReach
        call.state == CallState.Ending -> strings.endingCall
        call.state in setOf(CallState.Missed, CallState.Expired) || call.terminationReason == com.botglobal.mobile.platform.calling.CallTerminationReason.Missed ->
            if (wasPresentedOrAnswered) {
                strings.noAnswer
            } else strings.unableToReach
        call.direction == CallDirection.Outgoing && call.state == CallState.Ended && !wasPresentedOrAnswered && !wasConnected ->
            strings.unableToReach
        call.state == CallState.Failed && call.error == "call_peer_unavailable" -> strings.callUnavailable
        call.state == CallState.Failed -> strings.callFailed
        call.state in setOf(CallState.Rejected, CallState.Cancelled, CallState.Ended) -> strings.callEnded
        else -> if (call.state in setOf(CallState.Missed, CallState.Expired, CallState.Failed)) {
            strings.callEnded
        } else {
            strings.connecting
        }
    }
    return NqrbCallPresentation(
        status = status,
        terminal = call.state in setOf(
            CallState.Rejected,
            CallState.Cancelled,
            CallState.Missed,
            CallState.Expired,
            CallState.Ended,
            CallState.Failed,
        ),
    )
}

fun nqrbDirectoryAvailability(
    strings: NqrbStrings,
    participant: CallableParticipant,
    nowEpochMillis: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
): String = nqrbPresencePresentation(strings, participant, nowEpochMillis = nowEpochMillis).label

fun nqrbDirectoryAvailabilityOrNull(
    strings: NqrbStrings,
    participant: CallableParticipant,
    nowEpochMillis: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
): String? {
    val presentation = nqrbPresencePresentation(strings, participant, nowEpochMillis = nowEpochMillis)
    return presentation.label.takeUnless { presentation.state == NqrbPresenceState.Unverified }
}

fun nqrbPresencePresentation(
    strings: NqrbStrings,
    participant: CallableParticipant?,
    blocked: Boolean = false,
    nowEpochMillis: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
): NqrbPresencePresentation {
    if (blocked) return NqrbPresencePresentation(strings.currentlyUnavailable, NqrbPresenceState.Unavailable)
    if (participant == null) return NqrbPresencePresentation(strings.availabilityUnverified, NqrbPresenceState.Unverified)
    val observedAt = participant.presenceObservedAtEpochMillis
    val fresh = observedAt != null && observedAt > nowEpochMillis - 40_000 && observedAt <= nowEpochMillis + 5_000
    return when {
        fresh && participant.presenceEvidence == PresenceEvidence.Disconnected && participant.presenceFullyCovered == true ->
            NqrbPresencePresentation(strings.currentlyUnavailable, NqrbPresenceState.Unavailable)
        fresh && participant.presenceEvidence == PresenceEvidence.Connected ->
            NqrbPresencePresentation(strings.onlineNow, NqrbPresenceState.Online)
        fresh && participant.presenceEvidence == PresenceEvidence.Unknown &&
            participant.availability == CallingParticipantAvailability.Online ->
            NqrbPresencePresentation(strings.onlineNow, NqrbPresenceState.Online)
        participant.availability == CallingParticipantAvailability.Reachable ->
            NqrbPresencePresentation(strings.availableForCalls, NqrbPresenceState.Reachable)
        else -> NqrbPresencePresentation(strings.availabilityUnverified, NqrbPresenceState.Unverified)
    }
}

/** One deadline-driven clock per surface, not a ticker per contact. Cached failures never renew it. */
@Composable
internal fun rememberNqrbPresenceTime(participants: List<CallableParticipant>): Long {
    val now = produceState(kotlin.time.Clock.System.now().toEpochMilliseconds(), participants) {
        value = kotlin.time.Clock.System.now().toEpochMilliseconds()
        while (true) {
            val deadline = nextNqrbPresenceDeadline(participants, value) ?: break
            delay((deadline - value).coerceAtLeast(1))
            value = kotlin.time.Clock.System.now().toEpochMilliseconds()
        }
    }
    return maxOf(now.value, kotlin.time.Clock.System.now().toEpochMilliseconds())
}

internal fun nextNqrbPresenceDeadline(participants: List<CallableParticipant>, now: Long): Long? =
    participants.mapNotNull { it.presenceObservedAtEpochMillis }.flatMap { observed ->
        listOf(observed - 5_000, observed + 40_000)
    }.filter { it > now }.minOrNull()

fun nqrbConversationPresence(
    strings: NqrbStrings,
    conversation: ChatConversation?,
    directory: CallingDirectorySnapshot,
    blockedMembershipIds: Set<String>,
    nowEpochMillis: Long = kotlin.time.Clock.System.now().toEpochMilliseconds(),
): NqrbPresencePresentation {
    val membershipId = conversation?.counterpartReference?.takeIf(String::isNotBlank)
        ?: return nqrbPresencePresentation(strings, null, nowEpochMillis = nowEpochMillis)
    return nqrbPresencePresentation(
        strings = strings,
        participant = directory.participants.singleOrNull { it.membershipId == membershipId },
        blocked = membershipId in blockedMembershipIds,
        nowEpochMillis = nowEpochMillis,
    )
}
