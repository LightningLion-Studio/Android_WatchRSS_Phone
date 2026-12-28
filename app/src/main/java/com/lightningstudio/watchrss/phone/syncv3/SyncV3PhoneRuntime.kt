package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.connection.bluetooth.NoteSyncPayload
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.book.BookPackageFiles
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import com.lightningstudio.watchrss.phone.offline.OfflineItemKey
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyCodec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteAssetNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** One authenticated round owns its keys and temporary ciphertext. */
internal class SyncV3PhoneRuntime(
    private val http: SyncV3Http,
    private val database: PhoneCompanionDatabase,
    scope: String,
    accountId: String,
    private val device: String,
    private val roots: Map<Int, ByteArray>,
    scratch: File,
    private val files: File,
    private val books: ImportedBookStore?,
    private val check: () -> Unit,
    private val diagnostic: (String) -> Unit = {},
    appVersion: String = BuildConfig.VERSION_NAME,
    private val canContinue: () -> Boolean = { true },
    private val uploadProgress: SyncV3UploadProgressTracker? = null,
    private val verifiedFirstKeyVersion: Int? = 1
) : AutoCloseable {
    init { check(scratch.isDirectory || scratch.mkdirs() || scratch.isDirectory) }
    private val spool = java.nio.file.Files.createTempDirectory(scratch.toPath(), "round-").toFile().also {
        synchronized(activeSpools) { activeSpools.add(it.absolutePath) }
    }
    val keys = SyncV3Keys(accountId) { roots[it.toInt()] }
    private val blobs = SyncV3BlobCodec(keys)
    private val cache = SyncV3WireCache(File(scratch, "ciphertext/$scope"))
    private val reader = SyncV3BlobReader(http, blobs) { cid -> localBlob(cid)?.readBytes() ?: cache.read(cid) }
    private val store = SyncV3RoomStore(
        database, scope, keys, device, check,
        diagnostic = diagnostic, appVersion = appVersion
    ) { cid -> check(); localBlob(cid)?.readBytes() ?: cache.read(cid) }
    private val codec = SyncV3OpCodec(keys)
    private val engine = SyncV3Engine(
        http = http,
        codec = codec,
        store = store,
        manifestReader = { parseCanonicalObject(blobs.open(it)) },
        prepareIncoming = ::prepareIncoming,
        prepareOutgoing = ::prepareOutgoing,
        hydrateNote = ::hydrateIncomingNote,
        diagnostic = diagnostic,
        canContinue = canContinue,
        uploadProgress = uploadProgress,
        resolveUploadCardKeys = ::resolveUploadCardKeys
    )

    private fun resolveUploadCardKeys(intent: SyncV3Intent): Set<String> {
        if (intent.entity.deleted) return emptySet()
        val keys = defaultSyncV3UploadCardKeys(intent).toMutableSet()
        if (intent.entity.key.type != "book") return keys
        val bookId = intent.entity.payload.stringOrNull("bookId")?.takeIf(String::isNotBlank)
            ?: intent.entity.key.id
        if (bookId.isBlank()) return keys
        val sourceUrls = linkedSetOf<String>()
        intent.entity.payload.stringOrNull("sourceUrl")?.takeIf(String::isNotBlank)?.let(sourceUrls::add)
        runCatching {
            val db = database.openHelper.readableDatabase
            db.query("SELECT sourceUrl FROM imported_books WHERE bookId=? LIMIT 1", arrayOf(bookId)).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    cursor.getString(0)?.takeIf(String::isNotBlank)?.let { url ->
                        sourceUrls.add(url)
                        keys.add(OfflineItemKey.source(url))
                    }
                }
            }
            db.query("SELECT articleId FROM imported_book_chapters WHERE bookId=?", arrayOf(bookId)).use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.takeIf(String::isNotBlank)?.let { articleId ->
                        keys.add(OfflineItemKey.article(articleId))
                    }
                }
            }
            for (url in sourceUrls) {
                if (!ImportedContentIds.isImportedTextArticleUrl(url)) continue
                db.query("SELECT articleId FROM phone_articles WHERE url=? AND deleted=0", arrayOf(url)).use { cursor ->
                    while (cursor.moveToNext()) {
                        cursor.getString(0)?.takeIf(String::isNotBlank)?.let { articleId ->
                            keys.add(OfflineItemKey.article(articleId))
                        }
                    }
                }
            }
        }
        return keys
    }

    private fun localBlob(cid: String): File? {
        SyncV2Codec.unhex(cid, 32)
        return File(spool, cid).takeIf(File::isFile)
    }

    private fun stage(cid: String, bytes: ByteArray) { File(spool, cid).writeBytes(bytes) }

    private val historicalGaps = mutableMapOf<SyncV3EntityKey, Pair<String, String>>()
    var pendingReason: SyncV3PendingReason? = null
        private set

    suspend fun round(status: JSONObject): Boolean {
        pendingReason = null
        historicalGaps.clear()
        keys.selectNaturalIdVersion(status, verifiedFirstKeyVersion)
        books?.ensureRegistered()
        val adopted = engine.round(status)
        pendingReason = if (adopted && engine.pendingReason == SyncV3PendingReason.MISSING_BODY &&
            engine.skippedUnknownTypes().isEmpty() && store.onlyHistoricalAssetGaps(status.getString("libraryId"), historicalGaps))
            SyncV3PendingReason.ATTACHMENT_RECOVERY else engine.pendingReason
        return adopted
    }

    fun hasRepack() = store.entities().any { it.key.type == "book" && !it.deleted &&
        it.payload.optJSONObject("legacyBody") != null && it.payload.isNull("bodyManifestCid") }

    suspend fun migration(
        status: JSONObject,
        admission: SyncV3Migration.Admission,
        follow: suspend (JSONObject) -> SyncV2PhoneProduct.V3FenceHead
    ): SyncV3Migration.Outcome {
        if (!admission.canDrive) return SyncV3Migration.Outcome("defer")
        // Existing TXT imports, including single-page CLI files, use the same
        // content-derived book and progress identities as an ordinary V3 round.
        check()
        keys.selectNaturalIdVersion(status, verifiedFirstKeyVersion)
        fun blocked(): Boolean {
            val reason = SyncV3MigrationPreflight.localBlocker(database.openHelper.readableDatabase) ?: return false
            diagnostic("sync_v3_migration_deferred:code=$reason")
            return true
        }
        if (blocked()) return SyncV3Migration.Outcome("defer")
        books?.ensureRegistered(forceScan = true)
        if (blocked()) return SyncV3Migration.Outcome("defer")
        if (database.phoneArticleDao().unregisteredBookMetadata().any {
                !it.deleted && ImportedContentIds.isImportedTextArticleUrl(it.url)
            }) {
            diagnostic("sync_v3_migration_deferred:code=client_migration_missing_import")
            return SyncV3Migration.Outcome("defer")
        }
        http.observeStatus(status)
        var library: String? = status.stringOrNull("libraryId")
        return SyncV3Migration(http, engine, codec, object : SyncV3Migration.Input {
            private var manifest: SyncV3SourceManifest? = null
            override fun sourceManifest() = manifest

            override suspend fun preCopy(library: String) {
                check()
                // No bookshelf media uploads during the v2 control-plane cutover.
            }

            override suspend fun project(fence: JSONObject, version: Long): List<SyncV3Intent> {
                val frozenLibrary = fence.getString("libraryId")
                if (library != null && library != frozenLibrary) throw SyncV3Error("library_changed")
                library = frozenLibrary
                val head = follow(fence)
                check()
                val inventory = head.source.withLocal(database)
                val inputs = store.migrationIntents(head)
                manifest = inventory.withChannels(inputs)
                val projected = buildList {
                    for (intent in inputs.sortedBy { it.entity.key.order }) {
                        val entity = intent.entity
                        val carrier = head.books[entity.key.id]
                        val prepared = if (entity.key.type == "book" && !entity.deleted) {
                            val sourceHash = entity.payload.stringOrNull("sourceHash")
                            if (carrier != null && (sourceHash == null || sourceHash == carrier.sha256)) {
                                bindLegacyCarrier(intent, carrier)
                            } else {
                                prepareOutgoing(frozenLibrary, version, intent, head.assets)
                            }
                        } else if (entity.key.type == "channel" && !entity.deleted) {
                            val pool = head.sourceIds[entity.payload.optString("url")]?.takeIf { id ->
                                runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false)
                            }
                            if (pool == null) intent else intent.copy(entity = entity.copy(payload = entity.payload.copyJson()
                                .put("publicSourceId", pool).put("kind", "public_rss")))
                        } else {
                            prepareOutgoing(frozenLibrary, version, intent, head.assets)
                        }
                        add(prepared)
                    }
                }
                return projected
            }
        }, diagnostic = diagnostic, blob = { cid -> check(); localBlob(cid)?.readBytes() ?: cache.read(cid) }, canContinue = canContinue).drive(admission, "head")
    }

    private fun bindLegacyCarrier(
        intent: SyncV3Intent, carrier: SyncV2BodyCodec.MigrationCarrier
    ): SyncV3Intent {
        val entity = intent.entity
        val payload = entity.payload.copyJson().put("sourceHash", carrier.sha256)
            .put("plainTotalBytes", carrier.bytes).put("bodyManifestCid", JSONObject.NULL)
            .put("catalogCid", JSONObject.NULL).put("legacyBody", JSONObject().put("carrierId", carrier.id)
                .put("packageBytes", carrier.bytes))
        return intent.copy(entity = entity.copy(payload = payload), legacyCarriers = listOf(carrier.id))
    }

    private suspend fun prepareOutgoing(library: String, version: Long, intent: SyncV3Intent): SyncV3Intent =
        prepareOutgoing(library, version, intent, emptyMap())

    private suspend fun prepareOutgoing(
        library: String, version: Long, intent: SyncV3Intent,
        assets: Map<String, SyncV2BodyCodec.MigrationCarrier>
    ): SyncV3Intent {
        check()
        val row = intent.entity
        val id = row.key.id
        val payload = row.payload.copyJson()
        if (row.deleted) {
            // Keep only identity fields; encrypted tombstones have a 512-byte wire limit.
            val tombstone = compactTombstone(row.key.type, payload, row.hlc)
            return intent.copy(entity = row.copy(payload = tombstone))
        }

        val staged = mutableSetOf<String>()
        if (row.key.type == "book" && payload.isNull("legacyBody") && payload.isNull("bodyManifestCid")) {
            val (file, localHash) = books?.packageForSync(id) ?: run {
                val db = database.openHelper.readableDatabase
                val header = db.v3Rows("""SELECT packageBytes,
                    (SELECT count(*) FROM imported_book_chapters WHERE bookId=?) AS mapped
                    FROM imported_books WHERE bookId=?""", id, id).singleOrNull()
                throw SyncV3MissingLocalBody(when {
                    books == null -> MissingBodySource.BOOK_NO_STORE
                    header == null -> MissingBodySource.BOOK_NO_ROW
                    header.optInt("mapped") == 0 -> MissingBodySource.BOOK_NO_CHAPTERS
                    header.optInt("mapped") != payload.optInt("chapterCount") -> MissingBodySource.BOOK_INCOMPLETE
                    header.optLong("packageBytes") <= 0 -> MissingBodySource.BOOK_NO_PACKAGE
                    else -> MissingBodySource.BOOK_REBUILD_FAILED
                })
            }
            val hash = payload.stringOrNull("sourceHash") ?: localHash
            if (hash != localHash) throw SyncV3Error("client_local_edit_changed")
            val packed = SyncV3Books.repack(file, spool, hash, payload.getInt("chapterCount"), blobs, version) { cid, wire ->
                stage(cid, wire)
                cache.retain(File(spool, cid))
                staged.add(cid)
            }
            payload.put("sourceHash", hash).put("plainTotalBytes", packed.body.manifest.getLong("plainTotalBytes"))
                .put("bodyManifestCid", packed.body.cid).put("catalogCid", packed.catalog.cid)
        }
        if (row.key.type == "note") {
            if (intent.conflictMarkdown == null && store.isNotePendingHydration(id)) {
                try {
                    hydrateNote(library, id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: SyncV3HttpError) {
                    if (error.code == "library_changed") throw error
                    diagnostic("sync_v3_prepare_hydrate_deferred:${error.code}")
                } catch (_: IOException) {
                    diagnostic("sync_v3_prepare_hydrate_deferred:io")
                } catch (_: SyncV3Error) {
                    diagnostic("sync_v3_prepare_hydrate_deferred:error")
                }
            }
            val note = if (intent.conflictMarkdown == null) {
                database.noteDao().note(id) ?: throw SyncV3Error("client_local_edit_changed")
            } else null
            val stillPendingPlaceholder = note != null && store.isNotePendingHydration(id) &&
                NoteSyncPayload.isUnhydratedPlaceholder(note)
            if (stillPendingPlaceholder) {
                // Never treat an unhydrated placeholder note as a user-edited empty body.
                // Preserve authenticated remote contentCid/bodyManifestCid, contentSha256, and attachments.
                if (!store.isCurrent(intent)) throw SyncV3Error("client_local_edit_changed")
            } else {
                val text = intent.conflictMarkdown ?: requireNotNull(note).markdown
                val body = text.toByteArray(Charsets.UTF_8)
                val hash = v3Cid(body)
                // Never certify an unverified legacy body by sending a new digest for a
                // title-only edit. Keep this note pending while other changes continue.
                if (note != null && note.contentHash.length == 64 && note.contentHash != hash)
                    throw SyncV3MissingLocalBody(MissingBodySource.NOTE_UNAVAILABLE)
                store.rememberNote(hash, text)
                if (hash != payload.stringOrNull("contentSha256") || payload.isNull("contentCid")) {
                    payload.put("contentCid", pack(SyncV3BlobKind.NOTE_BODY, version, body, staged))
                }
                payload.put("contentSha256", hash).put("contentBytes", body.size)
                    .put("excerpt", (note?.plainText ?: com.lightningstudio.watchrss.phone.data.note.MarkdownNoteCodec.toPlainText(text)).take(120))
                val existing = payload.optJSONArray("attachments")?.objects().orEmpty().associateBy { it.optString("assetId") }
                val attachments = syncV3AssetKeys(text).sorted().map { key ->
                    existing[key]?.takeIf { !it.isNull("manifestCid") || !it.isNull("legacyCarrierId") } ?: run {
                        val db = database.openHelper.readableDatabase
                        val source = SyncV2NoteAssetNames.metadataSource(db)
                        val metadata = db.v3Rows(
                            "SELECT mimeType,displayName,sha256,byteCount FROM $source WHERE storageKey=? AND deleted=0 LIMIT 1", key
                        ).firstOrNull() ?: existing[key]
                        val file = NoteAssetFiles.readable(db, files, key)?.takeIf(File::isFile)
                            ?: restoreMissingAlias(key, source, metadata)
                        val selected = NoteAssetFiles.reference(db, key)
                        fun matches(digest: String, size: Long): Boolean =
                            (selected == null || selected.sha256 == digest && selected.bytes == size) &&
                                metadata?.syncV3MatchesAsset(digest, size) != false
                        val attachment = JSONObject().put("assetId", key)
                            .put("mime", metadata?.stringOrNull("mimeType") ?: metadata?.stringOrNull("mime") ?: "application/octet-stream")
                            .put("originalFilename", metadata?.stringOrNull("displayName") ?: metadata?.stringOrNull("originalFilename") ?: key)
                        if (file == null) {
                            val carrier = assets[key]
                            if (carrier != null && matches(carrier.sha256, carrier.bytes)) {
                                attachment.put("bytes", carrier.bytes).put("manifestCid", JSONObject.NULL)
                                    .put("legacyCarrierId", carrier.id)
                            } else {
                                // Keep the entire edit pending, including the Markdown asset locator.
                                if (metadata == null && selected == null && carrier == null)
                                    reportUnregisteredAsset(intent, text, hash, key, source)
                                throw SyncV3MissingLocalBody(when {
                                    carrier != null -> MissingBodySource.NOTE_CARRIER
                                    selected != null -> MissingBodySource.NOTE_REFERENCE
                                    metadata == null -> MissingBodySource.NOTE_UNREGISTERED
                                    else -> MissingBodySource.NOTE_UNAVAILABLE
                                })
                            }
                        } else {
                            if (file.length() !in 1..MAX_NOTE_BLOB) throw SyncV3Error("client_state_limit")
                            val raw = file.readBytes()
                            if (!matches(v3Cid(raw), raw.size.toLong()))
                                throw SyncV3MissingLocalBody(MissingBodySource.NOTE_METADATA)
                            attachment.put("bytes", raw.size)
                                .put("manifestCid", pack(SyncV3BlobKind.ATTACHMENT, version, raw, staged))
                                .put("legacyCarrierId", JSONObject.NULL)
                        }
                    }
                }
                payload.put("attachments", JSONArray(attachments))
                if (!store.isCurrent(intent)) throw SyncV3Error("client_local_edit_changed")
            }
        }
        val references = (staged + engine.references(library, payload)).sorted()
        return intent.copy(entity = row.copy(payload = payload), references = references, legacyCarriers = engine.carriers(payload))
    }

    private fun reportUnregisteredAsset(intent: SyncV3Intent, text: String, hash: String, key: String, source: String) {
        val db = database.openHelper.readableDatabase
        val prior = store.entity(intent.entity.key)
        val origin = when {
            intent.legacyBranch != null -> "conflict"
            prior == null || prior.version == "0" -> "new"
            prior.payload.stringOrNull("contentSha256") == hash -> "same"
            else -> "edit"
        }
        val images = com.lightningstudio.watchrss.phone.connection.bluetooth.NoteAssetSyncPayload.referencedStorageKeys(text)
        val uuid = Regex("(?i)[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}(?:[.].*)?")
        val kind = when {
            key in images -> "image"
            text.contains("](assets/$key", ignoreCase = true) -> "link"
            else -> "html"
        }
        val shape = when {
            uuid.matches(key) -> "uuid"
            Regex("(?i)[a-f0-9]{64}(?:[.].*)?").matches(key) -> "digest"
            else -> "other"
        }
        val record = when {
            db.query("SELECT 1 FROM $source WHERE storageKey=? AND deleted<>0", arrayOf(key)).use { it.moveToFirst() } -> "deleted"
            db.query("SELECT 1 FROM note_assets WHERE assetId=? AND deleted=0", arrayOf(key)).use { it.moveToFirst() } -> "id"
            else -> "absent"
        }
        diagnostic("sync_v3_asset_gap:$origin:$kind:$shape:$record")
        // This is a display distinction only. Keep the missing attachment in the retry queue.
        if (origin == "same" && kind == "image" && shape == "uuid" && record == "absent" &&
            prior != null && prior.version == intent.expectedVersion && prior.payload.optJSONArray("attachments")?.length() == 0 &&
            prior.payload.optLong("contentBytes", -1) == text.toByteArray().size.toLong() &&
            prior.payload.stringOrNull("contentCid")?.matches(Regex("[0-9a-f]{64}")) == true &&
            intent.localToken != null && com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyRepository.onlyImageReferences(text) &&
            images == syncV3AssetKeys(text) && images.all { name ->
                check()
                uuid.matches(name) && NoteAssetFiles.selection(db, name) == null && !NoteAssetFiles.legacy(files, name).exists() &&
                    !db.query("SELECT 1 FROM $source WHERE storageKey=? OR assetId=? OR assetId=? LIMIT 1",
                        arrayOf(name, name, name.substringBefore('.'))).use { it.moveToFirst() }
            }) {
            historicalGaps[intent.entity.key] = prior.version to intent.localToken
        }
    }

    // A V2 import may have registered two filenames for one image. Only a current
    // real digest and size authorize recovery. Never guess by name or change Markdown.
    private fun restoreMissingAlias(key: String, source: String, metadata: JSONObject?): File? {
        val digest = metadata?.stringOrNull("sha256")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
        val size = metadata.optLong("byteCount")
        if (size !in 1L..MAX_NOTE_BLOB) return null
        val expected = BookPackageFiles.Revision(digest, size)
        val db = database.openHelper.writableDatabase
        val previous = NoteAssetFiles.selection(db, key)
        if (previous != null && previous.revision != expected || NoteAssetFiles.current(db, files, key).exists()) return null
        fun bound(name: String) = db.query(
            "SELECT 1 FROM $source WHERE storageKey=? AND sha256=? AND byteCount=? AND deleted=0",
            arrayOf<Any>(name, digest, size)
        ).use { it.moveToFirst() } && db.syncV3MayPublishAsset(name, expected)
        if (!bound(key) || NoteAssetFiles.ownerKeys(db, key).isEmpty()) return null
        val candidates = db.v3Rows("SELECT storageKey FROM $source WHERE sha256=? AND byteCount=? AND deleted=0 AND storageKey<>? LIMIT 16",
            digest, size, key)
        for (candidate in candidates) {
            val other = candidate.getString("storageKey")
            if (!NoteAssetFiles.isSafe(other) || !bound(other)) continue
            val original = NoteAssetFiles.verifiedOriginal(db, files, other, expected) { check() } ?: continue
            val bytes = original.file.readBytes()
            if (bytes.size.toLong() != size || v3Cid(bytes) != digest || !original.isCurrent()) continue
            check()
            if (previous != null) {
                NoteAssetFiles.restoreReferenced(db, files, key, bytes)
            } else {
                val target = NoteAssetFiles.legacy(files, key)
                db.beginTransactionNonExclusive()
                try {
                    check()
                    if (!bound(key) || !bound(other) || NoteAssetFiles.selection(db, key) != null ||
                        NoteAssetFiles.ownerKeys(db, key).isEmpty() || !original.isCurrent() || target.exists()) return null
                    com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.writeBytes(target, bytes, null)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                NoteAssetFiles.published()
            }
            return NoteAssetFiles.verifiedOriginal(db, files, key, expected) { check() }?.file
        }
        return null
    }

    private fun pack(kind: SyncV3BlobKind, version: Long, plain: ByteArray, staged: MutableSet<String>): String {
        if (plain.size.toLong() > MAX_NOTE_BLOB) throw SyncV3Error("client_state_limit")
        return SyncV3BlobPacker.pack(blobs, kind, version, SyncV2Codec.sha(plain), plain.size.toLong(), 4,
            { index, length -> plain.copyOfRange(index * V3_BLOCK, index * V3_BLOCK + length) },
            { cid, wire -> stage(cid, wire); staged.add(cid) }).cid
    }

    private suspend fun prepareIncoming(library: String, entities: List<SyncV3Entity>) {
        for (row in entities) {
            hydrateIncomingNote(library, row)
        }
    }

    suspend fun hydrateNote(library: String, noteId: String): Boolean {
        val entity = store.pendingHydrationNote(noteId) ?: return false
        if (!hydrateIncomingNote(library, entity)) return false
        store.applyHydratedNote(entity)
        return !store.isNotePendingHydration(noteId)
    }

    private suspend fun hydrateIncomingNote(library: String, row: SyncV3Entity): Boolean {
        if (row.key.type != "note" || row.deleted) return false
        val payload = row.payload
        val hash = payload.stringOrNull("contentSha256") ?: return false
        val contentCid = payload.stringOrNull("contentCid")
        if (!store.hasNote(hash) && contentCid != null) {
            val raw = readBlob(library, contentCid, SyncV3BlobKind.NOTE_BODY, payload.getLong("contentBytes"))
            if (v3Cid(raw) != hash) throw SyncV3Error("client_chunk_corrupt")
            store.rememberNote(hash, Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString())
            // A temporarily unavailable attachment must not keep the verified text hidden.
            // The pending row remains until all attachment locators have been verified.
            if (payload.optJSONArray("attachments")?.objects().orEmpty().any { it.syncV3AttachmentLocator() != null } &&
                store.isNotePendingHydration(row.key.id)) store.applyHydratedNote(row)
        }
        for (attachment in payload.optJSONArray("attachments")?.objects().orEmpty()) {
            val locator = attachment.syncV3AttachmentLocator() ?: continue
            if (store.hasAsset(locator)) continue
            val key = attachment.getString("assetId")
            require(NoteAssetFiles.isSafe(key))
            val expectedBytes = attachment.getLong("bytes")
            if (expectedBytes !in 1L..MAX_NOTE_BLOB) throw SyncV3Error("client_state_limit")
            val cid = attachment.stringOrNull("manifestCid")
            val manifest = cid?.let { reader.manifest(library, it) }
            if (manifest != null && (manifest.header.kind != SyncV3BlobKind.ATTACHMENT ||
                    manifest.value.getLong("plainTotalBytes") != expectedBytes)) throw SyncV3Error("client_chunk_corrupt")
            val legacy = if (manifest == null) readLegacyAttachment(attachment.getString("legacyCarrierId"), key) else null
            val digest = legacy?.let { v3Cid(it) } ?: requireNotNull(manifest).value.getString("plainSha256")
            val revision = BookPackageFiles.Revision(digest, expectedBytes)
            val db = database.openHelper.readableDatabase
            val selected = NoteAssetFiles.selection(db, key)
            if (selected == null) {
                val local = NoteAssetFiles.legacy(files, key)
                if (local.isFile && BookPackageFiles.verify(local, revision) { check() } == null)
                    throw SyncV3Error("client_local_edit_changed")
            }
            if (selected != null && selected.revision != revision || !db.syncV3MayPublishAsset(key, revision))
                throw SyncV3Error("client_local_edit_changed")
            var reference = selected ?: NoteAssetFiles.Reference(revision)
            var original = NoteAssetFiles.candidate(files, reference)
            if (legacy != null && legacy.size.toLong() != expectedBytes) throw SyncV3Error("client_chunk_corrupt")
            if (BookPackageFiles.verify(original, revision) { check() } == null) {
                if (original.exists()) {
                    // Keep a corrupt prior candidate intact until the new digest is verified and published.
                    reference = NoteAssetFiles.replacement(revision)
                    original = NoteAssetFiles.candidate(files, reference)
                }
                val raw = legacy ?: readBlobFromManifest(library, requireNotNull(manifest), expectedBytes)
                val directory = NoteAssetFiles.ensureCandidateDirectory(files)
                val temp = File.createTempFile("sync-v3-", ".part", directory)
                try {
                    java.io.FileOutputStream(temp).use { output -> output.write(raw); output.fd.sync() }
                    check()
                    com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile.linkIfAbsent(original, temp)
                    com.lightningstudio.watchrss.phone.data.local.syncDirectory(directory)
                } finally { temp.delete() }
            }
            if (BookPackageFiles.verify(original, revision) { check() } == null) throw SyncV3Error("client_chunk_corrupt")
            store.rememberAsset(locator, SyncV3RoomModel.DownloadedAsset(reference))
        }
        return true
    }

    private suspend fun readLegacyAttachment(carrier: String, key: String): ByteArray {
        val descriptor = http.legacy(carrier)
        if (descriptor.getString("carrierId") != carrier) throw SyncV3Error("client_chunk_corrupt")
        val root = roots[descriptor.getInt("keyVersion")] ?: throw SyncV3Error("client_key_unavailable")
        if (descriptor.getJSONArray("chunks").length() > 512) throw SyncV3Error("client_state_limit")
        val objects = SyncV2BodyCodec.objects(descriptor)
        var total = 0L
        val context = currentCoroutineContext()
        for ((index, entry) in objects.withIndex()) {
            context.ensureActive()
            check()
            val size = entry.getLong("sizeBytes")
            val limit = if (index == 0) 1048576L else 16777216L
            if (size !in 1L..limit || total + size > 67108864L) throw SyncV3Error("client_state_limit")
            total += size
            val sha = entry.getString("sha256")
            if (localBlob(sha) == null) stage(sha, http.legacyObject(carrier, sha, size.toInt()))
        }
        return SyncV2BodyCodec.migratedAsset(descriptor, carrier, key, root) { sha, _ ->
            context.ensureActive()
            check()
            localBlob(sha)?.readBytes() ?: throw SyncV3Error("client_blob_unavailable")
        }
    }

    private suspend fun readBlob(library: String, cid: String, kind: SyncV3BlobKind, size: Long): ByteArray {
        val manifest = reader.manifest(library, cid)
        if (manifest.header.kind != kind || size !in 0L..MAX_NOTE_BLOB ||
            manifest.value.getLong("plainTotalBytes") != size
        )
            throw SyncV3Error("client_chunk_corrupt")
        return readBlobFromManifest(library, manifest, size)
    }

    private suspend fun readBlobFromManifest(
        library: String,
        manifest: SyncV3BlobReader.Manifest,
        size: Long
    ): ByteArray {
        val segmentCids = manifest.value.getJSONArray("segments").objects().map { it.getString("cid") }
        reader.prefetch(library, segmentCids)
        val bytes = ByteArrayOutputStream(size.toInt())
        for (index in 0 until manifest.count) {
            check()
            bytes.write(reader.plainChunk(library, manifest, index))
        }
        return bytes.toByteArray().also { if (v3Cid(it) != manifest.value.getString("plainSha256")) throw SyncV3Error("client_chunk_corrupt") }
    }

    /** A bounded batch lets the worker relinquish the cloud lock before retrying. */
    suspend fun repack(status: JSONObject, onUnmetered: () -> Boolean): Boolean {
        http.observeStatus(status)
        val library = status.getString("libraryId")
        val version = status.getLong("activeKeyVersion")
        if (!status.getBoolean("writable")) return true
        val observed = store.observedLibrary()
        if (observed != null && observed != library) {
            http.clearDownloadUrlCache()
            store.invalidateLibrary()
        }
        if (store.cursor()?.library != library) return true
        val repacker = SyncV3Repack(
            http = http,
            blobs = blobs,
            scratch = spool,
            onWifi = onUnmetered,
            uploadProgress = uploadProgress,
            resolveCardKeys = { entity -> resolveUploadCardKeys(SyncV3Intent(entity, entity.version)) }
        )
        val candidates = store.entities().filter { it.key.type == "book" && !it.deleted &&
            it.payload.optJSONObject("legacyBody") != null && it.payload.isNull("bodyManifestCid") }
        for (book in candidates.take(2)) {
            currentCoroutineContext().ensureActive()
            check()
            if (!onUnmetered()) return false
            val local = books?.packageForSync(book.key.id)?.takeIf { it.second == book.payload.getString("sourceHash") }
            val legacy = if (local == null) File.createTempFile("legacy-", ".part", spool) else null
            try {
                val source = local?.first ?: requireNotNull(legacy).also { downloadLegacy(book, it, onUnmetered) }
                if (!repacker.run(library, version, book, source, remember = cache::retain) { engine.submit(library, version, it) }) return false
            } catch (error: SyncV3HttpError) {
                if (error.code == "library_changed") store.invalidateLibrary()
                throw error
            } finally { legacy?.delete() }
        }
        return candidates.size <= 2 && !hasRepack()
    }

    private suspend fun downloadLegacy(
        book: SyncV3Entity,
        target: File,
        onUnmetered: () -> Boolean,
        beforeChunk: suspend () -> Unit = {},
        onProgress: (Float) -> Unit = {}
    ) {
        val carrier = book.payload.getJSONObject("legacyBody").getString("carrierId")
        val descriptor = http.legacy(carrier)
        if (descriptor.getString("carrierId") != carrier) throw SyncV3Error("client_chunk_corrupt")
        val root = roots[descriptor.getInt("keyVersion")] ?: throw SyncV3Error("client_key_unavailable")
        val objects = listOf(descriptor.getJSONObject("manifest")) + descriptor.getJSONArray("chunks").objects()
        val total = objects.size.coerceAtLeast(1)
        for ((index, entry) in objects.withIndex()) {
            currentCoroutineContext().ensureActive()
            check()
            beforeChunk()
            if (!onUnmetered()) throw SyncV3Error("client_network_metered")
            val sha = entry.getString("sha256")
            if (localBlob(sha) == null) stage(sha, http.legacyObject(carrier, sha, entry.getInt("sizeBytes")))
            onProgress(((index + 1).toFloat() / total.toFloat()) * 0.9f)
        }
        target.outputStream().buffered().use { output ->
            val context = currentCoroutineContext()
            SyncV3LegacyBook.copy(descriptor, root, book.payload.getString("sourceHash"), book.key.id, output) { sha, _ ->
                context.ensureActive()
                check()
                localBlob(sha)?.readBytes() ?: throw SyncV3Error("client_blob_unavailable")
            }
        }
    }

    data class DownloadedArticleBody(
        val contentText: String,
        val contentHtml: String?,
        val excerpt: String? = null
    )

    /**
     * Downloads ALL chunks of a Sync v3 book into local persistent storage (`ImportedBookStore` +
     * chapter rows in `phone_articles`) so it is 100% offline-available.
     * Calls [beforeChunk] before every network segment/chunk so higher-priority work can preempt cleanly.
     */
    suspend fun downloadBookOffline(
        bookId: String,
        beforeChunk: suspend () -> Unit = {},
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        val bookStore = books ?: throw SyncV3Error("client_blob_unavailable")
        val entity = store.entity(SyncV3EntityKey("book", bookId))
            ?.takeIf { !it.deleted }
            ?: return false
        val expectedHash = entity.payload.stringOrNull("sourceHash")
        val local = bookStore.packageForSync(bookId)
        if (local != null && (expectedHash.isNullOrBlank() || local.second == expectedHash)) {
            beforeChunk()
            onProgress(0.85f)
            bookStore.receivePackage(bookId, local.first, check, forceRepair = true)
            onProgress(1f)
            return true
        }

        val bodyManifestCid = entity.payload.stringOrNull("bodyManifestCid")
        val hasLegacy = entity.payload.optJSONObject("legacyBody") != null
        if (bodyManifestCid == null && !hasLegacy) return false

        val library = store.cursor()?.library ?: throw SyncV3Error("client_state_unavailable")
        beforeChunk()
        val status = http.status()
        if (syncV3Track(status) != SyncV3Track.V3 || status.stringOrNull("libraryId") != library) {
            throw SyncV3Error("library_changed")
        }
        http.observeStatus(status)

        val staged = File.createTempFile("book-offline-", ".jsonl", spool)
        try {
            if (bodyManifestCid != null) {
                downloadManifestBlobToFile(
                    library = library,
                    manifestCid = bodyManifestCid,
                    expectedKinds = setOf(SyncV3BlobKind.BOOK_BODY),
                    expectedPlainHash = expectedHash,
                    target = staged,
                    beforeChunk = beforeChunk,
                    onProgress = { ratio -> onProgress(ratio * 0.9f) }
                )
            } else {
                downloadLegacy(
                    book = entity,
                    target = staged,
                    onUnmetered = { true },
                    beforeChunk = beforeChunk,
                    onProgress = onProgress
                )
            }
            currentCoroutineContext().ensureActive()
            check()
            onProgress(0.92f)
            bookStore.receivePackage(bookId, staged, check, forceRepair = true)
            onProgress(1f)
            return true
        } finally {
            staged.delete()
        }
    }

    /**
     * Downloads a Sync v3 bookmark's `bodyManifestCid` blob if present, returning its decoded body.
     * Returns `null` if the article has no Sync v3 `bodyManifestCid` (caller may fall back to URL fetch).
     */
    suspend fun downloadArticleBodyOffline(
        articleId: String,
        beforeChunk: suspend () -> Unit = {},
        onProgress: (Float) -> Unit = {}
    ): DownloadedArticleBody? {
        val bookmark = store.bookmarkByArticleId(articleId) ?: return null
        val bodyManifestCid = bookmark.payload.stringOrNull("bodyManifestCid") ?: return null
        val library = store.cursor()?.library ?: throw SyncV3Error("client_state_unavailable")
        beforeChunk()
        val status = http.status()
        if (syncV3Track(status) != SyncV3Track.V3 || status.stringOrNull("libraryId") != library) {
            throw SyncV3Error("library_changed")
        }
        http.observeStatus(status)

        val staged = File.createTempFile("article-offline-", ".body", spool)
        try {
            downloadManifestBlobToFile(
                library = library,
                manifestCid = bodyManifestCid,
                expectedKinds = setOf(SyncV3BlobKind.RSS_BODY, SyncV3BlobKind.BOOK_BODY),
                expectedPlainHash = null,
                target = staged,
                beforeChunk = beforeChunk,
                onProgress = { ratio -> onProgress(ratio * 0.95f) }
            )
            if (staged.length() > MAX_NOTE_BLOB) throw SyncV3Error("client_state_limit")
            val decoded = staged.readText(Charsets.UTF_8)
            val parsed = parseArticleBlobPayload(decoded)
            onProgress(1f)
            return parsed
        } finally {
            staged.delete()
        }
    }

    private suspend fun downloadManifestBlobToFile(
        library: String,
        manifestCid: String,
        expectedKinds: Set<SyncV3BlobKind>,
        expectedPlainHash: String?,
        target: File,
        beforeChunk: suspend () -> Unit,
        onProgress: (Float) -> Unit
    ) {
        beforeChunk()
        val manifestWire = localBlob(manifestCid)?.readBytes()
            ?: cache.read(manifestCid)
            ?: http.readBlob(library, manifestCid).also { wire ->
                stage(manifestCid, wire)
                cache.retain(File(spool, manifestCid))
            }
        val manifest = reader.manifest(library, manifestCid)
        if (manifest.header.kind !in expectedKinds) throw SyncV3Error("client_chunk_corrupt")
        val segments = manifest.value.getJSONArray("segments").objects()
        val segmentCids = segments.map { it.getString("cid") }
        reader.prefetch(library, segmentCids)

        val totalChunks = manifest.count.coerceAtLeast(1)
        val expectedSha = manifest.value.getString("plainSha256")
        if (!expectedPlainHash.isNullOrBlank() && expectedSha != expectedPlainHash) {
            throw SyncV3Error("client_chunk_corrupt")
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var writtenChunks = 0
        target.outputStream().buffered().use { out ->
            for (segment in segments) {
                currentCoroutineContext().ensureActive()
                check()
                beforeChunk()
                val segCid = segment.getString("cid")
                val expectedWireBytes = segment.getInt("wireBytes")
                val segWire = localBlob(segCid)?.readBytes()?.takeIf { it.size == expectedWireBytes && v3Cid(it) == segCid }
                    ?: cache.read(segCid)?.takeIf { it.size == expectedWireBytes }
                    ?: http.readBlob(library, segCid).also { downloaded ->
                        if (downloaded.size != expectedWireBytes || v3Cid(downloaded) != segCid) {
                            http.reportCorruptBestEffort(library, segCid)
                            throw SyncV3Error("client_chunk_corrupt")
                        }
                        stage(segCid, downloaded)
                        cache.retain(File(spool, segCid))
                    }
                val startChunk = segment.getInt("chunkStart")
                val countInSeg = segment.getInt("chunkCount")
                val totalPlainBytes = manifest.value.getLong("plainTotalBytes")
                val compressed = manifest.value.getBoolean("compressed")
                for (offset in 0 until countInSeg) {
                    val chunkIndex = startChunk + offset
                    val range = SyncV3BlobPacker.range(manifest.value, chunkIndex)
                    if (range.cid != segCid || range.end >= segWire.size) {
                        throw SyncV3Error("client_chunk_corrupt")
                    }
                    val chunkWire = segWire.copyOfRange(range.start, range.end + 1)
                    val actual = SyncV3BlobCodec.parseHeader(chunkWire)
                    val expectedSize = minOf(V3_BLOCK.toLong(), totalPlainBytes - chunkIndex.toLong() * V3_BLOCK).toInt()
                    if (actual.index != chunkIndex.toLong() || actual.kind != manifest.header.kind ||
                        actual.version != manifest.header.version || !actual.id.contentEquals(manifest.header.id) ||
                        actual.total != totalPlainBytes || actual.plainLength != expectedSize ||
                        actual.gzip != compressed || actual.last != (chunkIndex == manifest.count - 1) ||
                        actual.encodedLength + V3_RECORD_OVERHEAD != chunkWire.size
                    ) {
                        throw SyncV3Error("client_chunk_corrupt")
                    }
                    val plain = blobs.open(chunkWire)
                    digest.update(plain)
                    out.write(plain)
                    writtenChunks++
                }
                onProgress((writtenChunks.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f))
            }
            out.flush()
        }
        // Keep manifestWire referenced so static checks don't warn on unused local
        if (manifestWire.isEmpty()) throw SyncV3Error("client_chunk_corrupt")
        if (SyncV2Codec.hex(digest.digest()) != expectedSha) {
            throw SyncV3Error("client_chunk_corrupt")
        }
    }

    private fun parseArticleBlobPayload(raw: String): DownloadedArticleBody {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull()
            if (json != null && (json.has("contentText") || json.has("contentHtml") || json.has("text") || json.has("html"))) {
                val html = json.stringOrNull("contentHtml") ?: json.stringOrNull("html")
                val text = (json.stringOrNull("contentText") ?: json.stringOrNull("text")).orEmpty().ifBlank {
                    html?.let { org.jsoup.Jsoup.parse(it).text().trim() }.orEmpty()
                }
                val excerpt = json.stringOrNull("excerpt")
                return DownloadedArticleBody(contentText = text, contentHtml = html, excerpt = excerpt)
            }
        }
        val looksLikeHtml = trimmed.startsWith("<") && trimmed.contains(">")
        return if (looksLikeHtml) {
            val plain = org.jsoup.Jsoup.parse(raw).text().trim().ifBlank { trimmed }
            DownloadedArticleBody(contentText = plain, contentHtml = raw)
        } else {
            DownloadedArticleBody(contentText = raw, contentHtml = null)
        }
    }

    data class BookRelay(val bookId: String, val cid: String)
    data class RelayPlan(val library: String, val books: List<BookRelay>)

    suspend fun relayBooks(): RelayPlan? {
        val library = store.cursor()?.library ?: return null
        val records = store.entities().filter { it.key.type == "book" && !it.deleted }
        val books = records.mapNotNull { book ->
            book.payload.stringOrNull("bodyManifestCid")?.let { BookRelay(book.key.id, it) }
        }
        if (books.isEmpty()) return null
        val status = http.status()
        if (syncV3Track(status) != SyncV3Track.V3 || status.stringOrNull("libraryId") != library) return null
        return RelayPlan(library, books)
    }

    suspend fun relayManifest(library: String, book: BookRelay): SyncV3BlobReader.Manifest =
        reader.manifest(library, book.cid).also {
            if (it.header.kind != SyncV3BlobKind.BOOK_BODY) throw SyncV3Error("client_chunk_corrupt")
        }

    suspend fun wireChunk(library: String, manifest: SyncV3BlobReader.Manifest, index: Int): ByteArray {
        check()
        return reader.wireChunk(library, manifest, index)
    }

    override fun close() {
        roots.values.forEach { it.fill(0) }
        try {
            spool.deleteRecursively()
        } finally {
            synchronized(activeSpools) { activeSpools.remove(spool.absolutePath) }
        }
    }

    companion object {
        private const val MAX_NOTE_BLOB = 16L * 1024 * 1024
        private val activeSpools = hashSetOf<String>()

        fun cleanOrphanedRounds(scratch: File): Int {
            if (!scratch.isDirectory) return 0
            val active = synchronized(activeSpools) { activeSpools.toSet() }
            var removed = 0
            scratch.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name.startsWith("round-") && child.absolutePath !in active) {
                    if (child.deleteRecursively()) removed++
                }
            }
            return removed
        }
    }
}
