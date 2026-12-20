package com.example.reelblocker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.time.LocalDate

/**
 * Watches Instagram's and Facebook's screens (and only theirs — see
 * accessibility_service_config.xml). In each app:
 *
 * - the immersive Reels player allows one reel per visit; moving on to a
 *   second bounces you out ([ReelAllowance]);
 * - Home feed scrolling has a shrinking daily allowance, enforced with a
 *   full-screen modal ([FeedLimiter], [FeedModalOverlay]). Each app has its
 *   own budget.
 *
 * Neither app exposes resource IDs to the accessibility tree, so detection
 * keys off content descriptions captured from a real device (see
 * [ReelMatcher]). If an app update breaks detection, turn the tree dump on
 * (`adb shell am broadcast -a com.example.reelblocker.DEBUG_DUMP --ez on true`)
 * and read `adb logcat -s ReelBlockerDump:D`.
 */
class ReelBlockerService : AccessibilityService() {

    /**
     * The apps this service handles. Each has its own state and (if
     * [limitsFeed]) its own Home feed budget.
     */
    private enum class App(val pkg: String, val prefsName: String, val limitsFeed: Boolean) {
        // "feed_limit" predates Facebook support; kept so Instagram's stage survives the update.
        INSTAGRAM("com.instagram.android", "feed_limit", limitsFeed = true),
        FACEBOOK("com.facebook.katana", "feed_limit_facebook", limitsFeed = true),
        YOUTUBE("com.google.android.youtube", "feed_limit_youtube", limitsFeed = true);

        companion object {
            fun of(pkg: CharSequence?): App? = values().firstOrNull { it.pkg == pkg }
        }
    }

    /** Per-app runtime state. */
    private class AppState(val app: App, val limiter: FeedLimiter) {
        val reelAllowance = ReelAllowance(allowedReels = 1)
        var reelsPlayerVisible = false
        var onHomeFeed = false
        var lastScanTime = 0L
        var scanPending = false

        /**
         * Facebook and YouTube: the last bottom tab seen as selected. Facebook's
         * tab bar hides while you scroll, so this is remembered between scans
         * rather than re-read each time.
         */
        var selectedTab: String? = null
    }

    companion object {
        private const val TAG = "ReelBlocker"
        private const val DUMP_TAG = "ReelBlockerDump"
        private const val CLIP_TAG = "ReelBlockerClip"
        private const val FEED_TAG = "ReelBlockerFeed"

        private const val COOLDOWN_MS = 1_200L
        // Minimum gap between full-tree scans (what notificationTimeout used
        // to provide before it was set to 0 for accurate scroll deltas).
        private const val SCAN_INTERVAL_MS = 100L
        private const val BACK_RECHECK_MS = 250L
        private const val YOUTUBE_SHORT_KEY = "yt:short"

        // Compile-time default; debug builds can also flip it at runtime with
        //   adb shell am broadcast -a com.example.reelblocker.DEBUG_DUMP --ez on true
        private const val DEBUG_DUMP = false
        private const val DUMP_INTERVAL_MS = 2_000L

        // --- Home feed scroll limit ---
        private const val PREF_STAGE = "stage"
        private const val PREF_DATE = "date"
        private const val FOREGROUND_POLL_MS = 1_000L
        private const val HOME_DOUBLE_TAP_GAP_MS = 150L
        private const val TAB_REVEAL_WAIT_MS = 400L
        // After a modal's OK, ignore the feed while the app scrolls to the top
        // (soft) or closes (final), so that movement isn't measured.
        private const val AFTER_OK_GRACE_MS = 2_000L

        // Debug-only broadcasts (registered only in debuggable builds, and only
        // senders holding android.permission.DUMP — i.e. `adb shell` — can send
        // them). Optional extra `--es app instagram|facebook`; without it, the
        // stage actions apply to both apps.
        private const val ACTION_DEBUG_RESET = "com.example.reelblocker.DEBUG_RESET"
        private const val ACTION_DEBUG_SET_STAGE = "com.example.reelblocker.DEBUG_SET_STAGE"
        private const val ACTION_DEBUG_ROLL_DATE = "com.example.reelblocker.DEBUG_ROLL_DATE"
        private const val ACTION_DEBUG_DUMP = "com.example.reelblocker.DEBUG_DUMP"
    }

