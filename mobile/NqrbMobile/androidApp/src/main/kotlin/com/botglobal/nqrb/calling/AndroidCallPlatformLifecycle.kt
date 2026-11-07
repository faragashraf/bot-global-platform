package com.botglobal.nqrb.calling

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.telecom.DisconnectCause
import androidx.annotation.RequiresApi
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import androidx.core.content.ContextCompat
import com.botglobal.mobile.platform.calling.CallAudioRoute
import com.botglobal.mobile.platform.calling.CallDirection
import com.botglobal.mobile.platform.calling.CallId
import com.botglobal.mobile.platform.calling.CallOwner
import com.botglobal.mobile.platform.calling.CallParticipant
import com.botglobal.mobile.platform.calling.CallPlatformAction
import com.botglobal.mobile.platform.calling.CallPlatformLifecycle
import com.botglobal.mobile.platform.calling.CallCleanupResult
import com.botglobal.mobile.platform.calling.TargetedCallPlatformAction
import com.botglobal.mobile.platform.calling.CallTerminationReason
import com.botglobal.mobile.platform.voice.AudioRouteCleanupResult
import com.botglobal.mobile.platform.voice.AudioRouteLease
import com.botglobal.nqrb.MainActivity
import com.botglobal.nqrb.NqrbApplication
import com.botglobal.nqrb.R
import com.botglobal.nqrb.app.state.NqrbRingtoneSettings
import com.botglobal.mobile.platform.preferences.AndroidPreferenceStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AndroidCallPlatformLifecycle(
    private val application: NqrbApplication,
) : CallPlatformLifecycle {
    override val strictOwnerTargeting = true
    override val confirmsIncomingPresentation = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableTargetedActions = MutableSharedFlow<TargetedCallPlatformAction>(extraBufferCapacity = 16)
    override val targetedActions = mutableTargetedActions.asSharedFlow()
    private var callsManager: CallsManager? = null
    private val nativeHandover = Mutex()
    private val records = linkedMapOf<CallOwner, OwnerRecord>()
    @Volatile private var publishedOwner: CallOwner? = null
    private val incomingRingtone = NqrbRingtonePlayer(application)

    private class OwnerRecord(
        val owner: CallOwner,
        val callId: CallId,
        val participant: CallParticipant,
        val direction: CallDirection,
    ) {
        val ended = AtomicBoolean(false)
        val answerRefused = AtomicBoolean(false)
        val ringtoneStarted = AtomicBoolean(false)
        @Volatile var control: CallControlScope? = null
        @Volatile var telecomJob: Job? = null
        @Volatile var endpointCollector: Job? = null
        @Volatile var availableCollector: Job? = null
        @Volatile var endpointSnapshot: List<CallEndpointCompat> = emptyList()
        @Volatile var currentRouteSnapshot = CallAudioRoute.System
        @Volatile var ringbackPlayer: MediaPlayer? = null
        @Volatile var connectedFeedbackGiven = false
        @Volatile var nativeAcquired = false
        @Volatile var nativeCleanup = AudioRouteCleanupResult.Unknown
        @Volatile var nativeDisconnectCallback = false
        @Volatile var retainedWorkSettled = false
        @Volatile var retainedWorkFailed = false
        @Volatile var mediaCleanup = CallCleanupResult.Unknown
        @Volatile var finalized = false
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            callsManager = CallsManager(application).also {
                it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
            }
        }
    }

    override suspend fun start(callId: CallId, participant: CallParticipant, direction: CallDirection) = Unit
    override suspend fun presentIncoming(callId: CallId, participant: CallParticipant) = Unit

    override suspend fun start(
        owner: CallOwner,
        callId: CallId,
        participant: CallParticipant,
        direction: CallDirection,
    ) {
        nativeHandover.withLock {
            val record = acquireRecordLocked(owner, callId, participant, direction)
            publish(owner)
            setRingback(owner, false)
            if (isPublished(owner)) incomingRingtone.stop()
            NqrbOngoingCallService.start(application, owner, participant.displayName)
            NqrbIncomingCallNotification.clear(application, owner)
            if (direction != CallDirection.Incoming || record.telecomJob == null) {
                registerOptionalTelecomCall(record)
            }
        }
    }

    override suspend fun presentIncoming(owner: CallOwner, callId: CallId, participant: CallParticipant) {
        val admission = kotlinx.coroutines.currentCoroutineContext()[AndroidIncomingColdAdmission]
        nativeHandover.withLock {
            check(admission?.current?.invoke() != false) { "incoming_action_expired" }
            val record = acquireRecordLocked(owner, callId, participant, CallDirection.Incoming)
            check(admission?.current?.invoke() != false) { "incoming_action_expired" }
            publish(owner)
            val notificationVisible = try {
                NqrbIncomingCallNotification.show(application, owner, callId, participant.displayName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(LogTag, "incoming notification skipped type=${error::class.simpleName}")
                false
            }
            check(admission?.current?.invoke() != false) { "incoming_action_expired" }
            if (notificationVisible && isPublished(owner)) {
                application.callRuntime.confirmNotificationPresentation(owner, callId) {
                    isPublished(owner) && NqrbIncomingCallNotification.observed(application, owner, callId)
                }
                playIncomingOnce(record)
            }
            NqrbIncomingCallNotification.reobserve(application, owner, callId, scope,
                { isPublished(owner) && !record.ended.get() }) {
                nativeHandover.withLock {
                    if (isPublished(owner) && !record.ended.get() && application.callRuntime.session.state.value.state == com.botglobal.mobile.platform.calling.CallState.Ringing &&
                        NqrbIncomingCallNotification.observed(application, owner, callId)) playIncomingOnce(record)
                }
            }
            check(admission?.current?.invoke() != false) { "incoming_action_expired" }
            registerOptionalTelecomCall(record)
            check(admission?.current?.invoke() != false) { "incoming_action_expired" }
        }
    }

    private fun playIncomingOnce(record: OwnerRecord) {
        if (!record.ringtoneStarted.compareAndSet(false, true)) return
        val setting = NqrbRingtoneSettings(AndroidPreferenceStore(application, NqrbOngoingCallService.RingtonePreferences))
        runCatching { incomingRingtone.play(setting.selection.value, looping = true, deviceToneUri = setting.deviceToneUri) }
            .onFailure { Log.w(LogTag, "incoming ringtone unavailable") }
    }

    private suspend fun acquireRecordLocked(
        owner: CallOwner,
        callId: CallId,
        participant: CallParticipant,
        direction: CallDirection,
    ): OwnerRecord {
        synchronized(records) { records[owner] }?.let { return it }
        check(application.audioRouteOwnership.reserveCall(owner.audioLease())) {
            "call_audio_ownership_unavailable"
        }
        return OwnerRecord(owner, callId, participant, direction).also { record ->
            synchronized(records) { records[owner] = record }
        }
    }

    private suspend fun registerOptionalTelecomCall(record: OwnerRecord) {
        if (record.telecomJob != null) return
        try {
            startTelecomCall(record)
        } catch (timeout: TimeoutCancellationException) {
            Log.w(LogTag, "telecom ${record.direction.name.lowercase()} call timed out; cleanup remains unknown")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(LogTag, "telecom ${record.direction.name.lowercase()} call unavailable type=${error::class.simpleName}")
        }
    }

    private suspend fun startTelecomCall(record: OwnerRecord) {
        val admission = kotlinx.coroutines.currentCoroutineContext()[AndroidIncomingColdAdmission]
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            record.retainedWorkSettled = true
            record.nativeCleanup = AudioRouteCleanupResult.Succeeded
            return
        }
        val ready = CompletableDeferred<Unit>()
        val telecomJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                check(admission?.current?.invoke() != false && !record.ended.get() && isPublished(record.owner)) { "incoming_action_expired" }
                Log.i(LogTag, "telecom registration requested direction=${record.direction.name.lowercase()}")
                requireNotNull(callsManager).addCall(
                    CallAttributesCompat(
                        displayName = record.participant.displayName,
                        address = Uri.fromParts("nqrb", "call", null),
                        direction = if (record.direction == CallDirection.Outgoing) {
                            CallAttributesCompat.DIRECTION_OUTGOING
                        } else CallAttributesCompat.DIRECTION_INCOMING,
                        callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                        callCapabilities = 0,
                    ),
                    onAnswer = {
                        try { application.callRuntime.answerFromTelecom(record.owner, record.callId) }
                        catch (failure: Exception) { record.answerRefused.set(true); throw failure }
                    },
                    onDisconnect = {
                        record.nativeDisconnectCallback = true
                        if (it.code == DisconnectCause.REJECTED) {
                            scope.launch { runCatching { application.callRuntime.rejectIncoming(record.callId, record.owner) } }
                        } else if (!record.answerRefused.get() || it.code == DisconnectCause.LOCAL) {
                            mutableTargetedActions.emit(TargetedCallPlatformAction(record.owner, CallPlatformAction.End))
                        }
                        if (!ready.isCompleted) ready.complete(Unit)
                    },
                    onSetActive = { },
                    // Telecom may report inactive while an incoming call is still ringing.
                    // Termination is authoritative only through disconnect/reject.
                    onSetInactive = { },
                ) {
                    record.control = this
                    record.nativeAcquired = true
                    if (!ready.isCompleted) ready.complete(Unit)
                    record.endpointCollector = launch {
                        currentCallEndpoint.collect { endpoint ->
                            record.currentRouteSnapshot = endpoint.toDomainRoute()
                            mutableTargetedActions.emit(TargetedCallPlatformAction(
                                record.owner,
                                CallPlatformAction.RouteChanged(record.currentRouteSnapshot),
                            ))
                        }
                    }
                    record.availableCollector = launch {
                        availableEndpoints.collect { endpoints ->
                            record.endpointSnapshot = endpoints
                            val routes = endpoints.mapTo(linkedSetOf()) { it.toDomainRoute() }
                            mutableTargetedActions.emit(TargetedCallPlatformAction(
                                record.owner,
                                CallPlatformAction.AvailableRoutesChanged(routes),
                            ))
                        }
                    }
                }
                if (!record.ended.get()) {
                    record.nativeCleanup = AudioRouteCleanupResult.Succeeded
                }
            } catch (error: Throwable) {
                record.retainedWorkFailed = record.nativeAcquired
                if (!record.nativeAcquired) record.nativeCleanup = AudioRouteCleanupResult.Succeeded
                if (!ready.isCompleted) ready.completeExceptionally(error)
            } finally {
                record.retainedWorkSettled = true
                tryFinalize(record)
            }
        }
        record.telecomJob = telecomJob
        telecomJob.start()
        try {
            withTimeout(5_000) { ready.await() }
        } catch (error: Throwable) {
            telecomJob.cancelAndJoin()
            throw error
        }
    }

    override suspend fun markActive() {
        publishedOwner?.let { markActive(it) }
    }

    override suspend fun markActive(owner: CallOwner) {
        val record = record(owner) ?: return
        if (record.ended.get() || !isPublished(owner)) return
        setRingback(owner, false)
        if (record.direction == CallDirection.Outgoing && !record.connectedFeedbackGiven) {
            record.connectedFeedbackGiven = true
            runCatching {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    application.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    application.getSystemService(Vibrator::class.java)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createOneShot(90, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(90L)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) record.control?.setActive()
        NqrbOngoingCallService.markActive(application, owner)
    }

    override fun setRingback(active: Boolean) {
        publishedOwner?.let { setRingback(it, active) }
    }

    override fun setRingback(owner: CallOwner, active: Boolean) {
        val record = record(owner) ?: return
        if (!active) {
            record.ringbackPlayer?.runCatching { stop() }
            record.ringbackPlayer?.release()
            record.ringbackPlayer = null
            return
        }
        if (!isPublished(owner) || record.ended.get() || record.ringbackPlayer != null) return
        runCatching {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            MediaPlayer.create(application, R.raw.nqrb_ringback, attributes, 0)?.also {
                it.isLooping = true
                it.start()
                record.ringbackPlayer = it
            }
        }.onFailure { Log.w(LogTag, "ringback unavailable type=${it::class.simpleName}") }
    }

    override suspend fun requestRoute(route: CallAudioRoute): CallAudioRoute {
        val owner = publishedOwner ?: return CallAudioRoute.System
        return requestRoute(owner, route)
    }

    override suspend fun requestRoute(owner: CallOwner, route: CallAudioRoute): CallAudioRoute {
        val record = record(owner) ?: return CallAudioRoute.System
        if (!isPublished(owner)) return record.currentRouteSnapshot
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return CallAudioRoute.System
        val callControl = record.control ?: return CallAudioRoute.System
        val endpoint = record.endpointSnapshot.firstOrNull { it.toDomainRoute() == route } ?: run {
            return record.currentRouteSnapshot
        }
        val result = runCatching { callControl.requestEndpointChange(endpoint) }.getOrNull()
        if (result !is CallControlResult.Success) return record.currentRouteSnapshot
        val applied = withTimeoutOrNull(1_500) {
            callControl.currentCallEndpoint.first { it.toDomainRoute() == route }.toDomainRoute()
        } ?: record.currentRouteSnapshot
        return applied
    }

    override suspend fun end(reason: CallTerminationReason) {
        val owner = publishedOwner ?: return
        end(owner, reason, CallCleanupResult.Unknown)
    }

    override suspend fun end(
        owner: CallOwner,
        reason: CallTerminationReason,
        mediaCleanup: CallCleanupResult,
    ): CallCleanupResult = nativeHandover.withLock {
        val record = record(owner) ?: return CallCleanupResult.Succeeded
        record.mediaCleanup = mediaCleanup
        setRingback(owner, false)
        if (isPublished(owner)) incomingRingtone.stop()
        if (!record.ended.compareAndSet(false, true)) {
            return if (tryFinalize(record)) CallCleanupResult.Succeeded else CallCleanupResult.Unknown
        }
        record.endpointCollector?.cancelAndJoin()
        record.availableCollector?.cancelAndJoin()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val cause = when (reason) {
                CallTerminationReason.Rejected -> DisconnectCause.REJECTED
                CallTerminationReason.Busy -> DisconnectCause.BUSY
                CallTerminationReason.Remote -> DisconnectCause.REMOTE
                CallTerminationReason.Failed -> DisconnectCause.ERROR
                CallTerminationReason.Local -> DisconnectCause.LOCAL
                CallTerminationReason.Cancelled, CallTerminationReason.Missed, CallTerminationReason.Expired -> DisconnectCause.CANCELED
            }
            val callControl = record.control
            if (callControl == null && !record.nativeAcquired) {
                val telecomJob = record.telecomJob
                if (telecomJob != null && !telecomJob.isCompleted) {
                    telecomJob.cancelAndJoin()
                }
                record.retainedWorkSettled = true
                record.nativeCleanup = AudioRouteCleanupResult.Succeeded
            } else {
                val result = runCatching { callControl?.disconnect(DisconnectCause(cause)) }.getOrNull()
                record.nativeCleanup = if (result is CallControlResult.Success) {
                    AudioRouteCleanupResult.Succeeded
                } else AudioRouteCleanupResult.Unknown
            }
        } else {
            record.retainedWorkSettled = true
            record.nativeCleanup = AudioRouteCleanupResult.Succeeded
        }
        record.control = null
        mutableTargetedActions.tryEmit(TargetedCallPlatformAction(
            owner,
            CallPlatformAction.AvailableRoutesChanged(emptySet()),
        ))
        NqrbIncomingCallNotification.clear(application, owner)
        NqrbOngoingCallService.stop(application, owner)
        if (publishedOwner == owner) {
            publishedOwner = null
        }
        record.telecomJob?.takeUnless { it.isCompleted }?.let { job ->
            withTimeoutOrNull(1_500) { job.join() }
        }
        return if (tryFinalize(record)) CallCleanupResult.Succeeded else CallCleanupResult.Unknown
    }

    private suspend fun tryFinalize(record: OwnerRecord): Boolean {
        if (record.finalized) return true
        if (!record.ended.get()) return false
        if (!record.retainedWorkSettled) return false
        val native = if (!record.retainedWorkFailed &&
            (record.nativeCleanup == AudioRouteCleanupResult.Succeeded || record.nativeDisconnectCallback)
        ) {
            AudioRouteCleanupResult.Succeeded
        } else AudioRouteCleanupResult.Unknown
        val media = if (record.mediaCleanup == CallCleanupResult.Succeeded) {
            AudioRouteCleanupResult.Succeeded
        } else AudioRouteCleanupResult.Unknown
        val result = application.audioRouteOwnership.completeCall(record.owner.audioLease(), native, media)
        if (result == AudioRouteCleanupResult.Succeeded) {
            record.finalized = true
            synchronized(records) {
                if (records[record.owner] === record) records.remove(record.owner)
            }
            if (publishedOwner == record.owner) {
                publishedOwner = null
            }
            return true
        }
        return false
    }

    private fun publish(owner: CallOwner) = synchronized(PresentationLock) {
        publishedOwner = owner
        ActiveOwner = owner
    }
    private fun isPublished(owner: CallOwner) = synchronized(PresentationLock) { publishedOwner == owner }
    private fun record(owner: CallOwner): OwnerRecord? = synchronized(records) { records[owner] }
    private fun CallOwner.audioLease() = AudioRouteLease("call-$value")

    @RequiresApi(Build.VERSION_CODES.O)
    private fun CallEndpointCompat.toDomainRoute(): CallAudioRoute = when (type) {
        CallEndpointCompat.TYPE_EARPIECE -> CallAudioRoute.Earpiece
        CallEndpointCompat.TYPE_SPEAKER -> CallAudioRoute.Speaker
        CallEndpointCompat.TYPE_WIRED_HEADSET -> CallAudioRoute.WiredHeadset
        CallEndpointCompat.TYPE_BLUETOOTH -> CallAudioRoute.Bluetooth
        else -> CallAudioRoute.System
    }

    companion object {
        const val LogTag = "NqrbCalling"
        private val PresentationLock = Any()
        @Volatile private var ActiveOwner: CallOwner? = null
        internal fun isOwnerCurrent(owner: CallOwner) = synchronized(PresentationLock) { ActiveOwner == owner }
        internal fun hasCurrentOwner() = synchronized(PresentationLock) { ActiveOwner != null }
        internal fun stopServiceIfCurrent(context: Context, owner: CallOwner): Boolean =
            synchronized(PresentationLock) {
                if (ActiveOwner != owner) return@synchronized false
                context.stopService(Intent(context, NqrbOngoingCallService::class.java))
                ActiveOwner = null
                true
            }
    }
}

