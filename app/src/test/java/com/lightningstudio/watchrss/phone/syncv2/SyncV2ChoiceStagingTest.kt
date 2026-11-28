package com.lightningstudio.watchrss.phone.syncv2

import org.json.JSONArray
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
class SyncV2ChoiceStagingTest {
    private class Staged : RuntimeException()

    @Test fun keepLocalStagesAboutTwentyTwoThousandObjectsBeforeUploading() = SyncV2P5Fixture().use { live ->
        live.pending()
        val db = live.sql
        db.beginTransaction()
        try {
            val writer = SyncV2PhoneApply(db)
            repeat(7300) { i ->
                writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "folder-$i")
                    .put("name", "Robolectric folder $i").put("sortOrder", i).put("updatedAt", 0)
                    .put("modifiedBy", "synthetic").put("deleted", false).put("deletedAt", 0))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        live.drain()

        var writingAt = 0L
        live.actions { mark ->
            if (mark == "before-action-stage") writingAt = System.nanoTime()
            if (mark == "action-staged") throw Staged()
        }.use { actions ->
            val preview = actions.preview()
            val started = System.nanoTime()
            assertThrows(Staged::class.java) { actions.choose(preview, "local") }
            val ended = System.nanoTime()

            val action = live.projection.state().body.getJSONObject("pendingAccountAction")
            val id = action.getString("id")
            val objects = db.controlQuery("SELECT oid FROM syncv2_p5_objects WHERE action_id=?", arrayOf(id)).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            fun objectBytes(oid: String): ByteArray = db.controlQuery(
                "SELECT body FROM syncv2_p5_objects WHERE action_id=? AND oid=?", arrayOf(id, oid)
            ).use { cursor -> assertTrue(cursor.moveToFirst()); cursor.getBlob(0) }

            val envelope = action.getJSONObject("envelope")
            val body = envelope.getJSONObject("body")
            val commit = SyncV2Codec.oid("commit", body)
            assertArrayEquals(SyncV2Codec.utf8(SyncV2Codec.canonical(envelope)), objectBytes(commit))
            val expected = mutableSetOf(commit)
            val indexed = SyncV2Index.read(live.identity.scope, body.getString("treeRoot")) { oid ->
                expected.add(oid)
                objectBytes(oid)
            }
            for (row in indexed) {
                val state = row.getString("stateOid")
                expected.add(row.getString("metaOid"))
                expected.add(state)
                expected.add(SyncV2Codec.oid("state-refs", SyncV2Index.refs(live.identity, live.f.signer, state)))
            }
            assertEquals(7301, indexed.size)
            assertTrue(objects.size in 22_000..22_500)
            assertTrue("The journal must contain exactly the signed closure", expected == objects)
            db.query("SELECT oid,body FROM syncv2_p5_objects WHERE action_id=?", arrayOf(id)).use { cursor ->
                while (cursor.moveToNext()) {
                    val oid = cursor.getString(0)
                    if (oid != commit) {
                        assertEquals(oid.substringAfter(":sha256:"), SyncV2Codec.hex(SyncV2Codec.sha(cursor.getBlob(1))))
                    }
                }
            }
            assertEquals(0, live.publishCalls)
            val totalMs = (ended - started) / 1_000_000
            println("CHOICE_STAGE objects=${objects.size} rows=${indexed.size} totalMs=$totalMs writeMs=${(ended - writingAt) / 1_000_000}")
            assertTrue("Complete local staging took ${totalMs}ms", totalMs < 25_000)
        }
    }

