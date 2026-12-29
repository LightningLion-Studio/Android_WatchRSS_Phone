package com.lightningstudio.watchrss.phone.data.note

import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.data.book.BookPackageFiles
import com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile
import com.lightningstudio.watchrss.phone.data.local.syncDirectory
import com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyRepository
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteAssetNames
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** B2 durably stages originals in a private directory. Readers can find
 * them only through a committed reference. Existing local files use their old path. */
internal object NoteAssetFiles {
    const val TABLE = "note_asset_file_references"
    // A null slot preserves the digest-only path used by existing references.
    data class Reference(val revision: BookPackageFiles.Revision, val slot: String? = null)
    private val _publication = MutableStateFlow(0L)
    val publication = _publication.asStateFlow()
    fun published() = _publication.update { it + 1 }

    private val safeKey = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,254}")
    private val slotId = Regex("[0-9a-f]{32}")
    fun isSafe(key: String): Boolean = safeKey.matches(key)

    fun legacy(files: File, key: String): File {
        require(isSafe(key))
        return File(files, "notes/assets/$key")
    }

    fun candidate(files: File, sha256: String): File = candidate(files, sha256, null)

    fun candidate(files: File, reference: Reference): File =
        candidate(files, reference.revision.sha256, reference.slot)

    private fun candidate(files: File, sha256: String, slot: String?): File {
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
        require(slot == null || slotId.matches(slot))
        val name = if (slot == null) sha256 else "$sha256-$slot"
        return File(files, "notes/.b2-originals/$name")
    }

    fun replacement(revision: BookPackageFiles.Revision): Reference =
        Reference(revision, UUID.randomUUID().toString().replace("-", ""))

    fun ensureCandidateDirectory(files: File): File {
        if (files.mkdirs()) files.parentFile?.let(::syncDirectory)
        val notes = File(files, "notes")
        if (notes.mkdir()) syncDirectory(files)
        val originals = File(notes, ".b2-originals")
        if (originals.mkdir()) syncDirectory(notes)
        if (!originals.isDirectory) throw java.io.IOException("attachment storage unavailable")
        return originals
    }

    fun initialize(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE (storage_key TEXT PRIMARY KEY, sha256 TEXT NOT NULL, size INTEGER NOT NULL, file_slot TEXT)")
        val hasSlot = db.query("PRAGMA table_info($TABLE)").use { rows ->
            val name = rows.getColumnIndexOrThrow("name")
            var found = false
            while (rows.moveToNext() && !found) found = rows.getString(name) == "file_slot"
            found
        }
        if (!hasSlot) db.execSQL("ALTER TABLE $TABLE ADD COLUMN file_slot TEXT")
    }

    private fun exists(db: SupportSQLiteDatabase): Boolean =
        db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(TABLE)).use { it.moveToFirst() }

    /** Fast sync must not certify a missing original as a complete inventory.
     * The regular transfer still verifies the contents before use. */
    fun originalsPresent(db: SupportSQLiteDatabase, files: File): Boolean {
        if (!exists(db)) return true
        db.query("SELECT * FROM $TABLE").use { rows ->
            val hash = rows.getColumnIndexOrThrow("sha256")
            val size = rows.getColumnIndexOrThrow("size")
            val slot = rows.getColumnIndex("file_slot")
            while (rows.moveToNext()) {
                val file = try {
                    candidate(files, rows.getString(hash), if (slot < 0) null else rows.getString(slot))
                } catch (_: IllegalArgumentException) {
                    return false
                }
                if (rows.getLong(size) <= 0 || !file.isFile || file.length() != rows.getLong(size)) return false
            }
        }
        return true
    }

    fun reference(db: SupportSQLiteDatabase?, key: String): BookPackageFiles.Revision? = selection(db, key)?.revision

    fun selection(db: SupportSQLiteDatabase?, key: String): Reference? {
        if (db == null || !exists(db)) return null
        return db.query("SELECT * FROM $TABLE WHERE storage_key=?", arrayOf(key)).use { row ->
            if (!row.moveToFirst()) return@use null
            val slot = row.getColumnIndex("file_slot").takeIf { it >= 0 }?.let { row.getString(it) }
            Reference(BookPackageFiles.Revision(row.getString(row.getColumnIndexOrThrow("sha256")),
                row.getLong(row.getColumnIndexOrThrow("size"))), slot)
        }
    }

    private fun referenced(db: SupportSQLiteDatabase, sha256: String, slot: String?): Boolean {
        if (!exists(db)) return false
        return db.query("SELECT * FROM $TABLE WHERE sha256=?", arrayOf(sha256)).use { rows ->
            val index = rows.getColumnIndex("file_slot")
            while (rows.moveToNext()) {
                if ((if (index < 0) null else rows.getString(index)) == slot) return@use true
            }
            false
        }
    }

    fun referencesDigest(db: SupportSQLiteDatabase, sha256: String): Boolean =
        referenced(db, sha256, null)

    fun current(db: SupportSQLiteDatabase?, files: File, key: String): File {
        val reference = selection(db, key) ?: return legacy(files, key)
        return candidate(files, reference)
    }

    fun verifiedOriginal(db: SupportSQLiteDatabase, files: File, key: String,
        expected: BookPackageFiles.Revision, onRead: (Int) -> Unit = {}): BookPackageFiles.Original? {
        val published = selection(db, key)
        if ((published != null && published.revision != expected) || ownerKeys(db, key).isEmpty() ||
            !winnerAllows(db, key, expected)) return null
        val selected = current(db, files, key)
        val original = BookPackageFiles.verify(selected, expected, onRead) ?: return null
        return original.takeIf { selection(db, key) == published && current(db, files, key) == selected &&
            ownerKeys(db, key).isNotEmpty() && winnerAllows(db, key, expected) && it.isCurrent() }
    }

    /** The editor also displays unpublished images imported into a local draft. */
    fun readable(db: SupportSQLiteDatabase, files: File, key: String): File? {
        val published = reference(db, key)
        if (published != null) return verifiedOriginal(db, files, key, published)?.file
        return current(db, files, key).takeIf { reference(db, key) == null }
    }

    fun publish(db: SupportSQLiteDatabase, key: String, revision: BookPackageFiles.Revision) =
        publish(db, key, Reference(revision))

    fun publish(db: SupportSQLiteDatabase, key: String, reference: Reference) {
        check(db.inTransaction())
        initialize(db)
        db.execSQL("INSERT OR REPLACE INTO $TABLE (storage_key,sha256,size,file_slot) VALUES(?,?,?,?)",
            arrayOf(key, reference.revision.sha256, reference.revision.bytes, reference.slot))
    }

    fun discardUnreferenced(db: SupportSQLiteDatabase, files: File, reference: Reference, staged: File) {
        db.beginTransactionNonExclusive()
        try {
            if (!referenced(db, reference.revision.sha256, reference.slot)) {
                ConditionalBodyFile.unlinkPublication(candidate(files, reference), staged)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** A selected reference owns archive hydration even when the bytes cannot repair it. */
    fun restoreReferenced(db: SupportSQLiteDatabase, files: File, key: String, raw: ByteArray): Boolean {
        val previous = selection(db, key) ?: return false
        val revision = previous.revision
        val before = candidate(files, previous)
        if (before.exists() || raw.size.toLong() != revision.bytes) return true
        val owners = ownerKeys(db, key)
        if (owners.isEmpty() || !winnerAllows(db, key, revision)) return true
        val parent = ensureCandidateDirectory(files)
        val staged = File.createTempFile("zip-", ".part", parent)
        val next = replacement(revision)
        var linked = false
        var committed = false
        try {
            FileOutputStream(staged).use { output ->
                output.write(raw)
                output.fd.sync()
            }
            val original = BookPackageFiles.verify(staged, revision) {} ?: return true
            db.beginTransactionNonExclusive()
            try {
                if (selection(db, key) != previous || before.exists() || !original.isCurrent() ||
                    ownerKeys(db, key) != owners || !winnerAllows(db, key, revision)) return true
                linked = ConditionalBodyFile.linkIfAbsent(candidate(files, next), staged)
                if (!linked) return true
                syncDirectory(parent)
                publish(db, key, next)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            committed = true
            published()
            return true
        } finally {
            try {
                if (linked && !committed) discardUnreferenced(db, files, next, staged)
            } finally {
                staged.delete()
            }
        }
    }

    fun ownerKeys(db: SupportSQLiteDatabase, key: String): List<String> {
        val needle = "assets/$key"
        return buildList {
            val noteCandidates = mutableListOf<Triple<String, Boolean, Boolean>>()
            db.query("""
                SELECT noteId, instr(markdown,?)>0, instr(baseMarkdown,?)>0 FROM notes WHERE deleted=0
                    AND (instr(markdown,?)>0 OR instr(baseMarkdown,?)>0) ORDER BY noteId
            """, arrayOf(needle, needle, needle, needle)).use { row ->
                while (row.moveToNext()) {
                    noteCandidates += Triple(row.getString(0), row.getInt(1) != 0, row.getInt(2) != 0)
                }
            }
            for ((noteId, inMarkdown, inBase) in noteCandidates) {
                val matched = (inMarkdown && key in SyncV2BodyRepository.assetKeys(
                    readChunkedText(db, "notes", "noteId", noteId, "markdown")
                )) || (inBase && key in SyncV2BodyRepository.assetKeys(
                    readChunkedText(db, "notes", "noteId", noteId, "baseMarkdown")
                ))
                if (matched) add("note:$noteId")
            }

            val conflictCandidates = mutableListOf<Pair<String, BooleanArray>>()
            db.query("""
                SELECT c.conflictId, instr(c.baseMarkdown,?)>0, instr(c.localMarkdown,?)>0, instr(c.remoteMarkdown,?)>0
                    FROM note_conflicts c JOIN notes n ON n.noteId=c.noteId WHERE n.deleted=0
                    AND (instr(c.baseMarkdown,?)>0 OR instr(c.localMarkdown,?)>0 OR instr(c.remoteMarkdown,?)>0)
                    ORDER BY c.conflictId
            """, arrayOf(needle, needle, needle, needle, needle, needle)).use { row ->
                while (row.moveToNext()) {
                    conflictCandidates += row.getString(0) to booleanArrayOf(
                        row.getInt(1) != 0,
                        row.getInt(2) != 0,
                        row.getInt(3) != 0
                    )
                }
            }
            val conflictColumns = arrayOf("baseMarkdown", "localMarkdown", "remoteMarkdown")
            for ((conflictId, flags) in conflictCandidates) {
                val matched = (0..2).any { idx ->
                    flags[idx] && key in SyncV2BodyRepository.assetKeys(
                        readChunkedText(db, "note_conflicts", "conflictId", conflictId, conflictColumns[idx])
                    )
                }
                if (matched) add("conflict:$conflictId")
            }
        }
    }

    internal fun readChunkedText(
        db: SupportSQLiteDatabase,
        table: String,
        idColumn: String,
        idValue: String,
        textColumn: String
    ): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val offset = bytes.size() + 1
            val part = db.query(
                "SELECT substr(CAST(COALESCE($textColumn, '') AS BLOB), ?, 65536) FROM $table WHERE $idColumn=?",
                arrayOf<Any>(offset, idValue)
            ).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) ByteArray(0) else (cursor.getBlob(0) ?: ByteArray(0))
            }
            check(bytes.size() + part.size <= 16 * 1024 * 1024) { "备忘录超过同步大小限制" }
            bytes.write(part)
            if (part.size < 65536) break
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    fun winnerAllows(db: SupportSQLiteDatabase, key: String, winner: BookPackageFiles.Revision): Boolean {
        val metadata = SyncV2NoteAssetNames.metadataSource(db)
        return db.query("SELECT sha256,byteCount,deleted FROM $metadata WHERE storageKey=?", arrayOf(key)).use {
            var seen = false
            while (it.moveToNext()) {
                seen = true
                if (it.getInt(2) == 0 && it.getString(0) == winner.sha256 && it.getLong(1) == winner.bytes) return@use true
            }
            !seen
        }
    }
}
