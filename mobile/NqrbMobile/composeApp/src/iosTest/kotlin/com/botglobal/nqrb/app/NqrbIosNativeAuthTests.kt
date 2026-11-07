package com.botglobal.nqrb.app

import com.botglobal.nqrb.app.data.NqrbIdentityApi
import com.botglobal.nqrb.app.data.NqrbSessionAvailability
import com.botglobal.mobile.platform.identity.ApplicationIdentity
import com.botglobal.mobile.platform.identity.FederatedCredential
import com.botglobal.mobile.platform.identity.FederatedCredentialResult
import com.botglobal.mobile.platform.identity.FederatedCredentialType
import com.botglobal.mobile.platform.identity.FederatedIdentityProvider
import com.botglobal.mobile.platform.identity.IdentityKind
import com.botglobal.mobile.platform.identity.MobileSession
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NqrbIosGoogleCredentialProviderTests {
    @Test
    fun success_returns_only_google_id_token_credential() = runTest {
        val host = FakeGoogleHost()
        val result = async { NqrbIosGoogleCredentialProvider(host).acquire(FederatedIdentityProvider.Google) }
        runCurrent()

        host.complete(NqrbIosGoogleCredentialStatus.Success, "google-id-token")

        val acquired = assertIs<FederatedCredentialResult.Acquired>(result.await())
        assertEquals(FederatedIdentityProvider.Google, acquired.credential.provider)
        assertEquals("google-id-token", acquired.credential.value)
    }

    @Test
    fun cancellation_and_missing_configuration_are_safe_results() = runTest {
        val cancelledHost = FakeGoogleHost()
        val cancelled = async {
            NqrbIosGoogleCredentialProvider(cancelledHost).acquire(FederatedIdentityProvider.Google)
        }
        runCurrent()
        cancelledHost.complete(NqrbIosGoogleCredentialStatus.Cancelled)
        assertEquals(FederatedCredentialResult.Cancelled, cancelled.await())

        val missingHost = FakeGoogleHost()
        val missing = async {
            NqrbIosGoogleCredentialProvider(missingHost).acquire(FederatedIdentityProvider.Google)
        }
        runCurrent()
        missingHost.complete(NqrbIosGoogleCredentialStatus.ConfigurationMissing)
        assertEquals(FederatedCredentialResult.ConfigurationMissing, missing.await())
    }

    @Test
    fun cancelled_coroutine_ignores_late_and_duplicate_callbacks() = runTest {
        val host = FakeGoogleHost()
        val result = async { NqrbIosGoogleCredentialProvider(host).acquire(FederatedIdentityProvider.Google) }
        runCurrent()

        result.cancel()
        host.complete(NqrbIosGoogleCredentialStatus.Success, "late-token")
        host.complete(NqrbIosGoogleCredentialStatus.Failed)

        assertTrue(result.isCancelled)
    }

    @Test
    fun duplicate_callbacks_resume_the_coroutine_only_once() = runTest {
        val host = FakeGoogleHost()
        val result = async { NqrbIosGoogleCredentialProvider(host).acquire(FederatedIdentityProvider.Google) }
        runCurrent()

        host.complete(NqrbIosGoogleCredentialStatus.Success, "first-token")
        host.complete(NqrbIosGoogleCredentialStatus.Failed)

        val acquired = assertIs<FederatedCredentialResult.Acquired>(result.await())
        assertEquals("first-token", acquired.credential.value)
    }

    private class FakeGoogleHost : NqrbIosGoogleCredentialHost {
        private var callback: ((NqrbIosGoogleCredentialResult) -> Unit)? = null

        override fun acquireGoogleCredential(completion: (NqrbIosGoogleCredentialResult) -> Unit) {
            callback = completion
        }

        fun complete(status: NqrbIosGoogleCredentialStatus, token: String? = null) {
            callback?.invoke(NqrbIosGoogleCredentialResult(status, token))
        }
    }
}

class IosSessionVaultTests {
    @Test
    fun protected_data_unavailable_preserves_session_until_unlock() = runTest {
        val fixture = VaultFixture()
        fixture.vault.save(session())
        val stored = fixture.store.value
        fixture.store.readStatus = NqrbIosSessionReadStatus.ProtectedDataUnavailable

        assertNull(fixture.vault.restore())
        assertEquals(stored, fixture.store.value)
        assertEquals(false, fixture.defaults.boolForKey(fixture.invalidatedKey))

        fixture.store.readStatus = null
        assertEquals("access-token", fixture.vault.restore()?.accessToken)
        fixture.dispose()
    }

    @Test
    fun legacy_plaintext_session_is_removed_without_migration() = runTest {
        val fixture = VaultFixture()
        fixture.defaults.setObject("legacy-token-json", forKey = fixture.legacyKey)

        assertNull(fixture.vault.restore())
        assertNull(fixture.defaults.objectForKey(fixture.legacyKey))
        fixture.dispose()
    }

    @Test
    fun failed_keychain_save_cannot_restore_an_authenticated_session() = runTest {
        val fixture = VaultFixture(store = FakeSecureStore(saveSucceeds = false))

        assertFailsWith<IosSessionVaultException> { fixture.vault.save(session()) }
        assertNull(fixture.vault.restore())
        assertTrue(fixture.defaults.boolForKey(fixture.invalidatedKey))
        fixture.dispose()
    }

