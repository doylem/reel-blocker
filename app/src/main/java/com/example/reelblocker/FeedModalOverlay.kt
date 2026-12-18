package com.example.reelblocker

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen, dimmed modal drawn by the accessibility service as a
 * TYPE_ACCESSIBILITY_OVERLAY window (no "draw over other apps" permission).
 *
 * - Consumes every touch (the root is clickable and covers the screen).
 * - Focusable, so Back (key or gesture) is delivered here and swallowed.
 * - The only way out is the OK button (or Instagram leaving the foreground,
 *   which the service handles by calling [dismiss]).
 */
class FeedModalOverlay(private val service: AccessibilityService) {

    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: View? = null

    val isShowing: Boolean get() = view != null

    fun show(modal: FeedLimiter.Modal, onOk: () -> Unit) {
        if (view != null) return // never stack

        val root = object : FrameLayout(service) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                // Swallow Back (key or gesture) so it can't dismiss the modal or
                // reach Instagram underneath.
                if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.argb(230, 0, 0, 0))
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val column = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = dp(32)
            setPadding(pad, pad, pad, pad)
        }

        val titleRes = when (modal) {
            FeedLimiter.Modal.SOFT -> R.string.modal_soft_title
            FeedLimiter.Modal.FINAL -> R.string.modal_final_title
        }
        column.addView(TextView(service).apply {
            setText(titleRes)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
        })

        if (modal == FeedLimiter.Modal.FINAL) {
            column.addView(TextView(service).apply {
                setText(R.string.modal_final_subtitle)
                setTextColor(Color.argb(200, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            })
        }

        column.addView(
            Button(service).apply {
                setText(R.string.modal_ok)
                setOnClickListener { onOk() }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(32) }
        )

        root.addView(
            column,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )

        windowManager.addView(root, params)
        root.requestFocus()
        view = root
    }

    fun dismiss() {
        val v = view ?: return
        view = null
        try {
            // Immediate: plain removeView() queues the teardown on the main
            // thread, behind any accessibility work, which made OK feel slow
            // (~0.9 s measured on device).
            windowManager.removeViewImmediate(v)
        } catch (_: IllegalArgumentException) {
            // already detached
        }
    }

    private fun dp(value: Int): Int =
        (value * service.resources.displayMetrics.density).toInt()
}
