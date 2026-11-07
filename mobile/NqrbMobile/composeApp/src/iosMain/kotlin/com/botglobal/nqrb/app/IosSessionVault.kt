package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.identity.IdentityKind
import com.botglobal.mobile.platform.identity.MobileSession
import com.botglobal.mobile.platform.identity.SessionVault
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.Foundation.NSUserDefaults

internal class IosSessionVault(
    namespace: String,
    private val secureStore: NqrbIosSecureSessionStore = UnavailableNqrbIosSecureSessionStore,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
) : SessionVault {
    private val legacyPlaintextKey = "$namespace.mobile_session"
    private val invalidatedKey = "$namespace.mobile_session.invalidated"
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun restore(): MobileSession? {
        removeLegacyPlaintext()
        if (defaults.boolForKey(invalidatedKey)) {
            bestEffortClear()
            return null
        }
        val result = runCatching { secureStore.read() }.getOrElse {
            invalidateAndClear()
            return null
        }
        val payload = when (result.status) {
            NqrbIosSessionReadStatus.Found -> result.value?.takeIf(String::isNotBlank)
                ?: run {
                    invalidateAndClear()
                    return null
                }
            NqrbIosSessionReadStatus.NotFound -> return null
            // Before first unlock this is neither corruption nor logout. In
            // particular, do not set the durable invalidation latch or delete.
            NqrbIosSessionReadStatus.ProtectedDataUnavailable -> return null
            NqrbIosSessionReadStatus.Failed -> {
                invalidateAndClear()
                return null
            }
        }
        return runCatching { json.decodeFromString<StoredMobileSession>(payload).toDomain() }
            .getOrElse {
                invalidateAndClear()
                null
            }
    }

    override suspend fun save(session: MobileSession) {
        removeLegacyPlaintext()
        defaults.setBool(true, forKey = invalidatedKey)
        val payload = json.encodeToString(StoredMobileSession.fromDomain(session))
        if (!secureStore.save(payload)) throw IosSessionVaultException()
        defaults.setBool(false, forKey = invalidatedKey)
    }

    override suspend fun clear() {
        removeLegacyPlaintext()
        defaults.setBool(true, forKey = invalidatedKey)
        if (!secureStore.clear()) throw IosSessionVaultException()
    }

    private fun removeLegacyPlaintext() {
        defaults.removeObjectForKey(legacyPlaintextKey)
    }

    private fun invalidateAndClear() {
        defaults.setBool(true, forKey = invalidatedKey)
        bestEffortClear()
    }

    private fun bestEffortClear() {
        runCatching { secureStore.clear() }
    }
}

internal class IosSessionVaultException : Exception()

@Serializable
private data class StoredMobileSession(
    val accessToken: String,
    val accessExpiresAtUtc: String,
    val refreshToken: String,
    val refreshExpiresAtUtc: String,
    val membershipId: String,
    val subjectId: String,
    val displayName: String,
    val identityKind: String,
    val applicationKey: String,
) {
    fun toDomain() = MobileSession(
        accessToken = accessToken,
        accessExpiresAtUtc = accessExpiresAtUtc,
        refreshToken = refreshToken,
        refreshExpiresAtUtc = refreshExpiresAtUtc,
        identity = ApplicationIdentity(
            membershipId = membershipId,
            subjectId = subjectId,
            displayName = displayName,
            kind = runCatching { IdentityKind.valueOf(identityKind) }.getOrDefault(IdentityKind.Registered),
            applicationKey = applicationKey,
        ),
    )

    companion object {
        fun fromDomain(session: MobileSession) = StoredMobileSession(
            accessToken = session.accessToken,
            accessExpiresAtUtc = session.accessExpiresAtUtc,
            refreshToken = session.refreshToken,
            refreshExpiresAtUtc = session.refreshExpiresAtUtc,
            membershipId = session.identity.membershipId,
            subjectId = session.identity.subjectId,
            displayName = session.identity.displayName,
            identityKind = session.identity.kind.name,
            applicationKey = session.identity.applicationKey,
        )
    }
}
