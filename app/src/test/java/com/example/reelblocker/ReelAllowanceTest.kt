package com.example.reelblocker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelAllowanceTest {

    private val a = "Reel by alice. Double tap to play or pause."
    private val b = "Reel by bob. Double tap to play or pause."
    private val allowance = ReelAllowance(allowedReels = 1, goneResetMs = 1_500L)

    @Test
    fun `one reel can be watched`() {
        for (t in 0L..30_000L step 100) assertFalse(allowance.onScan(setOf(a), t))
        assertEquals(1, allowance.reelsSeen)
    }

    @Test
    fun `a second reel bounces`() {
        allowance.onScan(setOf(a), 0)
        assertTrue(allowance.onScan(setOf(b), 5_000))
    }

    @Test
    fun `mid-swipe with both reels partly visible bounces`() {
        allowance.onScan(setOf(a), 0)
        assertTrue(allowance.onScan(setOf(a, b), 100))
    }

    @Test
    fun `pager moving past half a reel bounces even for the same account`() {
        allowance.onScan(setOf(a), 0)
        assertFalse(allowance.onPlayerScrolled(400, 2340, 2340))
        assertFalse(allowance.onPlayerScrolled(700, 2340, 2340))
        assertTrue(allowance.onPlayerScrolled(100, 2340, 2340))
    }

    @Test
    fun `pager moving up to the previous reel also bounces`() {
        allowance.onScan(setOf(a), 0)
        assertTrue(allowance.onPlayerScrolled(-1300, 2340, 2340))
    }

    @Test
    fun `a small drag that snaps back does not bounce`() {
        allowance.onScan(setOf(a), 0)
        assertFalse(allowance.onPlayerScrolled(500, 2340, 2340))
        assertFalse(allowance.onPlayerScrolled(-500, 2340, 2340))
        assertFalse(allowance.onPlayerScrolled(500, 2340, 2340))
    }

    @Test
    fun `scrolling a comments sheet does not count`() {
        allowance.onScan(setOf(a), 0)
        assertFalse(allowance.onPlayerScrolled(5_000, 1400, 2340))
    }

    @Test
    fun `bounce is sticky while the player is still showing`() {
        allowance.onScan(setOf(a), 0)
        allowance.onScan(setOf(b), 100)
        // Bounce didn't take; only bob's reel is left on screen.
        assertTrue(allowance.onScan(setOf(b), 1_400))
        assertTrue(allowance.onScan(setOf(b), 3_000))
    }

    @Test
    fun `allowance resets once the player has been gone a while`() {
        allowance.onScan(setOf(a), 0)
        allowance.onScan(setOf(b), 100)
        allowance.onScan(emptySet(), 1_700)
        allowance.onScan(emptySet(), 3_300)
        assertFalse(allowance.exceeded)
        assertFalse(allowance.onScan(setOf(b), 10_000))
    }

    @Test
    fun `leaving with a single empty scan still resets on return`() {
        allowance.onScan(setOf(a), 0)
        allowance.onScan(emptySet(), 200)
        // No more events until the next reel is opened from DMs a minute later.
        assertFalse(allowance.onScan(setOf(b), 60_000))
    }

    @Test
    fun `a long quiet spell on the same reel does not reset`() {
        allowance.onScan(setOf(a), 0)
        // No events for a minute while the reel plays, then a swipe to bob.
        assertTrue(allowance.onScan(setOf(b), 60_000))
    }

    @Test
    fun `a brief flicker does not reset the allowance`() {
        allowance.onScan(setOf(a), 0)
        allowance.onScan(emptySet(), 500)
        assertTrue(allowance.onScan(setOf(b), 900))
    }

    @Test
    fun `a reel counts once it fills 40 percent of the screen`() {
        assertTrue(ReelAllowance.fillsEnoughOfScreen(1978, 2340)) // whole reel
        assertTrue(ReelAllowance.fillsEnoughOfScreen(989, 2340)) // halfway through a swipe
        assertFalse(ReelAllowance.fillsEnoughOfScreen(400, 2340)) // edge shown by a nudge
        assertFalse(ReelAllowance.fillsEnoughOfScreen(100, 0))
    }

    @Test
    fun `reel pager must be nearly full screen`() {
        assertTrue(ReelAllowance.isReelPager(2340, 2340))
        assertTrue(ReelAllowance.isReelPager(2100, 2340))
        assertTrue(ReelAllowance.isReelPager(1978, 2340)) // Reels tab, measured on device
        assertFalse(ReelAllowance.isReelPager(1400, 2340))
        assertFalse(ReelAllowance.isReelPager(100, 0))
    }
}
