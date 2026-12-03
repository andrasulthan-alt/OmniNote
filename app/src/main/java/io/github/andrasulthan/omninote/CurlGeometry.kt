package io.github.andrasulthan.omninote

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Geometry of a page that is being turned, without any drawing.
 *
 * Coordinates are those of the turning leaf: the leaf is the rectangle [0, w] x [0, h] and is bound
 * to the book at its left edge (x = 0). The reader lifts the right corner (top or bottom) and moves
 * it to the point F. The paper folds along the line that lies halfway between the corner and F
 * (the perpendicular bisector), so the lifted part is mirrored over that line.
 *
 * Plain Kotlin with no Android types, so it can be tested on any JVM. Nothing here allocates
 * after construction.
 */
class CurlGeometry {

    var w = 0f
        private set
    var h = 0f
        private set

    /** The corner that is lifted. */
    var cx = 0f
        private set
    var cy = 0f
        private set

    /** Where the corner is now, after the limits of real paper were applied. */
    var fx = 0f
        private set
    var fy = 0f
        private set

    /** A point on the fold line and the unit normal of the fold, pointing from the corner towards F. */
    var mx = 0f
        private set
    var my = 0f
        private set
    var nx = 0f
        private set
    var ny = 0f
        private set

    /** Distance from the corner to F; zero when the page lies flat. */
    var span = 0f
        private set

    /** False when the page lies flat (F is on the corner). */
    var curling = false
        private set

    /** The lifted part of the leaf (corner side of the fold), as a convex polygon. */
    val liftedX = FloatArray(MAX_POINTS)
    val liftedY = FloatArray(MAX_POINTS)
    var liftedCount = 0
        private set

    /** The part of the leaf that still lies on the book. */
    val restX = FloatArray(MAX_POINTS)
    val restY = FloatArray(MAX_POINTS)
    var restCount = 0
        private set

    /** Mirror over the fold line, in android.graphics.Matrix.setValues order. */
    val fold = FloatArray(9)

    private val rectX = FloatArray(4)
    private val rectY = FloatArray(4)

    /**
     * Places the lifted corner at (targetX, targetY). bottom picks the bottom right corner,
     * otherwise the top right one.
     */
    fun update(width: Float, height: Float, bottom: Boolean, targetX: Float, targetY: Float) {
        w = max(1f, width)
        h = max(1f, height)
        cx = w
        cy = if (bottom) h else 0f

        var x = if (targetX.isNaN()) cx else targetX
        var y = if (targetY.isNaN()) cy else targetY
        // The corner stays on its own side of the page: a bottom corner never goes below the
        // bottom edge. Together with the next limit this keeps the spine flat on the book.
        y = if (bottom) min(y, h) else max(y, 0f)
        // Paper does not stretch: the corner can be at most the page width away from the
        // point of the spine on the same edge.
        val sx = 0f
        val sy = cy
        val dx = x - sx
        val dy = y - sy
        val d = hypot(dx, dy)
        if (d > w) {
            x = sx + dx * w / d
            y = sy + dy * w / d
        }
        fx = x
        fy = y

        val ex = fx - cx
        val ey = fy - cy
        span = hypot(ex, ey)
        if (span < MIN_SPAN) {
            curling = false
            span = 0f
            liftedCount = 0
            setRect()
            restCount = 4
            for (i in 0 until 4) {
                restX[i] = rectX[i]
                restY[i] = rectY[i]
            }
            identity()
            return
        }
        curling = true
        nx = ex / span
        ny = ey / span
        mx = (cx + fx) / 2f
        my = (cy + fy) / 2f
        setRect()
        clip()

        // Mirror: P' = P - 2((P - M) . n) n
        val k = mx * nx + my * ny
        fold[0] = 1f - 2f * nx * nx
        fold[1] = -2f * nx * ny
        fold[2] = 2f * nx * k
        fold[3] = -2f * nx * ny
        fold[4] = 1f - 2f * ny * ny
        fold[5] = 2f * ny * k
        fold[6] = 0f
        fold[7] = 0f
        fold[8] = 1f
    }

    /** Signed distance of a point from the fold; negative on the corner (lifted) side. */
    fun side(px: Float, py: Float): Float = (px - mx) * nx + (py - my) * ny

    private fun setRect() {
        rectX[0] = 0f; rectY[0] = 0f
        rectX[1] = w; rectY[1] = 0f
        rectX[2] = w; rectY[2] = h
        rectX[3] = 0f; rectY[3] = h
    }

    private fun identity() {
        fold[0] = 1f; fold[1] = 0f; fold[2] = 0f
        fold[3] = 0f; fold[4] = 1f; fold[5] = 0f
        fold[6] = 0f; fold[7] = 0f; fold[8] = 1f
    }

    /** Cuts the page rectangle along the fold into the lifted part and the resting part. */
    private fun clip() {
        liftedCount = 0
        restCount = 0
        for (i in 0 until 4) {
            val ax = rectX[i]
            val ay = rectY[i]
            val bx = rectX[(i + 1) % 4]
            val by = rectY[(i + 1) % 4]
            val fa = side(ax, ay)
            val fb = side(bx, by)
            val aLifted = fa < 0f
            val bLifted = fb < 0f
            if (aLifted) addLifted(ax, ay) else addRest(ax, ay)
            if (aLifted != bLifted) {
                val t = fa / (fa - fb)
                val ix = ax + (bx - ax) * t
                val iy = ay + (by - ay) * t
                addLifted(ix, iy)
                addRest(ix, iy)
            }
        }
    }

    private fun addLifted(x: Float, y: Float) {
        if (liftedCount < MAX_POINTS) {
            liftedX[liftedCount] = x
            liftedY[liftedCount] = y
            liftedCount++
        }
    }

    private fun addRest(x: Float, y: Float) {
        if (restCount < MAX_POINTS) {
            restX[restCount] = x
            restY[restCount] = y
            restCount++
        }
    }

    companion object {
        /** A rectangle cut by one line has at most five corners on either side. */
        const val MAX_POINTS = 8
        private const val MIN_SPAN = 0.5f

        /**
         * Where the corner should be for a turn that is the fraction u done (0 = flat, 1 = fully
         * turned over to the left of the spine). v moves the corner up or down with the finger;
         * lift raises the corner in the middle of the turn so the page curls like paper.
         * Results are written to out[0] (x) and out[1] (y).
         */
        fun cornerFor(w: Float, h: Float, bottom: Boolean, u: Float, v: Float, lift: Float, out: FloatArray) {
            val t = u.coerceIn(0f, 1f)
            val arc = kotlin.math.sin(Math.PI * t).toFloat() * lift
            out[0] = w - 2f * w * t
            out[1] = if (bottom) h + v - arc else v + arc
        }
    }
}
