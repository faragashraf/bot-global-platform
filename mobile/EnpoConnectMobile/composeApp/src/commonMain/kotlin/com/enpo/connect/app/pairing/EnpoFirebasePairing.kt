package com.enpo.connect.app.pairing

import com.botglobal.mobile.platform.notifications.PushDestination
import com.botglobal.mobile.platform.notifications.PushRegistration
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import com.enpo.connect.app.state.EnpoDeviceBootstrapResult
import com.enpo.connect.app.state.EnpoDeviceInfrastructure
import com.enpo.connect.app.state.EnpoSupportIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
data class EnpoFirebaseRuntimeIdentity(val projectId: String, val appId: String) {
    fun canClaimUnboundInstallation(hasIdentity: Boolean, hasAssociation: Boolean): Boolean =
        this == EnpoFirebaseRuntimeIdentity(
            EnpoFirebaseConfiguration.TestProject,
            EnpoFirebaseConfiguration.TestApp,
        ) || !hasIdentity && !hasAssociation
}

/** Product-local deployment allowlist. Production stays disabled until separately approved. */
data class EnpoFirebaseConfiguration(
    val environment: String,
    val projectId: String,
    val appId: String,
    val packageName: String,
    val emulatorHost: String? = null,
    val activeIdentity: EnpoFirebaseRuntimeIdentity? = null,
) {
    val requestedIdentity: EnpoFirebaseRuntimeIdentity? get() =
        EnpoFirebaseRuntimeIdentity(projectId, appId).takeIf { isHostedTest || isLocalEmulator }
    val isHostedTest: Boolean get() = environment == "test" && projectId == TestProject &&
        appId == TestApp && packageName == TestPackage && emulatorHost == null
    val isLocalEmulator: Boolean get() = environment == "test" && projectId == EmulatorProject &&
        appId == EmulatorApp && packageName == TestPackage && isBoundedEmulatorHost(emulatorHost)
    val isApproved: Boolean get() = requestedIdentity != null && requestedIdentity == activeIdentity

    companion object {
        const val TestProject = "enpo-connect-ac95e"
        const val TestApp = "1:1050239113874:android:9c956c25b2ee6368ee644b"
        const val TestPackage = "com.enpo.connect.test"
        const val EmulatorProject = "demo-enpo-connect-test"
        const val EmulatorApp = "demo-android-app"

        fun resolve(
            environment: String,
            defaultProjectId: String,
            defaultAppId: String,
            packageName: String,
            debug: Boolean,
            emulatorEnabled: Boolean,
            emulatorHost: String,
        ): EnpoFirebaseConfiguration = when {
            !emulatorEnabled -> EnpoFirebaseConfiguration(
                environment, defaultProjectId, defaultAppId, packageName,
            )
            debug && isBoundedEmulatorHost(emulatorHost) -> EnpoFirebaseConfiguration(
                "test", EmulatorProject, EmulatorApp, packageName, emulatorHost,
            )
            else -> EnpoFirebaseConfiguration(environment, "", "", packageName)
        }

        fun isBoundedEmulatorHost(host: String?): Boolean = host != null && host.length in 1..253 &&
            host.none { it == '/' || it == ':' || it == '@' || it.isWhitespace() } &&
            host.split('.').all { label ->
                fun Char.isAsciiLetterOrDigit() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
                label.length in 1..63 && label.first().isAsciiLetterOrDigit() &&
                    label.last().isAsciiLetterOrDigit() && label.all { it.isAsciiLetterOrDigit() || it == '-' }
            }
    }
}

