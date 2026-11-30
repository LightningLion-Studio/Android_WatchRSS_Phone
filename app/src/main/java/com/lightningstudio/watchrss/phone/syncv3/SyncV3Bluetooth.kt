package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.CRC32

internal object SyncV3Bluetooth {
    private val magic = byteArrayOf(87, 82, 66, 51)
    const val CONTROL = 1
    const val CHUNK = 2
    const val ACK = 3
    private const val MAX_PAYLOAD = 262144
    private val hexNonce = Regex("[a-f0-9]{32}")

    data class Frame(val type: Int, val flags: Int, val stream: Int, val payload: ByteArray)

    fun capability() = JSONObject().put("version", 3).put("framing", "WRB3").put("maxChunkWireBytes", 65616)

    fun supported(peer: JSONObject): Boolean = peer.optJSONObject("syncV3")?.let {
        it.optInt("version") == 3 && it.optString("framing") == "WRB3" && it.optInt("maxChunkWireBytes") >= 65616
    } == true

    fun proof(keys: SyncV3Keys, version: Long, session: String, self: String, peer: String,
              selfNonce: String, peerNonce: String): ByteArray = with(SyncV2Codec) {
        require(hexNonce.matches(session) && hexNonce.matches(selfNonce) && hexNonce.matches(peerNonce))
        hmac(keys.domain(version, "bluetooth"), lp(utf8("$V3_CONTEXT/bt-auth"), utf8(keys.accountId),
            u32(version), utf8(session), utf8(self), utf8(peer), utf8(selfNonce), utf8(peerNonce)))
    }

    fun chunk(stream: Int, transfer: Long, final: Boolean, record: ByteArray): Frame {
        val header = SyncV3BlobCodec.parseHeader(record)
        require(!header.manifest && record.size == header.encodedLength + V3_RECORD_OVERHEAD)
        return Frame(CHUNK, if (final) 1 else 0, stream, u32(transfer) + SyncV2Codec.sha(record) + record)
    }

    fun write(output: OutputStream, frame: Frame) {
        val (type, flags, stream, payload) = frame
        validate(type, flags, payload.size)
        require(stream in 0..65535)
        val header = ByteBuffer.allocate(16).put(magic).put(type.toByte()).put(flags.toByte())
            .putShort(stream.toShort()).putInt(payload.size).putInt(crc(payload)).array()
        output.write(header)
        output.write(payload)
        output.flush()
    }

    fun read(input: InputStream): Frame {
        val data = DataInputStream(input)
        val head = ByteBuffer.wrap(ByteArray(16).also(data::readFully))
        if (!ByteArray(4).also(head::get).contentEquals(magic)) throw SyncV3Error("client_bt_frame_invalid")
        val type = head.get().toInt()
        val flags = head.get().toInt()
        val stream = head.short.toInt() and 65535
        val size = head.int
        val expectedCrc = head.int
        validate(type, flags, size)
        val payload = ByteArray(size).also(data::readFully)
        if (crc(payload) != expectedCrc) throw SyncV3Error("client_bt_frame_invalid")
        return Frame(type, flags, stream, payload)
    }

    private fun crc(payload: ByteArray) = CRC32().apply { update(payload) }.value.toInt()

    private fun validate(type: Int, flags: Int, size: Int) {
        val valid = when (type) {
            CONTROL -> size in 0..MAX_PAYLOAD
            CHUNK -> size in 116..65652
            ACK -> size == 16
            else -> false
        }
        if (flags !in 0..1 || !valid) throw SyncV3Error("client_bt_frame_invalid")
    }

    class Sender(private val input: InputStream, private val output: OutputStream) {
        private var authenticated = false

        private fun sendControl(value: JSONObject, stream: Int = 0) =
            write(output, Frame(CONTROL, 0, stream, jsonBytes(value)))

        private fun receiveControl(stream: Int = 0): JSONObject {
            val frame = read(input)
            if (frame.type != CONTROL || frame.stream != stream) throw SyncV3Error("client_bt_frame_invalid")
            // CONTROL JSON is not a cryptographic input. Existing peers may emit noncanonical JSON.
            return JSONObject(String(frame.payload, Charsets.UTF_8))
        }

        /** Invoke only after the existing RFCOMM probe negotiated WRB3. */
        fun authenticate(keys: SyncV3Keys, version: Long, phone: String, watch: String) {
            authenticated = false
            require(phone != watch)
            try {
                val session = SyncV2Codec.hex(SyncV2Codec.random(16))
                val nonce = SyncV2Codec.hex(SyncV2Codec.random(16))
                sendControl(JSONObject().put("action", "AUTH_HELLO").put("sessionId", session)
                    .put("accountId", keys.accountId).put("deviceId", phone).put("keyVersion", version).put("nonce", nonce))
                val hello = receiveControl()
                require(hello.getString("action") == "AUTH_HELLO" && hello.getString("sessionId") == session &&
                    hello.getString("accountId") == keys.accountId && hello.getString("deviceId") == watch &&
                    hello.getLong("keyVersion") == version)
                val peerNonce = hello.getString("nonce")
                sendControl(JSONObject().put("action", "AUTH_PROOF").put("proof",
                    SyncV2Codec.b64(proof(keys, version, session, phone, watch, nonce, peerNonce))))
                val reply = receiveControl()
                require(reply.getString("action") == "AUTH_PROOF" && MessageDigest.isEqual(
                    proof(keys, version, session, watch, phone, peerNonce, nonce),
                    SyncV2Codec.decode64(reply.getString("proof"), 32)))
                authenticated = true
            } catch (e: Exception) {
                runCatching { input.close() }
                runCatching { output.close() }
                throw SyncV3Error("client_bt_auth_failed", e)
            }
        }

        suspend fun send(blobId: String, count: Int, range: IntRange, transfer: Long, stream: Int,
                         readRecord: suspend (Int) -> ByteArray): Int {
            check(authenticated)
            val identity = SyncV2Codec.unhex(blobId, 16)
            require(count in 1..4096 && !range.isEmpty() && range.first >= 0 && range.last < count)
            sendControl(JSONObject().put("action", "v3.haveChunks").put("blobId", blobId)
                .put("chunkCount", count).put("wantRange", JSONArray(listOf(range.first, range.last))), stream)
            val reply = receiveControl(stream)
            require(reply.getString("action") == "v3.haveChunksAck")
            val bitmap = SyncV2Codec.decode64(reply.getString("presentBitmap"), (count + 7) / 8)
            val missing = range.filter { bitmap[it / 8].toInt() and (1 shl (it % 8)) == 0 }
            for ((position, index) in missing.withIndex()) {
                val record = readRecord(index)
                val header = SyncV3BlobCodec.parseHeader(record)
                if (!header.id.contentEquals(identity) || header.index != index.toLong())
                    throw SyncV3Error("client_chunk_corrupt")
                write(output, chunk(stream, transfer, position == missing.lastIndex, record))
                val ack = read(input)
                if (ack.type != ACK || ack.stream != stream) throw SyncV3Error("client_bt_frame_invalid")
                val body = ByteBuffer.wrap(ack.payload)
                if (body.int.toLong() and 0xffffffffL != transfer || body.int != index || body.int != 0)
                    throw SyncV3Error("client_bt_chunk_rejected")
            }
            return missing.size
        }
    }
}

internal fun InputStream.readExact(size: Int) =
    ByteArray(size).also {
        try {
            DataInputStream(this).readFully(it)
        } catch (error: EOFException) {
            throw SyncV3Error("client_chunk_corrupt", error)
        }
    }
