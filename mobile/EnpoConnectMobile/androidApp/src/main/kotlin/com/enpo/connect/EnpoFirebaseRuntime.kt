package com.enpo.connect

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.enpo.connect.app.pairing.EnpoFirebaseAssociation
import com.enpo.connect.app.pairing.EnpoFirebaseAssociationVault
import com.enpo.connect.app.pairing.EnpoFirebaseCallFailure
import com.enpo.connect.app.pairing.EnpoFirebaseCallable
import com.enpo.connect.app.pairing.EnpoFirebaseConfiguration
import com.enpo.connect.app.pairing.EnpoFirebaseIdentity
import com.enpo.connect.app.pairing.EnpoFirebasePairing
import com.enpo.connect.app.pairing.EnpoFirebasePrincipal
import com.enpo.connect.app.pairing.EnpoFirebaseRuntimeIdentity
import com.enpo.connect.app.pairing.EnpoSingleFlightFirebasePrincipal
import com.enpo.connect.app.pairing.EnpoPairingDeviceInfo
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseOptions
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val EnpoFirebaseEmulatorAppName = "enpo-connect-local-emulator"
private const val EnpoFirebaseEmulatorSdkApplicationId = "1:000000000000:android:0000000000000000000000"
private const val EnpoFirebaseEmulatorSdkApiKey = "A00000000000000000000000000000000000000"
private const val EnpoFirebaseAuthEmulatorPort = 9099
private const val EnpoFirebaseFunctionsEmulatorPort = 5001

/** Hosted Test is the default. Local emulators require an explicit Debug-only build opt-in. */
fun createEnpoFirebasePairing(context: Context, applicationScope: CoroutineScope): EnpoFirebasePairing {
    val defaultApp = FirebaseApp.getInstance()
    val requested = EnpoFirebaseConfiguration.resolve(
        BuildConfig.FIREBASE_ENVIRONMENT,
        defaultApp.options.projectId.orEmpty(),
        defaultApp.options.applicationId,
        context.packageName,
        BuildConfig.DEBUG,
        BuildConfig.DEBUG && BuildConfig.FIREBASE_EMULATOR_ENABLED,
        if (BuildConfig.DEBUG) BuildConfig.FIREBASE_EMULATOR_HOST else "",
    )
    val vault = AndroidEnpoFirebaseVault(context)
    val configuration = requested.copy(
        activeIdentity = requested.requestedIdentity?.let(vault::activate),
    )
    val app = if (configuration.isLocalEmulator) firebaseEmulatorApp(context) else defaultApp
    val auth = FirebaseAuth.getInstance(app)
    val functions = FirebaseFunctions.getInstance(app, "europe-west1")
    if (configuration.isApproved && configuration.isLocalEmulator) {
        val host = checkNotNull(configuration.emulatorHost)
        auth.useEmulator(host, EnpoFirebaseAuthEmulatorPort)
        functions.useEmulator(host, EnpoFirebaseFunctionsEmulatorPort)
    }
    // Created on first access, with durable readback, before any anonymous auth or claim.
    // Signing out a restored SDK user on a fresh installation keeps UID and install lifetimes aligned.
    var localIdentity: EnpoFirebaseIdentity? = null
    val identity: suspend () -> EnpoFirebaseIdentity = {
        localIdentity ?: vault.identity { auth.signOut() }.also { localIdentity = it }
    }
    if (configuration.isApproved && configuration.isHostedTest) {
        FirebaseAppCheck.getInstance(app).installAppCheckProviderFactory(
            PlayIntegrityAppCheckProviderFactory.getInstance(),
        )
    }
    val sparkInbox = BuildConfig.SPARK_INBOX_SERVER_ID.takeIf { BuildConfig.DEBUG && it.isNotEmpty() }?.let {
        AndroidEnpoSparkInbox(auth, FirebaseAppCheck.getInstance(app), configuration, it)
    }
    return EnpoFirebasePairing(
        configuration = configuration,
        identity = identity,
        principal = EnpoSingleFlightFirebasePrincipal(object : EnpoFirebasePrincipal {
            override fun currentUid(): String? = auth.currentUser?.takeIf { it.isAnonymous }?.uid
            override suspend fun authenticate(): String {
                check(configuration.isApproved)
                // Never convert a different account into an installation principal implicitly.
                if (auth.currentUser != null) return currentUid() ?: throw EnpoFirebaseCallFailure("unauthenticated")
                return try {
                    auth.signInAnonymously().awaitEnpo().user?.uid
                        ?: throw EnpoFirebaseCallFailure("unauthenticated")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: FirebaseNetworkException) {
                    throw EnpoFirebaseCallFailure("network-unavailable")
                } catch (_: Exception) {
                    throw EnpoFirebaseCallFailure("unauthenticated")
                }
            }
        }, applicationScope),
        callable = EnpoFirebaseCallable { name, payload ->
            check(configuration.isApproved)
            check(name == "claimConnectPairingV1" || name == "updateConnectPushTokenV1")
            try {
                if (sparkInbox != null) return@EnpoFirebaseCallable sparkInbox.call(name, payload)
                val data = functions.getHttpsCallable(name).apply {
                    setTimeout(20, TimeUnit.SECONDS)
                }.call(payload).awaitEnpo().data
                val map = data as? Map<*, *> ?: throw EnpoFirebaseCallFailure("invalid-response")
                if (map.keys.any { it !is String }) throw EnpoFirebaseCallFailure("invalid-response")
                map.entries.associate { it.key as String to it.value }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: FirebaseFunctionsException) {
                if (failure.cause is FirebaseNetworkException || failure.cause is IOException) {
                    throw EnpoFirebaseCallFailure("network-unavailable")
                }
                // SDK error messages/details can contain payloads. Preserve only typed codes.
                throw EnpoFirebaseCallFailure(failure.code.name.lowercase().replace('_', '-'))
            } catch (failure: EnpoFirebaseCallFailure) {
                throw failure
            } catch (_: FirebaseNetworkException) {
                throw EnpoFirebaseCallFailure("network-unavailable")
            } catch (_: IOException) {
                throw EnpoFirebaseCallFailure("network-unavailable")
            } catch (_: Exception) {
                throw EnpoFirebaseCallFailure("unavailable")
            }
        },
        vault = vault,
        deviceInfo = EnpoPairingDeviceInfo(
            "android",
            listOf(Build.MANUFACTURER, Build.MODEL).filter(String::isNotBlank).joinToString(" ").take(120),
            BuildConfig.VERSION_NAME.take(50),
        ),
    )
}

