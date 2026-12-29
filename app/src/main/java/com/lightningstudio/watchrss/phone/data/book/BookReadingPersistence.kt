package com.lightningstudio.watchrss.phone.data.book

import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName="book_reading_meta")
data class BookReadingMetaEntity(@PrimaryKey val id:Int=1,val epoch:String,val seq:Long=0,val root:String="",val count:Long=0,val initialized:Boolean=false)
@Entity(tableName="book_reading_versions",primaryKeys=["bookId","chapterIndex"])
data class BookReadingVersionEntity(val bookId:String,val chapterIndex:Int,val seq:Long,val hash:String)
@Entity(tableName="book_reading_journal",indices=[Index(value=["bookId","chapterIndex","seq"])])
data class BookReadingJournalEntity(@PrimaryKey val seq:Long,val bookId:String,val chapterIndex:Int,val stateJson:String)
@Entity(tableName="book_reading_roots")
data class BookReadingRootEntity(@PrimaryKey val bookId:String,val root:String,val count:Long)
@Entity(tableName="book_reading_hash_dirty")
data class BookReadingHashDirtyEntity(@PrimaryKey val bookId:String)
@Entity(tableName="book_reading_dirty")
data class BookReadingDirtyEntity(@PrimaryKey val articleId:String,val revision:Long)
@Entity(tableName="book_reading_peers")
data class BookReadingPeerEntity(@PrimaryKey val peer:String,val localEpoch:String,val localSeq:Long,val remoteEpoch:String,val remoteSeq:Long,val root:String)
@Entity(tableName="book_capture_meta")
data class BookCaptureMetaEntity(@PrimaryKey val id:Int=1,val registrationRevision:Long=0,val checkedRevision:Long=-1,val sourceStateJson:String="")

@Dao interface BookReadingDao {
    @Query("SELECT * FROM book_reading_meta WHERE id=1") suspend fun meta():BookReadingMetaEntity?
    @Insert(onConflict=OnConflictStrategy.REPLACE) suspend fun putMeta(row:BookReadingMetaEntity)
    @Query("SELECT * FROM book_reading_versions WHERE bookId=:id AND chapterIndex=:index") suspend fun version(id:String,index:Int):BookReadingVersionEntity?
    @Insert(onConflict=OnConflictStrategy.REPLACE) suspend fun putVersion(row:BookReadingVersionEntity)
    @Query("DELETE FROM book_reading_versions WHERE bookId=:id AND chapterIndex=:index") suspend fun deleteVersion(id:String,index:Int)
    @Query("DELETE FROM book_reading_journal WHERE bookId=:id AND chapterIndex=:index") suspend fun deleteJournal(id:String,index:Int)
    @Insert suspend fun append(row:BookReadingJournalEntity)
    @Query("SELECT seq,bookId,chapterIndex," + SMALL_BOOK_JSON + " FROM book_reading_journal WHERE seq IN " +
        "(SELECT MAX(j.seq) FROM book_reading_journal j INNER JOIN book_reading_versions v ON v.bookId=j.bookId AND v.chapterIndex=j.chapterIndex WHERE j.seq>:from AND j.seq<=:to GROUP BY j.bookId,j.chapterIndex) ORDER BY seq")
    suspend fun entryHeaders(from: Long, to: Long): List<BookReadingJournalEntity>
    @Query("SELECT substr(stateJson,:offset,65536) FROM book_reading_journal WHERE seq=:seq")
    suspend fun entryJsonSlice(seq: Long, offset: Int): String
    @Transaction suspend fun entries(from: Long, to: Long): List<BookReadingJournalEntity> =
        entryHeaders(from, to).map { row ->
            if (row.stateJson.isNotEmpty()) row else row.copy(stateJson = readBookJson { entryJsonSlice(row.seq, it) })
        }
    @Query("SELECT * FROM book_reading_versions WHERE bookId=:id ORDER BY chapterIndex") suspend fun leaves(id:String):List<BookReadingVersionEntity>
    @Insert(onConflict=OnConflictStrategy.REPLACE) suspend fun putRoot(row:BookReadingRootEntity)
    @Query("DELETE FROM book_reading_roots WHERE bookId=:id") suspend fun deleteRoot(id:String)
    @Query("SELECT * FROM book_reading_roots ORDER BY bookId") suspend fun roots():List<BookReadingRootEntity>
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun dirtyHash(row:BookReadingHashDirtyEntity)
    @Query("SELECT bookId FROM book_reading_hash_dirty ORDER BY bookId") suspend fun dirtyHashes():List<String>
    @Query("DELETE FROM book_reading_hash_dirty WHERE bookId=:id") suspend fun cleanHash(id:String)
    @Query("SELECT * FROM book_reading_dirty ORDER BY articleId LIMIT 100") suspend fun dirty():List<BookReadingDirtyEntity>
    @Query("SELECT * FROM book_reading_dirty WHERE articleId > :after ORDER BY articleId LIMIT 100")
    suspend fun dirtyAfter(after:String):List<BookReadingDirtyEntity>
    @Query("DELETE FROM book_reading_dirty WHERE articleId=:id AND revision=:revision") suspend fun clean(id:String,revision:Long)
    @Query("DELETE FROM book_reading_dirty WHERE articleId=:id") suspend fun cleanProjection(id:String)
    @Query("SELECT * FROM book_reading_peers WHERE peer=:peer") suspend fun peer(peer:String):BookReadingPeerEntity?
    @Insert(onConflict=OnConflictStrategy.REPLACE) suspend fun putPeer(row:BookReadingPeerEntity)
    @Query("SELECT * FROM book_capture_meta WHERE id=1") suspend fun registration():BookCaptureMetaEntity?
    @Insert(onConflict=OnConflictStrategy.REPLACE) suspend fun putRegistration(row:BookCaptureMetaEntity)
}

