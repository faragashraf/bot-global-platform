package com.enpo.connect

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import com.botglobal.mobile.platform.appearance.ResolvedAppearance
import com.botglobal.mobile.platform.device.AndroidRuntimePermissionController
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.invitations.QrScanResult
import com.botglobal.mobile.platform.invitations.QrScannerCapability
import com.botglobal.mobile.platform.notifications.SemanticNotificationDestination
import com.botglobal.mobile.platform.preferences.AndroidPreferenceStore
import com.botglobal.mobile.platform.reviews.AndroidPlayReviewPromptLauncher
import com.botglobal.mobile.platform.reviews.ReviewCoordinator
import com.botglobal.mobile.platform.reviews.ReviewPolicy
import com.botglobal.mobile.platform.reviews.RatingInvitationCoordinator
import com.botglobal.mobile.platform.reviews.RatingInvitationPolicy
import com.enpo.connect.app.EnpoConnectApp
import com.enpo.connect.app.pairing.EnpoPairingCoordinator
import com.enpo.connect.app.notifications.EnpoNotificationActionHandler
import com.enpo.connect.app.notifications.EnpoNotificationContract
import com.enpo.connect.app.notifications.EnpoNotificationPermissionRequester
import com.enpo.connect.app.state.EnpoLegacyStorageCompatibility
import com.enpo.connect.app.ui.LocalEnpoArtworkPainter
import com.enpo.connect.app.ui.rememberEnpoAndroidArtworkPainter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : ComponentActivity() {
    private var qrScanContinuation: CancellableContinuation<QrScanResult>? = null
    private val pendingNotificationId = mutableStateOf<String?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val outcome = result.contents
            ?.takeIf(String::isNotBlank)
            ?.let(QrScanResult::Recognized)
            ?: QrScanResult.Cancelled
        val continuation = qrScanContinuation
        qrScanContinuation = null
        continuation?.takeIf { it.isActive }?.resume(outcome)
    }

    private val permissions = AndroidRuntimePermissionController(
        this,
        mapOf(PermissionKind.Camera to listOf(Manifest.permission.CAMERA)),
    )

    private val qrScanner = object : QrScannerCapability {
        override suspend fun scan(prompt: String): QrScanResult =
            suspendCancellableCoroutine { continuation ->
                qrScanContinuation?.cancel()
                qrScanContinuation = continuation
                continuation.invokeOnCancellation {
                    if (qrScanContinuation === continuation) qrScanContinuation = null
                }
                runCatching {
                    qrScanLauncher.launch(
                        ScanOptions()
                            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt(prompt)
                            .setBeepEnabled(false)
                            .setOrientationLocked(true),
                    )
                }.onFailure {
                    if (qrScanContinuation === continuation) qrScanContinuation = null
                    if (continuation.isActive) continuation.resume(QrScanResult.Unavailable)
                }
            }

        override fun toString(): String = "AndroidQrScanner(content=<redacted>)"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launchSystemBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(
            statusBarStyle = launchSystemBarStyle,
            navigationBarStyle = launchSystemBarStyle,
        )

        pendingNotificationId.value = intent.getStringExtra(NotificationIdExtra)
        val enpoApplication = application as EnpoApplication

        val preferences = enpoApplication.preferences
        val reviewPreferences = AndroidPreferenceStore(applicationContext, "enpo_review")
        val deviceInfrastructure = enpoApplication.firebasePairing
        val networkConfiguration = enpoApplication.networkConfiguration
        val runtimeVersion = runtimeVersionName()
        val pairingCoordinator = EnpoPairingCoordinator(
            permissions = permissions,
            scanner = qrScanner,
            durablePairing = enpoApplication.firebasePairing,
        )
        val unpairCoordinator = enpoApplication.unpairCoordinator

        val reviewCoordinator = ReviewCoordinator(
            preferenceStore = reviewPreferences,
            storageKey = "play_review_policy",
            policy = ReviewPolicy(
                minimumMeaningfulEvents = 1,
                minimumMeaningfulEventSpanMillis = 0,
            ),
            launcher = AndroidPlayReviewPromptLauncher { if (!isFinishing && !isDestroyed) this else null },
            nowMillis = System::currentTimeMillis,
        )
        val ratingInvitation = RatingInvitationCoordinator(
            preferences = reviewPreferences,
            storageKey = "store_rating_invitation",
            policy = RatingInvitationPolicy(
                minimumEvents = 1,
                minimumEventSpanMillis = 0,
                firstEventAgeMillis = 3L * 24 * 60 * 60 * 1_000,
            ),
            nowMillis = System::currentTimeMillis,
        )

        setContent {
            val artworkPainter = rememberEnpoAndroidArtworkPainter()
            CompositionLocalProvider(LocalEnpoArtworkPainter provides artworkPainter) {
                EnpoConnectApp(
                    runtimeVersionName = runtimeVersion,
                    preferences = preferences,
                    deviceInfrastructure = deviceInfrastructure,
                    networkConfiguration = networkConfiguration,
                    pairingCoordinator = pairingCoordinator,
                    unpairCoordinator = unpairCoordinator,
                    notificationInbox = enpoApplication.notificationInbox,
                    notificationId = pendingNotificationId.value,
                    onNotificationHandled = { pendingNotificationId.value = null },
                    notificationPermissionRequester = notificationPermissionRequester(preferences),
                    notificationActionHandler = notificationActionHandler(),
                    onPairingCompleted = enpoApplication::resumePushAfterPairing,
                    onResolvedAppearanceChanged = ::applySystemBarAppearance,
                    reviews = reviewCoordinator,
                    ratingInvitation = ratingInvitation,
                    onRateApp = {
                        runCatching {
                            startActivity(Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://play.google.com/store/apps/details?id=com.enpo.connect"),
                            ))
                        }.isSuccess
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as EnpoApplication).activatePushIfPaired()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingNotificationId.value = intent.getStringExtra(NotificationIdExtra)
    }

    override fun onDestroy() {
        qrScanContinuation?.cancel()
        qrScanContinuation = null
        super.onDestroy()
    }

    private fun applySystemBarAppearance(appearance: ResolvedAppearance) {
        val style = when (appearance) {
            ResolvedAppearance.Light -> SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
            ResolvedAppearance.Dark -> SystemBarStyle.dark(Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    private fun runtimeVersionName(): String = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private fun notificationPermissionRequester(
        preferences: AndroidPreferenceStore,
    ) = EnpoNotificationPermissionRequester {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            preferences.boolean(
                EnpoLegacyStorageCompatibility.NotificationPermissionRequestedPreferenceKey,
            ) == true
        ) {
            return@EnpoNotificationPermissionRequester
        }
        preferences.putBoolean(
            EnpoLegacyStorageCompatibility.NotificationPermissionRequestedPreferenceKey,
            true,
        )
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun notificationActionHandler(): EnpoNotificationActionHandler {
        return EnpoNotificationActionHandler { destination ->
            val url = (destination as? SemanticNotificationDestination.ExternalHttps)?.url
                ?.let(EnpoNotificationContract::validatedActionUrl)
                ?: return@EnpoNotificationActionHandler
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    companion object {
        const val NotificationIdExtra = "notificationId"
    }
}
