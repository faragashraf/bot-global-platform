package com.enpo.connect

import com.botglobal.mobile.platform.notifications.PushRegistrationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class EnpoPushRegistrationLifecycle(
    scope: CoroutineScope,
    private val canActivate: suspend (resumeAfterPairing: Boolean) -> Boolean,
    private val activate: suspend (resumeAfterPairing: Boolean) -> Unit,
    private val recover: suspend () -> Unit,
) {
    private val activation = Mutex()
    private val state = MutableStateFlow(RegistrationState())

    val outcome = state.map { it.outcome }.stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch {
            state.map { it.pendingRecovery }.distinctUntilChanged().collect { recovery ->
                if (recovery != null) activateIfPaired(resumeAfterPairing = false, recovery = recovery)
            }
        }
    }

    fun onValidatedInternetChanged(validated: Boolean) {
        state.update {
            if (it.validatedInternet == validated) it
            else it.copy(
                validatedInternet = validated,
                recoveryGeneration = if (validated) it.recoveryGeneration + 1 else it.recoveryGeneration,
            )
        }
    }

    suspend fun activateIfPaired(resumeAfterPairing: Boolean = false) =
        activateIfPaired(resumeAfterPairing, recovery = null)

    private suspend fun activateIfPaired(resumeAfterPairing: Boolean, recovery: Long?) = activation.withLock {
        if (recovery != null && state.value.pendingRecovery != recovery) return@withLock
        if (!canActivate(resumeAfterPairing)) return@withLock
        if (recovery != null) {
            val previous = state.getAndUpdate {
                if (it.pendingRecovery == recovery) it.copy(lastRecoveryAttempt = recovery) else it
            }
            if (previous.pendingRecovery != recovery) return@withLock
        }
        activateAndRecord {
            if (recovery == null) activate(resumeAfterPairing) else recover()
        }
    }

    // The shared registration controller serializes this delegate, including SDK callbacks.
    suspend fun register(registerDestination: suspend () -> PushRegistrationOutcome): PushRegistrationOutcome {
        val startedOn = state.getAndUpdate { it.copy(registering = true) }.recoveryGeneration
        try {
            return registerDestination().also { result ->
                state.update { it.copy(registration = RegistrationAttempt(result, startedOn)) }
            }
        } finally {
            state.update { it.copy(registering = false) }
        }
    }

    private suspend fun activateAndRecord(action: suspend () -> Unit) {
        val startedOn = state.value.recoveryGeneration
        try {
            action()
            state.update { it.copy(activationFailedOn = null) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state.update { it.copy(activationFailedOn = startedOn) }
        }
    }

    private data class RegistrationAttempt(val outcome: PushRegistrationOutcome, val startedOn: Long)

    private data class RegistrationState(
        val validatedInternet: Boolean = false,
        val recoveryGeneration: Long = 0,
        val lastRecoveryAttempt: Long = 0,
        val registering: Boolean = false,
        val registration: RegistrationAttempt? = null,
        val activationFailedOn: Long? = null,
    ) {
        val outcome: PushRegistrationOutcome?
            get() = registration?.outcome ?: activationFailedOn?.let { PushRegistrationOutcome.RetryableFailure }

        val pendingRecovery: Long?
            get() {
                if (!validatedInternet || registering || recoveryGeneration == lastRecoveryAttempt) return null
                // Compare against the attempt's start so recovery can arrive before its failure.
                val failedOn = if (registration == null) {
                    activationFailedOn
                } else {
                    registration.startedOn.takeIf { registration.outcome == PushRegistrationOutcome.RetryableFailure }
                }
                return recoveryGeneration.takeIf { failedOn != null && failedOn < it }
            }
    }
}
