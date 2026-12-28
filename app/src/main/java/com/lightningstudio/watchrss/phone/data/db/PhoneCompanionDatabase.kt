package com.lightningstudio.watchrss.phone.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.data.book.bookSourceUrl
import com.lightningstudio.watchrss.phone.data.book.readStoredBookJson
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.reader.ReaderBackgroundAssetEntity
import com.lightningstudio.watchrss.phone.data.reader.ReaderDeletionEntity
import com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetDao
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetEntity
import com.lightningstudio.watchrss.phone.data.note.NoteAssetEntity
import com.lightningstudio.watchrss.phone.data.note.NoteConflictEntity
import com.lightningstudio.watchrss.phone.data.note.NoteDao
import com.lightningstudio.watchrss.phone.data.note.NoteEntity
import com.lightningstudio.watchrss.phone.data.note.NoteFolderEntity

@Database(
    entities = [
        PhoneSavedItemEntity::class,
        PhoneArticleEntity::class,
        PhoneRssSourceEntity::class,
        SyncChangeLogEntity::class,
        SyncPeerStateEntity::class,
        ReaderPresetEntity::class,
        ReaderFontAssetEntity::class,
        ReaderBackgroundAssetEntity::class,
        ReaderDeletionEntity::class,
        NoteFolderEntity::class,
        NoteEntity::class,
        NoteAssetEntity::class,
        NoteConflictEntity::class,
        com.lightningstudio.watchrss.phone.data.note.NoteRemoteReceiptEntity::class,
        AppMetaEntity::class,
        ArticleProvenanceEntity::class,
        ArticleOriginalEntity::class,
        ArticleProvenanceVersion::class,
        PhoneLlmTokenUsageEntity::class,
        PhoneTokenUsageSyncState::class,
        com.lightningstudio.watchrss.phone.data.book.BookEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookChapterEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingMetaEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingVersionEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingJournalEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingRootEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingHashDirtyEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingDirtyEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookReadingPeerEntity::class,
        com.lightningstudio.watchrss.phone.data.book.BookCaptureMetaEntity::class
    ],
    version = 21,
    exportSchema = false
)
abstract class PhoneCompanionDatabase : RoomDatabase() {
    abstract fun articleProvenanceDao():ArticleProvenanceDao
    abstract fun bookReadingDao():com.lightningstudio.watchrss.phone.data.book.BookReadingDao
    abstract fun bookDao():com.lightningstudio.watchrss.phone.data.book.BookDao
    abstract fun phoneSavedItemDao(): PhoneSavedItemDao
    abstract fun phoneArticleDao(): PhoneArticleDao
    abstract fun b2ArticleDao(): B2ArticleDao
    abstract fun phoneRssSourceDao(): PhoneRssSourceDao
    abstract fun syncChangeLogDao(): SyncChangeLogDao
    abstract fun syncPeerStateDao(): SyncPeerStateDao
    abstract fun readerPresetDao(): ReaderPresetDao
    abstract fun noteDao(): NoteDao
    abstract fun appMetaDao(): AppMetaDao
    abstract fun llmTokenUsageDao(): PhoneLlmTokenUsageDao