    @Test
    fun successful_keychain_round_trip_restores_the_nqrb_session() = runTest {
        val fixture = VaultFixture()
        fixture.vault.save(session())

        assertEquals("access-token", fixture.vault.restore()?.accessToken)
        assertNull(fixture.defaults.objectForKey(fixture.legacyKey))
        fixture.dispose()
    }

    @Test
    fun failed_read_and_delete_during_real_logout_cannot_restore_old_session() = runTest {
        val fixture = VaultFixture()
        var requests = 0
        val api = NqrbIdentityApi(
            HttpClient(MockEngine {
                requests++
                respond(
                    """{"accessToken":"access-token","accessExpiresAtUtc":"2099-01-01T00:00:00Z","refreshToken":"refresh-token","refreshExpiresAtUtc":"2099-02-01T00:00:00Z","identity":{"membershipId":"membership","subjectId":"subject","displayName":"Nqrb User","isGuest":false,"applicationKey":"nqrb"}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }),
            "https://synthetic.invalid",
            fixture.vault,
        )
        api.authenticate(
            FederatedCredential(
                FederatedIdentityProvider.Google,
                FederatedCredentialType.IdToken,
                "synthetic-id-token",
            ),
        )
        assertIs<NqrbSessionAvailability.Online>(api.availability.value)
        assertEquals(1, requests)

        val storedPayload = fixture.store.value
        fixture.store.readStatus = NqrbIosSessionReadStatus.Failed
        fixture.store.clearSucceeds = false
        assertFailsWith<IosSessionVaultException> { api.logout() }

        fixture.store.readStatus = null
        assertNull(fixture.vault.restore())
        assertEquals(storedPayload, fixture.store.value)
        assertTrue(fixture.defaults.boolForKey(fixture.invalidatedKey))
        assertIs<NqrbSessionAvailability.Unavailable>(api.availability.value)
        assertEquals(1, requests)
        fixture.dispose()
    }

    @Test
    fun blank_and_corrupt_keychain_payloads_are_durably_invalidated() = runTest {
        listOf("", "{not-json").forEach { invalidPayload ->
            val fixture = VaultFixture()
            fixture.store.value = invalidPayload
            fixture.store.clearSucceeds = false

            assertNull(fixture.vault.restore())
            assertEquals(invalidPayload, fixture.store.value)
            assertTrue(fixture.defaults.boolForKey(fixture.invalidatedKey))
            assertNull(fixture.vault.restore())
            fixture.dispose()
        }
    }

    @Test
    fun thrown_keychain_read_is_durably_invalidated() = runTest {
        val fixture = VaultFixture()
        fixture.store.value = "retained-payload"
        fixture.store.readThrows = true
        fixture.store.clearSucceeds = false

        assertNull(fixture.vault.restore())
        assertEquals("retained-payload", fixture.store.value)
        assertTrue(fixture.defaults.boolForKey(fixture.invalidatedKey))
        fixture.dispose()
    }

    private class VaultFixture(
        val store: FakeSecureStore = FakeSecureStore(),
    ) {
        private val namespace = "nqrb-test-${NSUUID.UUID().UUIDString}"
        val defaults = NSUserDefaults.standardUserDefaults
        val legacyKey = "$namespace.mobile_session"
        val invalidatedKey = "$namespace.mobile_session.invalidated"
        val vault = IosSessionVault(namespace, store, defaults)

        fun dispose() {
            defaults.removeObjectForKey(legacyKey)
            defaults.removeObjectForKey(invalidatedKey)
        }
    }

    private class FakeSecureStore(
        private val saveSucceeds: Boolean = true,
    ) : NqrbIosSecureSessionStore {
        var value: String? = null
        var readStatus: NqrbIosSessionReadStatus? = null
        var readThrows: Boolean = false
        var clearSucceeds: Boolean = true

        override fun read(): NqrbIosSessionReadResult {
            if (readThrows) throw IosSessionVaultException()
            return when (readStatus) {
                NqrbIosSessionReadStatus.ProtectedDataUnavailable ->
                    NqrbIosSessionReadResult(NqrbIosSessionReadStatus.ProtectedDataUnavailable)
                NqrbIosSessionReadStatus.Failed -> NqrbIosSessionReadResult(NqrbIosSessionReadStatus.Failed)
                NqrbIosSessionReadStatus.NotFound -> NqrbIosSessionReadResult(NqrbIosSessionReadStatus.NotFound)
                NqrbIosSessionReadStatus.Found, null -> value?.let {
                    NqrbIosSessionReadResult(NqrbIosSessionReadStatus.Found, it)
                } ?: NqrbIosSessionReadResult(NqrbIosSessionReadStatus.NotFound)
            }
        }

        override fun save(value: String): Boolean {
            if (!saveSucceeds) return false
            this.value = value
            return true
        }

        override fun clear(): Boolean {
            if (!clearSucceeds) return false
            value = null
            return true
        }
    }

    private fun session() = MobileSession(
        accessToken = "access-token",
        accessExpiresAtUtc = "2099-01-01T00:00:00Z",
        refreshToken = "refresh-token",
        refreshExpiresAtUtc = "2099-02-01T00:00:00Z",
        identity = ApplicationIdentity(
            membershipId = "membership",
            subjectId = "subject",
            displayName = "Nqrb User",
            kind = IdentityKind.Registered,
            applicationKey = "nqrb",
        ),
    )
}
