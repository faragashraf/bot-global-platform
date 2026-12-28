package com.botglobal.mobile.platform.notifications.firebase

import com.botglobal.mobile.platform.notifications.PushDestination
import com.botglobal.mobile.platform.notifications.PushRegistration
import com.botglobal.mobile.platform.notifications.PushRegistrationController
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

class FirebaseRegistrationCoordinatorTests {
    @Test
    fun acquisitionAndRefreshArePersistedAndHandedOff() = runTest {
        val registration = RecordingRegistration()
        val store = MemoryStore()
        val client = RecordingClient()
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )
        coordinator.activate()

        coordinator.onRegistered("first-fid")
        coordinator.onRegistered("second-fid")

        assertEquals(listOf("first-fid", "second-fid"), registration.identifiers)
        assertEquals("second-fid", store.value)
        assertEquals(1, client.registerCalls)
    }

    @Test
    fun storedIdentifierIsRetriedAfterProcessRecreation() = runTest {
        val registration = RecordingRegistration()
        val store = MemoryStore("persisted-fid")
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            RecordingClient(),
        )

        coordinator.activate()

        assertEquals(listOf("persisted-fid"), registration.identifiers)
    }

    @Test
    fun repeatedFirebaseInstallationIdDoesNotReregisterAfterActivation() = runTest {
        val registration = RecordingRegistration()
        val store = MemoryStore("persisted-fid")
        val client = RecordingClient()
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )

        coordinator.activate()
        coordinator.onRegistered("persisted-fid")

        assertEquals(listOf("persisted-fid"), registration.identifiers)
        assertEquals("persisted-fid", store.value)
        assertEquals(1, client.registerCalls)
    }

    @Test
    fun eachRecoveryTriesTheCurrentPersistedIdentifierOnceWithoutAskingFirebaseAgain() = runTest {
        val registration = RecordingRegistration().apply {
            registerAction = { PushRegistrationOutcome.RetryableFailure }
        }
        val store = MemoryStore("current-fid")
        val client = RecordingClient()
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )
        coordinator.activate()
        assertEquals(listOf("current-fid"), registration.identifiers)

        coordinator.recoverRegistration()
        assertEquals(listOf("current-fid", "current-fid"), registration.identifiers)
        assertEquals("current-fid", store.value)
        assertEquals(1, client.registerCalls)

        registration.registerAction = { PushRegistrationOutcome.Registered }
        coordinator.recoverRegistration()
        assertEquals(listOf("current-fid", "current-fid", "current-fid"), registration.identifiers)

        coordinator.recoverRegistration()
        assertEquals(3, registration.identifiers.size)
        assertEquals(1, client.registerCalls)
    }

    @Test
    fun recoveryAfterAnSdkFailureWithoutAnIdentifierAsksFirebaseForOne() = runTest {
        val registration = RecordingRegistration()
        val store = MemoryStore()
        val client = RecordingClient().apply {
            registerAction = { throw IOException("SDK unavailable") }
        }
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )
        assertFailsWith<IOException> { coordinator.activate() }
        client.registerAction = {}

        coordinator.recoverRegistration()
        assertEquals(2, client.registerCalls)
        assertEquals(emptyList(), registration.identifiers)

        coordinator.onRegistered("acquired-fid")
        assertEquals(listOf("acquired-fid"), registration.identifiers)
        assertEquals("acquired-fid", store.value)
    }

    @Test
    fun newIdentifierIsHandedOffAfterAnInFlightRecoveryFails() = runTest {
        val registration = RecordingRegistration().apply {
            registerAction = { PushRegistrationOutcome.RetryableFailure }
        }
        val store = MemoryStore("old-fid")
        val client = RecordingClient()
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )
        coordinator.activate()
        val recoveryResult = CompletableDeferred<PushRegistrationOutcome>()
        registration.registerAction = { destination ->
            if (destination.identifier.value == "old-fid") recoveryResult.await()
            else PushRegistrationOutcome.Registered
        }

        val recovery = launch(start = CoroutineStart.UNDISPATCHED) { coordinator.recoverRegistration() }
        val callback = launch(start = CoroutineStart.UNDISPATCHED) { coordinator.onRegistered("new-fid") }
        assertEquals(listOf("old-fid", "old-fid"), registration.identifiers)
        recoveryResult.complete(PushRegistrationOutcome.RetryableFailure)
        recovery.join()
        callback.join()

        assertEquals(listOf("old-fid", "old-fid", "new-fid"), registration.identifiers)
        assertEquals("new-fid", store.value)
        assertEquals(1, client.registerCalls)
    }

    @Test
    fun deactivationUnregistersBackendAndFirebaseAndClearsLocalIdentifier() = runTest {
        val registration = RecordingRegistration()
        val store = MemoryStore("persisted-fid")
        val client = RecordingClient()
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )
        coordinator.activate()

        coordinator.deactivate()

        assertEquals(1, registration.unregisterCalls)
        assertEquals(1, client.unregisterCalls)
        assertNull(store.value)
    }

    @Test
    fun failedBackendDeactivationPreservesFirebaseStateForRetry() = runTest {
        val registration = RecordingRegistration(PushRegistrationOutcome.RetryableFailure)
        val store = MemoryStore("persisted-fid")
        val client = RecordingClient()
        val coordinator = FirebaseRegistrationCoordinator(
            PushRegistrationController(registration),
            store,
            client,
        )
        coordinator.activate()

        val outcome = coordinator.deactivate()

        assertEquals(PushRegistrationOutcome.RetryableFailure, outcome)
        assertEquals(0, client.unregisterCalls)
        assertEquals("persisted-fid", store.value)
    }

    private class MemoryStore(var value: String? = null) : FirebaseDestinationStore {
        override fun read() = value
        override fun write(identifier: String) { value = identifier }
        override fun clear() { value = null }
    }

    private class RecordingClient : FirebaseRegistrationClient {
        var registerCalls = 0
        var unregisterCalls = 0
        var registerAction: () -> Unit = {}
        override suspend fun register() {
            registerCalls++
            registerAction()
        }
        override suspend fun unregister() { unregisterCalls++ }
    }

    private class RecordingRegistration(
        private val unregisterOutcome: PushRegistrationOutcome = PushRegistrationOutcome.Unregistered,
    ) : PushRegistration {
        val identifiers = mutableListOf<String>()
        var unregisterCalls = 0
        var registerAction: suspend (PushDestination) -> PushRegistrationOutcome = { PushRegistrationOutcome.Registered }

        override suspend fun register(destination: PushDestination): PushRegistrationOutcome {
            identifiers += destination.identifier.value
            return registerAction(destination)
        }

        override suspend fun unregister(): PushRegistrationOutcome {
            unregisterCalls++
            return unregisterOutcome
        }
    }
}
