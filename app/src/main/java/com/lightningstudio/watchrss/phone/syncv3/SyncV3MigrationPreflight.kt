package com.lightningstudio.watchrss.phone.syncv3

import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteWiring
import org.json.JSONObject

/** A deterministic unsupported input must not consume a migration attempt.
 * No flag is cleared here. V2 remains usable and can reconcile newer edits.
 * Recheck the actual frozen head separately to catch concurrent changes.
 */
internal object SyncV3MigrationPreflight {
    const val UNSUPPORTED = "client_migration_chapter_state_unsupported"

    private fun unsupported(state: JSONObject) = state.flag("watchLaterSaved") || state.flag("independentSaved")

    fun localBlocker(db: SupportSQLiteDatabase): String? {
        db.query("""SELECT 1 FROM imported_book_chapters c JOIN phone_articles a ON a.articleId=c.articleId
            WHERE a.deleted=0 AND (a.watchLaterSaved=1 OR a.independentSaved=1) LIMIT 1""").use {
            if (it.moveToFirst()) return UNSUPPORTED
        }
        db.query("""SELECT stateJson FROM imported_book_reading
            WHERE instr(stateJson,'watchLaterSaved')>0 OR instr(stateJson,'independentSaved')>0""").use {
            while (it.moveToNext()) if (unsupported(JSONObject(it.getString(0)))) return UNSUPPORTED
        }
        return null
    }

    fun cloudBlocker(page: (String) -> List<JSONObject>): String? {
        var after = ""
        while (true) {
            val rows = page(after)
            if (rows.isEmpty()) return null
            for (row in rows) {
                if (row.has(SyncV2NoteWiring.ISOLATED_KEY)) return "client_migration_head_unavailable"
                val meta = row.getJSONObject("meta")
                val key = meta.getString("entityKey")
                if (key <= after) return "client_migration_head_unavailable"
                after = key
                if (meta.getString("kind") == "book-reading" &&
                    unsupported(row.getJSONObject("state").getJSONObject("payload"))) return UNSUPPORTED
            }
        }
    }
}
