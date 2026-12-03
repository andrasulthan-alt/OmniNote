package io.github.andrasulthan.omninote

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.WindowInsets
import android.widget.TextView

/**
 * Nothing-style look shared by every screen.
 * Palette adapted from nothing.notes by ThriveEngineer (MIT), rewritten in Kotlin.
 */
object Ui {

    val RED: Int = 0xFFD71921.toInt()

    class Palette(
        val bg: Int,
        val surface: Int,
        val border: Int,
        val text: Int,
        val muted: Int
    )

    fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun palette(ctx: Context): Palette =
        if (isNight(ctx)) {
            Palette(
                bg = 0xFF000000.toInt(),
                surface = 0xFF111111.toInt(),
                border = 0xFF2A2A2A.toInt(),
                text = 0xFFFFFFFF.toInt(),
                muted = 0xFF8A8A8A.toInt()
            )
        } else {
            Palette(
                bg = 0xFFF2F2F2.toInt(),
                surface = 0xFFFFFFFF.toInt(),
                border = 0xFFDDDDDD.toInt(),
                text = 0xFF000000.toInt(),
                muted = 0xFF6E6E6E.toInt()
            )
        }

    fun dp(ctx: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, ctx.resources.displayMetrics
        ).toInt()

    fun text(ctx: Context, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            textSize = sizeSp
            setTextColor(color)
            typeface = Typeface.create(
                Typeface.MONOSPACE,
                if (bold) Typeface.BOLD else Typeface.NORMAL
            )
        }

    fun rounded(fill: Int, stroke: Int, radiusPx: Float, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx
            if (strokePx > 0) setStroke(strokePx, stroke)
        }

    fun circle(fill: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
        }

    fun dot(ctx: Context): View =
        View(ctx).apply { background = circle(RED) }

    /** Smallest comfortable touch target (Android accessibility guideline). */
    fun touch(ctx: Context): Int = dp(ctx, 48f)

    /** Press colour: a light veil of the text colour, readable on both themes. */
    fun pressColor(p: Palette): Int = (p.text and 0x00FFFFFF) or 0x24000000

    /** Ripple bounded by a rounded shape, drawn over [content] (which may be null). */
    fun ripple(p: Palette, content: Drawable?, radiusPx: Float): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(pressColor(p)), content, rounded(0xFFFFFFFF.toInt(), 0, radiusPx))

    /** Round ripple for icon-only buttons; it stays inside the button's square. */
    fun iconButton(view: View, p: Palette) {
        view.background = RippleDrawable(ColorStateList.valueOf(pressColor(p)), null, circle(0xFFFFFFFF.toInt()))
        view.minimumWidth = touch(view.context)
        view.minimumHeight = touch(view.context)
        view.isClickable = true
        view.isFocusable = true
    }

    /**
     * A pill that looks [visiblePx] high but answers taps on a full 48dp row: the drawn shape is
     * inset top and bottom inside the taller view.
     */
    fun pill(view: TextView, p: Palette, fill: Int, stroke: Int, visiblePx: Int, padH: Int) {
        val ctx = view.context
        val min = touch(ctx)
        val inset = ((min - visiblePx) / 2).coerceAtLeast(0)
        val shape = rounded(fill, stroke, visiblePx / 2f, dp(ctx, 1f))
        view.background = InsetDrawable(ripple(p, shape, visiblePx / 2f), 0, inset, 0, inset)
        view.minHeight = min
        view.gravity = android.view.Gravity.CENTER
        view.maxLines = 1
        // Extra vertical room keeps large system fonts inside the drawn pill.
        val v = inset + dp(ctx, 4f)
        view.setPadding(padH, v, padH, v)
    }

    /** False when the phone's "Remove animations" (or animator scale 0) is on. */
    fun animationsOn(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /** Shows a view with a short fade; appears at once when animations are off. */
    fun fadeIn(view: View, durationMs: Long = 160L) {
        view.animate().cancel()
        if (!animationsOn()) {
            view.alpha = 1f
            return
        }
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(durationMs).start()
    }

    /** Keeps content clear of the status bar, navigation bar and keyboard. */
    @Suppress("DEPRECATION")
    fun applyInsets(root: View) {
        val l = root.paddingLeft
        val t = root.paddingTop
        val r = root.paddingRight
        val b = root.paddingBottom
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 35) {
                // Android 15 always draws apps edge to edge: ask for every inset that can cover the
                // screen, including the camera cutout in landscape and the keyboard.
                val all = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                v.setPadding(l + all.left, t + all.top, r + all.right, b + all.bottom)
            } else {
                v.setPadding(
                    l + insets.systemWindowInsetLeft,
                    t + insets.systemWindowInsetTop,
                    r + insets.systemWindowInsetRight,
                    b + insets.systemWindowInsetBottom
                )
            }
            insets
        }
    }
}
