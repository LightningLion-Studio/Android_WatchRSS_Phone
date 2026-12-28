package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.cloud.CloudKeyEnvelope
import com.lightningstudio.watchrss.phone.cloud.CloudKeyEnvelopeCodec
import com.lightningstudio.watchrss.phone.cloud.RecoveryWords
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.Base64

class SyncV3GoldenVectorsTest {
    @get:Rule val scratch = TemporaryFolder()
    private val vectors = JSONObject(requireNotNull(javaClass.getResourceAsStream("/syncv3/golden-vectors-v3.json"))
        .bufferedReader().use { it.readText() }).also { assertEquals(3, it.getInt("protocolVersion")) }
        .getJSONArray("vectors").objects().also { assertEquals(27, it.size) }

    private fun vector(id: Int): Pair<JSONObject, JSONObject> {
        val v = vectors.single { it.getString("id") == "TV-%02d".format(id) }
        return v.getJSONObject("input") to v.getJSONObject("expected")
    }

    private val seed get() = vector(1).first
    private val account get() = seed.getString("accountId")
    private val root get() = seed.hex("accountKeyHex")
    private fun keys(id: String = account) = SyncV3Keys(id) { if (it == 1L) root else null }
    private val codec get() = SyncV3BlobCodec(keys())
    private val ops get() = SyncV3OpCodec(keys())
    private fun JSONObject.hex(key: String) = getString(key).let { SyncV2Codec.unhex(it, it.length / 2) }
    private fun JSONObject.b64(key: String) = SyncV2Codec.decode64(getString(key))
    private fun same(expected: Any?, actual: Any?) =
        assertEquals(SyncV2Codec.canonical(expected), SyncV2Codec.canonical(actual))

    @Test fun TV01() {
        val (input, expected) = vector(1)
        val entropy = input.hex("recoveryEntropyHex")
        val words = RecoveryWords.encode(entropy)
        assertEquals(expected.getString("mnemonic24"), words.joinToString(" "))
        assertArrayEquals(entropy, RecoveryWords.decode(words))
        val wrap = SyncV2Codec.hkdf(entropy, SyncV2Codec.sha(SyncV2Codec.utf8(account)),
            SyncV2Codec.utf8("watchrss/recovery-envelope/v1"))
        assertArrayEquals(expected.hex("recoveryWrapKeyHex"), wrap)
        val wire = expected.getString("wrappedAccountKeyBase64")
        val nonce = input.hex("recoveryWrapNonceHex")
        assertArrayEquals(Base64.getDecoder().decode(wire), SyncV2Codec.encrypt(wrap, nonce,
            SyncV2Codec.utf8("watchrss-account-key:$account:1:recovery"), root))
        val envelope = CloudKeyEnvelope(CloudKeyEnvelopeCodec.RECOVERY_ALGORITHM, 1, wire,
            Base64.getEncoder().encodeToString(nonce))
        assertArrayEquals(root, CloudKeyEnvelopeCodec.unwrapRecoveryEnvelope(envelope, account, entropy))
        assertArrayEquals(expected.hex("domainSaltHex"), keys().domainSalt(1))
        val domains = expected.getJSONObject("domainKeysHex")
        for (name in domains.keys()) assertArrayEquals(domains.hex(name), keys().domain(1, name))
    }

    private fun opVector(id: Int) {
        val (input, expected) = vector(id)
        val envelope = input.copyJson().put("salt", input.getString("saltB64u")).put("nonce", input.getString("nonceB64u"))
        val (key, aad, nonce) = ops.secrets(envelope)
        val payload = input.getJSONObject("payload")
        val plain = jsonBytes(payload)
        assertEquals(expected.getString("canonicalPlainUtf8"), String(plain, Charsets.UTF_8))
        assertArrayEquals(expected.hex("opKeyHex"), key)
        assertEquals(expected.getString("aadSha256Hex"), v3Cid(aad))
        val ciphertext = SyncV2Codec.b64(SyncV2Codec.encrypt(key, nonce, aad, plain))
        assertEquals(expected.getString("ciphertextB64u"), ciphertext)
        same(payload, ops.open(envelope.put("ciphertext", ciphertext)))
    }

