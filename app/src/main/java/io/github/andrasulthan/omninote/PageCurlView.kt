package io.github.andrasulthan.omninote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Shows a PDF like a paper book: one page in portrait, an open book with two facing pages in
 * landscape (page 1 alone on the right, like a cover). Pages turn with a curl that follows the
 * finger (CurlGeometry does the maths), and can be zoomed with a double tap or a pinch.
 *
 * Every turn is drawn as the right-hand leaf folding over to the left. Turning back is the same
 * movement played in reverse, starting from the previous position with the leaf already turned.
 *
 * onDraw allocates nothing: paints, paths and matrices are made up front, and page bitmaps come
 * from the PageCache.
 */
class PageCurlView(ctx: Context) : View(ctx) {

    interface Listener {
        /** The first page now shown changed (0-based). */
        fun onPageChanged(page: Int)

        /** Pages that should be rendered, most urgent first. */
        fun onPagesWanted(pages: IntArray, count: Int)

        /** The size pages are drawn at changed; rendered pages no longer fit. */
        fun onSheetSize(width: Int, height: Int)

        fun onCenterTap()
        fun onTurnStarted()

        /** Zooming or panning stopped: a sharp version of the visible area can be rendered. */
        fun onZoomSettled()
    }

    var listener: Listener? = null
    var cache: PageCache? = null

    private val density = ctx.resources.displayMetrics.density
    private var pageCount = 0
    private var pageAspect = 0.7071f
    private var position = 0
    private var twoPage = false
    private var marks = BooleanArray(0)

    // Layout: size of one sheet and where the right-hand (turning) sheet starts.
    var sheetW = 0
        private set
    var sheetH = 0
        private set
    private var leafX = 0f
    private var leafY = 0f
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    // Turn state. u: 0 = leaf flat on the right, 1 = turned over to the left.
    private var turning = false
    private var turnForward = true
    private var turnBase = 0
    private var bottomCorner = true
    private var turnU = 0f
    private var turnV = 0f
    private var turnLift = 0f
    private var animating = false
    private var animEaseBoth = false
    private var animStart = 0L
    private var animDuration = 1L
    private var animFromU = 0f
    private var animToU = 0f
    private var animFromV = 0f
    private var endPosted = false
    private val corner = FloatArray(2)
    private val geo = CurlGeometry()
    private val endTurnTask = Runnable { endTurn() }
    private val layoutTask = Runnable {
        layoutSheets(false)
        invalidate()
    }

    // Zoom.
    var zoom = 1f
        private set
    private var panX = 0f
    private var panY = 0f
    private var zoomAnimating = false
    private var zoomStart = 0L
    private var zoomFrom = 1f
    private var zoomTo = 1f
    private var panFromX = 0f
    private var panFromY = 0f
    private var panToX = 0f
    private var panToY = 0f
    private var detail: Bitmap? = null
    private var detailZoom = 0f
    private var detailPanX = 0f
    private var detailPanY = 0f
    private var askedZoom = 0f
    private var askedPanX = 0f
    private var askedPanY = 0f
    // Changes whenever the zoom or the pages change, so a late sharp render is never shown wrongly.
    private var detailToken = 0
    private var askedToken = -1

    // Touch.
    private var mode = MODE_NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var activePointer = -1
    private var velocity: VelocityTracker? = null
    private var tapPending = false
    private var secondTap = false
    private var tapX = 0f
    private var tapY = 0f
    private val config = ViewConfiguration.get(ctx)
    private val touchSlop = config.scaledTouchSlop.toFloat()
    private val doubleTapSlop = config.scaledDoubleTapSlop.toFloat()
    private val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val flingSpeed = 500f * density

