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
 * Watches Instagram's screen (and ONLY Instagram's — see accessibility_service_config.xml)
 * for the accessibility label Instagram attaches to the immersive Reels player
 * (e.g. "Reel by someuser. Double tap to play or pause."), and switches back to
 * the Home tab whenever it spots one.
 *
 * NOTE: this was confirmed against a real device capture — Instagram does not
 * expose resource IDs (viewIdResourceName) to the accessibility tree at all, so
 * detection deliberately keys off content-description text instead. If this
 * stops working after an Instagram update, capture a fresh `adb logcat -s
 * ReelBlockerDump:D` dump (flip DEBUG_DUMP to true below) while Reels is open,
 * find the new label pattern, and update [ReelMatcher.isReelPlayerDescription].
 */
class ReelBlockerService : AccessibilityService() {

    companion object {
        private const val TAG = "ReelBlocker"
        private const val DUMP_TAG = "ReelBlockerDump"
        private const val CLIP_TAG = "ReelBlockerClip"
        private const val FEED_TAG = "ReelBlockerFeed"
        private const val INSTAGRAM_PACKAGE = "com.instagram.android"

        private const val COOLDOWN_MS = 1_200L
        // Minimum gap between full-tree Reels scans (what notificationTimeout
        // used to provide before it was set to 0 for accurate scroll deltas).
        private const val SCAN_INTERVAL_MS = 100L
        private const val BACK_RECHECK_MS = 250L

        // Confirmed via a real adb logcat capture: Instagram does NOT expose
        // viewIdResourceName to the accessibility tree at all (every node came
        // back null). Detection instead keys off the accessibility label
        // Instagram attaches to the immersive Reels player for screen-reader
        // users — see ReelMatcher.isReelPlayerDescription().
        // Compile-time default; debug builds can also flip it at runtime with
        //   adb shell am broadcast -a com.example.reelblocker.DEBUG_DUMP --ez on true
        private const val DEBUG_DUMP = false
        private const val DUMP_INTERVAL_MS = 2_000L

        // --- Home feed scroll limit ---
        private const val PREFS = "feed_limit"
        private const val PREF_STAGE = "stage"
        private const val PREF_DATE = "date"
        private const val FOREGROUND_POLL_MS = 1_000L
        private const val HOME_DOUBLE_TAP_GAP_MS = 150L
        // After a soft OK, ignore the feed while Instagram scrolls to the top and
        // refreshes, so that jump isn't measured against the new allowance.
        private const val AFTER_OK_GRACE_MS = 2_000L

        // Debug-only broadcasts (registered only in debuggable builds, and only
        // senders holding android.permission.DUMP — i.e. `adb shell` — can send them).
        private const val ACTION_DEBUG_RESET = "com.example.reelblocker.DEBUG_RESET"
        private const val ACTION_DEBUG_SET_STAGE = "com.example.reelblocker.DEBUG_SET_STAGE"
        private const val ACTION_DEBUG_ROLL_DATE = "com.example.reelblocker.DEBUG_ROLL_DATE"
        private const val ACTION_DEBUG_DUMP = "com.example.reelblocker.DEBUG_DUMP"
    }

    private var lastActionTime = 0L
    private var lastDumpTime = 0L
    private var dumpEnabled = DEBUG_DUMP

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var limiter: FeedLimiter
    private lateinit var modal: FeedModalOverlay
    private var debugReceiver: BroadcastReceiver? = null
    private var foregroundPollRunning = false
    private var feedPausedUntil = 0L
    private var lastScanTime = 0L
    private var scanPending = false
    private var reelsPlayerVisible = false
    private val reelAllowance = ReelAllowance(allowedReels = 1)
    private var onHomeFeed = false

