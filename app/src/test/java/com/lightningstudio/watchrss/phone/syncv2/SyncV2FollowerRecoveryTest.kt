package com.lightningstudio.watchrss.phone.syncv2

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SyncV2FollowerRecoveryTest {
    private val id = "77".repeat(16)

    private fun SyncV2P5Fixture.pendingPublish() {
        val signer = f.signer
        val device = SyncV2CloudClient.refUpdate(signer, identity.scope, "refs/devices/${signer.deviceId}/index",
            target, "1", initial, id, f.now)
        val account = SyncV2CloudClient.refUpdate(signer, identity.scope, "refs/account/current", target, "1", initial, id, f.now)
        projection.persistPublish(JSONObject().put("device", device).put("account", account), projection.state().version)
        reopen()
    }

    private fun SyncV2P5Fixture.retired(account: String = identity.accountId) = SyncV2Retirement(sql,
        identity.scopeJson, account, identity.descriptorOid, SyncV2Fixtures.localKey)
    private fun receipt(oid: String) = JSONObject().put("status", "succeeded").put("response", JSONObject()
        .put("account", JSONObject().put("commitOid", oid)).put("device", JSONObject().put("commitOid", oid)))

    @Test fun knownReceiptPersistsOnceWithoutWritingToV2() {
        SyncV2P5Fixture().use { w ->
            w.pendingPublish()
            assertTrue(w.retired().settle({}) { device, request ->
                assertEquals(w.f.signer.deviceId, device)
                assertEquals(id, request)
                receipt(w.initial)
            })
            w.reopen()
            assertTrue(w.retired().settle({}) { _, _ -> error("duplicate lookup") })
            assertNull(w.projection.pendingPublish())
            assertEquals(0, w.publishCalls)
        }
    }

    @Test fun mismatchedReceiptCannotConsumeTheOperation() {
        SyncV2P5Fixture().use { w ->
            w.pendingPublish()
            assertThrows(SyncV2ProtocolError::class.java) { w.retired().settle({}) { _, _ -> receipt(w.target) } }
            assertNotNull(w.projection.pendingPublish())
        }
    }

    @Test fun pendingOrOfflineLookupSurvivesAnotherColdStart() {
        SyncV2P5Fixture().use { w ->
            w.pendingPublish()
            repeat(2) { pass ->
                assertThrows(java.io.IOException::class.java) {
                    w.retired().settle({}) { _, _ ->
                        if (pass == 0) JSONObject().put("status", "pending") else throw java.io.IOException("offline")
                    }
                }
                w.reopen()
                assertNotNull(w.projection.pendingPublish())
            }
        }
    }

    @Test fun wrongAccountCannotReadOrRetireRequest() {
        SyncV2P5Fixture().use { w ->
            w.pendingPublish()
            assertThrows(SyncV2ProtocolError::class.java) {
                w.retired("99".repeat(16)).settle({}) { _, _ -> error("lookup for wrong account") }
            }
            assertNotNull(w.projection.pendingPublish())
        }
    }

    @Test fun concurrentChangeDuringLookupWinsOverOldRetirementSnapshot() {
        SyncV2P5Fixture().use { w ->
            w.pendingPublish()
            assertThrows(SyncV2ProtocolError::class.java) {
                w.retired().settle({}) { _, _ ->
                    w.projection.accountWriter(w.projection.state().version) { it.body.put("pendingChoice", JSONObject().put("id", "new choice")) }
                    receipt(w.initial)
                }
            }
            w.reopen()
            assertEquals("new choice", w.projection.state().body.getJSONObject("pendingChoice").getString("id"))
            assertNotNull(w.projection.pendingPublish())
        }
    }

    @Test fun submittedAccountChoiceRetainsStagedOperationForReview() {
        SyncV2P5Fixture().use { w ->
            w.projection.accountWriter(w.projection.state().version) {
                it.body.put("pendingAccountAction", JSONObject().put("id", id).put("actorDeviceId", w.f.signer.deviceId)
                    .put("publicationAttempted", true).put("kind", "merge"))
            }
            assertFalse(w.retired().settle({}) { device, request ->
                assertEquals(id, request)
                assertEquals(w.f.signer.deviceId, device)
                receipt(w.initial)
            })
            w.reopen()
            val body = w.projection.state().body
            assertTrue(body.isNull("pendingAccountAction"))
            assertEquals("merge", body.getJSONObject("v3Retirement").getJSONObject("pendingAccountAction")
                .getJSONObject("operation").getString("kind"))
        }
    }

    @Test fun heldOrIsolatedV2ContentBlocksRetirementCleanupWithoutAnOpenRequest() {
        SyncV2P5Fixture().use { w ->
            for (field in listOf("heldOriginals", "heldBooks", "noteIsolation")) {
                w.projection.accountWriter(w.projection.state().version) {
                    it.body.put(field, if (field == "noteIsolation") JSONObject().put("note", "isolated")
                        else org.json.JSONArray().put("local original"))
                }
                w.reopen()
                assertFalse(field, w.retired().settle({}) { _, _ -> error("unexpected request lookup") })
                w.projection.accountWriter(w.projection.state().version) { it.body.remove(field) }
            }
            assertTrue(w.retired().settle({}) { _, _ -> error("unexpected request lookup") })
        }
    }


    @Test fun queuedLocalEditGuardsOnlyItsOwnRepository() {
        SyncV2P5Fixture().use { w ->
            w.start()
            w.edit("offline edit")
            assertFalse(w.retired().settle({}) { _, _ -> error("unexpected request lookup") })
            assertEquals("offline edit", w.text())
            w.sql.execSQL("UPDATE syncv2_outbox SET scope=? WHERE scope=?", arrayOf("another repo", w.identity.scopeJson))
            assertTrue(w.retired().settle({}) { _, _ -> error("unexpected request lookup") })
        }
    }

}
