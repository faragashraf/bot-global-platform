package com.botglobal.mobile.platform.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private typealias ResumeOwner = ChatPlaybackResumeOwner<Any, String>

class ChatPlaybackResumePolicyTests {
    @Test fun thrown_native_start_cleans_once_and_publishes_keyed_failure_only() {
        val fixture = Fixture()
        fixture.throwOnStart = true

        assertFalse(fixture.resume())

        assertEquals(1, fixture.starts)
        assertEquals(1, fixture.cleanups)
        assertEquals(listOf("message-a" to ChatPlaybackResumeCleanupProof.Released), fixture.failures)
        assertEquals(0, fixture.playing)
    }

    @Test fun successful_resume_publishes_playing_without_cleanup() {
        val fixture = Fixture()

        assertTrue(fixture.resume())

        assertEquals(1, fixture.starts)
        assertEquals(0, fixture.cleanups)
        assertTrue(fixture.failures.isEmpty())
        assertEquals(1, fixture.playing)
    }

    @Test fun blocked_nonpaused_null_and_noncurrent_owners_never_start_or_cleanup() {
        val blocked = Fixture()
        assertFalse(blocked.resume(blocked = true))

        val playing = Fixture()
        assertFalse(playing.resume(paused = false))

        val missing = Fixture()
        assertFalse(missing.resume(owner = null))

        val stale = Fixture()
        stale.current = ResumeOwner(Any(), "replacement", "route-b", 2)
        assertFalse(stale.resume())

        for (fixture in listOf(blocked, playing, missing, stale)) {
            assertEquals(0, fixture.starts)
            assertEquals(0, fixture.cleanups)
            assertTrue(fixture.failures.isEmpty())
            assertEquals(0, fixture.playing)
        }
    }

    @Test fun replacement_during_native_start_cannot_be_failed_or_cleaned() {
        val fixture = Fixture()
        fixture.replaceDuringStart = true
        fixture.throwOnStart = true

        assertFalse(fixture.resume())

        assertEquals(1, fixture.starts)
        assertEquals(0, fixture.cleanups)
        assertTrue(fixture.failures.isEmpty())
        assertEquals(0, fixture.playing)
        assertEquals("replacement", fixture.current?.key)
    }

    @Test fun replacement_during_successful_native_start_cannot_publish_playing() {
        val fixture = Fixture()
        fixture.replaceDuringStart = true

        assertFalse(fixture.resume())

        assertEquals(1, fixture.starts)
        assertEquals(0, fixture.cleanups)
        assertTrue(fixture.failures.isEmpty())
        assertEquals(0, fixture.playing)
        assertEquals("replacement", fixture.current?.key)
    }

    @Test fun cleanup_exception_is_reported_as_unproved_and_failure_stays_keyed() {
        val fixture = Fixture()
        fixture.throwOnStart = true
        fixture.throwOnCleanup = true

        assertFalse(fixture.resume())

        assertEquals(1, fixture.cleanups)
        assertEquals(listOf("message-a" to ChatPlaybackResumeCleanupProof.Unproved), fixture.failures)
        assertEquals(0, fixture.playing)
    }

    @Test fun cleanup_that_observes_a_replacement_cannot_fail_the_replacement() {
        val fixture = Fixture()
        fixture.throwOnStart = true
        fixture.replaceDuringCleanup = true

        assertFalse(fixture.resume())

        assertEquals(1, fixture.cleanups)
        assertTrue(fixture.failures.isEmpty())
        assertEquals("replacement", fixture.current?.key)
    }

    private class Fixture {
        val original = ResumeOwner(Any(), "message-a", "route-a", 1)
        var current: ResumeOwner? = original
        var starts = 0
        var cleanups = 0
        var playing = 0
        var throwOnStart = false
        var throwOnCleanup = false
        var replaceDuringStart = false
        var replaceDuringCleanup = false
        val failures = mutableListOf<Pair<String, ChatPlaybackResumeCleanupProof>>()
        private val policy = ChatPlaybackResumePolicy<Any, String>(
            nativeStart = {
                starts++
                if (replaceDuringStart) current = ResumeOwner(Any(), "replacement", "route-b", 2)
                if (throwOnStart) throw IllegalStateException("synthetic native start failure")
            },
            isCurrentOwner = { it == current },
            cleanupFailedStart = {
                cleanups++
                if (replaceDuringCleanup) {
                    current = ResumeOwner(Any(), "replacement", "route-b", 2)
                    ChatPlaybackResumeCleanupProof.Stale
                } else if (throwOnCleanup) {
                    throw IllegalStateException("synthetic cleanup failure")
                } else {
                    current = null
                    ChatPlaybackResumeCleanupProof.Released
                }
            },
            publishFailed = { owner, proof -> failures += owner.key to proof },
            publishPlaying = { playing++ },
        )

        fun resume(
            blocked: Boolean = false,
            paused: Boolean = true,
            owner: ResumeOwner? = original,
        ) = policy.resume(blocked, paused, owner)
    }
}
