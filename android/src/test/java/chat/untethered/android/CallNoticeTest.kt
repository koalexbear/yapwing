package chat.untethered.android

import kotlin.system.measureTimeMillis
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** When a call notification is taken down, and that syncing for it always stops. */
class CallNoticeTest {
    private class Notice {
        @Volatile var showing = true
        @Volatile var over = false
        @Volatile var open = false
        @Volatile var syncs = 0
        @Volatile var syncing = false
        @Volatile var dismissed = 0

        /** Follows the notification while [then] happens; returns how long that took. */
        fun follow(lifetime: Long = 10_000, then: suspend Notice.() -> Unit = {}) = runBlocking {
            measureTimeMillis {
                val job = launch(Dispatchers.Default) {
                    whileShowing(lifetime, { showing }, { over }, { open }, sync = {
                        syncs++
                        syncing = true
                        try { delay(100) } finally { syncing = false }
                    }, dismiss = { dismissed++; showing = false })
                }
                then()
                job.join()
            }.also {
                val before = syncs
                delay(400)
                assertEquals("synced after the notification was gone", before, syncs)
                assertFalse("left a sync running", syncing)
            }
        }
    }

    @Test
    fun hangingUpTakesItDown() = with(Notice()) {
        val took = follow { delay(700); assertEquals(0, dismissed); over = true }
        assertEquals(1, dismissed)
        assertTrue("$took ms", took < 1_500)
        assertTrue(syncs >= 2)
    }

    @Test
    fun answeringDecliningSigningOutOrSwipingItAwayStopsSyncing() = with(Notice()) {
        val took = follow { delay(700); showing = false }
        assertEquals(0, dismissed)
        assertTrue("$took ms", took < 1_500)
    }

    @Test
    fun aRingNobodyAnswersIsFollowedForItsLifetime() = with(Notice()) {
        val took = follow(lifetime = 1_500)
        assertEquals(0, dismissed)
        assertTrue("$took ms", took in 1_450..2_200)
        assertTrue(syncs >= 4)
    }

    @Test
    fun theOpenAppSyncsForItself() = with(Notice()) {
        follow {
            delay(600)
            open = true
            delay(400)
            val before = syncs
            delay(600)
            assertEquals(before, syncs)
            over = true
        }
        assertEquals(1, dismissed)
    }

    @Test
    fun aBlockedNotificationIsNotFollowed() = with(Notice()) {
        showing = false
        val took = follow()
        assertTrue("$took ms", took in 1_900..3_500)
    }
}
