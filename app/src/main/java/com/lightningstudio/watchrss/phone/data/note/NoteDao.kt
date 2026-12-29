package com.lightningstudio.watchrss.phone.data.note

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.SkipQueryVerification
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface NoteDao {
    // This local table is installed by NoteEditorPreferenceMigration after Room opens.
    @SkipQueryVerification
    @Query("SELECT sourceMode FROM note_editor_preferences WHERE noteId = :noteId AND installationId = :installationId")
    suspend fun editorSourceMode(noteId: String, installationId: String): Boolean?

    @SkipQueryVerification
    @Query("INSERT OR REPLACE INTO note_editor_preferences (noteId, installationId, sourceMode) VALUES (:noteId, :installationId, :sourceMode)")
    suspend fun writeEditorSourceMode(noteId: String, installationId: String, sourceMode: Boolean)

    @Transaction
    suspend fun upsertEditorNote(expected: NoteEntity?, note: NoteEntity, installationId: String, sourceMode: Boolean): Boolean {
        if (!commitNote(note.noteId, expected, note.takeUnless { it == expected })) return false
        writeEditorSourceMode(note.noteId, installationId, sourceMode)
        return true
    }

    @SkipQueryVerification
    @Query("DELETE FROM note_editor_preferences")
    suspend fun clearEditorPreferences()

    @Query("SELECT EXISTS(SELECT 1 FROM notes) OR EXISTS(SELECT 1 FROM note_folders)") suspend fun hasAny(): Boolean
    @Query("SELECT * FROM note_folders WHERE deleted = 0 ORDER BY sortOrder, name COLLATE NOCASE")
    fun observeFolders(): Flow<List<NoteFolderEntity>>

    @Query("""
        SELECT noteId,folderId,title,'' AS markdown,substr(plainText,1,512) AS plainText,
            contentHash,baseContentHash,'' AS baseMarkdown,pinned,createdAt,updatedAt,modifiedBy,deleted,deletedAt
        FROM notes WHERE deleted=0 ORDER BY pinned DESC,updatedAt DESC
    """)
    fun observeNotes(): Flow<List<NoteEntity>>

    @Transaction
    suspend fun note(noteId: String): NoteEntity? = readSyncNote(noteId)

    @Query("SELECT noteId FROM notes WHERE deleted = 0 AND (title LIKE '%' || :query || '%' OR plainText LIKE '%' || :query || '%') ORDER BY pinned DESC, updatedAt DESC")
    suspend fun searchIds(query: String): List<String>

    @Transaction
    suspend fun search(query:String):List<NoteEntity> = searchIds(query).mapNotNull { readSyncNote(it) }

    @Query("SELECT noteId FROM notes")
    suspend fun allNoteIds(): List<String>

    @Transaction
    suspend fun allNotes(): List<NoteEntity> = allNoteIds().mapNotNull { readSyncNote(it) }

    @Query("""
        SELECT noteId, folderId, title, '' AS markdown, '' AS plainText, contentHash,
            baseContentHash, '' AS baseMarkdown, pinned, createdAt, updatedAt, modifiedBy, deleted, deletedAt
        FROM notes
    """)
    suspend fun syncNoteMetadata(): List<NoteEntity>

    @Query("""
        SELECT noteId, folderId, title, '' AS markdown, '' AS plainText, contentHash,
            baseContentHash, '' AS baseMarkdown, pinned, createdAt, updatedAt, modifiedBy, deleted, deletedAt
        FROM notes WHERE noteId = :id
    """)
    suspend fun syncNoteHeader(id: String): NoteEntity?

    // A single SELECT sees a committed snapshot without reserving the WAL writer.
    // Larger rows keep the segmented, transactional reader to fit Android cursor windows.
    @Query("""
        SELECT * FROM notes WHERE noteId=:id AND length(CAST(markdown AS BLOB)) +
            length(CAST(baseMarkdown AS BLOB)) + length(CAST(plainText AS BLOB)) +
            length(CAST(title AS BLOB)) <= 65536
    """)
    suspend fun smallNoteSnapshot(id: String): NoteEntity?

    @Query("""
        SELECT substr(CAST(COALESCE(CASE :field WHEN 0 THEN markdown WHEN 1 THEN baseMarkdown ELSE plainText END, '') AS BLOB),
            :offset, 65536) FROM notes WHERE noteId = :id
    """)
    suspend fun syncNoteBytes(id: String, field: Int, offset: Int): ByteArray?

    @Transaction
    suspend fun readSyncNote(id: String): NoteEntity? {
        val header = syncNoteHeader(id) ?: return null
        // These columns cannot always fit together in a Room cursor window.
        return header.copy(
            markdown = readNoteText { syncNoteBytes(id, 0, it) },
            baseMarkdown = readNoteText { syncNoteBytes(id, 1, it) },
            plainText = readNoteText { syncNoteBytes(id, 2, it) }
        ).recoverNoteText()
    }

    @Query("SELECT * FROM note_assets WHERE noteId = :noteId AND deleted = 0")
    suspend fun assets(noteId: String): List<NoteAssetEntity>

    @Query("SELECT * FROM note_assets WHERE sha256 = :sha256 AND deleted = 0 LIMIT 1")
    suspend fun assetByHash(sha256: String): NoteAssetEntity?

    @Query("""
        SELECT conflictId,noteId,'' AS baseMarkdown,'' AS localMarkdown,'' AS remoteMarkdown,
            remoteDeviceId,createdAt,resolvedAt
        FROM note_conflicts WHERE resolvedAt = 0 ORDER BY createdAt DESC
    """)
    fun observeUnresolvedConflicts(): Flow<List<NoteConflictEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolders(items: List<NoteFolderEntity>)

    // Android's UTF-16 string binding consumes an initial byte-order mark. Bind the
    // UTF-8 bytes and cast in SQLite so these remain TEXT, including on old databases.
    @Query("""
        INSERT OR REPLACE INTO notes (noteId,folderId,title,markdown,plainText,contentHash,
            baseContentHash,baseMarkdown,pinned,createdAt,updatedAt,modifiedBy,deleted,deletedAt)
        VALUES (:noteId,:folderId,CAST(:title AS TEXT),CAST(:markdown AS TEXT),CAST(:plainText AS TEXT),
            :contentHash,:baseContentHash,CAST(:baseMarkdown AS TEXT),:pinned,:createdAt,:updatedAt,
            :modifiedBy,:deleted,:deletedAt)
    """)
    suspend fun replaceNote(
        noteId: String, folderId: String?, title: ByteArray, markdown: ByteArray, plainText: ByteArray,
        contentHash: String, baseContentHash: String, baseMarkdown: ByteArray, pinned: Boolean,
        createdAt: Long, updatedAt: Long, modifiedBy: String, deleted: Boolean, deletedAt: Long
    )

    @Transaction
    suspend fun upsertNotes(items: List<NoteEntity>) {
        for (note in items) with(note) {
            replaceNote(noteId, folderId, title.toByteArray(), markdown.toByteArray(), plainText.toByteArray(),
                contentHash, baseContentHash, baseMarkdown.toByteArray(), pinned, createdAt, updatedAt,
                modifiedBy, deleted, deletedAt)
        }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAssets(items: List<NoteAssetEntity>)

    @Query("""
        INSERT OR IGNORE INTO note_conflicts (conflictId,noteId,baseMarkdown,localMarkdown,remoteMarkdown,
            remoteDeviceId,createdAt,resolvedAt)
        VALUES (:conflictId,:noteId,CAST(:base AS TEXT),CAST(:local AS TEXT),CAST(:remote AS TEXT),
            :remoteDeviceId,:createdAt,:resolvedAt)
    """)
    suspend fun insertConflict(
        conflictId: String, noteId: String, base: ByteArray, local: ByteArray, remote: ByteArray,
        remoteDeviceId: String, createdAt: Long, resolvedAt: Long
    )

    @Transaction
    suspend fun upsertConflicts(items: List<NoteConflictEntity>) {
        for (conflict in items) with(conflict) {
            insertConflict(conflictId, noteId, baseMarkdown.toByteArray(), localMarkdown.toByteArray(),
                remoteMarkdown.toByteArray(), remoteDeviceId, createdAt, resolvedAt)
        }
    }

    @Transaction
    suspend fun conflictsFor(noteId: String): List<NoteConflictEntity> = readConflicts(noteId)

    @Query("""
        SELECT conflictId,noteId,'' AS baseMarkdown,'' AS localMarkdown,'' AS remoteMarkdown,
            remoteDeviceId,createdAt,resolvedAt FROM note_conflicts
    """)
    suspend fun allConflictHeaders(): List<NoteConflictEntity>

    @Transaction
    suspend fun allConflicts(): List<NoteConflictEntity> =
        allConflictHeaders().map { header ->
            header.copy(
                baseMarkdown = readNoteText { conflictBytes(header.conflictId, 0, it) },
                localMarkdown = readNoteText { conflictBytes(header.conflictId, 1, it) },
                remoteMarkdown = readNoteText { conflictBytes(header.conflictId, 2, it) }
            )
        }

    @Query("""
        SELECT conflictId,noteId,'' AS baseMarkdown,'' AS localMarkdown,'' AS remoteMarkdown,
            remoteDeviceId,createdAt,resolvedAt FROM note_conflicts WHERE noteId = :noteId
    """)
    suspend fun conflictHeaders(noteId: String): List<NoteConflictEntity>

    @Query("""
        SELECT substr(CAST(COALESCE(CASE :field WHEN 0 THEN baseMarkdown WHEN 1 THEN localMarkdown ELSE remoteMarkdown END, '') AS BLOB),
            :offset, 65536) FROM note_conflicts WHERE conflictId = :id
    """)
    suspend fun conflictBytes(id: String, field: Int, offset: Int): ByteArray?

    @Transaction
    suspend fun readConflicts(noteId: String): List<NoteConflictEntity> =
        conflictHeaders(noteId).map { header ->
            header.copy(
                baseMarkdown = readNoteText { conflictBytes(header.conflictId, 0, it) },
                localMarkdown = readNoteText { conflictBytes(header.conflictId, 1, it) },
                remoteMarkdown = readNoteText { conflictBytes(header.conflictId, 2, it) }
            )
        }

    @Query("SELECT noteId FROM note_conflicts GROUP BY noteId HAVING count(*) > 1")
    suspend fun possibleConflictAliases(): List<String>

    @Query("DELETE FROM note_conflicts WHERE noteId = :id")
    suspend fun clearConflictsFor(id: String)

    @Transaction
    suspend fun normalizeConflicts() {
        for (noteId in possibleConflictAliases()) {
            val rows = readConflicts(noteId)
            val normalized = normalizeNoteConflicts(rows)
            if (normalized.size != rows.size) {
                clearConflictsFor(noteId)
                upsertConflicts(normalized)
            }
        }
    }

    @Query("SELECT EXISTS(SELECT 1 FROM note_remote_receipts WHERE snapshotHash=:hash)")
    suspend fun hasRemoteReceipt(hash: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRemoteReceipt(receipt: NoteRemoteReceiptEntity)

    @Query("DELETE FROM note_remote_receipts")
    suspend fun clearRemoteReceipts()

    @androidx.room.Transaction
    suspend fun commitRemoteNote(noteId: String, expected: NoteEntity?, replacement: NoteEntity?,
        conflict: NoteConflictEntity?, receipt: NoteRemoteReceiptEntity, admit: () -> Unit = {}): NoteRemoteWrites? {
        admit()
        if (expected != null && hasRemoteReceipt(receipt.snapshotHash)) return NoteRemoteWrites()
        val newConflict = conflict != null && conflictsFor(noteId).none { sameConflictContent(it, conflict) }
        if (!commitNote(noteId, expected, replacement, conflict)) return null
        insertRemoteReceipt(receipt)
        admit()
        return NoteRemoteWrites(
            changedNotes = if (replacement != null && replacement != expected) 1 else 0,
            addedConflicts = if (newConflict) 1 else 0
        )
    }

    @Query("""
        SELECT EXISTS(SELECT 1 FROM note_conflicts WHERE noteId = :note AND baseMarkdown = CAST(:base AS TEXT)
            AND localMarkdown = CAST(:local AS TEXT) AND remoteMarkdown = CAST(:remote AS TEXT) AND remoteDeviceId = :device)
    """)
    suspend fun hasConflictBytes(note: String, base: ByteArray, local: ByteArray, remote: ByteArray, device: String): Boolean

    suspend fun hasConflictContent(note: String, base: String, local: String, remote: String, device: String): Boolean =
        hasConflictBytes(note, base.toByteArray(), local.toByteArray(), remote.toByteArray(), device)

    @Query("SELECT EXISTS(SELECT 1 FROM note_conflicts WHERE conflictId = :id)")
    suspend fun hasConflictId(id: String): Boolean

    @Transaction
    suspend fun commitSyncedNote(noteId: String, expected: NoteEntity?, replacement: NoteEntity?,
        conflict: NoteConflictEntity?, receipt: NoteRemoteReceiptEntity, admit: () -> Unit): NoteRemoteWrites? {
        admit()
        if (hasRemoteReceipt(receipt.snapshotHash)) return NoteRemoteWrites()
        if (readSyncNote(noteId) != expected) return null
        val newConflict = conflict != null && !hasConflictContent(noteId, conflict.baseMarkdown,
            conflict.localMarkdown, conflict.remoteMarkdown, conflict.remoteDeviceId)
        if (newConflict && conflict != null) {
            check(!hasConflictId(conflict.conflictId)) { "conflict_identity_mismatch" }
            upsertConflicts(listOf(conflict))
        }
        if (replacement != null) upsertNotes(listOf(replacement))
        insertRemoteReceipt(receipt)
        admit()
        return NoteRemoteWrites(if (replacement != null && replacement != expected) 1 else 0, if (newConflict) 1 else 0)
    }

    @androidx.room.Transaction
    suspend fun captureConflict(noteId: String, conflictId: String): NoteConflictCapture? {
        normalizeConflicts()
        val current = readSyncNote(noteId)?.takeUnless { it.deleted } ?: return null
        val open = readConflicts(noteId).filter { it.resolvedAt == 0L }.sortedBy { it.conflictId }
        val selected = open.find { it.conflictId == conflictId } ?: return null
        return NoteConflictCapture(selected, current, java.util.Collections.unmodifiableList(open.toList()))
    }

    /** Room serializes the read-basis check and every business write together. */
    @androidx.room.Transaction
    suspend fun commitNote(
        noteId: String, expected: NoteEntity?, replacement: NoteEntity?,
        conflict: NoteConflictEntity? = null, resolvedId: String? = null, resolvedAt: Long = 0L,
        expectedConflicts: List<NoteConflictEntity>? = null
    ): Boolean {
        if (readSyncNote(noteId) != expected) return false
        if (resolvedId != null) {
            normalizeConflicts()
            // The captured conflict and note are checked inside this final transaction.
            if (expected == null || expected.deleted || conflict == null || conflict.conflictId != resolvedId ||
                conflict.resolvedAt != 0L) return false
            val open = readConflicts(noteId).filter { it.resolvedAt == 0L }.sortedBy { it.conflictId }
            if (open != (expectedConflicts ?: listOf(conflict)).sortedBy { it.conflictId } ||
                open.find { it.conflictId == resolvedId } != conflict) return false
        } else if (conflict != null) {
            val known = readConflicts(noteId)
            val sameId = known.find { it.conflictId == conflict.conflictId }
            check(sameId == null || sameConflictContent(sameId, conflict)) { "conflict_identity_mismatch" }
            if (known.none { sameConflictContent(it, conflict) }) upsertConflicts(listOf(conflict))
            else System.err.println("notes_conflict_tuple_seen")
        }
        if (replacement != null) upsertNotes(listOf(replacement))
        if (resolvedId != null) resolveConflict(resolvedId, resolvedAt)
        return true
    }

    @Query("UPDATE note_conflicts SET resolvedAt = :resolvedAt WHERE conflictId = :conflictId")
    suspend fun resolveConflict(conflictId: String, resolvedAt: Long)
    @Query("DELETE FROM note_conflicts")
    suspend fun clearConflicts()
    @Query("DELETE FROM note_assets")
    suspend fun clearAssets()
    @Query("DELETE FROM notes")
    suspend fun clearNotes()
    @Query("DELETE FROM note_folders")
    suspend fun clearFolders()
    @androidx.room.Transaction
    suspend fun clearForAccountSwitch() {
        clearRemoteReceipts()
        clearConflicts()
        clearAssets()
        clearNotes()
        clearFolders()
        clearEditorPreferences()
    }
}


private suspend fun readNoteText(readPart: suspend (Int) -> ByteArray?): String {
    val bytes = java.io.ByteArrayOutputStream()
    do {
        val part = readPart(bytes.size() + 1) ?: ByteArray(0)
        check(bytes.size() + part.size <= MAX_NOTE_TEXT_BYTES) { "备忘录超过同步大小限制" }
        bytes.write(part)
    } while (part.size == 65536)
    return bytes.toString(Charsets.UTF_8.name())
}
