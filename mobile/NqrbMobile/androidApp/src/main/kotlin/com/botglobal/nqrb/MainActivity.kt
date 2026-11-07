package com.botglobal.nqrb

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Build
import android.media.RingtoneManager
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.app.NotificationManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.botglobal.mobile.platform.appearance.ResolvedAppearance
import com.botglobal.mobile.platform.appearance.AppearanceController
import com.botglobal.mobile.platform.appearance.AppearancePreference
import com.botglobal.mobile.platform.calling.CallingDirectoryController
import com.botglobal.mobile.platform.device.PermissionState
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.identity.AndroidGoogleCredentialProvider
import com.botglobal.mobile.platform.identity.FederatedIdentityController
import com.botglobal.mobile.platform.preferences.AndroidPreferenceStore
import com.botglobal.mobile.platform.reviews.AndroidPlayReviewPromptLauncher
import com.botglobal.mobile.platform.reviews.ReviewCoordinator
import com.botglobal.nqrb.app.state.NqrbContactBookController
import com.botglobal.nqrb.app.state.NqrbAppState
import com.botglobal.nqrb.app.state.NqrbPlayReviewPolicy
import com.botglobal.nqrb.app.state.NqrbRingtone
import com.botglobal.nqrb.app.state.NqrbRingtoneSettings
import com.botglobal.nqrb.app.ui.NqrbApp
import com.botglobal.nqrb.calling.NqrbOngoingCallService
import com.botglobal.nqrb.calling.NqrbRingtonePlayer
import com.botglobal.nqrb.calling.AndroidIncomingIntents
import com.botglobal.nqrb.calling.AndroidIncomingAction
import com.botglobal.nqrb.calling.AndroidIncomingReady
import com.botglobal.nqrb.calling.AndroidIncomingPermissionController
import com.botglobal.nqrb.calling.AndroidIncomingPermissionHost
import com.botglobal.nqrb.calling.AndroidIncomingReadyDelivery
import com.botglobal.nqrb.calling.incomingPrincipal
import com.botglobal.nqrb.app.ui.LocalNqrbIncomingPresentation
import androidx.compose.runtime.CompositionLocalProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException

class MainActivity : ComponentActivity() {
    private lateinit var appState: NqrbAppState
    private var isForeground = false
    private val incomingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var hasValidatedNetwork = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated && !hasValidatedNetwork) {
                hasValidatedNetwork = true
                runOnUiThread { if (isForeground) appState.onForeground() }
            } else if (!validated) {
                hasValidatedNetwork = false
            }
        }

        override fun onLost(network: Network) {
            hasValidatedNetwork = false
        }
    }
    private var notificationsEnabled by mutableStateOf(true)
    private val ringtonePreview by lazy { NqrbRingtonePlayer(this) }
    private val phoneRingtonePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val selected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            }
            selected?.let { uri ->
                val name = runCatching { RingtoneManager.getRingtone(this, uri)?.getTitle(this) }.getOrNull()
                appState.ringtone.selectDeviceTone(uri.toString(), name)
            }
        }
    }
    private val notificationPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { notificationsEnabled = callNotificationsEnabled() }
    private val permissionController = AndroidIncomingPermissionController(NqrbIncomingPermissionHost(this))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        configureIncomingCallPresentation(false)
        enableEdgeToEdge()
        val nqrbApplication = application as NqrbApplication
        val sessionVault = nqrbApplication.sessionVault
        val appearanceStore = AndroidPreferenceStore(this, "nqrb_appearance")
        val reviewStore = AndroidPreferenceStore(this, "nqrb_review")
        val chatPreferenceStore = AndroidPreferenceStore(this, "nqrb_chat")
        val savedAppearance = AppearancePreference.entries.firstOrNull {
            it.name == appearanceStore.string(AppearancePreferenceKey)
        } ?: AppearancePreference.Light
        appState = NqrbAppState(
            appearance = AppearanceController(
                initialPreference = savedAppearance,
                onPreferenceSelected = { appearanceStore.putString(AppearancePreferenceKey, it.name) },
            ),
            identity = FederatedIdentityController(
                credentials = AndroidGoogleCredentialProvider(this, BuildConfig.GOOGLE_SERVER_CLIENT_ID),
                gateway = nqrbApplication.incomingIdentityGateway,
            ),
            calling = nqrbApplication.callRuntime.session,
            callingDirectory = CallingDirectoryController(nqrbApplication.callingDirectoryApi),
            contactBook = NqrbContactBookController(nqrbApplication.contactBookApi),
            ringtone = NqrbRingtoneSettings(
                AndroidPreferenceStore(this, NqrbOngoingCallService.RingtonePreferences),
            ),
            callActivity = nqrbApplication.callActivity,
            homeCallActivity = nqrbApplication.homeCallActivity,
            chat = nqrbApplication.chat,
            chatVoiceRecorder = nqrbApplication.chatVoiceRecorder,
            chatVoicePlayer = nqrbApplication.chatVoicePlayer,
            notificationInbox = nqrbApplication.notificationInbox,
            push = nqrbApplication.firebaseMessagingRuntime,
            accountDeletion = nqrbApplication.accountDeletionApi,
            accountProfile = nqrbApplication.incomingAccountProfile,
            sessionAvailability = nqrbApplication.incomingAvailability,
            localAccountDataCleaner = nqrbApplication.localAccountDataCleaner,
            permissions = permissionController,
            openMicrophoneSettings = {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")))
            },
            reviews = ReviewCoordinator(
                preferenceStore = reviewStore,
                storageKey = "play_review_policy",
                policy = NqrbPlayReviewPolicy,
                launcher = AndroidPlayReviewPromptLauncher { if (!isFinishing && !isDestroyed) this else null },
                nowMillis = System::currentTimeMillis,
            ),
            updatePolicy = nqrbApplication.identityApi,
            chatPreferences = chatPreferenceStore,
            currentVersion = BuildConfig.VERSION_NAME,
            platform = "android",
            onBeforeAccountTeardown = { nqrbApplication.incomingTickets.revoke() },
            onAcceptIncomingCall = nqrbApplication.callRuntime::acceptIncoming,
            onRejectIncomingCall = nqrbApplication.callRuntime::rejectIncoming,
            callAccountAuthorityEpoch = { nqrbApplication.incomingTickets.account()?.epoch.orEmpty() },
        )
        nqrbApplication.callRuntime.incomingActionsAllowed = {
            appState.accountActionState.value !in setOf(
                com.botglobal.nqrb.app.state.NqrbAccountActionState.SigningOut,
                com.botglobal.nqrb.app.state.NqrbAccountActionState.Deleting)
        }
        nqrbApplication.incomingTickets.actionsAllowed = nqrbApplication.callRuntime.incomingActionsAllowed
        setContent {
            CompositionLocalProvider(LocalNqrbIncomingPresentation provides { callId, visible -> nqrbApplication.callRuntime.renderedIncoming(this@MainActivity, callId, visible) }) {
            NqrbApp(
                appState = appState,
                onResolvedAppearanceChanged = ::applySystemBarAppearance,
                onShareInvite = ::shareInvite,
                onPreviewRingtone = { ringtonePreview.play(it, looping = false, deviceToneUri = appState.ringtone.deviceToneUri) },
                onChoosePhoneRingtone = ::choosePhoneRingtone,
                onNotificationPermissionNeeded = ::requestNotificationPermission,
                notificationsEnabled = notificationsEnabled,
                onOpenNotificationSettings = ::openNotificationSettings,
                onOpenStoreDestination = ::openStoreDestination,
                callTime = ::androidCallTime,
            )
            }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
        handleInviteIntent(intent)
        handleChatNotificationIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        configureIncomingCallPresentation(false)
        handleInviteIntent(intent)
        handleChatNotificationIntent(intent)
        handleIncomingIntent(intent)
        (application as NqrbApplication).callRuntime.takeUnlockedView()?.let(appState::showCurrentCall)
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        if (!getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) configureIncomingCallPresentation(false)
        (application as NqrbApplication).callRuntime.resumeHost(this)
        (application as NqrbApplication).callRuntime.focusHost(this, hasWindowFocus())
        notificationsEnabled = callNotificationsEnabled()
        appState.onForeground()
        (application as NqrbApplication).callRuntime.takeUnlockedView()?.let(appState::showCurrentCall)
    }

    override fun onPause() {
        isForeground = false
        (application as NqrbApplication).callRuntime.pauseHost(this)
        appState.onCallHostPaused()
        appState.onBackground(preserveMicrophoneAttempt = true)
        super.onPause()
    }

    override fun onStop() {
        configureIncomingCallPresentation(false)
        appState.onCallHostStopped()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        (application as NqrbApplication).callRuntime.focusHost(this, hasFocus)
    }

    override fun onDestroy() {
        permissionController.destroy()
        incomingScope.cancel()
        appState.onCallHostStopped()
        (application as NqrbApplication).callRuntime.forgetHost(this)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        ringtonePreview.stop()
        super.onDestroy()
    }

    private fun shareInvite(message: String): Boolean = runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        startActivity(Intent.createChooser(send, null))
        true
    }.getOrDefault(false)

    companion object {
        internal const val ExtraNotificationDestination = "com.botglobal.nqrb.extra.NOTIFICATION_DESTINATION"
        internal const val ExtraChatConversationId = "com.botglobal.nqrb.extra.CHAT_CONVERSATION_ID"
        private const val ChatDestinationPrefix = "chat:"
        const val AppearancePreferenceKey = "appearance_preference"
    }

    private fun choosePhoneRingtone() {
        val existing = appState.ringtone.deviceToneUri?.let(Uri::parse)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val picker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existing)
        }
        phoneRingtonePicker.launch(picker)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) return
        val preferences = getSharedPreferences("nqrb_notification_permission", MODE_PRIVATE)
        if (preferences.getBoolean("prompted", false)) return
        preferences.edit().putBoolean("prompted", true).apply()
        notificationPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        val notifications = getSystemService(NotificationManager::class.java)
        val incomingChannelDisabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            notifications.getNotificationChannel(NqrbOngoingCallService.IncomingChannelId)?.importance ==
                NotificationManager.IMPORTANCE_NONE
        val settingsIntent = if (incomingChannelDisabled && notifications.areNotificationsEnabled()) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, NqrbOngoingCallService.IncomingChannelId)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        startActivity(settingsIntent)
    }

    private fun openStoreDestination(destination: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(destination)))
        }
    }

    private fun callNotificationsEnabled(): Boolean {
        val notifications = getSystemService(NotificationManager::class.java)
        return notifications.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                notifications.getNotificationChannel(NqrbOngoingCallService.IncomingChannelId)?.importance !=
                    NotificationManager.IMPORTANCE_NONE)
    }

    private fun applySystemBarAppearance(appearance: ResolvedAppearance) {
        val style = when (appearance) {
            ResolvedAppearance.Light -> SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
            ResolvedAppearance.Dark -> SystemBarStyle.dark(Color.TRANSPARENT)
        }
        enableEdgeToEdge(
            statusBarStyle = style,
            navigationBarStyle = style,
        )
    }

    private fun handleInviteIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "nqrb" && uri.host == "invite") {
            uri.pathSegments.firstOrNull()?.let(appState::handleNqrbInviteLink)
        }
    }

    private fun handleChatNotificationIntent(intent: Intent?) {
        val conversationId = intent?.getStringExtra(ExtraChatConversationId)
            ?.trim()
            ?.takeIf(::isOpaqueUuid)
            ?: intent?.getStringExtra(ExtraNotificationDestination)?.chatConversationId()
            ?: return
        appState.openChat(conversationId)
    }

    private fun String.chatConversationId(): String? =
        takeIf { it.startsWith(ChatDestinationPrefix) }
            ?.removePrefix(ChatDestinationPrefix)
            ?.takeIf(::isOpaqueUuid)

    private fun isOpaqueUuid(value: String) = runCatching { java.util.UUID.fromString(value) }.isSuccess

    private fun handleIncomingIntent(intent: Intent?) {
        intent?.let { AndroidIncomingIntents.forward(this, it) }?.let(::startActivity)
    }

    private fun configureIncomingCallPresentation(@Suppress("UNUSED_PARAMETER") showOverLockScreen: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false)
            setTurnScreenOn(false)
        } else {
            @Suppress("DEPRECATION")
            window.clearFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
    }
}

