package com.example.reelblocker

/**
 * Pure decision logic for the shrinking daily Home-feed scroll allowance.
 * No `android.*` imports: persistence and "today" are injected so this runs in
 * a plain JVM unit test. [ReelBlockerService] turns scroll events into
 * [ScrollSample]s and owns the overlay; this class only decides what happens.
 *
 * It doesn't look at what's in the feed. It only measures how far down you've
 * scrolled, in screen lengths.
 *
 * Ladder (resets at local midnight):
 *   stage 0: 2.5 screens, stage 1: 2, stage 2: 1.5 — going past shows the soft
 *   modal, whose OK advances the stage. Stage 3: a quarter screen, then the
 *   final modal; stage stays at 3 until the date rolls over.
 */
class FeedLimiter(
    private val store: Store,
    private val today: () -> String,
) {

    /** Persistent storage for the stage and the date it applies to. */
    interface Store {
        var stage: Int
        var date: String?
    }

    /**
     * One TYPE_VIEW_SCROLLED event from the home feed list.
     *
     * [deltaY] pixels over [viewportPx] (the list's on-screen height) gives
     * screens. Instagram's feed reports scrollDeltaY (confirmed on a device,
     * Dec 2026), as long as the service receives every scroll event
     * (notificationTimeout = 0). Events with deltaY = 0, like the ones
     * Instagram fires when it opens, carry no distance and are ignored.
     *
     * There's deliberately no fallback on the event's fromIndex (list row).
     * Each post is several rows, so it overcounted 4-5x, and rows shift when
     * Instagram loads posts in, which could trip the final modal on its own.
     */
    data class ScrollSample(
        val deltaY: Int = 0,
        val viewportPx: Int = 0,
    )

    enum class Modal { SOFT, FINAL }

    sealed class Decision {
        object None : Decision()
        data class Progress(val screens: Double, val allowance: Double) : Decision()
        data class Show(val modal: Modal) : Decision()
    }


    companion object {
        const val FINAL_STAGE = 3
        // Screen lengths per stage. Halved from 5/4/3 after on-device testing:
        // 5 screens still felt like plenty of scrolling.
        //
        // The final stage is a quarter screen, not 0: Instagram fires a 0 px
        // scroll event every time it opens on Home, so "any scroll event"
        // meant the final modal on every launch, which locked you out of DMs
        // too (found on device). A real scroll is still caught at once.
        private val ALLOWANCES = doubleArrayOf(2.5, 2.0, 1.5, 0.25)

        fun allowanceFor(stage: Int): Double = ALLOWANCES[stage.coerceIn(0, FINAL_STAGE)]

        /** Sentinel date used by the debug "roll over" action. */
        const val STALE_DATE = "1970-01-01"

        /**
         * The scrolled list is the main feed (not the stories tray or some
         * other strip) if it takes up at least half the window's height.
         */
        fun isMainFeedList(listHeightPx: Int, windowHeightPx: Int): Boolean =
            windowHeightPx > 0 && listHeightPx * 2 >= windowHeightPx
    }

    // Session state: position in screens, the lowest position seen, and the
    // furthest you've got below it. Measuring from the lowest point means
    // scrolling back up never adds distance, and scrolling back down over
    // ground you've already covered doesn't either.
    private var tracking = false
    private var position = 0.0
    private var minPosition = 0.0
    private var maxProgress = 0.0

    /** The modal currently on screen, if any. Never stack a second one. */
    var modalShowing: Modal? = null
        private set

    val stage: Int get() = store.stage.coerceIn(0, FINAL_STAGE)

    /** Screen lengths scrolled down the feed this session. */
    val sessionScreens: Double get() = maxProgress

    /** True once there's session state worth resetting when Instagram leaves. */
    val hasSession: Boolean get() = tracking

    /**
     * Call on every event. Resets to stage 0 (and clears the session) if the
     * stored date isn't today. Returns true if a reset happened.
     */
    fun ensureToday(): Boolean {
        val now = today()
        if (store.date == now) return false
        store.stage = 0
        store.date = now
        resetSession()
        return true
    }

    /** The home feed list scrolled. */
    fun onHomeFeedScrolled(sample: ScrollSample): Decision {
        ensureToday()
        if (modalShowing != null) return Decision.None

        if (!track(sample)) return Decision.None
        val allowance = allowanceFor(stage)
        // Small tolerance: summing many pixel fractions drifts by ~1e-15.
        if (maxProgress > allowance + 1e-9) {
            return show(if (stage >= FINAL_STAGE) Modal.FINAL else Modal.SOFT)
        }
        return Decision.Progress(maxProgress, allowance)
    }

    /** OK was pressed on the modal that's showing. Returns which modal it was. */
    fun onModalOk(): Modal? {
        val modal = modalShowing ?: return null
        modalShowing = null
        resetSession()
        if (modal == Modal.SOFT) {
            ensureToday()
            store.stage = (stage + 1).coerceAtMost(FINAL_STAGE)
        }
        return modal
    }

    /**
     * The app (Instagram or Facebook) left the foreground. Clears the session and drops any modal,
     * treating it as acknowledged. For the soft modal that means the stage
     * still advances; otherwise leaving Instagram would be a way to dodge the
     * modal and get a fresh allowance at the same stage.
     */
    fun onAppLeft(): Modal? {
        if (modalShowing != null) return onModalOk()
        resetSession()
        return null
    }

    /** Debug helpers. */
    fun debugSetStage(newStage: Int) {
        store.date = today()
        store.stage = newStage.coerceIn(0, FINAL_STAGE)
        resetSession()
    }

    fun debugRollDate() {
        store.date = STALE_DATE
    }

    /** Updates position from [sample]. Returns false if it carried no usable data. */
    private fun track(sample: ScrollSample): Boolean {
        if (sample.deltaY == 0 || sample.viewportPx <= 0) return false
        tracking = true
        position += sample.deltaY.toDouble() / sample.viewportPx
        if (position < minPosition) minPosition = position
        if (position - minPosition > maxProgress) maxProgress = position - minPosition
        return true
    }

    private fun resetSession() {
        tracking = false
        position = 0.0
        minPosition = 0.0
        maxProgress = 0.0
    }

    private fun show(modal: Modal): Decision {
        modalShowing = modal
        return Decision.Show(modal)
    }
}
