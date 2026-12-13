package app.fastdoc.viewer

import android.content.Context

/**
 * Remembers the last page and zoom per file, on this device only. Keys are content fingerprints,
 * never names or paths. Old entries are dropped so the store stays small.
 */
class PositionStore(context: Context) {
    // Asking for the preferences now starts loading them in the background, before a file opens.
    private val prefs = context.getSharedPreferences("positions", Context.MODE_PRIVATE)

    fun get(key: String): Anchor? {
        val parts = prefs.getString(key, null)?.split(';') ?: return null
        return runCatching {
            Anchor(parts[0].toInt(), parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
        }.getOrNull()
    }

    fun put(key: String, a: Anchor) {
        val editor = prefs.edit()
            .putString(key, "${a.page};${a.frac};${a.zoom};${a.xFrac};${System.currentTimeMillis()}")
        val all = prefs.all
        if (all.size > MAX_ENTRIES) {
            all.entries
                .filter { it.key != key }
                .sortedBy { (it.value as? String)?.substringAfterLast(';')?.toLongOrNull() ?: 0L }
                .take(all.size - MAX_ENTRIES + PRUNE)
                .forEach { editor.remove(it.key) }
        }
        editor.apply()
    }

    private companion object {
        const val MAX_ENTRIES = 300
        const val PRUNE = 50
    }
}
