package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2ProtocolError
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID

internal class SyncV3Error(val code: String, cause: Throwable? = null) : IllegalStateException(code, cause)

internal const val V3_BOOK_PROGRESS_CIPHERTEXT_LIMIT = 256 * 1024
internal const val V3_CONTEXT = "wrss.sync.v3"
internal fun u32(value: Long): ByteArray {
    require(value in 0..0xffffffffL)
    return ByteBuffer.allocate(4).putInt(value.toInt()).array()
}

internal fun jsonBytes(value: Any?) = SyncV2Codec.utf8(SyncV2Codec.canonical(value))

internal fun parseCanonicalObject(bytes: ByteArray): JSONObject = try {
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    JSONObject(text).also {
        // Re-encoding also rejects duplicate keys, non-integer spellings and negative zero.
        if (!jsonBytes(it).contentEquals(bytes)) throw SyncV3Error("client_canonical_invalid")
    }
} catch (e: org.json.JSONException) {
    throw SyncV3Error("client_canonical_invalid", e)
} catch (e: SyncV2ProtocolError) {
    throw SyncV3Error("client_canonical_invalid", e)
} catch (e: CharacterCodingException) {
    throw SyncV3Error("client_canonical_invalid", e)
}

internal fun v3Decrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, wire: ByteArray) =
    try {
        SyncV2Codec.decrypt(key, nonce, aad, wire)
    } catch (e: SyncV2ProtocolError) {
        throw SyncV3Error("client_aead_invalid", e)
    }

internal class SyncV3Keys(val accountId: String, private val accountKey: (Long) -> ByteArray?) {
    init {
        require(UUID.fromString(accountId).toString() == accountId)
    }

    // K7: a newer root is valid only if both the server and this epoch's
    // verified commitment chain agree. Never substitute the rotating payload key.
    private var naturalVersion: Long? = 1L
    fun selectNaturalIdVersion(status: JSONObject, verifiedFirst: Int?) {
        val advertised = if (!status.has("naturalIdKeyVersion")) 1L else when (val v = status.opt("naturalIdKeyVersion")) {
            is Int -> v.toLong()
            is Long -> v
            else -> null
        }
        naturalVersion = advertised?.takeIf { it == verifiedFirst?.toLong() && hasKey(it) }
    }
    fun naturalId(type: String, value: String): String? =
        naturalVersion?.takeIf(::hasKey)?.let { entityId(it, type, value) }

    fun domainSalt(version: Long) = with(SyncV2Codec) {
        sha(lp(utf8("$V3_CONTEXT/domain-salt"), utf8(accountId), u32(version)))
    }

    fun hasKey(version: Long): Boolean =
        version in 1..0xffffffffL && accountKey(version)?.size == 32

    fun domain(version: Long, name: String): ByteArray = with(SyncV2Codec) {
        if (version !in 1..0xffffffffL) throw SyncV3Error("client_key_unavailable")
        val key = accountKey(version)?.takeIf { it.size == 32 }
            ?: throw SyncV3Error("client_key_unavailable")
        hkdf(key, domainSalt(version), utf8("$V3_CONTEXT/key/$name"))
    }

    fun keyed(version: Long, purpose: String, vararg parts: ByteArray) = with(SyncV2Codec) {
        hmac(domain(version, "dedup"), lp(utf8("$V3_CONTEXT/$purpose"), *parts)).copyOf(16)
    }

    fun entityId(firstVersion: Long, type: String, naturalKey: String) = with(SyncV2Codec) {
        hex(keyed(firstVersion, "entity-id", utf8(type), utf8(naturalKey)))
    }
}

internal class SyncV3OpCodec(private val keys: SyncV3Keys) {
    fun hasKey(version: Long): Boolean = keys.hasKey(version)

    data class Secrets(val key: ByteArray, val aad: ByteArray, val nonce: ByteArray)

    fun secrets(envelope: JSONObject): Secrets = with(SyncV2Codec) {
        val type = envelope.getString("entityType")
        val plane = plane(type)
        val id = envelope.getString("entityId")
        val op = envelope.getString("opId")
        val hlc = envelope.getString("hlc")
        val version = when (val v = envelope.get("keyVersion")) {
            is Int -> v.toLong()
            is Long -> v
            else -> throw SyncV3Error("client_key_unavailable")
        }
        require(ENTITY_ID.matches(id) && UUID.fromString(op).let { it.toString() == op && it.version() == 4 && it.variant() == 2 } && HLC.matches(hlc))
        val salt = decode64(envelope.getString("salt"), 16)
        val nonce = decode64(envelope.getString("nonce"), 12)
        val account = utf8(keys.accountId)
        val key = hkdf(keys.domain(version, plane), salt, lp(
            utf8("$V3_CONTEXT/op-key"), account, u32(version), utf8(type), utf8(id), utf8(op)
        ))
        val aad = lp(utf8("$V3_CONTEXT/op-aad"), account, u32(version), utf8(plane), utf8(type),
            utf8(id), utf8(op), utf8(hlc), salt, nonce)
        Secrets(key, aad, nonce)
    }

    fun seal(type: String, id: String, version: Long, hlc: String, payload: JSONObject,
             deleted: Boolean = false): JSONObject {
        val plain = jsonBytes(payload)
        val limit = when {
            deleted -> 512
            type == "book_progress" -> V3_BOOK_PROGRESS_CIPHERTEXT_LIMIT
            type in setOf("channel_cursor", "bookmark") -> 16384
            else -> 4096
        }
        if (plain.size > limit - 16) throw SyncV3Error("client_state_limit")
        val envelope = JSONObject()
            .put("entityType", type).put("entityId", id).put("keyVersion", version)
            .put("opId", UUID.randomUUID().toString()).put("hlc", hlc)
            .put("salt", SyncV2Codec.b64(SyncV2Codec.random(16)))
            .put("nonce", SyncV2Codec.b64(SyncV2Codec.random(12)))
        val (key, aad, nonce) = secrets(envelope)
        val wire = SyncV2Codec.encrypt(key, nonce, aad, plain)
        return envelope.put("ciphertext", SyncV2Codec.b64(wire))
    }

    fun open(envelope: JSONObject): JSONObject {
        val (key, aad, nonce) = secrets(envelope)
        return parseCanonicalObject(v3Decrypt(key, nonce, aad,
            SyncV2Codec.decode64(envelope.getString("ciphertext"))))
    }

    companion object {
        private val ENTITY_ID = Regex("[A-Za-z0-9_.:-]{1,64}")
        private val HLC = Regex("[0-9]{13}-[0-9a-f]{4}-[!-~]{1,128}")

        fun plane(type: String) = when (type) {
            "book", "channel", "note", "folder" -> "meta"
            "book_progress", "channel_cursor", "bookmark" -> "state"
            else -> throw SyncV3Error("invalid_request")
        }
    }
}

internal fun JSONObject.copyJson() = JSONObject(SyncV2Codec.canonical(this))
internal fun org.json.JSONArray.objects() = (0 until length()).map(::getJSONObject)
internal fun org.json.JSONArray.strings() = (0 until length()).map(::getString)
internal fun org.json.JSONArray.ints() = (0 until length()).map(::getInt)
internal fun v3Cid(bytes: ByteArray) = SyncV2Codec.hex(SyncV2Codec.sha(bytes))