    private var lastActionTime = 0L
    private var lastDumpTime = 0L
    private var dumpEnabled = DEBUG_DUMP

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var states: Map<App, AppState>
    private lateinit var modal: FeedModalOverlay
    /** The app whose modal is on screen, if any. */
    private var modalOwner: AppState? = null
    private var debugReceiver: BroadcastReceiver? = null
    private var foregroundPollRunning = false
    private var feedPausedUntil = 0L

    // --- Auto link-field cleaner (Instagram only; unrelated to Reels) ---
    // IG's in-app browser "Copy Link" button injects fbclid (and IG's own
    // share flow adds utm_id) onto the URL, which overflows the Stories
    // link-sticker character limit. A clipboard-listener approach was tried
    // first and confirmed dead on this device: background/unfocused apps
    // don't get clipboard-change callbacks at all (real device capture,
    // zero events). Instead, this watches Instagram's own text fields via
    // TYPE_VIEW_TEXT_CHANGED and rewrites the field's content in place via
    // ACTION_SET_TEXT the instant a URL with tracker params lands in it —
    // confirmed via a real capture that the Stories link-sticker EditText
    // holds the full pasted URL (including fbclid/utm_id) as event.text.
    private fun onTextChanged(event: AccessibilityEvent) {
        val node = event.source ?: return
        try {
            if (!node.isEditable) return

            val text = node.text?.toString() ?: return
            Log.d(CLIP_TAG, "text changed in editable field: $text")

            val cleaned = UrlCleaner.cleanText(text)
            if (cleaned == text) return // nothing to strip

            Log.d(CLIP_TAG, "rewriting field to: $cleaned")
            val arguments = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    cleaned
                )
            }
            val success = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            Log.d(CLIP_TAG, "ACTION_SET_TEXT success=$success")
            if (success) {
                Toast.makeText(this, "Removed tracking params from link", Toast.LENGTH_SHORT).show()
            }
        } finally {
            node.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val app = App.of(event.packageName) ?: return
        val state = states.getValue(app)

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            if (app == App.INSTAGRAM) onTextChanged(event)
            return
        }

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return

        if (state.limiter.ensureToday()) {
            Log.d(FEED_TAG, "${app.name}: new day — stage reset to 0")
        }

        // Nothing to do under a modal, and skipping the tree walks keeps the
        // main thread free so the OK button responds instantly.
        if (modal.isShowing) return

        // notificationTimeout is 0 so every scroll event (and its scrollDeltaY)
        // arrives; otherwise the system drops intermediate events and the feed
        // distance undercounts. The full-tree scan is rate-limited here
        // instead, with a trailing scan so the last change in a burst is never
        // missed.
        val now = System.currentTimeMillis()
        val sinceScan = now - state.lastScanTime
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || sinceScan >= SCAN_INTERVAL_MS) {
            scanNow(state)
        } else if (!state.scanPending) {
            state.scanPending = true
            handler.postDelayed({
                state.scanPending = false
                scanNow(state)
            }, SCAN_INTERVAL_MS - sinceScan)
        }

        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            val root = findAppRoot(app) ?: return
            try {
                when {
                    state.reelsPlayerVisible -> onPlayerScrolled(state, event, root)
                    app.limitsFeed -> onFeedEvent(state, event, root)
                }
            } finally {
                root.recycle()
            }
        }
    }

    // --- Reels player: one reel at a time ---------------------------------------

    /** A scroll while the Reels player is up: swiping to the next reel moves the pager. */
    private fun onPlayerScrolled(state: AppState, event: AccessibilityEvent, root: AccessibilityNodeInfo) {
        val source = event.source ?: return
        val listBounds = Rect()
        try {
            source.getBoundsInScreen(listBounds)
        } finally {
            source.recycle()
        }
        val windowBounds = Rect().also { root.getBoundsInScreen(it) }
        val deltaY = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else 0
        Log.d(
            TAG,
            "${state.app.name}: player scroll dy=$deltaY from=${event.fromIndex} to=${event.toIndex} " +
                "list=${listBounds.height()} window=${windowBounds.height()}"
        )
        if (state.reelAllowance.onPlayerScrolled(deltaY, listBounds.height(), windowBounds.height())) {
            bounceOutOfReels(state, root, "pager moved to another reel")
        }
    }

    /** Leave the Reels player, rate-limited so a slow transition isn't hit twice. */
    private fun bounceOutOfReels(state: AppState, root: AccessibilityNodeInfo, why: String) {
        val now = System.currentTimeMillis()
        if (now - lastActionTime < COOLDOWN_MS) return
        lastActionTime = now
        Log.d(TAG, "${state.app.name}: second reel ($why) — bouncing out")
        goHomeOrBack(state, root)
    }

    /** What one full-tree walk found. */
    private class ScanResult {
        val playerKeys = HashSet<String>()
        /** Facebook and YouTube: the selected bottom tab, if the tab bar is in the tree. */
        var selectedTab: String? = null
    }

    /** Full-tree pass: optional debug dump, then the one-reel check. */
    private fun scanNow(state: AppState) {
        state.lastScanTime = System.currentTimeMillis()
        val root = findAppRoot(state.app) ?: return
        try {
            if (dumpEnabled) {
                val now = System.currentTimeMillis()
                if (now - lastDumpTime > DUMP_INTERVAL_MS) {
                    lastDumpTime = now
                    Log.d(DUMP_TAG, "===== DUMP START (${state.app.name}) =====")
                    dumpTree(root)
                    Log.d(DUMP_TAG, "===== DUMP END =====")
                }
            }

            val result = ScanResult()
            scanTree(state.app, root, result, windowHeight(root))

            if (result.selectedTab != null && result.selectedTab != state.selectedTab) {
                Log.d(TAG, "${state.app.name}: selected tab ${result.selectedTab}")
                state.selectedTab = result.selectedTab
            }
            // Facebook labels inline Home-feed videos "Reel" too. Those are
            // feed content, measured by the scroll limit, not the player.
            if (state.app == App.FACEBOOK && state.selectedTab == "Home") result.playerKeys.clear()

            val keys = result.playerKeys
            state.reelsPlayerVisible = keys.isNotEmpty()
            val allowance = state.reelAllowance
            val seenBefore = allowance.reelsSeen
            val bounce = allowance.onScan(keys, System.currentTimeMillis())
            if (allowance.reelsSeen != seenBefore && allowance.reelsSeen > 0) {
                Log.d(TAG, "${state.app.name}: Reels player: ${allowance.reelsSeen} reel(s) seen, latest=$keys")
            }
            if (bounce) bounceOutOfReels(state, root, "new reel on screen")
        } finally {
            root.recycle()
        }
    }

    private fun windowHeight(root: AccessibilityNodeInfo): Int =
        Rect().also { root.getBoundsInScreen(it) }.height()

    /**
     * Walks the tree collecting the keys of Reels player nodes that are visible
     * to the user and fill enough of the screen to count as being watched
     * ([ReelAllowance.fillsEnoughOfScreen]). Mid-swipe, both reels pass that
     * bar around the halfway point; a small nudge that shows the next reel's
     * edge doesn't (that bounced you out in on-device testing). For Facebook
     * it also records the selected bottom tab.
     */
    private fun scanTree(
        app: App,
        node: AccessibilityNodeInfo,
        out: ScanResult,
        windowHeightPx: Int,
        depth: Int = 0,
    ) {
        if (depth > 50) return // guard against pathologically deep trees

        val desc = node.contentDescription?.toString()
        if (desc != null && desc.contains("reel", ignoreCase = true)) {
            Log.d(
                DUMP_TAG,
                "NEAR-MISS ${app.name} candidate desc=\"$desc\" visible=${node.isVisibleToUser}"
            )
        }

        // Every player match is gated on isVisibleToUser: both apps keep the
        // Reels tab's page alive in the tree, off-screen, after you leave it.
        // Without the gate it's detected forever (the redirect loop that was
        // hit and fixed once on Instagram).
        when (app) {
            App.INSTAGRAM -> {
                if (desc != null && ReelMatcher.isReelPlayerDescription(desc) && node.isVisibleToUser &&
                    fillsEnough(node, windowHeightPx)
                ) {
                    out.playerKeys.add(desc)
                }
            }
            App.FACEBOOK -> {
                if (node.isSelected) ReelMatcher.facebookTabName(desc)?.let { out.selectedTab = it }
                if (ReelMatcher.isFacebookReelVideo(desc) && node.isVisibleToUser &&
                    fillsEnough(node, windowHeightPx)
                ) {
                    out.playerKeys.add(facebookReelKey(node))
                }
            }
            App.YOUTUBE -> {
                if (node.isSelected) {
                    ReelMatcher.youTubeBottomTabName(desc, node.viewIdResourceName)?.let { out.selectedTab = it }
                }
                // One fixed key: it only says "the Shorts player is up". Moving to
                // another Short is caught by the pager scroll check instead
                // (see ReelMatcher.isYouTubeShortPage for why).
                if (ReelMatcher.isYouTubeShortPage(node.viewIdResourceName) && node.isVisibleToUser &&
                    fillsEnough(node, windowHeightPx)
                ) {
                    out.playerKeys.add(YOUTUBE_SHORT_KEY)
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            scanTree(app, child, out, windowHeightPx, depth + 1)
            child.recycle()
        }
    }

    private fun fillsEnough(node: AccessibilityNodeInfo, windowHeightPx: Int): Boolean {
        val r = Rect().also { node.getBoundsInScreen(it) }
        return ReelAllowance.fillsEnoughOfScreen(r.height(), windowHeightPx)
    }

    /**
     * Key for a Facebook "Reel" node: its parent item's label is the caption,
     * and the item also holds a "View <author>'s reels" button.
     */
    private fun facebookReelKey(reelNode: AccessibilityNodeInfo): String {
        val item = reelNode.parent ?: return ReelMatcher.facebookReelKey(null, null)
        try {
            val caption = item.contentDescription?.toString()
            return ReelMatcher.facebookReelKey(caption, findFacebookAuthor(item, 0))
        } finally {
            item.recycle()
        }
    }

    private fun findFacebookAuthor(node: AccessibilityNodeInfo, depth: Int): String? {
        ReelMatcher.facebookReelAuthor(node.contentDescription?.toString())?.let { return it }
        if (depth >= 12) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFacebookAuthor(child, depth + 1)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    /**
     * The app's root node. Usually [rootInActiveWindow], but while our own
     * modal overlay is focused that's our window, so fall back to scanning the
     * window list for the app's application window.
     */
    private fun findAppRoot(app: App): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null) {
            if (active.packageName == app.pkg) return active
            active.recycle()
        }
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = window.root ?: continue
            if (r.packageName == app.pkg) return r
            r.recycle()
        }
        return null
    }

    // --- Home feed scroll limit -------------------------------------------------

    /**
     * Only TYPE_VIEW_SCROLLED matters here. It counts if the scrolled list is
     * the app's Home feed and is tall (so not a stories tray). Nothing in the
     * feed's content is inspected.
     */
    private fun onFeedEvent(state: AppState, event: AccessibilityEvent, root: AccessibilityNodeInfo) {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (modal.isShowing) return
        if (System.currentTimeMillis() < feedPausedUntil) return

        val source = event.source ?: return
        val listBounds = Rect()
        val isHome: Boolean
        try {
            isHome = when (state.app) {
                // The Home tab's `results` list, on screen, with Home selected.
                // Keeps out the Subscriptions/You tabs and the watch page.
                App.YOUTUBE -> source.isVisibleToUser && state.selectedTab == "Home" &&
                    isYouTubeHomeFeedList(source)
                App.INSTAGRAM -> isInstagramHomeFeedList(source)
                // The feed list itself must be on screen (the other tabs' pages
                // stay in the tree off-screen) and Home the selected tab, which
                // keeps Marketplace, Reels etc. out.
                App.FACEBOOK -> source.isVisibleToUser && state.selectedTab == "Home"
            }
            source.getBoundsInScreen(listBounds)
        } finally {
            source.recycle()
        }
        if (isHome != state.onHomeFeed) {
            state.onHomeFeed = isHome
            Log.d(
                FEED_TAG,
                "${state.app.name}: " +
                    if (isHome) "home feed detected (stage ${state.limiter.stage})" else "left home feed"
            )
        }
        if (!isHome) return
        val windowBounds = Rect().also { root.getBoundsInScreen(it) }
        if (!FeedLimiter.isMainFeedList(listBounds.height(), windowBounds.height())) return

        val deltaY = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else 0
        val sample = FeedLimiter.ScrollSample(deltaY = deltaY, viewportPx = listBounds.height())
        Log.d(
            FEED_TAG,
            "${state.app.name}: feed scroll dy=$deltaY scrollY=${event.scrollY} from=${event.fromIndex} " +
                "to=${event.toIndex} items=${event.itemCount} viewport=${listBounds.height()}"
        )
        handleDecision(state, state.limiter.onHomeFeedScrolled(sample))
        ensureForegroundPoll()
    }

    private fun handleDecision(state: AppState, decision: FeedLimiter.Decision) {
        when (decision) {
            is FeedLimiter.Decision.None -> Unit
            is FeedLimiter.Decision.Progress -> Log.d(
                FEED_TAG,
                "%s: scrolled %.1f/%.1f screens (stage %d)".format(
                    state.app.name, decision.screens, decision.allowance, state.limiter.stage
                )
            )
            is FeedLimiter.Decision.Show -> showModal(state, decision.modal)
        }
    }

    private fun showModal(state: AppState, kind: FeedLimiter.Modal) {
        Log.d(FEED_TAG, "${state.app.name}: modal shown: $kind (stage ${state.limiter.stage})")
        modalOwner = state
        modal.show(kind) { onModalOk() }
        ensureForegroundPoll()
    }

    private fun onModalOk() {
        val state = modalOwner ?: return
        val kind = state.limiter.onModalOk() ?: return
        modalOwner = null
        modal.dismiss()
        feedPausedUntil = System.currentTimeMillis() + AFTER_OK_GRACE_MS
        when (kind) {
            FeedLimiter.Modal.SOFT -> {
                Log.d(FEED_TAG, "${state.app.name}: OK (soft): double-tapping Home, stage now ${state.limiter.stage}")
                // Posted, so the overlay is gone before the (slower) tree walk.
                // Both apps treat a second tap on Home as scroll to top.
                handler.post { doubleTapHome(state.app, revealIfHidden = true) }
            }
            FeedLimiter.Modal.FINAL -> {
                Log.d(FEED_TAG, "${state.app.name}: OK (final): going to Android home screen")
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
    }

    /**
     * Taps the Home tab twice, [HOME_DOUBLE_TAP_GAP_MS] apart. Facebook takes
     * its tab bar out of the tree entirely while you're scrolled down (seen on
     * device), so if there's no Home tab, nudge the feed back one step, which
     * makes the bar reappear, and try once more.
     */
    private fun doubleTapHome(app: App, revealIfHidden: Boolean) {
        if (tapHomeTab(app)) {
            handler.postDelayed({ tapHomeTab(app) }, HOME_DOUBLE_TAP_GAP_MS)
            return
        }
        if (!revealIfHidden) {
            Log.d(FEED_TAG, "${app.name}: no Home tab to tap")
            return
        }
        Log.d(FEED_TAG, "${app.name}: Home tab hidden — scrolling back to reveal it")
        scrollFeedBack(app)
        handler.postDelayed({ doubleTapHome(app, revealIfHidden = false) }, TAB_REVEAL_WAIT_MS)
    }

    /** Clicks the app's Home tab. Returns false if it isn't in the tree. */
    private fun tapHomeTab(app: App): Boolean {
        val root = findAppRoot(app) ?: return false
        try {
            val home = findHomeTabNode(app, root) ?: return false
            home.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            home.recycle()
            return true
        } finally {
            root.recycle()
        }
    }

    /** One ACTION_SCROLL_BACKWARD on the feed: the deepest visible scrollable list at least half the window tall. */
    private fun scrollFeedBack(app: App) {
        val root = findAppRoot(app) ?: return
        try {
            val list = findDeepestTallScrollable(root, windowHeight(root), 0) ?: return
            list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            list.recycle()
        } finally {
            root.recycle()
        }
    }

    private fun findDeepestTallScrollable(
        node: AccessibilityNodeInfo,
        windowHeightPx: Int,
        depth: Int,
    ): AccessibilityNodeInfo? {
        if (depth > 50) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findDeepestTallScrollable(child, windowHeightPx, depth + 1)
            child.recycle()
            if (found != null) return found
        }
        if (node.isScrollable && node.isVisibleToUser) {
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (FeedLimiter.isMainFeedList(r.height(), windowHeightPx)) return AccessibilityNodeInfo.obtain(node)
        }
        return null
    }

    /** YouTube: true if [list] is the Home tab's `results` feed (see [ReelMatcher.isYouTubeHomeFeedList]). */
    private fun isYouTubeHomeFeedList(list: AccessibilityNodeInfo): Boolean {
        val parent = list.parent ?: return false
        try {
            return ReelMatcher.isYouTubeHomeFeedList(list.viewIdResourceName, parent.viewIdResourceName)
        } finally {
            parent.recycle()
        }
    }

    /**
     * Instagram: true if [list] (the source of a scroll event) is the Home
     * feed: its parent is the Home ViewPager page, which must be visible to the
     * user (Instagram keeps the other tabs' pages in the tree off-screen), and
     * that page also holds the "Instagram Home Feed" top-bar logo. Instagram's
     * bottom-nav tabs never report isSelected, so the tab bar can't be used.
     */
    private fun isInstagramHomeFeedList(list: AccessibilityNodeInfo): Boolean {
        val page = list.parent ?: return false
        try {
            if (!page.isVisibleToUser) return false
            return containsInstagramHomeFeedHeader(page, 0)
        } finally {
            page.recycle()
        }
    }

    private fun containsInstagramHomeFeedHeader(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (ReelMatcher.isHomeFeedHeader(node.contentDescription?.toString())) return true
        if (depth >= 2) return false
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            // Don't descend into the feed list itself; the header is a sibling.
            val hit = !child.isScrollable && containsInstagramHomeFeedHeader(child, depth + 1)
            child.recycle()
            if (hit) return true
        }
        return false
    }

    /**
     * While a modal is up or a scroll session is in progress, check once a
     * second whether that app is still on screen; if not, reset its session
     * and drop the modal. (The service only receives these apps' own events,
     * so it never sees the launcher come forward — polling the window list is
     * the way to notice.)
     */
    private fun ensureForegroundPoll() {
        if (foregroundPollRunning) return
        if (!needsForegroundWatch()) return
        foregroundPollRunning = true
        handler.postDelayed(foregroundPoll, FOREGROUND_POLL_MS)
    }

    private fun needsForegroundWatch(): Boolean =
        modal.isShowing || states.values.any { it.limiter.hasSession }

    private val foregroundPoll = object : Runnable {
        override fun run() {
            if (!needsForegroundWatch()) {
                foregroundPollRunning = false
                return
            }
            val onScreen = appsOnScreen() ?: run {
                handler.postDelayed(this, FOREGROUND_POLL_MS) // can't tell; don't reset spuriously
                return
            }
            for (state in states.values) {
                val ownsModal = modalOwner === state
                if (!ownsModal && !state.limiter.hasSession) continue
                if (state.app in onScreen) continue
                val dropped = state.limiter.onAppLeft()
                if (ownsModal) {
                    modalOwner = null
                    modal.dismiss()
                }
                Log.d(
                    FEED_TAG,
                    "${state.app.name} left foreground — session reset" +
                        (dropped?.let { ", dropped $it modal, stage now ${state.limiter.stage}" } ?: "")
                )
            }
            if (needsForegroundWatch()) {
                handler.postDelayed(this, FOREGROUND_POLL_MS)
            } else {
                foregroundPollRunning = false
            }
        }
    }

    /** Which handled apps have an application window on screen, or null if the window list is unavailable. */
    private fun appsOnScreen(): Set<App>? {
        val list = windows
        if (list.isEmpty()) return null
        val found = HashSet<App>()
        for (window in list) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = window.root ?: continue
            App.of(r.packageName)?.let { found.add(it) }
            r.recycle()
        }
        return found
    }

    private fun applyDebugIntent(intent: Intent) {
        if (intent.action == ACTION_DEBUG_DUMP) {
            dumpEnabled = intent.getBooleanExtra("on", true)
            Log.d(FEED_TAG, "debug: tree dump ${if (dumpEnabled) "on" else "off"}")
            return
        }
        val only = intent.getStringExtra("app")?.let { name ->
            App.values().firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
        for (state in states.values) {
            if (only != null && state.app != only) continue
            when (intent.action) {
                ACTION_DEBUG_RESET -> state.limiter.debugSetStage(0)
                ACTION_DEBUG_SET_STAGE -> state.limiter.debugSetStage(intent.getIntExtra("stage", 0))
                ACTION_DEBUG_ROLL_DATE -> state.limiter.debugRollDate()
                else -> return
            }
            Log.d(FEED_TAG, "debug: ${intent.action} -> ${state.app.name} stage ${state.limiter.stage}")
        }
    }

    /** Logs every node's class name, view ID, and content description/text. */
    private fun dumpTree(node: AccessibilityNodeInfo, depth: Int = 0) {
        if (depth > 60) return
        val indent = "  ".repeat(depth)
        val id = node.viewIdResourceName ?: "-"
        val cls = node.className ?: "-"
        val desc = node.contentDescription ?: "-"
        val text = node.text ?: "-"
        val r = Rect().also { node.getBoundsInScreen(it) }
        Log.d(
            DUMP_TAG,
            "$indent[$depth] class=$cls id=$id desc=$desc text=$text " +
                "vis=${node.isVisibleToUser} sel=${node.isSelected} scroll=${node.isScrollable} " +
                "bounds=${r.toShortString()}"
        )

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            dumpTree(child, depth + 1)
            child.recycle()
        }
    }

    /**
     * Prefer tapping the Home tab (keeps the app open) when the bottom nav is
     * on screen, e.g. on the Reels tab. Otherwise (a reel opened full screen,
     * e.g. from DMs) use system Back, which returns to where it came from.
     */
    private fun goHomeOrBack(state: AppState, root: AccessibilityNodeInfo) {
        val homeNode = findHomeTabNode(state.app, root)
        if (homeNode != null && homeNode.isVisibleToUser) {
            homeNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            homeNode.recycle()
            return
        }
        homeNode?.recycle()
        // Back is only safe while the player is really still up: if it has
        // already closed (or you pressed Back yourself at the same moment), a
        // second Back from the Home feed exits the app. That happened in
        // on-device testing, so re-check on a fresh tree first.
        handler.postDelayed({
            val fresh = findAppRoot(state.app) ?: return@postDelayed
            try {
                val result = ScanResult()
                scanTree(state.app, fresh, result, windowHeight(fresh))
                if (result.playerKeys.isNotEmpty()) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else {
                    Log.d(TAG, "${state.app.name}: player already gone — skipping Back")
                }
            } finally {
                fresh.recycle()
            }
        }, BACK_RECHECK_MS)
    }

    private fun findHomeTabNode(app: App, node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 50) return null

        val desc = node.contentDescription?.toString()
        val isHome = when (app) {
            App.INSTAGRAM -> ReelMatcher.isHomeTabNode(desc, node.viewIdResourceName)
            App.FACEBOOK -> ReelMatcher.isFacebookHomeTab(desc)
            App.YOUTUBE -> ReelMatcher.youTubeBottomTabName(desc, node.viewIdResourceName) == "Home"
        }
        if (isHome && node.isClickable) return AccessibilityNodeInfo.obtain(node)

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findHomeTabNode(app, child, depth + 1)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {}

    override fun onCreate() {
        super.onCreate()
        states = App.values().associateWith { app ->
            val prefs = getSharedPreferences(app.prefsName, Context.MODE_PRIVATE)
            val store = object : FeedLimiter.Store {
                override var stage: Int
                    get() = prefs.getInt(PREF_STAGE, 0)
                    set(value) { prefs.edit().putInt(PREF_STAGE, value).apply() }
                override var date: String?
                    get() = prefs.getString(PREF_DATE, null)
                    set(value) { prefs.edit().putString(PREF_DATE, value).apply() }
            }
            AppState(app, FeedLimiter(store) { LocalDate.now().toString() })
        }
        modal = FeedModalOverlay(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Reel Blocker service connected")
        for (state in states.values) {
            state.limiter.ensureToday()
            Log.d(FEED_TAG, "${state.app.name}: feed limit stage ${state.limiter.stage}")
        }
        registerDebugReceiver()
    }

    private fun registerDebugReceiver() {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        if (debugReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = applyDebugIntent(intent)
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_DEBUG_RESET)
            addAction(ACTION_DEBUG_SET_STAGE)
            addAction(ACTION_DEBUG_ROLL_DATE)
            addAction(ACTION_DEBUG_DUMP)
        }
        // Exported so `adb shell am broadcast` reaches it, but gated on the DUMP
        // permission, which the shell user has and normal apps can't get.
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter, android.Manifest.permission.DUMP, null)
        }
        debugReceiver = receiver
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        debugReceiver?.let { unregisterReceiver(it) }
        debugReceiver = null
        modal.dismiss()
        super.onDestroy()
    }
}
