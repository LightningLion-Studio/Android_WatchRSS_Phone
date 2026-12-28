package com.lightningstudio.watchrss.phone.syncv2

import com.lightningstudio.watchrss.phone.cloud.CLOUD_RESET_HEADER
import com.lightningstudio.watchrss.phone.cloud.cloudResetSignal
import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.cloud.CloudHeadReply
import com.lightningstudio.watchrss.phone.cloud.CloudHeadDeviceSessionRejected
import com.lightningstudio.watchrss.phone.cloud.isRefreshableCloudDeviceSessionError
import com.lightningstudio.watchrss.phone.network.CloudCallCancellation
import com.lightningstudio.watchrss.phone.network.withWatchRssAppVersionHeader
import com.lightningstudio.watchrss.phone.network.limitToDeadline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val SYNC_V2_HAVE_WANT_MAX_OBJECTS = 512

internal class SyncV2CloudError(val code: String, val retryable: Boolean = false, val retryAfterMillis: Long? = null, val details:JSONObject = JSONObject(), val httpStatus: Int? = null) : IOException(code) {
    val display: String get() = when(code) {
        "upgrade_required", "unsupported_feature" -> "云资料格式需要升级"
        "cloud_account_busy", "library_busy" -> "同步忙，请稍后重试"
        "service_key_changed" -> "云同步服务密钥变化，请更新应用"
        "budget_paused" -> "同步暂停，稍后继续"
        "body_channel_write_disabled" -> "云端正文写入未开放，本机正文保留"
        else -> "同步暂未完成：$code"
    }
}

