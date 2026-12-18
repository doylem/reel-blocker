package com.example.reelblocker

import com.example.reelblocker.FeedLimiter.Decision
import com.example.reelblocker.FeedLimiter.Modal
import com.example.reelblocker.FeedLimiter.ScrollSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FeedLimiterTest {

    private class MemStore : FeedLimiter.Store {
        override var stage: Int = 0
        override var date: String? = null
    }

    private lateinit var store: MemStore
    private var today = "2026-12-18"
    private lateinit var limiter: FeedLimiter

    @Before
    fun setUp() {
        store = MemStore()
        today = "2026-12-18"
        limiter = FeedLimiter(store) { today }
    }

    private fun index(i: Int) = limiter.onHomeFeedScrolled(ScrollSample(firstVisibleIndex = i))
    private fun pixels(dy: Int) = limiter.onHomeFeedScrolled(ScrollSample(deltaY = dy, viewportPx = 1000))

    /** Scrolls the index from [from] to [to] one step at a time, returning the last decision. */
    private fun scrollIndex(from: Int, to: Int): Decision {
        var last: Decision = Decision.None
        val range = if (to >= from) from..to else from downTo to
        for (i in range) last = index(i)
        return last
    }

    @Test
    fun `allowances are 5 4 3 0`() {
        assertEquals(listOf(5, 4, 3, 0), (0..3).map { FeedLimiter.allowanceFor(it) })
    }

    @Test
    fun `five screens are free and going past shows the soft modal`() {
        assertEquals(Decision.Progress(5.0, 5), scrollIndex(0, 5))
        assertEquals(Decision.Show(Modal.SOFT), index(6))
        assertEquals(Modal.SOFT, limiter.modalShowing)
    }

    @Test
    fun `pixel deltas measure screens against the viewport height`() {
        repeat(10) { pixels(500) } // 5.0 screens
        assertEquals(5.0, limiter.sessionScreens, 1e-9)
        assertEquals(Decision.Show(Modal.SOFT), pixels(1))
    }

    @Test
    fun `scrolling back up and down again does not add distance`() {
        scrollIndex(0, 4)
        scrollIndex(4, 1)
        assertEquals(Decision.Progress(4.0, 5), scrollIndex(1, 4))
        assertEquals(Decision.Progress(4.0, 5), index(3))
    }

    @Test
    fun `distance is measured from the highest point reached`() {
        // Session starts mid-feed, user scrolls up to the top first.
        index(8)
        scrollIndex(8, 0)
        assertEquals(0.0, limiter.sessionScreens, 1e-9)
        assertEquals(Decision.Progress(3.0, 5), scrollIndex(0, 3))
    }

    @Test
    fun `samples without usable data are ignored`() {
        assertEquals(Decision.None, limiter.onHomeFeedScrolled(ScrollSample()))
        assertFalse(limiter.hasSession)
    }

    @Test
    fun `no second modal while one is showing`() {
        scrollIndex(0, 6)
        assertEquals(Decision.None, index(20))
    }

    @Test
    fun `soft ok advances the stage and resets the session`() {
        scrollIndex(0, 6)
        assertEquals(Modal.SOFT, limiter.onModalOk())
        assertEquals(1, limiter.stage)
        assertEquals(1, store.stage)
        assertEquals(0.0, limiter.sessionScreens, 1e-9)
        assertNull(limiter.modalShowing)
    }

    @Test
    fun `ladder goes 5 then 4 then 3 then final`() {
        for ((stage, allowance) in listOf(0 to 5, 1 to 4, 2 to 3)) {
            assertEquals(stage, limiter.stage)
            assertTrue(scrollIndex(0, allowance) is Decision.Progress)
            assertEquals(Decision.Show(Modal.SOFT), index(allowance + 1))
            limiter.onModalOk()
        }
        assertEquals(3, limiter.stage)
        assertEquals(Decision.Show(Modal.FINAL), index(0))
    }

    @Test
    fun `final stage triggers on any scroll even without usable data`() {
        limiter.debugSetStage(3)
        assertEquals(Decision.Show(Modal.FINAL), limiter.onHomeFeedScrolled(ScrollSample()))
    }

    @Test
    fun `final ok keeps the stage at 3`() {
        limiter.debugSetStage(3)
        index(0)
        assertEquals(Modal.FINAL, limiter.onModalOk())
        assertEquals(3, limiter.stage)
        assertEquals(Decision.Show(Modal.FINAL), index(0))
    }

    @Test
    fun `leaving instagram resets the session but not the stage`() {
        limiter.debugSetStage(1)
        scrollIndex(0, 3)
        assertNull(limiter.onInstagramLeft())
        assertFalse(limiter.hasSession)
        assertEquals(1, limiter.stage)
        assertTrue(scrollIndex(10, 14) is Decision.Progress)
    }

    @Test
    fun `leaving with a modal up treats it as acknowledged`() {
        scrollIndex(0, 6)
        assertEquals(Modal.SOFT, limiter.onInstagramLeft())
        assertNull(limiter.modalShowing)
        assertEquals(1, limiter.stage)

        limiter.debugSetStage(3)
        index(0)
        assertEquals(Modal.FINAL, limiter.onInstagramLeft())
        assertEquals(3, limiter.stage)
    }

    @Test
    fun `midnight resets to stage 0 and clears the session`() {
        limiter.debugSetStage(2)
        scrollIndex(0, 2)
        today = "2026-12-19"
        assertTrue(limiter.ensureToday())
        assertEquals(0, limiter.stage)
        assertFalse(limiter.hasSession)
        assertEquals("2026-12-19", store.date)
    }

    @Test
    fun `stage persists across limiter instances`() {
        scrollIndex(0, 6)
        limiter.onModalOk()
        val restarted = FeedLimiter(store) { today }
        assertEquals(1, restarted.stage)
    }

    @Test
    fun `debug roll date forces a reset on the next event`() {
        limiter.debugSetStage(3)
        limiter.debugRollDate()
        assertTrue(index(0) is Decision.Progress)
        assertEquals(0, limiter.stage)
    }

    @Test
    fun `main feed list is at least half the window height`() {
        assertTrue(FeedLimiter.isMainFeedList(1800, 2400))
        assertTrue(FeedLimiter.isMainFeedList(1200, 2400))
        assertFalse(FeedLimiter.isMainFeedList(300, 2400)) // stories tray
        assertFalse(FeedLimiter.isMainFeedList(100, 0))
    }

    @Test
    fun `a session that started on rows switches to pixels`() {
        // Captured on a device: the first scroll event had dy=0 but from=0.
        assertTrue(limiter.onHomeFeedScrolled(ScrollSample(deltaY = 0, viewportPx = 1000, firstVisibleIndex = 0)) is Decision.Progress)
        // Rows advance fast (4-5 per screen), pixels advance slowly. Pixels win.
        repeat(10) { i -> limiter.onHomeFeedScrolled(ScrollSample(deltaY = 100, viewportPx = 1000, firstVisibleIndex = i)) }
        assertEquals(1.0, limiter.sessionScreens, 1e-9)
    }

    @Test
    fun `pixel scroll back up does not add distance`() {
        repeat(3) { pixels(1000) }
        repeat(2) { pixels(-1000) }
        repeat(2) { pixels(1000) }
        assertEquals(3.0, limiter.sessionScreens, 1e-9)
        pixels(500)
        assertEquals(3.5, limiter.sessionScreens, 1e-9)
    }
}
