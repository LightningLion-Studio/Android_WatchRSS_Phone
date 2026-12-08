package com.lightningstudio.watchrss.phone.data.note

import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.ByteArrayOutputStream

private const val CONFLICT_TEXT_CHUNK_BYTES = 65_536

private data class ConflictCandidateGroup(
    val noteId: String,
    val remoteDeviceId: String,
    val baseBytes: Long,
    val localBytes: Long,
    val remoteBytes: Long
)

private data class ConflictMetadataRow(
    val conflictId: String,
    val noteId: String,
    val remoteDeviceId: String,
    val createdAt: Long,
    val resolvedAt: Long
)

private fun findConflictCandidateGroups(db: SupportSQLiteDatabase): List<ConflictCandidateGroup> =
    db.query(
        """
        SELECT noteId, remoteDeviceId,
               length(CAST(baseMarkdown AS BLOB)) AS baseBytes,
               length(CAST(localMarkdown AS BLOB)) AS localBytes,
               length(CAST(remoteMarkdown AS BLOB)) AS remoteBytes
        FROM note_conflicts
        GROUP BY noteId, remoteDeviceId, baseBytes, localBytes, remoteBytes
        HAVING COUNT(*) > 1
        """.trimIndent()
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    ConflictCandidateGroup(
                        noteId = c.getString(0),
                        remoteDeviceId = c.getString(1),
                        baseBytes = c.getLong(2),
                        localBytes = c.getLong(3),
                        remoteBytes = c.getLong(4)
                    )
                )
            }
        }
    }

private fun readConflictMetadata(
    db: SupportSQLiteDatabase,
    group: ConflictCandidateGroup
): List<ConflictMetadataRow> =
    db.query(
        """
        SELECT conflictId, noteId, remoteDeviceId, createdAt, resolvedAt
        FROM note_conflicts
        WHERE noteId = ?
          AND remoteDeviceId = ?
          AND length(CAST(baseMarkdown AS BLOB)) = ?
          AND length(CAST(localMarkdown AS BLOB)) = ?
          AND length(CAST(remoteMarkdown AS BLOB)) = ?
        """.trimIndent(),
        arrayOf<Any>(
            group.noteId,
            group.remoteDeviceId,
            group.baseBytes,
            group.localBytes,
            group.remoteBytes
        )
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    ConflictMetadataRow(
                        conflictId = c.getString(0),
                        noteId = c.getString(1),
                        remoteDeviceId = c.getString(2),
                        createdAt = c.getLong(3),
                        resolvedAt = c.getLong(4)
                    )
                )
            }
        }
    }

private fun readConflictTextChunked(
    db: SupportSQLiteDatabase,
    conflictId: String,
    column: String
): String {
    val bytes = ByteArrayOutputStream()
    while (true) {
        val offset = bytes.size() + 1
        val part = db.query(
            "SELECT substr(CAST($column AS BLOB), ?, $CONFLICT_TEXT_CHUNK_BYTES) FROM note_conflicts WHERE conflictId = ?",
            arrayOf<Any>(offset, conflictId)
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getBlob(0) else ByteArray(0)
        }
        if (part.isNotEmpty()) {
            bytes.write(part)
        }
        if (part.size < CONFLICT_TEXT_CHUNK_BYTES) {
            break
        }
    }
    return bytes.toString(Charsets.UTF_8.name())
}

/** Runs on every database open, without requiring a sync download. */
fun normalizeStoredNoteConflicts(db: SupportSQLiteDatabase) {
    if (findConflictCandidateGroups(db).isEmpty()) return
    db.beginTransaction()
    try {
        for (group in findConflictCandidateGroups(db)) {
            val headers = readConflictMetadata(db, group)
            if (headers.size <= 1) continue
            val rows = headers.map { header ->
                NoteConflictEntity(
                    conflictId = header.conflictId,
                    noteId = header.noteId,
                    baseMarkdown = readConflictTextChunked(db, header.conflictId, "baseMarkdown"),
                    localMarkdown = readConflictTextChunked(db, header.conflictId, "localMarkdown"),
                    remoteMarkdown = readConflictTextChunked(db, header.conflictId, "remoteMarkdown"),
                    remoteDeviceId = header.remoteDeviceId,
                    createdAt = header.createdAt,
                    resolvedAt = header.resolvedAt
                )
            }
            val normalized = normalizeNoteConflicts(rows)
            if (normalized.size != rows.size) {
                for (row in normalized) {
                    db.execSQL(
                        "UPDATE note_conflicts SET createdAt=?,resolvedAt=? WHERE conflictId=?",
                        arrayOf<Any>(row.createdAt, row.resolvedAt, row.conflictId)
                    )
                }
                val kept = normalized.map { it.conflictId }.toSet()
                for (row in rows) {
                    if (row.conflictId !in kept) {
                        db.execSQL(
                            "DELETE FROM note_conflicts WHERE conflictId=?",
                            arrayOf<Any>(row.conflictId)
                        )
                    }
                }
            }
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}
