package com.lightningstudio.watchrss.phone.syncv2

import org.json.JSONArray
import org.json.JSONObject

/** Wire Merkle tree, distinct from P1's local candidate summaries. */
internal object SyncV2Index {
    data class Tree(val root: String, val objects: Map<String, ByteArray>)
    fun row(r: JSONObject) {
        SyncV2Codec.exact(r, setOf("entityKey", "metaOid", "stateOid", "addedAtMillis", "rowSequence", "deleted", "bodyRevision", "promiseId", "recipeOid", "opaqueContentId", "contentBytes", "requiredFeatures"))
        SyncV2Codec.unhex(SyncV2Wire.string(r, "entityKey"), 32)
        SyncV2Wire.oid(SyncV2Wire.string(r, "metaOid"), "meta"); SyncV2Wire.oid(SyncV2Wire.string(r, "stateOid"), "state")
        SyncV2Wire.uint(r, "addedAtMillis")
        if (SyncV2Codec.d64(SyncV2Wire.string(r, "rowSequence")).signum() == 0 || r.get("deleted") !is Boolean) SyncV2Codec.fail("invalid_schema")
        for (key in listOf("bodyRevision", "promiseId")) if (!r.isNull(key)) SyncV2Codec.unhex(SyncV2Wire.string(r, key), 16)
        if (!r.isNull("recipeOid")) SyncV2Wire.oid(SyncV2Wire.string(r, "recipeOid"), "recipe")
        if (!r.isNull("opaqueContentId")) SyncV2Codec.unhex(SyncV2Wire.string(r, "opaqueContentId"), 32)
        if (!r.isNull("contentBytes")) SyncV2Wire.uint(r, "contentBytes")
        if (r.isNull("opaqueContentId") != r.isNull("contentBytes")) SyncV2Codec.fail("invalid_schema")
        if (r.isNull("bodyRevision")) {
            if (!r.isNull("promiseId") || !r.isNull("recipeOid") || !r.isNull("opaqueContentId")) SyncV2Codec.fail("invalid_schema")
        } else if (r.isNull("recipeOid") == r.isNull("promiseId")) SyncV2Codec.fail("invalid_schema")
        SyncV2Wire.features(r.getJSONArray("requiredFeatures"))
    }
    fun build(scope: JSONObject, rows: List<JSONObject>, prefix:String=""): Tree {
        SyncV2Codec.scope(scope)
        if (rows.size > 1000000) SyncV2Codec.fail("object_too_large")
        rows.forEach(::row)
        val sorted = rows.sortedBy { it.getString("entityKey") }
        if (sorted.map { it.getString("entityKey") }.distinct().size != rows.size) SyncV2Codec.fail("invalid_schema")
        val objects = linkedMapOf<String, ByteArray>()
        fun node(prefix: String, values: List<JSONObject>): String {
            val leafBytes = if (values.size <= 256) {
                val leaf = JSONObject().put("version", 2).put("scope", scope).put("form", "leaf")
                    .put("prefix", prefix).put("rows", JSONArray(values))
                SyncV2Codec.utf8(SyncV2Codec.canonical(leaf)).takeIf { it.size <= 262144 }
            } else null
            val bytes = leafBytes ?: run {
                if (prefix.length >= 64) SyncV2Codec.fail("object_too_large")
                val children = JSONArray()
                for ((digit, group) in values.groupBy { it.getString("entityKey")[prefix.length] }.toSortedMap()) {
                    children.put(JSONObject().put("digit", digit.toString()).put("oid", node(prefix + digit, group)).put("count", group.size))
                }
                val node = JSONObject().put("version", 2).put("scope", scope).put("form", "node")
                    .put("prefix", prefix).put("children", children)
                SyncV2Codec.utf8(SyncV2Codec.canonical(node))
            }
            val oid = "tree:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(bytes))}"; objects[oid] = bytes; return oid
        }
        return Tree(node(prefix, sorted), objects)
    }
    /** Rebuild verifies canonical split/count/prefix rules as well as hashes. */
    fun read(scope: JSONObject, root: String, get: (String)->ByteArray): List<JSONObject> {
        val actual = linkedMapOf<String, ByteArray>(); val rows = mutableListOf<JSONObject>()
        fun walk(oid: String, prefix: String) {
            SyncV2Wire.oid(oid, "tree")
            if (prefix.length > 64 || actual.size > 1000000 || actual.containsKey(oid)) SyncV2Codec.fail("invalid_schema")
            val bytes = get(oid); val n = SyncV2Wire.parse(bytes, 262144, true)
            if ("tree:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(bytes))}" != oid) SyncV2Codec.fail("hash_mismatch")
            actual[oid] = bytes
            if (n.get("version") != 2 || n.get("prefix") != prefix || SyncV2Codec.scope(n.getJSONObject("scope")) != SyncV2Codec.scope(scope)) SyncV2Codec.fail("invalid_schema")
            when (n.get("form")) {
                "leaf" -> {
                    SyncV2Codec.exact(n, setOf("version", "scope", "form", "prefix", "rows"))
                    val a = n.getJSONArray("rows")
                    if (a.length() > 256) SyncV2Codec.fail("invalid_schema")
                    for (i in 0 until a.length()) { val r = a.getJSONObject(i); row(r); if (!r.getString("entityKey").startsWith(prefix)) SyncV2Codec.fail("invalid_schema"); rows.add(r) }
                }
                "node" -> {
                    SyncV2Codec.exact(n, setOf("version", "scope", "form", "prefix", "children"))
                    val children = n.getJSONArray("children"); var previous = ""
                    if (prefix.length >= 64 || children.length() !in 1..16) SyncV2Codec.fail("invalid_schema")
                    for (i in 0 until children.length()) {
                        val c = children.getJSONObject(i); SyncV2Codec.exact(c, setOf("digit", "oid", "count"))
                        val digit = SyncV2Wire.string(c, "digit")
                        if (!Regex("[0-9a-f]").matches(digit) || digit <= previous) SyncV2Codec.fail("invalid_schema")
                        previous = digit; val start = rows.size
                        walk(SyncV2Wire.string(c, "oid"), prefix + digit)
                        if (SyncV2Wire.uint(c, "count", 1000000) != (rows.size - start).toLong()) SyncV2Codec.fail("invalid_schema")
                    }
                }
                else -> SyncV2Codec.fail("invalid_schema")
            }
            if (rows.size > 1000000) SyncV2Codec.fail("object_too_large")
        }
        walk(root, "")
        val rebuilt = build(scope, rows)
        if (rebuilt.root != root || actual.keys != rebuilt.objects.keys) SyncV2Codec.fail("invalid_schema")
        return rows
    }
    data class Edit(val tree:Tree,val retired:Set<String>)
    /** The old root must already have passed ControlClosure. Read only affected paths;
     * all reused bytes remain anchored by that authenticated root. */
    fun edit(scope:JSONObject,root:String,changes:Map<String,JSONObject?>,get:(String)->ByteArray):Edit {
        val objects=linkedMapOf<String,ByteArray>();val retired=linkedSetOf<String>()
        fun read(oid:String,prefix:String):JSONObject {
            val bytes=objects[oid]?:get(oid)
            if("tree:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(bytes))}"!=oid)SyncV2Codec.fail("hash_mismatch")
            val n=SyncV2Wire.parse(bytes,262144,true)
            if(n.get("version")!=2 || n.get("prefix")!=prefix || SyncV2Codec.scope(n.getJSONObject("scope"))!=SyncV2Codec.scope(scope))SyncV2Codec.fail("invalid_schema")
            if(n.getString("form")=="leaf") {
                SyncV2Codec.exact(n,setOf("version","scope","form","prefix","rows"));val rows=n.getJSONArray("rows")
                if(rows.length()>256)SyncV2Codec.fail("invalid_schema");var previous=""
                for(i in 0 until rows.length()){val r=rows.getJSONObject(i);row(r);val entity=r.getString("entityKey");if(!entity.startsWith(prefix)||entity<=previous)SyncV2Codec.fail("invalid_schema");previous=entity}
            }else {
                SyncV2Codec.exact(n,setOf("version","scope","form","prefix","children"));val children=n.getJSONArray("children");var previous=""
                if(n.getString("form")!="node"||prefix.length>=64||children.length() !in 1..16)SyncV2Codec.fail("invalid_schema")
                for(i in 0 until children.length()){val c=children.getJSONObject(i);SyncV2Codec.exact(c,setOf("digit","oid","count"));val digit=c.getString("digit");if(!Regex("[0-9a-f]").matches(digit)||digit<=previous)SyncV2Codec.fail("invalid_schema");previous=digit;SyncV2Wire.oid(c.getString("oid"),"tree");if(SyncV2Wire.uint(c,"count",1000000)==0L)SyncV2Codec.fail("invalid_schema")}
            };return n
        }
        fun collect(oid:String,prefix:String):List<JSONObject> {
            val n=read(oid,prefix);retired.add(oid)
            return if(n.getString("form")=="leaf")n.getJSONArray("rows").let{a->(0 until a.length()).map{a.getJSONObject(it)}}else n.getJSONArray("children").let{a->(0 until a.length()).flatMap{val c=a.getJSONObject(it);collect(c.getString("oid"),prefix+c.getString("digit"))}}
        }
        fun count(n:JSONObject)=if(n.getString("form")=="leaf")n.getJSONArray("rows").length()else n.getJSONArray("children").let{a->(0 until a.length()).sumOf{a.getJSONObject(it).getInt("count")}}
        fun patch(oid:String?,prefix:String,delta:Map<String,JSONObject?>):Pair<String,Int> {
            val old=oid?.let{read(it,prefix)}
            if(old==null || old.getString("form")=="leaf") {
                val rows=old?.getJSONArray("rows")?.let{a->(0 until a.length()).associate{a.getJSONObject(it).getString("entityKey") to a.getJSONObject(it)}.toMutableMap()}?:mutableMapOf()
                for((id,value)in delta)if(value==null)rows.remove(id)else {row(value);if(value.getString("entityKey")!=id)SyncV2Codec.fail("identity_conflict");rows[id]=value}
                val tree=build(scope,rows.values.toList(),prefix)
                if(tree.root!=oid){objects.putAll(tree.objects);if(oid!=null)retired.add(oid)}
                return tree.root to rows.size
            }
            val children=old.getJSONArray("children").let{a->(0 until a.length()).associate{a.getJSONObject(it).getString("digit") to a.getJSONObject(it)}.toMutableMap()}
            for((digit,items)in delta.entries.groupBy{it.key[prefix.length].toString()}) {
                val child=patch(children[digit]?.getString("oid"),prefix+digit,items.associate{it.key to it.value})
                if(child.second==0)children.remove(digit)else children[digit]=JSONObject().put("digit",digit).put("oid",child.first).put("count",child.second)
            }
            val total=children.values.sumOf{it.getInt("count")};if(total>1000000)SyncV2Codec.fail("object_too_large")
            val tree=if(total<=256)build(scope,children.toSortedMap().values.flatMap{collect(it.getString("oid"),prefix+it.getString("digit"))},prefix)else {
                val node=JSONObject().put("version",2).put("scope",scope).put("form","node").put("prefix",prefix).put("children",JSONArray(children.toSortedMap().values.toList()))
                val bytes=SyncV2Codec.utf8(SyncV2Codec.canonical(node));val next="tree:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(bytes))}";Tree(next,mapOf(next to bytes))
            }
            if(tree.root!=oid){objects.putAll(tree.objects);retired.add(oid)}
            return tree.root to total
        }
        for(id in changes.keys)SyncV2Codec.unhex(id,32)
        val next=if(changes.isEmpty())root else patch(root,"",changes).first
        if(next==root)return Edit(Tree(root,emptyMap()),emptySet())
        val reachable=mutableSetOf<String>()
        fun mark(oid:String){val bytes=objects[oid]?:return;if(!reachable.add(oid))return;val n=SyncV2Wire.parse(bytes,262144,true);if(n.getString("form")=="node"){val a=n.getJSONArray("children");for(i in 0 until a.length())mark(a.getJSONObject(i).getString("oid"))}}
        mark(next)
        return Edit(Tree(next,objects.filterKeys{it in reachable}),retired-reachable)
    }
    data class Delta(val changes: Map<String, JSONObject?>, val edit: Edit)

