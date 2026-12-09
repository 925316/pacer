package org.pacer.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.widget.Button

/**
 * The app's visual skin: one palette and a few shape helpers, so every screen looks like the
 * same product instead of a stack of default Material widgets.
 *
 * Everything is built in code because the app ships no XML resources (the engine is pure
 * Kotlin and the UI is assembled programmatically). Centralising the colours and corner radii
 * here is what makes a "reskin" a change in one file rather than a hunt through every screen.
 */
object Skin {

    // Backgrounds ---------------------------------------------------------------
    /** The page background: a soft off-white with a cool tint, not stark white. */
    const val BG = 0xFFF3F4FA.toInt()
    /** Cards and bars that sit on [BG]. */
    const val SURFACE = 0xFFFFFFFF.toInt()
    /** Secondary surfaces: compact buttons, chips, inactive fills. */
    const val SURFACE_ALT = 0xFFEAEDF8.toInt()
    /** Hairline borders and dividers. */
    const val BORDER = 0xFFDDE1EE.toInt()

    // Accent --------------------------------------------------------------------
    const val ACCENT = 0xFF5B6CFF.toInt()
    const val ACCENT_DARK = 0xFF3D4AD8.toInt()
    const val ON_ACCENT = 0xFFFFFFFF.toInt()

    // Text ----------------------------------------------------------------------
    const val TEXT = 0xFF1A1C27.toInt()
    const val TEXT_MUTED = 0xFF5B6172.toInt()

    // Tab strip ---------------------------------------------------------------
    const val TAB_ACTIVE = ACCENT
    const val TAB_INACTIVE = TEXT_MUTED
    const val TAB_DIVIDER = 0x14000000

    fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    /** A rounded rectangle, optionally with a hairline stroke. */
    fun rounded(
        activity: Activity,
        color: Int,
        radiusDp: Int,
        strokeDp: Int = 0,
        strokeColor: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(activity, radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(activity, strokeDp), strokeColor)
    }

    /** Paints the window background and status/navigation bars and asks for the system to draw
     *  dark icons over the light background. */
    fun applyWindow(activity: Activity) {
        activity.window.setBackgroundDrawable(ColorDrawable(BG))
        activity.window.statusBarColor = BG
        activity.window.navigationBarColor = BG
        val decor = activity.window.decorView
        var flags = decor.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        decor.systemUiVisibility = flags
    }

    /** Applies the accent colour to a checkbox/radio's tick, matching the palette. */
    fun tint(button: android.widget.CompoundButton) {
        button.buttonTintList = ColorStateList.valueOf(ACCENT)
        button.setTextColor(TEXT)
    }
}