/** Fixed authenticated v1 origin; no redirects, logging interceptors or device API. */
internal class SyncV2CloudClient(
    private val base: HttpUrl, private val session: () -> Session,
    private val serviceTrust: SyncV2ServiceTrust,
    private val enabled: Boolean = BuildConfig.SYNC_OBJECTS_V2_CLOUD_INDEX,
    private val http: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).callTimeout(30, TimeUnit.SECONDS).build(),
    authenticatedBackend: HttpUrl? = null,
    private val trustedTime:SyncV2TrustedTime?=null,
    private val onAuthenticationResponse:(String,Int,String)->Unit={_,_,_->},
    private val cloudResetSupported: Boolean = false,
    private val onCloudReset: (String, Boolean) -> Unit = { _, _ -> }
):AutoCloseable {
    @Volatile private var closed=false
    private val calls=java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
    override fun close(){closed=true;calls.forEach{it.cancel()}}
    data class Session(val userId: String, val legacyDeviceId: String, val legacyEpoch: String,
        val legacyGeneration: String, val scopeJson: String, val deviceId: String, val bearer: String, val apiKey: String, val deviceAuthorization: String? = null) {
        val accountId: String get() {
            if (!Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}").matches(userId)) SyncV2Codec.fail("authentication_required")
            return userId.replace("-", "").lowercase()
        }
        fun fence() = listOf(accountId, legacyDeviceId, legacyEpoch, legacyGeneration, scopeJson, deviceId)
    }
    private val executionDeadline=ThreadLocal<Long?>()
    /** Nested host/content budgets only shorten the deadline. Control clients have their own scope. */
    fun <T> withinBudget(millis:Long,work:()->T):T {
        if(millis<=0)SyncV2Codec.fail("budget_paused")
        val previous=executionDeadline.get();val next=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(millis)
        executionDeadline.set(if(previous==null)next else minOf(previous,next))
        try{return work()}finally{if(previous==null)executionDeadline.remove()else executionDeadline.set(previous)}
    }
    internal fun bodyUploadContext() = executionDeadline.asContextElement() + roundCancellation.asContextElement()

    @Volatile private var capabilitiesChecked=false
    private var contentWrite=false
    private val owner: List<String>
    init {
        SyncV2Origin.validate(base, authenticatedBackend)
        val s = session(); SyncV2Codec.scope(JSONObject(s.scopeJson)); SyncV2Codec.unhex(s.deviceId,16)
        if (s.legacyDeviceId.isEmpty() || s.legacyEpoch.isEmpty() || s.legacyGeneration.isEmpty()) SyncV2Codec.fail("authentication_required")
        owner = s.fence()
        if (http.interceptors.isNotEmpty() || http.networkInterceptors.isNotEmpty() || http.followRedirects || http.followSslRedirects) SyncV2Codec.fail("invalid_schema")
    }
    private fun active(): Session {
        if(closed)SyncV2Codec.fail("authentication_required")
        if (!enabled) SyncV2Codec.fail("feature_disabled")
        serviceTrust.requireActive()
        val s = session(); if(s.accountId!=serviceTrust.accountId)SyncV2Codec.fail("authentication_required"); if (s.fence() != owner) SyncV2Codec.fail("scope_mismatch"); return s
    }
    val deviceId:String get()=active().deviceId
    val scope: JSONObject get() = JSONObject(active().scopeJson)
    private fun url(path: String, query: Map<String,String> = emptyMap(), bodyChannel:Boolean=false, includeScope:Boolean=true): HttpUrl {
        if (!Regex("[a-zA-Z0-9/_.:-]+").matches(path) || path.contains("..")) SyncV2Codec.fail("invalid_schema")
        val builder = base.newBuilder().encodedPath((if(bodyChannel)"/functions/v1/cloud/bodies/v1/"else base.encodedPath) + path)
        val s = JSONObject(owner[4]); if(includeScope)for (k in listOf("repoId", "libraryEpoch", "contentGeneration")) builder.addQueryParameter(k,s.getString(k))
        query.forEach { (k,v) -> builder.addQueryParameter(k,v) }; return builder.build()
    }
    private fun bytes(method: String, path: String, body: ByteArray? = null, headers: Map<String,String> = emptyMap(), query: Map<String,String> = emptyMap(), raw: Boolean = false, bodyChannel:Boolean=false,
        beforeRequest: () -> Unit = {}): Pair<ByteArray,Map<String,String>> {
        val s = active()
        if(path!="capabilities" && !capabilitiesChecked)SyncV2Codec.fail("authentication_required")
        val builder = authenticatedRequest(s, url(path, query, bodyChannel, !bodyChannel || method == "GET"), raw)
        headers.forEach { (k,v) -> builder.header(k,v) }
        val request = builder.method(method, body?.toRequestBody((if(raw || method=="PUT")"application/octet-stream" else "application/json").toMediaType())).build()
        val call=http.newCall(request)
        executionDeadline.get()?.let { deadline ->
            val now = System.nanoTime()
            if (deadline - now <= 0) SyncV2Codec.fail("budget_paused")
            call.limitToDeadline(minOf(deadline, now + TimeUnit.SECONDS.toNanos(30)))
        }
        calls.add(call)
        try {
            active()
            beforeRequest()
            return execute(call) { response ->
                if (response.code in setOf(401, 403)) onAuthenticationResponse(s.userId, response.code, "")
                if(response.code in 300..399)SyncV2Codec.fail("isolated_backend_required")
                if (bodyChannel && method == "PUT" && response.code == 413) {
                    active()
                    throw SyncV2CloudError("object_too_large", httpStatus = response.code)
                }
                val limit = if (raw && !bodyChannel && response.isSuccessful) 266264 else 1048576
                val data = response.body?.byteStream()?.use { input ->
                    val out=java.io.ByteArrayOutputStream();val block=ByteArray(8192)
                    while(true) { val n=input.read(block);if(n<0)break;if(out.size()+n>limit)SyncV2Codec.fail("object_too_large");out.write(block,0,n) };out.toByteArray()
                } ?: SyncV2Codec.fail("invalid_encoding")
                active() // An auth refresh may keep ownership; account/old epoch changes invalidate this round.
                if (!response.isSuccessful) {
                    onAuthenticationResponse(s.userId, response.code, String(data, Charsets.UTF_8))
                    val error = SyncV2Wire.parse(data).getJSONObject("error")
                    SyncV2Codec.exact(error,setOf("code","retryable","retryAfterMillis","details"))
                    val code=SyncV2Wire.string(error,"code")
                    if(!Regex("[a-z][a-z0-9_]{0,63}").matches(code) || error.get("retryable") !is Boolean)SyncV2Codec.fail("invalid_schema")
                    val delay=if(error.isNull("retryAfterMillis"))null else SyncV2Wire.uint(error,"retryAfterMillis",60000)
                    val details = JSONObject(error.getJSONObject("details").toString())
                    if (cloudResetSignal(response.code, code, null, details.optJSONArray("requiredFeatures"))) {
                        onCloudReset(s.userId, response.code == 426)
                    }
                    throw SyncV2CloudError(code,error.getBoolean("retryable"),delay?:if(bodyChannel && response.code in setOf(429,507))60000L else null,details,response.code)
                }
                if(raw && !bodyChannel) {
                    if(response.code != if(headers.containsKey("Range"))206 else 200)SyncV2Codec.fail("invalid_range")
                    if(response.header("ETag")?.removeSurrounding("\"") != path.removePrefix("objects/"))SyncV2Codec.fail("hash_mismatch")
                    if(response.header("Content-Length")?.toLongOrNull()!=data.size.toLong())SyncV2Codec.fail("invalid_encoding")
                }
                data to response.headers.toMultimap().mapValues { it.value.singleOrNull() ?: "" }
            }
        } finally {calls.remove(call)}
    }
    private fun authenticatedRequest(session: Session, url: HttpUrl, raw: Boolean = false) =
        Request.Builder().url(url)
            .withWatchRssAppVersionHeader()
            .header("X-WatchRSS-Sync-Capability", "3")
            .header("Authorization", "Bearer ${session.bearer}")
            .header("apikey", session.apiKey)
            .header("x-watchrss-cloud-device-id", session.legacyDeviceId)
            .header("x-watchrss-library-epoch", session.legacyEpoch)
            .header("x-watchrss-content-generation", session.legacyGeneration)
            .apply { if (cloudResetSupported) header(CLOUD_RESET_HEADER, "1") }
            .header("Accept", if (raw) "application/octet-stream" else "application/json")
            .apply { session.deviceAuthorization?.let { header("x-watchrss-device-authorization", it) } }

    /** The caller holds the shared device session for this probe. */
    suspend fun accountHead(etag: String?, deviceAuthorization: String?): CloudHeadReply = runCancellable {
        val request = authenticatedRequest(active().copy(deviceAuthorization = deviceAuthorization), url("account/head"))
            .apply { etag?.let { header("If-None-Match", it) } }
            .get().build()
        val call = http.newCall(request)
        calls.add(call)
        try {
            active()
            execute(call) { response ->
                active()
                when (response.code) {
                    409, 426 -> {
                        val error = headResponseJson(response).getJSONObject("error")
                        val code = error.getString("code")
                        val details = error.optJSONObject("details") ?: JSONObject()
                        if (cloudResetSignal(response.code, code, null, details.optJSONArray("requiredFeatures"))) {
                            onCloudReset(active().userId, response.code == 426)
                            throw SyncV2CloudError(code, details = details, httpStatus = response.code)
                        }
                        if (response.code == 426) throw SyncV2CloudError(code, details = details, httpStatus = 426)
                        throw IOException("Account head HTTP ${response.code}")
                    }
                    304 -> CloudHeadReply.Unchanged
                    401 -> throw CloudHeadDeviceSessionRejected(deviceAuthorization?.removePrefix("Bearer "))
                    404, 405 -> CloudHeadReply.Unsupported
                    400, 403 -> {
                        val json = headResponseJson(response)
                        val code = json.optJSONObject("error")?.optString("code") ?: json.optString("error")
                        when {
                            response.code == 400 && code == "invalid_schema" -> CloudHeadReply.Unsupported
                            response.code == 403 && code == "head_poll_disabled" -> CloudHeadReply.Disabled
                            response.code == 403 && (code == "scope_mismatch" ||
                                code == "device_session_invalid" || isRefreshableCloudDeviceSessionError(code)) ->
                                throw CloudHeadDeviceSessionRejected(deviceAuthorization?.removePrefix("Bearer "))
                            else -> throw IOException("Account head HTTP ${response.code}")
                        }
                    }
                    429 -> {
                        val retry = response.header("Retry-After")?.toLongOrNull()
                            ?.takeIf { it >= 0 }?.coerceAtMost(Long.MAX_VALUE / 1_000)?.times(1_000)
                            ?: response.headers.getDate("Retry-After")?.let {
                                (it.time - System.currentTimeMillis()).coerceAtLeast(0)
                            }
                        val pollAfter = runCatching { headResponseJson(response).pollAfterMillis() }.getOrNull()
                        CloudHeadReply.RateLimited(listOfNotNull(retry, pollAfter).maxOrNull())
                    }
                    200 -> {
                        val json = headResponseJson(response)
                        val tag = response.header("ETag")
                        if (tag == null || tag.length !in 3..256 || !tag.startsWith('"') ||
                            !tag.endsWith('"') || tag.removeSurrounding("\"") != json.optString("etag").removeSurrounding("\"")
                        ) throw IOException("Invalid account head ETag")
                        CloudHeadReply.Head(tag, json.pollAfterMillis())
                    }
                    else -> throw IOException("Account head HTTP ${response.code}")
                }
            }
        } finally {
            calls.remove(call)
        }
    }

    private fun headResponseJson(response: okhttp3.Response): JSONObject {
        val bytes = response.peekBody(4_097).bytes()
        if (bytes.size > 4_096) throw IOException("Account head response too large")
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (error: org.json.JSONException) {
            throw IOException("Invalid account head response", error)
        }
    }

    private fun JSONObject.pollAfterMillis(): Long? = optLong("pollAfterMs", 0).takeIf { it > 0 }

    private fun <T> execute(call: okhttp3.Call, read: (okhttp3.Response) -> T): T {
        val round = roundCancellation.get()
        fun executeRound() = if (round != null) round.execute(call, read) else call.execute().use(read)
        val worker = uploadCancellation.get()
        return if (worker != null) worker.track(call, ::executeRound) else executeRound()
    }

    /** Same authenticated origin, ownership fence, cancellation and deadline; separate byte namespace. */
    internal fun bodyBytes(method:String,path:String,body:ByteArray?=null,headers:Map<String,String> = emptyMap(),query:Map<String,String> = emptyMap(),raw:Boolean=false,
        beforeRequest: () -> Unit = {}) =
        bytes(method,path,body,headers,query,raw,bodyChannel=true,beforeRequest=beforeRequest)
    private fun get(path: String, query: Map<String,String> = emptyMap()): JSONObject = check(SyncV2Wire.parse(bytes("GET",path,query=query).first))
    private fun post(path: String, value: JSONObject): JSONObject {
        val request=JSONObject(value.toString())
        // Request version belongs only inside the explicitly versioned signed bodies.
        // The backend's complete request schemas do not allow a generic top-level version.
        val signed=path in setOf("devices/signing-key","state-refs","recipe-refs","refs/cas","account/publish","repo/init","availability/custody")
        if(!signed && !request.has("scope"))request.put("scope",scope)
        return check(SyncV2Wire.parse(bytes("POST",path,SyncV2Codec.utf8(SyncV2Codec.canonical(request))).first))
    }
    private fun check(value: JSONObject): JSONObject {
        if(value.opt("version")!=2)throw SyncV2CloudError("upgrade_required")
        if(SyncV2Codec.scope(value.getJSONObject("scope"))!=owner[4])SyncV2Codec.fail("scope_mismatch")
        return value
    }
    /** C7 gates mirror the reference client: local product switch AND server announcement. */
    @Volatile var noteSegmentsLocal=com.lightningstudio.watchrss.phone.BuildConfig.SYNC_OBJECTS_V2_NOTE_SEGMENTS
    @Volatile internal var serverNoteSegments=false
    @Volatile internal var serverNoteSegmentsFlag=false
    fun contentWriteAllowed():Boolean=contentWrite
    fun noteSegmentsRead()=noteSegmentsLocal&&serverNoteSegments
    fun noteSegmentsWrite()=noteSegmentsRead()&&serverNoteSegmentsFlag
    fun ensureCapabilities() { if (!capabilitiesChecked) capabilities() }
    fun capabilities() = get("capabilities").also {
        if(SyncV2Wire.uint(it,"minVersion",4294967295)>2 || SyncV2Wire.uint(it,"maxVersion",4294967295)<2)throw SyncV2CloudError("upgrade_required")
        val announced=SyncV2Wire.features(it.getJSONArray("features"))
        serverNoteSegments=SyncV2NoteSegments.feature in announced
        // The C7 backend announces the write gate through the features list only (same contract
        // as the mini reference client); flags.noteSegments stays honoured when present.
        serverNoteSegmentsFlag=SyncV2NoteSegments.feature in SyncV2Wire.features(it.getJSONArray("features"))||it.optJSONObject("flags")?.opt("noteSegments")==true
        if(SyncV2Wire.uint(it,"maxPartBytes")!=65536L || SyncV2Wire.uint(it,"historyDays")!=7L)SyncV2Codec.fail("invalid_schema")
        serviceTrust.capabilities(it); contentWrite=it.optJSONObject("flags")?.opt("contentWrite")==true; capabilitiesChecked=true
    }
    fun authors(identity:SyncV2Identity,approvedLegacyDevice:(String)->Boolean):SyncV2Authors {
        if(identity.accountId!=session().accountId)SyncV2Codec.fail("authentication_required")
        return SyncV2Authors(identity,serviceTrust,approvedLegacyDevice)
    }
    fun registerSigningKey(binding:JSONObject)=post("devices/signing-key",binding)
    fun signingKeys(window:String)=get("devices/signing-keys",mapOf("windowId" to window))
    fun negotiate(known:JSONArray=JSONArray())=post("negotiate",JSONObject().put("knownRefs",known).put("features",JSONArray())).also(::window)
    fun refs(window:String,page:String?=null)=get("refs",mapOf("windowId" to window)+if(page==null)emptyMap()else mapOf("pageToken" to page))
    fun diff(window:String,root:String,known:JSONArray=JSONArray(),page:String?=null)=post("trees/diff",JSONObject().put("windowId",window).put("treeRoot",root).put("knownNodes",known).put("pageToken",page?:JSONObject.NULL))
    fun haveWant(window:String,oids:List<String>)=post("objects/have-want",JSONObject().put("windowId",window).put("oids",JSONArray(oids)))
    /** Exact authenticated status is current progress. A reserve replay is only an identity receipt. */
    fun verifiedHaveWant(window:String,objects:List<Pair<String,Int>>,now:Long):Map<String,JSONObject> {
        if(objects.size !in 1..SYNC_V2_HAVE_WANT_MAX_OBJECTS || objects.map{it.first}.distinct().size!=objects.size)SyncV2Codec.fail("invalid_schema")
        val sorted=objects.sortedBy{it.first}
        for((oid,total)in sorted){SyncV2Wire.oid(oid);if(total !in 1..266264)SyncV2Codec.fail("invalid_schema")}
        val response=haveWant(window,sorted.map{it.first})
        SyncV2Codec.exact(response,setOf("version","scope","windowId","objects"))
        if(response.get("windowId")!=window)SyncV2Codec.fail("invalid_schema")
        val rows=response.getJSONArray("objects");if(rows.length()!=sorted.size)SyncV2Codec.fail("invalid_schema")
        return sorted.mapIndexed { index,(oid,total) ->
            val row=rows.getJSONObject(index);SyncV2Codec.exact(row,setOf("oid","status","totalBytes","durableOffset","receipt"))
            if(row.get("oid")!=oid)SyncV2Codec.fail("invalid_schema")
            val status=SyncV2Wire.string(row,"status");val offset=SyncV2Wire.uint(row,"durableOffset",total.toLong())
            if(status=="missing") {
                if(!row.isNull("totalBytes") || offset!=0L || !row.isNull("receipt"))SyncV2Codec.fail("invalid_schema")
            } else {
                if(status !in setOf("present","partial") || SyncV2Wire.uint(row,"totalBytes")!=total.toLong() || (status=="present")!=(offset==total.toLong()) || offset!=total.toLong() && offset%65536!=0L)SyncV2Codec.fail("invalid_schema")
                verifyReceipt(row.getJSONObject("receipt"),oid,total.toLong(),offset,now)
            }
            oid to row
        }.toMap()
    }
    fun reserve(request:String,objects:List<Pair<String,Int>>,channel:String="control"):JSONObject {
        if(channel !in setOf("control","content"))SyncV2Codec.fail("invalid_schema")
        if(channel=="content" && !contentWrite)SyncV2Codec.fail("feature_disabled")
        return post("objects/reserve",JSONObject().put("requestId",request).put("channel",channel).put("leaseMillis",600000)
        .put("objects",JSONArray(objects.sortedBy{it.first}.map{JSONObject().put("oid",it.first).put("totalBytes",it.second)})))
    }
    fun put(oid:String,offset:Int,reservation:String,request:String,part:ByteArray):JSONObject {
        SyncV2Wire.oid(oid);SyncV2Codec.unhex(reservation,16);SyncV2Codec.unhex(request,16)
        if(offset<0 || offset%65536!=0 || part.size !in 1..65536)SyncV2Codec.fail("invalid_schema")
        val s=scope
        val headers=mapOf("x-watchrss-sync-repo-id" to s.getString("repoId"),"x-watchrss-sync-library-epoch" to s.getString("libraryEpoch"),
            "x-watchrss-sync-content-generation" to s.getString("contentGeneration"),"x-watchrss-sync-reservation-id" to reservation,
            "x-watchrss-sync-request-id" to request,"x-watchrss-sync-part-sha256" to SyncV2Codec.hex(SyncV2Codec.sha(part)))
        return check(SyncV2Wire.parse(bytes("PUT","objects/$oid/parts/$offset",part,headers).first))
    }
    fun verifyReceipt(value:JSONObject,oid:String,total:Long,offset:Long,now:Long) = serviceTrust.receipt(value,scope,oid,total,offset,now)
    fun complete(oid:String,reservation:String,request:String,total:Int)=post("objects/$oid/complete",JSONObject().put("reservationId",reservation).put("requestId",request).put("totalBytes",total))
    /** Bounded control workers share the round's deadline and also cancel sibling calls on failure. */
    fun <T> parallelControlUpload(items: List<T>, upload: (T) -> Unit) {
        if (items.size <= 1) {
            items.forEach(upload)
            return
        }
        val context = bodyUploadContext()
        val workers = minOf(items.size, 8)
        runBlocking {
            (0 until workers).map { worker ->
                async(Dispatchers.IO + context) {
                    CloudCallCancellation.run { cancellation ->
                        uploadCancellation.set(cancellation)
                        try {
                            for (index in worker until items.size step workers) {
                                cancellation.checkActive()
                                roundCancellation.get()?.checkActive()
                                upload(items[index])
                            }
                        } finally {
                            uploadCancellation.remove()
                        }
                    }
                }
            }.awaitAll()
        }
    }

    fun stateRefs(value:JSONObject):JSONObject = post("state-refs",value)
    /** Register one state-refs object sequentially with bounded retry on transient lock/rate-limit errors. */
    fun registerStateRef(value: JSONObject): JSONObject {
        var backoffMillis = 250L
        while (true) {
            try {
                return stateRefs(value)
            } catch (error: SyncV2CloudError) {
                if (!error.retryable || error.code !in setOf("temporarily_unavailable", "rate_limited") ||
                    backoffMillis > 1000
                ) throw error
            }
            Thread.sleep(backoffMillis)
            backoffMillis *= 2
        }
    }
    fun recipeRefs(value:JSONObject)=post("recipe-refs",value)
    fun custody(value:JSONObject)=post("availability/custody",value)
    fun custody(pinId:String):JSONObject {SyncV2LocalProtocol.id(pinId);return get("availability/custody/$pinId")}
    fun demand(value:JSONObject)=post("demand",value)
    fun demands()=get("demand")
    fun availability(entity:String,revision:String,recipe:String)=post("availability/check",JSONObject().put("entityKey",entity).put("bodyRevision",revision).put("recipeOid",recipe))
    fun verifyAvailability(value:JSONObject,entity:String,revision:String,recipe:String,blobs:JSONArray,now:Long)=serviceTrust.availability(value,scope,entity,revision,recipe,blobs,now)
    fun range(oid:String,window:String,start:Int,end:Int,total:Int):ByteArray {
        SyncV2Wire.oid(oid)
        if(start<0 || end<start || end>=total || end-start>=65536)SyncV2Codec.fail("invalid_range")
        val result=bytes("GET","objects/$oid",headers=mapOf("Range" to "bytes=$start-$end"),query=mapOf("windowId" to window),raw=true)
        val contentRange=result.second.entries.firstOrNull{it.key.equals("Content-Range",true)}?.value
        if(contentRange!="bytes $start-$end/$total" || result.first.size!=end-start+1)SyncV2Codec.fail("invalid_range")
        return result.first
    }

    fun reference(parent:String,window:String):JSONObject {
        val type=parent.substringBefore(':');if(type !in setOf("state","recipe"))SyncV2Codec.fail("invalid_oid")
        return get("$type-refs/$parent",mapOf("windowId" to window))
    }
    /** Mappings have no batch endpoint. A few workers read them under this round's deadline and
     * cancellation. A missing mapping is null; the single read then reports it to the verifier. */
    fun references(parents:List<String>,window:String):Map<String,JSONObject?> {
        if(parents.size<2)return parents.associateWith{referenceOrNull(it,window)}
        val context=bodyUploadContext();val workers=minOf(REFERENCE_CONCURRENCY,parents.size)
        val out=java.util.concurrent.ConcurrentHashMap<String,JSONObject>()
        runBlocking {
            List(workers){worker->async(Dispatchers.IO+context) {
                for(i in worker until parents.size step workers){ensureActive();referenceOrNull(parents[i],window)?.let{out[parents[i]]=it}}
            }}.awaitAll()
        }
        return parents.associateWith{out[it]}
    }
    private fun referenceOrNull(parent:String,window:String)=try{reference(parent,window)}catch(e:SyncV2CloudError){if(e.code in setOf("object_missing","not_found"))null else throw e}
    fun raw(oid:String,window:String?=null):ByteArray { SyncV2Wire.oid(oid);return bytes("GET","objects/$oid",query=if(window==null)emptyMap()else mapOf("windowId" to window),raw=true).first }
    fun batch(window:String,oids:List<String>)=post("objects/batch-get",JSONObject().put("windowId",window).put("oids",JSONArray(oids)))
    fun objects(window:String,oids:List<String>):Map<String,ByteArray> {
        val response=batch(window,oids);val out=linkedMapOf<String,ByteArray>();val a=response.getJSONArray("objects")
        for(i in 0 until a.length()) {val item=a.getJSONObject(i);SyncV2Codec.exact(item,setOf("oid","bytes"));val oid=item.getString("oid");if(oid !in oids || out.containsKey(oid))SyncV2Codec.fail("invalid_schema");out[oid]=SyncV2Codec.decode64(item.getString("bytes"))}
        for(oid in SyncV2Wire.strings(response.getJSONArray("nextOids"),512,false)) {if(oid !in oids || out.containsKey(oid))SyncV2Codec.fail("invalid_schema");out[oid]=raw(oid,window)}
        if(out.keys!=oids.toSet())SyncV2Codec.fail("object_missing")
        return out
    }
    /** Store this exact signed request before calling. Unknown timeout results never create a new requestId. */
    fun publish(value:JSONObject):JSONObject {
        try { return post("account/publish",value) } catch(e:SyncV2CloudError) { throw e } catch(e:IOException) {
            val id=value.getJSONObject("account").getJSONObject("body").getString("requestId")
            val prior=get("requests/$id")
            if(prior.getString("status")=="succeeded")return prior.getJSONObject("response")
            throw SyncV2CloudError("temporarily_unavailable",true,1000)
        }
    }
    fun stage(value:JSONObject)=post("refs/cas",value)
    fun requestResult(requestId:String):JSONObject {SyncV2LocalProtocol.id(requestId);return get("requests/$requestId")}
    fun events(after:String,waitMillis:Int=25000):JSONObject {
        SyncV2Codec.d64(after);require(waitMillis in 0..25000)
        return get("events",mapOf("after" to after,"waitMillis" to waitMillis.toString())).also(::window)
    }
    fun checkpoint(now:Long=System.currentTimeMillis())=get("checkpoint").also {
        val body=serviceTrust.checkpoint(it,scope,if(trustedTime==null)now else null)
        trustedTime?.acceptVerifiedCheckpoint(SyncV2Wire.uint(body,"issuedAtMillis"))
    }
    fun account()=get("account").also(::window)
    fun ancestry(head:String,stop:String?)=get("account/ancestry",mapOf("head" to head,"limit" to "64")+if(stop==null)emptyMap()else mapOf("stop" to stop))
    fun history(page:String?=null)=get("history",if(page==null)emptyMap()else mapOf("pageToken" to page)).also { response ->
        val items=response.getJSONArray("items");if(items.length()>100)SyncV2Codec.fail("invalid_schema")
        var previous:Pair<Long,String>?=null;val seen=mutableSetOf<String>()
        for(i in 0 until items.length()) {
            val item=items.getJSONObject(i);SyncV2Codec.exact(item,setOf("commitOid","retiredAtMillis","expiresAtMillis","authorDeviceId"))
            val oid=SyncV2Wire.oid(SyncV2Wire.string(item,"commitOid"),"commit");val retired=SyncV2Wire.uint(item,"retiredAtMillis")
            if(SyncV2Wire.uint(item,"expiresAtMillis")-retired!=604800000L || !seen.add(oid))SyncV2Codec.fail("invalid_schema")
            SyncV2Codec.unhex(SyncV2Wire.string(item,"authorDeviceId"),16)
            previous?.let{if(retired>it.first || retired==it.first && oid<=it.second)SyncV2Codec.fail("invalid_schema")};previous=retired to oid
        }
        if(!response.isNull("pageToken"))SyncV2Codec.text(SyncV2Wire.string(response,"pageToken"),2048)
    }
    private fun recoverableMutation(path:String,request:JSONObject):JSONObject = try{post(path,request)}catch(e:SyncV2CloudError){throw e}catch(e:IOException) {
        val result=requestResult(request.getString("requestId"))
        if(result.getString("status")=="succeeded")result.getJSONObject("response")else throw e
    }
    fun prepareHistory(request:JSONObject)=recoverableMutation("history/prepare",request).also {
        if(it.get("targetCommitOid")!=request.get("targetCommitOid"))SyncV2Codec.fail("invalid_schema")
        SyncV2Wire.oid(SyncV2Wire.string(it,"treeRoot"),"tree");SyncV2Codec.unhex(SyncV2Wire.string(it,"leaseId"),16);SyncV2Wire.uint(it,"expiresAtMillis")
    }
    fun chooseCloud(request:JSONObject)=recoverableMutation("choices/cloud",request).also {
        if(it.get("choiceId")!=request.get("choiceId"))SyncV2Codec.fail("invalid_schema")
        val a=it.getJSONObject("confirmedAccount");SyncV2Codec.exact(a,setOf("commitOid","revision","rollbackGeneration"))
        SyncV2Wire.oid(SyncV2Wire.string(a,"commitOid"),"commit");SyncV2Codec.d64(SyncV2Wire.string(it,"auditRevision"))
        if(a.get("revision")!=request.get("expectedAccountRevision") || a.get("rollbackGeneration")!=request.get("expectedRollbackGeneration"))SyncV2Codec.fail("choice_stale")
    }
    fun applied(request:JSONObject)=recoverableMutation("acks/applied",request).also{if(it.get("accepted")!=true)SyncV2Codec.fail("invalid_schema");SyncV2Codec.d64(SyncV2Wire.string(it,"serverRevision"))}

    fun repoInit(descriptor:JSONObject,recovery:JSONObject)=post("repo/init",JSONObject().put("descriptor",descriptor).put("recoveryCapsule",recovery))
    // A losing repo creator must authenticate the winning descriptor, whose scope can differ.
    fun descriptor():JSONObject {
        val value=SyncV2Wire.parse(bytes("GET","repo/descriptor").first)
        if(value.opt("version")!=2)throw SyncV2CloudError("upgrade_required")
        return value
    }
    fun recovery(oid:String):ByteArray {
        SyncV2Wire.oid(oid,"id-key-recovery")
        val raw=bytes("GET","repo/id-key-recovery/$oid").first
        val capsule=SyncV2Wire.parse(raw,8192,true)
        if(SyncV2Codec.oid("id-key-recovery",capsule)!=oid)SyncV2Codec.fail("hash_mismatch")
        return raw
    }
    companion object {
        // Parallel body uploads carry this scope and the execution deadline to each worker.
        private val uploadCancellation = ThreadLocal<CloudCallCancellation>()
        private val roundCancellation = ThreadLocal<CloudCallCancellation>()
        private const val REFERENCE_CONCURRENCY = 6

        suspend fun <T> runCancellable(work: () -> T): T = CloudCallCancellation.run { cancellation ->
            roundCancellation.set(cancellation)
            try {
                work().also { cancellation.checkActive() }
            } finally {
                roundCancellation.remove()
            }
        }

        fun window(v:JSONObject) {
            SyncV2Codec.unhex(SyncV2Wire.string(v,"windowId"),16);SyncV2Wire.uint(v,"expiresAtMillis")
            for(k in listOf("serverRevision","historyFloorRevision"))SyncV2Codec.d64(SyncV2Wire.string(v,k))
            val a=v.getJSONObject("account");SyncV2Codec.exact(a,setOf("commitOid","revision","rollbackGeneration"))
            if(!a.isNull("commitOid"))SyncV2Wire.oid(SyncV2Wire.string(a,"commitOid"),"commit")
            for(k in listOf("revision","rollbackGeneration"))SyncV2Codec.d64(SyncV2Wire.string(a,k))
            if(a.isNull("commitOid") && a.getString("revision")!="0")SyncV2Codec.fail("invalid_schema")
        }
        fun refUpdate(signer:SyncV2Signing,scope:JSONObject,ref:String,old:String?,revision:String,oid:String,requestId:String,now:Long):JSONObject {
            SyncV2Codec.scope(scope);SyncV2Codec.d64(revision);SyncV2Wire.oid(oid,"commit");if(old!=null)SyncV2Wire.oid(old,"commit");SyncV2Codec.unhex(requestId,16)
            if(ref!="refs/account/current" && ref!="refs/devices/${signer.deviceId}/index" || now !in 0..9007199254440991L)SyncV2Codec.fail("invalid_schema")
            return signer.signed("wrss.sync.v2/ref-update-sign",JSONObject().put("version",2).put("scope",scope).put("ref",ref)
                .put("expectedOid",old?:JSONObject.NULL).put("expectedRevision",revision).put("newCommitOid",oid).put("requestId",requestId).put("issuedAtMillis",now).put("expiresAtMillis",now+300000))
        }
    }
}
