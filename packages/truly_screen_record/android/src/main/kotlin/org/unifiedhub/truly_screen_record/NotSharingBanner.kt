package org.unifiedhub.truly_screen_record

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * NOT SHARING! in big red letters, flashing near the top of the screen
 * over every app, while Share Screen records an app that does not allow
 * its screen to be shared (the user asked, 2026-10-09; like NOT RECORDING
 * in the camera). Needs "Display over other apps", as the face bubble
 * does; without it, nothing shows (the notification says it instead).
 * Touches go through it.
 */
class NotSharingBanner(private val context: Context) {
    private val windows = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: TextView? = null
    private var flash: ValueAnimator? = null

    val showing: Boolean get() = view != null

    fun show() {
        if (view != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) return
        val density = context.resources.displayMetrics.density
        val text = TextView(context).apply {
            text = "NOT SHARING!"
            setTextColor(Color.rgb(0xFF, 0x17, 0x44))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
            setBackgroundColor(Color.argb(0x99, 0, 0, 0))
            val pad = (10 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = (48 * density).toInt()
        try {
            windows.addView(text, params)
        } catch (_: Exception) {
            return
        }
        view = text
        flash = ValueAnimator.ofFloat(0.15f, 1f).apply {
            duration = 700
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { text.alpha = it.animatedValue as Float }
            start()
        }
    }

    fun hide() {
        flash?.cancel()
        flash = null
        view?.let {
            try {
                windows.removeView(it)
            } catch (_: Exception) {
            }
        }
        view = null
    }

    /** Where it is on the screen, for the black check to leave out. */
    fun bounds(): Rect? = view?.screenRect()
}

/** A view's place on the screen, once it is laid out. */
fun View.screenRect(): Rect? {
    if (width == 0 || height == 0) return null
    val at = IntArray(2)
    getLocationOnScreen(at)
    return Rect(at[0], at[1], at[0] + width, at[1] + height)
}