internal object NqrbIncomingCallNotification {
    @Volatile private var currentOwner: CallOwner? = null
    private val expiryJobs = linkedMapOf<CallOwner, Job>()
    private var observationJob: Job? = null
    private val expiryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun ledger(context: Context): AndroidIncomingNotificationLedger {
        val store = (context.applicationContext as NqrbApplication).incomingTickets
        return AndroidIncomingNotificationLedger(store::notificationRecords, store::forgetNotification) { record ->
            context.getSystemService(NotificationManager::class.java).cancel(tag(record.owner), NqrbOngoingCallService.IncomingNotificationId)
        }
    }
    fun initialize(context: Context) {
        val store = (context.applicationContext as NqrbApplication).incomingTickets
        // An unrelated chat wake is not adoption/revocation. Preserve valid old-process actions.
        ledger(context).reconcile(store.account(), System.currentTimeMillis())
        store.notificationRecords().forEach { scheduleExpiry(context, it) }
        currentOwner = null
    }
    fun revoke(context: Context) {
        observationJob?.cancel()
        synchronized(expiryJobs) { expiryJobs.values.forEach(Job::cancel); expiryJobs.clear() }
        currentOwner = null
        ledger(context).revoke()
    }

    private fun scheduleExpiry(context: Context, record: AndroidIncomingNotificationRecord) = synchronized(expiryJobs) {
        expiryJobs.remove(record.owner)?.cancel()
        expiryJobs[record.owner] = expiryScope.launch {
            kotlinx.coroutines.delay((record.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            val store = (context.applicationContext as NqrbApplication).incomingTickets
            if (record in store.notificationRecords()) clear(context, record.owner)
            synchronized(expiryJobs) { expiryJobs.remove(record.owner) }
        }
    }

    private fun usable(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            (manager.getNotificationChannel(NqrbOngoingCallService.IncomingChannelId)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE)
    }

    fun reobserve(context: Context, owner: CallOwner, callId: CallId, scope: CoroutineScope, current: () -> Boolean,
        onObserved: suspend () -> Unit) {
        observationJob?.cancel()
        val app = context.applicationContext as NqrbApplication
        val record = app.incomingTickets.notificationRecords().singleOrNull { it.owner == owner && it.callId == callId } ?: return
        observationJob = scope.launch {
            observeAndroidIncomingPresentation(System::currentTimeMillis, record.expiresAt,
                { current() && app.incomingTickets.actionsAllowed() && app.incomingTickets.account() == record.account },
                { usable(context) }, { app.callRuntime.session.state.value.state == com.botglobal.mobile.platform.calling.CallState.Ringing &&
                    app.callRuntime.session.incomingOwner(callId) == owner },
                { observed(context, owner, callId) },
                { app.callRuntime.confirmNotificationPresentation(owner, callId) {
                    current() && app.incomingTickets.account() == record.account && System.currentTimeMillis() < record.expiresAt && observed(context, owner, callId)
                }; onObserved() })
        }
        scheduleExpiry(context, record)
    }

    suspend fun show(context: Context, owner: CallOwner, callId: CallId, displayName: String): Boolean {
        val admission = kotlinx.coroutines.currentCoroutineContext()[AndroidIncomingColdAdmission]
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        createNotificationChannel(context, notificationManager)
        if (!notificationManager.areNotificationsEnabled() ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                notificationManager.getNotificationChannel(NqrbOngoingCallService.IncomingChannelId)?.importance == NotificationManager.IMPORTANCE_NONE)
        ) return false
        val runtime = (context.applicationContext as NqrbApplication).callRuntime
        val open = runtime.issueIncoming(owner, callId, AndroidIncomingAction.Open) ?: return false
        val answer = runtime.issueIncoming(owner, callId, AndroidIncomingAction.Answer) ?: return false
        val reject = runtime.issueIncoming(owner, callId, AndroidIncomingAction.Reject) ?: return false
        if (runtime.session.incomingOwner(callId) != owner || admission?.allowed?.invoke() == false) return false
        val record = AndroidIncomingNotificationRecord(owner, callId, AndroidIncomingAccount(open.principal, open.accountEpoch),
            open.expiresAt, AndroidIncomingProcessInstance.value)
        val store = (context.applicationContext as NqrbApplication).incomingTickets
        ledger(context).reconcile(store.account(), System.currentTimeMillis())
        ledger(context).adopt(record)
        if (!store.recordNotification(record)) return false
        currentOwner = owner
        if (!store.withNotificationAuthority(record) {
            check(admission?.allowed?.invoke() != false) { "incoming_action_expired" }
            notificationManager.notify(
            tag(owner),
            NqrbOngoingCallService.IncomingNotificationId,
            incomingNotification(context, owner, callId, displayName, open, answer, reject),
        ) }) return false
        return observed(context, owner, callId)
    }

    private fun tag(owner: CallOwner) = "nqrb-incoming:${owner.value}"

    fun observed(context: Context, owner: CallOwner, callId: CallId): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        val store = (context.applicationContext as NqrbApplication).incomingTickets
        if (currentOwner != owner || !manager.areNotificationsEnabled() || !store.actionsAllowed() ||
            store.notificationRecords().none { it.owner == owner && it.callId == callId && it.account == store.account() && System.currentTimeMillis() < it.expiresAt }) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (manager.getNotificationChannel(NqrbOngoingCallService.IncomingChannelId)?.importance ?: 0) <= NotificationManager.IMPORTANCE_NONE) return false
        return manager.activeNotifications.any {
            it.id == NqrbOngoingCallService.IncomingNotificationId && it.tag == tag(owner) &&
                it.notification.extras.getString(NqrbOngoingCallService.ExtraCallOwner) == owner.value &&
                it.notification.extras.getString(NqrbOngoingCallService.ExtraCallId) == callId.value &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || it.notification.channelId == NqrbOngoingCallService.IncomingChannelId)
        }
    }

    fun clear(context: Context, owner: CallOwner) {
        if (currentOwner == owner) {
            currentOwner = null
            observationJob?.cancel()
        }
        synchronized(expiryJobs) { expiryJobs.remove(owner)?.cancel() }
        ledger(context).clear(owner)
    }

    private fun incomingNotification(context: Context, owner: CallOwner, callId: CallId, displayName: String,
        openTicket: AndroidIncomingTicket, answerTicket: AndroidIncomingTicket, rejectTicket: AndroidIncomingTicket): Notification {
        val openIntent = AndroidIncomingIntents.pending(context, openTicket)
        val fullScreenIntent = openIntent
        val answer = AndroidIncomingIntents.pending(context, answerTicket)
        val reject = AndroidIncomingIntents.pending(context, rejectTicket)
        val builder = notificationBuilder(context, NqrbOngoingCallService.IncomingChannelId)
            .addExtras(android.os.Bundle().apply {
                putString(NqrbOngoingCallService.ExtraCallOwner, owner.value)
                putString(NqrbOngoingCallService.ExtraCallId, callId.value)
            })
            .setSmallIcon(R.drawable.ic_nqrb_notification)
            .setContentTitle(context.getString(R.string.incoming_call_title))
            .setContentText(displayName)
            .setContentIntent(openIntent)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_MAX)
            .setFullScreenIntent(fullScreenIntent, true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .addAction(Notification.Action.Builder(null, context.getString(R.string.reject_call), reject).build())
            .addAction(Notification.Action.Builder(null, context.getString(R.string.answer_call), answer).build())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) builder.setTimeoutAfter((openTicket.expiresAt - System.currentTimeMillis()).coerceAtLeast(1))
        return builder.build()
    }

    @Suppress("DEPRECATION")
    private fun notificationBuilder(context: Context, channelId: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            Notification.Builder(context)
        }

    private fun createNotificationChannel(context: Context, notificationManager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    NqrbOngoingCallService.IncomingChannelId,
                    context.getString(R.string.incoming_call_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.incoming_call_channel_description)
                    setSound(null, null)
                    enableVibration(true)
                },
            )
        }
    }
}

