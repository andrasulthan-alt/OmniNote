package io.github.andrasulthan.omninote

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Invisible first stop of the launcher shortcuts. Launchers start shortcuts with "clear task",
 * which closed every open screen of the app (a drawing not saved yet was lost). This screen lives
 * in a task of its own, so only that empty task is cleared; the real screen then opens on top of
 * whatever the app already shows.
 */
class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val next = when (intent?.getStringExtra(EXTRA_OPEN)) {
            "tasks" -> Intent(this, TasksActivity::class.java)
            "list" -> Intent(this, EditorActivity::class.java).putExtra(Widgets.EXTRA_CHECKLIST, "yes")
            else -> Intent(this, EditorActivity::class.java)
        }
        try {
            startActivity(next.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            // Nothing to open; just close.
        }
        // Theme.NoDisplay needs finish() before the screen would show.
        finish()
    }

    private companion object {
        const val EXTRA_OPEN = "open"
    }
}
