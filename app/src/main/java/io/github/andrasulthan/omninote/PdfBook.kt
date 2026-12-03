package io.github.andrasulthan.omninote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.SparseArray
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Every PdfRenderer call in the app runs on this one thread. The PDF engine is not thread-safe,
 * and a renderer allows only one open page at a time.
 */
object PdfWorker {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "omninote-pdf").apply { isDaemon = true }
    }

    fun run(task: () -> Unit) {
        try {
            executor.execute {
                try {
                    task()
                } catch (t: Throwable) {
                    // One bad page or file must never take the app down; callers report what they can.
                }
            }
        } catch (e: Exception) {
            // The executor never shuts down; nothing to do.
        }
    }
}

/** One rendered page. The paint draws the bitmap stretched over a sheet at (0, 0, sheetW, sheetH). */
class PageImage(val index: Int, val bitmap: Bitmap, val sheetW: Int, val sheetH: Int) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val bytes: Int = bitmap.allocationByteCount
    var used = 0L

    init {
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val m = Matrix()
        m.setScale(sheetW / bitmap.width.toFloat(), sheetH / bitmap.height.toFloat())
        shader.setLocalMatrix(m)
        paint.shader = shader
    }
}

/**
 * Rendered pages kept in memory, used on the main thread only. Pages the reader may need next are
 * never dropped; others go least recently used first once the budget is reached.
 */
class PageCache(private val budget: Long) {

    private val images = SparseArray<PageImage>()
    private var clock = 0L
    private var bytes = 0L
    private var filter: ColorFilter? = null

    fun get(index: Int): PageImage? = images.get(index)

    fun has(index: Int): Boolean = images.get(index) != null

    fun touch(index: Int) {
        images.get(index)?.used = ++clock
    }

    fun put(image: PageImage, wanted: IntArray, wantedCount: Int) {
        val old = images.get(image.index)
        if (old != null) {
            images.remove(image.index)
            bytes -= old.bytes
            // Only the main thread draws, and onDraw looks pages up in this cache, so nothing
            // will draw the old bitmap again.
            old.bitmap.recycle()
        }
        image.paint.colorFilter = filter
        image.used = ++clock
        images.put(image.index, image)
        bytes += image.bytes
        trim(wanted, wantedCount)
        // Upload the page to the graphics memory now, in the background, so the first frame of the
        // next turn does not stall on it.
        if (!image.bitmap.isRecycled) image.bitmap.prepareToDraw()
    }

    /** Keeps only the pages the reader may need next; for when the phone runs short of memory. */
    fun shrink(wanted: IntArray, wantedCount: Int) {
        for (i in images.size() - 1 downTo 0) {
            val img = images.valueAt(i)
            var needed = false
            for (j in 0 until wantedCount) if (wanted[j] == img.index) needed = true
            if (needed) continue
            images.removeAt(i)
            bytes -= img.bytes
            img.bitmap.recycle()
        }
    }

    fun trim(wanted: IntArray, wantedCount: Int) {
        while (bytes > budget) {
            var victim = -1
            var oldest = Long.MAX_VALUE
            for (i in 0 until images.size()) {
                val img = images.valueAt(i)
                var needed = false
                for (j in 0 until wantedCount) {
                    if (wanted[j] == img.index) {
                        needed = true
                        break
                    }
                }
                if (!needed && img.used < oldest) {
                    oldest = img.used
                    victim = i
                }
            }
            if (victim < 0) return
            val img = images.valueAt(victim)
            images.removeAt(victim)
            bytes -= img.bytes
            img.bitmap.recycle()
        }
    }

    fun setFilter(colorFilter: ColorFilter?) {
        filter = colorFilter
        for (i in 0 until images.size()) images.valueAt(i).paint.colorFilter = colorFilter
    }

    fun clear() {
        for (i in 0 until images.size()) images.valueAt(i).bitmap.recycle()
        images.clear()
        bytes = 0L
    }
}

/**
 * One open PDF. All work happens on PdfWorker; results come back on the main thread through
 * Callbacks, and never after close().
 */
class PdfBook(context: Context, private val callbacks: Callbacks) {

    interface Callbacks {
        fun onOpened(pages: Int, aspect: Float)
        fun onFailed(error: Int)
        fun onPageReady(image: PageImage)
        fun onPageDone(index: Int, width: Int, height: Int, failed: Boolean)
        fun onDetailReady(seq: Int, bitmap: Bitmap)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var closed = false