private fun firebaseEmulatorApp(context: Context): FirebaseApp {
    val existing = try {
        FirebaseApp.getInstance(EnpoFirebaseEmulatorAppName)
    } catch (_: IllegalStateException) {
        null
    }
    val app = existing ?: checkNotNull(FirebaseApp.initializeApp(
        context,
        FirebaseOptions.Builder()
            .setProjectId(EnpoFirebaseConfiguration.EmulatorProject)
            // Firebase Functions asks IID for optional context before using its emulator.
            // These isolated, non-cloud identifiers satisfy SDK format checks only; the
            // durable/runtime trust identity remains EnpoFirebaseConfiguration.EmulatorApp.
            .setApplicationId(EnpoFirebaseEmulatorSdkApplicationId)
            .setApiKey(EnpoFirebaseEmulatorSdkApiKey)
            .build(),
        EnpoFirebaseEmulatorAppName,
    ))
    check(app.options.projectId == EnpoFirebaseConfiguration.EmulatorProject)
    check(app.options.applicationId == EnpoFirebaseEmulatorSdkApplicationId)
    check(app.options.apiKey == EnpoFirebaseEmulatorSdkApiKey)
    return app
}

/** Separate Keystore key and atomic no-backup files; legacy preferences are never opened. */
internal class AndroidEnpoFirebaseVault(context: Context) : EnpoFirebaseAssociationVault {
    private val directory = context.noBackupFilesDir
    private val identityFile = AtomicFile(File(directory, "enpo_firebase_identity_v1.json"))
    private val runtimeIdentityFile = AtomicFile(File(directory, "enpo_firebase_runtime_identity_v1.json"))
    private val associationFile = AtomicFile(File(directory, "enpo_firebase_association_v1.bin"))
    private val aad = "enpo-firebase-association-v1:${context.packageName}".encodeToByteArray()
    private val alias = "${context.packageName}.firebase-association.v1"

    /** A project/app identity is sticky for this installation; switching modes needs a data clear. */
    fun activate(requested: EnpoFirebaseRuntimeIdentity): EnpoFirebaseRuntimeIdentity? = try {
        if (exists(runtimeIdentityFile)) {
            Json.decodeFromString<EnpoFirebaseRuntimeIdentity>(runtimeIdentityFile.readFully().decodeToString())
                .takeIf { it == requested }
        } else {
            if (!requested.canClaimUnboundInstallation(
                    hasIdentity = exists(identityFile),
                    hasAssociation = exists(associationFile),
                )) {
                null
            } else {
                write(runtimeIdentityFile, Json.encodeToString(requested).encodeToByteArray())
                Json.decodeFromString<EnpoFirebaseRuntimeIdentity>(runtimeIdentityFile.readFully().decodeToString())
                    .takeIf { it == requested }
            }
        }
    } catch (_: Exception) {
        null
    }

    fun identity(onNewInstallation: () -> Unit): EnpoFirebaseIdentity {
        if (exists(identityFile)) {
            return Json.decodeFromString<EnpoFirebaseIdentity>(identityFile.readFully().decodeToString())
                .also { check(it.isValid()) }
        }
        check(!exists(associationFile)) { "Firebase installation identity is unavailable." }
        val value = EnpoFirebaseIdentity(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        // Sign out before the identity commit: process death can never bind a new install to an old UID.
        onNewInstallation()
        write(identityFile, Json.encodeToString(value).encodeToByteArray())
        check(Json.decodeFromString<EnpoFirebaseIdentity>(identityFile.readFully().decodeToString()) == value)
        return value
    }

    override suspend fun read(): EnpoFirebaseAssociation? {
        if (!exists(associationFile)) return null
        val bytes = associationFile.readFully()
        check(bytes.size > 12 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, existingKey() ?: error("Firebase storage key unavailable."),
            GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(aad)
        return Json.decodeFromString(cipher.doFinal(bytes.copyOfRange(12, bytes.size)).decodeToString())
    }

    override suspend fun save(association: EnpoFirebaseAssociation) {
        val key = existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        check(cipher.iv.size == 12)
        write(associationFile, cipher.iv + cipher.doFinal(Json.encodeToString(association).encodeToByteArray()))
    }

    private fun existingKey(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .getKey(alias, null) as? SecretKey

    // Android 7-10 AtomicFile may retain a .bak after process death. Let openRead recover it;
    // do not mistake that state for a new installation or an absent association.
    private fun exists(file: AtomicFile): Boolean = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }
}

internal suspend fun <T> Task<T>.awaitEnpo(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { completed ->
        if (!continuation.isActive) return@addOnCompleteListener
        if (completed.isSuccessful) continuation.resume(completed.result)
        else continuation.resumeWithException(completed.exception ?: EnpoFirebaseCallFailure("unavailable"))
    }
}