    /** Compare children under a previously verified root. Rebuild the edited paths
     * with the canonical writer and require the exact signed target OID. */
    fun delta(scope: JSONObject, oldRoot: String, newRoot: String,
        oldObject: (String) -> ByteArray, newObject: (String) -> ByteArray, limit: Int = 64): Delta? {
        val changes = linkedMapOf<String, JSONObject?>()
        var visited = 0
        fun read(oid: String, prefix: String, get: (String) -> ByteArray): JSONObject {
            SyncV2Wire.oid(oid, "tree")
            val bytes = get(oid)
            if (oid.substringAfter(":sha256:") != SyncV2Codec.hex(SyncV2Codec.sha(bytes))) SyncV2Codec.fail("hash_mismatch")
            return SyncV2Wire.parse(bytes, 262144, true).also {
                if (it.optString("prefix") != prefix || it.getInt("version") != 2 ||
                    SyncV2Codec.scope(it.getJSONObject("scope")) != SyncV2Codec.scope(scope)) SyncV2Codec.fail("invalid_schema")
            }
        }
        fun compare(oldOid: String, newOid: String, prefix: String): Boolean {
            if (oldOid == newOid) return true
            if (++visited > limit * 4 || prefix.length > 64) return false
            val old = read(oldOid, prefix, oldObject)
            val next = read(newOid, prefix, newObject)
            val form = old.getString("form")
            if (form != next.getString("form")) return false
            if (form == "leaf") {
                fun rows(node: JSONObject): Map<String, JSONObject> {
                    val values = node.getJSONArray("rows")
                    if (values.length() > 256) SyncV2Codec.fail("invalid_schema")
                    return buildMap {
                        for (i in 0 until values.length()) {
                            val value = values.getJSONObject(i)
                            row(value)
                            val key = value.getString("entityKey")
                            if (!key.startsWith(prefix) || put(key, value) != null) SyncV2Codec.fail("invalid_schema")
                        }
                    }
                }
                val before = rows(old)
                val after = rows(next)
                for (key in before.keys + after.keys) {
                    if (SyncV2Codec.canonical(before[key]) != SyncV2Codec.canonical(after[key])) changes[key] = after[key]
                }
                return changes.size <= limit
            }
            if (form != "node" || prefix.length == 64) SyncV2Codec.fail("invalid_schema")
            val a = old.getJSONArray("children")
            val b = next.getJSONArray("children")
            if (a.length() != b.length() || a.length() !in 1..16) return false
            for (i in 0 until a.length()) {
                val previous = a.getJSONObject(i)
                val current = b.getJSONObject(i)
                val digit = previous.getString("digit")
                if (current.getString("digit") != digit) return false
                if (!compare(previous.getString("oid"), current.getString("oid"), prefix + digit)) return false
            }
            return true
        }
        if (!compare(oldRoot, newRoot, "")) return null
        val edit = edit(scope, oldRoot, changes, oldObject)
        if (edit.tree.root != newRoot) SyncV2Codec.fail("invalid_schema")
        return Delta(changes, edit)
    }

