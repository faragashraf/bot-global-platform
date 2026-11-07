package com.botglobal.nqrb.app.state

import com.botglobal.mobile.platform.appearance.AppearanceController
import com.botglobal.mobile.platform.calling.CallParticipant
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallAudioRoute
import com.botglobal.mobile.platform.calling.CallDirection
import com.botglobal.mobile.platform.calling.CallSessionSnapshot
import com.botglobal.mobile.platform.calling.CallState
import com.botglobal.mobile.platform.calling.CallableParticipant
import com.botglobal.mobile.platform.calling.CallingDirectoryController
import com.botglobal.mobile.platform.calling.CallingDirectorySnapshot
import com.botglobal.mobile.platform.calling.CallingDirectoryStatus
import com.botglobal.mobile.platform.calling.CallingParticipantAvailability
import com.botglobal.mobile.platform.calling.CallSessionController
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.calling.CallActivityController
import com.botglobal.mobile.platform.calling.CallHistoryFilter
import com.botglobal.mobile.platform.calling.FinalCallUsage
import com.botglobal.mobile.platform.calling.UnavailableCallActivityGateway
import com.botglobal.mobile.platform.calling.OutgoingCallRequest
import com.botglobal.mobile.platform.calling.UnavailableCallPlatformLifecycle
import com.botglobal.mobile.platform.calling.UnavailableCallingDirectory
import com.botglobal.mobile.platform.device.UnavailablePermissionController
import com.botglobal.mobile.platform.device.PermissionController
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.device.PermissionState
import com.botglobal.mobile.platform.identity.FederatedAuthenticationState
import com.botglobal.mobile.platform.identity.FederatedIdentityController
import com.botglobal.mobile.platform.identity.FederatedIdentityProvider
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.UnavailableFederatedCredentialProvider
import com.botglobal.mobile.platform.identity.UnavailableFederatedIdentityGateway
import com.botglobal.mobile.platform.localization.LocaleController
import com.botglobal.mobile.platform.navigation.BackStackNavigator
import com.botglobal.mobile.platform.notifications.PushRegistrationLifecycle
import com.botglobal.mobile.platform.notifications.UnavailablePushRegistrationLifecycle
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import com.botglobal.mobile.platform.notifications.InMemoryNotificationInbox
import com.botglobal.mobile.platform.notifications.NotificationInbox
import com.botglobal.mobile.platform.update.UpdateMode
import com.botglobal.mobile.platform.update.UpdatePolicyEngine
import com.botglobal.mobile.platform.reviews.ReviewCoordinator
import com.botglobal.mobile.platform.reviews.ReviewAttemptResult
import com.botglobal.mobile.platform.reviews.ReviewTrigger
import com.botglobal.nqrb.app.data.NqrbAccountDeletionGateway
import com.botglobal.nqrb.app.data.NqrbAccountDeletionOutcome
import com.botglobal.nqrb.app.data.UnavailableNqrbAccountDeletionGateway
import com.botglobal.nqrb.app.data.NqrbAccountProfile
import com.botglobal.nqrb.app.data.NqrbAccountProfileGateway
import com.botglobal.nqrb.app.data.NqrbAccountProfileResult
import com.botglobal.nqrb.app.data.UnavailableNqrbAccountProfileGateway
import com.botglobal.nqrb.app.data.AllowCurrentNqrbUpdatePolicyGateway
import com.botglobal.nqrb.app.data.NqrbUpdatePolicyGateway
import com.botglobal.mobile.platform.voice.ManagedVoiceRoomController
import com.botglobal.mobile.platform.voice.VoiceIceConfiguration
import com.botglobal.mobile.platform.voice.VoiceJoinResult
import com.botglobal.mobile.platform.voice.VoiceMediaPeerFactory
import com.botglobal.mobile.platform.voice.VoiceSignalingTransport
import com.botglobal.mobile.platform.chat.ChatController
import com.botglobal.mobile.platform.chat.ChatConversation
import com.botglobal.mobile.platform.chat.ChatSnapshot
import com.botglobal.mobile.platform.chat.ChatVoiceDraft
import com.botglobal.mobile.platform.chat.ChatVoicePlayer
import com.botglobal.mobile.platform.chat.ChatVoiceRecorder
import com.botglobal.mobile.platform.chat.ChatMessage
import com.botglobal.mobile.platform.chat.ChatRealtimeActivity
import com.botglobal.mobile.platform.chat.timeline
import com.botglobal.mobile.platform.chat.UnavailableChatVoicePlayer
import com.botglobal.mobile.platform.chat.UnavailableChatVoiceRecorder
import com.botglobal.mobile.platform.preferences.InMemoryPreferenceStore
import com.botglobal.mobile.platform.preferences.PreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import com.botglobal.nqrb.app.data.NqrbSessionAvailability
import com.botglobal.nqrb.app.data.NqrbSessionAvailabilitySource
import com.botglobal.nqrb.app.data.chatIdentityKey
import com.botglobal.mobile.platform.chat.ChatPlaybackPhase
import com.botglobal.mobile.platform.chat.PendingChatVoice
import com.botglobal.mobile.platform.chat.ChatVoiceFailure
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

enum class NqrbDestination {
    SignIn,
    RequiredUpdate,
    Home,
    History,
    Notifications,
    People,
    Profile,
    Settings,
    Chats,
    ChatThread,
}

enum class NqrbChatRecordingState { Idle, NeedsPermission, NeedsStorageDisclosure, Recording, Finalizing, Sending, Preview, AutoStoppedPreview, Unavailable, ActiveCall, CallInterrupted, BackgroundInterrupted, AudioInterrupted, PermissionDenied, PermissionPermanentlyDenied, PlaybackUnavailable, StorageUnavailable }

private enum class ChatRecordingIntentPhase { Starting, Recording }

private data class ChatRecordingIntent(
    val generation: Long = 0,
    val binding: NqrbChatActivityBinding? = null,
    val phase: ChatRecordingIntentPhase? = null,
)

data class NqrbChatVoicePlaybackState(
    val conversationId: String,
    val title: String,
    val key: String,
    val durationMilliseconds: Int,
    val queuePosition: Int,
    val queueTotal: Int,
)

sealed interface NqrbDirectChatEntryState {
    data object Idle : NqrbDirectChatEntryState
    data class Opening(val membershipReference: String) : NqrbDirectChatEntryState
    data class Failed(val membershipReference: String) : NqrbDirectChatEntryState
}

enum class NqrbChatCallUnavailableReason { SignedOut, StaleAccount, Unknown, Self, Blocked, Offline }

data class NqrbChatCallTarget(
    val participant: CallableParticipant? = null,
    val unavailableReason: NqrbChatCallUnavailableReason? = null,
) {
    val enabled: Boolean get() = participant != null && unavailableReason == null
}

internal fun resolveNqrbChatCallTarget(
    conversation: ChatConversation?,
    currentMembershipId: String?,
    hasCurrentChatAccount: Boolean,
    directory: CallingDirectorySnapshot,
    blockedMembershipIds: Set<String>,
    allowServerPrecheckedAttempt: Boolean = false,
): NqrbChatCallTarget {
    if (currentMembershipId.isNullOrBlank()) return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.SignedOut)
    if (!hasCurrentChatAccount) return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.StaleAccount)
    val reference = conversation?.counterpartReference?.takeIf(String::isNotBlank)
        ?: return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.Unknown)
    if (reference == currentMembershipId) return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.Self)
    if (reference in blockedMembershipIds) return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.Blocked)
    if (directory.status != CallingDirectoryStatus.Ready) {
        return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.Unknown)
    }
    val participant = directory.participants.singleOrNull { it.membershipId == reference }
        ?: return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.Unknown)
    if (!allowServerPrecheckedAttempt && participant.availability == CallingParticipantAvailability.Offline) {
        return NqrbChatCallTarget(unavailableReason = NqrbChatCallUnavailableReason.Offline)
    }
    return NqrbChatCallTarget(participant = participant)
}

enum class NqrbStartupState { RestoringSession, Ready }

enum class NqrbAccountActionState {
    Idle,
    SigningOut,
    Deleting,
    SignOutFailed,
    DeletionFailed,
}

sealed interface NqrbAccountProfileState {
    data object Hidden : NqrbAccountProfileState
    data object Loading : NqrbAccountProfileState
    data class Available(val profile: NqrbAccountProfile) : NqrbAccountProfileState
    data object Failed : NqrbAccountProfileState
}

fun interface NqrbLocalAccountDataCleaner {
    suspend fun clear()
}

private object UnavailableNqrbLocalAccountDataCleaner : NqrbLocalAccountDataCleaner {
    override suspend fun clear() = Unit
}

