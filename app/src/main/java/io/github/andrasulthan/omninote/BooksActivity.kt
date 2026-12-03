package io.github.andrasulthan.omninote

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/** The PDF books the user reads in OmniNote, with their covers and how far along each one is. */
class BooksActivity : Activity() {

    private lateinit var p: Ui.Palette
    private lateinit var emptyView: View
    private val booksAdapter = BooksAdapter()
    private val covers = HashMap<String, Bitmap>()
    private val coversTried = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        p = Ui.palette(this)
        val pad = Ui.dp(this, 20f)
        val icon = Ui.dp(this, 44f)
        val match = ViewGroup.LayoutParams.MATCH_PARENT

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
            setPadding(pad, Ui.dp(context, 8f), pad, 0)
        }

        // Header: ←  BOOKS ●           +
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = Ui.text(this, 22f, p.text).apply {
            text = "←"
            contentDescription = getString(R.string.back)
            setPadding(0, pad / 2, pad, pad / 2)
            setOnClickListener { finish() }
        }
        val heading = Ui.text(this, 22f, p.text, bold = true).apply {
            text = getString(R.string.menu_books).uppercase()
            letterSpacing = 0.12f
        }
        val dot = Ui.dp(this, 7f)
        val add = Ui.text(this, 28f, p.text).apply {
            text = "+"
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.books_open)
            setOnClickListener { pickPdf() }
        }
        bar.addView(back)
        bar.addView(heading)
        bar.addView(Ui.dot(this), LinearLayout.LayoutParams(dot, dot).apply { marginStart = dot })
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(add, LinearLayout.LayoutParams(icon, icon))

        val list = ListView(this).apply {
            divider = ColorDrawable(p.border)
            dividerHeight = Ui.dp(context, 1f)
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(0, Ui.dp(context, 8f), 0, Ui.dp(context, 40f))
            adapter = booksAdapter
            onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
                booksAdapter.items.getOrNull(position)?.let { openBook(it) }
            }
            onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, position, _ ->
                booksAdapter.items.getOrNull(position)?.let { bookMenu(it) }
                true
            }
        }

        // Empty shelf: a word of welcome and the one thing to do.
        val side = Ui.dp(this, 12f)
        val emptyTitle = Ui.text(this, 15f, p.text, bold = true).apply {
            text = getString(R.string.books_empty_title)
            setAllCaps(true)
            letterSpacing = 0.1f
            gravity = Gravity.CENTER
        }
        val emptyBody = Ui.text(this, 13f, p.muted).apply {
            text = getString(R.string.books_empty)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            setPadding(0, side, 0, side * 2)
        }
        val emptyButton = Ui.text(this, 13f, p.text, bold = true).apply {
            text = getString(R.string.books_open)
            setAllCaps(true)
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            background = Ui.rounded(p.surface, p.text, Ui.dp(context, 22f).toFloat(), Ui.dp(context, 1f))
            setPadding(side * 2, side, side * 2, side)
            setOnClickListener { pickPdf() }
        }
        emptyView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(side, 0, side, Ui.dp(context, 60f))
            visibility = View.GONE
            addView(emptyTitle)
            addView(emptyBody)
            addView(emptyButton)
        }

        val body = FrameLayout(this)
        body.addView(list, FrameLayout.LayoutParams(match, match))
        body.addView(emptyView, FrameLayout.LayoutParams(match, match))

        root.addView(bar)
        root.addView(body, LinearLayout.LayoutParams(match, 0, 1f))
        Ui.applyInsets(root)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        val books = BookLibrary.listed(this)
        booksAdapter.items = books
        booksAdapter.notifyDataSetChanged()
        emptyView.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE
        // Try missing covers again: the reader may have drawn them meanwhile.
        coversTried.retainAll(covers.keys)
        loadCovers(books)
    }

    /** Covers come from the cache, or are drawn from page 1 when missing. */
    private fun loadCovers(books: List<BookLibrary.Book>) {
        val app = applicationContext
        for (book in books) {
            val key = book.key
            if (covers.containsKey(key) || !coversTried.add(key)) continue
            val file = BookLibrary.coverFile(this, key)
            val uri = book.uri
            PdfWorker.run {
                var bitmap = if (file.exists()) BitmapFactory.decodeFile(file.path) else null
                if (bitmap == null && uri != null) {
                    drawCover(app, Uri.parse(uri), file)
                    if (file.exists()) bitmap = BitmapFactory.decodeFile(file.path)
                }
                if (bitmap != null) {
                    val ready = bitmap
                    runOnUiThread {
                        if (!isDestroyed) {
                            covers[key] = ready
                            booksAdapter.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
    }

    /** Runs on PdfWorker. A book that cannot be opened simply has no cover. */
    private fun drawCover(app: Context, uri: Uri, file: java.io.File) {
        val pfd = try {
            app.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            null
        } ?: return
        if (pfd.statSize < 0) {
            // A stream: the reader copies it when the book is opened; no cover until then.
            try {
                pfd.close()
            } catch (e: Exception) {
                // Nothing to release.
            }
            return
        }
        val renderer = try {
            PdfRenderer(pfd)
        } catch (e: Exception) {
            try {
                pfd.close()
            } catch (x: Exception) {
                // Nothing to release.
            }
            return
        }
        try {
            BookLibrary.writeCover(renderer, file)
        } catch (e: Exception) {
            // No cover for this one.
        } catch (e: OutOfMemoryError) {
            // No cover for this one.
        } finally {
            try {
                renderer.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pickPdf() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/pdf")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        try {
            startActivityForResult(pick, REQ_PICK)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.books_no_picker, Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // Lasting access lets the book stay in the list; the reader adds it once it opens.
        BookLibrary.keepAccess(this, uri)
        startActivity(Intent(this, BookActivity::class.java).setData(uri))
    }

    private fun openBook(book: BookLibrary.Book, fromStart: Boolean = false) {
        val uri = book.uri ?: return
        val open = Intent(this, BookActivity::class.java)
            .setData(Uri.parse(uri))
            .putExtra(BookActivity.EXTRA_TITLE, book.title)
        if (fromStart) open.putExtra(BookActivity.EXTRA_PAGE, 0)
        startActivity(open)
    }

    private fun bookMenu(book: BookLibrary.Book) {
        val actions = arrayOf(getString(R.string.books_open_start), getString(R.string.books_remove_shelf))
        AlertDialog.Builder(this)
            .setTitle(book.title)
            .setItems(actions) { _, which ->
                if (which == 0) openBook(book, true) else confirmRemove(book)
            }
            .show()
    }

    private fun confirmRemove(book: BookLibrary.Book) {
        AlertDialog.Builder(this)
            .setTitle(R.string.books_remove_title)
            .setMessage(getString(R.string.books_remove_message, book.title))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.books_remove) { _, _ ->
                book.uri?.let { BookLibrary.releaseAccess(this, Uri.parse(it)) }
                BookLibrary.remove(this, book.key)
                covers.remove(book.key)
                coversTried.remove(book.key)
                reload()
            }
            .show()
    }

    private inner class BooksAdapter : BaseAdapter() {
        var items: List<BookLibrary.Book> = emptyList()

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): BookLibrary.Book = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? LinearLayout) ?: buildRow()
            val book = items[position]
            val cover = row.getChildAt(0) as ImageView
            cover.setImageBitmap(covers[book.key])
            val column = row.getChildAt(1) as LinearLayout
            // The book read last leads the shelf, marked so it is quick to pick up again.
            val started = book.pages > 0 && book.opened > 0L
            val finished = book.pages > 0 && book.page + 1 >= book.pages
            column.getChildAt(0).visibility = if (position == 0 && started && !finished) View.VISIBLE else View.GONE
            (column.getChildAt(1) as TextView).text = book.title
            val meta = column.getChildAt(2) as TextView
            val progress = when {
                book.pages <= 0 -> getString(R.string.books_new)
                finished -> getString(R.string.books_finished)
                else -> getString(R.string.books_progress, book.page + 1, book.pages) + " · " +
                    getString(R.string.books_percent, (book.page + 1) * 100 / book.pages)
            }
            meta.text = if (book.opened > 0L) {
                progress + " · " + DateUtils.getRelativeTimeSpanString(
                    book.opened, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS
                )
            } else {
                progress
            }
            val line = column.getChildAt(3) as ProgressLine
            line.fraction = if (book.pages > 0) (book.page + 1f) / book.pages else 0f
            return row
        }

        private fun buildRow(): LinearLayout {
            val ctx = this@BooksActivity
            val v = Ui.dp(ctx, 12f)
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, v, 0, v)
                // The cover sits on the shelf like paper: square corners and a soft shadow.
                addView(ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = Ui.rounded(p.surface, p.border, Ui.dp(ctx, 2f).toFloat(), Ui.dp(ctx, 1f))
                    clipToOutline = true
                    elevation = Ui.dp(ctx, 3f).toFloat()
                    val inner = Ui.dp(ctx, 1f)
                    setPadding(inner, inner, inner, inner)
                }, LinearLayout.LayoutParams(Ui.dp(ctx, 46f), Ui.dp(ctx, 64f)).apply {
                    marginStart = Ui.dp(ctx, 2f)
                })
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(Ui.text(ctx, 10f, Ui.RED, bold = true).apply {
                        text = ctx.getString(R.string.books_continue)
                        setAllCaps(true)
                        letterSpacing = 0.1f
                        setPadding(0, 0, 0, Ui.dp(ctx, 3f))
                        visibility = View.GONE
                    })
                    addView(Ui.text(ctx, 15f, p.text, bold = true).apply {
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(Ui.text(ctx, 12f, p.muted).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, Ui.dp(ctx, 4f), 0, 0)
                    })
                    addView(
                        ProgressLine(ctx, p.border),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(ctx, 2f)).apply {
                            topMargin = Ui.dp(ctx, 10f)
                        }
                    )
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = Ui.dp(ctx, 14f)
                })
            }
        }
    }

    /** A thin line that fills with red as the book is read. */
    private class ProgressLine(ctx: Context, track: Int) : View(ctx) {

        var fraction = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        private val trackPaint = Paint().apply { color = track }
        private val fillPaint = Paint().apply { color = Ui.RED }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, h, trackPaint)
            canvas.drawRect(0f, 0f, w * fraction, h, fillPaint)
        }
    }

    companion object {
        private const val REQ_PICK = 61
    }
}
