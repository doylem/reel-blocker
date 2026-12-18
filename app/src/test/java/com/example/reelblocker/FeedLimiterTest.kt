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

    /** Viewport of 1000 px, so 1000 px = 1 screen. */
    private fun pixels(dy: Int) = limiter.onHomeFeedScrolled(ScrollSample(deltaY = dy, viewportPx = 1000))
    private fun index(i: Int) = limiter.onHomeFeedScrolled(ScrollSample(firstVisibleIndex = i))

    /** Scrolls [screens] down in 100 px steps, returning the last decision. */
    private fun scrollDown(screens: Double): Decision {
        var last: Decision = Decision.None
        repeat((screens * 10).toInt()) { last = pixels(100) }
        return last
    }

    private fun Decision.screens() = (this as Decision.Progress).screens

    @Before
    fun setUp() {
        store = MemStore()
        today = "2026-12-18"
        limiter = FeedLimiter(store) { today }
    }

    @Test
    fun `allowances are 2_5 2 1_5 then a quarter screen`() {
        assertEquals(listOf(2.5, 2.0, 1.5, 0.25), (0..3).map { FeedLimiter.allowanceFor(it) })
    }

    @Test
    fun `two and a half screens are free and going past shows the soft modal`() {
        assertEquals(2.5, scrollDown(2.5).screens(), 1e-9)
        assertEquals(Decision.Show(Modal.SOFT), pixels(1))
        assertEquals(Modal.SOFT, limiter.modalShowing)
    }

    @Test
    fun `scrolling back up and down again does not add distance`() {
        scrollDown(2.0)
        pixels(-1500)
        assertEquals(2.0, pixels(1500).screens(), 1e-9)
        assertEquals(2.4, pixels(400).screens(), 1e-9)
    }

    @Test
    fun `distance is measured from the highest point reached`() {
        pixels(-3000) // session starts mid-feed, user scrolls up first
        assertEquals(0.0, limiter.sessionScreens, 1e-9)
        assertEquals(2.0, scrollDown(2.0).screens(), 1e-9)
    }

    @Test
    fun `samples without usable data are ignored`() {
        assertEquals(Decision.None, limiter.onHomeFeedScrolled(ScrollSample()))
        assertFalse(limiter.hasSession)
    }

    @Test
    fun `row index is a fallback when there are no pixel deltas`() {
        index(0)
        assertEquals(2.0, index(2).screens(), 1e-9)
        assertEquals(Decision.Show(Modal.SOFT), index(3))
    }

    @Test
    fun `a session that started on rows switches to pixels`() {
        // Captured on a device: the first scroll event had dy=0 but from=0.
        limiter.onHomeFeedScrolled(ScrollSample(deltaY = 0, viewportPx = 1000, firstVisibleIndex = 0))
        // Rows advance fast (4-5 per screen), pixels slowly. Pixels win.
        repeat(10) { i -> limiter.onHomeFeedScrolled(ScrollSample(deltaY = 100, viewportPx = 1000, firstVisibleIndex = i)) }
        assertEquals(1.0, limiter.sessionScreens, 1e-9)
    }

    @Test
    fun `no second modal while one is showing`() {
        scrollDown(3.0)
        assertEquals(Decision.None, pixels(5000))
    }

    @Test
    fun `soft ok advances the stage and resets the session`() {
        scrollDown(3.0)
        assertEquals(Modal.SOFT, limiter.onModalOk())
        assertEquals(1, limiter.stage)
        assertEquals(1, store.stage)
        assertEquals(0.0, limiter.sessionScreens, 1e-9)
        assertNull(limiter.modalShowing)
    }

    @Test
    fun `ladder goes 2_5 then 2 then 1_5 then final`() {
        for ((stage, allowance) in listOf(0 to 2.5, 1 to 2.0, 2 to 1.5)) {
            assertEquals(stage, limiter.stage)
            assertTrue(scrollDown(allowance) is Decision.Progress)
            assertEquals(Decision.Show(Modal.SOFT), pixels(1))
            limiter.onModalOk()
        }
        assertEquals(3, limiter.stage)
        assertEquals(Decision.Show(Modal.FINAL), pixels(300))
    }

    @Test
    fun `scrolling only shows the final modal at the final stage`() {
        assertTrue(pixels(100) is Decision.Progress)
        limiter.debugSetStage(2)
        assertTrue(pixels(100) is Decision.Progress)
    }

    @Test
    fun `opening instagram at the final stage does not trigger the modal`() {
        limiter.debugSetStage(3)
        // Captured on device: Instagram fires a dy=0 scroll event on launch.
        assertEquals(
            Decision.None,
            limiter.onHomeFeedScrolled(ScrollSample(deltaY = 0, viewportPx = 1000, firstVisibleIndex = -1))
        )
        assertEquals(Decision.None, limiter.onHomeFeedScrolled(ScrollSample()))
        assertNull(limiter.modalShowing)
    }

    @Test
    fun `final stage triggers after a quarter screen of real scrolling`() {
        limiter.debugSetStage(3)
        assertTrue(pixels(200) is Decision.Progress)
        assertEquals(Decision.Show(Modal.FINAL), pixels(100))
    }

    @Test
    fun `final ok keeps the stage at 3`() {
        limiter.debugSetStage(3)
        pixels(300)
        assertEquals(Modal.FINAL, limiter.onModalOk())
        assertEquals(3, limiter.stage)
        assertEquals(Decision.Show(Modal.FINAL), pixels(300))
    }

    @Test
    fun `leaving instagram resets the session but not the stage`() {
        limiter.debugSetStage(1)
        scrollDown(1.5)
        assertNull(limiter.onInstagramLeft())
        assertFalse(limiter.hasSession)
        assertEquals(1, limiter.stage)
        assertEquals(1.5, scrollDown(1.5).screens(), 1e-9)
    }

    @Test
    fun `leaving with a modal up treats it as acknowledged`() {
        scrollDown(3.0)
        assertEquals(Modal.SOFT, limiter.onInstagramLeft())
        assertNull(limiter.modalShowing)
        assertEquals(1, limiter.stage)

        limiter.debugSetStage(3)
        pixels(300)
        assertEquals(Modal.FINAL, limiter.onInstagramLeft())
        assertEquals(3, limiter.stage)
    }

    @Test
    fun `midnight resets to stage 0 and clears the session`() {
        limiter.debugSetStage(2)
        scrollDown(1.0)
        today = "2026-12-19"
        assertTrue(limiter.ensureToday())
        assertEquals(0, limiter.stage)
        assertFalse(limiter.hasSession)
        assertEquals("2026-12-19", store.date)
    }

    @Test
    fun `stage persists across limiter instances`() {
        scrollDown(3.0)
        limiter.onModalOk()
        assertEquals(1, FeedLimiter(store) { today }.stage)
    }

    @Test
    fun `debug roll date forces a reset on the next event`() {
        limiter.debugSetStage(3)
        limiter.debugRollDate()
        assertTrue(pixels(10) is Decision.Progress)
        assertEquals(0, limiter.stage)
    }

    @Test
    fun `main feed list is at least half the window height`() {
        assertTrue(FeedLimiter.isMainFeedList(1800, 2400))
        assertTrue(FeedLimiter.isMainFeedList(1200, 2400))
        assertFalse(FeedLimiter.isMainFeedList(300, 2400)) // stories tray
        assertFalse(FeedLimiter.isMainFeedList(100, 0))
    }
}