    @Test fun TV02() = opVector(2)
    @Test fun TV09() = opVector(9)

    @Test fun TV21_unknownValuesSurviveFixedEnvelopeRoundTrip() {
        opVector(21)
        val (input, expected) = vector(21)
        val envelope = input.copyJson().put("salt", input.getString("saltB64u")).put("nonce", input.getString("nonceB64u"))
            .put("ciphertext", expected.getString("ciphertextB64u"))
        val (key, aad, nonce) = ops.secrets(envelope)
        val remote = ops.open(envelope)
        val rebuilt = SyncV3Payload.overlay("folder", remote, remote, null, input.getString("hlc"))
        assertArrayEquals(expected.b64("ciphertextB64u"), SyncV2Codec.encrypt(key, nonce, aad, jsonBytes(rebuilt)))
    }

    @Test fun TV22_sevenEditOverlays() {
        val (input, expected) = vector(22)
        for ((index, case) in input.getJSONArray("cases").objects().withIndex()) {
            val rebuilt = SyncV3Payload.overlay(case.getString("entityType"), case.getJSONObject("next"),
                case.getJSONObject("remote"), null, "1735689600000-0000-phone")
            assertEquals(expected.getJSONArray("canonical").getString(index), SyncV2Codec.canonical(rebuilt))
        }
    }

    @Test fun TV23_unknownValuesMergeIndependentlyOfKnownFieldWinner() {
        val (input, expected) = vector(23)
        for ((index, case) in input.getJSONArray("cases").objects().withIndex()) {
            val type = case.getString("entityType")
            val resolved = SyncV3Merge.resolve(type, case.getJSONObject("local"), case.getJSONObject("remote"),
                case.getString("localHlc"), case.getString("remoteHlc"), input.getString("copyId"))
            val wanted = expected.getJSONArray("payloads").getJSONObject(index)
            val actual = resolved.copy ?: resolved.original
            // The phone spells the default deletion flag explicitly for metadata.
            if (!wanted.has("deleted") && actual.has("deleted")) assertEquals(false, actual.remove("deleted"))
            same(wanted, actual)
            if (resolved.copy != null) {
                assertTrue(resolved.original.getBoolean("deleted"))
                assertFalse(resolved.original.has("x"))
            }
        }
    }

    @Test fun TV24_tombstonesKeepOnlyIdentityAndDeletionMetadata() {
        val (input, expected) = vector(24)
        val base = input.getJSONObject("payload")
        val actual = SyncV3Payload.overlay(input.getString("entityType"), base, base, base, input.getString("hlc"))
        assertEquals(expected.getString("canonical"), SyncV2Codec.canonical(actual))
        assertTrue(jsonBytes(actual).size <= 496)
    }

    @Test fun TV28_oversizeOverlayFailsWithoutTruncation() {
        val (input, expected) = vector(28)
        val hlc = "1735689600000-0000-phone"
        val type = input.getString("entityType")
        val merged = SyncV3Payload.overlay(type, input.getJSONObject("next"), input.getJSONObject("remote"), null, hlc)
        assertEquals(expected.getInt("plainBytes"), jsonBytes(merged).size)
        assertEquals(expected.getString("sha256"), v3Cid(jsonBytes(merged)))
        assertEquals("client_state_limit", assertThrows(SyncV3Error::class.java) {
            ops.seal(type, "fd", 1, hlc, merged)
        }.code)
    }

    private data class Pack(val data: SyncV3BlobPacker.Packed, val objects: Map<String, ByteArray>) {
        fun chunk(index: Int): ByteArray {
            val range = SyncV3BlobPacker.range(data.manifest, index)
            return objects.getValue(range.cid).copyOfRange(range.start, range.end + 1)
        }
    }

    private fun pack(kind: SyncV3BlobKind, chunks: List<ByteArray>, group: Int = 8): Pack {
        val plain = chunks.fold(ByteArray(0), ByteArray::plus)
        val objects = linkedMapOf<String, ByteArray>()
        val result = SyncV3BlobPacker.pack(codec, kind, 1, SyncV2Codec.sha(plain), plain.size.toLong(), group,
            { index, _ -> chunks[index] }, objects::put)
        return Pack(result, objects)
    }

