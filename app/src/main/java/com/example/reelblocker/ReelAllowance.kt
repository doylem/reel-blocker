package com.example.reelblocker

import kotlin.math.abs

/**
 * Pure decision logic for "one reel at a time" in the immersive Reels player.
 * No `android.*` imports, so it's JVM-testable.
 *
 * Opening a single reel is fine: one a friend sent in DMs, one of your own
 * sets, or the one the Reels tab autoplays. Moving on to a second reel is the
 * start of doom scrolling, so that's when [ReelBlockerService] bounces you out.
 *
 * "Moving on" is detected two ways, so each covers the other's blind spot:
 * - a different player label becomes visible (e.g. "Reel by alice..." then
 *   "Reel by bob..."). This misses two reels in a row by the same account.
 * - the full-screen reel pager scrolls by more than half its height. This
 *   relies on the pager reporting scrollDeltaY.
 *
 * The allowance resets once the player has been gone for [goneResetMs],
 * whether you left yourself or got bounced. "Gone" has to be observed (a scan
 * that finds no player); a long quiet spell with the player still up never
 * resets it. The grace period stops a momentary flicker (e.g. a sheet opening
 * over the player) from resetting it.
 */
class ReelAllowance(
    private val allowedReels: Int = 1,
    private val goneResetMs: Long = 1_500L,
) {
    private val seen = LinkedHashSet<String>()
    private var goneSince = -1L
    private var pagerOffset = 0
    private var maxPagerOffset = 0

    /**
     * Sticky until the player is gone, so if a bounce doesn't take (the player
     * is still showing) the service keeps retrying rather than treating the
     * reel that's left on screen as a fresh first reel.
     */
    var exceeded = false
        private set

    /** Number of distinct reels seen in this player session. */
    val reelsSeen: Int get() = seen.size

    /**
     * Result of a full-tree scan. [visibleKeys] are the labels of player nodes
     * that are isVisibleToUser (empty if the player isn't on screen).
     * Returns true if the user should be bounced out.
     */
    fun onScan(visibleKeys: Set<String>, nowMs: Long): Boolean {
        if (visibleKeys.isEmpty()) {
            if (goneSince < 0) goneSince = nowMs
            if (nowMs - goneSince >= goneResetMs) reset()
            return false
        }
        if (goneSince >= 0 && nowMs - goneSince >= goneResetMs) reset()
        goneSince = -1L
        seen.addAll(visibleKeys)
        if (seen.size > allowedReels) exceeded = true
        return exceeded
    }

    /**
     * A scroll event while the player is showing. Only a list that fills most
     * of the window counts (the reel pager), so a comments sheet or the
     * like/share drawers don't. Returns true if the user should be bounced out.
     */
    fun onPlayerScrolled(deltaY: Int, listHeightPx: Int, windowHeightPx: Int): Boolean {
        if (!isReelPager(listHeightPx, windowHeightPx) || deltaY == 0) return exceeded
        pagerOffset += deltaY
        maxPagerOffset = maxOf(maxPagerOffset, abs(pagerOffset))
        // Moving the pager by more than half a reel means another reel is
        // (or is about to be) on screen.
        if (maxPagerOffset * 2 > listHeightPx * allowedReels) exceeded = true
        return exceeded
    }

    private fun reset() {
        seen.clear()
        pagerOffset = 0
        maxPagerOffset = 0
        exceeded = false
    }

    companion object {
        /**
         * A player node counts as "on screen" once its visible part is at least
         * 40% of the window. The reel pager is ~85% of the window, so mid-swipe
         * both reels cross this near the halfway point, while the sliver of the
         * next reel shown by a small nudge doesn't.
         */
        fun fillsEnoughOfScreen(visibleHeightPx: Int, windowHeightPx: Int): Boolean =
            windowHeightPx > 0 && visibleHeightPx * 100 >= windowHeightPx * 40

        /**
         * The reel pager is most of the screen: 1978 of 2340 px (84.5%) on the
         * Reels tab on a device, between the top bar and the bottom nav.
         */
        fun isReelPager(listHeightPx: Int, windowHeightPx: Int): Boolean =
            windowHeightPx > 0 && listHeightPx * 100 >= windowHeightPx * 80
    }
}
