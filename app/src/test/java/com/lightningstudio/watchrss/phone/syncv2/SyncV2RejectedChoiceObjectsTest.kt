package com.lightningstudio.watchrss.phone.syncv2

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SyncV2RejectedChoiceObjectsTest {
    @Test fun staleChoiceReusesEveryConfirmedObjectAfterReopen() = SyncV2P5Fixture().use { w ->
        val prior = rejectChoice(w, "choice_stale")
        w.reopen()
        val actions = readyToChoose(w)
        val firstPut = w.f.putOids.size
        val registrations = registrationCount(w)

        assertTrue(actions.choose(actions.preview(), "local").getBoolean("localCommitted"))

        val published = publishedObjects(w)
        assertEquals(prior.keys, published.intersect(prior.keys))
        val puts = w.f.putOids.drop(firstPut)
        assertTrue(puts.any { it.startsWith("commit:") })
        assertTrue(puts.all { it.startsWith("tree:") || it.startsWith("commit:") })
        assertEquals(registrations, registrationCount(w))
        assertTrue(cache(w).isEmpty())
    }

    @Test fun editedRecordResealsOnlyChangedPlaintext() = SyncV2P5Fixture().use { w ->
        val prior = rejectChoice(w, "ref_conflict")
        val before = prior.entries.single { (oid, bytes) ->
            oid.startsWith("state:") && opened(w, oid, bytes).getJSONObject("payload").optString("markdown") == w.text()
        }.key
        val previousRef = prior.keys.single { oid ->
            oid.startsWith("state-refs:") && refParent(prior.getValue(oid)) == before
        }
        w.edit("changed after rejection")
        val actions = readyToChoose(w)
        val firstPut = w.f.putOids.size
        val registrations = registrationCount(w)

        assertTrue(actions.choose(actions.preview(), "local").getBoolean("localCommitted"))

        val puts = w.f.putOids.drop(firstPut).filter { it.startsWith("meta:") || it.startsWith("state:") }
        val replacement = puts.single()
        assertTrue(replacement.startsWith("state:"))
        assertEquals("changed after rejection", opened(w, replacement, w.f.objects.getValue(replacement))
            .getJSONObject("payload").getString("markdown"))
        val published = publishedObjects(w)
        assertFalse(before in published)
        assertFalse(previousRef in published)
        assertTrue(published.containsAll(prior.keys - setOf(before, previousRef)))
        assertEquals(registrations + 1, registrationCount(w))
        assertTrue(cache(w).isEmpty())
    }

    @Test fun keyVersionChangeDoesNotReusePriorEnvelopes() = SyncV2P5Fixture().use { w ->
        val prior = rejectChoice(w, "rollback_conflict")
        val actions = readyToChoose(w)
        val firstPut = w.f.putOids.size
        val registrations = registrationCount(w)

        assertTrue(actions.choose(actions.preview(), "local", keyVersion = 2).getBoolean("localCommitted"))

        val puts = w.f.putOids.drop(firstPut).filter { it.startsWith("meta:") || it.startsWith("state:") }
        assertEquals(prior.keys.count { !it.startsWith("state-refs:") }, puts.size)
        assertTrue(puts.all { SyncV2Envelope.header(w.f.objects.getValue(it)).getLong("keyVersion") == 2L })
        assertTrue(prior.keys.intersect(publishedObjects(w)).isEmpty())
        assertEquals(registrations + prior.keys.count { it.startsWith("state-refs:") }, registrationCount(w))
        assertTrue(cache(w).isEmpty())
    }

    @Test fun collectedObjectIsRestoredWithOriginalCiphertext() = SyncV2P5Fixture().use { w ->
        val prior = rejectChoice(w, "choice_stale")
        val missing = prior.keys.first { it.startsWith("state:") }
        val missingRef = prior.keys.single { it.startsWith("state-refs:") && refParent(prior.getValue(it)) == missing }
        val actions = readyToChoose(w)
        val firstPut = w.f.putOids.size
        var missingResponses = 0
        w.uploadHook = { route ->
            if (route == "account/publish" && !w.f.objects.containsKey(missing)) {
                missingResponses++
                assertTrue(missing !in w.f.putOids.drop(firstPut))
                w.error("object_missing", 404)
            } else {
                if (route == "account/publish") assertTrue(cache(w).isEmpty())
                null
            }
        }
        w.f.prefix.remove(missing)
        w.f.objects.remove(missing)
        w.f.objects.remove(missingRef)
        w.refs.remove(missing)

        assertTrue(actions.choose(actions.preview(), "local").getBoolean("localCommitted"))

        assertEquals(1, missingResponses)
        val puts = w.f.putOids.drop(firstPut).filter { it.startsWith("meta:") || it.startsWith("state:") }
        assertEquals(listOf(missing), puts)
        assertArrayEquals(prior.getValue(missing), w.f.objects.getValue(missing))
        assertArrayEquals(prior.getValue(missingRef), w.f.objects.getValue(missingRef))
        assertTrue(publishedObjects(w).containsAll(prior.keys))
        assertTrue(cache(w).isEmpty())
    }

    @Test fun segmentedNoteReusesParentSegmentsAndReferenceTables() = SyncV2P5Fixture().use { w ->
        w.noteSegmentsAnnounced = true
        w.pending()
        w.edit("long note line\n".repeat(20_000))
        val client = w.f.client().also { it.noteSegmentsLocal = true }
        val actions = SyncV2AccountActions(client, w.identity, w.projection, w.f.signer, { w.key },
            { it == "synthetic-phone" }, w.root, true, { w.f.now }, noteSegmentsRead = true)
        val prior = rejectStagedChoice(w, actions, "choice_stale")
        assertTrue(prior.keys.count { it.startsWith("state:") } > 1)
        assertTrue(prior.keys.count { it.startsWith("state-refs:") } > 1)
        actions.refresh()
        w.drain()
        val firstPut = w.f.putOids.size
        val registrations = registrationCount(w)

        assertTrue(actions.choose(actions.preview(), "local").getBoolean("localCommitted"))

        assertTrue(w.f.putOids.drop(firstPut).all { it.startsWith("tree:") || it.startsWith("commit:") })
        assertEquals(registrations, registrationCount(w))
        val published = publishedObjects(w)
        val parentRef = prior.entries.single { (oid, bytes) ->
            oid.startsWith("state-refs:") && SyncV2Wire.parse(bytes)
                .getJSONObject("body").getJSONArray("segmentOids").length() > 0
        }
        assertTrue(parentRef.key in published)
        assertTrue(refParent(parentRef.value) in published)
        assertTrue(cache(w).isEmpty())
    }

    @Test fun expiredSlotIsPurgedOnRefreshAndColdLogoutClearsAccount() = SyncV2P5Fixture().use { w ->
        rejectChoice(w, "choice_stale")
        w.sql.execSQL("UPDATE ${SyncV2RejectedChoiceObjects.table} SET expires_at=0")
        readyToChoose(w)
        assertTrue(cache(w).isEmpty())

        rejectStagedChoice(w, w.actions(), "choice_stale")
        assertTrue(cache(w).isNotEmpty())
        w.reopen()
        SyncV2RejectedChoiceObjects.clearAccount(w.sql, w.identity.accountId)
        assertTrue(cache(w).isEmpty())
    }

    private fun rejectChoice(w: SyncV2P5Fixture, error: String): Map<String, ByteArray> {
        w.pending()
        for (index in 0 until 12) {
            w.sql.execSQL("INSERT INTO note_folders VALUES(?,?,0,0,'synthetic',0,0)",
                arrayOf("folder-$index", "Folder $index"))
        }
        w.drain()
        return rejectStagedChoice(w, w.actions(), error).also { objects ->
            assertTrue(objects.keys.count { it.startsWith("meta:") } >= 12)
            assertTrue(objects.keys.count { it.startsWith("state:") } >= 12)
            assertTrue(objects.keys.count { it.startsWith("state-refs:") } >= 12)
        }
    }

    private fun rejectStagedChoice(w: SyncV2P5Fixture, actions: SyncV2AccountActions, error: String): Map<String, ByteArray> {
        w.uploadHook = { route ->
            if (route == "account/publish") {
                w.rollbackRemote()
                w.error(error, 409)
            } else null
        }
        val failure = runCatching { actions.choose(actions.preview(), "local") }.exceptionOrNull()
        w.uploadHook = null
        assertEquals(error, (failure as? SyncV2CloudError)?.code ?: failure?.stackTraceToString())
        assertTrue(w.projection.state().body.isNull("pendingAccountAction"))
        return cache(w)
    }

    private fun readyToChoose(w: SyncV2P5Fixture): SyncV2AccountActions =
        w.actions().also { it.refresh(); w.drain() }

    private fun cache(w: SyncV2P5Fixture): Map<String, ByteArray> =
        w.sql.query("SELECT oid,body FROM ${SyncV2RejectedChoiceObjects.table}").use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getBlob(1)) }
        }

    private fun publishedObjects(w: SyncV2P5Fixture): Set<String> {
        val root = w.headers.getValue(w.current.getString("commitOid")).getJSONObject("body").getString("treeRoot")
        return buildSet {
            val rows = SyncV2Index.read(w.identity.scope, root, w.f.objects::getValue)
            for (row in rows) {
                add(row.getString("metaOid"))
                val state = row.getString("stateOid")
                add(state)
                add(w.refs.getValue(state).getString("refsOid"))
            }
        }
    }

    private fun refParent(bytes: ByteArray): String =
        SyncV2Wire.parse(bytes).getJSONObject("body").getString("stateOid")

    private fun opened(w: SyncV2P5Fixture, oid: String, bytes: ByteArray) =
        SyncV2Wire.parse(SyncV2Envelope.open(w.identity, w.key, oid, bytes, 1))

    private fun registrationCount(w: SyncV2P5Fixture) = w.requests.count { it == "state-refs" }
}
