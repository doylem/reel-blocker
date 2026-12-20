package com.example.reelblocker

/**
 * Pure string-matching logic for the accessibility labels Instagram attaches to its UI.
 * Kept separate from [ReelBlockerService] (and free of any `android.*` framework types)
 * so it can run in a plain JVM unit test, without an emulator or Robolectric.
 */
object ReelMatcher {

    // Instagram calls Reels "Clips" internally in a lot of its own code/IDs, so we
    // match on both terms to be resilient to naming drift. Kept only as a fallback in
    // case a future Instagram build re-exposes resource IDs to the accessibility tree
    // (a real device capture confirmed it currently exposes none at all).
    private val REEL_VIEW_ID_KEYWORDS = listOf(
        "clips_tab",
        "clips_viewer",
        "clips_swipe",
        "clips_bottom_tab",
        "reel_viewer",
        "reels_tray",
        "reel_player"
    )

    /**
     * Matches: "Reel by shahin_doors. Double tap to play or pause."
     * Excludes: "Suggested Reel by Daily Brief Global, ..." (an inline Home-feed card,
     * not the immersive player) by requiring the description to *start* with "Reel by".
     */
    fun isReelPlayerDescription(desc: String): Boolean {
        return desc.startsWith("Reel by", ignoreCase = true) &&
            desc.contains("Double tap to play or pause", ignoreCase = true)
    }

    /** Fallback view-ID match, see [REEL_VIEW_ID_KEYWORDS]. */
    fun isReelViewId(viewId: String): Boolean {
        return REEL_VIEW_ID_KEYWORDS.any { viewId.contains(it, ignoreCase = true) }
    }

    /** Identifies Instagram's bottom-nav Home tab, by label or (fallback) view ID. */
    fun isHomeTabNode(description: String?, viewId: String?): Boolean {
        return (description != null && description.equals("Home", ignoreCase = true)) ||
            (viewId != null && viewId.contains("feed_tab", ignoreCase = true))
    }

    /**
     * The logo in the Home feed's top bar. Captured from a real device (Dec
     * 2026): `class=ImageView desc=Instagram Home Feed`, a sibling of the feed
     * RecyclerView inside the Home ViewPager page. The bottom-nav tabs never
     * report isSelected, so this header is how the service recognises the Home
     * feed. The header collapses when you scroll, but the node stays in the tree.
     */
    fun isHomeFeedHeader(description: String?): Boolean =
        description != null && description.equals("Instagram Home Feed", ignoreCase = true)

    // --- YouTube (com.google.android.youtube) --------------------------------
    // Captured with `uiautomator dump` on a device, Dec 2026, YouTube 21.50.522.
    // Unlike Instagram and Facebook, YouTube exposes resource IDs.

    /** One page (one Short) in the Shorts player's `reel_recycler`. */
    fun isYouTubeShortPage(viewId: String?): Boolean =
        viewId != null && viewId.endsWith(":id/reel_player_page_container")

    private val YT_SUBSCRIBE_REGEX = Regex("^Subscribe to (@.+?)\\.?$")

    /** "Subscribe to @FuncrazeXFusion." -> "@FuncrazeXFusion" (the Short's channel). */
    fun youTubeShortChannel(description: String?): String? =
        description?.let { YT_SUBSCRIBE_REGEX.find(it)?.groupValues?.get(1) }

    // --- Facebook (com.facebook.katana) --------------------------------------
    // Captured with `uiautomator dump` on a device, Dec 2026, Facebook
    // 591.0.0.12.56. Unlike Instagram, Facebook's bottom tabs do report
    // isSelected.

    private val FB_TAB_REGEX = Regex("^(.+?), tab \\d+ of \\d+")
    private val FB_REEL_AUTHOR_REGEX = Regex("^View (.+)'s reels$")

    /**
     * Name of a Facebook bottom-nav tab from its label, e.g. "Home" from
     * "Home, tab 1 of 6" or "Marketplace" from "Marketplace, tab 4 of 6, 1 new".
     */
    fun facebookTabName(description: String?): String? =
        description?.let { FB_TAB_REGEX.find(it)?.groupValues?.get(1) }

    fun isFacebookHomeTab(description: String?): Boolean = facebookTabName(description) == "Home"

    /**
     * The video node in Facebook's Reels player is a Button labelled just
     * "Reel", the same for every reel. Inline videos in the Home feed use the
     * same label, so the service only counts it when Home isn't the selected tab.
     */
    fun isFacebookReelVideo(description: String?): Boolean = description == "Reel"

    /** "View Capital Dance's reels" -> "Capital Dance" (the reel's author button). */
    fun facebookReelAuthor(description: String?): String? =
        description?.let { FB_REEL_AUTHOR_REGEX.find(it)?.groupValues?.get(1) }

    /**
     * Per-reel key for a Facebook reel: the item's caption (the label on the
     * "Reel" node's parent), or the author if there's no caption.
     *
     * Not both: on device, the author button loaded a moment after the
     * caption, so one reel briefly had two keys ("caption|" then
     * "caption|author"), which would count as a second reel and bounce you out
     * of the first one.
     */
    fun facebookReelKey(caption: String?, author: String?): String =
        "fb:" + (caption?.takeIf { it.isNotBlank() } ?: author.orEmpty())
}
