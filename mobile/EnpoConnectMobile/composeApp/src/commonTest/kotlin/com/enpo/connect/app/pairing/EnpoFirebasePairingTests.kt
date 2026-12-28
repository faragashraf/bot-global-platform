package com.enpo.connect.app.pairing

import com.botglobal.mobile.platform.device.PermissionController
import com.botglobal.mobile.platform.device.PermissionKind
import com.botglobal.mobile.platform.device.PermissionState
import com.botglobal.mobile.platform.invitations.QrScanResult
import com.botglobal.mobile.platform.invitations.QrScannerCapability
import com.botglobal.mobile.platform.notifications.InMemoryMobileDeviceCredentialVault
import com.botglobal.mobile.platform.notifications.MobileDeviceCredential
import com.botglobal.mobile.platform.notifications.OpaquePushDestinationId
import com.botglobal.mobile.platform.notifications.PushDestination
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import com.enpo.connect.app.state.EnpoDeviceBootstrapResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EnpoFirebasePairingTests {
    @Test fun hostedTestIsTheDefaultAndRequiresItsPersistedIdentity() {
        val requested = EnpoFirebaseConfiguration.resolve(
            "test",
            EnpoFirebaseConfiguration.TestProject,
            EnpoFirebaseConfiguration.TestApp,
            EnpoFirebaseConfiguration.TestPackage,
            debug = true,
            emulatorEnabled = false,
            emulatorHost = "",
        )
        assertTrue(requested.isHostedTest)
        assertFalse(requested.isLocalEmulator)
        assertFalse(requested.isApproved)
        assertTrue(requested.copy(activeIdentity = requested.requestedIdentity).isApproved)
    }

    @Test fun emulatorRequiresExplicitDebugOptInBoundedHostAndEmulatorIdentity() {
        val requested = EnpoFirebaseConfiguration.resolve(
            "test",
            EnpoFirebaseConfiguration.TestProject,
            EnpoFirebaseConfiguration.TestApp,
            EnpoFirebaseConfiguration.TestPackage,
            debug = true,
            emulatorEnabled = true,
            emulatorHost = "127.0.0.1",
        )
        assertTrue(requested.isLocalEmulator)
        assertEquals(EnpoFirebaseConfiguration.EmulatorProject, requested.projectId)
        assertEquals(EnpoFirebaseConfiguration.EmulatorApp, requested.appId)
        assertEquals("127.0.0.1", requested.emulatorHost)
        assertTrue(requested.copy(activeIdentity = requested.requestedIdentity).isApproved)
    }

    @Test fun unboundLegacyIdentityStateRemainsHostedAndCannotMigrateToEmulator() {
        val hosted = EnpoFirebaseRuntimeIdentity(
            EnpoFirebaseConfiguration.TestProject,
            EnpoFirebaseConfiguration.TestApp,
        )
        val emulator = EnpoFirebaseRuntimeIdentity(
            EnpoFirebaseConfiguration.EmulatorProject,
            EnpoFirebaseConfiguration.EmulatorApp,
        )
        assertTrue(hosted.canClaimUnboundInstallation(hasIdentity = true, hasAssociation = false))
        assertTrue(hosted.canClaimUnboundInstallation(hasIdentity = false, hasAssociation = true))
        assertFalse(emulator.canClaimUnboundInstallation(hasIdentity = true, hasAssociation = false))
        assertFalse(emulator.canClaimUnboundInstallation(hasIdentity = false, hasAssociation = true))
        assertTrue(emulator.canClaimUnboundInstallation(hasIdentity = false, hasAssociation = false))
    }

    @Test fun emulatorFailsClosedOutsideDebugAndForUnboundedHosts() {
        val invalidHosts = listOf("", "http://127.0.0.1", "127.0.0.1:9099", "user@host", "host/path",
            "host name", "-host", "host-", "a".repeat(64) + ".test", "a".repeat(254))
        invalidHosts.forEach { host ->
            assertFalse(EnpoFirebaseConfiguration.isBoundedEmulatorHost(host), host)
            val requested = EnpoFirebaseConfiguration.resolve(
                "test", EnpoFirebaseConfiguration.TestProject, EnpoFirebaseConfiguration.TestApp,
                EnpoFirebaseConfiguration.TestPackage, debug = true, emulatorEnabled = true, emulatorHost = host,
            )
            assertFalse(requested.copy(activeIdentity = requested.requestedIdentity).isApproved, host)
        }
        val release = EnpoFirebaseConfiguration.resolve(
            "production", "production-project", "production-app", "com.enpo.connect",
            debug = false, emulatorEnabled = true, emulatorHost = "127.0.0.1",
        )
        assertFalse(release.isLocalEmulator)
        assertFalse(release.copy(activeIdentity = release.requestedIdentity).isApproved)
    }

    @Test fun persistedProjectOrAppMismatchBlocksAuthenticationAndCalls() = runTest {
        val emulator = EnpoFirebaseConfiguration(
            "test",
            EnpoFirebaseConfiguration.EmulatorProject,
            EnpoFirebaseConfiguration.EmulatorApp,
            EnpoFirebaseConfiguration.TestPackage,
            "127.0.0.1",
            HostedIdentity,
        )
        val f = Fixture(emulator)
        assertEquals(EnpoPairingError.ServerUnavailable, f.service.pair(Qr))
        assertEquals(EnpoDeviceBootstrapResult.CredentialUnreadable, f.service.inspect())
        assertEquals(0, f.authCalls)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun productionProjectAndAppIdentityRemainDisabled() {
        val production = EnpoFirebaseConfiguration(
            "production", "enpo-production", "production-app", "com.enpo.connect",
            activeIdentity = EnpoFirebaseRuntimeIdentity("enpo-production", "production-app"),
        )
        assertFalse(production.isHostedTest)
        assertFalse(production.isLocalEmulator)
        assertFalse(production.isApproved)
    }

    @Test fun strictQrRejectsLegacyUrlsWhitespaceUppercaseAndNoncanonicalSecret() {
        assertTrue(EnpoFirebaseQrContract.accepts(Qr, "test"))
        val invalid = listOf("opaque_legacy_abcdefghijklmnop", "https://example.com/$Qr", " $Qr", "$Qr\n",
            Qr.replace("enc2p1", "enc2p2"), Qr.replace("test", "TEST"), Qr.replace("abcd", "ABCD"),
            Qr + "=", Qr.dropLast(1), Qr.dropLast(1) + "B", Qr.replace(':', '/'))
        invalid.forEach { assertFalse(EnpoFirebaseQrContract.accepts(it, "test"), it) }
        assertFalse(EnpoFirebaseQrContract.accepts(Qr, "production"))
    }

    @Test fun acceptsAllCanonicalLastSextetsAndRejectsAliases() {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        alphabet.forEachIndexed { index, character ->
            assertEquals(index % 4 == 0, EnpoFirebaseQrContract.accepts(Qr.dropLast(1) + character, "test"))
        }
    }

    @Test fun wrongEnvironmentNeverAuthenticatesOrCalls() = runTest {
        val f = Fixture()
        assertEquals(EnpoPairingError.InvalidQr, f.service.pair(Qr.replace(":test:", ":production:")))
        assertEquals(0, f.authCalls)
        assertEquals(0, f.calls.size)
    }

    @Test fun unapprovedProjectPackageAppAndProductionFailClosed() = runTest {
        listOf(Config.copy(projectId = "other"), Config.copy(packageName = "com.enpo.connect"),
            Config.copy(appId = "other"), Config.copy(environment = "production")).forEach { config ->
            val f = Fixture(config)
            assertEquals(EnpoPairingError.ServerUnavailable, f.service.pair(Qr))
            assertEquals(EnpoDeviceBootstrapResult.CredentialUnreadable, f.service.inspect())
            assertEquals(0, f.authCalls)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun claimUsesExactContractAndDurableAssociation() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        assertEquals("claimConnectPairingV1", f.calls.single().first)
        assertEquals(mapOf("qrPayload" to Qr, "stableDeviceId" to Identity.stableDeviceId,
            "installationId" to Identity.installationId, "platform" to "android",
            "deviceName" to "test device", "appVersion" to "1"), f.calls.single().second)
        assertEquals("uid", f.stored?.firebaseUid)
        assertEquals(Identity, f.stored?.identity)
        assertEquals(listOf("read", "save", "read"), f.storageEvents)
        assertEquals(EnpoDeviceBootstrapResult.FirebaseAssociationAvailable, f.service.inspect())
    }

    @Test fun supportIdentityUsesOnlyTheValidatedDurableAssociation() = runTest {
        val f = Fixture()
        assertNull(f.service.supportIdentity())
        assertNull(f.service.pair(Qr))

        assertEquals("test", f.service.supportIdentity()?.environment)
        assertEquals("A".repeat(43), f.service.supportIdentity()?.associationId)

        f.stored = f.stored?.copy(firebaseUid = "another")
        assertNull(f.service.supportIdentity())
    }

    @Test fun malformedResponseNeverPersists() = runTest {
        listOf(Response + ("status" to "pending"), Response + ("stableDeviceId" to Identity.installationId),
            Response + ("associationId" to "legacy-device-id"), Response + ("associationId" to "A".repeat(42) + "B"),
            Response + ("ownerExternalSubjectId" to "user@example.com"), Response - "associationId",
            Response + ("ownerExternalSubjectId" to 123)).forEach { response ->
            val f = Fixture().apply { handler = { _, _ -> response } }
            assertEquals(EnpoPairingError.ServerError, f.service.pair(Qr))
            assertNull(f.stored)
        }
    }

    @Test fun persistenceThrowFailsPairing() = runTest {
        val f = Fixture().apply { failSave = true }
        assertEquals(EnpoPairingError.PersistenceFailure, f.service.pair(Qr))
        assertEquals(EnpoDeviceBootstrapResult.Unpaired, f.service.inspect())
    }

    @Test fun missingDurableReadbackFailsPairing() = runTest {
        val f = Fixture().apply { discardSave = true }
        assertEquals(EnpoPairingError.PersistenceFailure, f.service.pair(Qr))
    }

    @Test fun unreadableVaultDoesNotOverwriteOrAuthenticate() = runTest {
        val f = Fixture().apply { failRead = true }
        assertEquals(EnpoDeviceBootstrapResult.CredentialUnreadable, f.service.inspect())
        assertEquals(EnpoPairingError.CredentialUnreadable, f.service.pair(Qr))
        assertEquals(0, f.authCalls)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun bootstrapDoesNotSignInOrCallServer() = runTest {
        val f = Fixture()
        assertEquals(EnpoDeviceBootstrapResult.Unpaired, f.service.inspect())
        assertEquals(0, f.authCalls)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun bootstrapRejectsChangedUidEnvironmentIdentityAndGeneration() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        val good = f.stored!!
        listOf(good.copy(firebaseUid = "another"), good.copy(environment = "production"),
            good.copy(identity = Identity.copy(installationId = Identity.stableDeviceId)),
            good.copy(projectId = "other"), good.copy(appId = "other"), good.copy(pushGeneration = -1)).forEach {
            f.stored = it
            assertEquals(EnpoDeviceBootstrapResult.CredentialUnreadable, f.service.inspect())
        }
        f.stored = good
        f.uid = null
        assertEquals(EnpoDeviceBootstrapResult.CredentialUnreadable, f.service.inspect())
        assertEquals(1, f.authCalls)
        assertEquals(1, f.calls.size)
    }

    @Test fun existingAssociationCannotBeOverwrittenByNewClaim() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        assertEquals(EnpoPairingError.AlreadyUsed, f.service.pair(Qr))
        assertEquals(1, f.calls.size)
    }

    @Test fun transientClaimRetriesIdenticalPayloadOnce() = runTest {
        val f = Fixture()
        f.handler = { _, _ -> if (f.calls.size == 1) throw EnpoFirebaseCallFailure("unavailable") else Response }
        assertNull(f.service.pair(Qr))
        assertEquals(2, f.calls.size)
        assertEquals(f.calls[0], f.calls[1])
        assertEquals(1, f.delays)
    }

    @Test fun repeatedTransientFailuresReturnTheMatchingRecoveryMessageAfterTwoCalls() = runTest {
        listOf(
            "unavailable" to EnpoPairingError.ServerUnavailable,
            "network-unavailable" to EnpoPairingError.NetworkUnavailable,
        ).forEach { (code, expected) ->
            val f = Fixture().apply { handler = { _, _ -> throw EnpoFirebaseCallFailure(code) } }
            assertEquals(expected, f.service.pair(Qr))
            assertEquals(2, f.calls.size)
            assertNull(f.stored)
        }
    }

    @Test fun expiryAuthAndRejectionNeverRetry() = runTest {
        listOf("deadline-exceeded", "failed-precondition", "permission-denied", "unauthenticated", "not-found").forEach { code ->
            val f = Fixture().apply { handler = { _, _ -> throw EnpoFirebaseCallFailure(code) } }
            assertTrue(f.service.pair(Qr) != null)
            assertEquals(1, f.calls.size)
            assertEquals(0, f.delays)
        }
    }

    @Test fun principalChangeBetweenRetriesStopsClaim() = runTest {
        val f = Fixture()
        f.handler = { _, _ -> f.uid = "other"; throw EnpoFirebaseCallFailure("unavailable") }
        assertEquals(EnpoPairingError.Unauthorized, f.service.pair(Qr))
        assertEquals(1, f.calls.size)
    }

    @Test fun cancellationPropagatesWithoutRetryOrPersistence() = runTest {
        val f = Fixture().apply { handler = { _, _ -> throw CancellationException() } }
        var cancelled = false
        try { f.service.pair(Qr) } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(1, f.calls.size)
        assertNull(f.stored)
    }

    @Test fun cancelledPairingWaiterReentersWithoutStartingAnotherSignInOrReplacingAssociationUid() = runTest {
        val sdk = PendingPrincipal()
        val principal = EnpoSingleFlightFirebasePrincipal(sdk, applicationScope())
        val f = Fixture(principal = principal)
        val first = async { f.service.pair(Qr) }
        runCurrent()
        val originalSignIn = sdk.attempts.single()
        first.cancelAndJoin()
        assertFailsWith<CancellationException> { first.await() }
        assertNull(f.stored)
        assertTrue(f.calls.isEmpty())

        val reentered = async { f.service.pair(Qr) }
        runCurrent()
        assertEquals(1, sdk.attempts.size)
        assertFalse(reentered.isCompleted)
        assertFalse(originalSignIn.isCancelled)
        assertNull(principal.currentUid())
        assertNull(f.stored)

        // The original SDK task completes late, after the first caller has gone away.
        originalSignIn.complete("original-uid")
        assertNull(reentered.await())
        assertEquals("original-uid", f.stored?.firebaseUid)
        assertEquals("original-uid", principal.currentUid())
        assertEquals(1, f.calls.size)
        assertEquals(listOf("read", "read", "save", "read"), f.storageEvents)
        val restored = Fixture(principal = principal).apply { stored = f.stored }
        assertEquals(EnpoDeviceBootstrapResult.FirebaseAssociationAvailable, restored.service.inspect())
        assertEquals("original-uid", principal.authenticate())
        runCurrent()
        assertEquals(1, sdk.attempts.size)
        assertEquals(f.stored, restored.stored)
        assertEquals(EnpoDeviceBootstrapResult.FirebaseAssociationAvailable, f.service.inspect())
    }

    @Test fun concurrentAuthWaitersShareSignInAndCancellingOneDoesNotCancelTheOther() = runTest {
        val sdk = PendingPrincipal()
        val principal = EnpoSingleFlightFirebasePrincipal(sdk, applicationScope())
        val first = async { principal.authenticate() }
        val second = async { principal.authenticate() }
        runCurrent()
        assertEquals(1, sdk.attempts.size)
        first.cancelAndJoin()
        assertFailsWith<CancellationException> { first.await() }
        assertFalse(second.isCompleted)
        sdk.attempts.single().complete("shared-uid")
        assertEquals("shared-uid", second.await())
        assertEquals("shared-uid", principal.currentUid())
    }

    @Test fun signInCompletedWithNoWaitersIsReusedOnLaterEntry() = runTest {
        val sdk = PendingPrincipal()
        val principal = EnpoSingleFlightFirebasePrincipal(sdk, applicationScope())
        val first = async { principal.authenticate() }
        runCurrent()
        first.cancelAndJoin()
        sdk.attempts.single().complete("late-uid")
        runCurrent()
        assertEquals("late-uid", principal.currentUid())
        assertEquals("late-uid", principal.authenticate())
        assertEquals(1, sdk.attempts.size)
    }

    @Test fun failedAuthenticationReachesAllWaitersAndAllowsOneFreshRetry() = runTest {
        val sdk = PendingPrincipal()
        val principal = EnpoSingleFlightFirebasePrincipal(sdk, applicationScope())
        val first = async { runCatching { principal.authenticate() } }
        val second = async { runCatching { principal.authenticate() } }
        runCurrent()
        val failure = EnpoFirebaseCallFailure("unauthenticated")
        sdk.attempts.single().completeExceptionally(failure)
        assertSame(failure, first.await().exceptionOrNull())
        assertSame(failure, second.await().exceptionOrNull())
        assertNull(principal.currentUid())

        val retry = async { principal.authenticate() }
        val joinedRetry = async { principal.authenticate() }
        runCurrent()
        assertEquals(2, sdk.attempts.size)
        sdk.attempts.last().complete("retry-uid")
        assertEquals("retry-uid", retry.await())
        assertEquals("retry-uid", joinedRetry.await())
    }

    @Test fun failedAuthenticationWithNoRemainingWaiterDoesNotPoisonReentry() = runTest {
        val sdk = PendingPrincipal()
        val principal = EnpoSingleFlightFirebasePrincipal(sdk, applicationScope())
        val first = async { principal.authenticate() }
        runCurrent()
        first.cancelAndJoin()
        sdk.attempts.single().completeExceptionally(EnpoFirebaseCallFailure("unauthenticated"))
        runCurrent()

        val retry = async { principal.authenticate() }
        runCurrent()
        assertEquals(2, sdk.attempts.size)
        sdk.attempts.last().complete("retry-uid")
        assertEquals("retry-uid", retry.await())
    }

    @Test fun underlyingAuthenticationCancellationPropagatesAndAllowsRetry() = runTest {
        val sdk = PendingPrincipal()
        val principal = EnpoSingleFlightFirebasePrincipal(sdk, applicationScope())
        val f = Fixture(principal = principal)
        val first = async { f.service.pair(Qr) }
        runCurrent()
        sdk.attempts.single().completeExceptionally(CancellationException("SDK cancelled"))
        assertFailsWith<CancellationException> { first.await() }
        assertNull(f.stored)
        assertTrue(f.calls.isEmpty())

        val retry = async { f.service.pair(Qr) }
        runCurrent()
        assertEquals(2, sdk.attempts.size)
        sdk.attempts.last().complete("retry-uid")
        assertNull(retry.await())
        assertEquals("retry-uid", f.stored?.firebaseUid)
    }

    @Test fun pushRequiresAssociationAndMatchingPrincipal() = runTest {
        val f = Fixture()
        assertEquals(PushRegistrationOutcome.AuthenticationRequired, f.service.register(Destination))
        assertTrue(f.calls.isEmpty())
        assertNull(f.service.pair(Qr))
        f.uid = "other"
        assertEquals(PushRegistrationOutcome.AuthenticationRequired, f.service.register(Destination))
        assertEquals(1, f.calls.size)
    }

    @Test fun stalePushGenerationIsPersistedAndRetriedWithExactCas() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        f.calls.clear()
        f.handler = { name, payload ->
            assertEquals("updateConnectPushTokenV1", name)
            assertEquals(Identity.installationId, payload["installationId"])
            assertEquals("123", payload["ownerExternalSubjectId"])
            if (f.calls.size == 1) mapOf("status" to "stale", "generation" to 7)
            else mapOf("status" to "registered", "generation" to 8)
        }
        assertEquals(PushRegistrationOutcome.Registered, f.service.register(Destination))
        assertEquals(listOf(0L, 7L), f.calls.map { it.second["expectedGeneration"] })
        assertEquals(8L, f.stored?.pushGeneration)
    }

    @Test fun stalePushStopsAfterThreeAttempts() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        f.calls.clear()
        f.handler = { _, _ -> mapOf("status" to "stale", "generation" to 9) }
        assertEquals(PushRegistrationOutcome.RetryableFailure, f.service.register(Destination))
        assertEquals(3, f.calls.size)
    }

    @Test fun pushRejectsMalformedAndRegressingGenerations() = runTest {
        listOf(-1, 1.5, "1", Double.NaN, Double.POSITIVE_INFINITY, 9_007_199_254_740_992.0, 4).forEach { generation ->
            val f = Fixture()
            assertNull(f.service.pair(Qr))
            f.handler = { _, _ -> mapOf("status" to "registered", "generation" to generation) }
            assertEquals(PushRegistrationOutcome.Rejected, f.service.register(Destination))
            assertEquals(0L, f.stored?.pushGeneration)
        }
    }

    @Test fun pushPersistenceFailureDoesNotReportRegistered() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        f.failSave = true
        f.handler = { _, _ -> mapOf("status" to "registered", "generation" to 1) }
        assertEquals(PushRegistrationOutcome.RetryableFailure, f.service.register(Destination))
    }

    @Test fun duplicateSameTokenGenerationIsAccepted() = runTest {
        val f = Fixture()
        assertNull(f.service.pair(Qr))
        f.handler = { _, _ -> mapOf("status" to "registered", "generation" to 0) }
        assertEquals(PushRegistrationOutcome.Registered, f.service.register(Destination))
    }

    @Test fun coordinatorDoesNotEmitPairedUntilDurableReadback() = runTest {
        val f = Fixture()
        val saving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.beforeSave = { saving.complete(Unit); release.await() }
        val legacy = InMemoryMobileDeviceCredentialVault()
        val old = MobileDeviceCredential("legacy", "profile-only")
        legacy.save(old)
        val coordinator = coordinator(f, legacy)
        val pairing = async { coordinator.startPairing("scan") }
        saving.await()
        assertFalse(coordinator.state.value == EnpoPairingState.Paired)
        release.complete(Unit)
        pairing.await()
        assertEquals(EnpoPairingState.Paired, coordinator.state.value)
        assertEquals(old, legacy.restore())
    }

    @Test fun coordinatorPersistenceFailureIsFatalAndLeavesLegacyUntouched() = runTest {
        val f = Fixture().apply { discardSave = true }
        val legacy = InMemoryMobileDeviceCredentialVault()
        val coordinator = coordinator(f, legacy)
        coordinator.startPairing("scan")
        assertEquals(EnpoPairingState.FatalError(EnpoPairingError.PersistenceFailure), coordinator.state.value)
        assertNull(legacy.restore())
    }

    @Test fun firebaseUnpairNeverInvokesLegacyOrClearsProfileCredential() = runTest {
        val legacy = InMemoryMobileDeviceCredentialVault()
        val old = MobileDeviceCredential("legacy", "profile-only")
        legacy.save(old)
        val unpair = EnpoDeviceUnpairCoordinator(EnpoDeviceUnpairClient { error("legacy revoke forbidden") }, legacy,
            clearLocalData = { error("cleanup forbidden") }, firebaseInstallation = true)
        assertEquals(EnpoDeviceUnpairState.ServiceUnavailable, unpair.unpair())
        assertEquals(old, legacy.restore())
        assertEquals(PushRegistrationOutcome.Rejected, Fixture().service.unregister())
    }

    private fun coordinator(f: Fixture, legacy: InMemoryMobileDeviceCredentialVault) = EnpoPairingCoordinator(
        permissions = object : PermissionController {
            override suspend fun state(permission: PermissionKind) = PermissionState.Granted
            override suspend fun requestAfterExplanation(permission: PermissionKind) = PermissionState.Granted
        },
        scanner = object : QrScannerCapability { override suspend fun scan(prompt: String) = QrScanResult.Recognized(Qr) },
        client = EnpoPairingClient { error("legacy claim forbidden") },
        credentialVault = legacy,
        durablePairing = f.service,
    )

    // Match EnpoApplication's SupervisorJob; keep test cleanup tied to backgroundScope.
    private fun TestScope.applicationScope() = CoroutineScope(
        backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]),
    )

    /** Controllable SDK task: it remains pending independently of any caller waiting on it. */
    private class PendingPrincipal : EnpoFirebasePrincipal {
        private var uid: String? = null
        val attempts = mutableListOf<CompletableDeferred<String>>()
        override fun currentUid() = uid
        override suspend fun authenticate(): String {
            uid?.let { return it }
            return CompletableDeferred<String>().also { attempts += it }.await().also { uid = it }
        }
    }

    private class Fixture(config: EnpoFirebaseConfiguration = Config, principal: EnpoFirebasePrincipal? = null) {
        var uid: String? = null
        var authCalls = 0
        var stored: EnpoFirebaseAssociation? = null
        var failRead = false
        var failSave = false
        var discardSave = false
        var delays = 0
        var beforeSave: suspend () -> Unit = {}
        val storageEvents = mutableListOf<String>()
        val calls = mutableListOf<Pair<String, Map<String, Any>>>()
        var handler: suspend (String, Map<String, Any>) -> Map<String, Any?> = { _, _ -> Response }
        val service = EnpoFirebasePairing(config, { Identity }, principal ?: object : EnpoFirebasePrincipal {
            override fun currentUid() = uid
            override suspend fun authenticate(): String { authCalls++; uid = "uid"; return "uid" }
        }, EnpoFirebaseCallable { name, payload -> calls += name to payload; handler(name, payload) },
            object : EnpoFirebaseAssociationVault {
                override suspend fun read(): EnpoFirebaseAssociation? {
                    storageEvents += "read"
                    if (failRead) error("unreadable")
                    return stored
                }
                override suspend fun save(association: EnpoFirebaseAssociation) {
                    storageEvents += "save"
                    beforeSave()
                    if (failSave) error("storage full")
                    if (!discardSave) stored = association
                }
            }, EnpoPairingDeviceInfo("android", "test device", "1"), { delays++ })
    }

    private companion object {
        val HostedIdentity = EnpoFirebaseRuntimeIdentity(
            EnpoFirebaseConfiguration.TestProject,
            EnpoFirebaseConfiguration.TestApp,
        )
        val Config = EnpoFirebaseConfiguration(
            "test",
            EnpoFirebaseConfiguration.TestProject,
            EnpoFirebaseConfiguration.TestApp,
            EnpoFirebaseConfiguration.TestPackage,
            activeIdentity = HostedIdentity,
        )
        val Identity = EnpoFirebaseIdentity("01234567-abcd-1234-abcd-0123456789ab", "12345678-abcd-1234-abcd-0123456789ab")
        val Qr = "enc2p1:test:01234567-abcd-1234-abcd-0123456789ab." + "A".repeat(43)
        val Response: Map<String, Any?> = mapOf("status" to "completed", "associationId" to "A".repeat(43),
            "stableDeviceId" to Identity.stableDeviceId, "ownerExternalSubjectId" to "123")
        val Destination = PushDestination("fcm", OpaquePushDestinationId("test-token"))
    }
}
