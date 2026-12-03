package io.github.andrasulthan.omninote

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.math.max

/**
 * Reads a PDF like a paper book: full screen, pages that curl when turned, two facing pages in
 * landscape, paper colours, bookmarks, and the last page remembered.
 */
class BookActivity : Activity(), PageCurlView.Listener, PdfBook.Callbacks {

    private lateinit var p: Ui.Palette
    private lateinit var root: FrameLayout
    private lateinit var curl: PageCurlView
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var pageLabel: TextView
    private lateinit var leftLabel: TextView
    private lateinit var backChip: TextView
    private lateinit var seek: SeekBar
    private lateinit var ribbonButton: RibbonButton
    private lateinit var loadingView: TextView
    private lateinit var cache: PageCache
    private var book: PdfBook? = null

    private var bookKey = ""
    private var bookUri: Uri? = null
    private var bookFile: File? = null
    private var bookTitle = ""
    private var listed = false
    private var savedMarks: Set<Int> = emptySet()

    private var opened = false
    private var pageCount = 0
    private var currentPage = 0
    private var marks = BooleanArray(0)
    private var barsShown = true
    private var readingTheme = BookLibrary.THEME_PAPER
    private var seekTracking = false
    private var errorShown = false
    private var pageErrorShown = false
    private var volumeKeys = true

    // Pages left by a jump (slider, go to page, bookmark), newest last, so a mistaken jump can be undone.
    private val history = IntArray(3)
    private var historyCount = 0
    private val saveTask = Runnable { saveProgress() }