    /** Pages the reader still wants and the sheet size they are drawn at; older requests are skipped. */
    @Volatile
    var wanted: IntArray = IntArray(0)

    @Volatile
    var sheetW = 0

    @Volatile
    var sheetH = 0

    @Volatile
    var detailSeq = 0

    // Used on the PDF thread only.
    private var renderer: PdfRenderer? = null
    private var tempFile: File? = null
    private val transform = Matrix()
    private val whitePaint = Paint().apply { color = Color.WHITE }

    /** Opens a document from another app (uri) or a private copy in the cache (file). */
    fun open(uri: Uri?, file: File?) = PdfWorker.run {
        if (closed) return@run
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = if (file != null) {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } else if (uri != null) {
                app.contentResolver.openFileDescriptor(uri, "r")
            } else {
                null
            }
        } catch (e: SecurityException) {
            pfd = null
        } catch (e: FileNotFoundException) {
            pfd = null
        } catch (e: Exception) {
            pfd = null
        }
        if (pfd == null) {
            fail(ERROR_ACCESS)
            return@run
        }
        // Some apps hand over a stream instead of a file. The PDF engine needs to jump around in
        // the file, so such a stream is copied into the cache first.
        if (pfd.statSize < 0) {
            val copy = File(File(app.cacheDir, "books"), "stream-" + System.nanoTime() + ".pdf")
            try {
                copy.parentFile?.mkdirs()
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    copy.outputStream().use { input.copyTo(it) }
                }
                tempFile = copy
                pfd = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: Exception) {
                copy.delete()
                fail(ERROR_ACCESS)
                return@run
            }
        }
        val opened = try {
            PdfRenderer(pfd!!)
        } catch (e: SecurityException) {
            closeQuietly(pfd)
            fail(ERROR_PASSWORD)
            return@run
        } catch (e: IOException) {
            closeQuietly(pfd)
            fail(ERROR_DAMAGED)
            return@run
        } catch (e: Exception) {
            closeQuietly(pfd)
            fail(ERROR_DAMAGED)
            return@run
        }
        if (closed) {
            closeRenderer(opened)
            return@run
        }
        renderer = opened
        val count = try {
            opened.pageCount
        } catch (e: Exception) {
            0
        }
        if (count <= 0) {
            fail(ERROR_DAMAGED)
            return@run
        }
        val aspect = typicalAspect(opened, count).coerceIn(0.3f, 3f)
        main.post { if (!closed) callbacks.onOpened(count, aspect) }
    }

    /**
     * The usual page shape, from a few pages spread over the book. A cover or a fold-out of another
     * size then does not set the shape for every page; odd pages are fitted onto the sheet instead.
     */
    private fun typicalAspect(r: PdfRenderer, count: Int): Float {
        val picks = intArrayOf(0, 1, 2, count / 3, count / 2, 2 * count / 3, count - 1)
        val found = FloatArray(picks.size)
        var n = 0
        for ((i, index) in picks.withIndex()) {
            if (index < 0 || index >= count || (i > 0 && picks.indexOf(index) < i)) continue
            try {
                val page = r.openPage(index)
                try {
                    if (page.width > 0 && page.height > 0) found[n++] = page.width.toFloat() / page.height
                } finally {
                    page.close()
                }
            } catch (e: Exception) {
                // Skip a page that cannot be read.
            }
        }
        if (n == 0) return DEFAULT_ASPECT
        found.sort(0, n)
        return found[n / 2]
    }

    private fun fail(error: Int) {
        main.post { if (!closed) callbacks.onFailed(error) }
    }

    private fun isWanted(index: Int): Boolean {
        val list = wanted
        for (v in list) if (v == index) return true
        return false
    }

    /** Renders one page fitted (aspect kept, centred) on a white sheet of w x h pixels. */
    fun render(index: Int, w: Int, h: Int) = PdfWorker.run {
        val r = renderer
        if (closed || r == null || w != sheetW || h != sheetH || !isWanted(index) || index >= r.pageCount) {
            done(index, w, h, false)
            return@run
        }
        var result: Bitmap? = null
        for (factor in SCALES) {
            var bmp: Bitmap? = null
            try {
                bmp = Bitmap.createBitmap(
                    max(1, (w * factor).toInt()), max(1, (h * factor).toInt()), Bitmap.Config.ARGB_8888
                )
                drawPage(r, index, bmp, 0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), null)
                result = bmp
                break
            } catch (e: OutOfMemoryError) {
                // Try again smaller: a softer page is better than none.
                bmp?.recycle()
            } catch (e: Exception) {
                bmp?.recycle()
                break
            }
        }
        val bmp = result
        if (bmp == null) {
            done(index, w, h, true)
            return@run
        }
        val image = PageImage(index, bmp, w, h)
        main.post {
            if (closed) {
                bmp.recycle()
            } else {
                callbacks.onPageReady(image)
                callbacks.onPageDone(index, w, h, false)
            }
        }
    }

    private fun done(index: Int, w: Int, h: Int, failed: Boolean) {
        main.post { if (!closed) callbacks.onPageDone(index, w, h, failed) }
    }

    /** Draws a page fitted into the box (x, y, w, h) of the bitmap, on white. */
    private fun drawPage(r: PdfRenderer, index: Int, bmp: Bitmap, x: Float, y: Float, w: Float, h: Float, clip: Rect?) {
        val page = r.openPage(index)
        try {
            val pw = page.width.coerceAtLeast(1).toFloat()
            val ph = page.height.coerceAtLeast(1).toFloat()
            val fit = min(w / pw, h / ph)
            val dx = x + (w - pw * fit) / 2f
            val dy = y + (h - ph * fit) / 2f
            if (clip == null) {
                bmp.eraseColor(Color.WHITE)
            } else {
                Canvas(bmp).drawRect(clip, whitePaint)
            }
            transform.setScale(fit, fit)
            transform.postTranslate(dx, dy)
            page.render(bmp, clip, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } finally {
            page.close()
        }
    }

    /**
     * Renders the zoomed pages sharply into one bitmap the size of the view. rects holds, for each
     * page, the sheet's left, top, right and bottom in view pixels.
     */
    fun renderDetail(seq: Int, viewW: Int, viewH: Int, pages: IntArray, rects: FloatArray, count: Int) = PdfWorker.run {
        val r = renderer
        if (closed || r == null || seq != detailSeq || viewW <= 0 || viewH <= 0) return@run
        val bmp = try {
            Bitmap.createBitmap(viewW, viewH, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            return@run
        }
        var drawn = false
        try {
            for (i in 0 until count) {
                if (closed || seq != detailSeq) break
                val x0 = rects[i * 4]
                val y0 = rects[i * 4 + 1]
                val x1 = rects[i * 4 + 2]
                val y1 = rects[i * 4 + 3]
                val clip = Rect(
                    max(0, floor(x0).toInt()), max(0, floor(y0).toInt()),
                    min(viewW, ceil(x1).toInt()), min(viewH, ceil(y1).toInt())
                )
                if (clip.width() <= 0 || clip.height() <= 0) continue
                if (pages[i] < 0 || pages[i] >= r.pageCount) continue
                drawPage(r, pages[i], bmp, x0, y0, x1 - x0, y1 - y0, clip)
                drawn = true
            }
        } catch (e: Throwable) {
            drawn = false
        }
        if (!drawn || closed || seq != detailSeq) {
            bmp.recycle()
            return@run
        }
        main.post {
            if (closed || seq != detailSeq) bmp.recycle() else callbacks.onDetailReady(seq, bmp)
        }
    }

    /** Saves a small picture of page 1 for the Books screen. */
    fun makeCover(dest: File) = PdfWorker.run {
        val r = renderer
        if (closed || r == null) return@run
        BookLibrary.writeCover(r, dest)
    }

    /** Stops all work and closes the file. Safe to call more than once. */
    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        PdfWorker.run {
            renderer?.let { closeRenderer(it) }
            renderer = null
            tempFile?.delete()
            tempFile = null
        }
    }

    private fun closeRenderer(r: PdfRenderer) {
        try {
            // The renderer owns the file descriptor and closes it too.
            r.close()
        } catch (e: Exception) {
            // Already closed.
        }
    }

    private fun closeQuietly(pfd: ParcelFileDescriptor?) {
        try {
            pfd?.close()
        } catch (e: Exception) {
            // Nothing left to release.
        }
    }

    companion object {
        const val ERROR_ACCESS = 1
        const val ERROR_PASSWORD = 2
        const val ERROR_DAMAGED = 3
        private const val DEFAULT_ASPECT = 0.7071f
        private val SCALES = floatArrayOf(1f, 0.75f, 0.5f, 0.35f)
    }
}
