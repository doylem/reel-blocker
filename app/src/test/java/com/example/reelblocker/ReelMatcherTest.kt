package com.example.reelblocker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelMatcherTest {

    @Test
    fun `matches the real immersive player label captured from a device`() {
        assertTrue(
            ReelMatcher.isReelPlayerDescription("Reel by shahin_doors. Double tap to play or pause.")
        )
    }

    @Test
    fun `matches regardless of case`() {
        assertTrue(
            ReelMatcher.isReelPlayerDescription("reel by someuser. double tap to play or pause.")
        )
    }

    @Test
    fun `does not match an inline Suggested Reel card in the Home feed`() {
        assertFalse(
            ReelMatcher.isReelPlayerDescription(
                "Suggested Reel by Daily Brief Global, 3,136 likes, 41 comments, 3 hours ago"
            )
        )
    }

    @Test
    fun `does not match the reels tray container`() {
        assertFalse(ReelMatcher.isReelPlayerDescription("reels tray container"))
    }

    @Test
    fun `does not match unrelated descriptions containing reel`() {
        assertFalse(ReelMatcher.isReelPlayerDescription("Reel by Zankee Gulati at row 3, column 2"))
    }

    @Test
    fun `does not match a description missing the double-tap suffix`() {
        assertFalse(ReelMatcher.isReelPlayerDescription("Reel by someuser."))
    }

    @Test
    fun `recognizes the Home tab by its content description`() {
        assertTrue(ReelMatcher.isHomeTabNode("Home", null))
        assertTrue(ReelMatcher.isHomeTabNode("home", null))
    }

    @Test
    fun `recognizes the Home tab by its fallback view id`() {
        assertTrue(ReelMatcher.isHomeTabNode(null, "com.instagram.android:id/feed_tab"))
    }

    @Test
    fun `does not recognize other bottom nav tabs as Home`() {
        assertFalse(ReelMatcher.isHomeTabNode("Reels", null))
        assertFalse(ReelMatcher.isHomeTabNode("Profile", "com.instagram.android:id/profile_tab"))
        assertFalse(ReelMatcher.isHomeTabNode(null, null))
    }

    @Test
    fun `recognizes the Home feed header logo captured from a device`() {
        assertTrue(ReelMatcher.isHomeFeedHeader("Instagram Home Feed"))
    }

    @Test
    fun `does not treat other top bar items as the Home feed header`() {
        assertFalse(ReelMatcher.isHomeFeedHeader("Notifications"))
        assertFalse(ReelMatcher.isHomeFeedHeader("Home"))
        assertFalse(ReelMatcher.isHomeFeedHeader(null))
    }

    // --- Facebook, labels captured from a device ---

    @Test
    fun `reads facebook tab names`() {
        assertEquals("Home", ReelMatcher.facebookTabName("Home, tab 1 of 6"))
        assertEquals("Reels", ReelMatcher.facebookTabName("Reels, tab 2 of 6"))
        assertEquals("Marketplace", ReelMatcher.facebookTabName("Marketplace, tab 4 of 6, 1 new"))
        assertEquals("Notifications", ReelMatcher.facebookTabName("Notifications, tab 5 of 6, 10 or more new"))
        assertNull(ReelMatcher.facebookTabName("Home"))
        assertNull(ReelMatcher.facebookTabName(null))
    }

    @Test
    fun `recognizes only the facebook home tab as home`() {
        assertTrue(ReelMatcher.isFacebookHomeTab("Home, tab 1 of 6"))
        assertFalse(ReelMatcher.isFacebookHomeTab("Reels, tab 2 of 6"))
        // Instagram's Home tab is a different label and stays Instagram-only.
        assertFalse(ReelMatcher.isFacebookHomeTab("Home"))
        assertFalse(ReelMatcher.isHomeTabNode("Home, tab 1 of 6", null))
    }

    @Test
    fun `recognizes the facebook reel video node`() {
        assertTrue(ReelMatcher.isFacebookReelVideo("Reel"))
        assertFalse(ReelMatcher.isFacebookReelVideo("Reels"))
        assertFalse(ReelMatcher.isFacebookReelVideo("View reel by CrimsonX"))
        assertFalse(ReelMatcher.isFacebookReelVideo(null))
    }

    @Test
    fun `reads the facebook reel author`() {
        assertEquals("Capital Dance", ReelMatcher.facebookReelAuthor("View Capital Dance's reels"))
        assertEquals("Modern Warfare - DS", ReelMatcher.facebookReelAuthor("View Modern Warfare - DS's reels"))
        assertNull(ReelMatcher.facebookReelAuthor("Follow Modern Warfare - DS"))
    }

    @Test
    fun `facebook reel keys differ between reels`() {
        val a = ReelMatcher.facebookReelKey("Bro really thought he was just playing arcade games", "Modern Warfare - DS")
        val b = ReelMatcher.facebookReelKey("Been chasing dreams @johnsummit", "Capital Dance")
        assertNotEquals(a, b)
        assertEquals(a, ReelMatcher.facebookReelKey("Bro really thought he was just playing arcade games", "Modern Warfare - DS"))
    }

    @Test
    fun `facebook reel key is stable while the author loads`() {
        val caption = "#singer #flstudio #mixingmastering #musicproduction"
        assertEquals(
            ReelMatcher.facebookReelKey(caption, null),
            ReelMatcher.facebookReelKey(caption, "RedBlood Music Production")
        )
    }

    @Test
    fun `facebook reel key falls back to the author without a caption`() {
        assertEquals(ReelMatcher.facebookReelKey("", "Facts With Douglas"), ReelMatcher.facebookReelKey(null, "Facts With Douglas"))
        assertNotEquals(ReelMatcher.facebookReelKey(null, "Facts With Douglas"), ReelMatcher.facebookReelKey(null, "CrimsonX"))
    }

    // --- YouTube, captured from a device ---

    @Test
    fun `recognizes a youtube shorts page by resource id`() {
        assertTrue(ReelMatcher.isYouTubeShortPage("com.google.android.youtube:id/reel_player_page_container"))
        assertFalse(ReelMatcher.isYouTubeShortPage("com.google.android.youtube:id/reel_recycler"))
        assertFalse(ReelMatcher.isYouTubeShortPage("com.google.android.youtube:id/reel_player_page_content"))
        assertFalse(ReelMatcher.isYouTubeShortPage(null))
    }

    @Test
    fun `reads youtube bottom tabs but not the home chips`() {
        assertEquals("Home", ReelMatcher.youTubeBottomTabName("Home", null))
        assertEquals("Shorts", ReelMatcher.youTubeBottomTabName("Shorts", null))
        assertNull(ReelMatcher.youTubeBottomTabName("Home", "com.google.android.youtube:id/tabs_bar_text_tab_view"))
        assertNull(ReelMatcher.youTubeBottomTabName("Music", null))
        assertNull(ReelMatcher.youTubeBottomTabName(null, null))
    }

    @Test
    fun `recognizes the youtube home feed list`() {
        assertTrue(
            ReelMatcher.isYouTubeHomeFeedList(
                "com.google.android.youtube:id/results",
                "com.google.android.youtube:id/view_pager"
            )
        )
        assertFalse(ReelMatcher.isYouTubeHomeFeedList("com.google.android.youtube:id/results", null))
        assertFalse(
            ReelMatcher.isYouTubeHomeFeedList(
                "com.google.android.youtube:id/reel_recycler",
                "com.google.android.youtube:id/view_pager"
            )
        )
    }

    @Test
    fun `instagram player matcher ignores facebook labels`() {
        assertFalse(ReelMatcher.isReelPlayerDescription("Reel"))
    }
}