    /** A point lookup under an already authenticated root, including hash/prefix checks. */
    fun find(scope:JSONObject,root:String,entity:String,get:(String)->ByteArray):JSONObject? {
        SyncV2Codec.unhex(entity,32);var oid=root;var prefix=""
        repeat(65) {
            val bytes=get(oid);if("tree:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(bytes))}"!=oid)SyncV2Codec.fail("hash_mismatch")
            val n=SyncV2Wire.parse(bytes,262144,true)
            if(n.get("prefix")!=prefix||SyncV2Codec.scope(n.getJSONObject("scope"))!=SyncV2Codec.scope(scope))SyncV2Codec.fail("invalid_schema")
            if(n.getString("form")=="leaf")return n.getJSONArray("rows").let{a->(0 until a.length()).map{a.getJSONObject(it)}.firstOrNull{it.getString("entityKey")==entity}}?.also(::row)
            if(n.getString("form")!="node"||prefix.length>=64)SyncV2Codec.fail("invalid_schema")
            val children=n.getJSONArray("children");val child=(0 until children.length()).map{children.getJSONObject(it)}.firstOrNull{it.getString("digit")==entity[prefix.length].toString()}?:return null
            prefix+=child.getString("digit");oid=child.getString("oid")
        };SyncV2Codec.fail("invalid_schema")
    }
    fun refs(identity: SyncV2Identity, signer: SyncV2Signing, stateOid: String, segments: JSONArray = JSONArray()): JSONObject {
        SyncV2Wire.oid(stateOid, "state")
        SyncV2Wire.strings(segments, 2048, false).also { if (it.distinct().size != it.size) SyncV2Codec.fail("invalid_schema"); it.forEach { oid -> SyncV2Wire.oid(oid, "state") } }
        return signer.signed("wrss.sync.v2/state-refs-sign", JSONObject().put("scope", identity.scope).put("stateOid", stateOid).put("segmentOids", segments))
    }
}
