package com.lightningstudio.watchrss.phone.syncv2

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject

internal fun syncV2CacheName(backend: String, accountId: String, repoId: String): String =
    SyncV2Codec.hash(JSONObject().put("backend", backend).put("account", accountId).put("repo", repoId))

/** The retired repository is read-only. Preserve requests, held originals and staged choices for review.
 * Write the disposition and remove pending flags in the same CAS, without activating v2 business triggers. */
internal class SyncV2Retirement(
    private val db: SupportSQLiteDatabase, private val scope: String, private val account: String,
    private val descriptor: String, private val key: ByteArray
) {
    fun settle(checkOwner: () -> Unit, lookup: (device: String, request: String) -> JSONObject): Boolean {
        checkOwner()
        val (version, body) = db.controlQuery(
            "SELECT state_version,body FROM syncv2_state WHERE scope=? AND account_id=? AND descriptor_pin=?",
            arrayOf(scope, account, descriptor)
        ).use { c ->
            if (!c.moveToFirst()) SyncV2Codec.fail("identity_conflict")
            c.getString(0) to JSONObject(SyncV2Codec.openLocal(key, scope, "state", c.getBlob(1)))
        }
        val archive = body.optJSONObject("v3Retirement") ?: JSONObject()
        val heldOriginals = listOf("heldOriginals", "heldBooks", "pendingPublishHeldOriginals", "pendingPublishHeldBooks")
            .any { (body.optJSONArray(it)?.length() ?: 0) > 0 }
        val retainedRows = db.controlQuery("""SELECT 1 FROM syncv2_outbox WHERE scope=?
            UNION ALL SELECT 1 FROM syncv2_legacy_inbox WHERE scope=? AND applied=0 LIMIT 1""",
            arrayOf(scope, scope)).use { it.moveToFirst() }
        val retained = heldOriginals || (body.optJSONObject("noteIsolation")?.length() ?: 0) > 0 || retainedRows
        val fields = listOf("pendingPublish", "pendingAccountAction", "pendingChoice", "pendingAppliedAck")
        if (fields.all { body.isNull(it) }) return !retained && !archive.optBoolean("needsReview")

        for (field in fields) {
            val pending = body.optJSONObject(field) ?: continue
            val result = when (field) {
                "pendingPublish" -> {
                    val accountUpdate = pending.getJSONObject("account").getJSONObject("body")
                    val device = pending.getJSONObject("device").getJSONObject("body").getString("ref")
                        .removePrefix("refs/devices/").removeSuffix("/index")
                    lookup(device, accountUpdate.getString("requestId")).also {
                        if (it.optString("status") == "succeeded") {
                            val oid = accountUpdate.getString("newCommitOid")
                            val response = it.getJSONObject("response")
                            if (listOf("account", "device").any { ref -> response.getJSONObject(ref).getString("commitOid") != oid })
                                SyncV2Codec.fail("invalid_schema")
                        }
                    }
                }
                "pendingAccountAction" -> if (pending.opt("publicationAttempted") == false)
                    JSONObject().put("status", "unsent")
                else lookup(pending.getString("actorDeviceId"), pending.getString("id"))
                "pendingAppliedAck" -> JSONObject().put("status", "retired")
                else -> JSONObject().put("status", "needs_review")
            }
            when (result.getString("status")) {
                "pending" -> throw SyncV2CloudError("cloud_account_busy", true)
                "unknown", "unavailable", "unsent", "needs_review", "retired", "succeeded" -> Unit
                else -> SyncV2Codec.fail("invalid_schema")
            }
            if (field != "pendingAppliedAck" && (field != "pendingPublish" || result.getString("status") != "succeeded"))
                archive.put("needsReview", true)
            archive.put(field, JSONObject().put("operation", pending).put("receipt", result))
            body.remove(field)
        }
        if (heldOriginals) archive.put("needsReview", true)
        for (field in listOf("pendingPublishHeldBaselines", "pendingPublishHeldBooks", "pendingPublishHeldOriginals",
            "pendingPublishLocalRevision")) body.remove(field)?.let { archive.put(field, it) }
        body.put("v3Retirement", archive)
        checkOwner()
        val changed = db.compileStatement(
            "UPDATE syncv2_state SET state_version=?,body=? WHERE scope=? AND state_version=? AND account_id=? AND descriptor_pin=?"
        ).use {
            it.bindString(1, SyncV2Codec.next(version))
            it.bindBlob(2, SyncV2Codec.sealLocal(key, scope, "state", body))
            it.bindString(3, scope)
            it.bindString(4, version)
            it.bindString(5, account)
            it.bindString(6, descriptor)
            it.executeUpdateDelete()
        }
        if (changed != 1) SyncV2Codec.fail("source_changed")
        return !retained && !archive.optBoolean("needsReview")
    }
}