/** Triggers cover every DAO writer, including SQL-only read/unread and list updates. */
object BookReadingSchema {
    fun create(db:SupportSQLiteDatabase) {
        listOf(
            "CREATE TABLE IF NOT EXISTS book_reading_meta(id INTEGER NOT NULL PRIMARY KEY,epoch TEXT NOT NULL,seq INTEGER NOT NULL,root TEXT NOT NULL,count INTEGER NOT NULL,initialized INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS book_reading_versions(bookId TEXT NOT NULL,chapterIndex INTEGER NOT NULL,seq INTEGER NOT NULL,hash TEXT NOT NULL,PRIMARY KEY(bookId,chapterIndex))",
            "CREATE TABLE IF NOT EXISTS book_reading_journal(seq INTEGER NOT NULL PRIMARY KEY,bookId TEXT NOT NULL,chapterIndex INTEGER NOT NULL,stateJson TEXT NOT NULL)",
            "CREATE INDEX IF NOT EXISTS index_book_reading_journal_bookId_chapterIndex_seq ON book_reading_journal(bookId,chapterIndex,seq)",
            "CREATE TABLE IF NOT EXISTS book_reading_roots(bookId TEXT NOT NULL PRIMARY KEY,root TEXT NOT NULL,count INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS book_reading_hash_dirty(bookId TEXT NOT NULL PRIMARY KEY)",
            "CREATE TABLE IF NOT EXISTS book_reading_dirty(articleId TEXT NOT NULL PRIMARY KEY,revision INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS book_reading_peers(peer TEXT NOT NULL PRIMARY KEY,localEpoch TEXT NOT NULL,localSeq INTEGER NOT NULL,remoteEpoch TEXT NOT NULL,remoteSeq INTEGER NOT NULL,root TEXT NOT NULL)",
            "CREATE TABLE IF NOT EXISTS book_capture_meta(id INTEGER NOT NULL PRIMARY KEY,registrationRevision INTEGER NOT NULL,checkedRevision INTEGER NOT NULL,sourceStateJson TEXT NOT NULL)"
        ).forEach(db::execSQL)
        install(db)
    }
    fun installBinaryScanWitness(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS b2_book_scan_revision (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)")
        db.execSQL("INSERT OR IGNORE INTO b2_book_scan_revision VALUES(1,0)")
        val bump = "UPDATE b2_book_scan_revision SET revision=revision+1 WHERE id=1;"
        for (op in listOf("insert", "update", "delete")) {
            db.execSQL("CREATE TRIGGER IF NOT EXISTS b2_book_scan_$op AFTER $op ON imported_books BEGIN $bump END")
        }
    }

    fun binaryScanRevision(db: SupportSQLiteDatabase): Long =
        db.query("SELECT revision FROM b2_book_scan_revision WHERE id=1").use {
            check(it.moveToFirst())
            it.getLong(0)
        }

    private const val INTERACTED_REPAIR_VERSION = 2

    private fun hasObject(db: SupportSQLiteDatabase, type: String, name: String): Boolean =
        db.query("SELECT 1 FROM sqlite_master WHERE type=? AND name=? LIMIT 1", arrayOf(type, name)).use { it.moveToFirst() }

    private fun hasInitializedMeta(db: SupportSQLiteDatabase): Boolean =
        hasObject(db, "table", "book_reading_meta") &&
            db.query("SELECT initialized FROM book_reading_meta WHERE id=1").use { it.moveToFirst() && it.getInt(0) != 0 }

