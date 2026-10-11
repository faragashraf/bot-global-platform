package com.botglobal.mobile.platform.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ChatVoiceRoutingPolicyTests {
    @Test fun stable_near_far_noise_waits_750ms_and_duplicate_far_keeps_the_original_deadline() {
        val f = Fixture()
        f.position = 7_351
        f.sample(true)
        assertEquals(Reload(ChatVoiceOutputMode.Private, 7_351, true), f.reloads.single())
        f.start(f.prepare())

        f.position = 9_240
        f.sample(false)
        f.scheduler.advanceBy(400)
        f.sample(false)
        assertEquals(1, f.scheduler.activeCount)
        f.scheduler.advanceBy(349)
        assertEquals(1, f.reloads.size)
        f.scheduler.advanceBy(1)
        assertEquals(Reload(ChatVoiceOutputMode.Media, 9_240, true), f.reloads.last())
    }

    @Test fun near_cancels_pending_far_and_a_later_far_gets_a_fresh_deadline() {
        val f = Fixture()
        f.sample(true)
        f.start(f.prepare())
        f.sample(false)
        f.scheduler.advanceBy(400)
        f.sample(true)
        assertEquals(0, f.scheduler.activeCount)
        f.scheduler.advanceBy(500)
        assertEquals(1, f.reloads.size)

        f.sample(false)
        f.scheduler.advanceBy(749)
        assertEquals(1, f.reloads.size)
        f.scheduler.advanceBy(1)
        assertEquals(ChatVoiceOutputMode.Media, f.reloads.last().mode)
    }

    @Test fun early_timer_callback_uses_a_fresh_monotonic_clock_read() {
        val f = Fixture()
        f.sample(true)
        f.start(f.prepare())
        f.sample(false)
        f.scheduler.fireNextEarly()
        assertEquals(1, f.scheduler.activeCount)
        f.scheduler.advanceBy(749)
        assertEquals(1, f.reloads.size)
        f.scheduler.advanceBy(1)
        assertEquals(2, f.reloads.size)
    }

    @Test fun logical_sample_and_expired_far_survive_private_player_preparation() {
        val f = Fixture()
        val registration = f.registration
        f.sample(true)
        val private = f.prepare()
        assertEquals(registration, f.registration)

        f.position = 4_812
        f.sample(false)
        f.scheduler.advanceBy(750)
        assertEquals(1, f.reloads.size) // Expiry is remembered while the replacement is preparing.
        f.start(private)
        assertEquals(Reload(ChatVoiceOutputMode.Media, 4_812, true), f.reloads.last())
    }

    @Test fun latest_near_sample_during_replacement_is_reconciled_without_an_extra_reload() {
        val f = Fixture()
        f.sample(true)
        val private = f.prepare()
        repeat(5) { f.sample(true) }
        f.start(private)
        assertEquals(1, f.reloads.size)
        assertEquals(ChatVoiceOutputMode.Private, f.policy.mode)
    }

    @Test fun stale_player_callbacks_cannot_confirm_refuse_or_restart_a_replaced_player() {
        val f = Fixture()
        val media = f.token
        f.sample(true)
        val private = f.prepare()
        f.start(private)
        f.policy.observed(media, true)
        f.policy.refused(media)
        f.policy.started(media)
        assertFalse(f.policy.privateRouteConfirmed)
        assertEquals(1, f.reloads.size)

        f.policy.observed(private, true)
        assertTrue(f.policy.privateRouteConfirmed)
        f.sample(true)
        assertEquals(1, f.reloads.size)
    }

    @Test fun private_confirmation_refusal_is_independent_from_far_stability_and_latches_once() {
        val f = Fixture()
        f.sample(true)
        val private = f.prepare()
        f.start(private)
        f.policy.observed(private, true)
        f.sample(false)
        assertEquals(1, f.scheduler.activeCount)

        f.policy.refused(private) // Models the separately bounded one-second route confirmation timeout.
        assertEquals(ChatVoiceOutputMode.Media, f.reloads.last().mode)
        f.start(f.prepare())
        f.scheduler.advanceBy(750)
        repeat(10) { f.sample(true) }
        assertEquals(2, f.reloads.size)

        f.newPlayback()
        f.sample(true)
        assertEquals(3, f.reloads.size)
        assertEquals(ChatVoiceOutputMode.Private, f.reloads.last().mode)
    }

    @Test fun pause_cancels_the_old_epoch_and_resume_requires_a_fresh_registration_sample() {
        val f = Fixture()
        f.sample(true)
        val private = f.prepare()
        f.start(private)
        f.sample(false)
        val oldRegistration = f.registration
        f.position = 2_408
        f.pause()
        assertEquals(Reload(ChatVoiceOutputMode.Media, 2_408, false), f.reloads.last())
        assertEquals(0, f.scheduler.activeCount)
        f.scheduler.fireAllQueued()
        assertEquals(2, f.reloads.size)

        val media = f.prepare()
        f.sample(oldRegistration, true)
        f.start(media)
        assertNotEquals(oldRegistration, f.registration)
        f.policy.environment(media, true, false, false)
        assertEquals(2, f.reloads.size)
        f.sample(true)
        assertEquals(ChatVoiceOutputMode.Private, f.reloads.last().mode)
    }

    @Test fun stop_focus_loss_call_and_new_playback_reject_all_queued_epochs() {
        val f = Fixture()
        f.sample(true)
        val private = f.prepare()
        f.start(private)
        f.sample(false)
        val oldRegistration = f.registration
        f.policy.stop() // Android focus loss releases the player and calls this terminal cleanup.
        f.scheduler.fireAllQueued()
        f.sample(oldRegistration, true)
        f.policy.observed(private, true)
        assertEquals(1, f.reloads.size)
        assertFalse(f.policy.accepts(private))

        f.newPlayback()
        assertFalse(f.policy.accepts(private))
        f.policy.environment(f.registration, true, false, true)
        assertEquals(1, f.stops)
        assertFalse(f.policy.accepts(f.token))
    }

    @Test fun default_off_and_old_api_policy_keep_the_existing_immediate_behavior() {
        val disabled = Fixture(stableRoutingEnabled = false)
        disabled.sample(true, supported = false)
        disabled.sample(false, supported = false)
        assertTrue(disabled.reloads.isEmpty())

        val oldApi = Fixture(stableRoutingEnabled = false)
        oldApi.sample(true)
        val private = oldApi.prepare()
        oldApi.start(private)
        assertEquals(0, oldApi.scheduler.activeCount)
        oldApi.sample(false)
        assertEquals(ChatVoiceOutputMode.Media, oldApi.reloads.last().mode)
        assertEquals(2, oldApi.reloads.size)
    }

    @Test fun external_output_and_failed_position_preserve_existing_terminal_behavior() {
        val external = Fixture()
        external.sample(true)
        external.start(external.prepare())
        external.sample(true, external = true)
        assertEquals(ChatVoiceOutputMode.Media, external.reloads.last().mode)

        val failedPosition = Fixture()
        failedPosition.position = null
        failedPosition.sample(true)
        assertTrue(failedPosition.reloads.isEmpty())
        assertEquals(1, failedPosition.stops)
    }

    private data class Reload(val mode: ChatVoiceOutputMode, val position: Int, val autoplay: Boolean)

    private class Fixture(private val stableRoutingEnabled: Boolean = true) : ChatVoiceRoutingPort {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        var position: Int? = 1_234
        var stops = 0
        val reloads = mutableListOf<Reload>()
        val policy = ChatVoiceRoutingPolicy(this, stableRoutingEnabled, clock, scheduler)
        lateinit var token: ChatVoiceRouteToken
        lateinit var registration: ChatVoiceRegistrationToken

        init { newPlayback() }

        override fun position(origin: Any): Int? = if (origin === token.origin) position else null

        override fun reload(mode: ChatVoiceOutputMode, position: Int, autoplay: Boolean) {
            reloads += Reload(mode, position, autoplay)
        }

        override fun stop() { stops++ }

        fun newPlayback() {
            policy.beginPlayback()
            token = policy.bind(Any(), ChatVoiceOutputMode.Media)
            start(token)
        }

        fun prepare(): ChatVoiceRouteToken {
            if (!stableRoutingEnabled) policy.endRegistration(registration)
            return policy.bind(Any(), reloads.last().mode).also { token = it }
        }

        fun start(value: ChatVoiceRouteToken) {
            policy.started(value)
            if (policy.accepts(value) && (!this::registration.isInitialized || !policy.accepts(registration))) {
                registration = policy.beginRegistration(value) ?: return
            }
        }

        fun pause() {
            policy.pause(token)
        }

        fun sample(near: Boolean, supported: Boolean = true, external: Boolean = false) =
            sample(registration, near, supported, external)

        fun sample(
            value: ChatVoiceRegistrationToken,
            near: Boolean,
            supported: Boolean = true,
            external: Boolean = false,
        ) = policy.sample(value, near, supported, external, false)
    }

    private class FakeClock : ChatVoiceMonotonicClock {
        var now = 0L
        override fun nowMilliseconds() = now
    }

    private class FakeScheduler(private val clock: FakeClock) : ChatVoiceRoutingScheduler {
        private data class Pending(val deadline: Long, val callback: () -> Unit, var cancelled: Boolean = false)
        private val pending = mutableListOf<Pending>()
        val activeCount: Int get() = pending.count { !it.cancelled }

        override fun schedule(delayMilliseconds: Long, callback: () -> Unit): ChatVoiceScheduledTask {
            val task = Pending(clock.now + delayMilliseconds, callback)
            pending += task
            return ChatVoiceScheduledTask { task.cancelled = true }
        }

        fun advanceBy(milliseconds: Long) {
            clock.now += milliseconds
            while (true) {
                val next = pending.filter { !it.cancelled && it.deadline <= clock.now }.minByOrNull { it.deadline }
                    ?: return
                pending.remove(next)
                next.callback()
            }
        }

        fun fireNextEarly() {
            val next = pending.filterNot { it.cancelled }.minByOrNull { it.deadline } ?: return
            pending.remove(next)
            next.callback()
        }

        fun fireAllQueued() {
            val queued = pending.toList()
            pending.clear()
            queued.forEach { it.callback() }
        }
    }
}
