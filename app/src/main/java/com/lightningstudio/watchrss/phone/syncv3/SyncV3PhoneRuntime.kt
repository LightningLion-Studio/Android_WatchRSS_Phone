package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.connection.bluetooth.NoteAssetSyncPayload
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyCodec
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
    appVersion: String = BuildConfig.VERSION_NAME
) : AutoCloseable {
    init { check(scratch.isDirectory || scratch.mkdirs() || scratch.isDirectory) }
    private val spool = java.nio.file.Files.createTempDirectory(scratch.toPath(), "round-").toFile()
    val keys = SyncV3Keys(accountId) { roots[it.toInt()] }
    private val blobs = SyncV3BlobCodec(keys)
    private val cache = SyncV3WireCache(File(scratch, "ciphertext/$scope"))
    private val reader = SyncV3BlobReader(http, blobs) { cid -> localBlob(cid)?.readBytes() ?: cache.read(cid) }
    private val store = SyncV3RoomStore(
        database, scope, keys, device, check,
        diagnostic = diagnostic, appVersion = appVersion
    ) { cid -> localBlob(cid)?.readBytes() ?: cache.read(cid) }
    private val codec = SyncV3OpCodec(keys)
    private val engine = SyncV3Engine(
        http = http,
        codec = codec,
        store = store,
        manifestReader = { parseCanonicalObject(blobs.open(it)) },
        prepareIncoming = ::prepareIncoming,
        prepareOutgoing = ::prepareOutgoing,
        hydrateNote = ::hydrateIncomingNote,
        diagnostic = diagnostic
    )

    private fun localBlob(cid: String): File? {
        SyncV2Codec.unhex(cid, 32)
        return File(spool, cid).takeIf(File::isFile)
    }

    private fun stage(cid: String, bytes: ByteArray) { File(spool, cid).writeBytes(bytes) }

    suspend fun round(status: JSONObject): Boolean = engine.round(status)

    fun hasRepack() = store.entities().any { it.key.type == "book" && !it.deleted &&
        it.payload.optJSONObject("legacyBody") != null && it.payload.isNull("bodyManifestCid") }

    suspend fun migration(
        status: JSONObject,
        admission: SyncV3Migration.Admission,
        follow: suspend (JSONObject) -> SyncV2PhoneProduct.V3FenceHead
    ): SyncV3Migration.Outcome {
        http.observeStatus(status)
        var library: String? = status.stringOrNull("libraryId")
        val version = status.getLong("activeKeyVersion")
        return SyncV3Migration(http, engine, codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) {
                check()
                // No bookshelf media uploads during the v2 control-plane cutover.
            }

            override suspend fun project(fence: JSONObject): List<SyncV3Intent> {
                val frozenLibrary = fence.getString("libraryId")
                if (library != null && library != frozenLibrary) throw SyncV3Error("library_changed")
                library = frozenLibrary
                val head = follow(fence)
                check()
                val skippedBooks = mutableSetOf<String>()
                var skippedProgress = 0
                val projected = buildList {
                    for (intent in store.migrationIntents(head).sortedBy { it.entity.key.order }) {
                        val entity = intent.entity
                        if (entity.key.type == "book_progress" && entity.key.id in skippedBooks) {
                            skippedProgress++
                            continue
                        }
                        val carrier = head.books[entity.key.id]
                        val prepared = if (entity.key.type == "book" && !entity.deleted) {
                            val sourceHash = entity.payload.stringOrNull("sourceHash")
                            if (carrier != null && (sourceHash == null || sourceHash == carrier.sha256)) {
                                bindLegacyCarrier(intent, carrier)
                            } else if (entity.payload.isNull("legacyBody") && entity.payload.isNull("bodyManifestCid") &&
                                books?.packageForSync(entity.key.id) == null
                            ) {
                                if (carrier != null) {
                                    bindLegacyCarrier(intent, carrier)
                                } else {
                                    skippedBooks.add(entity.key.id)
                                    continue
                                }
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
                if (skippedBooks.isNotEmpty()) {
                    diagnostic("sync_v3_migration_skipped_missing_book:books=${skippedBooks.size}:progress=$skippedProgress")
                }
                return projected
            }
        }, diagnostic = diagnostic, blob = { cid -> localBlob(cid)?.readBytes() ?: cache.read(cid) }).drive(admission, "head", version)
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
        fun missingBody(): Nothing {
            if (intent.rebasing) throw SyncV3MissingLocalBody()
            throw SyncV3Error("client_blob_unavailable")
        }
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
            val (file, localHash) = books?.packageForSync(id) ?: throw SyncV3MissingLocalBody()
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
            if (store.isNotePendingHydration(id)) {
                try {
                    hydrateNote(library, id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: SyncV3HttpError) {
                    if (error.code == "library_changed") throw error
                    diagnostic("sync_v3_prepare_hydrate_deferred:$id:${error.code}")
                } catch (_: IOException) {
                    diagnostic("sync_v3_prepare_hydrate_deferred:$id:io")
                } catch (_: SyncV3Error) {
                    diagnostic("sync_v3_prepare_hydrate_deferred:$id:error")
                }
            }
            val note = database.noteDao().note(id) ?: throw SyncV3Error("client_local_edit_changed")
            val stillPendingPlaceholder = store.isNotePendingHydration(id) && note.markdown.isEmpty()
            if (stillPendingPlaceholder) {
                // Never treat an unhydrated placeholder note as a user-edited empty body.
                // Preserve authenticated remote contentCid/bodyManifestCid, contentSha256, and attachments.
                if (!store.isCurrent(intent)) throw SyncV3Error("client_local_edit_changed")
            } else {
                val body = note.markdown.toByteArray(Charsets.UTF_8)
                val hash = v3Cid(body)
                store.rememberNote(hash, note.markdown)
                if (hash != payload.stringOrNull("contentSha256") || payload.isNull("contentCid")) {
                    payload.put("contentCid", pack(SyncV3BlobKind.NOTE_BODY, version, body, staged))
                }
                payload.put("contentSha256", hash).put("contentBytes", body.size)
                    .put("excerpt", note.plainText.take(120))
                val existing = payload.optJSONArray("attachments")?.objects().orEmpty().associateBy { it.optString("assetId") }
                var skippedAttachments = 0
                val attachments = NoteAssetSyncPayload.referencedStorageKeys(note.markdown).sorted().mapNotNull { key ->
                    existing[key]?.takeIf { !it.isNull("manifestCid") || !it.isNull("legacyCarrierId") } ?: run {
                        val file = NoteAssetFiles.readable(database.openHelper.readableDatabase, files, key)
                            ?.takeIf(File::isFile)
                        val metadata = database.openHelper.readableDatabase.v3Rows(
                            "SELECT mimeType,displayName FROM note_assets WHERE storageKey=? AND deleted=0 LIMIT 1", key
                        ).firstOrNull() ?: existing[key]
                        val attachment = JSONObject().put("assetId", key)
                            .put("mime", metadata?.stringOrNull("mimeType") ?: metadata?.stringOrNull("mime") ?: "application/octet-stream")
                            .put("originalFilename", metadata?.stringOrNull("displayName") ?: metadata?.stringOrNull("originalFilename") ?: key)
                        if (file == null) {
                            val carrier = assets[key]
                            if (carrier != null) {
                                attachment.put("bytes", carrier.bytes).put("manifestCid", JSONObject.NULL)
                                    .put("legacyCarrierId", carrier.id)
                            } else if (intent.rebasing) {
                                missingBody()
                            } else {
                                skippedAttachments++
                                null
                            }
                        } else {
                            if (file.length() !in 1..MAX_NOTE_BLOB) throw SyncV3Error("client_state_limit")
                            val raw = file.readBytes()
                            attachment.put("bytes", raw.size)
                                .put("manifestCid", pack(SyncV3BlobKind.ATTACHMENT, version, raw, staged))
                                .put("legacyCarrierId", JSONObject.NULL)
                        }
                    }
                }
                if (skippedAttachments > 0) {
                    diagnostic("sync_v3_missing_note_attachment_skipped:count=$skippedAttachments")
                }
                payload.put("attachments", JSONArray(attachments))
                if (!store.isCurrent(intent)) throw SyncV3Error("client_local_edit_changed")
            }
        }
        val references = (staged + engine.references(library, payload)).sorted()
        return intent.copy(entity = row.copy(payload = payload), references = references, legacyCarriers = engine.carriers(payload))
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
        return true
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
        }
        for (attachment in payload.optJSONArray("attachments")?.objects().orEmpty()) {
            val cid = attachment.stringOrNull("manifestCid") ?: continue
            if (store.hasAsset(cid)) continue
            val key = attachment.getString("assetId")
            require(NoteAssetFiles.isSafe(key))
            val raw = readBlob(library, cid, SyncV3BlobKind.ATTACHMENT, attachment.getLong("bytes"))
            val digest = v3Cid(raw)
            val revision = com.lightningstudio.watchrss.phone.data.book.BookPackageFiles.Revision(digest, raw.size.toLong())
            val original = NoteAssetFiles.candidate(files, digest)
            if (!original.isFile) {
                val directory = NoteAssetFiles.ensureCandidateDirectory(files)
                val temp = File.createTempFile("sync-v3-", ".part", directory)
                try {
                    java.io.FileOutputStream(temp).use { output -> output.write(raw); output.fd.sync() }
                    check()
                    com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile.linkIfAbsent(original, temp)
                    com.lightningstudio.watchrss.phone.data.local.syncDirectory(directory)
                } finally { temp.delete() }
            }
            store.rememberAsset(cid, SyncV3RoomModel.DownloadedAsset(revision))
        }
        return true
    }

    private suspend fun readBlob(library: String, cid: String, kind: SyncV3BlobKind, size: Long): ByteArray {
        val manifest = reader.manifest(library, cid)
        if (manifest.header.kind != kind || size !in 0L..MAX_NOTE_BLOB ||
            manifest.value.getLong("plainTotalBytes") != size
        )
            throw SyncV3Error("client_chunk_corrupt")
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
        val repacker = SyncV3Repack(http, blobs, spool, onUnmetered)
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

    private suspend fun downloadLegacy(book: SyncV3Entity, target: File, onUnmetered: () -> Boolean) {
        val carrier = book.payload.getJSONObject("legacyBody").getString("carrierId")
        val descriptor = http.legacy(carrier)
        if (descriptor.getString("carrierId") != carrier) throw SyncV3Error("client_chunk_corrupt")
        val root = roots[descriptor.getInt("keyVersion")] ?: throw SyncV3Error("client_key_unavailable")
        val objects = listOf(descriptor.getJSONObject("manifest")) + descriptor.getJSONArray("chunks").objects()
        for (entry in objects) {
            check()
            if (!onUnmetered()) throw SyncV3Error("client_network_metered")
            val sha = entry.getString("sha256")
            if (localBlob(sha) == null) stage(sha, http.legacyObject(carrier, sha, entry.getInt("sizeBytes")))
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
        spool.deleteRecursively()
    }

    companion object {
        private const val MAX_NOTE_BLOB = 16L * 1024 * 1024
    }
}