    private fun verifyRecord(record: ByteArray, expected: JSONObject, plain: ByteArray) {
        val header = record.copyOfRange(0, 64)
        val (key, nonce) = codec.secrets(header)
        assertEquals(expected.getInt("recordLen"), record.size)
        assertEquals(expected.getString("cid"), v3Cid(record))
        assertArrayEquals(expected.hex("nonceHex"), nonce)
        if (expected.has("headerHex")) assertArrayEquals(expected.hex("headerHex"), header)
        if (expected.has("keyHex")) assertArrayEquals(expected.hex("keyHex"), key)
        if (expected.has("recordHex")) assertArrayEquals(expected.hex("recordHex"), record)
        if (expected.has("recordB64u")) assertArrayEquals(expected.b64("recordB64u"), record)
        assertArrayEquals(plain, codec.open(record))
    }

    @Test fun TV03() {
        val (input, e) = vector(3)
        val plain = input.hex("plainHex")
        val identity = codec.identity(SyncV3BlobKind.NOTE_BODY, 1, SyncV2Codec.sha(plain))
        assertArrayEquals(e.hex("blobIdHex"), identity.id)
        assertArrayEquals(e.hex("blobSaltHex"), identity.salt)
        val record = codec.seal(identity, 0, 0, 0, 1, plain)
        verifyRecord(record, e, plain)
        assertArrayEquals(e.hex("kBlobHex"), codec.secrets(record.copyOfRange(0, 64)).first)
    }

    private fun bookChunks(): List<ByteArray> {
        assertEquals("65536 bytes of 0x41 followed by UTF-8 'hello' (total 65541 bytes)", vector(4).first.getString("plainPattern"))
        return listOf(ByteArray(V3_BLOCK) { 0x41 }, SyncV2Codec.utf8("hello"))
    }

    @Test fun TV04() {
        val (_, e) = vector(4)
        val chunks = bookChunks()
        val packed = pack(SyncV3BlobKind.BOOK_BODY, chunks)
        val manifest = packed.data.manifest
        assertEquals(e.getString("blobIdHex"), manifest.getString("blobId"))
        assertEquals(e.getString("plainSha256"), manifest.getString("plainSha256"))
        assertEquals(e.getLong("plainTotalBytes"), manifest.getLong("plainTotalBytes"))
        for (index in chunks.indices) {
            val spec = e.getJSONObject("chunk$index")
            verifyRecord(packed.chunk(index), spec, chunks[index])
            assertEquals(spec.getString("httpRangeInSegment0"), SyncV3BlobPacker.range(manifest, index).toString())
        }
        val first = packed.chunk(0)
        assertArrayEquals(e.hex("blobSaltHex"), first.copyOfRange(40, 56))
        assertArrayEquals(e.getJSONObject("chunk0").hex("gcmTagHex"), first.takeLast(16).toByteArray())
        val (key, nonce) = codec.secrets(first.copyOfRange(0, 64))
        assertArrayEquals(e.hex("kBlobHex"), key)
        assertArrayEquals(e.hex("noncePrefixHex"), nonce.copyOf(8))
        val segment = e.getJSONObject("segment0")
        assertEquals(segment.getInt("wireBytes"), packed.objects.getValue(segment.getString("cid")).size)
        val expected = e.getJSONObject("manifest")
        assertEquals(expected.getString("canonicalPlainUtf8"), SyncV2Codec.canonical(manifest))
        verifyRecord(packed.data.record, expected, jsonBytes(manifest))
    }

    @Test fun TV05() {
        val (i, e) = vector(5)
        val tail = vector(4).second.getJSONObject("chunk1").hex("recordHex")
        for ((case, code) in i.getJSONArray("cases").objects().zip(e.getJSONArray("codes").strings())) {
            val wire = tail.copyOf()
            if (case.has("offset")) {
                val at = case.getInt("offset")
                wire[at] = (wire[at].toInt() xor case.getInt("xor")).toByte()
            }
            val blob = SyncV3BlobCodec(keys(case.optString("accountId", account)))
            assertEquals(case.getString("name"), code, assertThrows(SyncV3Error::class.java) { blob.open(wire) }.code)
        }
        for (invalid in listOf("{\"n\":-0}", "{\"n\":1.0}", "{\"n\":9007199254740992}", "{\"n\":1,\"n\":1}")) {
            assertEquals("client_canonical_invalid", assertThrows(SyncV3Error::class.java) {
                parseCanonicalObject(invalid.toByteArray())
            }.code)
        }
    }