    // --- Auto link-field cleaner (unrelated to Reels detection above) ---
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
        if (event.packageName != INSTAGRAM_PACKAGE) return

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            onTextChanged(event)
            return
        }

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return

        if (limiter.ensureToday()) {
            Log.d(FEED_TAG, "new day — stage reset to 0")
        }

        // Nothing to do under a modal, and skipping the tree walks keeps the
        // main thread free so the OK button responds instantly.
        if (modal.isShowing) return

        // notificationTimeout is 0 so every scroll event (and its scrollDeltaY)
        // arrives; otherwise the system drops intermediate events and the feed
        // distance undercounts. The full-tree Reels scan is rate-limited here
        // instead, with a trailing scan so the last change in a burst is never
        // missed.
        val now = System.currentTimeMillis()
        val sinceScan = now - lastScanTime
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || sinceScan >= SCAN_INTERVAL_MS) {
            scanNow()
        } else if (!scanPending) {
            scanPending = true
            handler.postDelayed({
                scanPending = false
                scanNow()
            }, SCAN_INTERVAL_MS - sinceScan)
        }

        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            val root = findInstagramRoot() ?: return
            try {
                if (reelsPlayerVisible) onPlayerScrolled(event, root) else onFeedEvent(event, root)
            } finally {
                root.recycle()
            }
        }
    }

    /** A scroll while the Reels player is up: swiping to the next reel moves the pager. */
    private fun onPlayerScrolled(event: AccessibilityEvent, root: AccessibilityNodeInfo) {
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
            "player scroll dy=$deltaY from=${event.fromIndex} to=${event.toIndex} " +
                "list=${listBounds.height()} window=${windowBounds.height()}"
        )
        if (reelAllowance.onPlayerScrolled(deltaY, listBounds.height(), windowBounds.height())) {
            bounceOutOfReels(root, "pager moved to another reel")
        }
    }

    /** Leave the Reels player, rate-limited so a slow transition isn't hit twice. */
    private fun bounceOutOfReels(root: AccessibilityNodeInfo, why: String) {
        val now = System.currentTimeMillis()
        if (now - lastActionTime < COOLDOWN_MS) return
        lastActionTime = now
        Log.d(TAG, "Second reel ($why) — bouncing out")
        goHomeOrBack(root)
    }

    /** Full-tree pass: optional debug dump, then the Reels tab redirect. */
    private fun scanNow() {
        lastScanTime = System.currentTimeMillis()
        val root = findInstagramRoot() ?: return
        try {
            if (dumpEnabled) {
                val now = System.currentTimeMillis()
                if (now - lastDumpTime > DUMP_INTERVAL_MS) {
                    lastDumpTime = now
                    Log.d(DUMP_TAG, "===== DUMP START =====")
                    dumpTree(root)
                    Log.d(DUMP_TAG, "===== DUMP END =====")
                }
            }

            val keys = HashSet<String>()
            collectReelPlayerKeys(root, keys, windowHeight(root))
            reelsPlayerVisible = keys.isNotEmpty()

            val seenBefore = reelAllowance.reelsSeen
            val bounce = reelAllowance.onScan(keys, System.currentTimeMillis())
            if (reelAllowance.reelsSeen != seenBefore && reelAllowance.reelsSeen > 0) {
                Log.d(TAG, "Reels player: ${reelAllowance.reelsSeen} reel(s) seen, latest=$keys")
            }
            if (bounce) bounceOutOfReels(root, "new label on screen")
        } finally {
            root.recycle()
        }
    }

    /**
     * Instagram's root node. Usually [rootInActiveWindow], but while our own
     * modal overlay is focused that's our window, so fall back to scanning
     * the window list for Instagram's application window.
     */
    private fun findInstagramRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null) {
            if (active.packageName == INSTAGRAM_PACKAGE) return active
            active.recycle()
        }
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = window.root ?: continue
            if (r.packageName == INSTAGRAM_PACKAGE) return r
            r.recycle()
        }
        return null
    }

    // --- Home feed scroll limit -------------------------------------------------

    /**
     * Only TYPE_VIEW_SCROLLED matters here. It counts if the scrolled list is the
     * Home feed (see [isHomeFeedList]) and is tall, so not the stories tray.
     * Nothing in the feed's content is inspected.
     */
    private fun onFeedEvent(event: AccessibilityEvent, root: AccessibilityNodeInfo) {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        if (modal.isShowing) return
        if (System.currentTimeMillis() < feedPausedUntil) return

        val source = event.source ?: return
        val listBounds = Rect()
        val isHome: Boolean
        try {
            isHome = isHomeFeedList(source)
            source.getBoundsInScreen(listBounds)
        } finally {
            source.recycle()
        }
        if (isHome != onHomeFeed) {
            onHomeFeed = isHome
            Log.d(FEED_TAG, if (isHome) "home feed detected (stage ${limiter.stage})" else "left home feed")
        }
        if (!isHome) return
        val windowBounds = Rect().also { root.getBoundsInScreen(it) }
        if (!FeedLimiter.isMainFeedList(listBounds.height(), windowBounds.height())) return

        val deltaY = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else 0
        val sample = FeedLimiter.ScrollSample(deltaY = deltaY, viewportPx = listBounds.height())
        Log.d(
            FEED_TAG,
            "feed scroll dy=$deltaY scrollY=${event.scrollY} from=${event.fromIndex} " +
                "to=${event.toIndex} items=${event.itemCount} viewport=${listBounds.height()}"
        )
        handleDecision(limiter.onHomeFeedScrolled(sample))
        ensureForegroundPoll()
    }

    private fun handleDecision(decision: FeedLimiter.Decision) {
        when (decision) {
            is FeedLimiter.Decision.None -> Unit
            is FeedLimiter.Decision.Progress -> Log.d(
                FEED_TAG,
                "scrolled %.1f/%.1f screens (stage %d)".format(
                    decision.screens, decision.allowance, limiter.stage
                )
            )
            is FeedLimiter.Decision.Show -> showModal(decision.modal)
        }
    }

    private fun showModal(kind: FeedLimiter.Modal) {
        Log.d(FEED_TAG, "modal shown: $kind (stage ${limiter.stage})")
        modal.show(kind) { onModalOk() }
        ensureForegroundPoll()
    }

    private fun onModalOk() {
        val kind = limiter.onModalOk() ?: return
        modal.dismiss()
        when (kind) {
            FeedLimiter.Modal.SOFT -> {
                Log.d(FEED_TAG, "OK (soft): double-tapping Home, stage now ${limiter.stage}")
                feedPausedUntil = System.currentTimeMillis() + AFTER_OK_GRACE_MS
                // Posted, so the overlay is gone before the (slower) tree walk.
                handler.post { tapHomeTab() }
                handler.postDelayed({ tapHomeTab() }, HOME_DOUBLE_TAP_GAP_MS)
            }
            FeedLimiter.Modal.FINAL -> {
                Log.d(FEED_TAG, "OK (final): going to Android home screen")
                // Instagram keeps scrolling for a moment while it closes; without
                // this pause that re-opened the final modal over the home screen.
                feedPausedUntil = System.currentTimeMillis() + AFTER_OK_GRACE_MS
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
    }

    private fun tapHomeTab() {
        val root = findInstagramRoot() ?: return
        try {
            val home = findHomeTabNode(root) ?: return
            home.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            home.recycle()
        } finally {
            root.recycle()
        }
    }

    /**
     * True if [list] (the source of a scroll event) is the Home feed: its parent
     * is the Home ViewPager page, which must be visible to the user (Instagram
     * keeps the other tabs' pages in the tree off-screen), and that page also
     * holds the "Instagram Home Feed" top-bar logo. Instagram's bottom-nav tabs
     * never report isSelected, so the tab bar can't be used for this.
     */
    private fun isHomeFeedList(list: AccessibilityNodeInfo): Boolean {
        val page = list.parent ?: return false
        try {
            if (!page.isVisibleToUser) return false
            return containsHomeFeedHeader(page, 0)
        } finally {
            page.recycle()
        }
    }

    private fun containsHomeFeedHeader(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (ReelMatcher.isHomeFeedHeader(node.contentDescription?.toString())) return true
        if (depth >= 2) return false
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            // Don't descend into the feed list itself; the header is a sibling.
            val hit = !child.isScrollable && containsHomeFeedHeader(child, depth + 1)
            child.recycle()
            if (hit) return true
        }
        return false
    }

    /**
     * While a modal is up or a scroll session is in progress, check once a second
     * whether Instagram is still on screen; if not, reset the session and drop
     * the modal. (The service only receives Instagram's own events, so it never
     * sees the launcher come forward — polling the window list is the way to
     * notice.)
     */
    private fun ensureForegroundPoll() {
        if (foregroundPollRunning) return
        if (!modal.isShowing && !limiter.hasSession) return
        foregroundPollRunning = true
        handler.postDelayed(foregroundPoll, FOREGROUND_POLL_MS)
    }

    private val foregroundPoll = object : Runnable {
        override fun run() {
            if (!modal.isShowing && !limiter.hasSession) {
                foregroundPollRunning = false
                return
            }
            if (isInstagramOnScreen()) {
                handler.postDelayed(this, FOREGROUND_POLL_MS)
                return
            }
            foregroundPollRunning = false
            val dropped = limiter.onInstagramLeft()
            modal.dismiss()
            Log.d(
                FEED_TAG,
                "Instagram left foreground — session reset" +
                    (dropped?.let { ", dropped $it modal, stage now ${limiter.stage}" } ?: "")
            )
        }
    }

    private fun isInstagramOnScreen(): Boolean {
        val list = windows
        if (list.isEmpty()) return true // can't tell; don't reset spuriously
        for (window in list) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = window.root ?: continue
            val isIg = r.packageName == INSTAGRAM_PACKAGE
            r.recycle()
            if (isIg) return true
        }
        return false
    }

    private fun applyDebugIntent(intent: Intent) {
        when (intent.action) {
            ACTION_DEBUG_RESET -> limiter.debugSetStage(0)
            ACTION_DEBUG_SET_STAGE -> limiter.debugSetStage(intent.getIntExtra("stage", 0))
            ACTION_DEBUG_ROLL_DATE -> limiter.debugRollDate()
            ACTION_DEBUG_DUMP -> {
                dumpEnabled = intent.getBooleanExtra("on", true)
                Log.d(FEED_TAG, "debug: tree dump ${if (dumpEnabled) "on" else "off"}")
                return
            }
            else -> return
        }
        Log.d(FEED_TAG, "debug: ${intent.action} -> stage ${limiter.stage}")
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

    private fun windowHeight(root: AccessibilityNodeInfo): Int =
        Rect().also { root.getBoundsInScreen(it) }.height()

    /**
     * Collects the a11y labels of every immersive Reels player node that is
     * visible to the user and fills enough of the screen to count as being
     * watched ([ReelAllowance.fillsEnoughOfScreen]). Mid-swipe, both reels pass
     * that bar around the halfway point; a small nudge that shows the next
     * reel's edge doesn't (that bounced you out in on-device testing).
     */
    private fun collectReelPlayerKeys(
        node: AccessibilityNodeInfo,
        out: MutableSet<String>,
        windowHeightPx: Int,
        depth: Int = 0,
    ) {
        if (depth > 50) return // guard against pathologically deep trees

        node.contentDescription?.toString()?.let { desc ->
            if (desc.contains("reel", ignoreCase = true)) {
                Log.d(
                    DUMP_TAG,
                    "NEAR-MISS candidate desc=\"$desc\" matches=${ReelMatcher.isReelPlayerDescription(desc)} " +
                        "visible=${node.isVisibleToUser}"
                )
            }
            // Instagram keeps the Reels player's fragment/ViewPager page alive in the
            // accessibility tree even after switching back to Home (it's just off-screen),
            // so without the visibility check we'd detect it forever and loop back to
            // Home on every cycle instead of just once.
            if (ReelMatcher.isReelPlayerDescription(desc) && node.isVisibleToUser) {
                val r = Rect().also { node.getBoundsInScreen(it) }
                if (ReelAllowance.fillsEnoughOfScreen(r.height(), windowHeightPx)) out.add(desc)
            }
        }

        // Kept as a harmless fallback in case a future Instagram build
        // re-exposes resource IDs to the accessibility tree.
        node.viewIdResourceName?.let { id ->
            if (ReelMatcher.isReelViewId(id) && node.isVisibleToUser) out.add("id:$id")
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectReelPlayerKeys(child, out, windowHeightPx, depth + 1)
            child.recycle()
        }
    }

    /**
     * Prefer tapping the Home tab (keeps Instagram open) when the bottom nav is
     * on screen, e.g. on the Reels tab. Otherwise (a reel opened full screen
     * from DMs) use system Back, which returns to the chat it came from.
     */
    private fun goHomeOrBack(root: AccessibilityNodeInfo) {
        val homeNode = findHomeTabNode(root)
        if (homeNode != null && homeNode.isVisibleToUser) {
            homeNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            homeNode.recycle()
            return
        }
        homeNode?.recycle()
        // Back is only safe while the player is really still up: if it has
        // already closed (or you pressed Back yourself at the same moment), a
        // second Back from Instagram's Home feed exits the app. That happened
        // in on-device testing, so re-check on a fresh tree first.
        handler.postDelayed({
            val fresh = findInstagramRoot() ?: return@postDelayed
            try {
                val keys = HashSet<String>()
                collectReelPlayerKeys(fresh, keys, windowHeight(fresh))
                if (keys.isNotEmpty()) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else {
                    Log.d(TAG, "Player already gone — skipping Back")
                }
            } finally {
                fresh.recycle()
            }
        }, BACK_RECHECK_MS)
    }

    private fun findHomeTabNode(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 50) return null

        val desc = node.contentDescription?.toString()
        val viewId = node.viewIdResourceName

        if (ReelMatcher.isHomeTabNode(desc, viewId) && node.isClickable) {
            return AccessibilityNodeInfo.obtain(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findHomeTabNode(child, depth + 1)
            if (found != null) {
                child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    override fun onInterrupt() {}

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val store = object : FeedLimiter.Store {
            override var stage: Int
                get() = prefs.getInt(PREF_STAGE, 0)
                set(value) { prefs.edit().putInt(PREF_STAGE, value).apply() }
            override var date: String?
                get() = prefs.getString(PREF_DATE, null)
                set(value) { prefs.edit().putString(PREF_DATE, value).apply() }
        }
        limiter = FeedLimiter(store) { LocalDate.now().toString() }
        modal = FeedModalOverlay(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Reel Blocker service connected")
        limiter.ensureToday()
        Log.d(FEED_TAG, "feed limit stage ${limiter.stage}")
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
