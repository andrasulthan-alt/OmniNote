package io.github.andrasulthan.omninote

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.TreeSet

/**
 * The books the user has opened: title, last page, page count, bookmarks and when they were last read.
 * Kept as JSON in SharedPreferences. Books opened without lasting access (from another app, or a PDF
 * attached to a note) keep their page here too, but are not listed on the Books screen.
 */
object BookLibrary {

    private const val PREFS = "books"
    private const val KEY_LIST = "library"
    private const val KEY_THEME = "reading_theme"
    private const val KEY_VOLUME = "volume_keys"
    private const val KEY_BRIGHTNESS = "reading_brightness"
    private const val MAX_UNLISTED = 40

    const val THEME_PAPER = 0
    const val THEME_WHITE = 1
    const val THEME_NIGHT = 2
    const val THEME_DUSK = 3

    class Book(
        val key: String,
        var uri: String?,
        var title: String,
        var page: Int,
        var pages: Int,
        val marks: TreeSet<Int>,
        var opened: Long,
        var listed: Boolean
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun theme(ctx: Context): Int = prefs(ctx).getInt(KEY_THEME, THEME_PAPER).coerceIn(0, THEME_DUSK)

    fun setTheme(ctx: Context, theme: Int) {
        prefs(ctx).edit().putInt(KEY_THEME, theme.coerceIn(0, THEME_DUSK)).apply()
    }

    fun volumeKeys(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_VOLUME, true)

    fun setVolumeKeys(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_VOLUME, on).apply()
    }

    /** Screen brightness while reading, 0.01 to 1, or below 0 to follow the system. */
    fun brightness(ctx: Context): Float = prefs(ctx).getFloat(KEY_BRIGHTNESS, -1f)

    fun setBrightness(ctx: Context, value: Float) {
        prefs(ctx).edit().putFloat(KEY_BRIGHTNESS, if (value < 0f) -1f else value.coerceIn(0.01f, 1f)).apply()
    }

    fun all(ctx: Context): MutableList<Book> {
        val out = ArrayList<Book>()
        val text = prefs(ctx).getString(KEY_LIST, null) ?: return out
        val array = try {
            JSONArray(text)
        } catch (e: Exception) {
            return out
        }
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val key = o.optString("key", "")
            if (key.isEmpty()) continue
            val marks = TreeSet<Int>()
            o.optJSONArray("marks")?.let { m ->
                for (j in 0 until m.length()) {
                    val v = m.optInt(j, -1)
                    if (v >= 0) marks.add(v)
                }
            }
            out.add(
                Book(
                    key = key,
                    uri = if (o.isNull("uri")) null else o.optString("uri", "").ifEmpty { null },
                    title = o.optString("title", ""),
                    page = o.optInt("page", 0).coerceAtLeast(0),
                    pages = o.optInt("pages", 0).coerceAtLeast(0),
                    marks = marks,
                    opened = o.optLong("opened", 0L),
                    listed = o.optBoolean("listed", false)
                )
            )
        }
        return out
    }

    /** Books shown on the Books screen, most recently read first. */
    fun listed(ctx: Context): List<Book> = all(ctx).filter { it.listed }.sortedByDescending { it.opened }

    fun find(ctx: Context, key: String): Book? = all(ctx).firstOrNull { it.key == key }

    fun save(ctx: Context, book: Book) {
        val list = all(ctx)
        val index = list.indexOfFirst { it.key == book.key }
        if (index >= 0) list[index] = book else list.add(book)
        // Books only read once from another app should not pile up for ever.
        val unlisted = list.filter { !it.listed }.sortedByDescending { it.opened }
        if (unlisted.size > MAX_UNLISTED) {
            val drop = unlisted.drop(MAX_UNLISTED).map { it.key }.toSet()
            list.removeAll { it.key in drop }
        }
        write(ctx, list)
    }

    fun remove(ctx: Context, key: String) {
        val list = all(ctx)
        list.removeAll { it.key == key }
        write(ctx, list)
        try {
            coverFile(ctx, key).delete()
        } catch (e: Exception) {
            // A cover left behind only takes a little cache space.
        }
    }

    private fun write(ctx: Context, list: List<Book>) {
        val array = JSONArray()
        for (b in list) {
            val marks = JSONArray()
            for (m in b.marks) marks.put(m)
            array.put(
                JSONObject()
                    .put("key", b.key)
                    .put("uri", b.uri ?: JSONObject.NULL)
                    .put("title", b.title)
                    .put("page", b.page)
                    .put("pages", b.pages)
                    .put("marks", marks)
                    .put("opened", b.opened)
                    .put("listed", b.listed)
            )
        }
        prefs(ctx).edit().putString(KEY_LIST, array.toString()).apply()
    }

    /** True when OmniNote may still read this document after a restart. */
    fun hasLastingAccess(ctx: Context, uri: Uri): Boolean =
        try {
            ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        } catch (e: Exception) {
            false
        }

    /** Tries to keep read access to a document for good. Returns false when the other app did not allow it. */
    fun keepAccess(ctx: Context, uri: Uri): Boolean {
        try {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // Not offered by the other app: the book can still be read while its grant lasts.
        }
        return hasLastingAccess(ctx, uri)
    }

    fun releaseAccess(ctx: Context, uri: Uri) {
        try {
            ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // Already gone.
        }
    }

    /** The file name the other app gives the document, without ".pdf". */
    fun displayName(ctx: Context, uri: Uri): String? {
        val name = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
        return name?.let { cleanTitle(it) }?.ifBlank { null }
    }

    fun cleanTitle(name: String): String {
        val base = if (name.endsWith(".pdf", ignoreCase = true)) name.dropLast(4) else name
        return base.replace('_', ' ').trim()
    }

    fun coverFile(ctx: Context, key: String): File = File(File(ctx.cacheDir, "covers"), hash(key) + ".png")

    fun hash(text: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    /** Draws a small picture of the first page into a PNG file. Runs on the PDF thread only. */
    fun writeCover(renderer: PdfRenderer, dest: File) {
        if (renderer.pageCount <= 0) return
        val page = renderer.openPage(0)
        var bitmap: Bitmap? = null
        try {
            val pw = page.width.coerceAtLeast(1).toFloat()
            val ph = page.height.coerceAtLeast(1).toFloat()
            val w = COVER_WIDTH
            val h = (w * ph / pw).toInt().coerceIn(COVER_WIDTH / 3, COVER_WIDTH * 2)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = bmp
            bmp.eraseColor(Color.WHITE)
            val m = Matrix()
            m.setScale(w / pw, h / ph)
            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } finally {
            page.close()
        }
        val bmp = bitmap ?: return
        try {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!tmp.renameTo(dest)) tmp.delete()
        } finally {
            bmp.recycle()
        }
    }

    private const val COVER_WIDTH = 180
}
