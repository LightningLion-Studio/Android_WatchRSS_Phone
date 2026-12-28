package com.lightningstudio.watchrss.phone.syncv3

import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteConflicts
import org.json.JSONObject

/** Represent unresolved V2 siblings as separate, stable V3 notes. Never put
 * plaintext into a local token or into metadata. The main note need not be live. */
internal object SyncV3LegacyNotes {
    private fun hash(value: String) = v3Cid(value.toByteArray(Charsets.UTF_8))
    fun id(note: String, markdown: String) = idForHash(note, hash(markdown))
    fun idForHash(note: String, digest: String) = hash("v2-note-conflict-v1\n" + hash(note) + "\n" + digest)

    class Copy(val note: String, val markdown: String, private val created: Long, private val title: String,
               private val source: String?) {
        val copyId = id(note, markdown)

        fun stillOpen(db: SupportSQLiteDatabase): Boolean {
            if (source == null) return true // immutable, authenticated fence
            val bytes = markdown.toByteArray()
            return db.query("""SELECT 1 FROM note_conflicts WHERE conflictId=? AND noteId=? AND resolvedAt=0
                AND (localMarkdown=CAST(? AS TEXT) OR remoteMarkdown=CAST(? AS TEXT))""",
                arrayOf(source, note, bytes, bytes)).use { it.moveToFirst() }
        }

        fun intent(device: String): SyncV3Intent {
            val payload = JSONObject().put("noteId",copyId).put("conflictOfNoteId",note)
                .put("title",title).put("pinned",false).put("folderId",JSONObject.NULL)
                .put("createdAtMs",created).put("updatedAtMs",created).put("deleted",false).put("deletedAtMs",0)
                .put("contentSha256",hash(markdown)).put("contentCid",JSONObject.NULL)
            val entity = SyncV3Entity(SyncV3EntityKey("note",copyId),"0",SyncV3HlcClock.format(created,0,device),payload)
            return SyncV3Intent(entity,"0",localToken="v2-conflict:" + hash(payload.toString()),legacyBranch=this)
        }
    }

    private fun MutableMap<String,Copy>.collect(row: JSONObject, mainHash: String?, title: String, frozen: Boolean) {
        if (row.getLong("resolvedAt") != 0L) return
        for (field in listOf("localMarkdown","remoteMarkdown")) {
            val body = row.getString(field)
            if (mainHash == hash(body)) continue
            val copy = Copy(row.getString("noteId"),body,row.getLong("createdAt"),title,
                if (frozen) null else row.getString("conflictId"))
            putIfAbsent(copy.copyId,copy)
        }
    }

    fun fromControl(rows: List<JSONObject>): Map<String,Copy> = buildMap {
        for (row in rows) {
            val meta = row.getJSONObject("meta")
            if (meta.getString("kind") != "note") continue
            val payload = row.getJSONObject("state").getJSONObject("payload")
            if (!payload.has("noteConflicts")) continue
            val set = SyncV2NoteConflicts.normalize(payload.getJSONObject("noteConflicts"),meta.getString("logicalId"))
            val records = set.getJSONArray("records")
            val header = meta.getJSONObject("payload")
            val main = if (payload.flag("deleted") || header.flag("deleted")) null
                else payload.stringOrNull("contentHash") ?: header.stringOrNull("contentHash")
            for (i in 0 until records.length()) collect(records.getJSONObject(i),main,header.optString("title"),true)
        }
    }

    fun fromLocal(db: SupportSQLiteDatabase): Map<String,Copy> = buildMap {
        val rows = db.v3Rows("""SELECT c.conflictId,c.noteId,c.localMarkdown,c.remoteMarkdown,c.createdAt,c.resolvedAt,
            n.contentHash,n.title,n.deleted FROM note_conflicts c LEFT JOIN notes n ON n.noteId=c.noteId
            WHERE c.resolvedAt=0 ORDER BY c.conflictId""")
        for (row in rows) collect(row,row.stringOrNull("contentHash")?.takeUnless { row.flag("deleted") },
            row.stringOrNull("title").orEmpty(),false)
    }
}