/** Shared by Nqrb's two hosts only; no shared permission or ENPO behavior changes. */
private class NqrbIncomingPermissionHost(private val activity: ComponentActivity) : AndroidIncomingPermissionHost {
    private val preferences by lazy { activity.getSharedPreferences("nqrb_microphone_permission", android.content.Context.MODE_PRIVATE) }
    private val history by lazy { com.botglobal.nqrb.calling.AndroidIncomingPermissionHistory(
        { preferences.getInt("actual_denials", 0) },
        { preferences.edit().putInt("actual_denials", it).apply() },
    ) }
    override fun state(permission: PermissionKind): PermissionState = if (permission != PermissionKind.Microphone) PermissionState.Unavailable
        else history.state(activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))
    override fun launch(key: String, permission: PermissionKind, result: (PermissionState) -> Unit): () -> Unit {
        val launcher = activity.activityResultRegistry.register(key, ActivityResultContracts.RequestPermission()) { granted ->
            result(history.outcome(granted && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)))
        }
        try { launcher.launch(Manifest.permission.RECORD_AUDIO) }
        catch (failure: Exception) { history.launchFailed(); launcher.unregister(); throw failure }
        return launcher::unregister
    }
}

/** Opaque, separate task: no instance of NqrbApp or its private social shell exists here. */
class NqrbIncomingCallActivity : ComponentActivity() {
    private val app get() = application as NqrbApplication
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val resumed = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val permissions = AndroidIncomingPermissionController(NqrbIncomingPermissionHost(this))
    private var target by mutableStateOf<AndroidIncomingReady?>(null)
    private var snapshot by mutableStateOf<com.botglobal.mobile.platform.calling.CallSessionSnapshot?>(null)
    private var admission = true
    private val mediaControls by lazy {
        com.botglobal.nqrb.calling.AndroidIncomingMediaControls(work, app.callRuntime.session, ::callHostCurrent)
    }
    private val actions by lazy {
        com.botglobal.nqrb.calling.AndroidIncomingHostActions(work, permissions, resumed, ::targetCurrent) { ready, current ->
            app.callRuntime.acceptIncoming(ready.ticket.callId, ready.owner, current)
        }
    }
    private fun callHostCurrent(ready: AndroidIncomingReady): Boolean = admission && target === ready &&
        app.incomingTickets.actionsAllowed() && app.incomingTickets.account() ==
            com.botglobal.nqrb.calling.AndroidIncomingAccount(ready.ticket.principal, ready.ticket.accountEpoch) &&
        app.callRuntime.session.state.value.callId == ready.ticket.callId &&
        com.botglobal.nqrb.calling.AndroidCallPlatformLifecycle.isOwnerCurrent(ready.owner)
    private fun authorityCurrent(ready: AndroidIncomingReady): Boolean = callHostCurrent(ready) &&
        System.currentTimeMillis() < minOf(ready.ticket.expiresAt, ready.proof.expiresAt)
    private fun targetCurrent(ready: AndroidIncomingReady): Boolean = authorityCurrent(ready) &&
        app.callRuntime.session.state.value.let { it.state in setOf(
            com.botglobal.mobile.platform.calling.CallState.Ringing, com.botglobal.mobile.platform.calling.CallState.Answering,
            com.botglobal.mobile.platform.calling.CallState.Connecting, com.botglobal.mobile.platform.calling.CallState.Active) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The platform manifest theme supplies an opaque first buffer, even before Compose exists.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        lockscreen(false)
        setContent {
            val prompt by actions.explanation.collectAsState()
            val blocked by actions.blocked.collectAsState()
            CompositionLocalProvider(LocalNqrbIncomingPresentation provides { callId, visible -> app.callRuntime.renderedIncoming(this@NqrbIncomingCallActivity, callId, visible) }) {
                val captured = target
                com.botglobal.nqrb.app.ui.NqrbCallOnlyScreen(snapshot,
                    com.botglobal.nqrb.app.ui.NqrbCallControls(
                        answer = { captured?.takeIf(::targetCurrent)?.let(actions::answer) },
                        reject = { captured?.takeIf(::targetCurrent)?.let { ready ->
                            actions.stop()
                            // The shared controller owns Ringing admission; our immutable authority
                            // fence survives its own authorized Ending reservation and wire wait.
                            work.launch { app.callRuntime.rejectIncoming(ready.ticket.callId, ready.owner) { authorityCurrent(ready) } }
                        } },
                        end = { captured?.takeIf { callHostCurrent(it) && app.callRuntime.session.state.value.state != com.botglobal.mobile.platform.calling.CallState.Ending }?.let { ready -> work.launch { app.callRuntime.session.end(ready.owner,
                            com.botglobal.mobile.platform.calling.CallTerminationReason.Local) } } },
                        mute = { muted -> captured?.takeIf(::callHostCurrent)?.let { ready ->
                            mediaControls.mute(ready, muted)
                        } },
                        route = { route -> captured?.takeIf(::callHostCurrent)?.let { ready ->
                            mediaControls.route(ready, route)
                        } }, dismiss = { leave(openMain = true) }),
                    { leave(openMain = true) }, prompt, actions::continueAttempt, actions::cancel, blocked)
            }
        }
        val action = AndroidIncomingIntents.read(intent)
        if (savedInstanceState != null || action == null || action.second == AndroidIncomingAction.Reject) { leave(); return }
        val trusted = app.incomingTickets.peek(action.first, action.second)
        if (trusted == null) { leave(); return }
        fun admitted() = admission && app.incomingTickets.actionsAllowed() && System.currentTimeMillis() < trusted.expiresAt &&
            app.incomingTickets.account() == com.botglobal.nqrb.calling.AndroidIncomingAccount(trusted.principal, trusted.accountEpoch)
        work.launch {
            try {
                // One explicit startup operation, never UI-tick network polling or general AppState startup.
                if (!admitted()) { leave(); return@launch }
                val identity = kotlinx.coroutines.withTimeoutOrNull((trusted.expiresAt - System.currentTimeMillis()).coerceAtLeast(1)) {
                    app.incomingCallReadiness.session(currentProcess = trusted.processInstance == com.botglobal.nqrb.calling.AndroidIncomingProcessInstance.value)
                } ?: run { leave(); return@launch }
                if (!admitted()) { leave(); return@launch }
                val ready = app.callRuntime.consumeIncoming(action.first, action.second, ::admitted) ?: run { leave(); return@launch }
                if (!admission || incomingPrincipal(identity) != ready.ticket.principal || !app.callRuntime.incomingCurrent(ready)) { leave(); return@launch }
                target = ready
                snapshot = app.callRuntime.session.state.value
                // Validation precedes flags; flags precede RESUMED, avoiding a keyguard circular wait.
                lockscreen(true)
                if (ready.ticket.action == AndroidIncomingAction.Answer) actions.answer(ready)
                app.callRuntime.session.state.collect { value ->
                    if (value.callId != ready.ticket.callId || !com.botglobal.nqrb.calling.AndroidCallPlatformLifecycle.isOwnerCurrent(ready.owner) ||
                        app.incomingTickets.account() != com.botglobal.nqrb.calling.AndroidIncomingAccount(ready.ticket.principal, ready.ticket.accountEpoch) ||
                        value.state !in setOf(com.botglobal.mobile.platform.calling.CallState.Ringing,
                            com.botglobal.mobile.platform.calling.CallState.Answering, com.botglobal.mobile.platform.calling.CallState.Connecting,
                            com.botglobal.mobile.platform.calling.CallState.Active, com.botglobal.mobile.platform.calling.CallState.Reconnecting,
                            com.botglobal.mobile.platform.calling.CallState.Ending)) leave()
                    else snapshot = value
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { leave() }
        }
        // Local authority/expiry fence only; no network, adoption or implicit Answer on resume.
        work.launch {
            while (admission) {
                val ready = target
                if (ready != null && (app.incomingTickets.account() != com.botglobal.nqrb.calling.AndroidIncomingAccount(ready.ticket.principal, ready.ticket.accountEpoch) ||
                    app.callRuntime.session.state.value.state == com.botglobal.mobile.platform.calling.CallState.Ringing && System.currentTimeMillis() >= ready.ticket.expiresAt)) leave()
                kotlinx.coroutines.delay(100)
            }
        }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); leave() }
    override fun onResume() {
        super.onResume(); resumed.value = true
        app.callRuntime.resumeHost(this); app.callRuntime.focusHost(this, hasWindowFocus())
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); app.callRuntime.focusHost(this, hasFocus) }
    override fun onPause() { resumed.value = false; app.callRuntime.pauseHost(this); super.onPause() }
    override fun onStop() { leave(); super.onStop() }
    override fun onDestroy() { admission = false; actions.stop(); permissions.destroy(); work.cancel(); app.callRuntime.forgetHost(this); super.onDestroy() }
    private fun leave(openMain: Boolean = false) {
        if (!admission) return
        admission = false; resumed.value = false; actions.stop()
        lockscreen(false) // Opaque call buffer remains until this task is removed.
        if (openMain && !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) {
            // Unlock is positively observed before transitioning to the ordinary task. No Answer
            // capability or permission result is forwarded, consumed again or replayed there.
            target?.let(app.callRuntime::offerUnlockedView)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finishAndRemoveTask()
    }
    private fun lockscreen(allowed: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) { setShowWhenLocked(allowed); setTurnScreenOn(allowed) }
        else {
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (allowed) window.addFlags(flags) else window.clearFlags(flags)
        }
    }
}