    private val requested = HashSet<Int>()
    private val failedPages = HashSet<Int>()
    private var sheetWidth = 0
    private var sheetHeight = 0
    private var wantedPages = IntArray(0)
    private var wantedCount = 0
    private var detailSeq = 0
    private val detailPages = IntArray(2)
    private val detailRects = FloatArray(8)
    private val range = IntArray(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        p = Ui.palette(this)
        readingTheme = BookLibrary.theme(this)
        volumeKeys = BookLibrary.volumeKeys(this)
        if (!resolveSource()) {
            Toast.makeText(this, R.string.book_error_damaged, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val entry = BookLibrary.find(this, bookKey)
        if (entry != null) {
            savedMarks = HashSet(entry.marks)
            if (entry.listed) listed = true
            if (bookTitle.isBlank()) bookTitle = entry.title
        }
        if (bookTitle.isBlank()) bookTitle = getString(R.string.book_untitled)
        val restored = savedInstanceState?.getInt(KEY_PAGE, -1) ?: -1
        val asked = intent.getIntExtra(EXTRA_PAGE, -1)
        // Only this once: coming back to the screen later keeps the page reached.
        intent.removeExtra(EXTRA_PAGE)
        currentPage = when {
            restored >= 0 -> restored
            asked >= 0 -> asked
            else -> entry?.page ?: 0
        }
        barsShown = savedInstanceState?.getBoolean(KEY_BARS, true) ?: true
        savedInstanceState?.getIntArray(KEY_HISTORY)?.let { kept ->
            historyCount = kept.size.coerceAtMost(history.size)
            System.arraycopy(kept, kept.size - historyCount, history, 0, historyCount)
        }

        cache = PageCache(memoryBudget())
        buildUi()
        setUpWindow()
        applyBrightness()
        applyTheme()
        showBars(barsShown, false)

        book = PdfBook(this, this).also { it.open(bookUri, bookFile) }
    }

    /** Works out what to open: a document from another app, or a private copy of a note attachment. */
    private fun resolveSource(): Boolean {
        val path = intent.getStringExtra(EXTRA_FILE)
        if (path != null) {
            val file = File(path)
            val dir = File(cacheDir, "books")
            // Only copies OmniNote made itself; this screen can be started by other apps.
            val inside = try {
                file.canonicalPath.startsWith(dir.canonicalPath + File.separator)
            } catch (e: Exception) {
                false
            }
            if (!inside || !file.isFile) return false
            bookFile = file
            bookKey = intent.getStringExtra(EXTRA_KEY)?.takeIf { it.startsWith("note:") } ?: ("file:" + file.name)
            bookTitle = intent.getStringExtra(EXTRA_TITLE) ?: BookLibrary.cleanTitle(file.name)
            listed = false
            return true
        }
        val uri = intent.data ?: return false
        if (uri.scheme != "content") return false
        bookUri = uri
        bookKey = uri.toString()
        // Keep access for good when the other app allows it; only then does the book join the library.
        listed = BookLibrary.keepAccess(this, uri)
        bookTitle = intent.getStringExtra(EXTRA_TITLE) ?: (BookLibrary.displayName(this, uri) ?: "")
        return true
    }

    private fun memoryBudget(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mb = if (am.isLowRamDevice) 24L else (am.memoryClass / 3L).coerceIn(32L, 128L)
        return mb * 1024L * 1024L
    }

    // ---------- Screen ----------

    private fun buildUi() {
        val pad = Ui.dp(this, 12f)
        val small = Ui.dp(this, 6f)
        val icon = Ui.dp(this, 44f)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val barColor = (p.surface and 0x00FFFFFF) or (0xF2 shl 24)

        root = FrameLayout(this)
        curl = PageCurlView(this)
        curl.listener = this
        curl.cache = cache
        root.addView(curl, FrameLayout.LayoutParams(match, match))

        loadingView = Ui.text(this, 13f, 0xFF8A8A8A.toInt()).apply {
            text = getString(R.string.book_loading)
            gravity = Gravity.CENTER
        }
        root.addView(loadingView, FrameLayout.LayoutParams(match, match))

        // Top bar: ←  Title  ribbon  ⋯
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ColorDrawable(barColor)
            // Taps on the bar must not reach the pages underneath.
            isClickable = true
        }
        val back = Ui.text(this, 22f, p.text).apply {
            text = "←"
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.back)
            setOnClickListener { finish() }
        }
        titleView = Ui.text(this, 15f, p.text, bold = true).apply {
            text = bookTitle
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(Ui.dp(context, 4f), 0, Ui.dp(context, 8f), 0)
        }
        ribbonButton = RibbonButton(this, p.text).apply {
            contentDescription = getString(R.string.book_bookmark_add)
            setOnClickListener { toggleBookmark() }
        }
        val more = Ui.text(this, 24f, p.text).apply {
            text = "⋯"
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.more)
            setOnClickListener { showMenu(it) }
        }
        topBar.addView(back, LinearLayout.LayoutParams(icon, icon))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, wrap, 1f))
        topBar.addView(ribbonButton, LinearLayout.LayoutParams(icon, icon))
        topBar.addView(more, LinearLayout.LayoutParams(icon, icon))
        root.addView(topBar, FrameLayout.LayoutParams(match, wrap, Gravity.TOP))

        // Bottom bar: [← PAGE 12]
        //             12 / 340  ───●────  328 left
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ColorDrawable(barColor)
            isClickable = true
        }
        val pageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backChip = Ui.text(this, 12f, p.text, bold = true).apply {
            setAllCaps(true)
            letterSpacing = 0.06f
            background = Ui.rounded(Color.TRANSPARENT, p.text, Ui.dp(context, 16f).toFloat(), Ui.dp(context, 1f))
            setPadding(Ui.dp(context, 12f), Ui.dp(context, 7f), Ui.dp(context, 12f), Ui.dp(context, 7f))
            visibility = View.GONE
            setOnClickListener { jumpBack() }
        }
        leftLabel = Ui.text(this, 12f, p.muted).apply {
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(Ui.dp(context, 8f), 0, Ui.dp(context, 4f), 0)
        }
        pageLabel = Ui.text(this, 13f, p.text, bold = true).apply {
            minWidth = Ui.dp(context, 64f)
            setPadding(Ui.dp(context, 4f), 0, Ui.dp(context, 8f), 0)
        }
        seek = SeekBar(this).apply {
            max = 0
            progressTintList = ColorStateList.valueOf(Ui.RED)
            thumbTintList = ColorStateList.valueOf(p.text)
            progressBackgroundTintList = ColorStateList.valueOf(p.muted)
            contentDescription = getString(R.string.book_menu_goto)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (fromUser && pageCount > 0) {
                    pageLabel.text = getString(R.string.book_page, value + 1, pageCount)
                    leftLabel.text = leftText(pageCount - 1 - value)
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                seekTracking = true
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                seekTracking = false
                if (opened) jumpFar(bar.progress)
                updatePageUi()
            }
        })
        pageRow.addView(pageLabel, LinearLayout.LayoutParams(wrap, icon))
        pageRow.addView(seek, LinearLayout.LayoutParams(0, icon, 1f))
        pageRow.addView(leftLabel, LinearLayout.LayoutParams(wrap, icon))
        bottomBar.addView(backChip, LinearLayout.LayoutParams(wrap, wrap).apply {
            topMargin = small
            bottomMargin = small
        })
        bottomBar.addView(pageRow, LinearLayout.LayoutParams(match, wrap))
        root.addView(bottomBar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        topBar.setPadding(pad, small, pad, small)
        bottomBar.setPadding(pad, small, pad, small)
        root.setOnApplyWindowInsetsListener { _, insets ->
            applyInsets(insets, pad, small)
            insets
        }
        setContentView(root)
    }

    /**
     * The bars keep clear of the status and navigation bars (as if those were shown, so nothing moves
     * when they come and go); the pages only keep clear of a camera cutout.
     */
    @Suppress("DEPRECATION")
    private fun applyInsets(insets: WindowInsets, pad: Int, small: Int) {
        var barL: Int
        var barT: Int
        var barR: Int
        var barB: Int
        var cutL = 0
        var cutT = 0
        var cutR = 0
        var cutB = 0
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            barL = bars.left
            barT = bars.top
            barR = bars.right
            barB = bars.bottom
            cutL = cut.left
            cutT = cut.top
            cutR = cut.right
            cutB = cut.bottom
        } else {
            barL = insets.stableInsetLeft
            barT = insets.stableInsetTop
            barR = insets.stableInsetRight
            barB = insets.stableInsetBottom
            if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.let {
                    cutL = it.safeInsetLeft
                    cutT = it.safeInsetTop
                    cutR = it.safeInsetRight
                    cutB = it.safeInsetBottom
                }
                barL = max(barL, cutL)
                barT = max(barT, cutT)
                barR = max(barR, cutR)
                barB = max(barB, cutB)
            }
        }
        topBar.setPadding(pad + barL, small + barT, pad + barR, small)
        bottomBar.setPadding(pad + barL, small, pad + barR, small + barB)
        curl.setSafeInsets(cutL, cutT, cutR, cutB)
    }

    @Suppress("DEPRECATION")
    private fun setUpWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                val attrs = window.attributes
                attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = attrs
            }
            if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
            window.statusBarColor = Color.TRANSPARENT
            // Android 8.0 cannot draw dark navigation buttons, so keep a dark veil behind the white ones.
            window.navigationBarColor = if (Build.VERSION.SDK_INT >= 27) Color.TRANSPARENT else 0x66000000
        } catch (e: Exception) {
            // Some phones refuse; reading still works with the usual bars.
        }
    }

    /** Full screen while reading; the system bars come back together with the reader's own bars. */
    @Suppress("DEPRECATION")
    private fun applySystemBars(show: Boolean) {
        val lightIcons = show && !Ui.isNight(this)
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val c = window.insetsController ?: return
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (show) c.show(WindowInsets.Type.systemBars()) else c.hide(WindowInsets.Type.systemBars())
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                c.setSystemBarsAppearance(if (lightIcons) mask else 0, mask)
            } else {
                var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                if (!show) {
                    flags = flags or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                } else if (lightIcons) {
                    flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    if (Build.VERSION.SDK_INT >= 27) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
                window.decorView.systemUiVisibility = flags
            }
        } catch (e: Exception) {
            // Keep whatever the phone shows.
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Dialogs and the lock screen bring the system bars back on older Android versions.
        if (hasFocus) applySystemBars(barsShown)
    }

    private fun showBars(show: Boolean, animate: Boolean) {
        barsShown = show
        for (bar in arrayOf<View>(topBar, bottomBar)) {
            bar.animate().cancel()
            if (show) {
                bar.visibility = View.VISIBLE
                if (animate) bar.animate().alpha(1f).setDuration(BAR_MS).start() else bar.alpha = 1f
            } else if (animate) {
                bar.animate().alpha(0f).setDuration(BAR_MS).withEndAction {
                    if (!barsShown) bar.visibility = View.GONE
                }.start()
            } else {
                bar.alpha = 0f
                bar.visibility = View.GONE
            }
        }
        applySystemBars(show)
    }

    // ---------- Reading theme ----------

    private fun applyTheme() {
        val desk: Int
        val paper: Int
        val filter: ColorFilter?
        when (readingTheme) {
            BookLibrary.THEME_WHITE -> {
                desk = 0xFF1C1C1C.toInt()
                paper = Color.WHITE
                filter = null
            }
            BookLibrary.THEME_NIGHT -> {
                // Light text on near-black.
                desk = Color.BLACK
                paper = 0xFF141414.toInt()
                filter = nightInk(0xFFD6D1C7.toInt(), paper)
            }
            BookLibrary.THEME_DUSK -> {
                // Night light: amber text on warm dark paper, with little blue left for late reading.
                desk = 0xFF0B0805.toInt()
                paper = 0xFF1E1710.toInt()
                filter = nightInk(0xFFDDBF8C.toInt(), paper)
            }
            else -> {
                desk = 0xFF24211D.toInt()
                paper = 0xFFF5EFE0.toInt()
                filter = inkOnPaper(0xFF2B2722.toInt(), paper)
            }
        }
        root.setBackgroundColor(desk)
        window.setBackgroundDrawable(ColorDrawable(desk))
        cache.setFilter(filter)
        curl.setTheme(desk, paper, filter)
    }

    /** Maps black on a page to ink and white to paper, with every colour in between scaled along. */
    private fun inkOnPaper(ink: Int, paper: Int): ColorFilter {
        val ir = Color.red(ink).toFloat()
        val ig = Color.green(ink).toFloat()
        val ib = Color.blue(ink).toFloat()
        val sr = (Color.red(paper) - ir) / 255f
        val sg = (Color.green(paper) - ig) / 255f
        val sb = (Color.blue(paper) - ib) / 255f
        return ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    sr, 0f, 0f, 0f, ir,
                    0f, sg, 0f, 0f, ig,
                    0f, 0f, sb, 0f, ib,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    }

    /**
     * Dark pages that keep their colours: lightness is turned round (white paper becomes dark, black
     * text light) but every hue stays, so photos and diagrams look dim rather than like negatives.
     * Inverting RGB also turns the hue by 180 degrees; a 180 degree hue rotation turns it back.
     * Black then maps to ink and white to paper.
     */
    private fun nightInk(ink: Int, paper: Int): ColorFilter {
        val m = FloatArray(20)
        for (row in 0 until 3) {
            val shift = 16 - 8 * row
            val i = (ink shr shift and 0xFF).toFloat()
            val scale = (i - (paper shr shift and 0xFF)) / 255f
            for (col in 0 until 3) m[row * 5 + col] = -scale * HUE_180[row * 3 + col]
            m[row * 5 + 4] = i
        }
        m[18] = 1f
        return ColorMatrixColorFilter(m)
    }

    private fun chooseTheme() {
        val names = arrayOf(
            getString(R.string.book_theme_paper),
            getString(R.string.book_theme_white),
            getString(R.string.book_theme_night),
            getString(R.string.book_theme_dusk)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.book_menu_theme)
            .setSingleChoiceItems(names, readingTheme) { dialog, which ->
                readingTheme = which
                BookLibrary.setTheme(this, which)
                applyTheme()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applyBrightness() {
        val value = BookLibrary.brightness(this)
        try {
            val attrs = window.attributes
            attrs.screenBrightness = if (value < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else value
            window.attributes = attrs
        } catch (e: Exception) {
            // Keep the system brightness.
        }
    }

    /** A brightness for reading only; the rest of the phone keeps its own. */
    private fun chooseBrightness() {
        val start = BookLibrary.brightness(this)
        val slider = SeekBar(this).apply {
            max = 100
            progress = if (start < 0f) 50 else (start * 100f).toInt()
            progressTintList = ColorStateList.valueOf(Ui.RED)
            thumbTintList = ColorStateList.valueOf(p.text)
            contentDescription = getString(R.string.book_menu_brightness)
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                BookLibrary.setBrightness(this@BookActivity, value.coerceAtLeast(1) / 100f)
                applyBrightness()
            }

            override fun onStartTrackingTouch(bar: SeekBar) {}

            override fun onStopTrackingTouch(bar: SeekBar) {}
        })
        val box = FrameLayout(this)
        val pad = Ui.dp(this, 20f)
        box.setPadding(pad, pad, pad, 0)
        box.addView(slider)
        AlertDialog.Builder(this)
            .setTitle(R.string.book_menu_brightness)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.book_brightness_system) { _, _ ->
                BookLibrary.setBrightness(this, -1f)
                applyBrightness()
            }
            .show()
    }

    // ---------- Pages ----------

    private fun requestMissing() {
        val b = book ?: return
        if (!opened || sheetWidth == 0 || sheetHeight == 0) return
        for (i in 0 until wantedCount) {
            val index = wantedPages[i]
            if (cache.has(index) || index in requested || index in failedPages) continue
            requested.add(index)
            b.render(index, sheetWidth, sheetHeight)
        }
    }

    override fun onSheetSize(width: Int, height: Int) {
        sheetWidth = width
        sheetHeight = height
        book?.sheetW = width
        book?.sheetH = height
        // Pages rendered for the old size would look stretched; the view asks for new ones next.
        cache.clear()
        requested.clear()
        failedPages.clear()
    }

    override fun onPagesWanted(pages: IntArray, count: Int) {
        wantedPages = pages.copyOf(count)
        wantedCount = count
        book?.wanted = wantedPages
        for (i in count - 1 downTo 0) cache.touch(wantedPages[i])
        cache.trim(wantedPages, wantedCount)
        requestMissing()
    }

    override fun onPageChanged(page: Int) {
        currentPage = page
        // Reading back to where a jump started makes its "back" chip pointless.
        curl.visibleRange(range)
        while (historyCount > 0 && history[historyCount - 1] in range[0]..range[1]) historyCount--
        updatePageUi()
        // Saved a moment later, so a turn never waits on the library being written.
        root.removeCallbacks(saveTask)
        root.postDelayed(saveTask, SAVE_DELAY_MS)
    }

    /** A jump that skips pages; where it started is kept so it can be undone. */
    private fun jumpFar(page: Int) {
        if (!opened) return
        val from = currentPage
        curl.jumpTo(page)
        curl.visibleRange(range)
        if (from in range[0]..range[1]) return
        if (historyCount == history.size) {
            System.arraycopy(history, 1, history, 0, history.size - 1)
            historyCount--
        }
        history[historyCount++] = from
        updatePageUi()
    }

    private fun jumpBack() {
        if (!opened || historyCount == 0) return
        curl.jumpTo(history[--historyCount])
        updatePageUi()
    }

    private fun leftText(left: Int): String =
        if (left <= 0) getString(R.string.book_last_page) else getString(R.string.book_left, left)

    override fun onCenterTap() {
        showBars(!barsShown, true)
    }

    override fun onTurnStarted() {
        if (barsShown) showBars(false, true)
    }

    override fun onZoomSettled() {
        val b = book ?: return
        val n = curl.detailParts(detailPages, detailRects)
        if (n == 0) return
        detailSeq++
        b.detailSeq = detailSeq
        b.renderDetail(detailSeq, curl.width, curl.height, detailPages.copyOf(), detailRects.copyOf(), n)
    }

    // ---------- PDF results ----------

    override fun onOpened(pages: Int, aspect: Float) {
        if (isDestroyed) return
        opened = true
        pageCount = pages
        loadingView.visibility = View.GONE
        marks = BooleanArray(pages)
        for (m in savedMarks) if (m in 0 until pages) marks[m] = true
        currentPage = currentPage.coerceIn(0, pages - 1)
        seek.max = max(0, pages - 1)
        curl.setMarks(marks)
        curl.setBook(pages, aspect, currentPage)
        updatePageUi()
        saveProgress()
        if (listed) {
            val cover = BookLibrary.coverFile(this, bookKey)
            if (!cover.exists()) book?.makeCover(cover)
        }
    }

    override fun onFailed(error: Int) {
        if (errorShown || isFinishing || isDestroyed) return
        errorShown = true
        loadingView.visibility = View.GONE
        val message = when (error) {
            PdfBook.ERROR_ACCESS -> R.string.book_error_access
            PdfBook.ERROR_PASSWORD -> R.string.book_error_password
            else -> R.string.book_error_damaged
        }
        showBars(true, false)
        AlertDialog.Builder(this)
            .setTitle(bookTitle)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    override fun onPageReady(image: PageImage) {
        if (isDestroyed || image.sheetW != sheetWidth || image.sheetH != sheetHeight) {
            image.bitmap.recycle()
            return
        }
        cache.put(image, wantedPages, wantedCount)
        curl.invalidate()
    }

    override fun onPageDone(index: Int, width: Int, height: Int, failed: Boolean) {
        if (isDestroyed || width != sheetWidth || height != sheetHeight) return
        requested.remove(index)
        if (failed) {
            failedPages.add(index)
            if (!pageErrorShown) {
                pageErrorShown = true
                Toast.makeText(this, R.string.book_error_page, Toast.LENGTH_SHORT).show()
            }
        } else if (!cache.has(index)) {
            // Skipped because it was no longer needed; it may be needed again by now.
            requestMissing()
        }
    }

    override fun onDetailReady(seq: Int, bitmap: Bitmap) {
        if (isDestroyed || seq != detailSeq) {
            bitmap.recycle()
            return
        }
        curl.setDetail(bitmap)
    }

    // ---------- Bars, bookmarks, menu ----------

    private fun updatePageUi() {
        if (!opened || pageCount == 0) return
        curl.visibleRange(range)
        val label = if (range[0] == range[1]) {
            getString(R.string.book_page, range[0] + 1, pageCount)
        } else {
            getString(R.string.book_pages, range[0] + 1, range[1] + 1, pageCount)
        }
        if (!seekTracking) {
            pageLabel.text = label
            seek.progress = currentPage
            leftLabel.text = leftText(pageCount - 1 - range[1])
        }
        if (historyCount > 0) {
            backChip.text = getString(R.string.book_back_to, history[historyCount - 1] + 1)
            backChip.visibility = View.VISIBLE
        } else {
            backChip.visibility = View.GONE
        }
        curl.contentDescription = label
        val marked = isMarked(range[0]) || isMarked(range[1])
        ribbonButton.on = marked
        ribbonButton.contentDescription = getString(
            if (marked) R.string.book_bookmark_remove else R.string.book_bookmark_add
        )
    }

    private fun isMarked(page: Int): Boolean = page in marks.indices && marks[page]

    /** Marks the page in view, or removes the marks from the pages in view. */
    private fun toggleBookmark() {
        if (!opened) return
        curl.visibleRange(range)
        if (isMarked(range[0]) || isMarked(range[1])) {
            if (range[0] in marks.indices) marks[range[0]] = false
            if (range[1] in marks.indices) marks[range[1]] = false
            Toast.makeText(this, R.string.book_bookmark_removed, Toast.LENGTH_SHORT).show()
        } else if (currentPage in marks.indices) {
            marks[currentPage] = true
            Toast.makeText(this, getString(R.string.book_bookmark_added, currentPage + 1), Toast.LENGTH_SHORT).show()
        }
        curl.setMarks(marks)
        updatePageUi()
        saveProgress()
    }

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val menu = popup.menu
        menu.add(0, MENU_BOOKMARKS, 0, R.string.book_menu_bookmarks)
        menu.add(0, MENU_GOTO, 1, R.string.book_menu_goto)
        menu.add(0, MENU_THEME, 2, R.string.book_menu_theme)
        menu.add(0, MENU_BRIGHTNESS, 3, R.string.book_menu_brightness)
        menu.add(0, MENU_VOLUME, 4, R.string.book_menu_volume).setCheckable(true).setChecked(volumeKeys)
        menu.add(0, MENU_LIBRARY, 5, R.string.menu_books)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_BOOKMARKS -> showBookmarks()
                MENU_GOTO -> askPage()
                MENU_THEME -> chooseTheme()
                MENU_BRIGHTNESS -> chooseBrightness()
                MENU_VOLUME -> {
                    volumeKeys = !volumeKeys
                    BookLibrary.setVolumeKeys(this, volumeKeys)
                }
                MENU_LIBRARY -> {
                    startActivity(
                        Intent(this, BooksActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    )
                    finish()
                }
            }
            true
        }
        popup.show()
    }

    private fun showBookmarks() {
        if (!opened) return
        val pages = marks.indices.filter { marks[it] }
        if (pages.isEmpty()) {
            Toast.makeText(this, R.string.book_bookmarks_empty, Toast.LENGTH_LONG).show()
            return
        }
        val labels = pages.map { getString(R.string.book_bookmark_item, it + 1) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.book_menu_bookmarks)
            .setItems(labels) { _, which -> pages.getOrNull(which)?.let { jumpFar(it) } }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askPage() {
        if (!opened) return
        val total = pageCount
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.book_goto_hint, total)
            setText((currentPage + 1).toString())
            selectAll()
        }
        val box = LinearLayout(this).apply {
            val pad = Ui.dp(this@BookActivity, 20f)
            setPadding(pad, Ui.dp(this@BookActivity, 8f), pad, 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.book_menu_goto)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.book_go) { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n != null && opened) jumpFar((n - 1).coerceIn(0, total - 1))
            }
            .show()
    }

    // ---------- Keys ----------

    private fun isVolume(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isVolume(keyCode) && !volumeKeys) return super.onKeyDown(keyCode, event)
        val forward = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> true
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP -> false
            else -> return super.onKeyDown(keyCode, event)
        }
        if (!opened) return super.onKeyDown(keyCode, event)
        // Holding the key down does not flip through the whole book.
        if (event.repeatCount == 0) curl.turnBy(forward)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (opened && volumeKeys && isVolume(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    // ---------- Saving ----------

    private fun saveProgress() {
        if (!opened || bookKey.isEmpty()) return
        val entry = BookLibrary.find(this, bookKey) ?: BookLibrary.Book(
            key = bookKey,
            uri = null,
            title = bookTitle,
            page = 0,
            pages = 0,
            marks = java.util.TreeSet(),
            opened = 0L,
            listed = false
        )
        entry.uri = bookUri?.toString()
        entry.title = bookTitle
        entry.page = currentPage
        entry.pages = pageCount
        entry.marks.clear()
        for (i in marks.indices) if (marks[i]) entry.marks.add(i)
        entry.opened = System.currentTimeMillis()
        entry.listed = listed
        BookLibrary.save(this, entry)
    }

    override fun onPause() {
        super.onPause()
        // Leaving mid-turn: the page lands (or falls back) now, not half-curled on return.
        if (::curl.isInitialized) curl.settle()
        if (::root.isInitialized) root.removeCallbacks(saveTask)
        saveProgress()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Short of memory, or out of sight: keep only the pages needed to carry on reading.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && ::cache.isInitialized) {
            cache.shrink(wantedPages, wantedCount)
            if (::curl.isInitialized) curl.setDetail(null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_PAGE, currentPage)
        outState.putBoolean(KEY_BARS, barsShown)
        outState.putIntArray(KEY_HISTORY, history.copyOf(historyCount))
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::root.isInitialized) root.removeCallbacks(saveTask)
        book?.close()
        book = null
        // The screen is gone, so nothing draws these bitmaps any more.
        if (::curl.isInitialized) curl.setDetail(null)
        if (::cache.isInitialized) cache.clear()
    }

    /** The bookmark button: a ribbon outline, filled red when the page in view is marked. */
    class RibbonButton(ctx: Context, private val ink: Int) : View(ctx) {

        var on = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }

        private val shape = Path()
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = ctx.resources.displayMetrics.density * 1.6f
            color = ink
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.RED }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val d = resources.displayMetrics.density
            val rw = 12f * d
            val rh = 18f * d
            val x = (w - rw) / 2f
            val y = (h - rh) / 2f
            shape.rewind()
            shape.moveTo(x, y)
            shape.lineTo(x + rw, y)
            shape.lineTo(x + rw, y + rh)
            shape.lineTo(x + rw / 2f, y + rh - rw * 0.4f)
            shape.lineTo(x, y + rh)
            shape.close()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawPath(shape, if (on) fill else outline)
        }
    }

    companion object {
        const val EXTRA_TITLE = "book_title"
        const val EXTRA_FILE = "book_file"
        const val EXTRA_KEY = "book_key"

        /** Page to open at (0-based) instead of the one last read. */
        const val EXTRA_PAGE = "book_page"
        private const val SAVE_DELAY_MS = 700L
        private const val KEY_PAGE = "page"
        private const val KEY_BARS = "bars"
        private const val KEY_HISTORY = "history"
        private const val BAR_MS = 160L
        private const val MENU_BOOKMARKS = 1
        private const val MENU_GOTO = 2
        private const val MENU_THEME = 3
        private const val MENU_LIBRARY = 4
        private const val MENU_BRIGHTNESS = 5
        private const val MENU_VOLUME = 6

        /** 180 degree hue rotation, rows of R, G, B (each row sums to 1). */
        private val HUE_180 = floatArrayOf(
            -0.574f, 1.430f, 0.144f,
            0.426f, 0.430f, 0.144f,
            0.426f, 1.430f, -0.856f
        )
    }
}