    @Test fun TV06() {
        val (i, e) = vector(6)
        val a = i.getJSONObject("local")
        val b = i.getJSONObject("remote")
        val merged = SyncV3Merge.bookProgress(a, b)
        same(e.getJSONObject("merged"), merged)
        same(merged, SyncV3Merge.bookProgress(b, a))
        same(merged, SyncV3Merge.bookProgress(merged, merged))
    }

    @Test fun TV07() {
        val (i, e) = vector(7)
        val latest = i.getJSONObject("latestEntity")
        val resolved = SyncV3Merge.resolve("note", i.getJSONObject("local"), ops.open(latest), "",
            latest.getString("hlc"), i.getString("copyId"))
        same(e.getJSONObject("original"), resolved.original)
        same(e.getJSONObject("copy"), resolved.copy)
        assertEquals("0", e.getString("copyExpectedVersion"))
    }

    @Test fun TV08() {
        val (i, e) = vector(8)
        for ((src, dst) in listOf("phone" to "watch", "watch" to "phone")) {
            val proof = SyncV3Bluetooth.proof(keys(), i.getLong("keyVersion"), i.getString("sessionId"),
                i.getString("${src}DeviceId"), i.getString("${dst}DeviceId"),
                i.getString("${src}Nonce"), i.getString("${dst}Nonce"))
            assertEquals(e.getString("${src}ProofB64u"), SyncV2Codec.b64(proof))
        }
        val record = vector(4).second.getJSONObject("chunk1").hex("recordHex")
        val frame = SyncV3Bluetooth.chunk(i.getInt("streamId"), i.getLong("transferId"), i.getInt("flags") == 1, record)
        val output = ByteArrayOutputStream()
        SyncV3Bluetooth.write(output, frame)
        val wire = output.toByteArray()
        assertArrayEquals(e.hex("wrb3HeaderHex"), wire.copyOf(16))
        assertArrayEquals(e.hex("wrb3PayloadCrc32Hex"), wire.copyOfRange(12, 16))
        val decoded = SyncV3Bluetooth.read(wire.inputStream())
        assertEquals(e.getInt("wrb3PayloadLen"), decoded.payload.size)
        val transferred = decoded.payload.copyOfRange(36, decoded.payload.size)
        assertArrayEquals(record, transferred)
        assertEquals(e.getString("wrb3ChunkCid"), v3Cid(transferred))
        assertEquals(e.getString("decryptedPlainUtf8"), String(codec.open(transferred), Charsets.UTF_8))
    }

    @Test fun TV10() {
        val (i, e) = vector(10)
        val rows = i.getJSONArray("entries").objects()
        val groups = rows.chunked(100)
        val pages = groups.mapIndexed { index, group -> SyncV3Catalog.page(group, index == groups.lastIndex) }
        assertEquals(e.getString("truncatedTitle"), SyncV3Catalog.truncateTitle(rows.first().getString("title")))
        assertEquals(e.getInt("spaces"), pages.first().reversed().takeWhile { it == 0x20.toByte() }.size)
        val packed = pack(SyncV3BlobKind.CATALOG, pages)
        same(e.getJSONArray("segments"), packed.data.manifest.getJSONArray("segments"))
        for (index in pages.indices) {
            val plain = pages[index]
            assertEquals(e.getJSONArray("plainPageBytes").getInt(index), plain.size)
            assertEquals(e.getJSONArray("gzipHex").getString(index), SyncV2Codec.hex(SyncV3Gzip.encode(plain)))
            assertEquals(e.getJSONArray("ranges").getString(index), SyncV3BlobPacker.range(packed.data.manifest, index).toString())
            verifyRecord(packed.chunk(index), e.getJSONArray("records").getJSONObject(index), plain)
        }
        verifyRecord(packed.data.record, e.getJSONObject("manifest"), jsonBytes(packed.data.manifest))
    }