object EnpoFirebaseQrContract {
    private val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val qr = Regex("enc2p1:(test|production):($uuid)\\.([A-Za-z0-9_-]{43})")
    fun isUuid(value: String): Boolean = Regex(uuid).matches(value)
    // 256 mod 6 = 4: the last sextet must have its two low bits zero, rejecting aliases.
    fun isCanonicalDigest(value: String): Boolean = value.length == 43 &&
        value.all { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_" } &&
        value.last() in "AEIMQUYcgkosw048"

    fun accepts(payload: String, environment: String): Boolean {
        val match = qr.matchEntire(payload) ?: return false
        return match.groupValues[1] == environment && isCanonicalDigest(match.groupValues[3])
    }
}

@Serializable
data class EnpoFirebaseIdentity(val stableDeviceId: String, val installationId: String) {
    fun isValid() = EnpoFirebaseQrContract.isUuid(stableDeviceId) && EnpoFirebaseQrContract.isUuid(installationId) &&
        stableDeviceId != installationId
    override fun toString() = "EnpoFirebaseIdentity(<redacted>)"
}

@Serializable
data class EnpoFirebaseAssociation(
    val environment: String,
    val projectId: String,
    val appId: String,
    val firebaseUid: String,
    val identity: EnpoFirebaseIdentity,
    val associationId: String,
    val ownerExternalSubjectId: String,
    val pushGeneration: Long = 0,
) {
    fun matches(config: EnpoFirebaseConfiguration, local: EnpoFirebaseIdentity, uid: String?): Boolean =
        config.isApproved && environment == config.environment && projectId == config.projectId && appId == config.appId &&
            firebaseUid.isNotBlank() && firebaseUid == uid && identity == local && identity.isValid() &&
            EnpoFirebaseQrContract.isCanonicalDigest(associationId) && Regex("[0-9]{1,50}").matches(ownerExternalSubjectId) &&
            pushGeneration in 0..MaxGeneration
    override fun toString() = "EnpoFirebaseAssociation(<redacted>)"

    companion object { const val MaxGeneration = 9_007_199_254_740_991L }
}

/** Throws for unreadable storage; null means truly absent. Never stores a legacy Device credential. */
interface EnpoFirebaseAssociationVault {
    suspend fun read(): EnpoFirebaseAssociation?
    suspend fun save(association: EnpoFirebaseAssociation)
}

interface EnpoFirebasePrincipal {
    fun currentUid(): String?
    suspend fun authenticate(): String
}

/** The application owns authentication; cancelling a UI waiter must not release a pending SDK sign-in. */
class EnpoSingleFlightFirebasePrincipal(
    private val delegate: EnpoFirebasePrincipal,
    private val applicationScope: CoroutineScope,
) : EnpoFirebasePrincipal {
    private val operation = Mutex()
    private var inFlight: Deferred<String>? = null

    override fun currentUid(): String? = delegate.currentUid()

    override suspend fun authenticate(): String {
        currentCoroutineContext().ensureActive()
        val authentication = operation.withLock {
            // Only a completed operation can be replaced, including failures with no remaining waiters.
            // The delegate reuses the SDK's current principal after a successful sign-in.
            inFlight?.takeUnless { it.isCompleted }
                ?: applicationScope.async { delegate.authenticate() }.also { inFlight = it }
        }
        // Cancellation propagates to this caller without cancelling the application-owned Deferred.
        return authentication.await()
    }
}

fun interface EnpoFirebaseCallable {
    suspend fun call(name: String, payload: Map<String, Any>): Map<String, Any?>
}

class EnpoFirebaseCallFailure(val code: String) : Exception("Firebase callable failed: $code")

fun interface EnpoDurablePairing {
    /** Null is success only after validated durable readback. */
    suspend fun pair(qrPayload: String): EnpoPairingError?
}

/** A single application-scoped owner serializes claim and push CAS updates. */
class EnpoFirebasePairing(
    private val configuration: EnpoFirebaseConfiguration,
    private val identity: suspend () -> EnpoFirebaseIdentity,
    private val principal: EnpoFirebasePrincipal,
    private val callable: EnpoFirebaseCallable,
    private val vault: EnpoFirebaseAssociationVault,
    private val deviceInfo: EnpoPairingDeviceInfo,
    private val retryDelay: suspend () -> Unit = { delay(500) },
) : EnpoDurablePairing, EnpoDeviceInfrastructure, PushRegistration {
    private val operation = Mutex()

    override suspend fun pair(qrPayload: String): EnpoPairingError? = operation.withLock {
        if (!configuration.isApproved) return@withLock EnpoPairingError.ServerUnavailable
        if (!EnpoFirebaseQrContract.accepts(qrPayload, configuration.environment)) return@withLock EnpoPairingError.InvalidQr
        try {
            val local = identity()
            if (!local.isValid()) return@withLock EnpoPairingError.CredentialUnreadable
            val previous = vault.read()
            // Never silently replace a durable association or mint a new principal over it.
            if (previous != null) return@withLock EnpoPairingError.AlreadyUsed
            val uid = principal.authenticate()
            if (uid.isBlank() || principal.currentUid() != uid) return@withLock EnpoPairingError.Unauthorized
            val payload = buildMap<String, Any> {
                put("qrPayload", qrPayload)
                put("stableDeviceId", local.stableDeviceId)
                put("installationId", local.installationId)
                put("platform", "android")
                deviceInfo.deviceName?.let { put("deviceName", it) }
                deviceInfo.appVersion?.let { put("appVersion", it) }
            }
            var response: Map<String, Any?>? = null
            // One retry, with the exact original payload and principal; never retry rejection/expiry.
            for (attempt in 0..1) {
                if (principal.currentUid() != uid) return@withLock EnpoPairingError.Unauthorized
                try {
                    response = callable.call("claimConnectPairingV1", payload)
                    break
                } catch (failure: EnpoFirebaseCallFailure) {
                    if (attempt == 1 || (failure.code != "unavailable" && failure.code != "network-unavailable")) {
                        throw failure
                    }
                    retryDelay()
                }
            }
            val result = response ?: return@withLock EnpoPairingError.ServerError
            if (result["status"] != "completed" || result["stableDeviceId"] != local.stableDeviceId) {
                return@withLock EnpoPairingError.ServerError
            }
            val association = EnpoFirebaseAssociation(
                configuration.environment, configuration.projectId, configuration.appId, uid, local,
                result["associationId"] as? String ?: return@withLock EnpoPairingError.ServerError,
                result["ownerExternalSubjectId"] as? String ?: return@withLock EnpoPairingError.ServerError,
            )
            if (!association.matches(configuration, local, principal.currentUid())) return@withLock EnpoPairingError.ServerError
            try {
                persist(association)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock EnpoPairingError.PersistenceFailure
            }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: EnpoFirebaseCallFailure) {
            when (failure.code) {
                "unauthenticated" -> EnpoPairingError.Unauthorized
                "permission-denied" -> EnpoPairingError.Forbidden
                "deadline-exceeded" -> EnpoPairingError.Expired
                "invalid-argument" -> EnpoPairingError.InvalidQr
                "failed-precondition", "not-found" -> EnpoPairingError.InvalidExpiredOrAlreadyUsed
                "network-unavailable" -> EnpoPairingError.NetworkUnavailable
                "unavailable" -> EnpoPairingError.ServerUnavailable
                else -> EnpoPairingError.ServerError
            }
        } catch (_: Exception) {
            EnpoPairingError.CredentialUnreadable
        }
    }

    override suspend fun inspect(): EnpoDeviceBootstrapResult = operation.withLock {
        try {
            if (!configuration.isApproved) return@withLock EnpoDeviceBootstrapResult.CredentialUnreadable
            val local = identity()
            if (!local.isValid()) return@withLock EnpoDeviceBootstrapResult.CredentialUnreadable
            val stored = vault.read() ?: return@withLock EnpoDeviceBootstrapResult.Unpaired
            if (stored.matches(configuration, local, principal.currentUid())) EnpoDeviceBootstrapResult.FirebaseAssociationAvailable
            else EnpoDeviceBootstrapResult.CredentialUnreadable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            EnpoDeviceBootstrapResult.CredentialUnreadable
        }
    }

    override suspend fun supportIdentity(): EnpoSupportIdentity? = operation.withLock {
        try {
            if (!configuration.isApproved) return@withLock null
            val local = identity()
            if (!local.isValid()) return@withLock null
            val stored = vault.read() ?: return@withLock null
            if (!stored.matches(configuration, local, principal.currentUid())) return@withLock null
            EnpoSupportIdentity(
                environment = stored.environment,
                associationId = stored.associationId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun register(destination: PushDestination): PushRegistrationOutcome = operation.withLock {
        if (destination.provider != "fcm" || destination.identifier.value.isBlank() || destination.identifier.value.length > 4096) {
            return@withLock PushRegistrationOutcome.Rejected
        }
        try {
            var stored = vault.read() ?: return@withLock PushRegistrationOutcome.AuthenticationRequired
            val local = identity()
            // Up to three CAS attempts. Stale replies advance durable generation; never loop forever.
            repeat(3) {
                if (!stored.matches(configuration, local, principal.currentUid())) return@withLock PushRegistrationOutcome.AuthenticationRequired
                val result = callable.call("updateConnectPushTokenV1", mapOf(
                    "associationId" to stored.associationId,
                    "ownerExternalSubjectId" to stored.ownerExternalSubjectId,
                    "stableDeviceId" to local.stableDeviceId,
                    "installationId" to local.installationId,
                    "provider" to "fcm",
                    "registrationToken" to destination.identifier.value,
                    "expectedGeneration" to stored.pushGeneration,
                ))
                val number = result["generation"] as? Number ?: return@withLock PushRegistrationOutcome.Rejected
                val generation = number.toLong()
                if (generation !in stored.pushGeneration..EnpoFirebaseAssociation.MaxGeneration || number.toDouble() != generation.toDouble()) {
                    return@withLock PushRegistrationOutcome.Rejected
                }
                val status = result["status"]
                if (status != "registered" && status != "stale") return@withLock PushRegistrationOutcome.Rejected
                if (status == "registered" && generation > stored.pushGeneration + 1) return@withLock PushRegistrationOutcome.Rejected
                stored = stored.copy(pushGeneration = generation)
                persist(stored)
                if (status == "registered") return@withLock PushRegistrationOutcome.Registered
            }
            PushRegistrationOutcome.RetryableFailure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: EnpoFirebaseCallFailure) {
            when (failure.code) {
                "unauthenticated", "permission-denied", "not-found", "failed-precondition" -> PushRegistrationOutcome.AuthenticationRequired
                "unavailable", "network-unavailable", "deadline-exceeded" -> PushRegistrationOutcome.RetryableFailure
                else -> PushRegistrationOutcome.Rejected
            }
        } catch (_: Exception) {
            PushRegistrationOutcome.RetryableFailure
        }
    }

    // The approved contract has no association-revoke callable. Do not claim successful unpair,
    // clear the association, or fall back to a legacy endpoint.
    override suspend fun unregister() = PushRegistrationOutcome.Rejected

    private suspend fun persist(value: EnpoFirebaseAssociation) {
        check(principal.currentUid() == value.firebaseUid)
        vault.save(value)
        check(vault.read() == value)
        check(principal.currentUid() == value.firebaseUid)
    }
}