    companion object {
        /** A pre-update trigger captures the old source once, before any legacy writer can replace it. */
        fun installArticleProvenanceWitnesses(db:SupportSQLiteDatabase) {
            val existing=db.query("SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name IN ('article_provenance_freeze_insert','article_provenance_freeze_update')").use{it.moveToFirst();it.getInt(0)}
            if(existing==2)return
            val readingEvidence="contentText!='' OR COALESCE(contentHtml,'')!='' OR isRead!=0 OR readingProgress!=0 OR readingPositionBytes!=0 OR readingPositionContentHash!=''"
            val clock="CASE WHEN readingPositionChangedAt>0 THEN readingPositionChangedAt WHEN $readingEvidence THEN updatedAt ELSE 0 END"
            db.execSQL("INSERT OR IGNORE INTO article_register_provenance(articleId,legacySource,legacyReadingClock,raw,pending) SELECT articleId,sourceDeviceId,$clock,'',NULL FROM phone_articles WHERE articleId NOT IN (SELECT articleId FROM imported_book_chapters)")
            for((event,prefix) in listOf("INSERT" to "NEW","UPDATE" to "OLD")) {
                val c="CASE WHEN $prefix.readingPositionChangedAt>0 THEN $prefix.readingPositionChangedAt WHEN $prefix.contentText!='' OR COALESCE($prefix.contentHtml,'')!='' OR $prefix.isRead!=0 OR $prefix.readingProgress!=0 OR $prefix.readingPositionBytes!=0 OR $prefix.readingPositionContentHash!='' THEN $prefix.updatedAt ELSE 0 END"
                db.execSQL("CREATE TRIGGER IF NOT EXISTS article_provenance_freeze_${event.lowercase()} BEFORE $event ON phone_articles BEGIN INSERT OR IGNORE INTO article_register_provenance(articleId,legacySource,legacyReadingClock,raw,pending) VALUES($prefix.articleId,$prefix.sourceDeviceId,$c,'',NULL); END")
            }
        }
        private fun projectMissingImportedBooks(db: SupportSQLiteDatabase) {
            runCatching {
                db.query(
                    "SELECT bookId, sourceUrl, stateJson FROM imported_books WHERE sourceUrl IS NOT NULL AND sourceUrl != '' AND NOT EXISTS(SELECT 1 FROM phone_rss_sources WHERE url = imported_books.sourceUrl)"
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val source = cursor.getString(1) ?: continue
                        val state = runCatching { org.json.JSONObject(cursor.getString(2)) }.getOrNull() ?: continue
                        if (state.optBoolean("deleted", false)) continue
                        val title = state.optString("title").ifBlank { source }
                        val chapterCount = state.optInt("chapterCount", 0)
                        val kindLabel = if (state.optString("kind", "txt") == "epub") "EPUB 导入" else "TXT 导入"
                        val desc = if (chapterCount > 0) "$kindLabel · $chapterCount 章" else kindLabel
                        val updatedAt = state.optLong("updatedAt", System.currentTimeMillis())
                        val deviceId = state.optString("sourceDeviceId", "")
                        db.execSQL(
                            "INSERT OR IGNORE INTO phone_rss_sources(url,title,description,siteUrl,imageUrl,sourceDeviceId,createdAt,updatedAt,deleted,deletedAt,isPinned,sortOrder,useOriginalContent,continuePlaybackInBackground) VALUES(?,?,?,NULL,NULL,?,?,?,0,0,0,0,0,0)",
                            arrayOf<Any?>(source, title, desc, deviceId, updatedAt, updatedAt)
                        )
                    }
                }
            }
        }
        val ARTICLE_PROVENANCE_CALLBACK=object:RoomDatabase.Callback() {
            override fun onOpen(db:SupportSQLiteDatabase) {
                com.lightningstudio.watchrss.phone.syncv2.SyncV2Schema.beforeBusinessOpen(db)
                try {
                    com.lightningstudio.watchrss.phone.data.note.normalizeStoredNoteConflicts(db)
                } catch (error: Throwable) {
                    runCatching {
                        android.util.Log.w("PhoneCompanionDatabase", "normalizeStoredNoteConflicts failed on open", error)
                    }
                }
                installArticleProvenanceWitnesses(db)
                installCloudLocalChanges(db)
                com.lightningstudio.watchrss.phone.syncv2.SyncV2Schema.onOpen(db)
                projectMissingImportedBooks(db)
            }
        }
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Remove the old guards before any business write can compile them on Android 11.
                for (domain in listOf("library", "books")) {
                    for (op in listOf("INSERT", "UPDATE", "DELETE")) {
                        database.execSQL("DROP TRIGGER IF EXISTS ble_fast_phone_rss_sources_${domain}_$op")
                    }
                }
                database.execSQL("ALTER TABLE imported_books ADD COLUMN sourceUrl TEXT DEFAULT NULL")
                var after: String? = null
                while (true) {
                    val where = if (after == null) "" else "WHERE bookId>?"
                    val ids = database.query("SELECT bookId FROM imported_books $where ORDER BY bookId LIMIT 64",
                        after?.let { arrayOf(it) } ?: emptyArray<String>()).use { rows ->
                        buildList { while (rows.moveToNext()) add(rows.getString(0)) }
                    }
                    if (ids.isEmpty()) break
                    for (id in ids) {
                        val raw = readStoredBookJson(database::query, id, "")
                        val source = bookSourceUrl(raw)
                        if (source != null) database.execSQL(
                            "UPDATE imported_books SET sourceUrl=? WHERE bookId=?", arrayOf(source, id)
                        )
                    }
                    after = ids.last()
                }
            }
        }

        val MIGRATION_19_20=object:Migration(19,20) {
            override fun migrate(database:SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS note_remote_receipts (snapshotHash TEXT NOT NULL PRIMARY KEY,noteId TEXT NOT NULL)")
                com.lightningstudio.watchrss.phone.data.note.normalizeStoredNoteConflicts(database)
            }
        }
        val MIGRATION_18_19=object:Migration(18,19) {
            override fun migrate(database:SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS article_register_provenance (articleId TEXT NOT NULL PRIMARY KEY,legacySource TEXT NOT NULL,legacyReadingClock INTEGER NOT NULL,raw TEXT NOT NULL,pending TEXT)")
                database.execSQL("CREATE TABLE IF NOT EXISTS article_register_originals (articleId TEXT NOT NULL,contentHash TEXT NOT NULL,contentText TEXT NOT NULL,contentHtml TEXT,retainedAt INTEGER NOT NULL,PRIMARY KEY(articleId,contentHash))")
                database.execSQL("CREATE TABLE IF NOT EXISTS article_register_versions (articleId TEXT NOT NULL,sha256 TEXT NOT NULL,raw TEXT NOT NULL,PRIMARY KEY(articleId,sha256))")
                installArticleProvenanceWitnesses(database)
            }
        }
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS phone_articles (
                        articleId TEXT NOT NULL PRIMARY KEY,
                        sourceDeviceId TEXT NOT NULL,
                        url TEXT NOT NULL,
                        title TEXT NOT NULL,
                        siteName TEXT NOT NULL,
                        excerpt TEXT NOT NULL,
                        contentHtml TEXT,
                        contentText TEXT NOT NULL,
                        imageUrl TEXT,
                        contentHash TEXT NOT NULL,
                        importedAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL,
                        favoriteSaved INTEGER NOT NULL,
                        favoriteChangedAt INTEGER NOT NULL,
                        favoriteSortOrder INTEGER NOT NULL,
                        watchLaterSaved INTEGER NOT NULL,
                        watchLaterChangedAt INTEGER NOT NULL,
                        watchLaterSortOrder INTEGER NOT NULL,
                        deleted INTEGER NOT NULL,
                        deletedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_articles_url ON phone_articles(url)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_articles_favoriteSaved_favoriteSortOrder ON phone_articles(favoriteSaved, favoriteSortOrder)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_articles_watchLaterSaved_watchLaterSortOrder ON phone_articles(watchLaterSaved, watchLaterSortOrder)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN independentSaved INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN independentChangedAt INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN independentSortOrder INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN rssSourceUrl TEXT")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN rssSourceTitle TEXT")
                database.execSQL(
                    """
                    UPDATE phone_articles
                    SET independentSaved = 1,
                        independentChangedAt = updatedAt,
                        independentSortOrder = updatedAt
                    WHERE deleted = 0 AND favoriteSaved = 0 AND watchLaterSaved = 0
                    """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_articles_independentSaved_independentSortOrder ON phone_articles(independentSaved, independentSortOrder)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_articles_rssSourceUrl_updatedAt ON phone_articles(rssSourceUrl, updatedAt)")
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS phone_rss_sources (
                        url TEXT NOT NULL PRIMARY KEY,
                        sourceDeviceId TEXT NOT NULL,
                        title TEXT NOT NULL,
                        description TEXT NOT NULL,
                        siteUrl TEXT,
                        imageUrl TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL,
                        sortOrder INTEGER NOT NULL,
                        deleted INTEGER NOT NULL,
                        deletedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_rss_sources_deleted_sortOrder ON phone_rss_sources(deleted, sortOrder)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                val importedRoot = ImportedContentIds.ROOT_SOURCE_URL.replace("'", "''")
                database.execSQL(
                    """
                    DELETE FROM phone_articles
                    WHERE rssSourceUrl = '$importedRoot'
                      AND (
                          length(COALESCE(contentHtml, '')) + length(contentText) > 180000
                          OR length(contentText) > 120000
                          OR length(COALESCE(contentHtml, '')) > 120000
                      )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE phone_rss_sources ADD COLUMN isPinned INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN syncBodyHash TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN syncBodyByteCount INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN syncChunkSize INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN syncChunkHashesJson TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE phone_articles ADD COLUMN syncMetadataHash TEXT NOT NULL DEFAULT ''")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_phone_articles_syncBodyHash ON phone_articles(syncBodyHash)")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS sync_change_log (
                        seq INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        kind TEXT NOT NULL,
                        entityId TEXT NOT NULL,
                        changedAt INTEGER NOT NULL,
                        originDeviceId TEXT NOT NULL,
                        reason TEXT NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_sync_change_log_kind_entityId ON sync_change_log(kind, entityId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_sync_change_log_seq ON sync_change_log(seq)")
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS sync_peer_state (
                        peerDeviceId TEXT NOT NULL PRIMARY KEY,
                        lastLocalSeqAckedByPeer INTEGER NOT NULL DEFAULT 0,
                        lastRemoteSeqApplied INTEGER NOT NULL DEFAULT 0,
                        lastFullSyncAt INTEGER NOT NULL DEFAULT 0,
                        lastProtocolVersion INTEGER NOT NULL DEFAULT 0,
                        updatedAt INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE phone_articles ADD COLUMN readingProgress REAL NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE phone_articles ADD COLUMN isRead INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE phone_rss_sources ADD COLUMN useOriginalContent INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE phone_rss_sources ADD COLUMN continuePlaybackInBackground INTEGER NOT NULL DEFAULT 0"
                )
                database.createAppMetaTable()
                database.createLlmTokenUsageTable()
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.ensureSplitBaselineSchema()
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.ensureSplitBaselineSchema()
                database.createReaderPresetTables()
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.createAppMetaTable()
                database.createLlmTokenUsageTable()
                database.createReaderPresetTables()
                database.execSQL(
                    "ALTER TABLE phone_articles ADD COLUMN readingPositionBytes INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE phone_articles ADD COLUMN readingPositionContentHash TEXT NOT NULL DEFAULT ''"
                )
                database.execSQL(
                    "ALTER TABLE phone_articles ADD COLUMN readingPositionChangedAt INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.createAppMetaTable()
                database.createLlmTokenUsageTable()
                database.createReaderPresetTables()
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.createNoteTables()
            }
        }

        val MIGRATION_17_18 = object:Migration(17,18) {
            override fun migrate(database:SupportSQLiteDatabase) {
                com.lightningstudio.watchrss.phone.data.book.BookReadingSchema.create(database)
            }
        }

        val MIGRATION_16_17 = object:Migration(16,17) {
            override fun migrate(database:SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS imported_books (bookId TEXT NOT NULL PRIMARY KEY,stateJson TEXT NOT NULL,packageSha256 TEXT NOT NULL,packageBytes INTEGER NOT NULL)")
                database.execSQL("CREATE TABLE IF NOT EXISTS imported_book_chapters (bookId TEXT NOT NULL,chapterIndex INTEGER NOT NULL,articleId TEXT NOT NULL,PRIMARY KEY(bookId,chapterIndex))")
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_imported_book_chapters_articleId ON imported_book_chapters(articleId)")
                database.execSQL("CREATE TABLE IF NOT EXISTS imported_book_reading (bookId TEXT NOT NULL,chapterIndex INTEGER NOT NULL,stateJson TEXT NOT NULL,PRIMARY KEY(bookId,chapterIndex))")
            }
        }

        val MIGRATION_15_16 = object : Migration(15,16) {
            override fun migrate(database:SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE llm_token_usage ADD COLUMN remoteKey TEXT")
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_llm_token_usage_remoteKey ON llm_token_usage(remoteKey)")
                database.execSQL("CREATE TABLE IF NOT EXISTS llm_token_usage_sync_state (peerDeviceId TEXT NOT NULL PRIMARY KEY, usageEpoch TEXT NOT NULL, afterId INTEGER NOT NULL)")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("DROP INDEX IF EXISTS index_reader_background_assets_sha256")
            }
        }
    }
}

private fun SupportSQLiteDatabase.createNoteTables() {
    execSQL("""CREATE TABLE IF NOT EXISTS note_folders (folderId TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, sortOrder INTEGER NOT NULL, updatedAt INTEGER NOT NULL, modifiedBy TEXT NOT NULL, deleted INTEGER NOT NULL, deletedAt INTEGER NOT NULL)""")
    execSQL("CREATE INDEX IF NOT EXISTS index_note_folders_deleted_sortOrder ON note_folders(deleted, sortOrder)")
    execSQL("""CREATE TABLE IF NOT EXISTS notes (noteId TEXT NOT NULL PRIMARY KEY, folderId TEXT, title TEXT NOT NULL, markdown TEXT NOT NULL, plainText TEXT NOT NULL, contentHash TEXT NOT NULL, baseContentHash TEXT NOT NULL, baseMarkdown TEXT NOT NULL, pinned INTEGER NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, modifiedBy TEXT NOT NULL, deleted INTEGER NOT NULL, deletedAt INTEGER NOT NULL)""")
    execSQL("CREATE INDEX IF NOT EXISTS index_notes_folderId_deleted_pinned_updatedAt ON notes(folderId, deleted, pinned, updatedAt)")
    execSQL("CREATE INDEX IF NOT EXISTS index_notes_deleted_updatedAt ON notes(deleted, updatedAt)")
    execSQL("CREATE INDEX IF NOT EXISTS index_notes_contentHash ON notes(contentHash)")
    execSQL("""CREATE TABLE IF NOT EXISTS note_assets (assetId TEXT NOT NULL PRIMARY KEY, noteId TEXT NOT NULL, sha256 TEXT NOT NULL, displayName TEXT NOT NULL, mimeType TEXT NOT NULL, byteCount INTEGER NOT NULL, storageKey TEXT NOT NULL, isOriginal INTEGER NOT NULL, createdAt INTEGER NOT NULL, deleted INTEGER NOT NULL, deletedAt INTEGER NOT NULL)""")
    execSQL("CREATE INDEX IF NOT EXISTS index_note_assets_noteId ON note_assets(noteId)")
    execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_note_assets_sha256 ON note_assets(sha256)")
    execSQL("""CREATE TABLE IF NOT EXISTS note_conflicts (conflictId TEXT NOT NULL PRIMARY KEY, noteId TEXT NOT NULL, baseMarkdown TEXT NOT NULL, localMarkdown TEXT NOT NULL, remoteMarkdown TEXT NOT NULL, remoteDeviceId TEXT NOT NULL, createdAt INTEGER NOT NULL, resolvedAt INTEGER NOT NULL)""")
    execSQL("CREATE INDEX IF NOT EXISTS index_note_conflicts_noteId_resolvedAt ON note_conflicts(noteId, resolvedAt)")
}

private fun SupportSQLiteDatabase.createReaderPresetTables() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS reader_presets (
            id TEXT NOT NULL PRIMARY KEY,
            name TEXT NOT NULL,
            payloadJson TEXT NOT NULL,
            updatedAt INTEGER NOT NULL,
            modifiedBy TEXT NOT NULL,
            deleted INTEGER NOT NULL
        )
        """.trimIndent()
    )
    execSQL("CREATE INDEX IF NOT EXISTS index_reader_presets_deleted_name ON reader_presets(deleted, name)")
    execSQL("CREATE INDEX IF NOT EXISTS index_reader_presets_updatedAt ON reader_presets(updatedAt)")
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS reader_font_assets (
            id TEXT NOT NULL PRIMARY KEY,
            sha256 TEXT NOT NULL,
            displayName TEXT NOT NULL,
            familyName TEXT NOT NULL,
            fileName TEXT NOT NULL,
            mimeType TEXT NOT NULL,
            byteCount INTEGER NOT NULL,
            faceCount INTEGER NOT NULL,
            metadataJson TEXT NOT NULL,
            updatedAt INTEGER NOT NULL,
            modifiedBy TEXT NOT NULL,
            deleted INTEGER NOT NULL
        )
        """.trimIndent()
    )
    execSQL("CREATE INDEX IF NOT EXISTS index_reader_font_assets_deleted_displayName ON reader_font_assets(deleted, displayName)")
    execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_reader_font_assets_sha256 ON reader_font_assets(sha256)")
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS reader_background_assets (
            id TEXT NOT NULL PRIMARY KEY,
            sha256 TEXT NOT NULL,
            displayName TEXT NOT NULL,
            kind TEXT NOT NULL,
            mimeType TEXT NOT NULL,
            masterFileName TEXT NOT NULL,
            byteCount INTEGER NOT NULL,
            durationMs INTEGER NOT NULL,
            width INTEGER NOT NULL,
            height INTEGER NOT NULL,
            posterAssetId TEXT,
            variantsJson TEXT NOT NULL,
            updatedAt INTEGER NOT NULL,
            modifiedBy TEXT NOT NULL,
            deleted INTEGER NOT NULL
        )
        """.trimIndent()
    )
    execSQL("CREATE INDEX IF NOT EXISTS index_reader_background_assets_deleted_displayName ON reader_background_assets(deleted, displayName)")
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS reader_deletions (
            kind TEXT NOT NULL,
            entityId TEXT NOT NULL,
            deletedAt INTEGER NOT NULL,
            deletedBy TEXT NOT NULL,
            PRIMARY KEY(kind, entityId)
        )
        """.trimIndent()
    )
    execSQL("CREATE INDEX IF NOT EXISTS index_reader_deletions_deletedAt ON reader_deletions(deletedAt)")
}

private fun SupportSQLiteDatabase.ensureSplitBaselineSchema() {
    addColumnIfMissing(
        table = "phone_articles",
        column = "isRead",
        definition = "INTEGER NOT NULL DEFAULT 0"
    )
    addColumnIfMissing(
        table = "phone_rss_sources",
        column = "useOriginalContent",
        definition = "INTEGER NOT NULL DEFAULT 0"
    )
    addColumnIfMissing(
        table = "phone_rss_sources",
        column = "continuePlaybackInBackground",
        definition = "INTEGER NOT NULL DEFAULT 0"
    )
    createAppMetaTable()
    createLlmTokenUsageTable()
}

private fun SupportSQLiteDatabase.addColumnIfMissing(
    table: String,
    column: String,
    definition: String
) {
    val exists = query("PRAGMA table_info(`$table`)").use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        generateSequence { if (cursor.moveToNext()) cursor else null }
            .any { it.getString(nameIndex) == column }
    }
    if (!exists) {
        execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
    }
}

private fun SupportSQLiteDatabase.createAppMetaTable() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS app_meta (
            key TEXT NOT NULL PRIMARY KEY,
            value TEXT NOT NULL
        )
        """.trimIndent()
    )
}

private fun SupportSQLiteDatabase.createLlmTokenUsageTable() {
    execSQL(
        """
        CREATE TABLE IF NOT EXISTS llm_token_usage (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            provider TEXT NOT NULL,
            model TEXT NOT NULL,
            requestId TEXT NOT NULL,
            createdAt INTEGER NOT NULL,
            promptTokens INTEGER,
            completionTokens INTEGER,
            totalTokens INTEGER,
            reasoningTokens INTEGER,
            cachedPromptTokens INTEGER,
            inputTokens INTEGER,
            outputTokens INTEGER,
            promptTokenCount INTEGER,
            candidatesTokenCount INTEGER,
            totalTokenCount INTEGER
        )
        """.trimIndent()
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS index_llm_token_usage_createdAt " +
            "ON llm_token_usage(createdAt)"
    )
    execSQL(
        "CREATE INDEX IF NOT EXISTS index_llm_token_usage_provider_model " +
            "ON llm_token_usage(provider, model)"
    )
}