    @Test fun TV11() {
        val (i, e) = vector(11)
        val rows = i.getJSONObject("items")
        val times = rows.keys().asSequence().associateWith(rows::getLong)
        val a = i.getJSONObject("local")
        val b = i.getJSONObject("remote")
        val c = i.getJSONObject("third")
        fun merge(x: JSONObject, y: JSONObject) = SyncV3Merge.channelCursor(x, y, times)
        val merged = merge(merge(a,b),c)
        same(e.getJSONObject("merged"), merged)
        same(merged, merge(a, merge(b,c)))
        same(merge(b,c), merge(c,b))
        same(c, merge(c,c))
        val overflow = i.getJSONObject("overflow")
        val before = overflow.getInt("numberedBefore")
        val after = overflow.getInt("numberedAfter")
        val step = overflow.getLong("stepMillis")
        val itemTimes = (1..before + after).associate { "item-%04d".format(it) to it * step }
        val ids = itemTimes.filterValues { it > before * step }.keys
        val stamps = JSONObject()
        for (id in ids) stamps.put(id, JSONObject().put("read", JSONObject().put("v", 1)
            .put("hlc", "1735689603000-0000-phone")))
        val many = b.copyJson().put("readCursorTimeMs", before * step).put("itemStamps", stamps)
            .put("extraReadItemIds", JSONArray(ids)).put("unreadExceptionItemIds", JSONArray())
        val result = SyncV3Merge.channelCursor(many, many, itemTimes)
        assertEquals(e.getLong("overflowReadCursorTimeMs"), result.getLong("readCursorTimeMs"))
        assertEquals(e.getInt("overflowExtraCount"), result.getJSONArray("extraReadItemIds").length())
    }

    @Test fun TV12() {
        val (i, e) = vector(12)
        val derived = i.getJSONArray("entities").objects().map { keys().entityId(1, it.getString("entityType"), it.getString("key")) }
        assertEquals(e.getJSONArray("entityIds").strings(), derived)
    }

    @Test fun TV13() {
        val (i, e) = vector(13)
        val body = SyncV3BlobPacker.Packed(i.getJSONObject("body"), i.getString("bodyManifestCid"), ByteArray(0))
        val catalog = SyncV3BlobPacker.Packed(i.getJSONObject("catalog"), i.getString("catalogManifestCid"), ByteArray(0))
        assertEquals(e.getJSONArray("referencedCids").strings(),
            SyncV3BlobPacker.references(body, catalog, cover = i.getString("coverCid")))
    }

    @Test fun TV14() {
        val (i, e) = vector(14)
        val conflict = i.getJSONObject("conflict")
        val latest = conflict.getJSONObject("latestEntity")
        assertNotEquals(i.getString("expectedVersion"), conflict.getString("currentVersion"))
        assertEquals(latest.getString("revision"), conflict.getString("currentVersion"))
        assertEquals(latest.getString("lastSeq"), conflict.getString("currentSeq"))
        val resolved = SyncV3Merge.bookProgress(i.getJSONObject("local"), ops.open(latest))
        same(e, JSONObject().put("expectedVersion", latest.getString("revision")).put("payload", resolved))
    }

