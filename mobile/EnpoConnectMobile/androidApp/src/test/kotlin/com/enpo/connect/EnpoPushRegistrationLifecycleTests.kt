package com.enpo.connect

import com.botglobal.mobile.platform.notifications.OpaquePushDestinationId
import com.botglobal.mobile.platform.notifications.PushDestination
import com.botglobal.mobile.platform.notifications.PushRegistration
import com.botglobal.mobile.platform.notifications.PushRegistrationController
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome.AuthenticationRequired
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome.Registered
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome.Rejected
import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome.RetryableFailure
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnpoPushRegistrationLifecycleTests {
    @Test
    fun connectionRecoveryRetriesPendingRegistrationAndClearsTheWarning() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.lifecycle.activateIfPaired()
        runCurrent()
        assertEquals(RetryableFailure, fixture.lifecycle.outcome.value)

        fixture.result = Registered
        fixture.lifecycle.onValidatedInternetChanged(false)
        runCurrent()
        assertEquals(1, fixture.registrationAttempts)

        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(2, fixture.registrationAttempts)
        assertEquals(1, fixture.recoveryAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun recoveryDuringAnInFlightProviderCallbackIsRetainedUntilTheAttemptFails() = runTest {
        val fixture = Fixture(backgroundScope)
        val settle = CompletableDeferred<Unit>()
        fixture.controller.activate()
        val callback = launch {
            fixture.beforeRegistrationReturns = { settle.await() }
            fixture.controller.destinationAvailable(fixture.destination)
        }
        runCurrent()
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(1, fixture.registrationAttempts)
        assertEquals(0, fixture.activationAttempts)

        fixture.beforeRegistrationReturns = { fixture.result = Registered }
        settle.complete(Unit)
        callback.join()
        runCurrent()
        assertEquals(2, fixture.registrationAttempts)
        assertEquals(1, fixture.activationAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun repeatedValidatedCallbacksDoNotRetryUntilAnotherNetworkRecovery() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(0, fixture.activationAttempts)
        fixture.lifecycle.activateIfPaired()

        fixture.lifecycle.onValidatedInternetChanged(false)
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        repeat(3) {
            fixture.lifecycle.onValidatedInternetChanged(true)
            runCurrent()
        }
        assertEquals(2, fixture.registrationAttempts)
        assertEquals(RetryableFailure, fixture.lifecycle.outcome.value)

        fixture.result = Registered
        fixture.lifecycle.onValidatedInternetChanged(false)
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(3, fixture.registrationAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun newerNetworkRecoveryIsRetainedWhileTheCurrentRecoveryAttemptIsInFlight() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.lifecycle.activateIfPaired()
        val settle = CompletableDeferred<Unit>()
        fixture.beforeRegistrationReturns = { settle.await() }
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(2, fixture.registrationAttempts)
        assertEquals(1, fixture.recoveryAttempts)

        fixture.lifecycle.onValidatedInternetChanged(false)
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(2, fixture.registrationAttempts)

        fixture.beforeRegistrationReturns = { fixture.result = Registered }
        settle.complete(Unit)
        runCurrent()
        assertEquals(3, fixture.registrationAttempts)
        assertEquals(2, fixture.recoveryAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun manualAndNetworkActivationStaySerializedDuringNetworkRecovery() = runTest {
        val fixture = Fixture(backgroundScope)
        val settle = CompletableDeferred<Unit>()
        fixture.beforeRegistrationReturns = { settle.await() }
        val initial = launch { fixture.lifecycle.activateIfPaired() }
        runCurrent()

        fixture.lifecycle.onValidatedInternetChanged(true)
        val manual = launch { fixture.lifecycle.activateIfPaired() }
        runCurrent()
        assertEquals(1, fixture.activationAttempts)
        assertEquals(1, fixture.registrationAttempts)

        fixture.beforeRegistrationReturns = { fixture.result = Registered }
        settle.complete(Unit)
        initial.join()
        manual.join()
        runCurrent()
        assertEquals(2, fixture.activationAttempts)
        assertEquals(2, fixture.registrationAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun networkMustStillBeValidatedWhenThePairingCheckFinishes() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.lifecycle.activateIfPaired()
        val inspected = CompletableDeferred<Unit>()
        fixture.beforePairingCheck = { inspected.await() }
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()

        fixture.lifecycle.onValidatedInternetChanged(false)
        inspected.complete(Unit)
        runCurrent()
        assertEquals(1, fixture.activationAttempts)
        assertEquals(RetryableFailure, fixture.lifecycle.outcome.value)

        fixture.result = Registered
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(2, fixture.activationAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun sdkFailureCanRecoverWithoutAnExistingDestination() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.beforeActivation = { throw IOException("No connectivity") }
        fixture.lifecycle.activateIfPaired()
        runCurrent()
        assertEquals(0, fixture.registrationAttempts)
        assertEquals(RetryableFailure, fixture.lifecycle.outcome.value)

        fixture.beforeActivation = {}
        fixture.result = Registered
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(1, fixture.registrationAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    @Test
    fun lateSuccessfulProviderCallbackClearsAnEarlierSdkFailure() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.controller.activate()
        fixture.beforeActivation = { throw IOException("No connectivity") }
        fixture.lifecycle.activateIfPaired()
        runCurrent()
        assertEquals(RetryableFailure, fixture.lifecycle.outcome.value)

        fixture.result = Registered
        fixture.controller.destinationAvailable(fixture.destination)
        runCurrent()
        assertEquals(Registered, fixture.lifecycle.outcome.value)
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(1, fixture.activationAttempts)
    }

    @Test
    fun terminalRegistrationOutcomesDoNotRetryWhenConnectivityReturns() = runTest {
        for (terminal in listOf(Rejected, AuthenticationRequired)) {
            val fixture = Fixture(backgroundScope)
            val settle = CompletableDeferred<Unit>()
            fixture.result = terminal
            fixture.beforeRegistrationReturns = { settle.await() }
            val initial = launch { fixture.lifecycle.activateIfPaired() }
            runCurrent()
            fixture.lifecycle.onValidatedInternetChanged(true)
            settle.complete(Unit)
            initial.join()
            runCurrent()
            fixture.lifecycle.onValidatedInternetChanged(false)
            fixture.lifecycle.onValidatedInternetChanged(true)
            runCurrent()
            assertEquals(1, fixture.activationAttempts)
            assertEquals(1, fixture.registrationAttempts)
            assertEquals(terminal, fixture.lifecycle.outcome.value)
        }
    }

    @Test
    fun recoveryUsesThePairingGuardAndManualPairingResumeStillWorks() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.paired = false
        fixture.lifecycle.activateIfPaired()
        runCurrent()
        assertNull(fixture.lifecycle.outcome.value)
        assertEquals(0, fixture.activationAttempts)

        fixture.paired = true
        fixture.lifecycle.activateIfPaired()
        runCurrent()
        fixture.blocked = true
        fixture.lifecycle.onValidatedInternetChanged(true)
        runCurrent()
        assertEquals(1, fixture.activationAttempts)

        fixture.result = Registered
        fixture.lifecycle.activateIfPaired(resumeAfterPairing = true)
        runCurrent()
        assertEquals(2, fixture.activationAttempts)
        assertEquals(Registered, fixture.lifecycle.outcome.value)
    }

    private class Fixture(scope: CoroutineScope) {
        val destination = PushDestination("fcm", OpaquePushDestinationId("test-destination"))
        var paired = true
        var blocked = false
        var result = RetryableFailure
        var beforePairingCheck: suspend () -> Unit = {}
        var beforeActivation: suspend () -> Unit = {}
        var beforeRegistrationReturns: suspend () -> Unit = {}
        var activationAttempts = 0
            private set
        var recoveryAttempts = 0
            private set
        var registrationAttempts = 0
            private set
        val controller = PushRegistrationController(object : PushRegistration {
            override suspend fun register(destination: PushDestination): PushRegistrationOutcome =
                lifecycle.register {
                    registrationAttempts++
                    beforeRegistrationReturns()
                    result
                }

            override suspend fun unregister() = Rejected
        })
        val lifecycle: EnpoPushRegistrationLifecycle = EnpoPushRegistrationLifecycle(
            scope = scope,
            canActivate = {
                beforePairingCheck()
                paired && (it || !blocked)
            },
            activate = {
                activationAttempts++
                if (it) blocked = false
                controller.activate()
                requestDestination()
            },
            recover = {
                activationAttempts++
                recoveryAttempts++
                if (controller.retryRegistration()) requestDestination()
            },
        )

        private suspend fun requestDestination() {
            beforeActivation()
            if (registrationAttempts == 0) controller.destinationAvailable(destination)
        }
    }
}