class NqrbAppState(
    val identity: FederatedIdentityController = FederatedIdentityController(
        UnavailableFederatedCredentialProvider,
        UnavailableFederatedIdentityGateway,
    ),
    val locale: LocaleController = LocaleController(DEFAULT_LANGUAGE),
    val appearance: AppearanceController = AppearanceController(),
    val ringtone: NqrbRingtoneSettings = NqrbRingtoneSettings(),
    val navigation: BackStackNavigator<NqrbDestination> = BackStackNavigator(NqrbDestination.SignIn),
    val calling: CallSessionController = unavailableCalling(),
    val callingDirectory: CallingDirectoryController = CallingDirectoryController(
        UnavailableCallingDirectory,
    ),
    val contactBook: NqrbContactBookController = NqrbContactBookController(),
    val callActivity: CallActivityController = CallActivityController(UnavailableCallActivityGateway),
    val homeCallActivity: NqrbHomeCallActivity = NqrbHomeCallActivity(),
    val chat: ChatController = ChatController(),
    val chatVoiceRecorder: ChatVoiceRecorder = UnavailableChatVoiceRecorder,
    val chatVoicePlayer: ChatVoicePlayer = UnavailableChatVoicePlayer,
    val notificationInbox: NotificationInbox = InMemoryNotificationInbox(),
    private val push: PushRegistrationLifecycle = UnavailablePushRegistrationLifecycle,
    private val accountDeletion: NqrbAccountDeletionGateway = UnavailableNqrbAccountDeletionGateway,
    private val accountProfile: NqrbAccountProfileGateway = UnavailableNqrbAccountProfileGateway,
    private val sessionAvailability: NqrbSessionAvailabilitySource? = accountProfile as? NqrbSessionAvailabilitySource,
    private val localAccountDataCleaner: NqrbLocalAccountDataCleaner = UnavailableNqrbLocalAccountDataCleaner,
    private val permissions: PermissionController = UnavailablePermissionController,
    private val openMicrophoneSettings: () -> Unit = {},
    private val reviews: ReviewCoordinator? = null,
    private val updatePolicy: NqrbUpdatePolicyGateway = AllowCurrentNqrbUpdatePolicyGateway,
    private val chatPreferences: PreferenceStore = InMemoryPreferenceStore(),
    private val currentVersion: String = "0.0.0",
    private val platform: String = "android",
    private val callActionScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onBeforeAccountTeardown: () -> Unit = {},
    private val onAcceptIncomingCall: suspend (CallId, com.botglobal.mobile.platform.calling.CallOwner, () -> Boolean) -> Unit = { _, owner, current ->
        if (permissions.state(PermissionKind.Microphone) == PermissionState.Granted && current()) calling.acceptIncoming(owner, current)
    },
    private val callAccountAuthorityEpoch: () -> String = { "" },
    private val onRejectIncomingCall: suspend (CallId, com.botglobal.mobile.platform.calling.CallOwner, () -> Boolean) -> Unit = { _, owner, current ->
        calling.rejectIncoming(owner, current)
    },
) {
    val appVersion: String = currentVersion

    private val startupMutex = Mutex()
    private var startupCompleted = false
    private val mutableStartupState = MutableStateFlow(NqrbStartupState.RestoringSession)
    val startupState = mutableStartupState.asStateFlow()
    private val mutableCallReady = MutableStateFlow(false)
    val callReady = mutableCallReady.asStateFlow()
    private val mutableShowCurrentCallRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val showCurrentCallRequests = mutableShowCurrentCallRequests.asSharedFlow()
    private val mutableAccountActionState = MutableStateFlow(NqrbAccountActionState.Idle)
    val accountActionState = mutableAccountActionState.asStateFlow()
    private val mutableAccountProfileState = MutableStateFlow<NqrbAccountProfileState>(NqrbAccountProfileState.Hidden)
    val accountProfileState = mutableAccountProfileState.asStateFlow()
    private val mutableRequiredUpdateMessage = MutableStateFlow<String?>(null)
    val requiredUpdateMessage = mutableRequiredUpdateMessage.asStateFlow()
    private val mutableRequiredUpdateDestination = MutableStateFlow<String?>(null)
    val requiredUpdateDestination = mutableRequiredUpdateDestination.asStateFlow()
    private val accountProfileLifecycleMutex = Mutex()
    private var accountProfileRequestGeneration = 0L
    private data class CallPrincipal(val app: String, val membership: String, val subject: String)
    private data class MicrophoneAttempt(
        val nonce: Long,
        val principal: CallPrincipal,
        val accountEpoch: Long,
        val hostEpoch: Long,
        val durableEpoch: String,
        val callId: CallId? = null,
        val participant: CallableParticipant? = null,
        val owner: com.botglobal.mobile.platform.calling.CallOwner? = null,
        val requesting: Boolean = false,
        val admitted: Boolean = false,
    )
    private data class MicrophoneUi(
        val attempt: MicrophoneAttempt? = null,
        val explanation: Boolean = false,
        val blocked: Boolean = false,
    )
    private val microphoneUi = MutableStateFlow(MicrophoneUi())
    private val microphoneSerial = MutableStateFlow(0L)
    val microphoneAttemptNonce = microphoneUi.map { it.attempt?.nonce }.stateIn(callActionScope, SharingStarted.Eagerly, null)
    val microphoneExplanationVisible = microphoneUi.map { it.explanation }.stateIn(callActionScope, SharingStarted.Eagerly, false)
    val microphonePermissionBlocked = microphoneUi.map { it.blocked }.stateIn(callActionScope, SharingStarted.Eagerly, false)
    private val microphonePermissionRequestMutex = Mutex()
    private val callAccountEpoch = MutableStateFlow(0L)
    private val callHostEpoch = MutableStateFlow(0L)
    private val callHostResumed = MutableStateFlow(true)

    private fun increment(counter: MutableStateFlow<Long>): Long {
        while (true) { val old = counter.value; if (counter.compareAndSet(old, old + 1)) return old + 1 }
    }

    private fun callPrincipal(): CallPrincipal? =
        (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session?.identity?.let {
            CallPrincipal(it.applicationKey, it.membershipId, it.subjectId)
        }

    private fun invalidateMicrophoneAttempt() {
        microphoneUi.value = MicrophoneUi()
    }

    private fun changeMicrophoneAttempt(expected: MicrophoneAttempt, next: MicrophoneAttempt?,
        explanation: Boolean = false, blocked: Boolean = false): Boolean {
        while (true) {
            val current = microphoneUi.value
            if (current.attempt != expected) return false
            if (microphoneUi.compareAndSet(current, MicrophoneUi(next, explanation, blocked))) return true
        }
    }

    fun onCallHostPaused() { callHostResumed.value = false }
    fun onCallHostResumed() { callHostResumed.value = true }
    fun onCallHostStopped() {
        callHostResumed.value = false
        increment(callHostEpoch)
        invalidateMicrophoneAttempt()
    }

    private fun beforeAccountTeardown() {
        homeCallActivity.clear()
        onBeforeAccountTeardown()
        increment(callAccountEpoch)
        invalidateMicrophoneAttempt()
    }
    private var pendingInviteCode: String? = null
    private val submittedUsageCalls = mutableSetOf<String>()
    private val requestedCallContacts = mutableSetOf<String>()
    private val pendingHistoryContactAdds = mutableSetOf<String>()
    private val mutableAddedHistoryContactCalls = MutableStateFlow<Set<String>>(emptySet())
    val addedHistoryContactCalls = mutableAddedHistoryContactCalls.asStateFlow()
    val notifications = notificationInbox.notifications
    private val acknowledgedMissedCallIds = mutableSetOf<String>()
    private val transientMissedCallIds = mutableSetOf<String>()
    private val mutableMissedCallBadgeCount = MutableStateFlow(0)
    val missedCallBadgeCount = mutableMissedCallBadgeCount.asStateFlow()
    private val sessionRenewalMutex = Mutex()
    private var foregroundRefreshJob: Job? = null
    private var foregroundDirectoryRefreshJob: Job? = null
    private var foregroundChatRefreshJob: Job? = null
    private var foregroundChatRefreshConversationId: String? = null
    private var foreground = false
    private var pendingReviewTrigger: ReviewTrigger? = null
    private val reviewWorkflowBlockers = MutableStateFlow<Set<String>>(emptySet())
    private val mutableChatRecordingState = MutableStateFlow(NqrbChatRecordingState.Idle)
    val chatRecordingState = mutableChatRecordingState.asStateFlow()
    private val chatRecordingIntent = MutableStateFlow(ChatRecordingIntent())
    private val chatRecordingLifecycleMutex = Mutex()
    private val mutableChatVoiceDraft = MutableStateFlow<ChatVoiceDraft?>(null)
    val chatVoiceDraft = mutableChatVoiceDraft.asStateFlow()
    private var visibleChatRead: Pair<String, Long>? = null
    private val chatBindingMutex = Mutex()
    private var appliedAvailability: NqrbSessionAvailability? = null
    private val mutableChatSubmitting = MutableStateFlow(false)
    val chatSubmitting = mutableChatSubmitting.asStateFlow()
    private val mutableChatLocalOnly = MutableStateFlow(false)
    val chatLocalOnly = mutableChatLocalOnly.asStateFlow()
    private val mutableDirectChatEntryState = MutableStateFlow<NqrbDirectChatEntryState>(NqrbDirectChatEntryState.Idle)
    val directChatEntryState = mutableDirectChatEntryState.asStateFlow()
    private var directChatRequestGeneration = 0L
    private var directChatEntryJob: Job? = null
    private var submittingDraft: ChatVoiceDraft? = null
    private var abandonedSubmission = false
    private data class PlaybackIntent(
        val generation: Long = 0,
        val key: String? = null,
        val job: Job? = null,
        val owner: com.botglobal.mobile.platform.chat.ChatAccountScope? = null,
        val identityKey: String? = null,
        val queue: PlaybackQueue? = null,
    )
    private data class QueuedChatVoice(val message: ChatMessage, val title: String)
    private data class PlaybackQueue(val items: List<QueuedChatVoice>, val index: Int, val localKey: String)
    private val chatPlaybackIntent = MutableStateFlow(PlaybackIntent())
    private val chatPlaybackSuspended = MutableStateFlow(false)
    private val mutableChatVoicePlayback = MutableStateFlow<NqrbChatVoicePlaybackState?>(null)
    val chatVoicePlayback = mutableChatVoicePlayback.asStateFlow()
    private val chatActivityPublisher = NqrbChatActivityPublisher(
        scope = callActionScope,
        currentSnapshot = { chat.state.value },
    ) { binding, activity ->
        val snapshot = chat.state.value
        if (snapshot.account == binding.account && snapshot.accountGeneration == binding.accountGeneration) {
            when (activity) {
                ChatRealtimeActivity.Typing -> chat.setTyping(binding.conversationId, true)
                ChatRealtimeActivity.Recording -> chat.setRecording(binding.conversationId, true)
                ChatRealtimeActivity.Idle -> chat.setTyping(binding.conversationId, false)
            }
        }
    }

    private fun chatActivityBinding(conversationId: String? = chat.state.value.selectedConversationId): NqrbChatActivityBinding? {
        val snapshot = chat.state.value
        val selected = conversationId ?: return null
        val account = snapshot.account ?: return null
        if (snapshot.selectedConversationId != selected) return null
        return NqrbChatActivityBinding(account, snapshot.accountGeneration, selected)
    }

    private fun bindChatActivity(conversationId: String? = chat.state.value.selectedConversationId) {
        chatActivityBinding(conversationId)?.let(chatActivityPublisher::bind)
    }

    private suspend fun runChatLifecycleCleanup(action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            mutableAccountActionState.value = NqrbAccountActionState.Idle
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private fun invalidateChatPlayback(): Long {
        mutableChatVoicePlayback.value = null
        while (true) {
            val previous = chatPlaybackIntent.value
            if (chatPlaybackIntent.compareAndSet(previous, PlaybackIntent(previous.generation + 1))) {
                previous.job?.cancel()
                return previous.generation + 1
            }
        }
    }

    private fun invalidateDirectChatEntry() {
        directChatRequestGeneration += 1
        directChatEntryJob?.cancel()
        directChatEntryJob = null
        mutableDirectChatEntryState.value = NqrbDirectChatEntryState.Idle
    }

    private fun beginChatRecordingIntent(binding: NqrbChatActivityBinding): ChatRecordingIntent? {
        while (true) {
            val previous = chatRecordingIntent.value
            if (previous.binding != null) return null
            val next = ChatRecordingIntent(
                generation = previous.generation + 1,
                binding = binding,
                phase = ChatRecordingIntentPhase.Starting,
            )
            if (chatRecordingIntent.compareAndSet(previous, next)) return next
        }
    }

    private fun claimChatRecordingIntent(): ChatRecordingIntent? {
        val current = chatRecordingIntent.value
        val currentBinding = current.binding
        if (currentBinding != null) {
            return current.takeIf {
                it.phase == ChatRecordingIntentPhase.Starting &&
                    currentBinding == chatActivityBinding(currentBinding.conversationId)
            }
        }
        val binding = chatActivityBinding() ?: return null
        return beginChatRecordingIntent(binding)
    }

    private fun invalidateChatRecordingIntent(): ChatRecordingIntent? {
        while (true) {
            val previous = chatRecordingIntent.value
            if (previous.binding == null) return null
            val next = ChatRecordingIntent(generation = previous.generation + 1)
            if (chatRecordingIntent.compareAndSet(previous, next)) return previous
        }
    }

    private fun requestChatRecorderCancellation(invalidated: ChatRecordingIntent?) {
        if (invalidated == null) return
        callActionScope.launch {
            chatRecordingLifecycleMutex.withLock {
                val current = chatRecordingIntent.value
                if (current.binding == null && current.generation > invalidated.generation) {
                    chatVoiceRecorder.cancel()
                }
            }
        }
    }

    private fun recordingStartIsAllowed(intent: ChatRecordingIntent): Boolean {
        val binding = intent.binding ?: return false
        return chatRecordingIntent.value == intent &&
            intent.phase == ChatRecordingIntentPhase.Starting &&
            binding == chatActivityBinding(binding.conversationId) &&
            navigation.current == NqrbDestination.ChatThread &&
            !chatPlaybackSuspended.value &&
            mutableAccountActionState.value == NqrbAccountActionState.Idle &&
            calling.state.value.state !in OngoingCallStates
    }

    private fun abandonChatRecordingStart(intent: ChatRecordingIntent, nextState: NqrbChatRecordingState): Boolean {
        val abandoned = chatRecordingIntent.compareAndSet(
            intent,
            ChatRecordingIntent(generation = intent.generation + 1),
        )
        if (abandoned) mutableChatRecordingState.value = nextState
        return abandoned
    }

    private fun activeRecordingCanRebind(intent: ChatRecordingIntent, binding: NqrbChatActivityBinding): Boolean {
        val previousBinding = intent.binding ?: return false
        return chatRecordingIntent.value == intent &&
            intent.phase == ChatRecordingIntentPhase.Recording &&
            previousBinding.account == binding.account &&
            previousBinding.conversationId == binding.conversationId &&
            mutableChatRecordingState.value == NqrbChatRecordingState.Recording &&
            foreground &&
            navigation.current == NqrbDestination.ChatThread &&
            !chatPlaybackSuspended.value &&
            mutableAccountActionState.value == NqrbAccountActionState.Idle &&
            calling.state.value.state !in OngoingCallStates &&
            binding == chatActivityBinding(binding.conversationId)
    }

    private fun restoreChatRecordingAfterRebind(previous: ChatRecordingIntent, binding: NqrbChatActivityBinding): Boolean {
        if (!activeRecordingCanRebind(previous, binding)) return false
        chatActivityPublisher.startRecording(binding)
        val rebound = previous.copy(generation = previous.generation + 1, binding = binding)
        if (!chatRecordingIntent.compareAndSet(previous, rebound) || !activeRecordingCanRebind(rebound, binding)) {
            chatActivityPublisher.stopRecording()
            return false
        }
        return true
    }

    private fun interruptChatRecording(nextState: NqrbChatRecordingState) {
        val invalidated = invalidateChatRecordingIntent()
        if (invalidated == null && mutableChatRecordingState.value != NqrbChatRecordingState.Recording) return
        chatActivityPublisher.stopRecording()
        mutableChatRecordingState.value = nextState
        requestChatRecorderCancellation(invalidated)
    }

    private fun launchChatPlayback(key: String, conversationId: String, play: suspend (Long) -> Unit) {
        if (chatPlaybackSuspended.value || calling.state.value.state in OngoingCallStates ||
            mutableAccountActionState.value != NqrbAccountActionState.Idle ||
            sessionAvailability?.let { it.availability.value != appliedAvailability } == true) return
        val binding = chat.state.value.accountGeneration
        val owner = chat.state.value.account ?: return
        val identityKey = currentChatMediaIdentityKey()
        while (true) {
            val previous = chatPlaybackIntent.value
            if (previous.job?.isCompleted == false && previous.key == key) return
            val intent = previous.generation + 1
            val job = callActionScope.launch(start = CoroutineStart.LAZY) {
                if (intent == chatPlaybackIntent.value.generation && binding == chat.state.value.accountGeneration &&
                    !chatPlaybackSuspended.value && calling.state.value.state !in OngoingCallStates) play(intent)
            }
            if (chatPlaybackIntent.compareAndSet(previous, PlaybackIntent(intent, key, job, owner, identityKey))) {
                previous.job?.cancel(); job.start(); return
            }
            job.cancel()
        }
    }

    private fun localChatAvailable(): Boolean = identity.state.value is FederatedAuthenticationState.SignedIn ||
        sessionAvailability?.availability?.value is NqrbSessionAvailability.CachedLocal ||
        sessionAvailability?.availability?.value is NqrbSessionAvailability.Online

    private fun NqrbSessionAvailability.mediaIdentityKey(): String? = when (this) {
        is NqrbSessionAvailability.Online -> session.chatIdentityKey()
        is NqrbSessionAvailability.CachedLocal -> session.chatIdentityKey()
        NqrbSessionAvailability.Unavailable -> null
    }

    private fun currentChatMediaIdentityKey(): String? = sessionAvailability?.availability?.value?.mediaIdentityKey()
        ?: if (sessionAvailability == null) (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session?.chatIdentityKey() else null

    /** Only the local player survives renewal. Every old request/queue job is cancelled. */
    private fun retainChatPlaybackForRebind(value: NqrbSessionAvailability): PlaybackIntent? {
        while (true) {
            val previous = chatPlaybackIntent.value
            val player = chatVoicePlayer.state.value
            if (previous.owner == null || previous.identityKey == null || previous.identityKey != value.mediaIdentityKey() ||
                player.key != (previous.queue?.localKey ?: previous.key) ||
                player.phase !in setOf(ChatPlaybackPhase.Playing, ChatPlaybackPhase.Paused, ChatPlaybackPhase.Completed) ||
                chatPlaybackSuspended.value || calling.state.value.state in OngoingCallStates ||
                mutableAccountActionState.value != NqrbAccountActionState.Idle) return null
            val retained = previous.copy(generation = previous.generation + 1, job = null)
            if (chatPlaybackIntent.compareAndSet(previous, retained)) {
                previous.job?.cancel()
                return retained
            }
        }
    }

    private fun restoreChatPlaybackAfterRebind(retained: PlaybackIntent) {
        val owner = retained.owner ?: return
        if (chatPlaybackIntent.value != retained) return // Stop/logout/new playback won during bind.
        if (chat.state.value.account != owner || retained.identityKey != currentChatMediaIdentityKey()) {
            stopChatPlayback()
            return
        }
        val queue = retained.queue ?: return // A draft preview has no queue to advance.
        val binding = chat.state.value.accountGeneration
        val job = callActionScope.launch(start = CoroutineStart.LAZY) {
            if (awaitChatVoiceCompletion(retained.generation, queue.localKey)) {
                playChatVoiceQueue(owner, binding, retained.generation, queue.items, queue.index + 1)
            }
        }
        if (chatPlaybackIntent.compareAndSet(retained, retained.copy(job = job))) job.start() else job.cancel()
    }

    private suspend fun applyChatAvailability(value: NqrbSessionAvailability) = chatBindingMutex.withLock {
        if (sessionAvailability?.availability?.value != value || appliedAvailability == value) return@withLock
        val recordingBeforeRebind = chatRecordingIntent.value.takeIf { it.binding != null }
        if (recordingBeforeRebind != null && appliedAvailability?.mediaIdentityKey() != value.mediaIdentityKey()) {
            interruptChatRecording(NqrbChatRecordingState.Idle)
        }
        val selected = chat.state.value.selectedConversationId ?: recordingBeforeRebind?.binding?.conversationId
        val retainedPlayback = retainChatPlaybackForRebind(value)
        val previousAccount = chat.state.value.account ?: recordingBeforeRebind?.binding?.account ?: retainedPlayback?.owner
        if (retainedPlayback == null) stopChatPlayback()
        chatActivityPublisher.releaseAndAwait()
        mutableChatLocalOnly.value = value is NqrbSessionAvailability.CachedLocal
        when (value) {
            NqrbSessionAvailability.Unavailable -> {
                invalidateDirectChatEntry()
                chat.bind(null)
                cancelChatRecording()
                if (startupCompleted) navigation.reset(NqrbDestination.SignIn)
            }
            is NqrbSessionAvailability.CachedLocal -> chat.bindLocal(value.session.chatIdentityKey())
            is NqrbSessionAvailability.Online -> chat.bindAuthenticated(resumeNetwork = false)
        }
        if (sessionAvailability?.availability?.value != value) return@withLock
        if (previousAccount != null && previousAccount == chat.state.value.account) {
            chat.selectConversation(selected)
            val rebound = chatActivityBinding(selected)
            val recordingRestored = recordingBeforeRebind?.let { intent ->
                rebound?.let { binding -> restoreChatRecordingAfterRebind(intent, binding) }
            } == true
            if (!recordingRestored) {
                if (recordingBeforeRebind != null) interruptChatRecording(NqrbChatRecordingState.Idle)
                bindChatActivity(selected)
            }
        } else if (recordingBeforeRebind != null) {
            interruptChatRecording(NqrbChatRecordingState.Idle)
        }
        appliedAvailability = value
        if (retainedPlayback != null) restoreChatPlaybackAfterRebind(retainedPlayback)
    }

    private suspend fun renewChatAuthority(force: Boolean = false): Boolean {
        val source = sessionAvailability ?: return identity.state.value is FederatedAuthenticationState.SignedIn
        val before = source.availability.value
        val online = (before as? NqrbSessionAvailability.Online)?.session
        if (force || online == null || online.accessExpiresSoon() || chat.state.value.retryableFailure) runCatching { source.refreshAuthority() }
        val value = source.availability.value
        applyChatAvailability(value)
        return value is NqrbSessionAvailability.Online && source.availability.value == value
    }

    init {
        callActionScope.launch {
            var previous = callPrincipal()
            homeCallActivity.changeOwner((identity.state.value as? FederatedAuthenticationState.SignedIn)?.session?.homeOwner())
            identity.state.collect {
                val current = callPrincipal()
                if (current != previous) {
                    homeCallActivity.changeOwner((identity.state.value as? FederatedAuthenticationState.SignedIn)?.session?.homeOwner())
                    if (current == null) mutableCallReady.value = false
                    increment(callAccountEpoch)
                    invalidateMicrophoneAttempt()
                }
                previous = current
            }
        }
        sessionAvailability?.let { source -> callActionScope.launch {
            source.availability.collectLatest { value ->
                when (value) {
                    is NqrbSessionAvailability.Online -> homeCallActivity.changeOwner(value.session.homeOwner())
                    is NqrbSessionAvailability.CachedLocal -> {
                        homeCallActivity.changeOwner(value.session.homeOwner())
                        homeCallActivity.setOffline(value.session.homeOwner())
                    }
                    else -> homeCallActivity.clear()
                }
                applyChatAvailability(value)
                if (value is NqrbSessionAvailability.Online && source.availability.value == value) {
                    runCatching { calling.connectSignaling() }
                    runCatching { chat.resumeOnline() }
                } else if (value is NqrbSessionAvailability.Unavailable &&
                    (platform != "android" || callAccountAuthorityEpoch().isEmpty())) {
                    // Initial Unavailable/Restoring is not Android account revocation. A persisted
                    // incoming capability may already have restored its call before UI identity.
                    calling.clearForAccountChange()
                    runCatching { calling.disconnectSignaling() }
                }
            }
        } }
        chatVoiceRecorder.onAutomaticStop { draft ->
            if (mutableChatRecordingState.value !in setOf(NqrbChatRecordingState.Recording, NqrbChatRecordingState.Finalizing)) {
                if (draft != null) callActionScope.launch { chatVoiceRecorder.discard(draft) }
                return@onAutomaticStop
            }
            invalidateChatRecordingIntent()
            chatActivityPublisher.stopRecording()
            if (draft != null && (draft.owner != chat.state.value.account || draft.conversationId != chat.state.value.selectedConversationId)) {
                callActionScope.launch { chatVoiceRecorder.discard(draft) }
                return@onAutomaticStop
            }
            mutableChatVoiceDraft.value = draft
            mutableChatRecordingState.value = if (draft == null) NqrbChatRecordingState.AudioInterrupted else NqrbChatRecordingState.AutoStoppedPreview
        }
        callActionScope.launch {
            var previousHomeCall: Pair<String?, CallState>? = null
            calling.state.collect { snapshot ->
                val homeCall = snapshot.callId?.value to snapshot.state
                if (homeCall != previousHomeCall && snapshot.state in setOf(CallState.Rejected, CallState.Cancelled, CallState.Missed, CallState.Expired, CallState.Ended, CallState.Failed) && navigation.current == NqrbDestination.Home) refreshHomeCallActivity()
                previousHomeCall = homeCall
                val attempt = microphoneUi.value.attempt
                if (attempt != null && !microphoneTargetCurrent(attempt)) {
                    changeMicrophoneAttempt(attempt, null)
                }
                if (snapshot.state in OngoingCallStates) {
                    invalidateChatPlayback()
                    interruptChatRecording(NqrbChatRecordingState.CallInterrupted)
                    chatVoicePlayer.stop()
                }
                val callId = snapshot.callId?.value ?: return@collect
                queueIncomingContactLookup(snapshot)
                if (snapshot.state == CallState.Missed) markMissedCall(callId)
                val usage = snapshot.networkUsage
                if (usage.isFinal && usage.measurementAvailable) {
                    val membershipId = (identity.state.value as? FederatedAuthenticationState.SignedIn)
                        ?.session?.identity?.membershipId ?: return@collect
                    if (!submittedUsageCalls.add(callId)) return@collect
                    callActivity.submit(FinalCallUsage(callId, usage.bytesSent, usage.bytesReceived,
                        usage.connectedDurationSeconds ?: 0), membershipId)
                    if ((usage.connectedDurationSeconds ?: 0) >= NqrbMeaningfulCallDurationSeconds) {
                        pendingReviewTrigger = ReviewTrigger.CompletedExperience
                        reviews?.recordMeaningfulEvent("nqrb:call:$callId")
                        requestPendingReviewIfReady()
                    }
                }
            }
        }
        callActionScope.launch {
            callActivity.state.collect { snapshot ->
                refreshMissedCallBadgeFromHistory(snapshot.history)
            }
        }
    }

    suspend fun startup() = startupMutex.withLock {
        if (startupCompleted) return@withLock
        mutableStartupState.value = NqrbStartupState.RestoringSession
        try {
            if (requiresUpdate()) {
                navigation.reset(NqrbDestination.RequiredUpdate)
                return@withLock
            }
            invalidateAccountProfileRequests(hideProfile = true)
            identity.restore()
            val authenticated = identity.state.value as? FederatedAuthenticationState.SignedIn
            mutableCallReady.value = authenticated != null
            navigation.reset(
                if (authenticated != null) {
                    runCatching { push.activate() }
                    runCatching { calling.connectSignaling() }
                    runCatching { if (sessionAvailability == null) chat.bindAuthenticated() else applyChatAvailability(sessionAvailability.availability.value) }
                    contactBook.load(authenticated.session)
                    queueIncomingContactLookup(calling.state.value)
                    refreshCallingDirectory()
                    refreshHomeCallActivity()
                    callActivity.flushPending(authenticated.session.identity.membershipId)
                    if (processPendingInvite(authenticated.session)) {
                        NqrbDestination.People
                    } else {
                        NqrbDestination.Home
                    }
                } else if (sessionAvailability?.availability?.value is NqrbSessionAvailability.CachedLocal) {
                    applyChatAvailability(sessionAvailability.availability.value)
                    NqrbDestination.Chats
                } else {
                    NqrbDestination.SignIn
                },
            )
        } finally {
            startupCompleted = true
            mutableStartupState.value = NqrbStartupState.Ready
        }
    }

    suspend fun signInWithGoogle() {
        homeCallActivity.clear()
        invalidateDirectChatEntry()
        invalidateAccountProfileRequests(hideProfile = true)
        identity.signIn(FederatedIdentityProvider.Google)
        val authenticated = identity.state.value as? FederatedAuthenticationState.SignedIn
        if (authenticated != null) {
            mutableCallReady.value = true
            invalidateAccountProfileRequests(hideProfile = true)
            runCatching { push.activate() }
            runCatching { calling.connectSignaling() }
            runCatching { if (sessionAvailability == null) chat.bindAuthenticated() else applyChatAvailability(sessionAvailability.availability.value) }
            contactBook.load(authenticated.session)
            queueIncomingContactLookup(calling.state.value)
            refreshCallingDirectory()
            refreshHomeCallActivity()
            callActivity.flushPending(authenticated.session.identity.membershipId)
            navigation.reset(
                if (processPendingInvite(authenticated.session)) {
                    NqrbDestination.People
                } else {
                    NqrbDestination.Home
                },
            )
        }
    }

    suspend fun logout() {
        if (mutableAccountActionState.value in setOf(
                NqrbAccountActionState.SigningOut,
                NqrbAccountActionState.Deleting,
            )
        ) return
        invalidateMicrophoneAttempt()
        invalidateDirectChatEntry()
        val profileInvalidation = invalidateAccountProfileRequests(hideProfile = false)
        mutableAccountActionState.value = NqrbAccountActionState.SigningOut
        stopChatPlayback()
        interruptChatRecording(NqrbChatRecordingState.Idle)
        val unpair = try {
            if (sessionAvailability?.availability?.value is NqrbSessionAvailability.CachedLocal)
                PushRegistrationOutcome.Unregistered else push.deactivate()
        } catch (cancelled: CancellationException) {
            mutableAccountActionState.value = NqrbAccountActionState.Idle
            throw cancelled
        } catch (_: Exception) {
            PushRegistrationOutcome.RetryableFailure
        }
        if (unpair != PushRegistrationOutcome.Unregistered) {
            markInvalidatedLoadingProfileAsFailed(profileInvalidation)
            mutableAccountActionState.value = NqrbAccountActionState.SignOutFailed
            return
        }
        beforeAccountTeardown()
        stopForegroundChatRefresh()
        runChatLifecycleCleanup { calling.disconnectSignaling() }
        invalidateChatPlayback()
        runChatLifecycleCleanup { chatActivityPublisher.releaseAndAwait() }
        runChatLifecycleCleanup { chat.bind(null) }
        runChatLifecycleCleanup { chatVoiceRecorder.cancel() }
        abandonedSubmission = true
        mutableChatVoiceDraft.value?.takeUnless { it == submittingDraft }?.let { draft ->
            runChatLifecycleCleanup { chatVoiceRecorder.discard(draft) }
        }
        runChatLifecycleCleanup { chatVoicePlayer.stop() }
        mutableChatVoiceDraft.value = null
        mutableChatRecordingState.value = NqrbChatRecordingState.Idle
        identity.logout()
        mutableAccountProfileState.value = NqrbAccountProfileState.Hidden
        callingDirectory.clear()
        contactBook.clear()
        pendingInviteCode = null
        callActivity.clear()
        submittedUsageCalls.clear()
        acknowledgedMissedCallIds.clear()
        transientMissedCallIds.clear()
        mutableMissedCallBadgeCount.value = 0
        pendingHistoryContactAdds.clear()
        reviewWorkflowBlockers.value = emptySet()
        mutableAddedHistoryContactCalls.value = emptySet()
        navigation.reset(NqrbDestination.SignIn)
        mutableAccountActionState.value = NqrbAccountActionState.Idle
    }

    suspend fun deleteAccount() {
        if (mutableAccountActionState.value in setOf(
                NqrbAccountActionState.SigningOut,
                NqrbAccountActionState.Deleting,
            )
        ) return
        invalidateMicrophoneAttempt()
        val profileInvalidation = invalidateAccountProfileRequests(hideProfile = false)
        mutableAccountActionState.value = NqrbAccountActionState.Deleting
        stopChatPlayback()
        interruptChatRecording(NqrbChatRecordingState.Idle)
        val outcome = try {
            accountDeletion.deleteCurrentAccount()
        } catch (cancelled: CancellationException) {
            mutableAccountActionState.value = NqrbAccountActionState.Idle
            throw cancelled
        } catch (_: Exception) {
            NqrbAccountDeletionOutcome.RetryableFailure
        }
        when (outcome) {
            NqrbAccountDeletionOutcome.Deleted,
            NqrbAccountDeletionOutcome.Accepted,
            -> completeLocalAccountDeletion()
            NqrbAccountDeletionOutcome.AuthenticationRequired,
            NqrbAccountDeletionOutcome.RetryableFailure,
            NqrbAccountDeletionOutcome.Rejected,
            -> {
                markInvalidatedLoadingProfileAsFailed(profileInvalidation)
                mutableAccountActionState.value = NqrbAccountActionState.DeletionFailed
            }
        }
    }

    fun dismissAccountActionError() {
        if (mutableAccountActionState.value in setOf(
                NqrbAccountActionState.SignOutFailed,
                NqrbAccountActionState.DeletionFailed,
            )
        ) {
            mutableAccountActionState.value = NqrbAccountActionState.Idle
        }
    }

    private suspend fun completeLocalAccountDeletion() {
        beforeAccountTeardown()
        invalidateDirectChatEntry()
        val unsentPreview = mutableChatVoiceDraft.value
        invalidateChatPlayback()
        chat.state.value.account?.let { runChatLifecycleCleanup { chat.deleteAccountData(it) } }
        runChatLifecycleCleanup { calling.disconnectSignaling() }
        runChatLifecycleCleanup { chatActivityPublisher.releaseAndAwait() }
        runChatLifecycleCleanup { chat.bind(null) }
        if (unsentPreview != null) runChatLifecycleCleanup { chatVoiceRecorder.discard(unsentPreview) }
        runChatLifecycleCleanup { chatVoiceRecorder.cancel() }
        runChatLifecycleCleanup { chatVoicePlayer.stop() }
        mutableChatVoiceDraft.value = null
        mutableChatRecordingState.value = NqrbChatRecordingState.Idle
        runCatching { push.clearLocalState() }
        runCatching { localAccountDataCleaner.clear() }
        identity.logout()
        mutableAccountProfileState.value = NqrbAccountProfileState.Hidden
        callingDirectory.clear()
        contactBook.clear()
        pendingInviteCode = null
        callActivity.clear()
        submittedUsageCalls.clear()
        acknowledgedMissedCallIds.clear()
        transientMissedCallIds.clear()
        mutableMissedCallBadgeCount.value = 0
        pendingHistoryContactAdds.clear()
        reviewWorkflowBlockers.value = emptySet()
        mutableAddedHistoryContactCalls.value = emptySet()
        navigation.reset(NqrbDestination.SignIn)
        mutableAccountActionState.value = NqrbAccountActionState.Idle
    }

    fun openSettings() {
        invalidateDirectChatEntry()
        navigation.push(NqrbDestination.Settings)
        callActionScope.launch { callActivity.loadUsage() }
    }

    fun openChats() {
        if (!localChatAvailable()) return
        invalidateDirectChatEntry()
        navigation.push(NqrbDestination.Chats)
        updateForegroundDirectoryRefresh()
        refreshCallingDirectory()
        startForegroundChatRefresh(null)
        callActionScope.launch { resumeChatOnline() }
    }

    fun refreshChat() { callActionScope.launch {
        runCatching { resumeChatOnline(force = true) }
            .onFailure { mutableChatRecordingState.value = NqrbChatRecordingState.StorageUnavailable }
    } }

    fun retryChatDelivery() { callActionScope.launch {
        val selected = chat.state.value.selectedConversationId
        runCatching { resumeChatOnline(force = true, conversationId = selected) }
            .onFailure { mutableChatRecordingState.value = NqrbChatRecordingState.StorageUnavailable }
    } }

    private suspend fun resumeChatOnline(force: Boolean = false, conversationId: String? = chat.state.value.selectedConversationId): Boolean {
        if (!renewChatAuthority(force)) return false
        val wasUnbound = chat.state.value.account == null
        val mustResumeNetwork = !wasUnbound && (force || chat.state.value.retryableFailure)
        val ready = if (wasUnbound) {
            chat.bindAuthenticated()
        } else {
            if (mustResumeNetwork) chat.resumeOnline()
            true
        }
        if (!ready) return false
        if (conversationId != null) {
            chat.selectConversation(conversationId)
            if (navigation.current == NqrbDestination.ChatThread) bindChatActivity(conversationId)
        }
        if (!wasUnbound && !mustResumeNetwork && chat.state.value.account != null) {
            chat.flush()
            if (conversationId == null) chat.sync() else chat.sync(conversationId)
        }
        return true
    }

    fun leaveChat() {
        visibleChatRead = null
        chatActivityPublisher.release()
        cancelChatRecording()
        startForegroundChatRefresh(null)
        callActionScope.launch { chat.selectConversation(null) }
        navigation.navigateBack()
        updateForegroundDirectoryRefresh()
    }

    fun openChat(conversationId: String) {
        if (!localChatAvailable()) return
        callActionScope.launch {
            chat.selectConversation(conversationId)
            bindChatActivity(conversationId)
            navigation.push(NqrbDestination.ChatThread)
            updateForegroundDirectoryRefresh()
            refreshCallingDirectory()
            startForegroundChatRefresh(conversationId)
            launch { resumeChatOnline(conversationId = conversationId) }
        }
    }

    fun openChatWith(reference: String) {
        val normalizedReference = reference.trim()
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        val currentMembershipId = signedIn.session.identity.membershipId
        val knownMembership = contactBook.state.value.contacts.any { it.membershipId == normalizedReference } ||
            callingDirectory.state.value.participants.any { it.membershipId == normalizedReference }
        val blocked = contactBook.state.value.blockedAccounts.any { it.membershipId == normalizedReference }
        if (normalizedReference.isBlank() || normalizedReference == currentMembershipId || blocked || !knownMembership) {
            invalidateDirectChatEntry()
            mutableDirectChatEntryState.value = NqrbDirectChatEntryState.Failed(normalizedReference)
            return
        }
        if ((mutableDirectChatEntryState.value as? NqrbDirectChatEntryState.Opening)?.membershipReference == normalizedReference) return
        val requestOrigin = navigation.current
        invalidateDirectChatEntry()
        val requestGeneration = directChatRequestGeneration
        mutableDirectChatEntryState.value = NqrbDirectChatEntryState.Opening(normalizedReference)
        directChatEntryJob = callActionScope.launch {
            try {
                if (!renewChatAuthority()) {
                    failDirectChatEntry(requestGeneration, normalizedReference)
                    return@launch
                }
                val bound = chat.state.value
                val expectedAccount = bound.account
                val expectedAccountGeneration = bound.accountGeneration
                if (expectedAccount == null || !isDirectChatRequestCurrent(
                        requestGeneration,
                        signedIn.session,
                        expectedAccount,
                        expectedAccountGeneration,
                        requestOrigin,
                    )
                ) {
                    failDirectChatEntry(requestGeneration, normalizedReference)
                    return@launch
                }
                val existing = bound.conversations.firstOrNull { it.counterpartReference == normalizedReference }
                val conversation = existing ?: chat.createDirect(normalizedReference)
                if (conversation?.counterpartReference != normalizedReference ||
                    !isDirectChatRequestCurrent(
                        requestGeneration,
                        signedIn.session,
                        expectedAccount,
                        expectedAccountGeneration,
                        requestOrigin,
                    )
                ) {
                    failDirectChatEntry(requestGeneration, normalizedReference)
                    return@launch
                }
                chat.selectConversation(conversation.conversationId)
                bindChatActivity(conversation.conversationId)
                if (!isDirectChatRequestCurrent(
                        requestGeneration,
                        signedIn.session,
                        expectedAccount,
                        expectedAccountGeneration,
                        requestOrigin,
                    ) ||
                    chat.state.value.selectedConversationId != conversation.conversationId
                ) {
                    failDirectChatEntry(requestGeneration, normalizedReference)
                    return@launch
                }
                mutableDirectChatEntryState.value = NqrbDirectChatEntryState.Idle
                directChatEntryJob = null
                navigation.push(NqrbDestination.ChatThread)
                updateForegroundDirectoryRefresh()
                refreshCallingDirectory()
                startForegroundChatRefresh(conversation.conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failDirectChatEntry(requestGeneration, normalizedReference)
            }
        }
    }

    private fun failDirectChatEntry(requestGeneration: Long, reference: String) {
        if (requestGeneration != directChatRequestGeneration) return
        directChatEntryJob = null
        mutableDirectChatEntryState.value = NqrbDirectChatEntryState.Failed(reference)
    }

    private fun isDirectChatRequestCurrent(
        requestGeneration: Long,
        expectedSession: MobileSession,
        expectedAccount: com.botglobal.mobile.platform.chat.ChatAccountScope,
        expectedAccountGeneration: Long,
        expectedOrigin: NqrbDestination,
    ): Boolean {
        val current = chat.state.value
        return requestGeneration == directChatRequestGeneration &&
            isCurrentSession(expectedSession) &&
            current.account == expectedAccount &&
            current.accountGeneration == expectedAccountGeneration &&
            navigation.current == expectedOrigin
    }

    fun handleSystemBack(): Boolean {
        val cancelledDirectChatEntry = mutableDirectChatEntryState.value is NqrbDirectChatEntryState.Opening
        if (cancelledDirectChatEntry) invalidateDirectChatEntry()
        if (!navigation.canNavigateBack) return cancelledDirectChatEntry
        if (navigation.current == NqrbDestination.ChatThread) leaveChat() else navigation.navigateBack()
        return true
    }

    fun resolveChatCallTarget(conversationId: String?): NqrbChatCallTarget {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
        val snapshot = chat.state.value
        val conversation = snapshot.conversations.firstOrNull {
            it.conversationId == conversationId && snapshot.selectedConversationId == conversationId
        }
        val selectedAccount = snapshot.account
        val currentAuthority = if (
            signedIn == null ||
            selectedAccount == null ||
            selectedAccount.subjectId.trim() != signedIn.session.identity.subjectId.trim()
        ) false else {
            when (val availability = sessionAvailability?.availability?.value) {
                null -> isCurrentSession(signedIn.session)
                is NqrbSessionAvailability.Online -> availability.session.sameAccountAs(signedIn.session)
                else -> false
            }
        }
        return resolveNqrbChatCallTarget(
            conversation = conversation,
            currentMembershipId = signedIn?.session?.identity?.membershipId,
            hasCurrentChatAccount = currentAuthority,
            directory = callingDirectory.state.value,
            blockedMembershipIds = contactBook.state.value.blockedAccounts.mapTo(mutableSetOf()) { it.membershipId },
            allowServerPrecheckedAttempt = true,
        )
    }

    fun requestChatCall(conversationId: String) {
        resolveChatCallTarget(conversationId).participant?.let(::requestOutgoingCall)
    }

    fun sendChatText(text: String, replyTo: ChatMessage? = null, onQueued: () -> Unit = {}) {
        val conversationId = chat.state.value.selectedConversationId ?: return
        val account = chat.state.value.account ?: return
        if (!mutableChatSubmitting.compareAndSet(false, true)) return
        callActionScope.launch {
            try {
                val sent = runCatching { chat.enqueueText(conversationId, text, account, replyTo) }.getOrNull()
                if (sent != null) { onQueued(); launch { resumeChatOnline(conversationId = conversationId) } }
                else mutableChatRecordingState.value = NqrbChatRecordingState.StorageUnavailable
            } finally { mutableChatSubmitting.value = false }
        }
    }

    fun editChatText(message: ChatMessage, text: String, onUpdated: () -> Unit = {}) {
        val account = chat.state.value.account ?: return
        if (!mutableChatSubmitting.compareAndSet(false, true)) return
        callActionScope.launch {
            try {
                val updated = runCatching { chat.editText(message, text, account) }.getOrDefault(false)
                if (updated) onUpdated()
            } finally { mutableChatSubmitting.value = false }
        }
    }

    fun deleteChatMessage(message: ChatMessage) {
        val account = chat.state.value.account ?: return
        callActionScope.launch {
            runCatching { chat.deleteMessage(message, account) }
        }
    }

    fun markChatRead(conversationId: String, sequence: Long) {
        visibleChatRead = conversationId to sequence
        val account = chat.state.value.account ?: return
        if (foreground && navigation.current == NqrbDestination.ChatThread && chat.state.value.selectedConversationId == conversationId && sequence > 0)
            callActionScope.launch { runCatching { chat.markRead(conversationId, sequence, account) } }
    }

    fun setChatTyping(conversationId: String, isTyping: Boolean) {
        val binding = chatActivityBinding(conversationId) ?: return
        if (isTyping) chatActivityPublisher.bind(binding)
        chatActivityPublisher.setTyping(binding, isTyping)
    }

    fun requestChatVoiceRecording() {
        if (mutableChatSubmitting.value || mutableAccountActionState.value != NqrbAccountActionState.Idle) return
        if (calling.state.value.state in OngoingCallStates || !chatVoiceRecorder.available) {
            mutableChatRecordingState.value = if (calling.state.value.state in OngoingCallStates) {
                NqrbChatRecordingState.ActiveCall
            } else {
                NqrbChatRecordingState.Unavailable
            }
            return
        }
        val intent = claimChatRecordingIntent() ?: return
        mutableChatRecordingState.value = NqrbChatRecordingState.Idle
        callActionScope.launch {
            when (permissions.state(PermissionKind.Microphone)) {
                PermissionState.Granted -> continueToChatStorageDisclosure(intent)
                PermissionState.Unknown, PermissionState.Denied -> if (recordingStartIsAllowed(intent)) {
                    mutableChatRecordingState.value = NqrbChatRecordingState.NeedsPermission
                }
                PermissionState.PermanentlyDenied -> abandonChatRecordingStart(
                    intent,
                    NqrbChatRecordingState.PermissionPermanentlyDenied,
                )
                PermissionState.Unavailable -> abandonChatRecordingStart(intent, NqrbChatRecordingState.Unavailable)
            }
        }
    }

    fun continueChatVoicePermission() {
        val intent = chatRecordingIntent.value.takeIf {
            it.binding != null && it.phase == ChatRecordingIntentPhase.Starting
        } ?: return
        callActionScope.launch {
            when (permissions.requestAfterExplanation(PermissionKind.Microphone)) {
                PermissionState.Granted -> continueToChatStorageDisclosure(intent)
                PermissionState.PermanentlyDenied -> abandonChatRecordingStart(
                    intent,
                    NqrbChatRecordingState.PermissionPermanentlyDenied,
                )
                else -> abandonChatRecordingStart(intent, NqrbChatRecordingState.PermissionDenied)
            }
        }
    }

    private suspend fun continueToChatStorageDisclosure(intent: ChatRecordingIntent) {
        if (!recordingStartIsAllowed(intent)) return
        if (chatPreferences.boolean(ChatStorageDisclosureKey) == true) startChatRecording(intent)
        else if (recordingStartIsAllowed(intent)) {
            mutableChatRecordingState.value = NqrbChatRecordingState.NeedsStorageDisclosure
        }
    }

    fun acceptChatStorageDisclosure() {
        val intent = claimChatRecordingIntent() ?: return
        chatPreferences.putBoolean(ChatStorageDisclosureKey, true)
        mutableChatRecordingState.value = NqrbChatRecordingState.Idle
        callActionScope.launch { startChatRecording(intent) }
    }

    private suspend fun startChatRecording(intent: ChatRecordingIntent) {
        val activityBinding = intent.binding ?: return
        val account = activityBinding.account
        val conversation = activityBinding.conversationId
        chatRecordingLifecycleMutex.withLock {
            if (!recordingStartIsAllowed(intent)) {
                abandonChatRecordingStart(intent, NqrbChatRecordingState.Idle)
                return@withLock
            }
            invalidateChatPlayback()
            // A newer start can only enter after an invalidated older start has left this lock.
            chatVoiceRecorder.cancel()
            if (!recordingStartIsAllowed(intent)) {
                abandonChatRecordingStart(intent, NqrbChatRecordingState.Idle)
                return@withLock
            }
            mutableChatVoiceDraft.value?.takeUnless { it == submittingDraft }?.let { chatVoiceRecorder.discard(it) }
            mutableChatVoiceDraft.value = null
            if (!recordingStartIsAllowed(intent)) {
                abandonChatRecordingStart(intent, NqrbChatRecordingState.Idle)
                return@withLock
            }
            chatVoicePlayer.stop()
            if (!recordingStartIsAllowed(intent)) {
                abandonChatRecordingStart(intent, NqrbChatRecordingState.Idle)
                return@withLock
            }
            val started = chatVoiceRecorder.start(account, conversation)
            if (!recordingStartIsAllowed(intent)) {
                if (started) chatVoiceRecorder.cancel()
                abandonChatRecordingStart(intent, NqrbChatRecordingState.Idle)
                return@withLock
            }
            if (!started) {
                abandonChatRecordingStart(intent, NqrbChatRecordingState.Unavailable)
                return@withLock
            }

            mutableChatRecordingState.value = NqrbChatRecordingState.Recording
            chatActivityPublisher.startRecording(activityBinding)
            val active = intent.copy(phase = ChatRecordingIntentPhase.Recording)
            if (!chatRecordingIntent.compareAndSet(intent, active)) {
                chatActivityPublisher.stopRecording()
                chatVoiceRecorder.cancel()
            }
        }
    }

    fun finishChatRecording() {
        if (mutableChatRecordingState.value != NqrbChatRecordingState.Recording) {
            if (mutableChatRecordingState.value == NqrbChatRecordingState.Idle &&
                chatRecordingIntent.value.phase == ChatRecordingIntentPhase.Starting
            ) cancelChatRecording()
            return
        }
        invalidateChatRecordingIntent()
        chatActivityPublisher.stopRecording()
        mutableChatRecordingState.value = NqrbChatRecordingState.Finalizing
        callActionScope.launch {
            val draft = chatVoiceRecorder.stop()
            if (mutableChatRecordingState.value != NqrbChatRecordingState.Finalizing) {
                draft?.let { chatVoiceRecorder.discard(it) }; return@launch
            }
            mutableChatVoiceDraft.value = draft
            mutableChatRecordingState.value = if (draft == null) NqrbChatRecordingState.StorageUnavailable else NqrbChatRecordingState.Preview
        }
    }

    fun finishAndSendChatRecording() {
        if (mutableChatRecordingState.value != NqrbChatRecordingState.Recording) {
            if (mutableChatRecordingState.value == NqrbChatRecordingState.Idle &&
                chatRecordingIntent.value.phase == ChatRecordingIntentPhase.Starting
            ) cancelChatRecording()
            return
        }
        invalidateChatRecordingIntent()
        chatActivityPublisher.stopRecording()
        mutableChatRecordingState.value = NqrbChatRecordingState.Finalizing
        callActionScope.launch {
            val draft = chatVoiceRecorder.stop()
            if (mutableChatRecordingState.value != NqrbChatRecordingState.Finalizing) {
                draft?.let { chatVoiceRecorder.discard(it) }; return@launch
            }
            mutableChatVoiceDraft.value = draft
            if (draft == null) mutableChatRecordingState.value = NqrbChatRecordingState.StorageUnavailable
            else sendChatVoice()
        }
    }

    fun cancelChatRecording() {
        val draft = mutableChatVoiceDraft.value
        val invalidated = invalidateChatRecordingIntent()
        chatActivityPublisher.stopRecording()
        val shouldStopPlayback = invalidated != null || draft != null || mutableChatRecordingState.value in setOf(
            NqrbChatRecordingState.Recording,
            NqrbChatRecordingState.Finalizing,
            NqrbChatRecordingState.Preview,
            NqrbChatRecordingState.AutoStoppedPreview,
            NqrbChatRecordingState.Sending,
        )
        val playbackIntent = if (shouldStopPlayback) invalidateChatPlayback() else chatPlaybackIntent.value.generation
        val previewOwned = draft != submittingDraft
        if (submittingDraft != null) abandonedSubmission = true
        mutableChatVoiceDraft.value = null
        mutableChatRecordingState.value = NqrbChatRecordingState.Idle
        requestChatRecorderCancellation(invalidated)
        callActionScope.launch {
            if (draft != null && previewOwned) chatVoiceRecorder.discard(draft)
            if (shouldStopPlayback && chatPlaybackIntent.value.generation == playbackIntent) chatVoicePlayer.stop()
        }
    }

    private suspend fun toggleChatPlayback(key: String, play: suspend () -> Boolean) {
        val state = chatVoicePlayer.state.value
        when {
            state.key == key && state.phase == ChatPlaybackPhase.Playing -> chatVoicePlayer.pause()
            state.key == key && state.phase == ChatPlaybackPhase.Paused -> chatVoicePlayer.resume()
            state.key == key && state.phase == ChatPlaybackPhase.Preparing -> Unit
            !play() -> { mutableChatRecordingState.value = NqrbChatRecordingState.PlaybackUnavailable }
        }
    }
    fun previewChatVoice() { mutableChatVoiceDraft.value?.let { draft ->
        val conversation = draft.conversationId ?: return
        launchChatPlayback(draft.token, conversation) { toggleChatPlayback(draft.token) { chatVoicePlayer.playDraft(draft) } }
    } }
    fun stopChatPlayback() {
        val intent = invalidateChatPlayback()
        callActionScope.launch { if (chatPlaybackIntent.value.generation == intent) chatVoicePlayer.stop() }
    }
    fun toggleCurrentChatVoicePlayback() {
        val intent = chatPlaybackIntent.value
        callActionScope.launch {
            if (intent.generation != chatPlaybackIntent.value.generation || intent.owner == null ||
                intent.owner != chat.state.value.account || intent.identityKey != currentChatMediaIdentityKey() ||
                chatPlaybackSuspended.value || calling.state.value.state in OngoingCallStates ||
                mutableAccountActionState.value != NqrbAccountActionState.Idle) return@launch
            when (chatVoicePlayer.state.value.phase) {
                ChatPlaybackPhase.Playing -> chatVoicePlayer.pause()
                ChatPlaybackPhase.Paused -> chatVoicePlayer.resume()
                else -> Unit
            }
        }
    }
    fun openCurrentChatVoiceConversation() {
        mutableChatVoicePlayback.value?.conversationId?.let(::openChat)
    }
    fun openChatMicrophoneSettings() { dismissChatVoiceState(); openMicrophoneSettings() }
    fun logoutFromLocalChat() { callActionScope.launch { logout() } }
    fun playPendingChatVoice(pending: PendingChatVoice) {
        val account = chat.state.value.account ?: return
        if (pending.failure == ChatVoiceFailure.MissingOrCorrupt ||
            chat.state.value.pendingVoices.none { it == pending }) return
        val draft = ChatVoiceDraft(pending.draftToken, pending.durationMilliseconds, pending.length,
            owner = account, conversationId = pending.conversationId, sha256 = pending.sha256)
        launchChatPlayback(draft.token, pending.conversationId) { toggleChatPlayback(draft.token) { chatVoicePlayer.playDraft(draft) } }
    }
    fun removeFailedChatVoice(id: String) { callActionScope.launch { chat.removeFailedVoice(id) } }
    fun retryFailedChatVoice(id: String) { callActionScope.launch {
        if (renewChatAuthority(force = true)) {
            chat.retryFailedVoice(id)
            resumeChatOnline(force = true, conversationId = chat.state.value.selectedConversationId)
        }
    } }
    fun removeFailedChatText(id: String) { callActionScope.launch { chat.removeFailedText(id) } }
    fun reconcileFailedChatText(id: String) { callActionScope.launch { if (renewChatAuthority()) chat.reconcileFailedText(id) } }
    fun editFailedChatText(id: String, text: String, onQueued: () -> Unit) {
        if (!mutableChatSubmitting.compareAndSet(false, true)) return
        callActionScope.launch {
            try {
                if (runCatching { chat.editFailedText(id, text) }.getOrDefault(false)) {
                    onQueued(); launch { resumeChatOnline() }
                } else mutableChatRecordingState.value = NqrbChatRecordingState.StorageUnavailable
            } finally { mutableChatSubmitting.value = false }
        }
    }

    fun sendChatVoice() {
        val draft = mutableChatVoiceDraft.value ?: return
        val conversationId = draft.conversationId ?: return
        if (draft.owner != chat.state.value.account || conversationId != chat.state.value.selectedConversationId) return
        if (!mutableChatSubmitting.compareAndSet(false, true)) return
        invalidateChatPlayback()
        submittingDraft = draft
        abandonedSubmission = false
        mutableChatRecordingState.value = NqrbChatRecordingState.Sending
        callActionScope.launch {
            try {
                chatVoicePlayer.stop()
                val accepted = runCatching { chat.enqueueVoice(conversationId, draft) }.getOrNull() != null
                if (accepted) {
                    if (mutableChatVoiceDraft.value == draft) mutableChatVoiceDraft.value = null
                    if (!abandonedSubmission) mutableChatRecordingState.value = NqrbChatRecordingState.Idle
                    launch { resumeChatOnline(conversationId = conversationId) }
                } else if (abandonedSubmission || draft.owner != chat.state.value.account) {
                    chatVoiceRecorder.discard(draft)
                } else mutableChatRecordingState.value = NqrbChatRecordingState.StorageUnavailable
            } finally { submittingDraft = null; mutableChatSubmitting.value = false }
        }
    }

    fun playChatVoice(message: ChatMessage) {
        val transferId = message.voiceTransferId ?: return
        val scope = chat.state.value.account ?: return
        val binding = chat.state.value.accountGeneration
        val active = chatPlaybackIntent.value
        if (active.key == transferId && active.job?.isCompleted == false) {
            toggleCurrentChatVoicePlayback()
            return
        }
        val queue = chatVoiceQueueFrom(message)
        launchChatPlayback(transferId, message.conversationId) { intent ->
            playChatVoiceQueue(scope, binding, intent, queue)
        }
    }

    private fun chatVoiceQueueFrom(start: ChatMessage): List<QueuedChatVoice> {
        val conversation = chat.state.value.conversations.firstOrNull { it.conversationId == start.conversationId }
        val title = conversation?.counterpartDisplayName?.takeIf(String::isNotBlank).orEmpty()
        val rows = chat.state.value.timeline(start.conversationId)
        val startIndex = rows.indexOfFirst { it.message?.messageId == start.messageId }
        val messages = if (startIndex >= 0) rows.drop(startIndex).map { it.message } else listOf(start)
        return messages.takeWhile { it?.kind == "voice" && it.voiceTransferId != null }
            .filterNotNull()
            .map { QueuedChatVoice(it, title) }
            .ifEmpty { listOf(QueuedChatVoice(start, title)) }
    }

    private suspend fun playChatVoiceQueue(scope: com.botglobal.mobile.platform.chat.ChatAccountScope, binding: Long,
        intent: Long, queue: List<QueuedChatVoice>, startIndex: Int = 0) {
        var index = startIndex
        while (index < queue.size && intent == chatPlaybackIntent.value.generation &&
            chatPlaybackBindingIsCurrent(scope, binding) &&
            !chatPlaybackSuspended.value && calling.state.value.state !in OngoingCallStates) {
            val item = queue[index]
            val key = resolveChatVoiceKey(scope, binding, intent, item.message) ?: return
            while (true) {
                val previous = chatPlaybackIntent.value
                if (previous.generation != intent) return
                if (chatPlaybackIntent.compareAndSet(previous, previous.copy(
                    key = item.message.voiceTransferId, queue = PlaybackQueue(queue, index, key)))) break
            }
            mutableChatVoicePlayback.value = NqrbChatVoicePlaybackState(
                conversationId = item.message.conversationId,
                title = item.title,
                key = key,
                durationMilliseconds = item.message.voiceDurationMilliseconds ?: 0,
                queuePosition = index + 1,
                queueTotal = queue.size,
            )
            if (!chatVoicePlayer.play(scope, key)) {
                mutableChatRecordingState.value = NqrbChatRecordingState.PlaybackUnavailable
                return
            }
            if (!awaitChatVoiceCompletion(intent, key)) return
            index += 1
        }
        if (intent == chatPlaybackIntent.value.generation) mutableChatVoicePlayback.value = null
    }

    private suspend fun awaitChatVoiceCompletion(intent: Long, key: String): Boolean {
        val terminal = chatVoicePlayer.state.first {
            intent != chatPlaybackIntent.value.generation || it.key == key && it.phase in setOf(ChatPlaybackPhase.Completed, ChatPlaybackPhase.Failed)
        }
        return intent == chatPlaybackIntent.value.generation && terminal.phase == ChatPlaybackPhase.Completed
    }

    private suspend fun resolveChatVoiceKey(scope: com.botglobal.mobile.platform.chat.ChatAccountScope, binding: Long,
        intent: Long, message: ChatMessage): String? {
        if (!chatPlaybackBindingIsCurrent(scope, binding)) return null
        val transferId = message.voiceTransferId ?: return null
        val existing = chat.state.value.localVoiceKeys[transferId]
        if (existing == null) chatVoicePlayer.stop()
        val key = existing ?: try { chat.downloadVoice(message)?.localKey }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        return key?.takeIf {
            intent == chatPlaybackIntent.value.generation && chatPlaybackBindingIsCurrent(scope, binding) &&
                !chatPlaybackSuspended.value && calling.state.value.state !in OngoingCallStates
        }
    }

    private fun chatPlaybackBindingIsCurrent(scope: com.botglobal.mobile.platform.chat.ChatAccountScope, binding: Long): Boolean =
        binding == chat.state.value.accountGeneration && chat.state.value.account == scope &&
            (sessionAvailability == null || sessionAvailability.availability.value == appliedAvailability)

    fun dismissChatVoiceState() {
        if (chatRecordingIntent.value.phase == ChatRecordingIntentPhase.Starting) {
            cancelChatRecording()
        } else if (mutableChatRecordingState.value != NqrbChatRecordingState.Recording) {
            mutableChatRecordingState.value = if (mutableChatVoiceDraft.value == null) {
                NqrbChatRecordingState.Idle
            } else {
                NqrbChatRecordingState.Preview
            }
        }
    }

    fun selectTopLevel(destination: NqrbDestination): Boolean {
        require(destination in TOP_LEVEL_DESTINATIONS) { "Destination is not a top-level NQRB destination." }
        if (identity.state.value !is FederatedAuthenticationState.SignedIn) return false
        invalidateDirectChatEntry()
        navigation.selectTopLevel(destination)
        if (destination == NqrbDestination.Home) { refreshCallingDirectory(); refreshHomeCallActivity() }
        if (destination == NqrbDestination.People) {
            refreshContactBook()
            refreshCallingDirectory()
        }
        if (destination == NqrbDestination.History) {
            markCallHistorySeen()
            refreshCallingDirectory()
            refreshCallHistory()
        }
        if (destination == NqrbDestination.Notifications) markAllNotificationsRead()
        if (destination == NqrbDestination.Profile) refreshAccountProfile()
        updateForegroundDirectoryRefresh()
        callActionScope.launch { requestPendingReviewIfReady() }
        return true
    }

    fun markAllNotificationsRead() {
        callActionScope.launch { notificationInbox.markAllRead() }
    }

    private fun markMissedCall(callId: String) {
        if (navigation.current == NqrbDestination.History) {
            acknowledgedMissedCallIds += callId
            transientMissedCallIds -= callId
            mutableMissedCallBadgeCount.value = 0
            return
        }
        if (callId !in acknowledgedMissedCallIds && transientMissedCallIds.add(callId)) {
            mutableMissedCallBadgeCount.value = unseenMissedCallIds(callActivity.state.value.history).size
        }
    }

    private fun refreshMissedCallBadgeFromHistory(history: List<com.botglobal.mobile.platform.calling.CallHistoryItem>) {
        if (navigation.current == NqrbDestination.History) {
            markCallHistorySeen(history)
        } else {
            mutableMissedCallBadgeCount.value = unseenMissedCallIds(history).size
        }
    }

    private fun markCallHistorySeen(history: List<com.botglobal.mobile.platform.calling.CallHistoryItem> = callActivity.state.value.history) {
        acknowledgedMissedCallIds += history.filter(::isMissedCallHistoryItem).map { it.callId }
        acknowledgedMissedCallIds += transientMissedCallIds
        transientMissedCallIds.clear()
        mutableMissedCallBadgeCount.value = 0
    }

    private fun unseenMissedCallIds(history: List<com.botglobal.mobile.platform.calling.CallHistoryItem>): Set<String> =
        (transientMissedCallIds + history.filter(::isMissedCallHistoryItem).map { it.callId })
            .filterNot { it in acknowledgedMissedCallIds }
            .toSet()

    private fun isMissedCallHistoryItem(item: com.botglobal.mobile.platform.calling.CallHistoryItem): Boolean =
        item.outcome.equals("missed", ignoreCase = true)

    fun refreshAccountProfile() {
        callActionScope.launch { loadAccountProfileForCurrentSession() }
    }

    private suspend fun loadAccountProfileForCurrentSession() {
        val request = accountProfileLifecycleMutex.withLock {
            val authenticated = identity.state.value as? FederatedAuthenticationState.SignedIn
            if (authenticated == null) {
                accountProfileRequestGeneration++
                mutableAccountProfileState.value = NqrbAccountProfileState.Hidden
                null
            } else {
                AccountProfileRequest(
                    generation = ++accountProfileRequestGeneration,
                    session = authenticated.session,
                ).also {
                    mutableAccountProfileState.value = NqrbAccountProfileState.Loading
                }
            }
        } ?: return

        val result = accountProfile.load(request.session)
        accountProfileLifecycleMutex.withLock {
            val currentSession = (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session
            if (request.generation != accountProfileRequestGeneration || currentSession != request.session) {
                return
            }

            when (result) {
                is NqrbAccountProfileResult.Available ->
                    mutableAccountProfileState.value = NqrbAccountProfileState.Available(result.profile)
                NqrbAccountProfileResult.AuthenticationRequired -> {
                    accountProfileRequestGeneration++
                    mutableAccountProfileState.value = NqrbAccountProfileState.Hidden
                    interruptChatRecording(NqrbChatRecordingState.Idle)
                    chatActivityPublisher.releaseAndAwait()
                    identity.logout()
                    chat.bind(null)
                    navigation.reset(NqrbDestination.SignIn)
                }
                NqrbAccountProfileResult.RetryableFailure ->
                    mutableAccountProfileState.value = NqrbAccountProfileState.Failed
            }
        }
    }

    private suspend fun invalidateAccountProfileRequests(hideProfile: Boolean): AccountProfileInvalidation =
        accountProfileLifecycleMutex.withLock {
            val invalidation = AccountProfileInvalidation(
                generation = ++accountProfileRequestGeneration,
                session = (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session,
                wasLoading = mutableAccountProfileState.value == NqrbAccountProfileState.Loading,
            )
            if (hideProfile) {
                mutableAccountProfileState.value = NqrbAccountProfileState.Hidden
            }
            invalidation
        }

    private suspend fun markInvalidatedLoadingProfileAsFailed(invalidation: AccountProfileInvalidation) {
        accountProfileLifecycleMutex.withLock {
            val currentSession = (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session
            if (invalidation.wasLoading &&
                invalidation.generation == accountProfileRequestGeneration &&
                invalidation.session == currentSession
            ) {
                mutableAccountProfileState.value = NqrbAccountProfileState.Failed
            }
        }
    }

    fun canUseHome(): Boolean = identity.state.value is FederatedAuthenticationState.SignedIn

    private suspend fun requiresUpdate(): Boolean {
        val decision = runCatching {
            UpdatePolicyEngine.decide(updatePolicy.versionPolicy(currentVersion, platform))
        }.getOrNull() ?: return false
        return if (decision.mode == UpdateMode.Required) {
            mutableRequiredUpdateMessage.value = decision.message
            mutableRequiredUpdateDestination.value = decision.storeDestination
            true
        } else {
            mutableRequiredUpdateMessage.value = decision.message.takeIf { decision.mode == UpdateMode.Optional }
            mutableRequiredUpdateDestination.value = decision.storeDestination.takeIf { decision.mode == UpdateMode.Optional }
            false
        }
    }

    private fun isCurrentSession(session: MobileSession): Boolean =
        (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session == session

    private fun queueIncomingContactLookup(snapshot: CallSessionSnapshot) {
        if (snapshot.direction != CallDirection.Incoming || snapshot.state != CallState.Ringing) return
        val callId = snapshot.callId?.value ?: return
        val membershipId = snapshot.participant?.membershipId?.takeIf(String::isNotBlank) ?: return
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        if (!requestedCallContacts.add(callId)) return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.resolveContactForCall(session, membershipId)
        }
    }

    private suspend fun signedInSessionForAction(expected: MobileSession): MobileSession? {
        sessionAvailability?.let { source ->
            if (!renewChatAuthority()) return null
            return (source.availability.value as? NqrbSessionAvailability.Online)?.session
                ?.takeIf { it.sameAccountAs(expected) }
        }
        val current = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return null
        if (!current.session.sameAccountAs(expected)) return null
        if (!current.session.accessExpiresSoon()) return current.session
        return sessionRenewalMutex.withLock {
            val latest = identity.state.value as? FederatedAuthenticationState.SignedIn
                ?: return@withLock null
            if (!latest.session.sameAccountAs(expected)) return@withLock null
            if (!latest.session.accessExpiresSoon()) return@withLock latest.session
            val refreshed = identity.refreshSignedInSession()
            val afterRefresh = identity.state.value as? FederatedAuthenticationState.SignedIn
            if (afterRefresh == null) {
                contactBook.clear()
                navigation.reset(NqrbDestination.SignIn)
                return@withLock null
            }
            if (!afterRefresh.session.sameAccountAs(expected)) return@withLock null
            (refreshed ?: afterRefresh.session).takeUnless(MobileSession::accessExpiresSoon)
        }
    }

    fun onForeground() {
        onCallHostResumed()
        chatPlaybackSuspended.value = false
        foreground = true
        when (navigation.current) {
            NqrbDestination.ChatThread -> chat.state.value.selectedConversationId?.let {
                bindChatActivity(it)
                startForegroundChatRefresh(it)
            }
            NqrbDestination.Chats -> startForegroundChatRefresh(null)
            else -> stopForegroundChatRefresh()
        }
        updateForegroundDirectoryRefresh()
        foregroundRefreshJob?.cancel()
        foregroundRefreshJob = callActionScope.launch {
            requestReviewIfReady(ReviewTrigger.Foreground)
            while (isActive) {
                if (startupState.value == NqrbStartupState.Ready &&
                    identity.state.value is FederatedAuthenticationState.SignedIn &&
                    (sessionAvailability == null || sessionAvailability.availability.value is NqrbSessionAvailability.Online)
                ) {
                    runCatching { calling.connectSignaling() }
                }
                refreshVisibleData()
                runCatching {
                    if (localChatAvailable()) resumeChatOnline()
                    visibleChatRead?.let { (conversation, sequence) -> markChatRead(conversation, sequence) }
                }
                delay(5 * 60 * 1000L)
            }
        }
    }

    fun onBackground(preserveMicrophoneAttempt: Boolean = false) {
        if (!preserveMicrophoneAttempt) onCallHostStopped()
        chatPlaybackSuspended.value = true
        val playbackIntent = invalidateChatPlayback()
        interruptChatRecording(NqrbChatRecordingState.BackgroundInterrupted)
        chatActivityPublisher.release()
        foreground = false
        stopForegroundChatRefresh()
        stopForegroundDirectoryRefresh()
        foregroundRefreshJob?.cancel()
        foregroundRefreshJob = null
        callActionScope.launch {
            if (chatPlaybackIntent.value.generation == playbackIntent) chatVoicePlayer.stop()
        }
    }

    private fun startForegroundChatRefresh(conversationId: String?) {
        if (!foreground || !localChatAvailable()) return
        if (foregroundChatRefreshJob?.isActive == true && foregroundChatRefreshConversationId == conversationId) return
        foregroundChatRefreshJob?.cancel()
        foregroundChatRefreshConversationId = conversationId
        foregroundChatRefreshJob = callActionScope.launch {
            while (isActive) {
                runCatching { resumeChatOnline(conversationId = conversationId) }
                delay(if (conversationId == null) 15_000L else 3_500L)
            }
        }
    }

    private fun stopForegroundChatRefresh() {
        foregroundChatRefreshJob?.cancel()
        foregroundChatRefreshJob = null
        foregroundChatRefreshConversationId = null
    }

    private fun updateForegroundDirectoryRefresh() {
        if (foreground && navigation.current in LiveDirectoryRefreshDestinations) {
            startForegroundDirectoryRefresh()
        } else {
            stopForegroundDirectoryRefresh()
        }
    }

    private fun startForegroundDirectoryRefresh() {
        if (!foreground || navigation.current !in LiveDirectoryRefreshDestinations) return
        if (foregroundDirectoryRefreshJob?.isActive == true) return
        foregroundDirectoryRefreshJob = callActionScope.launch {
            while (isActive) {
                delay(15_000L)
                if (startupState.value == NqrbStartupState.Ready &&
                    identity.state.value is FederatedAuthenticationState.SignedIn &&
                    navigation.current in LiveDirectoryRefreshDestinations
                ) {
                    refreshCallingDirectory()
                }
            }
        }
    }

    private fun stopForegroundDirectoryRefresh() {
        foregroundDirectoryRefreshJob?.cancel()
        foregroundDirectoryRefreshJob = null
    }

    private suspend fun refreshVisibleData() {
        if (startupState.value != NqrbStartupState.Ready) return
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        val session = signedInSessionForAction(signedIn.session) ?: return
        when (navigation.current) {
            NqrbDestination.Home, NqrbDestination.People -> {
                if (navigation.current == NqrbDestination.Home) refreshHomeCallActivity()
                contactBook.load(session)
                contactBook.loadBlockedAccounts(session)
                refreshCallingDirectory()
            }
            NqrbDestination.History -> {
                callActivity.loadHistory()
                refreshCallingDirectory()
            }
            NqrbDestination.Profile -> loadAccountProfileForCurrentSession()
            else -> Unit
        }
    }

    fun refreshHomeCallActivity() {
        if (!homeCallActivity.available) return
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: run { homeCallActivity.clear(); return }
        val owner = signedIn.session.homeOwner()
        val epoch = callAccountEpoch.value
        homeCallActivity.changeOwner(owner)
        if (sessionAvailability != null && sessionAvailability.availability.value !is NqrbSessionAvailability.Online) {
            homeCallActivity.setOffline(owner)
            return
        }
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (epoch != callAccountEpoch.value || session.homeOwner() != owner) return@launch
            homeCallActivity.refresh(owner) {
                epoch == callAccountEpoch.value &&
                    (identity.state.value as? FederatedAuthenticationState.SignedIn)?.session?.homeOwner() == owner &&
                    (sessionAvailability == null || (sessionAvailability.availability.value as? NqrbSessionAvailability.Online)?.session?.homeOwner() == owner)
            }
        }
    }

    fun refreshCallingDirectory() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            if (!isCurrentSession(signedIn.session)) return@launch
            callingDirectory.refresh(signedIn.session.identity.membershipId)
        }
    }

    fun refreshContactBook() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.load(session)
            contactBook.loadBlockedAccounts(session)
        }
    }

    fun refreshBlockedAccounts() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.loadBlockedAccounts(session)
        }
    }

    fun blockNqrbAccount(membershipId: String) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.block(session, membershipId)) refreshCallingDirectory()
        }
    }

    fun unblockNqrbAccount(membershipId: String) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.unblock(session, membershipId)) refreshCallingDirectory()
        }
    }

    fun loadMoreNqrbContacts() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.loadMoreContacts(session)
        }
    }

    fun searchNqrbUsers(query: String) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        if (query.trim().length < 2) {
            callActionScope.launch {
                if (isCurrentSession(signedIn.session)) contactBook.search(signedIn.session, query)
            }
            return
        }
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.search(session, query)
        }
    }

    fun loadMoreNqrbSearchResults() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.loadMoreSearchResults(session)
        }
    }

    fun addNqrbContact(membershipId: String) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.add(session, membershipId)) {
                refreshCallingDirectory()
            }
        }
    }

    fun addNqrbContactFromCallHistory(callId: String, counterpartMembershipId: String? = null) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        val contactKey = counterpartMembershipId?.takeIf { it.isNotBlank() } ?: callId
        if (contactKey in mutableAddedHistoryContactCalls.value || !pendingHistoryContactAdds.add(contactKey)) return
        callActionScope.launch {
            try {
                val session = signedInSessionForAction(signedIn.session) ?: return@launch
                if (contactBook.addFromCallHistory(session, callId)) {
                    mutableAddedHistoryContactCalls.value = mutableAddedHistoryContactCalls.value + contactKey
                    refreshCallingDirectory()
                    callActivity.loadHistory()
                    if (callActivity.state.value.selected?.callId == callId) callActivity.loadDetail(callId)
                }
            } finally {
                pendingHistoryContactAdds.remove(contactKey)
            }
        }
    }

    fun selectCallHistoryFilter(filter: CallHistoryFilter) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            if (signedInSessionForAction(signedIn.session) != null) callActivity.loadHistory(filter)
        }
    }

    fun removeNqrbContact(membershipId: String) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.remove(session, membershipId)) {
                mutableAddedHistoryContactCalls.value = mutableAddedHistoryContactCalls.value - membershipId
                refreshCallingDirectory()
                callActivity.loadHistory()
            }
        }
    }

    suspend fun updateNqrbContactNickname(membershipId: String, nickname: String?): Boolean {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return false
        val session = signedInSessionForAction(signedIn.session) ?: return false
        return contactBook.updateNickname(session, membershipId, nickname)
    }

    fun createNqrbInvite() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.createInvite(session)
        }
    }

    fun toggleAccountInviteDetails() = contactBook.toggleAccountInviteDetails()

    fun toggleGuestCallDetails() = contactBook.toggleGuestCallDetails()

    fun createNqrbGuestCallInvite() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.createGuestCallInvite(session)
        }
    }

    fun revokeNqrbGuestCallInvite() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            contactBook.revokeGuestCallInvite(session)
        }
    }

    fun updateNqrbInviteCodeInput(value: String) {
        contactBook.updateInviteCodeInput(value)
    }

    fun previewNqrbInvite() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.previewInvite(session)) {
                pendingInviteCode = null
            }
        }
    }

    fun acceptNqrbInvite() {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.acceptInvite(session)) {
                pendingInviteCode = null
                refreshCallingDirectory()
            }
        }
    }

    fun cancelNqrbInviteConfirmation() {
        contactBook.clearInvitePreview()
    }

    fun handleNqrbInviteLink(codeOrLink: String) {
        val normalized = normalizeInviteCode(codeOrLink)
        if (normalized.isBlank()) return
        pendingInviteCode = normalized
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
        if (signedIn == null) {
            navigation.reset(NqrbDestination.SignIn)
            contactBook.updateInviteCodeInput(normalized)
            return
        }

        navigation.selectTopLevel(NqrbDestination.People)
        contactBook.updateInviteCodeInput(normalized)
        callActionScope.launch {
            val session = signedInSessionForAction(signedIn.session) ?: return@launch
            if (contactBook.previewInvite(session, normalized)) {
                pendingInviteCode = null
            }
        }
    }

    private suspend fun processPendingInvite(session: MobileSession): Boolean {
        val code = pendingInviteCode ?: return false
        contactBook.updateInviteCodeInput(code)
        if (contactBook.previewInvite(session, code)) {
            pendingInviteCode = null
        }
        return true
    }

    fun refreshCallHistory() { withRenewedSession { callActivity.loadHistory() } }
    fun loadMoreCallHistory() { withRenewedSession { callActivity.loadNextHistoryPage() } }
    fun openCallDetail(callId: String) { withRenewedSession { callActivity.loadDetail(callId) } }
    fun closeCallDetail() = callActivity.clearDetail()
    fun resetUsage() { callActionScope.launch { callActivity.resetUsage() } }

    private fun withRenewedSession(action: suspend () -> Unit) {
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn ?: return
        callActionScope.launch {
            if (signedInSessionForAction(signedIn.session) != null) action()
        }
    }

    fun requestOutgoingCall(participant: CallableParticipant) {
        if (calling.state.value.state in OngoingCallStates) {
            mutableShowCurrentCallRequests.tryEmit(Unit)
            return
        }
        val signedIn = identity.state.value as? FederatedAuthenticationState.SignedIn
            ?: return
        if (participant.membershipId == signedIn.session.identity.membershipId) return
        if (contactBook.state.value.blockedAccounts.any { it.membershipId == participant.membershipId }) return
        beginMicrophoneAttempt(participant = participant)
    }

    fun requestAcceptIncomingCall() {
        calling.state.value.callId?.let(::requestAcceptIncomingCall)
    }

    fun requestAcceptIncomingCall(callId: CallId) { beginMicrophoneAttempt(callId = callId) }

    fun requestAcceptIncomingCall(callId: CallId, owner: com.botglobal.mobile.platform.calling.CallOwner): Boolean =
        beginMicrophoneAttempt(callId = callId, expectedOwner = owner)

    fun showIncomingCall(callId: CallId, owner: com.botglobal.mobile.platform.calling.CallOwner) {
        callActionScope.launch {
            if (calling.incomingOwner(callId) == owner && calling.state.value.callId == callId)
                mutableShowCurrentCallRequests.tryEmit(Unit)
        }
    }

    /** View-only handoff; never consumes a capability or creates an Answer intent. */
    fun showCurrentCall(callId: CallId) {
        if (calling.state.value.callId == callId && calling.state.value.state in OngoingCallStates)
            mutableShowCurrentCallRequests.tryEmit(Unit)
    }

    fun confirmIncomingCallPresented(callId: CallId) {
        callActionScope.launch { calling.confirmIncomingPresented(callId) }
    }

    private fun beginMicrophoneAttempt(callId: CallId? = null, participant: CallableParticipant? = null,
        expectedOwner: com.botglobal.mobile.platform.calling.CallOwner? = null): Boolean {
        val principal = callPrincipal() ?: return false
        if (mutableAccountActionState.value in setOf(NqrbAccountActionState.SigningOut, NqrbAccountActionState.Deleting)) return false
        val attempt = MicrophoneAttempt(increment(microphoneSerial), principal, callAccountEpoch.value, callHostEpoch.value,
            callAccountAuthorityEpoch(), callId, participant)
        microphoneUi.value = MicrophoneUi(attempt)
        callActionScope.launch {
            val bound = if (callId != null) {
                val owner = calling.incomingOwner(callId) ?: return@launch
                if (expectedOwner != null && owner != expectedOwner) return@launch
                val next = attempt.copy(owner = owner)
                if (!changeMicrophoneAttempt(attempt, next)) return@launch
                next
            } else attempt
            if (!microphoneCurrent(bound)) return@launch
            if (bound.callId != null) mutableShowCurrentCallRequests.tryEmit(Unit)
            val permission = permissions.state(PermissionKind.Microphone)
            if (!microphoneCurrent(bound)) return@launch
            when (permission) {
                PermissionState.Granted -> dispatchMicrophoneAttempt(bound)
                PermissionState.Unknown, PermissionState.Denied -> changeMicrophoneAttempt(bound, bound, explanation = true)
                PermissionState.PermanentlyDenied, PermissionState.Unavailable -> changeMicrophoneAttempt(bound, bound, blocked = true)
            }
        }
        return true
    }

    private fun microphoneTargetCurrent(attempt: MicrophoneAttempt): Boolean =
        if (attempt.callId == null) calling.state.value.state !in OngoingCallStates else
        calling.state.value.let { it.callId == attempt.callId && it.direction == CallDirection.Incoming &&
            (it.state == CallState.Ringing || (attempt.admitted && it.state in setOf(CallState.Answering, CallState.Connecting, CallState.Active))) }

    fun microphoneExplanationTargets(callId: CallId): Boolean = microphoneUi.value.let {
        it.explanation && it.attempt?.callId == callId && it.attempt.owner != null
    }

    private fun microphoneCurrent(attempt: MicrophoneAttempt): Boolean =
        microphoneUi.value.attempt == attempt && callPrincipal() == attempt.principal &&
            callAccountAuthorityEpoch() == attempt.durableEpoch &&
            callAccountEpoch.value == attempt.accountEpoch && callHostEpoch.value == attempt.hostEpoch &&
            mutableAccountActionState.value !in setOf(NqrbAccountActionState.SigningOut, NqrbAccountActionState.Deleting) &&
            microphoneTargetCurrent(attempt)

    private suspend fun dispatchMicrophoneAttempt(attempt: MicrophoneAttempt, allowPermissionResume: Boolean = false) {
        if (!microphoneCurrent(attempt)) return
        if (!callHostResumed.value && !allowPermissionResume) return
        // Only this explicit OS result may wait for its original host to resume.
        kotlinx.coroutines.flow.combine(callHostResumed, microphoneUi) { resumed, current ->
            resumed || current.attempt != attempt
        }.first { it }
        fun permitted() = microphoneCurrent(attempt) && callHostResumed.value
        if (permissions.state(PermissionKind.Microphone) != PermissionState.Granted) return
        if (!permitted()) return
        if (attempt.callId != null && attempt.owner != null) {
            if (calling.incomingOwner(attempt.callId) != attempt.owner || !permitted()) return
            val admitted = attempt.copy(admitted = true)
            if (!changeMicrophoneAttempt(attempt, admitted)) return
            try { onAcceptIncomingCall(attempt.callId, attempt.owner) { microphoneCurrent(admitted) && callHostResumed.value } }
            finally { changeMicrophoneAttempt(admitted, null) }
        } else attempt.participant?.let { if (permitted()) startSelectedCall(it) }
        changeMicrophoneAttempt(attempt, null)
    }

    fun continueAfterMicrophoneExplanation() = continueAfterMicrophoneExplanation(microphoneUi.value.attempt?.nonce)

    fun continueAfterMicrophoneExplanation(nonce: Long?) {
        val shown = microphoneUi.value.attempt?.takeIf { it.nonce == nonce && !it.requesting } ?: return
        val requesting = shown.copy(requesting = true)
        if (!changeMicrophoneAttempt(shown, requesting)) return
        callActionScope.launch {
            if (!microphoneCurrent(requesting)) return@launch
            val result = microphonePermissionRequestMutex.withLock {
                if (!microphoneCurrent(requesting)) return@launch
                permissions.requestAfterExplanation(PermissionKind.Microphone)
            }
            if (microphoneCurrent(requesting)) {
                if (result == PermissionState.Granted) dispatchMicrophoneAttempt(requesting, allowPermissionResume = true)
                else changeMicrophoneAttempt(requesting, null, blocked = true)
            }
            requestPendingReviewIfReady()
        }
    }

    fun setCallMuted(muted: Boolean) {
        callActionScope.launch { calling.setMuted(muted) }
    }

    fun requestCallRoute(route: CallAudioRoute) {
        callActionScope.launch { calling.requestRoute(route) }
    }

    fun endCall(reason: CallTerminationReason = CallTerminationReason.Local) {
        invalidateMicrophoneAttempt()
        callActionScope.launch { calling.end(reason) }
    }

    fun rejectIncomingCall() {
        calling.state.value.callId?.let(::rejectIncomingCall)
    }

    fun rejectIncomingCall(callId: CallId) {
        val principal = callPrincipal() ?: return
        val epoch = callAccountEpoch.value
        val durable = callAccountAuthorityEpoch()
        microphoneUi.value.attempt?.takeIf { it.callId == callId }?.let { changeMicrophoneAttempt(it, null) }
        fun current() = callPrincipal() == principal && callAccountEpoch.value == epoch && callAccountAuthorityEpoch() == durable &&
            mutableAccountActionState.value !in setOf(NqrbAccountActionState.SigningOut, NqrbAccountActionState.Deleting)
        callActionScope.launch {
            val owner = calling.incomingOwner(callId) ?: return@launch
            if (current()) onRejectIncomingCall(callId, owner, ::current)
        }
    }

    fun dismissCallStatus() {
        callActionScope.launch { calling.dismissTerminal() }
    }

    fun cancelMicrophoneExplanation() = cancelMicrophoneExplanation(microphoneUi.value.attempt?.nonce)

    fun cancelMicrophoneExplanation(nonce: Long?) {
        val shown = microphoneUi.value.attempt?.takeIf { it.nonce == nonce } ?: return
        if (!changeMicrophoneAttempt(shown, null)) return
        callActionScope.launch { requestPendingReviewIfReady() }
    }

    fun setReviewWorkflowActive(key: String, active: Boolean) {
        require(key.isNotBlank()) { "Review workflow key is required." }
        reviewWorkflowBlockers.value = if (active) {
            reviewWorkflowBlockers.value + key
        } else {
            reviewWorkflowBlockers.value - key
        }
        if (!active) callActionScope.launch { requestPendingReviewIfReady() }
    }

    private suspend fun requestReviewIfReady(trigger: ReviewTrigger) {
        if (pendingReviewTrigger == null) pendingReviewTrigger = trigger
        requestPendingReviewIfReady()
    }

    private suspend fun requestPendingReviewIfReady() {
        val trigger = pendingReviewTrigger ?: return
        if (!isReviewReadyForLaunch() || reviews == null) return
        when (reviews.tryRequest(trigger, ::isReviewReadyForLaunch)) {
            ReviewAttemptResult.Launched,
            ReviewAttemptResult.Failed,
            -> pendingReviewTrigger = null
            ReviewAttemptResult.AlreadyRunning,
            ReviewAttemptResult.Deferred,
            ReviewAttemptResult.NotEligible,
            -> Unit
        }
    }

    private fun isReviewReadyForLaunch(): Boolean =
        foreground &&
            startupState.value == NqrbStartupState.Ready &&
            identity.state.value is FederatedAuthenticationState.SignedIn &&
            !microphoneUi.value.explanation &&
            !microphoneUi.value.blocked &&
            mutableAccountActionState.value == NqrbAccountActionState.Idle &&
            mutableAccountProfileState.value != NqrbAccountProfileState.Loading &&
            reviewWorkflowBlockers.value.isEmpty() &&
            calling.state.value.state in ReviewReadyCallStates

    private suspend fun startSelectedCall(participant: CallableParticipant) {
        calling.start(
            OutgoingCallRequest(
                applicationContext = "nqrb",
                callee = CallParticipant(
                    participant.membershipId,
                    participant.displayName,
                ),
            ),
        )
    }

    companion object {
        const val DEFAULT_LANGUAGE = "ar"
        private val OngoingCallStates = setOf(
            CallState.Preparing, CallState.Connecting, CallState.Ringing, CallState.Answering,
            CallState.Active, CallState.Reconnecting, CallState.Ending,
        )
        val TOP_LEVEL_DESTINATIONS = setOf(
            NqrbDestination.Home,
            NqrbDestination.History,
            NqrbDestination.Notifications,
            NqrbDestination.People,
            NqrbDestination.Profile,
        )
        private val LiveDirectoryRefreshDestinations = setOf(
            NqrbDestination.Home,
            NqrbDestination.History,
            NqrbDestination.People,
            NqrbDestination.Chats,
            NqrbDestination.ChatThread,
        )
        private val ReviewReadyCallStates = setOf(
            CallState.Idle,
            CallState.Rejected,
            CallState.Cancelled,
            CallState.Missed,
            CallState.Expired,
            CallState.Ended,
            CallState.Failed,
        )
        private const val ChatStorageDisclosureKey = "chat_voice_storage_disclosure"

        private fun unavailableCalling(): CallSessionController {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val signaling = object : VoiceSignalingTransport {
                override val signals = emptyFlow<com.botglobal.mobile.platform.voice.VoiceSignal>()
                override suspend fun iceConfiguration(roomId: String) = VoiceIceConfiguration(emptyList(), "")
                override suspend fun join(roomId: String, generation: Long) = VoiceJoinResult(roomId, generation, "", false, false)
                override suspend fun leave(roomId: String, generation: Long) = Unit
                override suspend fun offer(roomId: String, generation: Long, sessionDescription: String) = Unit
                override suspend fun answer(roomId: String, generation: Long, sessionDescription: String) = Unit
                override suspend fun iceCandidate(roomId: String, generation: Long, candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
                override suspend fun muted(roomId: String, generation: Long, muted: Boolean) = Unit
            }
            val room = ManagedVoiceRoomController(scope, signaling, VoiceMediaPeerFactory { _, _, _ -> error("Calling unavailable") })
            return CallSessionController(
                scope,
                object : com.botglobal.mobile.platform.calling.CallSignaling {
                    override suspend fun startOutgoing(request: OutgoingCallRequest) = error("Calling unavailable")
                    override suspend fun end(callId: com.botglobal.mobile.platform.calling.CallId, reason: com.botglobal.mobile.platform.calling.CallTerminationReason) = Unit
                },
                room,
                UnavailableCallPlatformLifecycle,
            )
        }
    }

}

private data class AccountProfileRequest(
    val generation: Long,
    val session: MobileSession,
)

private data class AccountProfileInvalidation(
    val generation: Long,
    val session: MobileSession?,
    val wasLoading: Boolean,
)

private fun MobileSession.sameAccountAs(other: MobileSession): Boolean =
    identity.membershipId == other.identity.membershipId &&
        identity.applicationKey == other.identity.applicationKey

private fun MobileSession.accessExpiresSoon(): Boolean = runCatching {
    Instant.parse(accessExpiresAtUtc) <= Clock.System.now() + 1.minutes
}.getOrDefault(true)