    @Test fun TV15() {
        val (i, e) = vector(15)
        val wire = i.b64("manifestB64u")
        assertEquals(i.getString("manifestSha256"), v3Cid(wire))
        val chunks = i.getJSONArray("chunksB64u").strings().map { SyncV2Codec.decode64(it) }
        val manifest = JSONObject().put("sha256", v3Cid(wire)).put("sizeBytes", wire.size)
        val descriptor = JSONObject().put("carrierId", i.getString("carrierId")).put("manifest", manifest)
            .put("keyVersion", 1).put("chunks", JSONArray(chunks.map {
                JSONObject().put("sha256", v3Cid(it)).put("sizeBytes", it.size)
            }))
        val objects = (chunks + listOf(wire)).associateBy(::v3Cid)
        val source = scratch.newFile()
        val hash = e.getString("sourceHash")
        source.outputStream().use { out ->
            SyncV3LegacyBook.copy(descriptor, root, hash, "", out) { cid, _ -> objects.getValue(cid) }
        }
        val expectedEntries = e.getJSONArray("catalogEntries")
        val actualEntries = JSONArray()
        SyncV3Books.scan(source, expectedEntries.length()) { entry, _ -> actualEntries.put(entry) }
        same(expectedEntries, actualEntries)
        val packed = SyncV3Books.repack(source, scratch.root, hash, expectedEntries.length(), codec, 1) { _, _ -> }
        assertEquals(hash, packed.body.manifest.getString("plainSha256"))
        assertEquals(e.getString("blobId"), packed.body.manifest.getString("blobId"))
        assertEquals(e.getString("bodyManifestCid"), packed.body.cid)
        assertEquals(e.getString("catalogCid"), packed.catalog.cid)
        for ((data, spec) in listOf(packed.body to "segmentCids", packed.catalog to "catalogSegmentCids")) {
            assertEquals(e.getJSONArray(spec).strings(), data.manifest.getJSONArray("segments").objects().map { it.getString("cid") })
        }
    }

    private fun expand(obj: JSONObject) = (obj.getInt("first")..obj.getInt("last") step obj.getInt("step")).toList()

    @Test fun TV16() {
        val (i, e) = vector(16)
        val count = i.getInt("chapterCount")
        val read = expand(i.getJSONObject("read")).toSet()
        val result = SyncV3Merge.compressRead(count, read, i.getJSONArray("starredOrdinals").ints())
        assertEquals(e.getInt("readMaxOrdinal"), result.floor)
        assertEquals(expand(e.getJSONObject("extraRead")), result.extra)
        assertEquals(e.getJSONArray("unreadExceptions").ints(), result.unread)
        assertEquals(e.getJSONArray("starredOrdinals").ints(), result.starred)
        for (ordinal in 1..count) assertEquals(ordinal in read,
            if (ordinal <= result.floor) ordinal !in result.unread else ordinal in result.extra)
    }

    @Test fun migratedTV16FitsRaisedCiphertextAndBatchLimits() {
        val (i, _) = vector(16)
        val sparse = SyncV3Merge.compressRead(i.getInt("chapterCount"),
            expand(i.getJSONObject("read")), i.getJSONArray("starredOrdinals").ints())
        val hlc = "1735689600000-0000-" + "a1".repeat(16)
        val marks = JSONObject()
        fun mark(index: Int, field: String, value: Int) {
            val key = index.toString()
            val chapter = marks.optJSONObject(key) ?: JSONObject().also { marks.put(key, it) }
            chapter.put(field, JSONObject().put("hlc", hlc).put("v", value))
        }
        for (index in sparse.extra) mark(index, "read", 1)
        for (index in sparse.unread) mark(index, "read", 0)
        for (index in sparse.starred) mark(index, "starred", 1)
        val payload = JSONObject().put("bookId", "book-1").put("readMaxOrdinal", sparse.floor)
            .put("readMaxHlc", hlc).put("cursorHlc", hlc).put("currentOrdinal", 1)
            .put("currentProgressMicros", 0).put("currentOffsetBytes", 0)
            .put("extraRead", JSONArray(sparse.extra)).put("unreadExceptions", JSONArray(sparse.unread))
            .put("starredOrdinals", JSONArray(sparse.starred)).put("deletedOrdinals", JSONArray())
            .put("ordinalStamps", marks)
        val entity = SyncV3Entity(SyncV3EntityKey("book_progress", "book-1"), "0", hlc, payload)
        val wire = SyncV3Intent(entity, "0").write(ops, 1)
        val ciphertext = wire.b64("ciphertext")
        assertTrue(ciphertext.size in 65_537..V3_BOOK_PROGRESS_CIPHERTEXT_LIMIT)
        assertTrue(jsonBytes(JSONObject().put("ops", JSONArray(listOf(wire)))).size <= V3_OP_BATCH_BYTES)
        same(payload, ops.open(wire))
        same(payload, SyncV3Merge.bookProgress(payload, payload))
    }