    @Test fun twentyTwoThousandRowsPreserveCanonicalTreeCommitAndManifest() = SyncV2P5Fixture().use { live ->
        val scope = live.identity.scope
        val key = SyncV2Fixtures.localKey
        val entityKeys = (0 until 22_000).map { SyncV2Codec.hex(SyncV2Codec.sha(SyncV2Codec.utf8("row-$it"))) }
        fun partOid(type: String, entity: String) = "$type:sha256:$entity"
        val rows = entityKeys.map { entity ->
            JSONObject().put("entityKey", entity).put("metaOid", partOid("meta", entity))
                .put("stateOid", partOid("state", entity)).put("addedAtMillis", 0).put("rowSequence", "1")
                .put("deleted", false).put("bodyRevision", JSONObject.NULL).put("promiseId", JSONObject.NULL)
                .put("recipeOid", JSONObject.NULL).put("opaqueContentId", JSONObject.NULL)
                .put("contentBytes", JSONObject.NULL).put("requiredFeatures", JSONArray())
        }
        // Captured values stay disk-backed, as in the product. Index rows contain wire metadata only.
        SyncV2RowSpool(live.sql, { SyncV2Codec.sealLocal(key, "benchmark", "row", it) },
            { JSONObject(SyncV2Codec.openLocal(key, "benchmark", "row", it)) }).use { snapshots ->
            for (entity in entityKeys) snapshots.append(JSONObject()
                .put("meta", JSONObject().put("entityKey", entity))
                .put("state", JSONObject().put("title", "synthetic snapshot")))
            fun legacyTree(): SyncV2Index.Tree {
                val objects = linkedMapOf<String, ByteArray>()
                fun build(prefix: String, entries: List<JSONObject>): String {
                    val leaf = JSONObject().put("version", 2).put("scope", scope).put("form", "leaf")
                        .put("prefix", prefix).put("rows", JSONArray(entries))
                    val bytes = SyncV2Codec.utf8(SyncV2Codec.canonical(leaf))
                    val nodeBytes = if (entries.size <= 256 && bytes.size <= 262144) bytes else {
                        val children = JSONArray()
                        for ((digit, group) in entries.groupBy { it.getString("entityKey")[prefix.length] }.toSortedMap()) {
                            children.put(JSONObject().put("digit", digit.toString()).put("oid", build(prefix + digit, group))
                                .put("count", group.size))
                        }
                        SyncV2Codec.utf8(SyncV2Codec.canonical(JSONObject().put("version", 2).put("scope", scope)
                            .put("form", "node").put("prefix", prefix).put("children", children)))
                    }
                    val oid = "tree:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(nodeBytes))}"
                    objects[oid] = nodeBytes
                    return oid
                }
                return SyncV2Index.Tree(build("", rows.sortedBy { it.getString("entityKey") }), objects)
            }
            fun rowWithWire(snapshot: JSONObject, row: JSONObject) = snapshot.put("row", row)
            val before = System.nanoTime()
            val oldTree = legacyTree()
            val old = snapshots.mapRows { snapshot ->
                val entity = snapshot.getJSONObject("meta").getString("entityKey")
                rowWithWire(snapshot, checkNotNull(SyncV2Index.find(scope, oldTree.root, entity, oldTree.objects::getValue)))
            }
            val legacyOrder = snapshots.indices.sortedBy { snapshots[it].getJSONObject("meta").getString("entityKey") }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update('['.code.toByte())
            for ((index, position) in legacyOrder.withIndex()) {
                if (index != 0) digest.update(','.code.toByte())
                digest.update(SyncV2Codec.utf8(SyncV2LocalJson.canonical(old[position])))
            }
            digest.update(']'.code.toByte())
            val oldHash = SyncV2Codec.hex(digest.digest())
            val oldMs = (System.nanoTime() - before) / 1_000_000

            val started = System.nanoTime()
            val newTree = SyncV2Index.build(scope, rows)
            val byEntity = rows.associateBy { it.getString("entityKey") }
            val newHash = syncV2SnapshotHash(snapshots.mapRows { snapshot ->
                rowWithWire(snapshot, byEntity.getValue(snapshot.getJSONObject("meta").getString("entityKey")))
            })
            val newMs = (System.nanoTime() - started) / 1_000_000

            assertEquals(oldHash, newHash)
            assertEquals(oldTree.root, newTree.root)
            assertEquals(oldTree.objects.keys, newTree.objects.keys)
            for ((oid, bytes) in oldTree.objects) assertArrayEquals(bytes, newTree.objects.getValue(oid))
            fun commit(tree: SyncV2Index.Tree) = JSONObject(live.headers.getValue(live.initial)
                .getJSONObject("body").toString()).put("treeRoot", tree.root)
            assertEquals(SyncV2Codec.oid("commit", commit(oldTree)), SyncV2Codec.oid("commit", commit(newTree)))
            assertEquals(SyncV2Codec.canonical(live.f.signer.commit(commit(oldTree))),
                SyncV2Codec.canonical(live.f.signer.commit(commit(newTree))))
            println("CHOICE_STAGE_HOT_PATH rows=${rows.size} beforeMs=$oldMs afterMs=$newMs")
            assertTrue("The hot path ran for ${newMs}ms", newMs < 20_000)
        }
    }
}