class NqrbOngoingCallService : Service() {
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private val ringtonePlayer by lazy { NqrbRingtonePlayer(this) }
    private var currentOwner: CallOwner? = null
    private val endCapabilities = AndroidIncomingEndCapabilities { java.util.UUID.randomUUID().toString() }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ActionEndCall) {
            val application = application as NqrbApplication
            val owner = currentOwner
            val call = application.callRuntime.session.state.value.callId
            val account = application.incomingTickets.account()
            val exact = if (owner != null && call != null && account != null &&
                AndroidCallPlatformLifecycle.isOwnerCurrent(owner) && application.incomingTickets.actionsAllowed())
                AndroidIncomingEndTarget(owner, call, account) else null
            // Consume synchronously before any coroutine or shared-operation wait.
            val captured = endCapabilities.consume(intent.getStringExtra(ExtraEndCapability), exact)
            if (captured != null) actionScope.launch {
                if (application.incomingTickets.account() == captured.account && AndroidCallPlatformLifecycle.isOwnerCurrent(captured.owner))
                    application.callRuntime.session.end(captured.owner, CallTerminationReason.Local)
            }
            if (currentOwner == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val ownerValue = intent?.getStringExtra(ExtraCallOwner)
        val owner = ownerValue?.takeIf { it.isNotBlank() }?.let(::CallOwner)
        if (action !in setOf(ActionStart, ActionActive) || owner == null ||
            !AndroidCallPlatformLifecycle.isOwnerCurrent(owner) ||
            action == ActionActive && currentOwner != owner
        ) {
            if (currentOwner == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val application = application as NqrbApplication
        val callId = application.callRuntime.session.state.value.callId
        val account = application.incomingTickets.account()
        if (callId == null || account == null || !application.incomingTickets.actionsAllowed()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        currentOwner = owner
        val displayName = intent?.getStringExtra(ExtraDisplayName).orEmpty().ifBlank {
            getSharedPreferences(Preferences, MODE_PRIVATE).getString(ExtraDisplayName, null) ?: getString(R.string.app_name)
        }
        getSharedPreferences(Preferences, MODE_PRIVATE).edit().putString(ExtraDisplayName, displayName).apply()
        val incoming = intent?.getBooleanExtra(ExtraIncoming, false) == true && action == ActionStart
        startForeground(NotificationId, if (incoming) incomingNotification(displayName) else
            ongoingNotification(displayName, AndroidIncomingEndTarget(owner, callId, account)))
        if (incoming && notificationManager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                notificationManager.getNotificationChannel(IncomingChannelId)?.importance != NotificationManager.IMPORTANCE_NONE)
        ) {
            val setting = NqrbRingtoneSettings(AndroidPreferenceStore(this, RingtonePreferences))
            ringtonePlayer.play(setting.selection.value, looping = true, deviceToneUri = setting.deviceToneUri)
        } else {
            ringtonePlayer.stop()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        endCapabilities.clear()
        currentOwner = null
        ringtonePlayer.stop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun ongoingNotification(displayName: String, captured: AndroidIncomingEndTarget): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val owner = captured.owner
        val capability = endCapabilities.issue(captured)
        val endIntent = PendingIntent.getService(
            this,
            1 xor owner.value.hashCode(),
            Intent(this, NqrbOngoingCallService::class.java)
                .setAction(ActionEndCall)
                .setData(Uri.parse("nqrb-end://capability/$capability"))
                .putExtra(ExtraEndCapability, capability),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = notificationBuilder(ChannelId)
            .setSmallIcon(R.drawable.ic_nqrb_notification)
            .setContentTitle(getString(R.string.ongoing_call_title))
            .setContentText(displayName)
            .setContentIntent(openIntent)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setStyle(
                Notification.CallStyle.forOngoingCall(
                    Person.Builder().setName(displayName).setImportant(true).build(),
                    endIntent,
                ),
            )
        } else {
            builder.addAction(Notification.Action.Builder(null, getString(R.string.end_call), endIntent).build())
        }
        return builder.build()
    }

    private fun incomingNotification(displayName: String): Notification {
        val owner = requireNotNull(currentOwner)
        val answer = callAction(owner, ActionAnswerCall, 2)
        val reject = callAction(owner, ActionRejectCall, 3)
        val builder = notificationBuilder(IncomingChannelId)
            .setSmallIcon(R.drawable.ic_nqrb_notification)
            .setContentTitle(getString(R.string.incoming_call_title))
            .setContentText(displayName)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_MAX)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setStyle(Notification.CallStyle.forIncomingCall(
                Person.Builder().setName(displayName).setImportant(true).build(), reject, answer))
        } else {
            builder.addAction(Notification.Action.Builder(null, getString(R.string.reject_call), reject).build())
            builder.addAction(Notification.Action.Builder(null, getString(R.string.answer_call), answer).build())
        }
        return builder.build()
    }

    private fun callAction(owner: CallOwner, action: String, requestCode: Int) = PendingIntent.getBroadcast(
        this, requestCode xor owner.value.hashCode(), Intent(this, NqrbCallActionReceiver::class.java)
            .setAction(action)
            .setData(Uri.parse("nqrb://call/${Uri.encode(owner.value)}/action/$requestCode"))
            .putExtra(ExtraCallOwner, owner.value),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    @Suppress("DEPRECATION")
    private fun notificationBuilder(channelId: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            Notification.Builder(this)
        }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    ChannelId,
                    getString(R.string.ongoing_call_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = getString(R.string.ongoing_call_channel_description)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
            notificationManager.createNotificationChannel(NotificationChannel(
                IncomingChannelId, getString(R.string.incoming_call_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.incoming_call_channel_description)
                setSound(null, null)
                enableVibration(true)
            })
        }
    }

    companion object {
        const val ChannelId = "nqrb_ongoing_calls"
        const val NotificationId = 2101
        const val IncomingNotificationId = 2102
        const val ActionEndCall = "com.botglobal.nqrb.action.END_CALL"
        const val ActionAnswerCall = "com.botglobal.nqrb.action.ANSWER_CALL"
        const val ActionRejectCall = "com.botglobal.nqrb.action.REJECT_CALL"
        const val IncomingChannelId = "nqrb_incoming_calls_app_tone"
        const val ExtraCallId = "call_id"
        const val ExtraCallOwner = "call_owner"
        const val ExtraShowOverLockScreen = "show_over_lock_screen"
        const val RingtonePreferences = "nqrb_ringtone"
        private const val ActionStart = "com.botglobal.nqrb.action.START_ONGOING_CALL"
        private const val ActionActive = "com.botglobal.nqrb.action.ACTIVE_CALL"
        private const val ExtraDisplayName = "display_name"
        private const val ExtraIncoming = "incoming"
        private const val Preferences = "nqrb_call_presentation"
        private const val ExtraEndCapability = "nqrb_end_capability"
        private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun start(context: Context, owner: CallOwner, displayName: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, NqrbOngoingCallService::class.java)
                    .setAction(ActionStart)
                    .putExtra(ExtraCallOwner, owner.value)
                    .putExtra(ExtraDisplayName, displayName)
                    .putExtra(ExtraIncoming, false),
            )
        }

        fun markActive(context: Context, owner: CallOwner) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, NqrbOngoingCallService::class.java)
                    .setAction(ActionActive)
                    .putExtra(ExtraCallOwner, owner.value),
            )
        }

        fun stop(context: Context, owner: CallOwner) {
            AndroidCallPlatformLifecycle.stopServiceIfCurrent(context, owner)
        }

        fun clearStoredPresentation(context: Context) {
            context.getSharedPreferences(Preferences, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }
}

class NqrbCallActionReceiver : android.content.BroadcastReceiver() {
    private companion object { val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    override fun onReceive(context: Context, intent: Intent) {
        // Old package broadcasts have no minted capability and intentionally fail closed.
        val capability = AndroidIncomingIntents.read(intent) ?: return
        if (capability.second != AndroidIncomingAction.Reject) return
        val application = context.applicationContext as? NqrbApplication ?: return
        val pending = goAsync()
        startAndroidIncomingReceiverWork(scope, finish = pending::finish) { admitted ->
            application.callRuntime.consumeIncoming(capability.first, capability.second, admitted)
        }
    }
}