    @Test fun TV17() {
        val (i, e) = vector(17)
        val merged = SyncV3Merge.resolve("note", i.getJSONObject("local"), i.getJSONObject("remote"),
            i.getString("localHlc"), i.getString("remoteHlc"), "unused")
        same(e.getJSONObject("original"), merged.original)
        assertNull(merged.copy)
    }

    @Test fun TV18() {
        val (i, e) = vector(18)
        val merged = SyncV3Merge.resolve("book", i.getJSONObject("local"), i.getJSONObject("remote"),
            i.getString("localHlc"), i.getString("remoteHlc"), "unused")
        same(e.getJSONObject("merged"), merged.original)
    }

    @Test fun TV19() {
        val (i, e) = vector(19)
        val packed = i.getJSONArray("segmentSizes").ints().map { pack(SyncV3BlobKind.BOOK_BODY, bookChunks(), it) }
        for ((value, expected) in packed.zip(e.getJSONArray("manifests").objects())) {
            assertEquals(e.getJSONArray("chunkCids").strings(), bookChunks().indices.map { v3Cid(value.chunk(it)) })
            verifyRecord(value.data.record, expected, jsonBytes(value.data.manifest))
        }
        val (a, b) = packed.map { codec.secrets(it.data.record.copyOfRange(0, 64)) }
        assertFalse(a.first.contentEquals(b.first))
        assertFalse(a.second.contentEquals(b.second))
    }

    @Test fun TV20() {
        val (i, e) = vector(20)
        val plain = SyncV2Codec.utf8(i.getString("plainUtf8"))
        val identity = codec.identity(SyncV3BlobKind.CATALOG, 1, SyncV2Codec.sha(plain))
        val gz = SyncV3Gzip.encode(plain)
        assertArrayEquals(e.hex("canonicalGzipHex"), gz)
        val canonical = codec.seal(identity, 0, plain.size.toLong(), plain.size, 3, gz)
        val alternate = codec.seal(identity, 0, plain.size.toLong(), plain.size, 3, i.hex("nonCanonicalGzipHex"))
        verifyRecord(canonical, e.getJSONObject("canonical"), plain)
        verifyRecord(alternate, e.getJSONObject("alternate"), plain)
        val a = codec.secrets(canonical.copyOfRange(0, 64))
        val b = codec.secrets(alternate.copyOfRange(0, 64))
        assertFalse(a.first.contentEquals(b.first))
        assertFalse(a.second.contentEquals(b.second))
    }

    @Test fun rejectsOversizedWrb3ControlBeforeReadingBody() {
        val header = java.nio.ByteBuffer.allocate(16).putInt(0x57524233)
            .put(1).put(0).putShort(0).putInt(4097).putInt(0).array()
        val data = header.inputStream()
        val result = runCatching { SyncV3Bluetooth.read(data, strictControl = true) }.exceptionOrNull()
        assertTrue(result is SyncV3Error)
        assertEquals(0, data.available())
        val legacyPayload = ByteArray(4097)
        val legacy = java.io.ByteArrayOutputStream()
        SyncV3Bluetooth.write(legacy, SyncV3Bluetooth.Frame(SyncV3Bluetooth.CONTROL, 0, 0, legacyPayload))
        assertArrayEquals(legacyPayload, SyncV3Bluetooth.read(legacy.toByteArray().inputStream()).payload)
    }
    @Test fun negotiatedWrb3PreservesTimeoutAndOnlyTagsSocketTermination() {
        val errors = listOf(java.net.SocketTimeoutException("deadline"), java.io.IOException("local IO"),
            java.io.EOFException("socket closed"))
        for (error in errors) {
            val input = object : java.io.InputStream() {
                override fun read(): Int = throw error
            }
            val sender = SyncV3Bluetooth.Sender(input, ByteArrayOutputStream(), tagTransport = true)
            val actual = runCatching { sender.authenticate(keys(), 1L, "phone", "watch") }.exceptionOrNull()
            if (error is java.io.EOFException) assertTrue(actual is Wrb3TransportFailure)
            else assertSame(error, actual)
        }
    }

}
