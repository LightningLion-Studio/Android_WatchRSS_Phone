package com.lightningstudio.watchrss.phone.connection.watchs

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

class WatchSBookTest {
    private val workspace = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, ".codex-tmp/watchs-sync/contracts/BOOK-XFER-v1.md").isFile }

    @Test fun sharedVectors() {
        val fixture = JSONObject(File(workspace, ".codex-tmp/watchs-sync/contracts/book-xfer-v1-vectors/wire.json").readText())
        val offer = fixture.getJSONObject("offer")
        assertEquals(offer.getString("transferId"),
            WatchSBookWire.parse(fixture.getString("multilineOffer").toByteArray()).getString("transferId"))
        assertEquals("next", WatchSBookWire.parse(fixture.getString("multilineLegacy").toByteArray()).getString("op"))
        assertEquals("bookPoll", fixture.getJSONObject("bookPoll").getString("type"))
        assertEquals("bookIdle", fixture.getJSONObject("bookIdle").getString("type"))
        assertEquals("unsupported", fixture.getJSONObject("unsupported").getString("code"))
        val chunk = fixture.getJSONObject("chunk")
        val body = unhex(chunk.getString("bodyHex"))
        val id = offer.getString("transferId")
        assertEquals(body.size, offer.getInt("totalBytes"))
        assertEquals(offer.getString("version"), WatchSBookWire.sha(body))
        assertArrayEquals(unhex(chunk.getString("wireHex")), WatchSBookWire.chunk(id, 0, body))
        val toc = fixture.getJSONObject("tocChunk")
        val tocBytes = unhex(toc.getString("bodyHex"))
        assertEquals(tocBytes.size, offer.getInt("tocBytes"))
        assertEquals(WatchSBookWire.sha(tocBytes), offer.getString("tocSha256"))
        assertEquals("toc", fixture.getJSONObject("tocReq").getString("part"))
        assertEquals(tocBytes.size, fixture.getJSONObject("tocAck").getInt("next"))
        assertArrayEquals(unhex(toc.getString("wireHex")), WatchSBookWire.chunk(id, 0, tocBytes, "toc"))
        val header = fixture.getJSONArray("chunkHeaderBoundaries")
        repeat(header.length()) { index ->
            val vector = header.getJSONObject(index)
            val line = vector.getString("header")
            assertEquals(vector.getBoolean("valid"),
                line.toByteArray().size <= WatchSBookWire.MAX_CHUNK_HEADER_BYTES && line.none(Char::isWhitespace))
        }
        val lengths = fixture.getJSONArray("chunkLengthBoundaries")
        repeat(lengths.length()) { index ->
            val vector = lengths.getJSONObject(index)
            assertEquals(vector.getBoolean("valid"),
                WatchSBookWire.chunkLength(vector.getInt("total"), vector.getInt("offset")) == vector.getInt("bytes"))
        }
        val payload = byteArrayOf(120)
        val padding = WatchSBookWire.MAX_CHUNK_HEADER_BYTES - WatchSBookWire.chunk(id, 0, payload).indexOf(10)
        assertEquals(512, WatchSBookWire.chunk(id + "x".repeat(padding), 0, payload).indexOf(10))
        assertTrue(runCatching { WatchSBookWire.chunk(id + "x".repeat(padding + 1), 0, payload) }.isFailure)
        val ack = WatchSBookWire.parse(WatchSBookWire.json(fixture.getJSONObject("chunkAck")))
        assertEquals(id, ack.getString("transferId"))
        assertEquals(body.size, ack.getInt("next"))
        val commit = WatchSBookWire.parse(WatchSBookWire.json(fixture.getJSONObject("commit")))
        assertEquals(id, commit.getString("transferId"))
        assertEquals(offer.getString("version"), commit.getString("version"))
        assertEquals("ok", commit.getString("status"))
        val sha = fixture.getJSONObject("incrementalSha256")
        val prefix = ByteArrayOutputStream()
        val parts = sha.getJSONArray("partsHex")
        val digest = MessageDigest.getInstance("SHA-256")
        repeat(parts.length()) { index ->
            val bytes = unhex(parts.getString(index))
            prefix.write(bytes)
            digest.update(bytes)
            val state = sha.getJSONArray("states").getJSONObject(index)
            assertEquals(state.getInt("bytes"), prefix.size())
            val tail = state.getJSONArray("tail")
            assertArrayEquals(prefix.toByteArray().takeLast(prefix.size() % 64).toByteArray(),
                ByteArray(tail.length()) { tail.getInt(it).toByte() })
            assertEquals(sha.getJSONArray("prefixDigests").getString(index),
                WatchSBookWire.hex((digest.clone() as MessageDigest).digest()))
        }
    }

    @Test fun chapterSplittingPreservesParagraphsAndCodePoints() {
        val first = "书".repeat(9000) + "\n"
        val second = "😀".repeat(10000) + "\n"
        val bytes = ByteArrayOutputStream()
        val lengths = splitBookChapter(StringReader(first + second), bytes)
        assertEquals(first.toByteArray().size, lengths.first())
        assertTrue(lengths.all { it <= 32768 })
        assertArrayEquals((first + second).toByteArray(), bytes.toByteArray())
        var start = 0
        for (length in lengths) {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray(), start, length))
            start += length
        }
    }

    @Test fun disconnectedBeforeApprovalPermitsAnotherHelloInsideTheSameWindow() = runBlocking {
        var now = 0L
        val bindings = WatchSBleBindings({ now }, { JSONObject() }, {})
        val watchId = "a".repeat(32)
        fun endpoint() = WatchSBleEndpoint(bindings, { null }, { true }, "手机")
        val hello = JSONObject().put("op", "hello").put("version", 3)
            .put("watchId", watchId).put("watchName", "Watch S").put("mtu", 23)
            .put("features", JSONArray().put(WatchSBookWire.FEATURE))
        bindings.begin()
        val first = endpoint()
        val pending = checkNotNull(first.exchange(1, 23, WatchSBookWire.json(hello)).pending)
        now = 1_000
        first.close()
        assertEquals(false, pending.decision.await())
        assertTrue(bindings.ui.value.waiting)
        endpoint().use { retry ->
            val request = checkNotNull(retry.exchange(1, 23, WatchSBookWire.json(hello)).pending)
            bindings.decide(request, true)
            assertEquals(watchId, bindings.ui.value.watch?.id)
        }
    }

    @Test fun reconnectThresholdsAndBinding() {
        var now = 0L
        var disk = JSONObject()
        val bindings = WatchSBleBindings({ now }, { disk }, { disk = it })
        bindings.begin()
        val expired = checkNotNull(bindings.hello("watch", "手表"))
        now = 120_000
        bindings.decide(expired, true)
        assertEquals(null, bindings.ui.value.watch)
        bindings.begin()
        val candidate = checkNotNull(bindings.hello("watch", "手表"))
        bindings.decide(candidate, true)
        assertEquals("watch", WatchSBleBindings({ now }, { disk }, {}).ui.value.watch?.id)
        bindings.unbind()
        assertEquals(null, disk.optJSONObject("active"))

        val directory = java.nio.file.Files.createTempDirectory("watch-book-reconnect").toFile()
        try {
            val snapshot = sample(directory, "test", 1, "书")
            val transfer = WatchSBookTransfer(snapshot, { now })
            transfer.disconnected()
            repeat(2) { transfer.attemptFailed(); assertEquals(BookSendPhase.RECONNECTING, transfer.status.value.phase) }
            transfer.attemptFailed()
            assertEquals(BookSendPhase.FAILED, transfer.status.value.phase)
            val unstable = WatchSBookTransfer(snapshot, { now })
            repeat(2) { unstable.connected(); unstable.disconnected(); now += 1000 }
            assertEquals(BookSendPhase.RECONNECTING, unstable.status.value.phase)
            unstable.connected()
            unstable.disconnected()
            assertEquals(BookSendPhase.FAILED, unstable.status.value.phase)
        } finally { directory.deleteRecursively() }
    }

    @Test fun commitReplayCompletesBeforeAnyChunkAcknowledgmentAndRadioFailuresAreExplicit() = runBlocking {
        val directory = java.nio.file.Files.createTempDirectory("watch-book-commit").toFile()
        try {
            val snapshot = sample(directory, "test", 1, "书")
            val transfer = WatchSBookTransfer(snapshot) { 0L }
            val commit = JSONObject().put("type", "commit").put("transferId", snapshot.offer.getString("transferId"))
                .put("version", snapshot.offer.getString("version")).put("status", "ok")
            val accepted = checkNotNull(transfer.prepareTerminal(commit))
            assertEquals(BookSendPhase.WAITING, transfer.status.value.phase)
            accepted()
            transfer.exchange(commit)
            assertEquals(BookSendStatus(BookSendPhase.DONE, 100), transfer.status.value)
            val radio = WatchSBookTransfer(snapshot) { 0L }
            repeat(4) { radio.advertisingFailed() }
            radio.advertisingStarted()
            repeat(4) { radio.advertisingFailed() }
            assertEquals(BookSendPhase.WAITING, radio.status.value.phase)
            radio.advertisingFailed()
            assertEquals("无法开始蓝牙广播", radio.status.value.reason)
            val disabled = WatchSBookTransfer(snapshot) { 0L }
            disabled.bluetoothDisabled()
            assertEquals("手机蓝牙已关闭", disabled.status.value.reason)
        } finally { directory.deleteRecursively() }
    }

    @Test(timeout = 180_000)
    fun joint() {
        runBlocking {
            val path = File(workspace, "RTOS_WatchRSS.wt-bookxfer/tests/book-xfer/joint.ts")
            val directory = java.nio.file.Files.createTempDirectory("watch-book-joint").toFile()
            val child = ProcessBuilder("bun", path.absolutePath).redirectError(File(directory, "watch.log")).start()
            try {
                Bridge(child, directory).run()
                check(child.waitFor(10, TimeUnit.SECONDS) && child.exitValue() == 0)
            } finally {
                child.destroy()
                if (!child.waitFor(3, TimeUnit.SECONDS)) child.destroyForcibly()
                println(File(directory, "watch.log").readText())
                directory.deleteRecursively()
            }
        }
    }

    private class Cut : RuntimeException()

    private class Bridge(child: Process, private val directory: File) {
        private val input = child.inputStream.bufferedReader()
        private val output = child.outputStream.bufferedWriter()
        private var disk = JSONObject()
        private val binding = WatchSBleBindings({ 0L }, { disk }, { disk = it })
        private var endpoint: WatchSBleEndpoint? = null
        private var transfer: WatchSBookTransfer? = null
        private var receiver = WatchSBleFrames.Receiver()
        private var mtu = 23
        private var attMtu = 23
        private var responseId = 1L
        private var fault = ""
        private var faultUsed = false
        private var previous: ByteArray? = null
        private var previousPart = ""

        suspend fun run() {
            while (true) {
                val message = read()
                try {
                    when (message.getString("cmd")) {
                        "begin" -> { binding.begin(); tell("ok", true) }
                        "seed" -> {
                            transfer?.close()
                            transfer = WatchSBookTransfer(sample(directory, message.getString("id"),
                                message.getInt("chapters"), message.getString("token")), { 0L })
                            fault = message.optString("fault")
                            faultUsed = false
                            previous = null
                            tell("ok", true)
                        }
                        "faultUsed" -> tell("ok", faultUsed)
                        "phoneFailure" -> tell("ok", transfer?.status?.value?.reason.orEmpty())
                        "connect" -> {
                            check(endpoint == null)
                            mtu = 23
                            attMtu = message.getInt("mtu")
                            responseId = 1
                            receiver = WatchSBleFrames.Receiver()
                            endpoint = WatchSBleEndpoint(binding, { transfer }, { endpoint != null }, "测试手机")
                            tell("ok", true)
                        }
                        "close" -> { disconnect(); tell("ok", true) }
                        "frame" -> handleFrame(message)
                        "done" -> return
                        else -> error(message.toString())
                    }
                } catch (_: Cut) { disconnect() }
            }
        }

        private suspend fun handleFrame(command: JSONObject) {
            val frame = decode(command)
            val message = receiver.accept(frame) ?: return
            val bytes = message.message
            val request = bytes?.let(WatchSBookWire::parse)
            if (!faultUsed && request?.optString("type") == fault && fault in setOf("chunkAck", "commit") && request.optString("part") != "toc") cut()
            packet(WatchSBleFrames.encode(message.ack))
            if (request == null) return
            val type = request.optString("type")
            val offset = request.optInt("offset")
            val ep = checkNotNull(endpoint)
            val reply = ep.exchange(frame.id, attMtu, bytes)
            if (!faultUsed && type == fault && type == "chunkReq" && offset > 0) cut()
            val transmit = if (type == "chunkReq") {
                val part = request.optString("part", "body")
                val duplicate = previous.takeIf { previousPart == part }
                previous = checkNotNull(reply.bytes)
                previousPart = part
                if (!faultUsed && fault == "duplicate" && duplicate != null) {
                    faultUsed = true
                    reply.copy(bytes = duplicate)
                } else reply
            } else reply
            reply(frame.id, transmit)
            reply.nextMtu?.let { mtu = it }
            reply.pending?.let { requestBinding ->
                check(binding.ui.value.watch == null)
                binding.decide(requestBinding, true)
                reply(frame.id, ep.completePending(requestBinding, requestBinding.decision.await()))
            }
            if (reply.disconnect) disconnect()
        }

        private suspend fun reply(requestId: Long, reply: WatchSBleEndpoint.Reply) {
            val bytes = reply.bytes ?: return
            WatchSBleFrames.send(responseId++, bytes, mtu, ::packet) { id, offset, _ ->
                while (true) {
                    val frame = decode(read())
                    if (frame.type == WatchSBleFrames.ACK && frame.id == id && frame.offset == offset) break
                    check(frame.id == requestId)
                    val repeat = checkNotNull(receiver.accept(frame))
                    check(repeat.message == null)
                    packet(WatchSBleFrames.encode(repeat.ack))
                }
                true
            }
            endpoint?.delivered(reply)
        }

        private fun disconnect() { endpoint?.close(); endpoint = null }
        private fun cut(): Nothing { faultUsed = true; tell("cut", true); throw Cut() }
        private fun read() = JSONObject(checkNotNull(input.readLine()) { "watch bridge exited" })
        private fun decode(message: JSONObject): WatchSBleFrames.Frame {
            check(message.getString("cmd") == "frame")
            return WatchSBleFrames.decode(unhex(message.getString("hex")), mtu)
        }
        private fun packet(value: ByteArray) = tell("frame", WatchSBookWire.hex(value))
        private fun tell(kind: String, value: Any) {
            output.write(JSONObject().put("kind", kind).put("value", value).toString())
            output.newLine()
            output.flush()
        }
    }

    private companion object {
        fun unhex(value: String): ByteArray = ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

        fun sample(directory: File, id: String, count: Int, token: String): WatchSBookSnapshot {
            val body = File.createTempFile("body-", ".txt", directory)
            val chapters = JSONArray()
            body.outputStream().buffered().use { out ->
                repeat(count) { index ->
                    val text = if (count > 20) token else if (count == 1) token.repeat(99_000) + "\n" + token.repeat(1000)
                        else token.repeat(5000) + "\n"
                    val segments = splitBookChapter(StringReader(text), out)
                    chapters.put(JSONObject().put("index", index).put("title", "第 $index 章")
                        .put("bytes", segments.sum()).put("segments", JSONArray(segments)))
                }
            }
            val toc = File.createTempFile("toc-", ".json", directory).apply { writeText(chapters.toString()) }
            val offer = JSONObject().put("type", "offer").put("transferId", UUID.randomUUID().toString())
                .put("bookId", id).put("version", WatchSBookWire.sha(body.readBytes())).put("title", id)
                .put("chapterCount", count).put("tocBytes", toc.length()).put("tocSha256", WatchSBookWire.sha(toc.readBytes()))
                .put("totalBytes", body.length())
                .put("chunkBytes", WatchSBookWire.CHUNK_BYTES).put("phoneName", "测试手机")
            return WatchSBookSnapshot(id, offer, body, toc)
        }
    }
}