    private fun repairVersion(db: SupportSQLiteDatabase): Int =
        if (!hasObject(db, "table", "book_reading_schema_meta")) 0
        else db.query("SELECT repairVersion FROM book_reading_schema_meta WHERE id=1").use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun install(db:SupportSQLiteDatabase) {
        val hadRowTriggers = hasObject(db, "trigger", "book_reading_state_insert") &&
            hasObject(db, "trigger", "book_reading_state_update") &&
            hasObject(db, "trigger", "book_reading_state_delete")
        val currentRepairVersion = repairVersion(db)
        db.execSQL("CREATE TABLE IF NOT EXISTS book_reading_row_dirty(bookId TEXT NOT NULL,chapterIndex INTEGER NOT NULL,PRIMARY KEY(bookId,chapterIndex))")
        db.execSQL("CREATE TABLE IF NOT EXISTS book_reading_schema_meta(id INTEGER NOT NULL PRIMARY KEY,repairVersion INTEGER NOT NULL)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_reading_state_insert AFTER INSERT ON imported_book_reading BEGIN INSERT OR IGNORE INTO book_reading_row_dirty(bookId,chapterIndex) VALUES(NEW.bookId,NEW.chapterIndex); END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_reading_state_update AFTER UPDATE ON imported_book_reading WHEN OLD.stateJson IS NOT NEW.stateJson BEGIN INSERT OR IGNORE INTO book_reading_row_dirty(bookId,chapterIndex) VALUES(NEW.bookId,NEW.chapterIndex); END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_reading_state_delete AFTER DELETE ON imported_book_reading BEGIN INSERT OR IGNORE INTO book_reading_row_dirty(bookId,chapterIndex) VALUES(OLD.bookId,OLD.chapterIndex); END")
        if ((!hadRowTriggers || currentRepairVersion < INTERACTED_REPAIR_VERSION) && hasInitializedMeta(db)) {
            db.execSQL("""INSERT OR IGNORE INTO book_reading_row_dirty(bookId,chapterIndex)
                SELECT bookId,chapterIndex FROM imported_book_reading
                UNION
                SELECT bookId,chapterIndex FROM book_reading_versions""")
            db.execSQL("""INSERT OR IGNORE INTO book_reading_hash_dirty(bookId)
                SELECT bookId FROM book_reading_roots
                WHERE bookId NOT IN (SELECT DISTINCT bookId FROM imported_book_reading)""")
            db.execSQL("""DELETE FROM book_reading_journal
                WHERE NOT EXISTS (SELECT 1 FROM book_reading_versions v WHERE v.bookId=book_reading_journal.bookId AND v.chapterIndex=book_reading_journal.chapterIndex)""")
        }
        if (currentRepairVersion < INTERACTED_REPAIR_VERSION) {
            db.execSQL(
                "INSERT OR REPLACE INTO book_reading_schema_meta(id,repairVersion) VALUES(1,?)",
                arrayOf<Any>(INTERACTED_REPAIR_VERSION)
            )
        }
        val fields=listOf("sourceDeviceId","isRead","readingProgress","readingPositionBytes","readingPositionContentHash","readingPositionChangedAt",
            "favoriteSaved","favoriteChangedAt","favoriteSortOrder","watchLaterSaved","watchLaterChangedAt","watchLaterSortOrder","deleted","deletedAt")
        val mark="INSERT INTO book_reading_dirty(articleId,revision) VALUES(NEW.articleId,1) ON CONFLICT(articleId) DO UPDATE SET revision=revision+1;"
        val mapped="EXISTS(SELECT 1 FROM imported_book_chapters WHERE articleId=NEW.articleId)"
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_reading_article_insert AFTER INSERT ON phone_articles WHEN $mapped BEGIN $mark END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_reading_article_update AFTER UPDATE ON phone_articles WHEN $mapped AND (${fields.joinToString(" OR "){"NEW.$it IS NOT OLD.$it"}}) BEGIN $mark END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_reading_mapping_insert AFTER INSERT ON imported_book_chapters BEGIN $mark END")
        val imported="lower(trim(NEW.url)) LIKE 'https://watchrss.local/import-%'"
        val revision="INSERT INTO book_capture_meta(id,registrationRevision,checkedRevision,sourceStateJson) VALUES(1,1,-1,'') ON CONFLICT(id) DO UPDATE SET registrationRevision=registrationRevision+1;"
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_registration_insert AFTER INSERT ON phone_articles WHEN $imported AND NOT $mapped BEGIN $revision END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS book_registration_update AFTER UPDATE ON phone_articles WHEN $imported AND NOT $mapped AND (NEW.url IS NOT OLD.url OR NEW.title IS NOT OLD.title OR NEW.contentHash IS NOT OLD.contentHash OR NEW.contentText IS NOT OLD.contentText OR NEW.contentHtml IS NOT OLD.contentHtml OR NEW.rssSourceUrl IS NOT OLD.rssSourceUrl) BEGIN $revision END")
    }
}
