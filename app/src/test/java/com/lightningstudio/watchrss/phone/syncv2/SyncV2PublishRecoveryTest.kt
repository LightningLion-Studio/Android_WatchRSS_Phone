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
class SyncV2PublishRecoveryTest {
    private val requestId = "c1".repeat(16)

    private fun SyncV2P5Fixture.interruptBeforeSend() {
        start()
        edit("keep this edit")
        val request = JSONObject().put("relayGrant", JSONObject.NULL)
        val previousDevice = deviceOid
        val previousRevision = deviceRevision
        val next = commit(listOf(note(markdown = text())), initial, "0", "normal", null)
        deviceOid = previousDevice
        deviceRevision = previousRevision
        for ((field, ref) in listOf("account" to "refs/account/current", "device" to "refs/devices/${f.signer.deviceId}/index")) {
            val oid = if (field == "device") previousDevice else initial
            val revision = if (field == "device") previousRevision else current.getString("revision")
            request.put(field, SyncV2CloudClient.refUpdate(f.signer, identity.scope, ref, oid, revision, next, requestId, f.now))
        }
        projection.persistPublish(request, projection.state().version, setOf("held"), JSONObject().put("held", "original"))
        reopen()
    }

    private fun SyncV2P5Fixture.resume() = f.client().use { client ->
        SyncV2CloudSync(client, identity, projection, { true }, { key }, { f.now }).resumePublish()
    }

    private fun archived(reason: String, transition: SyncV2P5Fixture.() -> Unit) {
        SyncV2P5Fixture().use { w ->
            w.interruptBeforeSend()
            w.transition()
            val local = w.text()
            assertNull(w.resume())
            w.reopen()
            assertNull(w.resume())
            assertEquals(0, w.publishCalls)
            assertEquals(local, w.text())
            val archive = w.projection.state().body.getJSONObject("lastSupersededPublish")
            assertEquals(reason, archive.getString("reason"))
            assertEquals("original", archive.getJSONObject("pendingPublishHeldBaselines").getString("held"))
        }
    }

    @Test fun expiredByOneMillisecondIsArchivedAcrossTwoRestarts() =
        archived("signature_expired") { f.now += 330_001 }

    @Test fun futureSignatureOutsideServerToleranceIsReplaced() =
        archived("signature_expired") { f.now -= 30_001 }

    @Test fun localEditAfterPersistReleasesOldAttempt() =
        archived("source_changed") { edit("newer unsynced edit") }

    @Test fun movedAccountHeadKeepsBothOriginalsAndEdit() =
        archived("ref_changed") { rollbackRemote() }

    @Test fun inclusiveLastMillisecondReplaysExactRequestOnce() {
        SyncV2P5Fixture().use { w ->
            w.interruptBeforeSend()
            w.f.now += 330_000
            assertNotNull(w.resume())
            w.reopen()
            assertNull(w.resume())
            assertTrue(requestId in w.results)
            assertEquals(1, w.publishCalls)
        }
    }

    @Test fun committedReceiptWinsOverNewerEditAndExpiredSignature() {
        SyncV2P5Fixture().use { w ->
            w.interruptBeforeSend()
            w.f.client().use { client -> client.capabilities(); client.publish(w.projection.pendingPublish()!!) }
            w.f.now += 500_000
            w.edit("local tail")
            assertNotNull(w.resume())
            assertEquals("local tail", w.text())
            assertEquals(1, w.publishCalls)
        }
    }

    @Test fun resultArrivingDuringCheckpointWinsOverArchive() {
        SyncV2P5Fixture().use { w ->
            w.interruptBeforeSend()
            val oid = w.projection.pendingPublish()!!.getJSONObject("account").getJSONObject("body").getString("newCommitOid")
            val ref = JSONObject().put("commitOid", oid)
            w.uploadHook = { route ->
                if (route == "checkpoint") w.results[requestId] = JSONObject().put("account", ref).put("device", ref)
                null
            }
            w.f.now += 330_001
            assertNotNull(w.resume())
            assertNull(w.projection.pendingPublish())
            assertTrue(w.projection.state().body.isNull("lastSupersededPublish"))
        }
    }

    @Test fun unavailableCheckpointLeavesIdenticalRequestForNextLaunch() {
        SyncV2P5Fixture().use { w ->
            w.interruptBeforeSend()
            val original = w.projection.pendingPublish().toString()
            w.uploadHook = { if (it == "checkpoint") w.error("temporarily_unavailable", 503) else null }
            assertThrows(SyncV2CloudError::class.java) { w.resume() }
            w.reopen()
            assertEquals(original, w.projection.pendingPublish().toString())
            assertEquals(0, w.publishCalls)
        }
    }

    @Test fun interruptedPublishIsResignedAgainstCurrentHeadAndKeepsEditedNote() {
        SyncV2P5Fixture().use { w ->
            w.start()
            w.edit("publish this note")
            fun publish() = w.f.client().use { client ->
                SyncV2CloudSync(client, w.identity, w.projection, { true }, { w.key }, { w.f.now })
                    .publishIndex(w.f.signer, w.key, 1)
            }
            w.uploadHook = { if (it == "account/publish") w.error("temporarily_unavailable", 503) else null }
            assertThrows(SyncV2CloudError::class.java) { publish() }
            val prior = w.projection.pendingPublish()!!.getJSONObject("account").getJSONObject("body").getString("requestId")
            w.reopen()
            w.f.now += 330_001
            w.uploadHook = null
            w.enforcePublishExpiry = true
            publish()
            assertFalse(prior in w.results)
            assertEquals(1, w.results.size)
            assertNull(w.projection.pendingPublish())
            assertEquals("publish this note", w.text())
        }
    }


    @Test fun movedDeviceRefWithUnchangedAccountDoesNotReplay() =
        archived("ref_changed") { deviceRevision = SyncV2Codec.next(deviceRevision) }

}