    // First or last page: the book gives a little under the finger instead of turning.
    private var pull = 0f
    private var pullSign = 0f
    private var pullOrigin = 0f
    private var pullAnimating = false
    private var pullBump = false
    private var pullFrom = 0f
    private var pullStart = 0L
    private val pullMax = 28f * density
    private val singleTapTask = Runnable {
        tapPending = false
        listener?.onCenterTap()
    }
    private val settleTask = Runnable { if (zoom > 1f) listener?.onZoomSettled() }

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            if (turning || pageCount == 0) return false
            mode = MODE_SCALE
            zoomAnimating = false
            tapPending = false
            secondTap = false
            removeCallbacks(singleTapTask)
            removeCallbacks(settleTask)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (zoom * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
            if (next != zoom) detailToken++
            val fx = detector.focusX
            val fy = detector.focusY
            panX = fx - (fx - panX) * next / zoom
            panY = fy - (fy - panY) * next / zoom
            zoom = next
            clampPan()
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (zoom < 1.05f) {
                zoom = 1f
                panX = 0f
                panY = 0f
                setDetail(null)
            }
            // The finger left on the glass pans a zoomed page, and never turns one.
            mode = if (zoom > 1f) MODE_PAN else MODE_IGNORE
            scheduleSettle()
            invalidate()
        }
    }).apply { isQuickScaleEnabled = false }

    // Paints.
    private var deskColor = 0xFF2A2723.toInt()
    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backTintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint()
    private val edgeLinePaint = Paint()
    private val dropPaint = Paint().apply { color = 0x14000000 }
    private val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.RED }
    private val detailPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val castPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flapShade = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(0x44000000, 0x18000000, 0x00000000, 0x00000000, 0x14000000),
        floatArrayOf(0f, 0.05f, 0.22f, 0.7f, 1f),
        Shader.TileMode.CLAMP
    )
    private val flapShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = flapShade }
    private val foldShadow = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(0x55000000, 0x1C000000, 0x00000000),
        floatArrayOf(0f, 0.35f, 1f),
        Shader.TileMode.CLAMP
    )
    private val foldShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = foldShadow }
    private val spineLeftPaint = Paint()
    private val spineRightPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Paths and matrices reused every frame.
    private val liftedPath = Path()
    private val restPath = Path()
    private val flapPath = Path()
    private val mirrorPath = Path()
    private val ribbonRight = Path()
    private val ribbonLeft = Path()
    private val foldMatrix = Matrix()
    private val mirrorMatrix = Matrix()
    private val gradMatrix = Matrix()
    private val gradInverse = Matrix()
    private val gradPath = Path()
    private val wanted = IntArray(8)
    private var wantedCount = 0

    init {
        isClickable = true
        isFocusable = true
        setTheme(0xFF2A2723.toInt(), 0xFFF5EFE0.toInt(), null)
    }

    private fun dpf(value: Float): Float = value * density

    // ---------- Book and position ----------

    fun setBook(count: Int, aspect: Float, page: Int) {
        pageCount = max(0, count)
        pageAspect = aspect
        if (marks.size != pageCount) marks = BooleanArray(pageCount)
        position = 0
        layoutSheets(true)
        position = positionFor(page.coerceIn(0, max(0, pageCount - 1)))
        notifyPosition()
        invalidate()
    }

    fun setMarks(values: BooleanArray) {
        marks = values
        invalidate()
    }

    /** The first page shown (0-based): the page in portrait, the left page of an open book. */
    fun currentPage(): Int = primaryPage(position)

    /** The pages now visible, as first and last (equal in portrait or on a single page). */
    fun visibleRange(out: IntArray) {
        if (!twoPage) {
            out[0] = position
            out[1] = position
            return
        }
        val l = 2 * position - 1
        val r = 2 * position
        out[0] = if (l >= 0) l else r
        out[1] = if (r < pageCount) r else l
    }

    fun isTwoPage(): Boolean = twoPage

    fun jumpTo(page: Int) {
        if (pageCount == 0) return
        if (turning) finishTurnNow()
        resetZoom()
        val target = positionFor(page.coerceIn(0, pageCount - 1))
        if (target != position) {
            position = target
            notifyPosition()
        }
        invalidate()
    }

    private fun maxPosition(): Int = if (twoPage) pageCount / 2 else max(0, pageCount - 1)

    private fun positionFor(page: Int): Int = if (twoPage) (page + 1) / 2 else page

    private fun primaryPage(pos: Int): Int = if (twoPage) max(0, 2 * pos - 1).coerceAtMost(max(0, pageCount - 1)) else pos

    private fun notifyPosition() {
        computeWanted()
        listener?.onPageChanged(primaryPage(position))
        listener?.onPagesWanted(wanted, wantedCount)
    }

    private fun addWanted(page: Int) {
        if (page < 0 || page >= pageCount || wantedCount >= wanted.size) return
        for (i in 0 until wantedCount) if (wanted[i] == page) return
        wanted[wantedCount++] = page
    }

    /** Visible pages first, then the next ones, then the previous ones. */
    private fun computeWanted() {
        wantedCount = 0
        val p = position
        if (twoPage) {
            addWanted(2 * p - 1)
            addWanted(2 * p)
            addWanted(2 * p + 1)
            addWanted(2 * p + 2)
            addWanted(2 * p - 2)
            addWanted(2 * p - 3)
        } else {
            addWanted(p)
            addWanted(p + 1)
            addWanted(p - 1)
            addWanted(p + 2)
        }
    }

    // ---------- Theme ----------

    /** desk: around the pages; paper: the page colour as shown; filter: applied to page bitmaps. */
    fun setTheme(desk: Int, paper: Int, filter: ColorFilter?) {
        deskColor = desk
        paperPaint.color = paper
        // The back of a single-sided page: blank paper with the print barely showing through.
        backTintPaint.color = (paper and 0x00FFFFFF) or (0xEE shl 24)
        edgePaint.color = blend(paper, 0xFF000000.toInt(), 0.14f)
        edgeLinePaint.color = blend(paper, 0xFF000000.toInt(), 0.32f)
        detailPaint.colorFilter = filter
        invalidate()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val r = ((a shr 16 and 0xFF) * (1 - t) + (b shr 16 and 0xFF) * t).toInt()
        val g = ((a shr 8 and 0xFF) * (1 - t) + (b shr 8 and 0xFF) * t).toInt()
        val bl = ((a and 0xFF) * (1 - t) + (b and 0xFF) * t).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    // ---------- Layout ----------

    /** Keeps pages clear of a camera cutout; system bars may cover the edges while reading. */
    fun setSafeInsets(insetL: Int, insetT: Int, insetR: Int, insetB: Int) {
        if (insetL == safeLeft && insetT == safeTop && insetR == safeRight && insetB == safeBottom) return
        safeLeft = insetL
        safeTop = insetT
        safeRight = insetR
        safeBottom = insetB
        layoutSheets(false)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Not during the layout pass: the listener updates other views.
        removeCallbacks(layoutTask)
        post(layoutTask)
    }

    private fun layoutSheets(quiet: Boolean) {
        val vw = width
        val vh = height
        if (vw <= 0 || vh <= 0 || pageCount <= 0) return
        val margin = dpf(12f)
        val availL = safeLeft + margin
        val availT = safeTop + margin
        val availW = vw - safeLeft - safeRight - 2 * margin
        val availH = vh - safeTop - safeBottom - 2 * margin
        if (availW < 20f || availH < 20f) return
        val two = vw > vh
        val sw: Float
        val sh: Float
        if (two) {
            val spread = min(availW, availH * 2f * pageAspect)
            sw = spread / 2f
            sh = sw / pageAspect
        } else {
            sw = min(availW, availH * pageAspect)
            sh = sw / pageAspect
        }
        val newW = max(1, floor(sw).toInt())
        val newH = max(1, floor(sh).toInt())
        val cx = availL + availW / 2f
        val cy = availT + availH / 2f
        leafX = if (two) Math.round(cx).toFloat() else Math.round(cx - newW / 2f).toFloat()
        leafY = Math.round(cy - newH / 2f).toFloat()

        val layoutChanged = two != twoPage
        if (layoutChanged) {
            val primary = primaryPage(position)
            if (turning) {
                turning = false
                animating = false
            }
            twoPage = two
            position = positionFor(primary)
        }
        val sizeChanged = newW != sheetW || newH != sheetH
        if (sizeChanged || layoutChanged) {
            sheetW = newW
            sheetH = newH
            resetZoom()
            buildSheetDrawing()
            listener?.onSheetSize(sheetW, sheetH)
            if (!quiet) notifyPosition()
        }
    }

    private fun buildSheetDrawing() {
        val w = sheetW.toFloat()
        val h = sheetH.toFloat()
        val spine = w * 0.07f
        spineLeftPaint.shader = LinearGradient(-spine, 0f, 0f, 0f, 0x00000000, 0x30000000, Shader.TileMode.CLAMP)
        spineRightPaint.shader = if (twoPage) {
            LinearGradient(0f, 0f, spine, 0f, 0x44000000, 0x00000000, Shader.TileMode.CLAMP)
        } else {
            LinearGradient(0f, 0f, w * 0.035f, 0f, 0x22000000, 0x00000000, Shader.TileMode.CLAMP)
        }
        mirrorMatrix.setValues(floatArrayOf(-1f, 0f, w, 0f, 1f, 0f, 0f, 0f, 1f))
        val rw = dpf(13f)
        val rh = min(dpf(30f), h * 0.12f)
        val notch = rw * 0.45f
        buildRibbon(ribbonRight, w - dpf(30f) - rw, rw, rh, notch)
        buildRibbon(ribbonLeft, -w + dpf(30f), rw, rh, notch)
    }

    private fun buildRibbon(path: Path, x: Float, rw: Float, rh: Float, notch: Float) {
        path.rewind()
        path.moveTo(x, -dpf(1f))
        path.lineTo(x + rw, -dpf(1f))
        path.lineTo(x + rw, rh)
        path.lineTo(x + rw / 2f, rh - notch)
        path.lineTo(x, rh)
        path.close()
    }

    // ---------- Turning ----------

    private fun beginTurn(forward: Boolean, atBottom: Boolean, lift: Float) {
        turning = true
        animating = false
        endPosted = false
        turnForward = forward
        turnBase = if (forward) position else position - 1
        bottomCorner = atBottom
        turnLift = lift
        turnU = if (forward) 0f else 1f
        turnV = 0f
        resetZoom()
    }

    /** Turns one page (or leaf) with the full animation, as a tap or a volume key does. */
    fun turnBy(forward: Boolean): Boolean {
        if (pageCount == 0 || sheetW == 0) return false
        if (turning) finishTurnNow()
        // A key pressed while a finger holds a page: the finger lets go of it.
        if (mode == MODE_TURN) mode = MODE_IGNORE
        if ((forward && position >= maxPosition()) || (!forward && position <= 0)) {
            // Nothing to turn to: the book only nudges, so the tap or key press is not lost silently.
            if (zoom <= 1f && mode != MODE_PULL && !pullAnimating) animatePull(if (forward) -pullMax * 0.4f else pullMax * 0.4f, true)
            return false
        }
        cancelTap()
        beginTurn(forward, true, sheetH * 0.12f)
        listener?.onTurnStarted()
        startTurnAnimation(if (forward) 1f else 0f, TAP_TURN_MS, true)
        return true
    }

    private fun startTurnAnimation(target: Float, duration: Long, easeBoth: Boolean) {
        animating = true
        animEaseBoth = easeBoth
        animFromU = turnU
        animToU = target
        animFromV = turnV
        animStart = AnimationUtils.currentAnimationTimeMillis()
        animDuration = max(1L, duration)
        endPosted = false
        postInvalidateOnAnimation()
    }

    private fun stepTurnAnimation() {
        if (!animating) return
        val t = ((AnimationUtils.currentAnimationTimeMillis() - animStart).toFloat() / animDuration).coerceIn(0f, 1f)
        val e = if (animEaseBoth) (1f - cos(Math.PI.toFloat() * t)) / 2f else 1f - (1f - t) * (1f - t)
        turnU = animFromU + (animToU - animFromU) * e
        turnV = animFromV * (1f - e)
        if (t >= 1f) {
            turnU = animToU
            turnV = 0f
            if (!endPosted) {
                endPosted = true
                // Finish outside onDraw: it updates other views and asks for new pages.
                post(endTurnTask)
            }
        } else {
            postInvalidateOnAnimation()
        }
    }

    private fun endTurn() {
        if (!turning) return
        removeCallbacks(endTurnTask)
        val turned = turnU >= 0.5f
        val target = (turnBase + if (turned) 1 else 0).coerceIn(0, maxPosition())
        turning = false
        animating = false
        endPosted = false
        if (target != position) {
            position = target
            notifyPosition()
        }
        invalidate()
    }

    /** Ends a running turn at once, at the side it was heading to. */
    private fun finishTurnNow() {
        if (!turning) return
        if (animating) {
            turnU = animToU
        } else {
            turnU = if (turnForward) 0f else 1f
        }
        endTurn()
    }

    /**
     * How far the finger travels for a whole turn. The corner moves with the finger (two sheet
     * widths: from the right edge to the left edge of the open book). Turning back on a single
     * page, the returning edge follows the finger instead, so the page arrives under it.
     */
    private fun turnReach(): Float {
        val w = max(1f, sheetW.toFloat())
        return if (!turnForward && !twoPage) w else 2f * w
    }

    private fun dragTurn(x: Float, y: Float) {
        val reach = turnReach()
        turnU = if (turnForward) (downX - x) / reach else 1f - (x - downX) / reach
        turnU = turnU.coerceIn(0f, 1f)
        turnV = (y - downY) * FOLLOW_Y
    }

    private fun releaseTurn(vx: Float) {
        val target = when {
            vx < -flingSpeed -> 1f
            vx > flingSpeed -> 0f
            turnForward -> if (turnU > 0.2f) 1f else 0f
            else -> if (turnU < 0.8f) 0f else 1f
        }
        startTurnAnimation(target, (110 + 380 * abs(target - turnU)).toLong(), false)
    }

    // ---------- Resistance at the first and last page ----------

    /** Paper gives a little, then less and less: the offset never passes pullMax. */
    private fun dragPull(x: Float) {
        val d = max(0f, (x - pullOrigin) * pullSign)
        pull = pullSign * pullMax * d / (d + pullMax * 2f)
        invalidate()
    }

    private fun animatePull(from: Float, bump: Boolean) {
        pullAnimating = true
        pullBump = bump
        pullFrom = from
        pullStart = AnimationUtils.currentAnimationTimeMillis()
        postInvalidateOnAnimation()
    }

    private fun stepPullAnimation() {
        if (!pullAnimating) return
        val t = ((AnimationUtils.currentAnimationTimeMillis() - pullStart).toFloat() /
            (if (pullBump) BUMP_MS else PULL_MS)).coerceIn(0f, 1f)
        val rest = 1f - t
        pull = if (pullBump) pullFrom * sin(Math.PI.toFloat() * t) else pullFrom * rest * rest * rest
        if (t >= 1f) {
            pullAnimating = false
            pull = 0f
        } else {
            postInvalidateOnAnimation()
        }
    }

    /**
     * Puts the book at rest at once: a turn in progress lands where it was heading (a page still
     * under the finger falls back), and taps and the edge resistance are dropped. For the screen
     * going away mid-gesture.
     */
    fun settle() {
        cancelTap()
        if (turning) finishTurnNow()
        // A finger still down is ignored until it lifts; the next touch starts afresh.
        mode = MODE_IGNORE
        pullAnimating = false
        pull = 0f
        invalidate()
    }

    // ---------- Zoom ----------

    private fun clampPan() {
        val w = width.toFloat()
        val h = height.toFloat()
        panX = panX.coerceIn(w - w * zoom, 0f)
        panY = panY.coerceIn(h - h * zoom, 0f)
    }

    private fun resetZoom() {
        detailToken++
        zoomAnimating = false
        if (zoom != 1f || panX != 0f || panY != 0f) {
            zoom = 1f
            panX = 0f
            panY = 0f
        }
        removeCallbacks(settleTask)
        setDetail(null)
    }

    fun isZoomed(): Boolean = zoom > 1f

    private fun animateZoom(target: Float, px: Float, py: Float) {
        detailToken++
        zoomAnimating = true
        zoomStart = AnimationUtils.currentAnimationTimeMillis()
        zoomFrom = zoom
        zoomTo = target
        panFromX = panX
        panFromY = panY
        panToX = px
        panToY = py
        if (target <= 1f) setDetail(null)
        removeCallbacks(settleTask)
        postInvalidateOnAnimation()
    }

    private fun stepZoomAnimation() {
        if (!zoomAnimating) return
        val t = ((AnimationUtils.currentAnimationTimeMillis() - zoomStart).toFloat() / ZOOM_MS).coerceIn(0f, 1f)
        val e = 1f - (1f - t) * (1f - t)
        zoom = zoomFrom + (zoomTo - zoomFrom) * e
        panX = panFromX + (panToX - panFromX) * e
        panY = panFromY + (panToY - panFromY) * e
        if (t >= 1f) {
            zoomAnimating = false
            zoom = zoomTo
            panX = panToX
            panY = panToY
            if (zoom > 1f) scheduleSettle()
        } else {
            postInvalidateOnAnimation()
        }
    }

    private fun toggleZoom(x: Float, y: Float) {
        if (zoom > 1f) {
            animateZoom(1f, 0f, 0f)
        } else {
            val z = DOUBLE_TAP_ZOOM
            val w = width.toFloat()
            val h = height.toFloat()
            // Keep the tapped point under the finger.
            animateZoom(z, (x - x * z).coerceIn(w - w * z, 0f), (y - y * z).coerceIn(h - h * z, 0f))
        }
    }

    /**
     * The sheets visible while zoomed, in view pixels (left, top, right, bottom per page), for a
     * sharp render. Returns how many were written.
     */
    fun detailParts(pages: IntArray, rects: FloatArray): Int {
        if (zoom <= 1f || turning || zoomAnimating || sheetW == 0) return 0
        askedZoom = zoom
        askedPanX = panX
        askedPanY = panY
        askedToken = detailToken
        var n = 0
        if (twoPage) {
            val l = 2 * position - 1
            val r = 2 * position
            if (l in 0 until pageCount) {
                putRect(rects, n, -sheetW.toFloat())
                pages[n++] = l
            }
            if (r in 0 until pageCount) {
                putRect(rects, n, 0f)
                pages[n++] = r
            }
        } else if (position in 0 until pageCount) {
            putRect(rects, n, 0f)
            pages[n++] = position
        }
        return n
    }

    private fun putRect(rects: FloatArray, n: Int, sheetLeft: Float) {
        rects[n * 4] = panX + zoom * (leafX + sheetLeft)
        rects[n * 4 + 1] = panY + zoom * leafY
        rects[n * 4 + 2] = rects[n * 4] + zoom * sheetW
        rects[n * 4 + 3] = rects[n * 4 + 1] + zoom * sheetH
    }

    /** A sharp render of the zoomed view; null drops it. The old one is released. */
    fun setDetail(bitmap: Bitmap?) {
        if (bitmap != null && askedToken != detailToken) {
            // Made for another zoom or other pages.
            bitmap.recycle()
            return
        }
        val old = detail
        detail = bitmap
        detailZoom = askedZoom
        detailPanX = askedPanX
        detailPanY = askedPanY
        // Nothing records this bitmap again; frames already recorded keep their own reference.
        if (old != null && old !== bitmap) old.recycle()
        invalidate()
    }

    // ---------- Touch ----------

    private fun scheduleSettle() {
        removeCallbacks(settleTask)
        postDelayed(settleTask, SETTLE_MS)
    }

    private fun cancelTap() {
        tapPending = false
        secondTap = false
        removeCallbacks(singleTapTask)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (pageCount == 0 || sheetW == 0) return true
        val vt = velocity ?: VelocityTracker.obtain().also { velocity = it }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) vt.clear()
        vt.addMovement(e)
        scaleDetector.onTouchEvent(e)
        if (scaleDetector.isInProgress) return true

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(settleTask)
                // A new touch completes a page that is still turning.
                if (turning) finishTurnNow()
                if (zoomAnimating) {
                    zoomAnimating = false
                    zoom = zoomTo
                    panX = panToX
                    panY = panToY
                }
                activePointer = e.getPointerId(0)
                downX = e.x
                downY = e.y
                lastX = downX
                lastY = downY
                mode = MODE_NONE
                if (tapPending && hypot(e.x - tapX, e.y - tapY) < doubleTapSlop) {
                    removeCallbacks(singleTapTask)
                    tapPending = false
                    secondTap = true
                } else {
                    secondTap = false
                }
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(activePointer)
                if (i < 0) return true
                val px = e.getX(i)
                val py = e.getY(i)
                when (mode) {
                    MODE_NONE -> startDrag(px, py)
                    MODE_PAN -> {
                        panX += px - lastX
                        panY += py - lastY
                        lastX = px
                        lastY = py
                        clampPan()
                        invalidate()
                    }
                    MODE_TURN -> {
                        dragTurn(px, py)
                        invalidate()
                    }
                    MODE_PULL -> dragPull(px)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger before anything started means a pinch or a stray touch, never a turn
                // or a tap. A page already turning keeps following the first finger.
                if (mode == MODE_NONE) {
                    cancelTap()
                    mode = MODE_IGNORE
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (e.getPointerId(e.actionIndex) == activePointer) {
                    // Follow the finger that stays, without a jump.
                    val other = if (e.actionIndex == 0) 1 else 0
                    if (other < e.pointerCount) {
                        activePointer = e.getPointerId(other)
                        val px = e.getX(other)
                        val py = e.getY(other)
                        if (mode == MODE_TURN) {
                            val reach = turnReach()
                            downX = if (turnForward) turnU * reach + px else px - (1f - turnU) * reach
                            downY = py - turnV / FOLLOW_Y
                        } else if (mode == MODE_PULL) {
                            // Keep the offset where it is.
                            val d = abs(pull) * pullMax * 2f / max(1f, pullMax - abs(pull))
                            pullOrigin = px - pullSign * d
                        }
                        lastX = px
                        lastY = py
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                when (mode) {
                    MODE_NONE -> if (e.eventTime - e.downTime >= longPressTimeout) {
                        // A finger resting on the page is not a tap.
                        secondTap = false
                    } else if (secondTap) {
                        secondTap = false
                        toggleZoom(e.x, e.y)
                    } else {
                        tap(e.x, e.y)
                    }
                    MODE_TURN -> {
                        vt.computeCurrentVelocity(1000)
                        releaseTurn(vt.getXVelocity(activePointer))
                    }
                    MODE_PULL -> animatePull(pull, false)
                    MODE_PAN, MODE_SCALE -> if (zoom > 1f) scheduleSettle()
                }
                mode = MODE_NONE
                activePointer = -1
            }
            MotionEvent.ACTION_CANCEL -> {
                if (mode == MODE_TURN) startTurnAnimation(if (turnForward) 0f else 1f, 200L, false)
                if (mode == MODE_PULL) animatePull(pull, false)
                mode = MODE_NONE
                activePointer = -1
                secondTap = false
            }
        }
        return true
    }

    private fun startDrag(px: Float, py: Float) {
        val dx = px - downX
        val dy = py - downY
        if (dx * dx + dy * dy <= touchSlop * touchSlop) return
        secondTap = false
        if (zoom > 1f) {
            mode = MODE_PAN
            lastX = px
            lastY = py
            return
        }
        if (abs(dx) <= abs(dy)) {
            // Mostly vertical: a scroll or a reach for the system bars, not a turn.
            mode = MODE_IGNORE
            return
        }
        cancelTap()
        // Swiping left turns forward and swiping right turns back, wherever the finger went down.
        val forward = dx < 0f
        if ((forward && position >= maxPosition()) || (!forward && position <= 0)) {
            mode = MODE_PULL
            pullSign = if (forward) -1f else 1f
            pullOrigin = px
            pullAnimating = false
            pull = 0f
            return
        }
        val yOnPage = (downY - leafY).coerceIn(0f, sheetH.toFloat())
        val atBottom = yOnPage > sheetH / 2f
        val cornerY = if (atBottom) sheetH.toFloat() else 0f
        // Grabbing near a corner curls the page more than grabbing the middle of its edge.
        val near = 1f - min(1f, abs(yOnPage - cornerY) / (sheetH / 2f))
        beginTurn(forward, atBottom, sheetH * (0.05f + 0.15f * near))
        mode = MODE_TURN
        listener?.onTurnStarted()
        // Count from here, so the page does not jump by the touch slop when it starts to follow.
        downX = px
        downY = py
        dragTurn(px, py)
        invalidate()
    }

    private fun tap(x: Float, y: Float) {
        val w = width.toFloat()
        if (zoom <= 1f) {
            if (x < w * EDGE) {
                cancelTap()
                turnBy(false)
                return
            }
            if (x > w * (1f - EDGE)) {
                cancelTap()
                turnBy(true)
                return
            }
        }
        // Wait a moment: a second tap zooms instead.
        tapPending = true
        tapX = x
        tapY = y
        removeCallbacks(singleTapTask)
        postDelayed(singleTapTask, doubleTapTimeout)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(singleTapTask)
        removeCallbacks(settleTask)
        removeCallbacks(endTurnTask)
        removeCallbacks(layoutTask)
        velocity?.recycle()
        velocity = null
    }

    // ---------- Drawing ----------

    private fun pagePaint(index: Int): Paint {
        val img = cache?.get(index)
        return if (img != null && img.sheetW == sheetW && img.sheetH == sheetH) img.paint else paperPaint
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(deskColor)
        if (sheetW == 0 || pageCount == 0) return
        stepTurnAnimation()
        stepZoomAnimation()
        stepPullAnimation()

        val w = sheetW.toFloat()
        val h = sheetH.toFloat()
        val base = if (turning) turnBase else position
        val leftIndex = if (twoPage) 2 * base - 1 else -1
        val frontIndex = if (twoPage) 2 * base else base
        val backIndex = if (twoPage) 2 * base + 1 else base
        val underIndex = if (twoPage) 2 * base + 2 else base + 1
        val hasLeft = leftIndex in 0 until pageCount
        val hasFront = frontIndex in 0 until pageCount
        val hasBack = backIndex in 0 until pageCount
        val hasUnder = underIndex in 0 until pageCount

        var curling = false
        if (turning) {
            CurlGeometry.cornerFor(w, h, bottomCorner, turnU, turnV, turnLift, corner)
            geo.update(w, h, bottomCorner, corner[0], corner[1])
            curling = geo.curling && hasFront
        }

        canvas.save()
        if (zoom > 1f) {
            canvas.translate(panX, panY)
            canvas.scale(zoom, zoom)
        }
        canvas.translate(leafX + pull, leafY)

        // Sheets lying on the desk, with the edges of the pages before and after them. Past the
        // middle of a turn they already count the leaf as turned, so nothing changes when it lands;
        // a side that gains or loses its only sheet fades in or out with the turn.
        val late = turning && turnU >= 0.5f
        if (hasLeft) {
            drawSheetBase(canvas, -w, w, h, max(0, if (late && hasBack) backIndex else leftIndex), true, 1f)
        } else if (twoPage && turning && hasFront) {
            val fadeIn = (2f * turnU - 1f).coerceIn(0f, 1f)
            if (fadeIn > 0f) drawSheetBase(canvas, -w, w, h, max(0, backIndex), true, fadeIn)
        }
        if (hasFront) {
            val strength = if (curling && !hasUnder) (1f - 2f * turnU).coerceIn(0f, 1f) else 1f
            val after = pageCount - 1 - (if (late && hasUnder) underIndex else frontIndex)
            if (strength > 0f) drawSheetBase(canvas, 0f, w, h, max(0, after), false, strength)
        }

        if (hasLeft) {
            // Page shaders cover (0, 0, w, h), so the left page is drawn shifted into place.
            canvas.save()
            canvas.translate(-w, 0f)
            canvas.drawRect(0f, 0f, w, h, pagePaint(leftIndex))
            canvas.restore()
            if (marks.getOrElse(leftIndex) { false }) canvas.drawPath(ribbonLeft, ribbonPaint)
            canvas.drawRect(-w * 0.07f, 0f, 0f, h, spineLeftPaint)
        }

        if (!curling) {
            if (hasFront) {
                canvas.drawRect(0f, 0f, w, h, pagePaint(frontIndex))
                if (marks.getOrElse(frontIndex) { false }) canvas.drawPath(ribbonRight, ribbonPaint)
                canvas.drawRect(0f, 0f, w, h, spineRightPaint)
            }
        } else {
            drawCurl(canvas, w, h, frontIndex, backIndex, hasBack, underIndex, hasUnder)
        }
        canvas.restore()

        // Sharp zoomed render on top of the scaled pages, moved along with any pan since.
        val sharp = detail
        if (zoom > 1f && !turning && sharp != null && abs(detailZoom - zoom) < 0.001f) {
            canvas.drawBitmap(sharp, panX - detailPanX, panY - detailPanY, detailPaint)
        }
    }

    private fun drawSheetBase(canvas: Canvas, x: Float, w: Float, h: Float, pagesBeyond: Int, leftSide: Boolean, strength: Float) {
        dropPaint.alpha = (0x14 * strength).toInt()
        edgePaint.alpha = (255 * strength).toInt()
        edgeLinePaint.alpha = (255 * strength).toInt()
        // Soft drop shadow: a few widening rectangles.
        for (i in 1..3) {
            val d = dpf(1.2f * i)
            canvas.drawRect(x - d, -d * 0.5f, x + w + d, h + d * 1.5f, dropPaint)
        }
        // The thickness of the pages still to read (right) or already read (left).
        val strips = if (pagesBeyond <= 0) 0 else min(4, 1 + pagesBeyond / 60)
        if (strips == 0) return
        val s = dpf(1.5f)
        if (leftSide) {
            canvas.drawRect(x - strips * s, 0f, x, h, edgePaint)
            for (i in 1..strips) canvas.drawRect(x - i * s, 0f, x - i * s + dpf(0.5f), h, edgeLinePaint)
        } else {
            canvas.drawRect(x + w, 0f, x + w + strips * s, h, edgePaint)
            for (i in 1..strips) canvas.drawRect(x + w + i * s - dpf(0.5f), 0f, x + w + i * s, h, edgeLinePaint)
        }
    }

    private fun polygon(path: Path, xs: FloatArray, ys: FloatArray, n: Int) {
        path.rewind()
        if (n < 3) return
        path.moveTo(xs[0], ys[0])
        for (i in 1 until n) path.lineTo(xs[i], ys[i])
        path.close()
    }

    private fun drawCurl(
        canvas: Canvas, w: Float, h: Float,
        frontIndex: Int, backIndex: Int, hasBack: Boolean, underIndex: Int, hasUnder: Boolean
    ) {
        polygon(liftedPath, geo.liftedX, geo.liftedY, geo.liftedCount)
        polygon(restPath, geo.restX, geo.restY, geo.restCount)
        foldMatrix.setValues(geo.fold)
        liftedPath.transform(foldMatrix, flapPath)
        // Effects fade in and out at the ends of the turn, so nothing jumps when it starts or lands.
        val fade = min(1f, 4f * sin(Math.PI.toFloat() * turnU.coerceIn(0f, 1f)))
        val alpha = (255 * fade).toInt().coerceIn(0, 255)

        // 1. The page underneath, where the leaf has been lifted.
        if (hasUnder) {
            canvas.drawPath(liftedPath, pagePaint(underIndex))
            if (marks.getOrElse(underIndex) { false }) {
                canvas.save()
                canvas.clipPath(liftedPath)
                canvas.drawPath(ribbonRight, ribbonPaint)
                canvas.restore()
            }
            canvas.drawPath(liftedPath, spineRightPaint)
        }

        // 2. The part of the leaf still lying flat.
        canvas.drawPath(restPath, pagePaint(frontIndex))
        if (marks.getOrElse(frontIndex) { false }) {
            canvas.save()
            canvas.clipPath(restPath)
            canvas.drawPath(ribbonRight, ribbonPaint)
            canvas.restore()
        }
        canvas.drawPath(restPath, spineRightPaint)

        val angle = Math.toDegrees(atan2(geo.ny, geo.nx).toDouble()).toFloat()

        // 3. Shadow of the raised paper on the page underneath, darkest at the fold.
        if (hasUnder || !twoPage) {
            val len = min(geo.span * 0.35f, w * 0.18f) + dpf(4f)
            gradMatrix.setScale(len, len)
            gradMatrix.postRotate(angle + 180f)
            gradMatrix.postTranslate(geo.mx, geo.my)
            foldShadowPaint.alpha = alpha
            drawInGradientFrame(canvas, liftedPath, foldShadowPaint)
        }

        // With one page there is no left-hand page: the flap disappears behind the binding.
        canvas.save()
        if (!twoPage) canvas.clipRect(0f, -h, w * 3f, h * 2f)

        // 4. Shadow the folded flap casts on the page it lies on.
        for (i in 1..2) {
            val off = dpf(if (i == 1) 2f else 5f)
            castPaint.color = (if (i == 1) 0x26000000 else 0x12000000)
            castPaint.alpha = (castPaint.alpha * fade).toInt()
            canvas.save()
            canvas.translate(geo.nx * off, geo.ny * off)
            canvas.drawPath(flapPath, castPaint)
            canvas.restore()
        }

        // 5. The back of the leaf, folded over.
        canvas.save()
        canvas.concat(foldMatrix)
        if (twoPage) {
            // A real leaf: its back is the next left-hand page, readable once it lands.
            liftedPath.transform(mirrorMatrix, mirrorPath)
            canvas.concat(mirrorMatrix)
            canvas.drawPath(mirrorPath, if (hasBack) pagePaint(backIndex) else paperPaint)
        } else {
            // One page at a time: the same page seen through the paper, mirrored and faint.
            canvas.drawPath(liftedPath, pagePaint(frontIndex))
            canvas.drawPath(liftedPath, backTintPaint)
        }
        canvas.restore()

        // 6. Light and shade on the curved paper of the flap.
        gradMatrix.setScale(max(1f, geo.span / 2f), max(1f, geo.span / 2f))
        gradMatrix.postRotate(angle)
        gradMatrix.postTranslate(geo.mx, geo.my)
        flapShadePaint.alpha = alpha
        drawInGradientFrame(canvas, flapPath, flapShadePaint)

        if (twoPage) {
            // Where the leaf lies on the left, it takes on that page's gutter shade, and its ribbon
            // shows as it lands, so the open book looks the same before and after the turn.
            canvas.save()
            canvas.clipPath(flapPath)
            canvas.drawRect(-w * 0.07f, 0f, 0f, h, spineLeftPaint)
            if (hasBack && marks.getOrElse(backIndex) { false } && alpha < 255) {
                ribbonPaint.alpha = 255 - alpha
                canvas.drawPath(ribbonLeft, ribbonPaint)
                ribbonPaint.alpha = 255
            }
            canvas.restore()
        }
        canvas.restore()
    }

    /**
     * The fold gradients run from x = 0 to x = 1. Instead of moving the gradient (which makes a new
     * shader every frame), the canvas is moved by gradMatrix and the path is moved back.
     */
    private fun drawInGradientFrame(canvas: Canvas, path: Path, paint: Paint) {
        if (!gradMatrix.invert(gradInverse)) return
        path.transform(gradInverse, gradPath)
        canvas.save()
        canvas.concat(gradMatrix)
        canvas.drawPath(gradPath, paint)
        canvas.restore()
    }

    companion object {
        private const val MODE_NONE = 0
        private const val MODE_TURN = 1
        private const val MODE_PAN = 2
        private const val MODE_SCALE = 3
        private const val MODE_IGNORE = 4
        private const val MODE_PULL = 5
        private const val PULL_MS = 280L
        private const val BUMP_MS = 260L
        private const val EDGE = 0.25f
        private const val FOLLOW_Y = 0.6f
        private const val TAP_TURN_MS = 480L
        private const val ZOOM_MS = 220L
        private const val SETTLE_MS = 160L
        private const val MAX_ZOOM = 4f
        private const val DOUBLE_TAP_ZOOM = 2f
    }
}
