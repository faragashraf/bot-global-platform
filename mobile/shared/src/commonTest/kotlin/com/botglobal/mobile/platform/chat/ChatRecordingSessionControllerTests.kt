package com.botglobal.mobile.platform.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRecordingSessionControllerTests {
    @Test fun suspended_old_stop_cannot_stop_delete_or_abandon_replacement() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        val oldStop = async { f.controller.stop() }
        runCurrent() // R1 owns finalization, suspended inside the minimum 700 ms wait.
        f.controller.cancel()
        assertTrue(f.start("second"))
        advanceTimeBy(701); runCurrent()
        assertNull(oldStop.await())
        f.assertOldClosedAndReplacementLive()
        assertEquals(0, f.measures)
        assertTrue(f.controller.progress.value.elapsedMilliseconds > 0)
        f.controller.cancel()
        assertEquals(1, f.natives[1].releases)
        assertEquals(1, f.focuses[1].abandons)
        assertEquals(1, f.targets[1].deletes)
    }

    @Test fun old_successful_post_io_completion_cannot_deliver_a_draft_for_new_account() = runTest {
        staleIoCompletion(fail = false)
    }

    @Test fun old_failed_post_io_completion_cannot_clear_replacement_resources() = runTest {
        staleIoCompletion(fail = true)
    }

    private suspend fun TestScope.staleIoCompletion(fail: Boolean) {
        val f = Fixture(this)
        val io = CompletableDeferred<Unit>()
        f.measureHook = { withContext(NonCancellable) { io.await() }; if (fail) error("disk read failed") }
        assertTrue(f.start())
        advanceTimeBy(701)
        val oldStop = async { f.controller.stop() }
        runCurrent()
        assertEquals(1, f.measures)
        assertFalse(f.natives[0].active) // Mic released before IO, even while current is finalizing.
        f.controller.cancel()
        assertEquals(0, f.targets[0].deletes) // IO still owns the old path until it exits.
        f.owner = ChatAccountScope("nqrb", "other-account")
        assertTrue(f.start("other-conversation"))
        advanceTimeBy(241); runCurrent()
        val replacementProgress = f.controller.progress.value
        io.complete(Unit); runCurrent()
        assertNull(oldStop.await())
        f.assertOldClosedAndReplacementLive()
        assertEquals(replacementProgress, f.controller.progress.value)
        assertTrue(f.notifications.isEmpty())
        f.measureHook = {}
        advanceTimeBy(701)
        val newDraft = f.controller.stop()
        assertEquals(f.owner, newDraft?.owner)
        assertEquals("other-conversation", newDraft?.conversationId)
        assertEquals(0, f.targets[1].deletes) // The winning draft transfers to the caller.
    }

    @Test fun old_native_error_info_and_focus_callbacks_are_inert_after_replacement() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        f.controller.cancel()
        assertTrue(f.start("replacement"))
        f.natives[0].error(); f.natives[0].limit(); f.focuses[0].loss()
        runCurrent()
        f.assertOldClosedAndReplacementLive()
        assertTrue(f.notifications.isEmpty())
        f.controller.cancel()
    }

    @Test fun obsolete_fallback_profile_callbacks_do_not_affect_successful_profile() = runTest {
        val f = Fixture(this)
        f.prepareHook = { if (it.profile == 0) error("unsupported profile") }
        assertTrue(f.start())
        assertEquals(1, f.natives[0].releases)
        f.natives[0].error(); f.natives[0].limit(); runCurrent()
        assertTrue(f.natives[1].active)
        assertEquals(0, f.natives[1].releases)
        assertTrue(f.notifications.isEmpty())
        f.natives[1].error(); f.natives[1].error(); f.natives[1].limit(); runCurrent()
        assertEquals(listOf<ChatVoiceDraft?>(null), f.notifications)
        assertEquals(1, f.natives[1].releases)
        assertEquals(1, f.focuses.single().abandons)
    }

    @Test fun current_native_error_ends_progress_deletes_partial_and_notifies_once() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        advanceTimeBy(241); runCurrent()
        assertTrue(f.controller.progress.value.elapsedMilliseconds > 0)
        f.natives.single().error(); f.natives.single().error(); f.natives.single().limit()
        f.focuses.single().loss(); runCurrent()
        assertNull(f.controller.stop())
        assertEquals(listOf<ChatVoiceDraft?>(null), f.notifications)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.natives.single().stops)
        assertEquals(1, f.focuses.single().abandons)
        assertEquals(1, f.targets.single().deletes)
        advanceTimeBy(1000); runCurrent()
        assertEquals(ChatRecordingProgress(), f.controller.progress.value)
        assertTrue(f.start("next"))
        f.controller.cancel()
    }

    @Test fun amplitude_failure_terminates_instead_of_publishing_zero_forever() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        f.natives.single().amplitudeFails = true
        advanceTimeBy(121); runCurrent()
        assertEquals(listOf<ChatVoiceDraft?>(null), f.notifications)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.focuses.single().abandons)
        assertEquals(ChatRecordingProgress(), f.controller.progress.value)
    }

    @Test fun mkdir_failure_after_focus_rolls_back_and_next_start_works() = runTest { directoryFailure("mkdir") }
    @Test fun fsync_failure_after_focus_rolls_back_and_next_start_works() = runTest { directoryFailure("fsync") }

    private suspend fun TestScope.directoryFailure(stage: String) {
        val f = Fixture(this)
        f.targetFailure = stage
        assertFalse(f.start())
        assertEquals(1, f.focuses.single().abandons)
        assertTrue(f.natives.isEmpty())
        f.targetFailure = null
        assertTrue(f.start())
        f.controller.cancel()
        assertEquals(listOf(1, 1), f.focuses.map { it.abandons })
    }

    @Test fun canceled_preparation_rethrows_and_late_old_prepare_cannot_publish_progress() = runTest {
        val f = Fixture(this)
        val preparation = CompletableDeferred<Unit>()
        f.prepareHook = { withContext(NonCancellable) { preparation.await() } }
        var rethrown = false
        val start = async {
            try { f.start() }
            catch (cancel: CancellationException) { rethrown = true; throw cancel }
        }
        runCurrent()
        start.cancel()
        f.controller.cancel()
        f.prepareHook = {}
        f.owner = ChatAccountScope("nqrb", "new-account")
        assertTrue(f.start("new-account-chat"))
        preparation.complete(Unit); runCurrent()
        assertTrue(start.isCancelled)
        assertTrue(rethrown)
        f.assertOldClosedAndReplacementLive()
        assertTrue(f.notifications.isEmpty())
        f.controller.cancel()
    }

    @Test fun canceled_stop_cleans_before_rethrow_and_next_session_remains_reachable() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        var rethrown = false
        val stop = async {
            try { f.controller.stop() }
            catch (cancel: CancellationException) { rethrown = true; throw cancel }
        }
        runCurrent(); stop.cancel(); runCurrent()
        assertTrue(rethrown)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.targets.single().deletes)
        assertEquals(1, f.focuses.single().abandons)
        assertTrue(f.notifications.isEmpty())
        assertTrue(f.start("next"))
        f.controller.cancel()
        assertEquals(1, f.natives[1].releases)
    }

    @Test fun canceled_post_io_stop_rethrows_without_stale_draft_delivery() = runTest {
        val f = Fixture(this)
        val io = CompletableDeferred<Unit>()
        f.measureHook = { withContext(NonCancellable) { io.await() } }
        assertTrue(f.start())
        advanceTimeBy(701)
        var rethrown = false
        val stop = async {
            try { f.controller.stop() }
            catch (cancel: CancellationException) { rethrown = true; throw cancel }
        }
        runCurrent(); stop.cancel(); f.controller.cancel()
        assertTrue(f.start("new-session"))
        io.complete(Unit); runCurrent()
        assertTrue(rethrown)
        f.assertOldClosedAndReplacementLive()
        assertTrue(f.notifications.isEmpty())
        f.controller.cancel()
    }

    @Test fun manual_winner_delivers_once_without_automatic_callback() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        advanceTimeBy(701)
        val stop = async { f.controller.stop() }
        f.natives.single().limit(); runCurrent()
        assertEquals("target-0", stop.await()?.token)
        assertNull(f.controller.stop())
        assertTrue(f.notifications.isEmpty())
        assertEquals(1, f.natives.single().stops)
        assertEquals(1, f.natives.single().releases)
        assertEquals(0, f.targets.single().deletes)
    }

    @Test fun automatic_winner_and_duplicate_limits_deliver_once_with_bounded_duration() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        f.clockOffset = 400_000
        f.natives.single().limit(); f.natives.single().limit(); runCurrent()
        assertEquals(1, f.notifications.size)
        assertEquals(300_000, f.notifications.single()?.durationMilliseconds)
        assertNull(f.controller.stop())
        f.natives.single().error(); f.focuses.single().loss(); runCurrent()
        assertEquals(1, f.notifications.size)
        assertEquals(1, f.natives.single().releases)
        assertEquals(0, f.targets.single().deletes)
    }

    @Test fun error_during_manual_minimum_wait_notifies_null_once_and_cleans_once() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        val stop = async { f.controller.stop() }; runCurrent()
        f.natives.single().error(); f.natives.single().limit()
        advanceTimeBy(701); runCurrent()
        assertNull(stop.await())
        assertEquals(listOf<ChatVoiceDraft?>(null), f.notifications)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.targets.single().deletes)
    }

    @Test fun abandoned_focus_loss_during_disk_read_cannot_fail_the_finalizing_session() = runTest {
        val f = Fixture(this)
        val io = CompletableDeferred<Unit>()
        f.measureHook = { io.await() }
        assertTrue(f.start()); advanceTimeBy(701)
        val stop = async { f.controller.stop() }; runCurrent()
        assertEquals(1, f.focuses.single().abandons)
        f.focuses.single().loss()
        io.complete(Unit); runCurrent()
        assertEquals("target-0", stop.await()?.token)
        assertTrue(f.notifications.isEmpty())
        assertEquals(0, f.targets.single().deletes)
    }

    @Test fun preparation_publishes_ownership_before_focus_and_prevents_reentrant_start() = runTest {
        val f = Fixture(this)
        val preparation = CompletableDeferred<Unit>()
        f.prepareHook = { preparation.await() }
        val first = async { f.start() }; runCurrent()
        assertFalse(f.start("must-not-allocate"))
        assertEquals(1, f.focuses.size)
        assertEquals(1, f.natives.size)
        preparation.complete(Unit); runCurrent()
        assertTrue(first.await())
        f.controller.cancel()
    }

    @Test fun focus_loss_releases_old_microphone_before_accepting_next_start() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        f.focuses.single().loss()
        assertFalse(f.natives.single().active)
        assertEquals(listOf<ChatVoiceDraft?>(null), f.notifications)
        assertTrue(f.start("next"))
        f.controller.cancel()
    }

    @Test fun denied_permission_or_focus_never_allocates_native_or_disk_resources() = runTest {
        val f = Fixture(this)
        f.allowed = false
        assertFalse(f.start())
        assertTrue(f.focuses.isEmpty())
        f.allowed = true; f.focusGranted = false
        assertFalse(f.start())
        assertTrue(f.natives.isEmpty())
        assertTrue(f.targets.isEmpty())
        f.focusGranted = true
        assertTrue(f.start())
        f.controller.cancel()
    }

    @Test fun all_failed_profiles_release_every_native_and_the_session_focus_once() = runTest {
        val f = Fixture(this)
        f.prepareHook = { error("prepare failed") }
        assertFalse(f.start())
        assertEquals(3, f.natives.size)
        assertEquals(listOf(1, 1, 1), f.natives.map { it.releases })
        assertEquals(1, f.focuses.single().abandons)
        assertEquals(3, f.targets.single().deletes)
        assertTrue(f.notifications.isEmpty())
        f.prepareHook = {}
        assertTrue(f.start())
        f.controller.cancel()
    }

    @Test fun native_release_failure_retains_unproved_owner_and_blocks_new_microphone() = runTest {
        val f = Fixture(this)
        assertTrue(f.start())
        f.natives.single().releaseFails = true
        f.controller.cancel()
        assertFalse(f.start("must-not-overlap"))
        assertEquals(1, f.natives.size)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.focuses.single().abandons)
    }

    @Test fun current_error_during_prepare_rolls_back_and_notifies_once() = runTest {
        val f = Fixture(this)
        f.prepareHook = { it.error() }
        assertFalse(f.start())
        assertEquals(listOf<ChatVoiceDraft?>(null), f.notifications)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.focuses.single().abandons)
        assertEquals(1, f.targets.single().deletes)
        f.prepareHook = {}
        assertTrue(f.start())
        f.controller.cancel()
    }

    @Test fun canceled_prepare_cleans_its_resources_before_rethrow_without_explicit_cancel() = runTest {
        val f = Fixture(this)
        val preparation = CompletableDeferred<Unit>()
        f.prepareHook = { preparation.await() }
        var rethrown = false
        val start = async {
            try { f.start() }
            catch (cancel: CancellationException) { rethrown = true; throw cancel }
        }
        runCurrent(); start.cancel(); runCurrent()
        assertTrue(rethrown)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.focuses.single().abandons)
        assertEquals(1, f.targets.single().deletes)
        f.prepareHook = {}
        assertTrue(f.start())
        f.controller.cancel()
    }

    @Test fun native_stop_exception_releases_once_and_does_not_deliver_partial_draft() = runTest {
        val f = Fixture(this)
        assertTrue(f.start()); advanceTimeBy(701)
        f.natives.single().stopFails = true
        assertNull(f.controller.stop())
        assertEquals(1, f.natives.single().stops)
        assertEquals(1, f.natives.single().releases)
        assertEquals(1, f.focuses.single().abandons)
        assertEquals(1, f.targets.single().deletes)
        assertTrue(f.notifications.isEmpty())
        assertTrue(f.start("next"))
        f.controller.cancel()
    }

    @Test fun canceled_io_that_reopens_its_target_is_deleted_after_io_without_touching_replacement() = runTest {
        val f = Fixture(this)
        val io = CompletableDeferred<Unit>()
        f.measureHook = {
            withContext(NonCancellable) { io.await() }
            f.targets[0].exists = true // FileOutputStream(append=true) in the production fsync helper.
        }
        assertTrue(f.start()); advanceTimeBy(701)
        val stop = async { f.controller.stop() }; runCurrent()
        f.controller.cancel()
        assertEquals(0, f.targets[0].deletes)
        assertTrue(f.start("replacement"))
        io.complete(Unit); runCurrent()
        assertNull(stop.await())
        assertFalse(f.targets[0].exists)
        f.assertOldClosedAndReplacementLive()
        assertTrue(f.targets[1].exists)
        f.controller.cancel()
    }

    private class Focus(val loss: () -> Unit) : ChatRecordingFocus {
        var abandons = 0
        override fun abandon() { abandons++ }
    }
    private class Target(val name: String) : ChatRecordingTarget {
        var deletes = 0
        var exists = true
        override fun delete() { deletes++; exists = false }
    }
    private class Native(val profile: Int, val limit: () -> Unit, val error: () -> Unit,
        val prepare: suspend (Native) -> Unit) : ChatRecordingNative {
        var active = false
        var releases = 0
        var stops = 0
        var amplitudeFails = false
        var releaseFails = false
        var stopFails = false
        override suspend fun prepareAndStart() {
            prepare(this)
            check(releases == 0) { "released native instance cannot start" }
            active = true
        }
        override fun amplitude(): Int { check(!amplitudeFails); return 12_000 }
        override fun stop() { stops++; check(!stopFails); active = false }
        override fun release() { releases++; check(!releaseFails); active = false }
    }
    private class Fixture(val test: TestScope) : ChatRecordingPorts {
        var owner = ChatAccountScope("nqrb", "account")
        var clockOffset = 0L
        var targetFailure: String? = null
        var allowed = true
        var focusGranted = true
        var prepareHook: suspend (Native) -> Unit = {}
        var measureHook: suspend () -> Unit = {}
        val natives = mutableListOf<Native>()
        val targets = mutableListOf<Target>()
        val focuses = mutableListOf<Focus>()
        val notifications = mutableListOf<ChatVoiceDraft?>()
        var measures = 0
        val controller = ChatRecordingSessionController(this, test.backgroundScope).also {
            it.automaticStop = { draft -> notifications += draft }
        }
        override val profileCount = 3
        override fun allowed() = allowed
        override fun now() = test.testScheduler.currentTime + clockOffset
        override fun focus(onLoss: () -> Unit) =
            if (focusGranted) Focus(onLoss).also { focuses += it } else null
        override fun target(owner: ChatAccountScope, conversationId: String): ChatRecordingTarget {
            targetFailure?.let { error(it) }
            return Target("target-${targets.size}").also { targets += it }
        }
        override fun native(target: ChatRecordingTarget, profile: Int, onLimit: () -> Unit, onError: () -> Unit) =
            Native(profile, onLimit, onError) { prepareHook(it) }.also {
                check(natives.none { native -> native.active }) { "previous microphone still active" }
                natives += it
            }
        override suspend fun measure(target: ChatRecordingTarget, elapsed: Int, amplitudes: List<Float>,
            owner: ChatAccountScope, conversationId: String): ChatVoiceDraft {
            measures++
            measureHook()
            return ChatVoiceDraft((target as Target).name, elapsed, 32, amplitudes, owner, conversationId, "synthetic-hash")
        }
        suspend fun start(conversation: String = "conversation") = controller.start(owner, conversation)
        fun assertOldClosedAndReplacementLive() {
            assertEquals(1, natives[0].releases)
            assertFalse(natives[0].active)
            assertEquals(1, focuses[0].abandons)
            assertEquals(1, targets[0].deletes)
            assertTrue(natives[1].active)
            assertEquals(0, natives[1].releases)
            assertEquals(0, focuses[1].abandons)
            assertEquals(0, targets[1].deletes)
        }
    }
}
