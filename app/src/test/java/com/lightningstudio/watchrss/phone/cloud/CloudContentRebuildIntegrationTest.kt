package com.lightningstudio.watchrss.phone.cloud

import android.app.Application
import android.content.Context
import android.net.*
import androidx.room.Room
import com.lightningstudio.watchrss.phone.account.*
import com.lightningstudio.watchrss.phone.data.backup.*
import com.lightningstudio.watchrss.phone.data.db.*
import com.lightningstudio.watchrss.phone.data.note.*
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.testing.MemoryPreferences
import com.lightningstudio.watchrss.phone.syncv3.SyncV3EntityKey
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Keys
import com.lightningstudio.watchrss.phone.syncv3.SyncV3OpCodec
import com.lightningstudio.watchrss.phone.syncv3.SyncV3RoomStore
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE, sdk=[35], application=Application::class, shadows=[CloudContentRebuildIntegrationTest.FixtureResources::class])
class CloudContentRebuildIntegrationTest {
    @org.robolectric.annotation.Implements(android.content.res.Resources::class)
    class FixtureResources : org.robolectric.shadows.ShadowResources() {
        @org.robolectric.annotation.RealObject lateinit var resources:android.content.res.Resources
        @org.robolectric.annotation.Implementation
        protected fun getBoolean(id:Int):Boolean = if(id ushr 24 == 0x7f) {
            id == androidx.work.R.bool.workmanager_test_configuration
        } else org.robolectric.shadow.api.Shadow.directlyOn(resources,android.content.res.Resources::class.java,"getBoolean",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType,id))
    }
    class FixtureKeyStore : java.security.KeyStoreSpi() {
        override fun engineGetKey(alias:String?,password:CharArray?)=keyPair(alias).private
        override fun engineGetCertificate(alias:String?)=object:java.security.cert.Certificate("fixture") {
            override fun getPublicKey()=keyPair(alias).public
            override fun getEncoded()=keyPair(alias).public.encoded
            override fun verify(key:java.security.PublicKey?)=Unit
            override fun verify(key:java.security.PublicKey?,provider:String?)=Unit
            override fun toString()="fixture-certificate"
        }
        override fun engineGetCertificateChain(alias:String?)=arrayOf(engineGetCertificate(alias))
        override fun engineGetCreationDate(alias:String?)=java.util.Date(0)
        override fun engineSetKeyEntry(alias:String?,key:java.security.Key?,password:CharArray?,chain:Array<out java.security.cert.Certificate>?)=Unit
        override fun engineSetKeyEntry(alias:String?,key:ByteArray?,chain:Array<out java.security.cert.Certificate>?)=Unit
        override fun engineSetCertificateEntry(alias:String?,cert:java.security.cert.Certificate?)=Unit
        override fun engineDeleteEntry(alias:String?){deleted++}
        override fun engineAliases():java.util.Enumeration<String> = java.util.Collections.emptyEnumeration()
        override fun engineContainsAlias(alias:String?)=true
        override fun engineSize()=1
        override fun engineIsKeyEntry(alias:String?)=true
        override fun engineIsCertificateEntry(alias:String?)=false
        override fun engineGetCertificateAlias(cert:java.security.cert.Certificate?)="fixture"
        override fun engineStore(stream:java.io.OutputStream?,password:CharArray?)=Unit
        override fun engineLoad(stream:java.io.InputStream?,password:CharArray?)=Unit
        companion object {
            val pair=java.security.KeyPairGenerator.getInstance("EC").apply{initialize(java.security.spec.ECGenParameterSpec("secp256r1"))}.generateKeyPair()
            var deleted=0
            var replacementCloudPair: java.security.KeyPair? = null

            fun keyPair(alias: String?) =
                replacementCloudPair?.takeIf { alias.orEmpty().startsWith("watchrss_cloud_ecdh") } ?: pair
        }
    }
    @Before fun prepareKeyStore() {
        val app:Context=RuntimeEnvironment.getApplication()
        try { androidx.work.WorkManager.getInstance(app).cancelAllWork().result.get(5,java.util.concurrent.TimeUnit.SECONDS) }
        catch (_:IllegalStateException) { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().setMinimumLoggingLevel(android.util.Log.ERROR).build()) }
        FixtureKeyStore.deleted=0
        FixtureKeyStore.replacementCloudPair = null
        java.security.Security.addProvider(object:java.security.Provider("cloud-r45-fixture",1.0,"in-memory device identity") {
            init {put("KeyStore.AndroidKeyStore",FixtureKeyStore::class.java.name)}
        })
    }
    private val before="22222222-2222-4222-8222-222222222222"
    private val after="33333333-3333-4333-8333-333333333333"
    private val epoch="11111111-1111-4111-8111-111111111111"
    private val session=PhoneAccountSession("rebuild-owner","***","session","refresh",Long.MAX_VALUE)
    private val key=ByteArray(32) {it.toByte()}
    private val fixtures=mutableListOf<Fixture>()
    private inner class Fixture(val initialEmpty:Boolean=true, val failStage:String?=null, val alwaysFail:Boolean=false, val backend:String="https://test.invalid", val accountSession:PhoneAccountSession=session, val http: OkHttpClient = OkHttpClient()) {
        val context:Context=RuntimeEnvironment.getApplication()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java)
            .addCallback(NoteEditorPreferenceMigration)
            .addCallback(PhoneCompanionDatabase.ARTICLE_PROVENANCE_CALLBACK)
            .allowMainThreadQueries()
            .build()
        val bookDir=java.io.File.createTempFile("cloud-r45-local-books-","",context.cacheDir).apply{delete();mkdirs()}
        val books=com.lightningstudio.watchrss.phone.data.book.ImportedBookStore(db,bookDir,null,"phone")
        val repository=PhoneCompanionRepository(db.phoneSavedItemDao(),db.phoneArticleDao(),db.phoneRssSourceDao(),"phone",syncChangeLogDao=db.syncChangeLogDao(),syncPeerStateDao=db.syncPeerStateDao(),appMetaDao=db.appMetaDao(),cloudBackendBaseUrl="https://test.invalid",books=books)
        val reader=ReaderPresetRepository(context,db,db.readerPresetDao(),"phone",scope)
        val backup=WatchRssBackupService(context,db,repository,reader,"phone")
        val statePreferences=MemoryPreferences()
        val migrationPreferences=MemoryPreferences()
        val state=PhoneCloudStateStore(statePreferences)
        val keys=CloudKeyManager(null,preferencesOverride=MemoryPreferences()).also {it.bindBackend(backend);it.saveVerifiedKeys(accountSession.userId,mapOf(1 to key))}
        val publicKey=keys.devicePublicKeySpki(accountSession.userId,"phone")
        val cacheDir=java.io.File.createTempFile("cloud-r45-","",context.cacheDir).apply{delete();mkdirs()}
        val cache=CloudLocalCache(cacheDir)
        val sessionStore=EncryptedAccountSessionStore(context).also { store ->
            EncryptedAccountSessionStore::class.java.getDeclaredField("prefsRef").apply{isAccessible=true}.set(store,MemoryPreferences())
        }
        val env=AccountEnvironment(backendBaseUrl=backend)
        val identity = LicenseDeviceIdentity(context)
        val appAccess = AppAccessStore(context, preferencesOverride = MemoryPreferences())
        val authorization = AppAuthorization("test-device-token", Long.MAX_VALUE, "lease", Long.MAX_VALUE,
            "release-grant", AppAccessSummary(deviceStatus = "authorized"))
        var expectedDeviceToken = authorization.deviceAccessToken
        var requireDeviceAuthorization = false
        var phoneReleased = false
        var releaseBootstrapStatus: Int? = null
        var refreshAttempts = 0
        var networkPaths = emptySet<String>()
        val account=PhoneAccountRepository(env,sessionStore,PhoneInstallationIdentity(context),PhoneAccountClient(env,identity,httpClient=http.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requestPaths += path
            if (path in networkPaths) return@addInterceptor chain.proceed(request)
            val body = when {
                path.endsWith("/account/logout") -> ""
                path.endsWith("/phone-authorizations/challenge") -> JSONObject()
                    .put("challengeId", "test-id").put("nonce", "test-nonce").put("expiresAt", Long.MAX_VALUE).toString()
                path.endsWith("/phone-authorizations/release") -> {
                    check(request.header("x-watchrss-device-authorization") == "Bearer ${authorization.deviceAccessToken}")
                    phoneReleased = true
                    """{"released":true}"""
                }
                else -> error("unexpected account route $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (path.endsWith("/account/logout")) 204 else 200).message("fixture").body(body.toResponseBody()).build()
        }.build()),"phone")
        val coordinator = AppAccessCoordinator(context, account, identity, scope, appAccess, environmentOverride = env)
        var generation=after
        var sequence=0L
        var revision=0L
        var completed=0
        var recordsPosted=0
        var r48WriteEnabled=false
        var formatFloor=false
        var deduplicateStoredChunks=false
        var failAck=false
        var failBootstrap=false
        var v3Snapshot: JSONArray? = null
        var failed=false
        var putCount=0
        val requestPaths=mutableListOf<String>()
        var httpRequests=0
        var requestBodyBytes=0L
        val plans=mutableListOf<JSONObject>()
        val objects=linkedMapOf<String,JSONObject>()
        val uploaded=mutableSetOf<String>()
        val r48Blobs=linkedMapOf<String,ByteArray>()
        val r48BlobReads=mutableListOf<String>()
        val latestObjectIds=mutableSetOf<String>()
        val ready=mutableListOf<JSONObject>()
        val recordRows=linkedMapOf<String,JSONObject>()
        val afterQueries=mutableListOf<String>()
        var mutateDuringPull=false
        var mutatedDuringPull=false
        var mutateDuringUpload=false
        var mutatedDuringUpload=false
        var onComplete: (suspend () -> Unit)? = null
        var onRecordsGet: (() -> Unit)? = null
        var rejectReserve=false
        var reserveAttempts=0
        var omitGeneration=false
        var bootstrapEpoch=epoch
        var registeredPublicKey = publicKey
        var revoked = false
        var offerRecovery = false
        var restoredAttestation: String? = null
        var registeredAfterRevocation = 0
        val recoveryEntropy = ByteArray(32) { 19 }
        var announceReset = false
        var migrationEnabled=false
        val client=PhoneCloudClient(env, deviceSessionRequest = { coordinator },
            refreshDeviceSession = { token, owner ->
                refreshAttempts++
                coordinator.refreshRejectedDeviceSession(token, owner)
            }, http=http.newBuilder().addInterceptor { chain ->
            synchronized(this) {
                val request=chain.request();val path=request.url.encodedPath;requestPaths+=path;httpRequests++;requestBodyBytes+=request.body?.contentLength()?.coerceAtLeast(0) ?: 0
                if (path in networkPaths) return@addInterceptor chain.proceed(request)
                if(path.startsWith("/r48-fixture-blob/")) {
                    val sha=path.substringAfterLast('/');r48BlobReads+=sha
                    return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(r48Blobs.getValue(sha).toResponseBody()).build()
                }
                val buffer=okio.Buffer();request.body?.writeTo(buffer)
                val body=if(request.method=="POST")JSONObject(buffer.readUtf8())else JSONObject()
                var code=200
                fun shouldFail(stage:String)=failStage==stage && (!failed || alwaysFail)
                if (requireDeviceAuthorization && (phoneReleased ||
                        request.header("x-watchrss-device-authorization") != "Bearer $expectedDeviceToken")) {
                    return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(401).message("fixture")
                        .body("""{"error":"missing_device_authorization"}""".toResponseBody()).build()
                }
                val result=if(formatFloor && request.method!="GET" && (path.endsWith("/records") || path.endsWith("/reserve") || path.endsWith("/complete") || path.contains("/uploads/")) && request.header("x-watchrss-r48-write-v1")!="1"){code=426;JSONObject().put("error","cloud_format_upgrade_required")}else if(!omitGeneration&&isCloudContentWrite(request.method,path)&&request.header("x-watchrss-content-generation")!=generation){code=409;JSONObject().put("error","cloud_content_rebuild_required")}else when {
                    v3Snapshot != null && path.endsWith("/sync/v3/status") -> JSONObject()
                        .put("libraryId", after).put("migrationState", "v3_ready").put("headSeq", "1")
                        .put("activeKeyVersion", 1).put("writable", false)
                    v3Snapshot != null && path.endsWith("/sync/v3/bootstrap") -> JSONObject()
                        .put("libraryId", after).put("snapshotSeq", "1").put("entities", v3Snapshot).put("hasMore", false)
                    v3Snapshot != null && path.endsWith("/sync/v3/updates") -> JSONObject()
                        .put("libraryId", after).put("nextAfter", "1").put("ops", JSONArray()).put("hasMore", false)
                    path.endsWith("/bootstrap") -> {
                        if (failBootstrap) throw java.io.IOException("fixture bootstrap crash")
                        val status = releaseBootstrapStatus
                        if (status == null) bootstrap() else {
                            code = status
                            JSONObject().put("error", "device_session_expired")
                        }
                    }
                    path.endsWith("/ack") -> { if(failAck)throw java.io.IOException("fixture crash after apply before receipt");JSONObject() }
                    path.endsWith("/format-capabilities") -> JSONObject().put("protocol","watchrss-content-evolution").put("version",1)
                        .put("phaseA",JSONObject().put("cloudFormatR48ReadV1",true).put("cloudFormatR48WriteV1",r48WriteEnabled)).put("phaseB",JSONObject().put("cloudFormatMigrationR48V1",migrationEnabled))
                    path.endsWith("/devices/register") -> {
                        val publicKey = body.getString("publicKeySpki")
                        if (!revoked && registeredPublicKey != publicKey) {
                            code = 409
                            JSONObject().put("error", "device_key_conflict")
                        } else {
                            if (offerRecovery) {
                                restoredAttestation = if (revoked) null else body.optString("attestation").takeIf(String::isNotBlank)
                                registeredAfterRevocation++
                            }
                            registeredPublicKey = publicKey
                            revoked = false
                            JSONObject()
                        }
                    }
                    path.endsWith("/revoke") -> { revoked = true; JSONObject() }
                    path.endsWith("/key-envelopes") -> JSONObject()
                    path.endsWith("/records") && request.method=="GET" -> {

                        val cursor=request.url.queryParameter("after")!!;afterQueries+=cursor
                        onRecordsGet?.also { onRecordsGet=null;it() }
                        if(mutateDuringPull&&!mutatedDuringPull){mutatedDuringPull=true;runBlocking{repository.setRssSourcePinned("http://127.0.0.1/rss",true)}}
                        val remaining=recordRows.values.filter{it.getString("revision").toLong()>cursor.toLong()}.sortedBy{it.getString("revision").toLong()}
                        val page=remaining.take(50)
                        JSONObject().put("formatVersion",1).put("items",JSONArray(page)).put("cursor",page.lastOrNull()?.getString("revision") ?: revision.toString()).put("headRevision",revision.toString()).put("hasMore",remaining.size>page.size)
                            .put("contentGeneration",generation).put("contentEmpty",ready.isEmpty()&&recordRows.isEmpty())
                    }
                    path.endsWith("/records") -> {
                        if(!omitGeneration)assertEquals(generation,request.header("x-watchrss-content-generation"))
                        val items=body.getJSONArray("items");val result=JSONArray()
                        for(i in 0 until items.length()) {val item=items.getJSONObject(i);val id=item.getString("recordId");assertEquals(recordRows[id]?.getString("revision")?:"0",item.getString("expectedRevision"));recordRows[id]=JSONObject(item.toString()).put("revision",(++revision).toString());result.put(JSONObject().put("recordId",id).put("revision",revision.toString()));recordsPosted++}
                        JSONObject().put("items",result)
                    }
                    path.endsWith("/heads") -> JSONObject().put("heads",JSONArray(ready)).put("nextOffset",JSONObject.NULL).put("contentGeneration",generation).put("contentEmpty",ready.isEmpty()&&recordRows.isEmpty())
                    request.method=="GET" && path.contains("/cloud/snapshots/") -> {
                        val plan=plans.single{it.getString("snapshotId")==path.substringAfterLast('/')}
                        val head=JSONObject(ready.single{it.getString("id")==plan.getString("snapshotId")}.toString())
                        head.put("manifestSignedUrl","$backend/r48-fixture-blob/"+head.getString("manifestSha256"))
                        val chunks=JSONArray()
                        if(request.url.queryParameter("manifestOnly")!="true")for(i in 0 until plan.getJSONArray("chunks").length()) {
                            val c=plan.getJSONArray("chunks").getJSONObject(i)
                            chunks.put(JSONObject(c.toString()).put("signedUrl","$backend/r48-fixture-blob/"+c.getString("sha256")))
                        }
                        JSONObject().put("snapshot",head).put("chunks",chunks)
                    }
                    path.endsWith("/reserve") && rejectReserve -> {reserveAttempts++;code=503;JSONObject().put("error","temporary_unavailable")}
                    path.endsWith("/reserve") -> {
                        reserveAttempts++
                        assertEquals(3,body.getInt("contentLayout"));if(!omitGeneration)assertEquals(generation,request.header("x-watchrss-content-generation"));assertTrue(body.getLong("deviceSequence")>sequence)
                        sequence=body.getLong("deviceSequence");plans+=body
                        val missing=JSONArray();latestObjectIds.clear()
                        fun add(kind:String,sha:String,size:Long) {
                            if(deduplicateStoredChunks && sha in r48Blobs)return
                            val id=UUID.randomUUID().toString();val target=JSONObject().put("kind",kind).put("sha256",sha).put("sizeBytes",size).put("objectPath","owner/$id").put("reservationId",id).put("uploadUrl","$backend/functions/v1/cloud/uploads/$id").put("transport","epoch-proxy").put("uploadMethod","PUT")
                            objects[id]=target;latestObjectIds+=id;missing.put(target)
                        }
                        add("manifest",body.getJSONObject("manifest").getString("sha256"),body.getJSONObject("manifest").getLong("sizeBytes"))
                        val chunks=body.getJSONArray("chunks");for(i in 0 until chunks.length()){val c=chunks.getJSONObject(i);add("chunk",c.getString("sha256"),c.getLong("sizeBytes"))}
                        JSONObject().put("snapshotId",body.getString("snapshotId")).put("reservedBytes",100).put("missingObjects",missing)
                    }
                    path.endsWith("/refresh") -> {
                        if(!omitGeneration)assertEquals(generation,request.header("x-watchrss-content-generation"))
                        val id=path.split('/').dropLast(1).last()
                        if(shouldFail("expired")){failed=true;code=400;JSONObject().put("error","reservation_expired")}
                        else JSONObject(objects.getValue(id).toString()).put("alreadyUploaded",id in uploaded)
                    }
                    request.method=="PUT" -> {
                        putCount++
                        if(shouldFail("put")) {failed=true;generation=before;recordRows.clear();revision=0;objects.clear();uploaded.clear();code=409;JSONObject().put("error","cloud_content_rebuild_required")}
                        else if(request.header("x-watchrss-content-generation")!=generation){code=409;JSONObject().put("error","cloud_content_rebuild_required")}
                        else {
                            val id=path.substringAfterLast('/');val bytes=buffer.readByteArray();val target=objects.getValue(id)
                            assertEquals(target.getLong("sizeBytes"),bytes.size.toLong());assertEquals(target.getString("sha256"),CloudSnapshotCodec.sha256(bytes));uploaded+=id;r48Blobs[target.getString("sha256")]=bytes
                            if(mutateDuringUpload&&!mutatedDuringUpload){mutatedDuringUpload=true;runBlocking{repository.setRssSourcePinned("http://127.0.0.1/rss",true)}}
                            JSONObject()
                        }
                    }
                    path.endsWith("/complete") -> {
                        if(!omitGeneration)assertEquals(generation,request.header("x-watchrss-content-generation"))
                        if(shouldFail("complete")){failed=true;code=404;JSONObject().put("error","snapshot_not_found")}
                        else {
                            val plan=plans.last();assertEquals(plan.getString("snapshotId"),body.getString("snapshotId"));assertTrue(latestObjectIds.all{it in uploaded})
                            onComplete?.also { onComplete=null;runBlocking { it() } }
                            completed++;ready.removeAll { it.getString("sourceDeviceId")=="phone" };ready+=JSONObject().put("id",plan.getString("snapshotId")).put("sourceDeviceId","phone").put("deviceSequence",sequence).put("keyVersion",plan.getInt("keyVersion"))
                                .put("manifestSha256",plan.getJSONObject("manifest").getString("sha256")).put("manifestSizeBytes",plan.getJSONObject("manifest").getLong("sizeBytes")).put("parentHeads",JSONObject()).put("observedHeads",JSONObject()).put("contentLayout",3)
                            JSONObject()
                        }
                    }
                    else -> error("unexpected route $path")
                }
                if(omitGeneration)result.remove("contentGeneration")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture").body(result.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }.build())
        lateinit var service:PhoneCloudSyncService
        val recordStore get()=(PhoneCloudSyncService::class.java.getDeclaredField("recordStore").apply{isAccessible=true}.get(service) as PhoneCloudRecordStore)
        fun bootstrap()=JSONObject().put("libraryEpoch",bootstrapEpoch).put("contentGeneration",generation).put("contentEmpty",initialEmpty&&ready.isEmpty()&&recordRows.isEmpty())
            .put("member",JSONObject().put("active",true).put("writable",true).put("readable",true).put("quotaBytes",1000000).put("usedBytes",if(completed>0)777 else 0).put("reservedBytes",if(completed>0)0 else 100))
            .put("keyVersionFloor",0).put("keyCommitments",JSONArray(
                (if (offerRecovery) listOf(1) else keys.keyVersions(accountSession.userId)).map { version ->
                    val material = if (offerRecovery) key else requireNotNull(keys.getAccountKey(accountSession.userId,version))
                    JSONObject().put("keyVersion",version).put("commitment",CloudProtocolV2.commitment(material,accountSession.userId,epoch,version))
                }))
            .put("keyEnvelopes",JSONArray().apply {
                if (offerRecovery) put(CloudKeyEnvelopeCodec.createRecoveryEnvelope(key,accountSession.userId,1,recoveryEntropy)
                    .wireJson().put("recipientType","recovery").put("id","recovery-fixture"))
            })
            .put("devices", JSONArray().put(JSONObject().put("deviceId","phone").put("platform","phone")
                .put("publicKeySpki",registeredPublicKey).put("keyVersion",1).put("lastSequence",sequence).apply {
                    if (revoked) put("revokedAt","2026-01-01T00:00:00Z")
                    restoredAttestation?.let { put("attestationKeyVersion",1).put("attestation",it) }
                }))
            .apply {
                if (announceReset) {
                    put("cloudResetAt","2026-01-01T00:00:00Z")
                    put("syncV2ResetScope",JSONObject().put("repoId","12".repeat(16)).put("libraryEpoch","2").put("contentGeneration","1"))
                }
            }
        suspend fun initialize() {
            sessionStore.save(accountSession)
            state.bindScope(env.backendBaseUrl,accountSession.userId);state.ownerUserId=accountSession.userId;state.libraryEpoch=epoch
            state.observeContentGeneration(before,false){};state.markApplied("old-phone",900,true);state.markUploaded("stale",mapOf("old-phone" to "gone"),true);state.lastSnapshotPublishedAt=System.currentTimeMillis()
            val oldId="11111111-1111-4111-8111-111111111119";cache.storePendingManifest(client.scopeId(accountSession),oldId,byteArrayOf(1),emptyList())
            val manager=context.getSystemService(ConnectivityManager::class.java)
            val shadow=Shadows.shadowOf(manager)
            shadow.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,ConnectivityManager.TYPE_WIFI,0,true,true))
            val caps=NetworkCapabilities();Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            shadow.setNetworkCapabilities(manager.activeNetwork,caps)
            service=PhoneCloudSyncService(context,account,backup,repository,NoteRepository(db.noteDao(),"phone"),"phone",client,keyManager=keys,settings=state,cache=cache,migrationPreferences=CloudMigrationPreferences(null,migrationPreferences))
            val owner=client.scopeId(accountSession)
            recordStore.advance(owner,"900");recordStore.save(owner,"stale-cas","900","stale-hash")
            recordStore.saveRawEnvelope(owner,"stale-cas","{}")
            recordStore.quarantine(owner,QuarantinedCloudRecord("old-quarantine","900",9,"missing_key","{}"))
            repository.mergeRssSourcesFromSync(listOf(PhoneRssSourceEntity("http://127.0.0.1/rss","phone","Local source","",null,null,10,10,0,false,false,0)))
        }
        fun close(){scope.cancel();if(::service.isInitialized) (PhoneCloudSyncService::class.java.getDeclaredField("recordStore").apply{isAccessible=true}.get(service) as PhoneCloudRecordStore).close();db.close();cacheDir.deleteRecursively();bookDir.deleteRecursively()}
    }
    private suspend fun fixture(stage:String?=null,always:Boolean=false)=Fixture(failStage=stage,alwaysFail=always).also{fixtures+=it;it.initialize()}
    @After fun close(){fixtures.forEach{it.close()};java.security.Security.removeProvider("cloud-r45-fixture")}
    @Test fun resetReadyLogoutClearsScopeAndAllowsSameAccountRecovery() = runBlocking {
        val f = fixture()
        val scope = seedResetAuthorization(f)
        f.state.completeResetSync(scope, epoch)
        f.requireDeviceAuthorization = true
        f.appAccess.save(f.authorization)

        assertTrue(f.coordinator.logout())
        assertEquals(listOf(
            "/functions/v1/cloud/bootstrap",
            "/functions/v1/cloud/devices/phone/revoke",
            "/functions/v1/account/phone-authorizations/challenge",
            "/functions/v1/account/phone-authorizations/release",
            "/functions/v1/account/logout"
        ), f.requestPaths)
        assertTrue(f.revoked)
        assertNull(f.coordinator.deviceAccessToken)
        assertNull(f.account.session.value)
        assertResetAuthorizationCleared(f, scope)

        f.account.saveCompletedLogin(LoginProgress("fixture", 1, listOf("sms"), true,
            session.copy(accessToken = "relogin-session")))
        f.phoneReleased = false
        f.appAccess.save(f.authorization.copy(deviceAccessToken = "relogin-device-token"))
        f.expectedDeviceToken = "relogin-device-token"
        // AndroidKeyStore generates a new pair when the cloud alias is next used.
        FixtureKeyStore.replacementCloudPair = java.security.KeyPairGenerator.getInstance("EC")
            .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertFalse(f.service.hasLocalAccountKey())
        recoverAfterCleanup(f)
        assertNotEquals(f.publicKey, f.registeredPublicKey)
    }

    @Test fun rejectedDeviceTokenDoesNotRefreshOrPreventLocalLogout() = runBlocking {
        val f = fixture()
        val scope = seedResetAuthorization(f)
        f.requireDeviceAuthorization = true
        f.appAccess.save(f.authorization)
        f.releaseBootstrapStatus = 403

        withTimeout(5_000) { assertTrue(f.coordinator.logout()) }
        assertEquals(0, f.refreshAttempts)
        assertFalse(f.revoked)
        assertNull(f.coordinator.deviceAccessToken)
        assertNull(f.account.session.value)
        assertResetAuthorizationCleared(f, scope)
    }

    @Test fun offlineCloudReleaseDoesNotPreventLocalLogout() = runBlocking {
        val f = fixture()
        val scope = seedResetAuthorization(f)
        f.requireDeviceAuthorization = true
        f.appAccess.save(f.authorization)
        f.failBootstrap = true

        assertTrue(f.coordinator.logout())
        assertFalse(f.revoked)
        assertNull(f.coordinator.deviceAccessToken)
        assertNull(f.account.session.value)
        assertResetAuthorizationCleared(f, scope)
    }

    @Test fun slowCloudRevokeCancelsTheHttpCallAndCompletesLocalLogout() = runBlocking {
        MockWebServer().use { server ->
            val cancelled = ConcurrentLinkedQueue<String>()
            val f = networkLogoutFixture(server, cancelled)
            val scope = seedResetAuthorization(f)
            val bootstrap = "/functions/v1/cloud/bootstrap"
            val revoke = "/functions/v1/cloud/devices/phone/revoke"
            f.networkPaths = setOf(bootstrap, revoke)
            server.enqueue(MockResponse().setBody(f.bootstrap().toString()))
            // Every byte arrives before the read timeout. The error body takes about 13 seconds.
            server.enqueue(slowLogoutResponse(503, "x".repeat(130)))

            val started = System.nanoTime()
            assertTrue(f.coordinator.logout())
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

            assertTrue("local logout took ${elapsed}ms", elapsed < 10_000)
            assertEquals(listOf(revoke), cancelled.toList())
            assertEquals(listOf(bootstrap, revoke, "/functions/v1/account/phone-authorizations/challenge",
                "/functions/v1/account/phone-authorizations/release", "/functions/v1/account/logout"), f.requestPaths)
            assertEquals("Bearer ${f.authorization.deviceAccessToken}",
                server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("x-watchrss-device-authorization"))
            assertEquals(revoke, server.takeRequest(1, TimeUnit.SECONDS)?.path)
            assertNull(f.appAccess.load())
            assertNull(f.coordinator.deviceAccessToken)
            assertNull(f.account.session.value)
            assertResetAuthorizationCleared(f, scope)
        }
    }

    @Test fun slowAccountReleaseAndLogoutCancelHttpCallsAndQueueRemoteCleanup() = runBlocking {
        MockWebServer().use { server ->
            val cancelled = ConcurrentLinkedQueue<String>()
            val f = networkLogoutFixture(server, cancelled)
            val scope = seedResetAuthorization(f)
            val release = "/functions/v1/account/phone-authorizations/release"
            val logout = "/functions/v1/account/logout"
            f.networkPaths = setOf(release, logout)
            // MockWebServer also throttles reading the signed POST. Allow that short request
            // through quickly while keeping each response body in flight past the deadline.
            val padding = "x".repeat(8_000)
            server.enqueue(slowLogoutResponse(200, """{"released":true,"padding":"$padding"}""", 128))
            server.enqueue(slowLogoutResponse(503, padding, 128))

            val released = f.coordinator.logout()

            assertEquals(listOf(release, logout), cancelled.toList())
            assertFalse(released)
            assertEquals(release, server.takeRequest(1, TimeUnit.SECONDS)?.path)
            assertEquals(logout, server.takeRequest(1, TimeUnit.SECONDS)?.path)
            assertTrue(f.revoked)
            assertEquals(f.identity.deviceId to f.authorization.releaseGrant, f.appAccess.pendingRelease())
            assertEquals(session.userId, f.sessionStore.pendingRevocation()?.userId)
            assertNull(f.appAccess.load())
            assertNull(f.coordinator.deviceAccessToken)
            assertNull(f.account.session.value)
            assertResetAuthorizationCleared(f, scope)
        }
    }

    private fun slowLogoutResponse(code: Int, body: String, bytesPerPeriod: Long = 1): MockResponse =
        MockResponse().setResponseCode(code).setBody(body).throttleBody(bytesPerPeriod, 100, TimeUnit.MILLISECONDS)

    private suspend fun networkLogoutFixture(
        server: MockWebServer,
        cancelled: ConcurrentLinkedQueue<String>
    ): Fixture {
        val http = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.add(call.request().url.encodedPath)
                }
            }).build()
        return Fixture(backend = server.url("/").toString().trimEnd('/'), http = http).also {
            fixtures += it
            it.initialize()
            it.requireDeviceAuthorization = true
            it.appAccess.save(it.authorization)
        }
    }

    @Test fun resetBootstrapRevocationClearsScopeAndAllowsRecovery() = runBlocking {
        val f = fixture()
        val scope = seedResetAuthorization(f)
        f.revoked = true
        f.announceReset = true
        assertTrue(runCatching { f.service.loadBootstrap() }.exceptionOrNull() is CloudTrustException)
        assertResetAuthorizationCleared(f, scope)
        assertEquals(CloudSyncPhase.NEEDS_RECOVERY, f.service.state.value.phase)
        assertNotNull(f.service.loadBootstrap().syncV2ResetScope)

        // The transport fixture below exercises recovery and a complete legacy sync round.
        f.announceReset = false
        recoverAfterCleanup(f)
    }

    @Test fun firstAppliedResetRoundConsumesReadyAndAccountSwitchClearsAppliedEpoch() = runBlocking {
        val f = fixture()
        val scope = seedResetAuthorization(f)
        f.state.completeResetSync(scope, before)
        assertEquals(epoch, f.state.resetReady(scope))
        f.state.completeResetSync(scope, epoch)
        assertNull(f.state.resetReady(scope))
        assertEquals(epoch, f.state.appliedResetEpoch)
        f.account.saveCompletedLogin(LoginProgress("fixture", 1, listOf("sms"), true, session.copy(userId="other")))
        assertResetAuthorizationCleared(f, scope)
    }

    private fun seedResetAuthorization(f: Fixture): String {
        val scope = f.client.scopeId(session)
        f.state.setResetReady(scope, epoch)
        f.keys.archiveCloudResetKeys(session.userId, before)
        f.context.getSharedPreferences("watchrss_tus_uploads", Context.MODE_PRIVATE)
            .edit().putString("$scope:fixture", "https://test.invalid/upload").commit()
        return scope
    }

    private fun assertResetAuthorizationCleared(f: Fixture, scope: String) {
        assertNull(f.state.resetReady(scope))
        assertNull(f.state.appliedResetEpoch)
        assertNull(f.state.libraryEpoch)
        assertFalse(f.keys.hasAccountKey(session.userId))
        assertTrue(f.keys.syncV2Read(session.userId, "cloud-reset-keys/$before") == null)
        assertNull(f.cache.loadPendingManifest(scope))
        assertEquals("0", f.recordStore.cursor(scope))
        assertFalse(f.context.getSharedPreferences("watchrss_tus_uploads", Context.MODE_PRIVATE).contains("$scope:fixture"))
        assertTrue(FixtureKeyStore.deleted > 0)
    }

    private suspend fun recoverAfterCleanup(f: Fixture) {
        val wasRevoked = f.revoked
        f.offerRecovery = true
        f.service.recoverWithEntropy(f.recoveryEntropy.copyOf())
        assertTrue(f.service.hasLocalAccountKey())
        assertFalse(f.revoked)
        assertEquals(if (wasRevoked) 2 else 1, f.registeredAfterRevocation)
        assertTrue(f.service.syncNow(manual = true).completed)
        assertTrue(f.completed > 0)
    }

    private suspend fun assertDeviceSessionFailureKeepsCloudScope(code:String, refreshed:Boolean) {
        val f=fixture();f.recordStore.close()
        var requests=0;var refreshes=0
        val headers=mutableListOf<String?>()
        val client=PhoneCloudClient(f.env,deviceAccessToken={if(refreshed&&refreshes>0)"fresh-test-device-token"else"stale-test-device-token"},
            http=OkHttpClient.Builder().addInterceptor { chain ->
                requests++;headers+=chain.request().header("x-watchrss-device-authorization")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("fixture")
                    .body(JSONObject().put("error",code).toString().toResponseBody("application/json".toMediaType())).build()
            }.build(),refreshDeviceSession={_,_->refreshes++;refreshed})
        f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,notes(f),"phone",client,
            keyManager=f.keys,settings=f.state,cache=f.cache)
        val owner=client.scopeId(session)
        assertTrue(f.keys.hasAccountKey(session.userId));assertEquals(epoch,f.state.libraryEpoch)
        assertEquals("900",f.recordStore.cursor(owner))
        val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
        assertTrue(error is CloudDeviceSessionRefreshException)
        val canRefresh=isRefreshableCloudDeviceSessionError(code)
        assertEquals(if(canRefresh&&refreshed)2 else 1,requests);assertEquals(if(canRefresh)1 else 0,refreshes)
        if(canRefresh&&refreshed)assertEquals(listOf("Bearer stale-test-device-token","Bearer fresh-test-device-token"),headers)
        assertTrue("failed device-session refresh is not proof of a cloud epoch reset",f.keys.hasAccountKey(session.userId))
        assertArrayEquals(key,f.keys.getAccountKey(session.userId))
        assertEquals(epoch,f.state.libraryEpoch);assertEquals(900,f.state.appliedSequence("old-phone",true))
        assertEquals("900",f.recordStore.cursor(owner));assertEquals(0,f.completed)
        assertEquals(CloudSyncPhase.NEEDS_RECOVERY,f.service.state.value.phase)
        val presentation=cloudDashboardPresentation(true,true,false,f.service.state.value.phase,CloudMemberState("free",true,true,true,1000,0,0,30,null,null))
        assertEquals("验证设备身份",presentation.actionLabel);assertFalse(presentation.status.contains("未授权"))
    }
    @Test fun staleDeviceSessionRefreshFailureMustKeepAccountKeyAndCloudState()=runBlocking {
        assertDeviceSessionFailureKeepsCloudScope("device_session_revoked",false)
    }
    @Test fun secondDeviceSessionRotationAfterRefreshMustKeepKeyAndNeverLoop()=runBlocking {
        assertDeviceSessionFailureKeepsCloudScope("device_session_revoked",true)
        assertDeviceSessionFailureKeepsCloudScope("device_session_expired",true)
    }
    @Test fun invalidDeviceSessionMustPreserveKeysWithoutReclaimingOrPublishing()=runBlocking {
        assertDeviceSessionFailureKeepsCloudScope("device_session_invalid",false)
    }
    @Test fun explicitDeviceRevocationOrMismatchStillInvalidatesCloudAuthorization()=runBlocking {
        for(code in listOf("device_revoked","device_mismatch")) {
            val f=fixture();f.recordStore.close();var refreshes=0
            val client=PhoneCloudClient(f.env,deviceAccessToken={"revoked-test-token"},http=OkHttpClient.Builder().addInterceptor{chain->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("fixture")
                    .body(JSONObject().put("error",code).toString().toResponseBody("application/json".toMediaType())).build()
            }.build(),refreshDeviceSession={_,_->refreshes++;true})
            f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,notes(f),"phone",client,keyManager=f.keys,settings=f.state,cache=f.cache)
            assertTrue(runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()is CloudDeviceAuthorizationException)
            assertEquals(0,refreshes);assertFalse(f.keys.hasAccountKey(session.userId));assertNull(f.state.libraryEpoch)
            assertEquals("0",f.recordStore.cursor(client.scopeId(session)));assertEquals(0,f.completed)
        }
    }
    @Test fun ordinaryNetworkFailureBeforeBootstrapKeepsExistingCloudScope()=runBlocking {
        val f=fixture();f.failBootstrap=true
        assertTrue(runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()is java.io.IOException)
        assertArrayEquals(key,f.keys.getAccountKey(session.userId));assertEquals(epoch,f.state.libraryEpoch)
        assertEquals(900,f.state.appliedSequence("old-phone",true));assertEquals("900",f.recordStore.cursor(f.client.scopeId(session)))
    }
    @Test fun reviewAssetOnlyRemoteHydrationMustPublishNewLocalBytes()=runBlocking {
        val f=fixture(); val repo=notes(f)
        val imageFile=java.io.File(f.context.filesDir,"notes/assets/review-hydrate.png")
        imageFile.delete()
        val local=repo.save("asset-only","Asset only","![photo](assets/review-hydrate.png)")
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        val seq=f.repository.getLibrarySyncCursor(null).localMaxSeq
        seedNotesHead(f,"watch",NoteCloudStateCodec.encode(listOf(local)),assetZip("review-hydrate.png","new image"))
        f.service.syncNow(manual=true)
        assertEquals("new image",imageFile.readText())
        assertEquals(seq,f.repository.getLibrarySyncCursor(null).localMaxSeq)
        assertNotNull(f.state.cycleCheckpoint())
        f.backup.cloudWork.reset()
        val result=f.service.syncNow(manual=true)
        assertTrue("newly hydrated local assets must be published to the phone's own head",result.snapshotUploaded)
        val ownZip=MarkdownNoteArchive.read(completedNotesObjects(f).getValue("notes-assets.zip"))
        assertEquals("new image",ownZip.single{it.path=="notes/assets/review-hydrate.png"}.bytes.toString(Charsets.UTF_8))
        assertTrue("hydration must run the ZIP producer",f.backup.cloudWork.notesZips>0)
    }


    @Test fun reviewInventoryInvalidationDuringIdleProbeMustSurviveCompletion()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        f.onRecordsGet={f.service.setRssInventoryMode("http://127.0.0.1/rss",CloudRssInventoryMode.ALL)}
        f.backup.cloudWork.reset();f.service.syncNow(manual=true)
        assertEquals(CloudRssInventoryMode.ALL,f.service.rssInventoryMode("http://127.0.0.1/rss"))
        assertEquals(0,f.backup.cloudWork.fingerprints)
        assertNull("inventory invalidation during the probe must survive the idle completion",f.state.cycleCheckpoint())
    }

    @Test fun reviewInventoryInvalidationDuringPublishMustSurviveCompletion()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        notes(f).save("mode-race","Race","edit")
        f.onComplete={f.service.setRssInventoryMode("http://127.0.0.1/rss",CloudRssInventoryMode.ALL)}
        f.service.syncNow(manual=true)
        assertNull("settings invalidation during publication must survive completion",f.state.cycleCheckpoint())
    }

    @Test fun reviewAnyInvalidationDuringIdleAndPublishCannotBeAcknowledgedByCompletion()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        f.onRecordsGet={f.state.invalidateCycleCheckpoint()}
        f.service.syncNow(manual=true);assertNull(f.state.cycleCheckpoint())
        f.service.syncNow(manual=true);assertNotNull(f.state.cycleCheckpoint())
        notes(f).save("generic-race","Race","edit")
        f.onComplete={f.state.invalidateCycleCheckpoint()}
        f.service.syncNow(manual=true);assertNull(f.state.cycleCheckpoint())
    }

    @Test fun reviewFileOnlyReaderHydrationRebuildsThePrivateArchiveWithoutRoomEdits()=runBlocking {
        val f=fixture();val bytes="hydrated font".toByteArray();val hash=CloudSnapshotCodec.sha256(bytes);val name="review-font.ttf"
        f.reader.resourceStore.targetFontFile(name).delete()
        f.db.readerPresetDao().upsertFont(com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity("review-font",hash,"font","font",name,"font/ttf",bytes.size.toLong(),1,"{}",1,"phone",false))
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        val seq=f.repository.getLibrarySyncCursor(null).localMaxSeq
        val response=JSONObject().put("data",java.util.Base64.getEncoder().encodeToString(bytes)).put("chunkSha256",hash).put("chunkIndex",0).put("chunkCount",1)
        assertTrue(com.lightningstudio.watchrss.phone.connection.bluetooth.ReaderPresetSyncPayload.applyPulledChunk(response,
            com.lightningstudio.watchrss.phone.connection.bluetooth.ResourceDescriptor("font",name,hash,bytes.size.toLong()),f.reader))
        assertEquals(seq,f.repository.getLibrarySyncCursor(null).localMaxSeq)
        f.backup.cloudWork.reset()
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertTrue("private file hydration must rebuild the archive",f.backup.cloudWork.exports>0)
        val archive=completedNotesObjects(f).getValue("private-library.wrss")
        var found:ByteArray?=null
        java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
            while(true) {val entry=zip.nextEntry ?: break;if(entry.name=="reader/fonts/$hash.bin")found=zip.readBytes()}
        }
        assertArrayEquals(bytes,found)
    }

    @Test fun witnessCrashAfterLatePrivateWriteReexportsInsteadOfCarryingAnIncompleteOwnHead()=runBlocking {
        val f=fixture()
        val early="early font".toByteArray();val late="late font".toByteArray()
        suspend fun metadata(name:String,bytes:ByteArray) {
            f.reader.resourceStore.targetFontFile(name).delete()
            f.db.readerPresetDao().upsertFont(com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity(name,CloudSnapshotCodec.sha256(bytes),name,name,name,"font/ttf",bytes.size.toLong(),1,"{}",1,"phone",false))
        }
        fun install(name:String,bytes:ByteArray) {
            val hash=CloudSnapshotCodec.sha256(bytes)
            assertTrue(com.lightningstudio.watchrss.phone.connection.bluetooth.ReaderPresetSyncPayload.applyPulledChunk(
                JSONObject().put("data",java.util.Base64.getEncoder().encodeToString(bytes)).put("chunkSha256",hash).put("chunkIndex",0).put("chunkCount",1),
                com.lightningstudio.watchrss.phone.connection.bluetooth.ResourceDescriptor("font",name,hash,bytes.size.toLong()),f.reader))
        }
        metadata("early-window.ttf",early);metadata("late-window.ttf",late)
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        install("early-window.ttf",early)
        val witness=com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness
        val token=witness.revision(f.context.filesDir)
        f.onComplete={install("late-window.ttf",late);assertEquals(token,witness.revision(f.context.filesDir))}
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertNull("late installation cannot be consumed by the earlier export",f.state.cycleCheckpoint())
        witness.forgetProcessForTest(f.context.filesDir)
        assertEquals(token,witness.revision(f.context.filesDir))
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val archive=completedNotesObjects(f).getValue("private-library.wrss")
        var restored:ByteArray?=null
        java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
            while(true) {val entry=zip.nextEntry ?: break;if(entry.name=="reader/fonts/${CloudSnapshotCodec.sha256(late)}.bin")restored=zip.readBytes()}
        }
        assertArrayEquals(late,restored)
        assertNotNull(f.state.cycleCheckpoint())
    }

    @Test fun reviewR2OtherBackendReceiptCannotConsumeLateBytesForThisBackend()=runBlocking {
        val f=fixture()
        val early="early font".toByteArray();val late="late font".toByteArray()
        suspend fun metadata(name:String,bytes:ByteArray) {
            f.reader.resourceStore.targetFontFile(name).delete()
            f.db.readerPresetDao().upsertFont(com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity(name,CloudSnapshotCodec.sha256(bytes),name,name,name,"font/ttf",bytes.size.toLong(),1,"{}",1,"phone",false))
        }
        fun install(name:String,bytes:ByteArray) {
            val hash=CloudSnapshotCodec.sha256(bytes)
            assertTrue(com.lightningstudio.watchrss.phone.connection.bluetooth.ReaderPresetSyncPayload.applyPulledChunk(
                JSONObject().put("data",java.util.Base64.getEncoder().encodeToString(bytes)).put("chunkSha256",hash).put("chunkIndex",0).put("chunkCount",1),
                com.lightningstudio.watchrss.phone.connection.bluetooth.ResourceDescriptor("font",name,hash,bytes.size.toLong()),f.reader))
        }
        metadata("review-r2-early.ttf",early);metadata("review-r2-late.ttf",late)
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        install("review-r2-early.ttf",early)
        val witness=com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness
        val token=witness.revision(f.context.filesDir)
        f.onComplete={install("review-r2-late.ttf",late);assertEquals(token,witness.revision(f.context.filesDir))}
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertNull(f.state.cycleCheckpoint())
        assertTrue(witness.privateFilesPending(f.context.filesDir))
        val g=Fixture(backend="https://other.invalid").also{fixtures+=it;it.initialize()}
        g.recordStore.close()
        g.service=PhoneCloudSyncService(f.context,g.account,f.backup,f.repository,notes(f),"phone",g.client,keyManager=g.keys,settings=g.state,cache=g.cache,
            migrationPreferences=CloudMigrationPreferences(null,g.migrationPreferences))
        assertNotEquals(f.client.scopeId(session),g.client.scopeId(session))
        assertTrue(g.service.syncNow(manual=true).snapshotUploaded)
        g.service.syncNow(manual=true)
        assertNotNull(g.state.cycleCheckpoint())
        assertFalse(witness.privateFilesPending(f.context.filesDir))
        f.backup.cloudWork.reset()
        val result=f.service.syncNow(manual=true)
        repeat(2){f.service.syncNow(manual=true)}
        val archive=completedNotesObjects(f).getValue("private-library.wrss")
        var lateFound=false
        java.util.zip.ZipInputStream(archive.inputStream()).use {zip ->
            while(true){val entry=zip.nextEntry ?: break;if(entry.name=="reader/fonts/${CloudSnapshotCodec.sha256(late)}.bin")lateFound=true}
        }
        println("REVIEW_R2_TWO_SCOPES republished=${result.snapshotUploaded} lateFound=$lateFound archiveExports=${f.backup.cloudWork.exports} checkpoint=${f.state.cycleCheckpoint()!=null}")
        assertTrue("the original backend must publish bytes installed after its older archive",lateFound)
    }
    @Test fun reviewR2OtherAccountReceiptCannotConsumeLateBytesForThisAccount()=runBlocking {
        val f=fixture()
        val early="early font".toByteArray();val late="late font".toByteArray()
        suspend fun metadata(name:String,bytes:ByteArray) {
            f.reader.resourceStore.targetFontFile(name).delete()
            f.db.readerPresetDao().upsertFont(com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity(name,CloudSnapshotCodec.sha256(bytes),name,name,name,"font/ttf",bytes.size.toLong(),1,"{}",1,"phone",false))
        }
        fun install(name:String,bytes:ByteArray) {
            val hash=CloudSnapshotCodec.sha256(bytes)
            assertTrue(com.lightningstudio.watchrss.phone.connection.bluetooth.ReaderPresetSyncPayload.applyPulledChunk(
                JSONObject().put("data",java.util.Base64.getEncoder().encodeToString(bytes)).put("chunkSha256",hash).put("chunkIndex",0).put("chunkCount",1),
                com.lightningstudio.watchrss.phone.connection.bluetooth.ResourceDescriptor("font",name,hash,bytes.size.toLong()),f.reader))
        }
        metadata("review-r2-early.ttf",early);metadata("review-r2-late.ttf",late)
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        install("review-r2-early.ttf",early)
        val witness=com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness
        val token=witness.revision(f.context.filesDir)
        f.onComplete={install("review-r2-late.ttf",late);assertEquals(token,witness.revision(f.context.filesDir))}
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertNull(f.state.cycleCheckpoint())
        assertTrue(witness.privateFilesPending(f.context.filesDir))
        f.service.discardSessionCloudState(session) // same clearing callback used on account switch
        val g=Fixture(accountSession=session.copy(userId="other-owner")).also{fixtures+=it;it.initialize()}
        g.recordStore.close()
        g.service=PhoneCloudSyncService(f.context,g.account,f.backup,f.repository,notes(f),"phone",g.client,keyManager=g.keys,settings=g.state,cache=g.cache,
            migrationPreferences=CloudMigrationPreferences(null,g.migrationPreferences))
        assertNotEquals(f.client.scopeId(session),g.client.scopeId(g.accountSession))
        assertTrue(g.service.syncNow(manual=true).snapshotUploaded)
        g.service.syncNow(manual=true)
        assertNotNull(g.state.cycleCheckpoint())
        assertFalse(witness.privateFilesPending(f.context.filesDir))
        f.keys.saveVerifiedKeys(session.userId,mapOf(1 to key)) // restored authorization on return
        f.backup.cloudWork.reset()
        val result=f.service.syncNow(manual=true)
        repeat(2){f.service.syncNow(manual=true)}
        val archive=completedNotesObjects(f).getValue("private-library.wrss")
        var lateFound=false
        java.util.zip.ZipInputStream(archive.inputStream()).use {zip ->
            while(true){val entry=zip.nextEntry ?: break;if(entry.name=="reader/fonts/${CloudSnapshotCodec.sha256(late)}.bin")lateFound=true}
        }
        println("REVIEW_R2_TWO_ACCOUNTS republished=${result.snapshotUploaded} lateFound=$lateFound archiveExports=${f.backup.cloudWork.exports} checkpoint=${f.state.cycleCheckpoint()!=null}")
        assertTrue("the original account must publish bytes installed after its older archive",lateFound)
    }

    private fun restartFix4(f:Fixture):WatchRssBackupService {
        f.recordStore.close()
        com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.forgetProcessForTest(f.context.filesDir)
        val backup=WatchRssBackupService(f.context,f.db,f.repository,f.reader,"phone")
        val settings=PhoneCloudStateStore(f.statePreferences)
        f.service=PhoneCloudSyncService(f.context,f.account,backup,f.repository,notes(f),"phone",f.client,keyManager=f.keys,settings=settings,cache=f.cache,
            migrationPreferences=CloudMigrationPreferences(null,f.migrationPreferences))
        return backup
    }
    @Test fun fix4RestartWithoutFileWritesNotePublishDoesZeroPrivateExports()=runBlocking {
        val f=fixture();val rng=java.util.Random(4844)
        f.db.phoneArticleDao().upsertAll((0 until 2000).map { i ->
            val text=java.util.Base64.getEncoder().encodeToString(ByteArray(2048).also(rng::nextBytes))
            PhoneArticleEntity("fix4-$i","phone","https://fixture.invalid/fix4/$i","Title $i","Site","",null,text,null,CloudSnapshotCodec.sha256(text.toByteArray()),1,10,true,10,i.toLong(),null,null,false,0,0,false,0,0,false,0)
        })
        val ids=com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
        val source=ids.txtNovelSourceUrl("fix4-book")
        f.db.phoneRssSourceDao().upsert(PhoneRssSourceEntity(source,"phone","Book","",null,null,1,10,1,false,false,0))
        f.db.phoneArticleDao().upsertAll((0..1).map {i->val text="Chapter $i "+"book text ".repeat(20000);PhoneArticleEntity("fix4-chapter-$i","phone",ids.txtNovelChapterUrl("fix4-book",i,"hash"),"Chapter $i","Book","",null,text,null,CloudSnapshotCodec.sha256(text.toByteArray()),1,10,false,0,0,source,"Book",false,0,0,false,0,0,false,0)})
        notes(f).save("fix4-note","Note","before")
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint());assertEquals(1,f.books.availableBooks().size)
        val backup=restartFix4(f)
        notes(f).save("fix4-note","Note","after process death")
        backup.cloudWork.reset();f.requestPaths.clear()
        val start=System.nanoTime();val result=f.service.syncNow(manual=true);val wall=(System.nanoTime()-start)/1_000_000.0
        println("FIX4_CLOSED_RESTART "+backup.cloudWork.json().put("wallMs",wall).put("articles",2000).put("books",1))
        assertTrue(result.snapshotUploaded)
        assertEquals("closed scoped file window must survive process death",0,backup.cloudWork.exports)
        assertEquals(1,f.requestPaths.count{it.endsWith("/records")}) // PUBLISH, not a full restore pass
        assertEquals("after process death",NoteCloudStateCodec.decode(completedNotesObjects(f).getValue("notes-state.json")).single().markdown)
    }
    @Test fun fix4RestartAfterFileWriteStillRebuildsPrivateArchive()=runBlocking {
        val f=fixture();val bytes="file installed after process death".toByteArray();val hash=CloudSnapshotCodec.sha256(bytes);val name="fix4-late.ttf"
        f.reader.resourceStore.targetFontFile(name).delete()
        f.db.readerPresetDao().upsertFont(com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity(name,hash,name,name,name,"font/ttf",bytes.size.toLong(),1,"{}",1,"phone",false))
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertTrue(com.lightningstudio.watchrss.phone.connection.bluetooth.ReaderPresetSyncPayload.applyPulledChunk(
            JSONObject().put("data",java.util.Base64.getEncoder().encodeToString(bytes)).put("chunkSha256",hash).put("chunkIndex",0).put("chunkCount",1),
            com.lightningstudio.watchrss.phone.connection.bluetooth.ResourceDescriptor("font",name,hash,bytes.size.toLong()),f.reader))
        val backup=restartFix4(f)
        backup.cloudWork.reset();val start=System.nanoTime()
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        println("FIX4_OPEN_RESTART "+backup.cloudWork.json().put("wallMs",(System.nanoTime()-start)/1_000_000.0))
        assertTrue("a new file token must require a private export",backup.cloudWork.exports>0)
        var found:ByteArray?=null
        java.util.zip.ZipInputStream(completedNotesObjects(f).getValue("private-library.wrss").inputStream()).use { zip ->
            while(true){val entry=zip.nextEntry ?: break;if(entry.name=="reader/fonts/$hash.bin")found=zip.readBytes()}
        }
        assertArrayEquals(bytes,found)
    }

    @Test fun fix4ClosedWindowSurvivesCycleInvalidationAndRestartIntoFullPass()=runBlocking {
        val f=fixture();val bytes="closed resource".toByteArray();val hash=CloudSnapshotCodec.sha256(bytes);val name="fix4-closed.ttf"
        f.reader.resourceStore.targetFontFile(name).delete()
        f.db.readerPresetDao().upsertFont(com.lightningstudio.watchrss.phone.data.reader.ReaderFontAssetEntity(name,hash,name,name,name,"font/ttf",bytes.size.toLong(),1,"{}",1,"phone",false))
        assertTrue(com.lightningstudio.watchrss.phone.connection.bluetooth.ReaderPresetSyncPayload.applyPulledChunk(
            JSONObject().put("data",java.util.Base64.getEncoder().encodeToString(bytes)).put("chunkSha256",hash).put("chunkIndex",0).put("chunkCount",1),
            com.lightningstudio.watchrss.phone.connection.bluetooth.ResourceDescriptor("font",name,hash,bytes.size.toLong()),f.reader))
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        val closed=requireNotNull(f.state.closedPrivateArchive())
        assertNotEquals("0",closed.token)
        f.state.invalidateCycleCheckpoint()
        assertNull(f.state.cycleCheckpoint());assertEquals(closed,f.state.closedPrivateArchive())
        val backup=restartFix4(f)
        notes(f).save("fix4-full-note","Note","force full without new files")
        backup.cloudWork.reset();f.requestPaths.clear()
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(0,backup.cloudWork.exports)
        assertTrue("missing cycle receipt still takes FULL",f.requestPaths.count{it.endsWith("/records")}>1)
        assertNotNull(f.state.closedPrivateArchive())
    }

    @Test fun syncSkipIdleRealSizeLibraryDoesZeroProducerWork()=runBlocking {
        val f=fixture();val rng=java.util.Random(4811)
        f.db.phoneArticleDao().upsertAll((0 until 2000).map { i ->
            val text=java.util.Base64.getEncoder().encodeToString(ByteArray(2048).also(rng::nextBytes))
            PhoneArticleEntity("idle-$i","phone","https://fixture.invalid/$i","Title $i","Site","",null,text,null,CloudSnapshotCodec.sha256(text.toByteArray()),1,10,true,10,i.toLong(),null,null,false,0,0,false,0,0,false,0)
        })
        repeat(20) { notes(f).save("idle-note-$it","Note $it","note text ".repeat(500)) }
        f.service.syncNow(manual=true)
        f.service.syncNow(manual=true) // drain the records created by our own publication
        val measurements=JSONArray()
        repeat(3) {
            f.backup.cloudWork.reset();f.requestPaths.clear()
            val cpu=Class.forName("java.lang.management.ManagementFactory").getMethod("getOperatingSystemMXBean").invoke(null)
            val cpuMethod=Class.forName("com.sun.management.OperatingSystemMXBean").getMethod("getProcessCpuTime")
            val cpuStart=cpuMethod.invoke(cpu) as Long;val start=System.nanoTime()
            val result=f.service.syncNow(manual=true)
            val wall=(System.nanoTime()-start)/1_000_000.0
            measurements.put(f.backup.cloudWork.json().put("wallMs",wall).put("cpuMs",((cpuMethod.invoke(cpu) as Long)-cpuStart)/1_000_000.0)
                .put("bootstrap",f.requestPaths.count{it.endsWith("/bootstrap")}).put("heads",f.requestPaths.count{it.endsWith("/heads")}))
            assertFalse(result.snapshotUploaded)
        }
        println("SYNCSKIP_IDLE_MEASUREMENT "+JSONObject().put("articles",2000).put("bodyBytes",2000*2732).put("notes",20).put("measurements",measurements))
        assertEquals("idle exports",0,f.backup.cloudWork.exports)
        assertEquals("idle fingerprints",0,f.backup.cloudWork.fingerprints)
        assertEquals("idle ZIPs",0,f.backup.cloudWork.notesZips)
        assertEquals("idle record hashing",0,f.backup.cloudWork.recordHashes)
        assertEquals(1,f.requestPaths.count{it.endsWith("/bootstrap")})
        assertEquals(1,f.requestPaths.count{it.endsWith("/heads")})
    }

    @Test fun syncSkipNotesAndAssetsAdvanceCloudChangeSequence()=runBlocking {
        val f=fixture() // production onOpen hooks must count edits before the first sync too
        fun sequence()=f.backup.cloudChangeSequence()
        var seq=sequence()
        val repo=notes(f);repo.save("counter-note","Counter","first")
        assertTrue("note save must advance cloud change sequence",sequence()>seq);seq=sequence()
        repo.setPinned("counter-note",true);assertTrue(sequence()>seq);seq=sequence()
        repo.move("counter-note","folder");assertTrue(sequence()>seq);seq=sequence()
        repo.delete("counter-note");assertTrue(sequence()>seq);seq=sequence()
        repo.registerAsset(com.lightningstudio.watchrss.phone.data.note.NoteAssetEntity("asset","counter-note","a".repeat(64),"a.txt","text/plain",1,"asset.txt",true,1,false,0))
        assertTrue("asset insertion must advance cloud change sequence",sequence()>seq)
    }

    @Test fun syncSkipRestartReusesDurableReceiptAndForeignManifestMemoAvoidsReauthentication()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        seedNotesHead(f,"watch",archive=null)
        f.service.syncNow(manual=true) // apply-only authenticates the new immutable head
        f.backup.cloudWork.reset()
        notes(f).save("memo-local","Memo","local edit")
        f.service.syncNow(manual=true)
        assertEquals("unchanged own and foreign manifests must be memoized",0,f.backup.cloudWork.manifestDecrypts)
        f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        val seq=f.repository.getLibrarySyncCursor(null).localMaxSeq
        f.recordStore.close()
        val restartedBackup=WatchRssBackupService(f.context,f.db,f.repository,f.reader,"phone")
        f.service=PhoneCloudSyncService(f.context,f.account,restartedBackup,f.repository,notes(f),"phone",f.client,keyManager=f.keys,settings=f.state,cache=f.cache,
            migrationPreferences=CloudMigrationPreferences(null,f.migrationPreferences))
        f.requestPaths.clear();f.service.syncNow(manual=true)
        assertEquals(seq,f.repository.getLibrarySyncCursor(null).localMaxSeq)
        assertEquals(0,restartedBackup.cloudWork.fingerprints);assertEquals(0,restartedBackup.cloudWork.recordHashes)
        assertEquals(1,f.requestPaths.count{it.endsWith("/bootstrap")})
    }

    @Test fun syncSkipLocalNoteEditPublishesWithoutPullingUnchangedSnapshots()=runBlocking {
        val f=fixture();notes(f).save("local-edit","Local","before")
        f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        notes(f).save("local-edit","Local","after")
        f.backup.cloudWork.reset();f.requestPaths.clear()
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertTrue(f.backup.cloudWork.fingerprints>0)
        assertTrue(f.backup.cloudWork.recordHashes>0)
        assertEquals(1,f.requestPaths.count{it.endsWith("/records")})
        val restored=NoteCloudStateCodec.decode(completedNotesObjects(f).getValue("notes-state.json"))
        assertEquals("after",restored.single().markdown)
    }

    @Test fun syncSkipCrashAfterApplyBeforeReceiptForcesFullNextCycle()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        seedNotesHead(f,"watch",archive=null);f.failAck=true
        assertTrue(runCatching{f.service.syncNow(manual=true)}.exceptionOrNull() is java.io.IOException)
        assertEquals(1,f.state.appliedSequence("watch",true))
        assertNull(f.state.cycleCheckpoint())
        f.failAck=false;f.backup.cloudWork.reset()
        f.service.syncNow(manual=true)
        assertTrue("crash must force the producer path",f.backup.cloudWork.fingerprints>0)
        assertNotNull(f.state.cycleCheckpoint())
    }

    @Test fun syncSkipBootstrapFailureAlsoInvalidatesThePreviousReceipt()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint());f.failBootstrap=true
        assertTrue(runCatching{f.service.syncNow(manual=true)}.isFailure)
        assertNull(f.state.cycleCheckpoint());f.failBootstrap=false;f.backup.cloudWork.reset()
        f.service.syncNow(manual=true);assertTrue(f.backup.cloudWork.fingerprints>0)
    }

    @Test fun syncSkipPendingOwnershipMigrationAndPublicationIntentForceFullPath()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        assertNotNull(f.state.cycleCheckpoint())
        f.state.ownershipUpgradeAttemptAt=1;f.backup.cloudWork.reset();f.service.syncNow(manual=true)
        assertTrue(f.backup.cloudWork.fingerprints>0)
        assertNotNull(f.state.cycleCheckpoint())
        val plan=JSONObject().put("userId",session.userId).put("installationId","phone").put("libraryEpoch",epoch).put("contentGeneration",f.generation)
        val migration=CloudMigrationPreferences(null,f.migrationPreferences)
        migration.save(f.client.scopeId(session),"pending",JSONObject().put("plan",plan).put("state","running"))
        f.backup.cloudWork.reset();f.service.syncNow(manual=true)
        assertTrue(f.backup.cloudWork.fingerprints>0);assertNull(f.state.cycleCheckpoint())
        migration.save(f.client.scopeId(session),"pending",JSONObject().put("plan",plan).put("state","accepted").put("publicationIntent",JSONObject()))
        f.backup.cloudWork.reset();f.service.syncNow(manual=true)
        assertTrue(f.backup.cloudWork.fingerprints>0);assertNull(f.state.cycleCheckpoint())
    }

    @Test fun syncSkipSchemaChangeAndCursorGapForceFullPath()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        f.db.openHelper.writableDatabase.execSQL("ALTER TABLE notes ADD COLUMN futureColumn TEXT")
        f.backup.cloudWork.reset();f.service.syncNow(manual=true)
        assertTrue(f.backup.cloudWork.fingerprints>0)
        assertNotNull(f.state.cycleCheckpoint())
        f.recordStore.resetCursor(f.client.scopeId(session))
        f.backup.cloudWork.reset();f.service.syncNow(manual=true)
        assertTrue(f.backup.cloudWork.fingerprints>0)
    }

    @Test fun syncSkipRemoteOnlyAppliesWithoutExportOrFingerprint()=runBlocking {
        val f=fixture();f.service.syncNow(manual=true);f.service.syncNow(manual=true)
        seedNotesHead(f,"watch",archive=null)
        f.backup.cloudWork.reset()
        assertEquals(1,f.service.syncNow(manual=true).snapshotsApplied)
        assertEquals(0,f.backup.cloudWork.exports);assertEquals(0,f.backup.cloudWork.fingerprints)
        assertEquals(0,f.backup.cloudWork.notesZips);assertEquals(0,f.backup.cloudWork.recordHashes)
    }

    @Test
    @org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
    fun legacyMultiMegabyteRowCloudSyncOwnerClearAndLogoutUseSafeReads()=runBlocking {
        val f=fixture()
        val row=PhoneArticleEntity(articleId="legacy-large",sourceDeviceId="watch",url="https://fixture.invalid/591",title="large",siteName="fixture",excerpt="body",
            contentHtml="<p>"+"h".repeat(2_135_000)+"</p>",contentText="t".repeat(2_123_000),imageUrl=null,contentHash="large-hash",importedAt=1,updatedAt=10,
            independentSaved=true,independentChangedAt=10,independentSortOrder=10,rssSourceUrl=null,rssSourceTitle=null,
            favoriteSaved=true,favoriteChangedAt=10,favoriteSortOrder=10,watchLaterSaved=false,watchLaterChangedAt=0,watchLaterSortOrder=0,deleted=false,deletedAt=0)
        f.db.phoneArticleDao().upsert(row)
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase)
        assertEquals(row.contentHtml,f.repository.getArticle(row.articleId)!!.contentHtml)
        assertEquals(row.contentText,f.repository.getArticle(row.articleId)!!.contentText)
        f.service.resolveLibraryOwner(merge=false)
        assertTrue(f.db.phoneArticleDao().getAllIds().isEmpty())
        f.db.phoneArticleDao().upsert(row)
        f.sessionStore.save(session.copy(expiresAtMillis=1))
        f.account.logout()
        assertNull(f.account.session.value)
        assertEquals(row.contentHtml,f.repository.getArticle(row.articleId)!!.contentHtml)
        assertEquals(row.contentText,f.repository.getArticle(row.articleId)!!.contentText)
    }
    @Test fun cloudRebuildPreservesEditorPreferenceUntilOwnerReplacement() = runBlocking {
        val f = fixture()
        val notes = notes(f)
        val saved = notes.save("editor-note", "Title", "legacy\r\nbody\r\n", editorSourceMode = true)

        assertTrue(f.service.syncNow(manual = true).snapshotUploaded)
        assertEquals(saved, f.db.noteDao().note(saved.noteId))
        assertEquals(true, notes.editorSourceMode(saved.noteId))

        f.service.resolveLibraryOwner(merge = false)
        assertNull(f.db.noteDao().note(saved.noteId))
        assertNull(notes.editorSourceMode(saved.noteId))
    }

    @Test fun clearedServerRebuildsRealRecordsAndEncryptedSnapshotWithoutLosingIdentityOrLocalLibrary()=runBlocking {
        val f=fixture();val result=f.service.syncNow(manual=true);assertTrue(result.snapshotUploaded);assertEquals(1,f.completed);assertTrue(f.recordsPosted>0)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase);assertEquals(777,f.service.state.value.member!!.usedBytes);assertEquals(0,f.service.state.value.member!!.reservedBytes)
        assertEquals(after,f.state.contentGeneration);assertEquals(epoch,f.state.libraryEpoch);assertEquals(0,f.state.appliedSequence("old-phone",true));assertEquals(listOf("0"),f.afterQueries.distinct())
        assertEquals(session,f.account.session.value);assertArrayEquals(key,f.keys.getAccountKey(session.userId,1));assertEquals(f.publicKey,f.keys.devicePublicKeySpki(session.userId,"phone"));assertEquals(1,f.db.phoneRssSourceDao().getAllForSync().size)
        assertNull(f.cache.loadPendingManifest(f.client.scopeId(session)));assertEquals(0,FixtureKeyStore.deleted)
        assertNull(f.recordStore.record(f.client.scopeId(session),"stale-cas"));assertNull(f.recordStore.rawEnvelope(f.client.scopeId(session),"stale-cas"));assertTrue(f.recordStore.quarantined(f.client.scopeId(session)).isEmpty())
    }
    @Test fun clearedCloudRepushesAnR44BookPackageWithoutChangingLocalFingerprintOrChapterBytes()=runBlocking {
        val f=fixture();val ids=com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
        val source=ids.txtNovelSourceUrl("r45-book")
        f.db.phoneRssSourceDao().upsert(PhoneRssSourceEntity(source,"phone","Full book","",null,null,1,10,1,false,false,0))
        f.db.phoneArticleDao().upsertAll((0..1).map {i-> val text="Chapter body $i";PhoneArticleEntity("chapter-$i","phone",ids.txtNovelChapterUrl("r45-book",i,"hash"),"Chapter $i","Book","",null,text,null,CloudSnapshotCodec.sha256(text.toByteArray()),1,10,false,0,0,source,"Book",false,0,0,false,0,0,false,0)})
        val original=f.books.availableBooks().single();val bytes=original.second.readBytes();val fingerprint=original.first.getString("fingerprint")
        f.service.syncNow()
        val current=f.books.availableBooks().single();assertEquals(fingerprint,current.first.getString("fingerprint"));assertArrayEquals(bytes,current.second.readBytes());assertEquals(2,f.db.phoneArticleDao().getAllForSync().size)
        val records=f.recordRows.values.map { PhoneCloudRecordCodec.decrypt(key,session.userId,it.getString("recordId"),it.getJSONObject("envelope")) }
        assertEquals(1,records.count{it.first=="book"});assertEquals(0,records.count{it.first=="article"})
        val snapshotId=f.plans.single().getString("snapshotId");val codec=CloudSnapshotCodec()
        val manifest=codec.decryptManifest(key,snapshotId,f.cache.loadManifest(f.client.scopeId(session),snapshotId)!!)
        val archive=codec.restoreObjects(key,manifest){f.cache.loadChunk(f.client.scopeId(session),it)!!}.getValue("private-library.wrss")
        val backup=WatchRssBackupArchive.read(java.io.ByteArrayInputStream(archive));assertEquals(1,backup.bookPackages.size);assertArrayEquals(bytes,backup.bookPackages.single().file.readBytes());backup.bookPackages.forEach{it.file.delete()}
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase);assertEquals(1,f.completed);assertEquals(0,FixtureKeyStore.deleted)
    }
    @Test fun changesAlreadyIncludedInPublicationDoNotLeaveTheCompletedPassBusy()=runBlocking {
        val f=fixture();f.mutateDuringPull=true
        val start=f.repository.getLibrarySyncCursor(null).localMaxSeq
        f.service.syncNow()
        assertTrue(f.repository.getLibrarySyncCursor(null).localMaxSeq>start)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase);assertEquals(1,f.completed)
        assertTrue(androidx.work.WorkManager.getInstance(f.context).getWorkInfosForUniqueWork("watchrss-cloud-follow-up").get(5,java.util.concurrent.TimeUnit.SECONDS).none{!it.state.isFinished})
    }
    @Test fun userChangeDuringUploadQueuesFollowUpAndTheStableNextPassFinishesWithoutAnotherSnapshot()=runBlocking {
        val f=fixture();f.mutateDuringUpload=true
        f.service.syncNow();assertEquals(CloudSyncPhase.IDLE,f.service.state.value.phase)
        assertTrue(androidx.work.WorkManager.getInstance(f.context).getWorkInfosForUniqueWork("watchrss-cloud-follow-up").get(5,java.util.concurrent.TimeUnit.SECONDS).any{!it.state.isFinished})
        val second=f.service.syncNow(manual=true);assertFalse(second.snapshotUploaded);assertEquals(1,f.plans.size);assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase)
    }
    @Test fun legacyFormatFloorPreservesPendingRecordsKeysAndArchiveWithoutHaltingBootstrap()=runBlocking {
        val f=fixture();f.formatFloor=true
        val pending=f.cache.loadPendingManifest(f.client.scopeId(session))!!
        val result=runCatching{f.service.syncNow(manual=true)}
        assertTrue(result.exceptionOrNull() is CloudHttpException)
        assertNull(f.service.state.value.errorCode)
        assertEquals("旧同步通道已关闭，请等待可用的 Sync v2 服务",f.service.state.value.message)
        assertFalse(f.service.formatStatus.value.upgradeRequired)
        assertEquals(0,f.state.formatUpgradeRequiredVersion)
        assertTrue(f.db.phoneRssSourceDao().getAllForSync().isNotEmpty())
        assertTrue(f.keys.hasAccountKey(session.userId));assertEquals(session.userId,f.account.session.value!!.userId)
        // The fixture includes an obsolete-generation cache, legitimately cleared by R45. Create a
        // current-generation pending archive. The next authenticated bootstrap is still allowed.
        f.cache.storePendingManifest(f.client.scopeId(session),pending.first,pending.second,emptyList())
        val requests=f.httpRequests
        assertTrue(runCatching{f.service.syncNow()}.exceptionOrNull() is CloudHttpException);assertTrue(f.httpRequests>requests)
        assertEquals(0,f.state.formatUpgradeRequiredVersion)
        assertArrayEquals(pending.second,f.cache.loadPendingManifest(f.client.scopeId(session))!!.second)
    }
    @Test fun localReadOnlyArticleDoesNotHaltLaterBackgroundReadsAndNeverPublishesADowngrade()=runBlocking {
        val f=fixture()
        val input=JSONObject(ArticleProvenanceFixtures.resource("vectors.json").toString(Charsets.UTF_8)).getJSONArray("mergeCases").getJSONObject(0).getJSONArray("inputs").getJSONObject(0)
        f.backup.applyCloudRecord("article",ArticleProvenanceValue(ArticleRegisterProvenance.decode(input.toString().toByteArray())))
        f.repository.updateArticleReadingProgress("synthetic-article",.5f)
        val first=runCatching{f.service.syncNow(manual=true)}
        assertTrue(first.exceptionOrNull() is CloudFormatUpgradeRequired)
        assertEquals(0,f.completed);assertEquals(0,f.state.formatUpgradeRequiredVersion)
        assertEquals("该资料格式暂不受支持，本机资料已保留",f.service.state.value.message)
        val requests=f.httpRequests
        val second=runCatching{f.service.syncNow()}
        assertTrue(second.exceptionOrNull() is CloudFormatUpgradeRequired);assertTrue(f.httpRequests>requests)
        assertEquals(1,f.backup.articleProvenancePendingCount());assertEquals(0,f.completed)
        assertTrue(f.keys.hasAccountKey(session.userId))
    }
    @Test fun bleSavedRssOriginalRepairPublishesInsteadOfCarryingEmptyArchiveAndThenNoops()=runBlocking {
        for(writeOverlay in listOf(false,true)) {
            val f=fixture();f.deduplicateStoredChunks=true
            val empty=PhoneArticleEntity("empty-rss","phone","https://synthetic.invalid/entry","RSS title","Site","",null,"",null,
                "placeholder-version",1,10,false,0,0,"https://synthetic.invalid/rss","RSS",true,10,10,false,0,0,false,0,
                readingProgress=.6f,readingPositionBytes=60,readingPositionChangedAt=9,isRead=true)
            f.db.phoneArticleDao().upsert(empty)
            f.service.syncNow(manual=true)
            val initial=f.plans.last().getString("snapshotId")
            val old=CloudSnapshotCodec().decryptManifest(key,initial,f.cache.loadManifest(f.client.scopeId(session),initial)!!)
            val before=f.backup.privateCloudFingerprint()
            if(writeOverlay) {
                f.r48WriteEnabled=true;f.recordStore.close()
                f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,NoteRepository(f.db.noteDao(),"phone"),"phone",f.client,
                    keyManager=f.keys,settings=f.state,cache=f.cache,formatWritePolicy=CloudFormatWritePolicy(true,false))
            }
            val full=empty.copy(contentText="Full watch original\n".repeat(1000),contentHtml="<p>Full original HTML</p>",contentHash="real-original",sourceDeviceId="watch")
            val m=com.lightningstudio.watchrss.phone.connection.bluetooth.ArticleSyncBody.metadataFor(full)
            val payload=com.lightningstudio.watchrss.phone.connection.bluetooth.ArticleSyncBody.payloadForRequest(full,
                com.lightningstudio.watchrss.phone.connection.bluetooth.ArticleBodyRequest(full.articleId,m.bodyHash,m.chunkHashes.indices.toList()),m)
            assertEquals(1,f.repository.mergeChunkedArticlesFromSync(listOf(payload)))
            assertNotEquals(before,f.backup.privateCloudFingerprint())
            assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
            val id=f.plans.last().getString("snapshotId")
            val current=CloudSnapshotCodec().decryptManifest(key,id,f.cache.loadManifest(f.client.scopeId(session),id)!!)
            assertNotEquals(old.settings.getString("privateBodyFingerprintV2"),current.settings.getString("privateBodyFingerprintV2"))
            val objects=CloudSnapshotCodec().restoreObjects(key,current){f.cache.loadChunk(f.client.scopeId(session),it)!!}
            val name=if(writeOverlay)CloudPrivateOverlay.articleName(full.articleId) else "private-library.wrss"
            val restored=WatchRssBackupArchive.read(java.io.ByteArrayInputStream(objects.getValue(name))).articles.single()
            assertEquals(full.contentText,restored.contentText);assertEquals(full.contentHtml,restored.contentHtml)
            val completed=f.completed;val puts=f.putCount
            assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
            assertEquals(completed,f.completed);assertEquals(puts,f.putCount)
            assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase)
        }
    }

    @Test fun r48OverlayArticleEditAndDeleteDoNotUploadTheLegacyLibraryAndNoopDoesNotRepublish()=runBlocking {
        val f=fixture();f.deduplicateStoredChunks=true
        fun article(i:Int):PhoneArticleEntity {val text="Private original $i 中文 HTML";return PhoneArticleEntity("overlay-$i","phone","https://synthetic.invalid/$i","Title $i","Site","",null,text,"<p>$text</p>",CloudSnapshotCodec.sha256(text.toByteArray()),1,10,true,10,i.toLong(),null,null,false,0,0,false,0,0,false,0)}
        f.db.phoneArticleDao().upsertAll((0 until 24).map(::article))
        f.service.syncNow();val first=f.plans.last();val originalId=first.getString("snapshotId")
        val old=CloudSnapshotCodec().decryptManifest(key,originalId,f.cache.loadManifest(f.client.scopeId(session),originalId)!!)
        val backing=old.objects.single{it.name=="private-library.wrss"}.toRawString()
        f.r48WriteEnabled=true
        f.recordStore.close()
        f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,NoteRepository(f.db.noteDao(),"phone"),"phone",f.client,keyManager=f.keys,settings=f.state,cache=f.cache,formatWritePolicy=CloudFormatWritePolicy(true,false))
        val changed=article(1).copy(contentText="Edited body",contentHtml="<p>Edited &amp; original</p>",contentHash=CloudSnapshotCodec.sha256("Edited body".toByteArray()),updatedAt=20)
        f.db.phoneArticleDao().upsert(changed)
        f.db.phoneArticleDao().upsert(article(2).copy(deleted=true,deletedAt=30,updatedAt=30))
        val result=f.service.syncNow(manual=true);assertTrue(result.snapshotUploaded)
        val id=f.plans.last().getString("snapshotId");val manifest=CloudSnapshotCodec().decryptManifest(key,id,f.cache.loadManifest(f.client.scopeId(session),id)!!)
        assertEquals(backing,manifest.objects.single{it.name=="private-library.wrss"}.toRawString())
        assertEquals(1,manifest.objects.count{it.name.startsWith("private/articles/")})
        val restored=CloudSnapshotCodec().restoreObjects(key,manifest){f.cache.loadChunk(f.client.scopeId(session),it)!!}
        val index=CloudPrivateOverlay.decode(restored.getValue(CloudPrivateOverlay.NAME))
        assertNull(index.single{it.id=="overlay-2"}.objectName)
        val restoredEdit=CloudPrivateOverlayArchive.validate(restored.getValue(CloudPrivateOverlay.articleName("overlay-1")),"overlay-1").articles.single()
        assertEquals(changed.contentHtml,restoredEdit.contentHtml)
        assertTrue(result.uploadedBytes<old.objects.single{it.name=="private-library.wrss"}.originalBytes)
        val complete=f.completed;val puts=f.putCount
        assertFalse(f.service.syncNow().snapshotUploaded);assertEquals(complete,f.completed);assertEquals(puts,f.putCount)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase)
    }

    @Test fun r48ColdManualRestoreConsumesOverlayWithWriteGateOffAndDoesNotResurrectBackingDeletion()=runBlocking {
        val f=fixture();val vector=JSONObject(requireNotNull(javaClass.getResource("/r48-write-v1/mixed-manifest.json")).readText())
        val overlay=CloudPrivateOverlay.decode(vector.getString("overlayUtf8").toByteArray())
        val edited=java.util.Base64.getDecoder().decode(vector.getString("editedArchiveBase64"))
        val source=CloudSnapshotCodec().create(key,1,"phone",1,listOf(CloudLogicalObject("private-library.wrss",java.util.Base64.getDecoder().decode(vector.getString("legacyArchiveBase64")),false),CloudLogicalObject(CloudPrivateOverlay.NAME,CloudPrivateOverlay.encode(overlay),false),CloudLogicalObject(CloudPrivateOverlay.articleName("article-edit"),edited,false)),privateOverlay=true)
        source.newCiphertextChunks.forEach{(hash,bytes)->f.r48Blobs[hash]=bytes}
        f.r48Blobs[CloudSnapshotCodec.sha256(source.encryptedManifest)]=source.encryptedManifest
        f.plans+=JSONObject().put("snapshotId",source.manifest.snapshotId).put("chunks",JSONArray(source.manifest.allChunks.map{JSONObject().put("sha256",it.ciphertextSha256).put("sizeBytes",it.ciphertextBytes)}))
        f.sequence=1;f.ready+=JSONObject().put("id",source.manifest.snapshotId).put("sourceDeviceId","phone").put("deviceSequence",1).put("keyVersion",1).put("manifestSha256",CloudSnapshotCodec.sha256(source.encryptedManifest)).put("manifestSizeBytes",source.encryptedManifest.size).put("parentHeads",JSONObject()).put("observedHeads",JSONObject()).put("contentLayout",3)
        val preview=f.service.inspectSnapshot(source.manifest.snapshotId);assertEquals(2,preview.privateArticleCount)
        f.service.restoreSnapshot(source.manifest.snapshotId)
        val rows=f.db.phoneArticleDao().getAllForSync()
        assertEquals(2,rows.size);assertTrue(rows.none{it.articleId=="article-delete"})
        assertEquals(vector.getJSONObject("expected").getString("editedHtmlUtf8"),rows.single{it.articleId=="article-edit"}.contentHtml)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase);assertFalse(f.r48WriteEnabled)
    }

    @Test fun r48MissingLocalOriginalCannotBecomeAnOverlayTombstone()=runBlocking {
        val f=fixture();val text="Original body"
        val row=PhoneArticleEntity("missing-original","phone","https://synthetic.invalid/missing","Original","Site","",null,text,"<p>Original</p>",CloudSnapshotCodec.sha256(text.toByteArray()),1,10,true,10,0,null,null,false,0,0,false,0,0,false,0)
        f.db.phoneArticleDao().upsert(row)
        val backing=f.backup.createCloudPrivateArchive()
        f.db.phoneArticleDao().upsert(row.copy(contentText="",contentHtml=null))
        val error=runCatching{f.backup.createPrivateOverlayExport(backing,emptyList(),emptyMap())}.exceptionOrNull()
        assertTrue(error is CloudFormatUpgradeRequired)
        assertEquals("overlay_original_missing",(error as CloudFormatUpgradeRequired).reason)
        assertFalse(f.db.phoneArticleDao().getById(row.articleId)!!.deleted)
    }

    private suspend fun runR48Budget(write:Boolean) {
        val f=fixture();f.deduplicateStoredChunks=true
        val rng=java.util.Random(4801)
        fun article(i:Int):PhoneArticleEntity {
            val text=java.util.Base64.getEncoder().encodeToString(ByteArray(2048).also(rng::nextBytes))
            return PhoneArticleEntity("budget-$i","phone","https://synthetic.invalid/budget/$i","Budget $i","Site","",null,text,"<p>$text</p>",CloudSnapshotCodec.sha256(text.toByteArray()),1,10,true,10,i.toLong(),null,null,false,0,0,false,0,0,false,0)
        }
        f.db.phoneArticleDao().upsertAll((0 until 2000).map(::article))
        val source=com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.txtNovelSourceUrl("r48-budget")
        f.db.phoneRssSourceDao().upsert(PhoneRssSourceEntity(source,"phone","Budget book","",null,null,1,10,1,false,false,0))
        f.db.phoneArticleDao().upsertAll((0..1).map{i->val text="Book chapter $i";PhoneArticleEntity("budget-chapter-$i","phone",com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.txtNovelChapterUrl("r48-budget",i,"hash"),"Chapter $i","Book","",null,text,null,CloudSnapshotCodec.sha256(text.toByteArray()),1,10,false,0,0,source,"Book",false,0,0,false,0,0,false,0)})
        f.service.syncNow(manual=true)
        fun latest():CloudSnapshotManifest {val id=f.plans.last().getString("snapshotId");return CloudSnapshotCodec().decryptManifest(key,id,f.cache.loadManifest(f.client.scopeId(session),id)!!)}
        val base=latest();val backing=base.objects.single{it.name=="private-library.wrss"};assertEquals(1,f.books.availableBooks().size)
        val bookBytes=f.books.availableBooks().single().second.readBytes()
        f.r48WriteEnabled=write;f.recordStore.close()
        f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,NoteRepository(f.db.noteDao(),"phone"),"phone",f.client,keyManager=f.keys,settings=f.state,cache=f.cache,formatWritePolicy=CloudFormatWritePolicy(write,false))
        val measurements=JSONArray()
        suspend fun measure(name:String,edit:suspend ()->Unit) {
            val old=latest();val requests=f.httpRequests;val bytes=f.requestBodyBytes;val start=System.nanoTime()
            edit();val result=f.service.syncNow(manual=true);val current=latest()
            if(write)assertEquals(backing.toRawString(),current.objects.single{it.name=="private-library.wrss"}.toRawString())
            assertArrayEquals(bookBytes,f.books.availableBooks().single().second.readBytes())
            val oldHashes=old.allChunks.map{it.ciphertextSha256}.toSet()
            val bodyBytes=current.objects.filter{it.name.startsWith("private/articles/")}.flatMap{it.chunks}.filter{it.ciphertextSha256 !in oldHashes}.sumOf{it.ciphertextBytes.toLong()}
            if(write && name in setOf("delete","favorite"))assertEquals(0,bodyBytes)
            if(write)assertTrue(result.uploadedBytes<backing.originalBytes/20)
            measurements.put(JSONObject().put("case",name).put("uploadedCiphertextBytes",result.uploadedBytes).put("newBodyCiphertextBytes",bodyBytes).put("requests",f.httpRequests-requests).put("requestBodyBytes",f.requestBodyBytes-bytes).put("objects",current.objects.size).put("elapsedMillis",(System.nanoTime()-start)/1_000_000))
        }
        measure("add"){f.db.phoneArticleDao().upsert(article(2000))}
        measure("edit"){val row=f.db.phoneArticleDao().getById("budget-1")!!;f.db.phoneArticleDao().upsert(row.copy(title="Edited original",contentText=row.contentText+"edited",contentHtml=row.contentHtml+"<!--edited-->",contentHash=CloudSnapshotCodec.sha256((row.contentText+"edited").toByteArray()),updatedAt=20))}
        measure("delete"){val row=f.db.phoneArticleDao().getById("budget-2")!!;f.db.phoneArticleDao().upsert(row.copy(deleted=true,deletedAt=30,updatedAt=30))}
        measure("favorite"){val row=f.db.phoneArticleDao().getById("budget-3")!!;f.db.phoneArticleDao().upsert(row.copy(favoriteSaved=true,favoriteChangedAt=40,updatedAt=40))}
        println("R48_PRODUCTION_BUDGET "+JSONObject().put("writer",if(write)"overlay"else"legacy").put("baselineArchiveBytes",backing.originalBytes).put("baselineCiphertextBytes",backing.chunks.sumOf{it.ciphertextBytes.toLong()}).put("articles",2000).put("books",1).put("measurements",measurements))
        val count=f.completed;assertFalse(f.service.syncNow(manual=true).snapshotUploaded);assertEquals(count,f.completed)
    }

    @Test fun r48TwoThousandArticlesAndBookBudgetUsesTheRealProducerForAddEditDeleteAndFavorite()=runBlocking {runR48Budget(true)}
    @Test fun r48LegacyTwoThousandArticlesControlMeasuresSameOperationsAndRequestCounts()=runBlocking {runR48Budget(false)}

    @Test fun r48CacheLossAndAddColumnDoNotReencryptOrDownloadUnchangedPrivateBody()=runBlocking {
        val f=fixture();assertTrue(f.service.syncNow().snapshotUploaded)
        val originalId=f.plans.single().getString("snapshotId");val original=f.cache.loadManifest(f.client.scopeId(session),originalId)!!
        val puts=f.putCount;val keyBefore=f.keys.getAccountKey(session.userId,1)
        f.cache.clear(f.client.scopeId(session))
        f.db.openHelper.writableDatabase.execSQL("ALTER TABLE phone_articles ADD COLUMN r48_test_optional TEXT")
        f.recordStore.close()
        f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,NoteRepository(f.db.noteDao(),"phone"),"phone",f.client,keyManager=f.keys,settings=f.state,cache=f.cache)
        val next=f.service.syncNow(manual=true)
        assertFalse(next.snapshotUploaded);assertEquals(0L,next.uploadedBytes);assertEquals(puts,f.putCount);assertEquals(1,f.completed)
        assertEquals(listOf(CloudSnapshotCodec.sha256(original)),f.r48BlobReads)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase);assertEquals(epoch,f.state.libraryEpoch);assertEquals(after,f.state.contentGeneration)
        assertArrayEquals(keyBefore,f.keys.getAccountKey(session.userId,1));assertEquals(0,FixtureKeyStore.deleted)
    }
    @Test fun r48ReadonlyManifestDoesNotInventAPendingEditUntilTheUserActuallyChangesContent()=runBlocking {
        val f=fixture();f.service.syncNow()
        val head=f.ready.single();val id=head.getString("id");val codec=CloudSnapshotCodec()
        val old=codec.decryptManifest(key,id,f.cache.loadManifest(f.client.scopeId(session),id)!!)
        val doc=CloudRawDocument.parse(old.toRawString()).patch(listOf("features"),"{\"roCompat\":[\"future.manifest.v1\"]}")
        val bytes=codec.encryptManifestBytes(key,id,doc.source.toByteArray(),ByteArray(16),ByteArray(12));val sha=CloudSnapshotCodec.sha256(bytes)
        head.put("manifestSha256",sha).put("manifestSizeBytes",bytes.size);f.r48Blobs[sha]=bytes
        f.cache.clear(f.client.scopeId(session))
        val unchanged=f.service.syncNow(manual=true)
        assertFalse(unchanged.snapshotUploaded);assertEquals(0,f.service.formatStatus.value.editPending);assertEquals(1,f.service.formatStatus.value.readOnly)
        NoteRepository(f.db.noteDao(),"phone").save(title="local draft",markdown="preserve local edit")
        try{f.service.syncNow(manual=true);fail("readonly manifest written")}catch(_:CloudFormatUpgradeRequired){}
        assertEquals(1,f.completed);assertEquals(1,f.service.formatStatus.value.editPending)
        assertEquals("preserve local edit",f.db.noteDao().allNotes().single().markdown);assertEquals(sha,head.getString("manifestSha256"))
    }
    @Test fun repeatedPlanExpiryStopsAfterOneRebuildAndSchedulesRetryWithoutTouchingLocalData()=runBlocking {
        val f=fixture("expired",true)
        try{f.service.syncNow();fail("unbounded rebuild")}catch(e:CloudHttpException){assertEquals("reservation_expired",cloudErrorCode(e))}
        assertEquals(2,f.plans.size);assertEquals(0,f.completed);assertEquals(CloudSyncPhase.IDLE,f.service.state.value.phase)
        assertEquals(1,f.db.phoneRssSourceDao().getAllForSync().size);assertEquals(session,f.account.session.value);assertArrayEquals(key,f.keys.getAccountKey(session.userId,1));assertEquals(0,FixtureKeyStore.deleted)
        assertTrue(androidx.work.WorkManager.getInstance(f.context).getWorkInfosForUniqueWork("watchrss-cloud-follow-up").get(5,java.util.concurrent.TimeUnit.SECONDS).any{!it.state.isFinished})
    }
    @Test fun resetDuringPutRebuildsAtMostOnceAndReuploadsNewMissingPlan()=runBlocking {
        val f=fixture("put");assertTrue(f.service.syncNow().snapshotUploaded);assertEquals(1,f.completed);assertEquals(2,f.plans.size)
        assertNotEquals(f.plans[0].getString("snapshotId"),f.plans[1].getString("snapshotId"));assertTrue(f.plans[1].getLong("deviceSequence")>f.plans[0].getLong("deviceSequence"));assertTrue(f.recordsPosted>=2);assertEquals(before,f.state.contentGeneration);assertTrue(f.putCount>f.uploaded.size)
        assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase);assertArrayEquals(key,f.keys.getAccountKey(session.userId,1))
    }
    @Test fun expiredReservationAndLostCompleteReserveFreshPlanWithoutTrustingPriorPutMarks()=runBlocking {
        for(stage in listOf("expired","complete")){
            val f=fixture(stage);assertTrue(f.service.syncNow().snapshotUploaded);assertEquals(2,f.plans.size);assertEquals(1,f.completed)
            assertNotEquals(f.plans[0].getString("snapshotId"),f.plans[1].getString("snapshotId"));assertEquals(CloudSyncPhase.COMPLETE,f.service.state.value.phase)
            fun hashes(plan:JSONObject):Set<String> { val chunks=plan.getJSONArray("chunks");return (0 until chunks.length()).map{chunks.getJSONObject(it).getString("sha256")}.toSet() }
            assertEquals(hashes(f.plans[0]),hashes(f.plans[1]))
            assertNotEquals(f.plans[0].getJSONObject("manifest").getString("sha256"),f.plans[1].getJSONObject("manifest").getString("sha256"))
        }
    }

    private fun notes(f: Fixture) = NoteRepository(f.db.noteDao(), "phone") { 1000L }
    private fun assetZip(key: String = "mini.png", text: String = "image") = MarkdownNoteArchive.write(listOf(
        MarkdownArchiveEntry("notes/assets/$key", text.toByteArray())
    ))

    /** Installs an authenticated, independently encrypted foreign head, without a mini write. */
    private fun seedNotesHead(
        f: Fixture,
        device: String,
        state: ByteArray = NoteCloudStateCodec.encode(emptyList()),
        archive: ByteArray? = assetZip(),
        extra: List<CloudLogicalObject> = emptyList(),
        encryptKey: ByteArray = key,
        patch: (CloudRawDocument) -> CloudRawDocument = { it }
    ): CloudSnapshotManifest {
        val codec = CloudSnapshotCodec()
        val snapshot = codec.create(encryptKey, 1, device, 1, buildList {
            add(CloudLogicalObject("notes-state.json", state))
            archive?.let { add(CloudLogicalObject("notes-assets.zip", it)) }
            addAll(extra)
        }, snapshotSettings=JSONObject().put("ownerUserId",session.userId).put("libraryEpoch",epoch)
            .put("contentGeneration",f.generation).put("backendScope",f.client.scopeId(session)))
        val id=snapshot.manifest.snapshotId
        // The manifest always authenticates with the account key. A different encryptKey
        // deliberately makes the state chunk fail authentication after manifest acceptance.
        val raw=patch(CloudRawDocument.parse(snapshot.manifest.toRawString()))
        val bytes=codec.encryptManifestBytes(key,id,raw.source.toByteArray(),ByteArray(16),ByteArray(12))
        val sha=CloudSnapshotCodec.sha256(bytes)
        f.r48Blobs.putAll(snapshot.newCiphertextChunks);f.r48Blobs[sha]=bytes
        val chunks=JSONArray(snapshot.manifest.allChunks.map { c -> JSONObject()
            .put("sha256",c.ciphertextSha256).put("sizeBytes",c.ciphertextBytes) })
        f.plans+=JSONObject().put("snapshotId",id).put("chunks",chunks)
        f.ready+=JSONObject().put("id",id).put("sourceDeviceId",device).put("deviceSequence",1).put("keyVersion",1)
            .put("manifestSha256",sha).put("manifestSizeBytes",bytes.size)
            .put("parentHeads",JSONObject()).put("observedHeads",JSONObject()).put("contentLayout",3)
        if(device=="phone")f.sequence=1
        return codec.decryptManifest(key,id,bytes)
    }

    private fun completedNotesManifest(f: Fixture): CloudSnapshotManifest {
        val head=f.ready.single { it.getString("sourceDeviceId")=="phone" }
        return CloudSnapshotCodec().decryptManifest(key,head.getString("id"),f.r48Blobs.getValue(head.getString("manifestSha256")))
    }
    private fun completedNotesObjects(f: Fixture): Map<String,ByteArray> =
        CloudSnapshotCodec().restoreObjects(key,completedNotesManifest(f)) { f.r48Blobs.getValue(it) }

    @Test fun notesArchiveDifferentPhoneAndMiniHeadsPublishLastDeletionWithoutMiniAction()=runBlocking {
        val f=fixture();val repo=notes(f)
        val live=repo.save("last","Last","old text")
        repo.delete(live.noteId)
        val p=seedNotesHead(f,"phone",NoteCloudStateCodec.encode(listOf(live)),assetZip(text="phone"),
            patch={raw->raw.patch(listOf("settings",CloudSnapshotReuse.OWN_OBJECTS_SETTING),"1")})
        val m=seedNotesHead(f,"mini",NoteCloudStateCodec.encode(listOf(live)),assetZip(text="mini"))
        val oldSet=setOf("notes-state.json","private-library.wrss")
        val owner=CloudSnapshotReuse.Owner("phone",session.userId,epoch,f.client.scopeId(session),f.generation)
        assertTrue(CloudSnapshotReuse.preserveObjects(listOf(p,m),oldSet+"notes-assets.zip",emptyList(),owner).isEmpty())
        val miniHead=f.ready.single{it.getString("sourceDeviceId")=="mini"}.toString()
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(1,f.completed)
        val objects=completedNotesObjects(f)
        assertFalse(objects.containsKey("notes-assets.zip"))
        assertEquals(listOf(repo.note("last")),NoteCloudStateCodec.decode(objects.getValue("notes-state.json")))
        assertTrue(NoteCloudStateCodec.decode(objects.getValue("notes-state.json")).single().deleted)
        assertEquals(miniHead,f.ready.single{it.getString("sourceDeviceId")=="mini"}.toString())
    }

    @Test fun notesArchiveThreeDistinctForeignArchivesRetireAfterAllNotesStatesMerge()=runBlocking {
        val f=fixture();val repo=notes(f)
        val local = repo.delete(repo.save("last", "Last", "text").noteId)
        // A deletion racing a live branch is a conflict on this line. Each foreign
        // tombstone here must apply before the phone can retire the asset archive.
        val remote = (1..3).map { i -> local.copy(noteId = "note-$i", modifiedBy = "peer-$i") }
        val heads = remote.map { note ->
            seedNotesHead(f, note.modifiedBy, NoteCloudStateCodec.encode(listOf(note)), assetZip(text = note.modifiedBy))
        }
        assertEquals(3, heads.map { it.objects.single { d -> d.name == "notes-assets.zip" }.toRawString() }.distinct().size)
        assertTrue(f.service.syncNow(manual = true).snapshotUploaded)

        val objects = completedNotesObjects(f)
        val expected = (remote + local).toSet()
        assertFalse(objects.containsKey("notes-assets.zip"))
        assertEquals(heads.map { it.sourceDeviceId }.toSet(), completedNotesManifest(f).parentHeads.keys)
        assertTrue(repo.note("last")!!.deleted)
        assertEquals(expected, repo.allNotes().toSet())
        assertEquals(expected, NoteCloudStateCodec.decode(objects.getValue("notes-state.json")).toSet())
    }

    @Test fun notesArchiveSingleForeignArchiveAlsoRetiresWithEmptyRepository()=runBlocking {
        val f=fixture();seedNotesHead(f,"mini")
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertFalse(completedNotesObjects(f).containsKey("notes-assets.zip"))
        assertTrue(NoteCloudStateCodec.decode(completedNotesObjects(f).getValue("notes-state.json")).isEmpty())
    }

    @Test fun notesArchiveMergedLiveNoteStillExportsArchiveAndRestoresMiniImage()=runBlocking {
        val f=fixture();val repo=notes(f)
        val live=repo.save("live","Live","![photo](assets/mini.png)")
        f.db.noteDao().clearNotes()
        repo.registerAsset(NoteAssetEntity("mini","live",CloudSnapshotCodec.sha256("first".toByteArray()),"mini.png","image/png",5,"mini.png",false,1000))
        seedNotesHead(f,"peer-1",NoteCloudStateCodec.encode(listOf(live)),assetZip(text="first"))
        seedNotesHead(f,"peer-2",NoteCloudStateCodec.encode(listOf(live)),assetZip(key="other.png",text="second"))
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(live,repo.note("live"))
        val entries=MarkdownNoteArchive.read(completedNotesObjects(f).getValue("notes-assets.zip"))
        assertTrue(entries.any{it.path=="notes/live.md"})
        assertArrayEquals(MarkdownNoteCodec.export(live).toByteArray(),entries.single{it.path=="notes/live.md"}.bytes)
        assertArrayEquals("first".toByteArray(),entries.single{it.path=="notes/assets/mini.png"}.bytes)
        assertEquals("first",java.io.File(f.context.filesDir,"notes/assets/mini.png").readText())
    }

    @Test fun ownObjectsForeignUnknownConflictsDoNotStallPublication()=runBlocking {
        val f=fixture()
        for(i in 1..2)seedNotesHead(f,"peer-$i",extra=listOf(CloudLogicalObject("future.bin","future-$i".toByteArray())))
        val originals=f.ready.map{it.toString()}
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertFalse(completedNotesManifest(f).objects.any{it.name=="future.bin"})
        assertEquals(originals,f.ready.filter{it.getString("sourceDeviceId")!="phone"}.map{it.toString()})
    }

    @Test fun notesArchiveUnknownArchiveOrStateFeaturesStopPublicationAndPreserveOriginals()=runBlocking {
        for(name in listOf("notes-assets.zip","notes-state.json"))for(feature in listOf("roCompat","incompat")) {
            val f=fixture();val repo=notes(f)
            val live=repo.save("last","Last","text");repo.delete("last")
            val original=seedNotesHead(f,"phone",NoteCloudStateCodec.encode(listOf(live)),patch={ raw ->
                val rows=raw.json().getJSONArray("objects")
                val index=(0 until rows.length()).single{rows.getJSONObject(it).getString("name")==name}
                rows.getJSONObject(index).put("features",JSONObject().put(feature,JSONArray(listOf("future.notes.v1"))))
                raw.patch(listOf("objects"),rows.toString()).patch(listOf("settings",CloudSnapshotReuse.OWN_OBJECTS_SETTING),"1")
            })
            assertNotEquals(CloudFormatAccess.WRITABLE,original.objects.single{it.name==name}.access)
            val heads=f.ready.map{it.toString()}
            val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
            assertTrue("$name/$feature: $error",error is CloudFormatUpgradeRequired)
            assertEquals(0,f.completed);assertEquals(0,f.putCount);assertEquals(heads,f.ready.map{it.toString()})
            assertTrue(repo.note("last")!!.deleted)
            assertEquals(original.toRawString(),CloudSnapshotCodec().decryptManifest(key,original.snapshotId,
                f.r48Blobs.getValue(f.ready.single().getString("manifestSha256"))).toRawString())
        }
    }

    @Test fun notesArchiveFailedStateAuthenticationOrDecodingNeverPublishesDeletion()=runBlocking {
        for(authFailure in listOf(false,true)) {
            val f=fixture();val repo=notes(f);repo.save("last","Last","text");repo.delete("last")
            val original=seedNotesHead(f,"mini",state=if(authFailure)NoteCloudStateCodec.encode(emptyList())else
                "{\"format\":\"watchrss-notes\",\"version\":999,\"notes\":[]}".toByteArray(),
                encryptKey=if(authFailure)ByteArray(32){99}else key)
            val heads=f.ready.map{it.toString()}
            val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
            assertNotNull(error);assertEquals(0,f.completed);assertEquals(0,f.putCount)
            if(authFailure) {
                assertTrue(error is CloudObjectDecryptionException)
                assertEquals(cloudObjectDiagnosticId(original.snapshotId,"notes-state.json"),(error as CloudObjectDecryptionException).objectId)
            } else {
                assertTrue(error is IllegalArgumentException)
                assertEquals("云端笔记格式不受支持",error!!.message)
            }
            assertEquals(heads,f.ready.map{it.toString()});assertTrue(repo.note("last")!!.deleted)
            assertTrue(f.service.restoreWarnings.value.isEmpty())
        }
    }

    @Test fun notesArchiveAssetOnlyMiniZipHydratesReferencesWithoutImportingMarkdown()=runBlocking {
        val f=fixture();val repo=notes(f)
        val live=repo.save("local","Local","![photo](assets/mini.png)")
        val transfer=NoteImportExportService(f.context,repo)
        val image="mini image bytes".toByteArray()
        transfer.restoreAssetsZip(MarkdownNoteArchive.write(listOf(MarkdownArchiveEntry("notes/assets/mini.png",image))))
        assertArrayEquals(image,java.io.File(f.context.filesDir,"notes/assets/mini.png").readBytes())
        assertEquals(listOf(live),repo.allNotes())
        transfer.restoreAssetsZip(MarkdownNoteArchive.write(listOf(
            MarkdownArchiveEntry("notes/local.md","overwriting Markdown".toByteArray()),
            MarkdownArchiveEntry("notes/foreign.md","unexpected new note".toByteArray())
        )))
        assertEquals(listOf(live),repo.allNotes())
        assertTrue(repo.note("local")!!.markdown.contains("assets/mini.png"))
    }

    @Test fun notesArchiveLastDeletePublicationDoesNotAcknowledgeLaterEditOrDiscardImage()=runBlocking {
        val f=fixture();val repo=notes(f)
        repo.save("last","Last","old");repo.delete("last")
        val image="durable new image".toByteArray()
        val file=java.io.File(f.context.filesDir,"notes/assets/later.png").also{it.parentFile!!.mkdirs();it.writeBytes(image)}
        f.onComplete={
            repo.save("last","New edit","![new](assets/later.png)")
            repo.registerAsset(NoteAssetEntity("later","last",CloudSnapshotCodec.sha256(image),"later.png","image/png",image.size.toLong(),"later.png",false,2000))
        }
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val first=completedNotesManifest(f)
        assertFalse(completedNotesObjects(f).containsKey("notes-assets.zip"))
        assertTrue(NoteCloudStateCodec.decode(completedNotesObjects(f).getValue("notes-state.json")).single().deleted)
        assertFalse(repo.note("last")!!.deleted);assertArrayEquals(image,file.readBytes())
        assertEquals(first.settings.getString("snapshotContentHashV3"),f.state.lastContentHash(true))
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(2,f.completed)
        assertNotEquals(first.settings.getString("snapshotContentHashV3"),f.state.lastContentHash(true))
        val second=completedNotesObjects(f)
        assertFalse(NoteCloudStateCodec.decode(second.getValue("notes-state.json")).single().deleted)
        assertArrayEquals(image,MarkdownNoteArchive.read(second.getValue("notes-assets.zip")).single{it.path=="notes/assets/later.png"}.bytes)
        assertArrayEquals(image,file.readBytes())
    }


    private fun installOwnObjectsSnapshot(f:Fixture,snapshot:EncryptedCloudSnapshot):CloudSnapshotManifest {
        val m=snapshot.manifest;val sha=CloudSnapshotCodec.sha256(snapshot.encryptedManifest)
        if(m.sourceDeviceId=="phone")f.sequence=maxOf(f.sequence,m.deviceSequence)
        f.r48Blobs.putAll(snapshot.newCiphertextChunks);f.r48Blobs[sha]=snapshot.encryptedManifest
        f.plans+=JSONObject().put("snapshotId",m.snapshotId).put("chunks",JSONArray(m.allChunks.map{JSONObject().put("sha256",it.ciphertextSha256).put("sizeBytes",it.ciphertextBytes)}))
        f.ready.removeAll{it.getString("sourceDeviceId")==m.sourceDeviceId}
        f.ready+=JSONObject().put("id",m.snapshotId).put("sourceDeviceId",m.sourceDeviceId).put("deviceSequence",m.deviceSequence).put("keyVersion",m.keyVersion)
            .put("manifestSha256",sha).put("manifestSizeBytes",snapshot.encryptedManifest.size).put("parentHeads",JSONObject()).put("observedHeads",JSONObject()).put("contentLayout",3)
        return m
    }

    private fun borrowedHead(f:Fixture,own:CloudSnapshotManifest,extra:List<CloudLogicalObject> = emptyList()):CloudSnapshotManifest {
        val claims=JSONObject(own.settings.toString()).put("privateBodyArticleIds",JSONArray(listOf("foreign-article-claim")))
            .put("privateBodyBookIds",JSONArray(listOf("foreign-book-claim")))
        return installOwnObjectsSnapshot(f,CloudSnapshotCodec().create(key,1,"mini",1,extra,carryForwardObjects=own.objects,
            snapshotSettings=claims,privateOverlay=own.objects.any{it.name==CloudPrivateOverlay.NAME}))
    }

    @Test fun ownObjectsBorrowedMiniBodiesAndClaimsAreMergedButNeverUsedAsPublicationInputs()=runBlocking {
        for(overlay in listOf(false,true)) {
            val f=fixture()
            val body="Merged original body"
            val article=PhoneArticleEntity("borrowed-original","phone","https://synthetic.invalid/borrowed","Borrowed","Site","",null,body,"<p>$body</p>",CloudSnapshotCodec.sha256(body.toByteArray()),1,10,true,10,0,null,null,false,0,0,false,0,0,false,0)
            f.db.phoneArticleDao().upsert(article)
            assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
            val own=completedNotesManifest(f)
            val mini=borrowedHead(f,own,listOf(CloudLogicalObject("future.bin","mini only".toByteArray())))
            val foreignHead=f.ready.single{it.getString("sourceDeviceId")=="mini"}.toString()
            // Simulate a fresh phone head. Its durable local row needs the foreign body merge.
            f.ready.removeAll{it.getString("sourceDeviceId")=="phone"}
            f.db.phoneArticleDao().upsert(article.copy(contentText="",contentHtml=null))
            f.cache.clear(f.client.scopeId(session))
            f.r48WriteEnabled=overlay;f.recordStore.close()
            f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,notes(f),"phone",f.client,keyManager=f.keys,settings=f.state,cache=f.cache,formatWritePolicy=CloudFormatWritePolicy(overlay,false))
            assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
            val published=completedNotesManifest(f)
            assertEquals(body,f.repository.getArticle(article.articleId)!!.contentText)
            assertFalse(published.objects.any{it.name=="future.bin" || it.name==CloudPrivateOverlay.NAME})
            assertNotEquals(mini.objects.single{it.name=="private-library.wrss"}.toRawString(),published.objects.single{it.name=="private-library.wrss"}.toRawString())
            assertEquals(listOf(article.articleId),published.settings.getJSONArray("privateBodyArticleIds").let{a->(0 until a.length()).map(a::getString)})
            assertEquals(0,published.settings.getJSONArray("privateBodyBookIds").length())
            assertEquals(1,published.settings.getInt(CloudSnapshotReuse.OWN_OBJECTS_SETTING))
            assertEquals(foreignHead,f.ready.single{it.getString("sourceDeviceId")=="mini"}.toString())
        }
    }

    @Test fun ownObjectsDeletedBookIsNotCarriedBackFromMiniPackageOrArchive()=runBlocking {
        val f=fixture()
        val source=com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.txtNovelSourceUrl("own-objects-book")
        f.db.phoneRssSourceDao().upsert(PhoneRssSourceEntity(source,"phone","Book","",null,null,1,10,1,false,false,0))
        val chapter=PhoneArticleEntity("own-chapter","phone",com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.txtNovelChapterUrl("own-objects-book",0,"hash"),"Chapter","Book","",null,"Original chapter",null,"chapter-hash",1,10,false,0,0,source,"Book",false,0,0,false,0,0,false,0)
        f.db.phoneArticleDao().upsert(chapter)
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val own=completedNotesManifest(f);val (book,file)=f.books.availableBooks().single();val id=book.getString("bookId")
        val metadata=JSONObject(book.toString()).put("packagePath","books/$id.jsonl")
        borrowedHead(f,own,listOf(CloudLogicalObject("books/$id.jsonl",file.readBytes(),false,privateBook=metadata)))
        f.repository.deleteRssSource(source)
        assertTrue(f.books.states().single().getBoolean("deleted"))
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertTrue(f.books.states().single().getBoolean("deleted"));assertTrue(f.books.availableBooks().isEmpty())
        assertTrue(f.repository.getArticle(chapter.articleId)!!.deleted)
        val published=completedNotesManifest(f)
        assertFalse(published.objects.any{it.name.startsWith("books/")})
        assertEquals(0,published.settings.getJSONArray("privateBodyBookIds").length())
        val archive=WatchRssBackupArchive.read(java.io.ByteArrayInputStream(completedNotesObjects(f).getValue("private-library.wrss")))
        assertTrue(archive.bookPackages.isEmpty())
    }

    @Test fun ownObjectsSilentUpgradeRepublishesSameContentOnceWithoutManualOverride()=runBlocking {
        val f=fixture();assertTrue(f.service.syncNow().snapshotUploaded)
        val old=completedNotesManifest(f);val head=f.ready.single()
        val raw=CloudRawDocument.parse(old.toRawString()).patch(listOf("settings"),JSONObject(old.settings.toString()).apply{remove(CloudSnapshotReuse.OWN_OBJECTS_SETTING)}.toString())
        val bytes=CloudSnapshotCodec().encryptManifestBytes(key,old.snapshotId,raw.source.toByteArray(),ByteArray(16),ByteArray(12))
        val sha=CloudSnapshotCodec.sha256(bytes);f.r48Blobs[sha]=bytes
        head.put("manifestSha256",sha).put("manifestSizeBytes",bytes.size)
        f.cache.clear(f.client.scopeId(session));f.state.lastSnapshotPublishedAt=System.currentTimeMillis()
        assertTrue(f.service.syncNow(manual=false).snapshotUploaded)
        val upgraded=completedNotesManifest(f)
        assertEquals(2,f.completed)
        assertEquals(old.settings.getString("snapshotContentHashV3"),upgraded.settings.getString("snapshotContentHashV3"))
        assertEquals(1,upgraded.settings.getInt(CloudSnapshotReuse.OWN_OBJECTS_SETTING))
        assertNotEquals(old.objects.single{it.name=="private-library.wrss"}.toRawString(),upgraded.objects.single{it.name=="private-library.wrss"}.toRawString())
        assertFalse(f.service.syncNow(manual=false).snapshotUploaded);assertEquals(2,f.completed)
    }

    @Test fun ownObjectsUnknownOwnObjectStopsUpgradeWithoutTouchingTheHead()=runBlocking {
        val f=fixture();val original=seedNotesHead(f,"phone",extra=listOf(CloudLogicalObject("future.bin","own future data".toByteArray())),patch={raw->raw.patch(listOf("settings",CloudSnapshotReuse.OWN_OBJECTS_SETTING),"1")})
        val head=f.ready.single().toString()
        val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
        assertEquals("unknown_own_object",(error as CloudFormatUpgradeRequired).reason)
        assertEquals(0,f.completed);assertEquals(0,f.putCount);assertEquals(head,f.ready.single().toString())
        assertEquals("future.bin",original.objects.last().name)
    }

    @Test fun ownObjectsFutureOwnPolicyVersionStopsPublication()=runBlocking {
        val f=fixture()
        seedNotesHead(f,"phone",patch={raw->raw.patch(listOf("settings",CloudSnapshotReuse.OWN_OBJECTS_SETTING),"2")})
        val original=f.ready.single().toString()
        val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
        assertEquals("phone_ownership_version",(error as CloudFormatUpgradeRequired).reason)
        assertEquals(0,f.completed);assertEquals(original,f.ready.single().toString())
    }

    @Test fun ownObjectsKeyRotationCannotDiscardUnknownOwnObjectsFromAnOlderKeyHead()=runBlocking {
        val f=fixture()
        seedNotesHead(f,"phone",extra=listOf(CloudLogicalObject("future.bin","old-key own data".toByteArray())),patch={raw->raw.patch(listOf("settings",CloudSnapshotReuse.OWN_OBJECTS_SETTING),"1")})
        f.keys.saveVerifiedKeys(session.userId,mapOf(1 to key,2 to ByteArray(32){42}))
        val original=f.ready.single().toString()
        val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
        assertEquals("unknown_own_object",(error as CloudFormatUpgradeRequired).reason)
        assertEquals(0,f.completed);assertEquals(0,f.putCount);assertEquals(original,f.ready.single().toString())
    }


    private fun reviewP1Restart(f:Fixture):PhoneCloudClient {
        f.recordStore.close()
        val http=PhoneCloudClient::class.java.getDeclaredField("http").apply{isAccessible=true}.get(f.client) as OkHttpClient
        val client=PhoneCloudClient(f.env,http=http)
        f.service=PhoneCloudSyncService(f.context,f.account,f.backup,f.repository,notes(f),"phone",client,keyManager=f.keys,settings=f.state,cache=f.cache,
            formatWritePolicy=CloudFormatWritePolicy(true,true))
        return client
    }

    @Test fun reviewP1MigrationRejectsForeignAndLegacyInputsBeforeCreatingAJob()=runBlocking {
        val vector=JSONObject(requireNotNull(javaClass.getResource("/r48-write-v1/mixed-manifest.json")).readText())
        val body=java.util.Base64.getDecoder().decode(vector.getString("editedArchiveBase64"))
        val name=CloudPrivateOverlay.articleName("article-edit")
        val overlay=listOf(CloudPrivateOverlayEntry("article","article-edit",name,1,"phone"))
        for(device in listOf("mini","watch","phone")) {
            val f=fixture()
            val snapshot=CloudSnapshotCodec().create(key,1,device,1,listOf(CloudLogicalObject(name,body,false),
                CloudLogicalObject(CloudPrivateOverlay.NAME,CloudPrivateOverlay.encode(overlay),false)),privateOverlay=true,
                snapshotSettings=CloudSnapshotReuse.Owner("phone",session.userId,epoch,f.client.scopeId(session),f.generation).settings())
            installOwnObjectsSnapshot(f,snapshot)
            val error=runCatching{f.service.prepareFormatMigration(snapshot.manifest.snapshotId,setOf(name),
                JSONObject().put("id","identity-repack").put("version",1).put("codeSha256","a".repeat(64)))}.exceptionOrNull()
            assertNotNull("$device input accepted",error)
            assertEquals(if(device=="phone")"migration_ownership_upgrade_required" else "migration_foreign_head",error!!.message)
            assertEquals(0,f.completed);assertEquals(0,f.reserveAttempts)
        }
    }

    @Test fun reviewP1LegacyBorrowedOpaqueObjectsDoNotBlockSilentUpgrade()=runBlocking {
        for(bookMetadata in listOf(false,true)) {
            val f=fixture()
            val descriptor=CloudLogicalObject("book-catalogs/mini.json","foreign catalog".toByteArray(),privateBook=if(bookMetadata)JSONObject().put("bookId","mini").put("packagePath","book-catalogs/mini.json")else null)
            seedNotesHead(f,"phone",extra=listOf(descriptor),patch={raw->
                val objects=raw.json().getJSONArray("objects")
                objects.getJSONObject(objects.length()-1).put("features",JSONObject().put("incompat",JSONArray(listOf("book-lifecycle.v1"))))
                raw.patch(listOf("objects"),objects.toString())
            })
            assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
            assertFalse(completedNotesManifest(f).objects.any{it.name.startsWith("book-catalogs/")})
            assertEquals(1,completedNotesManifest(f).settings.getInt(CloudSnapshotReuse.OWN_OBJECTS_SETTING))
            assertFalse(f.service.formatStatus.value.upgradeRequired)
        }
    }

    @Test fun reviewP1DroppedOldKeyHeadDoesNotBlockNewKeyPublication()=runBlocking {
        for(applied in listOf(false,true)) {
            val f=fixture();seedNotesHead(f,"phone");f.client.bootstrap(session)
            f.state.ensureFullBodyRestoreVersion(session.userId)
            if(applied){f.state.markApplied("phone",1,true);f.state.markApplied("phone",1,false)}
            f.keys.replaceVerifiedKeys(session.userId,mapOf(2 to ByteArray(32){42}))
            assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
            assertEquals(1,f.completed);assertEquals(2,f.plans.last().getInt("keyVersion"))
        }
    }

    @Test fun reviewP1RestartReloadsGenerationEvenWhenManifestsAreCached()=runBlocking {
        val f=fixture();assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val restarted=reviewP1Restart(f)
        assertEquals(f.generation,restarted.knownContentGeneration(session))
        assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(f.generation,restarted.knownContentGeneration(session));assertEquals(1,f.completed)
    }

    @Test fun reviewP1MissingGenerationStopsBeforeContentWrites()=runBlocking {
        val f=fixture();f.omitGeneration=true;f.state.clearScope();reviewP1Restart(f)
        val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
        assertTrue("$error",error is CloudHttpException)
        assertEquals(426,(error as CloudHttpException).status)
        assertEquals(0,f.reserveAttempts);assertEquals(0,f.completed)
    }

    @Test fun reviewP1EmptyEpochStopsBeforeAnyUpgradePublication()=runBlocking {
        val f=fixture();f.bootstrapEpoch=""
        assertTrue(runCatching{f.service.syncNow(manual=false)}.isFailure)
        assertEquals(0,f.reserveAttempts);assertEquals(0,f.completed)
    }

    @Test fun reviewP1AutomaticUpgradeAttemptsHaveDurableBackoff()=runBlocking {
        val f=fixture();f.rejectReserve=true
        assertTrue(runCatching{f.service.syncNow(manual=false)}.isFailure)
        assertEquals(1,f.reserveAttempts)
        reviewP1Restart(f)
        assertFalse(f.service.syncNow(manual=false).snapshotUploaded)
        assertEquals(1,f.reserveAttempts);assertTrue(f.service.state.value.pendingSnapshotUntil>System.currentTimeMillis())
        assertTrue(runCatching{f.service.syncNow(manual=true)}.isFailure)
        assertEquals(2,f.reserveAttempts)
    }

    @Test fun reviewP1LegacyCloudOnlyPrivateBodyIsRestoredBeforeUpgrade()=runBlocking {
        val f=fixture()
        val vector=JSONObject(requireNotNull(javaClass.getResource("/r48-write-v1/mixed-manifest.json")).readText())
        val body=java.util.Base64.getDecoder().decode(vector.getString("editedArchiveBase64"))
        val name=CloudPrivateOverlay.articleName("article-edit")
        val overlay=listOf(CloudPrivateOverlayEntry("article","article-edit",name,1,"phone"))
        val legacy=CloudSnapshotCodec().create(key,1,"phone",1,listOf(CloudLogicalObject(name,body,false),
            CloudLogicalObject(CloudPrivateOverlay.NAME,CloudPrivateOverlay.encode(overlay),false)),privateOverlay=true,
                snapshotSettings=CloudSnapshotReuse.Owner("phone",session.userId,epoch,f.client.scopeId(session),f.generation).settings())
        installOwnObjectsSnapshot(f,legacy)
        f.client.bootstrap(session);f.state.ensureFullBodyRestoreVersion(session.userId);f.state.markApplied("phone",1,true);f.state.markApplied("phone",1,false)
        assertNull(f.repository.getArticle("article-edit"))
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val restored=WatchRssBackupArchive.read(java.io.ByteArrayInputStream(completedNotesObjects(f).getValue("private-library.wrss")))
        assertEquals(vector.getJSONObject("expected").getString("editedHtmlUtf8"),restored.articles.single{it.articleId=="article-edit"}.contentHtml)
    }

    @Test fun reviewP1UnreadableLegacyCloudBodyKeepsOriginalHeadWithWarning()=runBlocking {
        for(applied in listOf(false,true)) {
        val f=fixture()
        val name=CloudPrivateOverlay.articleName("cloud-only")
        val overlay=listOf(CloudPrivateOverlayEntry("article","cloud-only",name,1,"phone"))
        val legacy=CloudSnapshotCodec().create(key,1,"phone",1,listOf(CloudLogicalObject(name,"corrupt archive".toByteArray(),false),
            CloudLogicalObject(CloudPrivateOverlay.NAME,CloudPrivateOverlay.encode(overlay),false)),privateOverlay=true,
                snapshotSettings=CloudSnapshotReuse.Owner("phone",session.userId,epoch,f.client.scopeId(session),f.generation).settings())
        installOwnObjectsSnapshot(f,legacy)
        f.client.bootstrap(session);f.state.ensureFullBodyRestoreVersion(session.userId)
        if(applied){f.state.markApplied("phone",1,true);f.state.markApplied("phone",1,false)}
        val original=f.ready.single().toString()
        assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(original,f.ready.single().toString());assertEquals(0,f.completed)
        assertTrue(f.service.restoreWarnings.value.any{it.reason=="ownership_upgrade_pending"})
        }
    }


    private suspend fun reviewP1RetryIntent(service:PhoneCloudSyncService,draft:CloudMigrationDraft,intent:JSONObject):Unit =
        kotlin.coroutines.suspendCoroutine { continuation ->
            try {
                val method=PhoneCloudSyncService::class.java.getDeclaredMethod("retryMigrationPublication",CloudMigrationDraft::class.java,JSONObject::class.java,kotlin.coroutines.Continuation::class.java).apply{isAccessible=true}
                val result=method.invoke(service,draft,intent,continuation)
                if(result!==kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED)continuation.resumeWith(Result.success(Unit))
            } catch(error:java.lang.reflect.InvocationTargetException) {continuation.resumeWith(Result.failure(error.targetException))}
        }

    @Test fun reviewP1ServiceClassifiesPreUpgradeIntentAsObsolete()=runBlocking {
        val f=fixture();f.r48WriteEnabled=true;f.migrationEnabled=true
        val legacy=seedNotesHead(f,"phone")
        val client=reviewP1Restart(f);client.bootstrap(session)
        val head=f.ready.single();f.cache.storeManifest(client.scopeId(session),legacy.snapshotId,f.r48Blobs.getValue(head.getString("manifestSha256")),markAsLocalHead=false)
        val draft=CloudMigrationDraft(JSONObject().put("userId",session.userId).put("installationId","phone").put("libraryEpoch",epoch).put("contentGeneration",f.generation),emptyList(),JSONObject())
        val error=runCatching{reviewP1RetryIntent(f.service,draft,JSONObject().put("snapshotId",legacy.snapshotId))}.exceptionOrNull()
        assertEquals("migration_publication_obsolete",error!!.message)
        f.cache.clear(client.scopeId(session))
        val missing=runCatching{reviewP1RetryIntent(f.service,draft,JSONObject().put("snapshotId",legacy.snapshotId))}.exceptionOrNull()
        assertEquals("migration_publication_obsolete",missing!!.message)
        assertEquals(0,f.completed);assertEquals(0,f.reserveAttempts)
    }

    @Test fun reviewP1LegacyCloudOnlyBookPackageIsReexported()=runBlocking {
        val f=fixture()
        val source=com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.txtNovelSourceUrl("legacy-cloud-book")
        f.db.phoneRssSourceDao().upsert(PhoneRssSourceEntity(source,"phone","Book","",null,null,1,10,1,false,false,0))
        val chapter=PhoneArticleEntity("legacy-cloud-chapter","phone",com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.txtNovelChapterUrl("legacy-cloud-book",0,"hash"),"Chapter","Book","",null,"Only cloud original",null,"chapter-hash",1,10,false,0,0,source,"Book",false,0,0,false,0,0,false,0)
        f.db.phoneArticleDao().upsert(chapter)
        val (book,file)=f.books.availableBooks().single();val id=book.getString("bookId")
        val legacy=CloudSnapshotCodec().create(key,1,"phone",1,listOf(CloudLogicalObject("books/$id.jsonl",file.readBytes(),false,
            privateBook=JSONObject(book.toString()).put("packagePath","books/$id.jsonl"))),
            snapshotSettings=CloudSnapshotReuse.Owner("phone",session.userId,epoch,f.client.scopeId(session),f.generation).settings())
        f.books.clear();f.db.phoneArticleDao().deleteAll();f.db.phoneRssSourceDao().deleteAll()
        installOwnObjectsSnapshot(f,legacy)
        f.client.bootstrap(session);f.state.ensureFullBodyRestoreVersion(session.userId);f.state.markApplied("phone",1,true);f.state.markApplied("phone",1,false)
        assertTrue(f.books.availableBooks().isEmpty())
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(id,f.books.availableBooks().single().first.getString("bookId"))
        val exported=WatchRssBackupArchive.read(java.io.ByteArrayInputStream(completedNotesObjects(f).getValue("private-library.wrss")))
        assertEquals(id,exported.bookPackages.single().metadata.getString("bookId"))
    }

    @Test fun reviewP1AuthenticatedOwnManifestReuseIsBoundToHeadMetadata()=runBlocking {
        val f=fixture();assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
        val head=f.ready.single();val sha=head.getString("manifestSha256")
        val reads=f.r48BlobReads.count{it==sha}
        f.cache.clear(f.client.scopeId(session))
        assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(reads,f.r48BlobReads.count{it==sha})
        val manifest=CloudSnapshotCodec().decryptManifest(key,head.getString("id"),f.r48Blobs.getValue(sha))
        val raw=CloudRawDocument.parse(manifest.toRawString()).patch(listOf("compatible-extra"),"1")
        val bytes=CloudSnapshotCodec().encryptManifestBytes(key,manifest.snapshotId,raw.source.toByteArray(),ByteArray(16),ByteArray(12))
        val changedSha=CloudSnapshotCodec.sha256(bytes);f.r48Blobs[changedSha]=bytes
        head.put("manifestSha256",changedSha).put("manifestSizeBytes",bytes.size);f.cache.clear(f.client.scopeId(session))
        assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
        assertEquals(1,f.r48BlobReads.count{it==changedSha})
    }

    @Test fun reviewP1LegacyCloudOnlyNoteImagesSurviveReexportAndNextSync()=runBlocking {
        val f=fixture();val repo=notes(f)
        val note=repo.save("cloud-image","Image","<p><img src=\"assets/cloud.png\"></p>")
        f.db.noteDao().clearNotes()
        seedNotesHead(f,"phone",NoteCloudStateCodec.encode(listOf(note)),assetZip("cloud.png","cloud image bytes"))
        f.client.bootstrap(session);f.state.ensureFullBodyRestoreVersion(session.userId);f.state.markApplied("phone",1,true);f.state.markApplied("phone",1,false)
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val archive=MarkdownNoteArchive.read(completedNotesObjects(f).getValue("notes-assets.zip"))
        assertEquals("cloud image bytes",archive.single{it.path=="notes/assets/cloud.png"}.bytes.toString(Charsets.UTF_8))
        assertFalse(f.service.syncNow(manual=true).snapshotUploaded)
    }

    @Test fun reviewP1FutureOwnKeyIsNotTreatedAsADroppedOldKey()=runBlocking {
        val f=fixture()
        val future=CloudSnapshotCodec().create(ByteArray(32){7},2,"phone",1,listOf(CloudLogicalObject("notes-state.json",NoteCloudStateCodec.encode(emptyList()))))
        installOwnObjectsSnapshot(f,future);f.client.bootstrap(session)
        f.state.ensureFullBodyRestoreVersion(session.userId);f.state.markApplied("phone",1,true);f.state.markApplied("phone",1,false)
        val original=f.ready.single().toString()
        val error=runCatching{f.service.syncNow(manual=true)}.exceptionOrNull()
        assertNotNull(error);assertEquals(0,f.reserveAttempts);assertEquals(0,f.completed)
        assertEquals(original,f.ready.single().toString())
    }

    private suspend fun assertR3IdleWithin(f:Fixture,limit:Int=5):Int {
        repeat(limit){i->
            f.service.syncNow(manual=true)
            val backup=PhoneCloudSyncService::class.java.getDeclaredField("backupService").apply{isAccessible=true}.get(f.service) as WatchRssBackupService
            backup.cloudWork.reset();f.requestPaths.clear()
            f.service.syncNow(manual=true)
            if(backup.cloudWork.fingerprints==0L && backup.cloudWork.exports==0L && backup.cloudWork.notesZips==0L && backup.cloudWork.recordHashes==0L) {
                assertEquals(1,f.requestPaths.count{it.endsWith("/bootstrap")})
                assertEquals(1,f.requestPaths.count{it.endsWith("/heads")})
                println("R3_IDLE cycles=${2*(i+1)}")
                return i+1
            }
        }
        fail("quiescent eligible library did not reach zero-producer IDLE within ${2*limit} cycles")
        return -1
    }
    @Test fun reviewR3WrssRestoreMustNotEraseTheOnlyLocalChangeWitness()=runBlocking<Unit> {
        val f=fixture();f.reader.ensureSeeded();assertR3IdleWithin(f)
        suspend fun archive(articles:List<PhoneArticleEntity>,meta:List<AppMetaEntity>):ByteArray {
            val out=java.io.ByteArrayOutputStream()
            WatchRssBackupArchive.write(WatchRssBackupSnapshot(exportedAt=1,appVersion="",dataStructureVersion=WatchRssBackupArchive.CURRENT_DATA_STRUCTURE_VERSION,
                sources=emptyList(),articles=articles,savedItems=emptyList(),readerSnapshot=f.reader.exportSnapshot(),appMeta=meta),out)
            return out.toByteArray()
        }
        // A real first restore puts the otherwise healthy library at an acknowledged MAX(seq)=0.
        val meta=listOf(AppMetaEntity("r3-backup-config","config"))
        f.backup.importFrom(archive(emptyList(),meta).inputStream(),BackupImportMode.MERGE)
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val checkpoint=requireNotNull(f.state.cycleCheckpoint())
        assertEquals(0,f.db.syncChangeLogDao().maxSeq())
        assertEquals(f.revision.toString(),f.recordStore.cursor(f.client.scopeId(session)))
        val body="restored inline private article"
        val article=PhoneArticleEntity("r3-restored-inline","phone","https://fixture.invalid/restored-inline","Restored","Site","",null,body,null,
            CloudSnapshotCodec.sha256(body.toByteArray()),1,10,true,10,1,null,null,false,0,0,false,0,0,false,0)
        f.backup.importFrom(archive(listOf(article),meta).inputStream(),BackupImportMode.MERGE)
        assertEquals(body,f.repository.getArticle(article.articleId)!!.contentText)
        assertEquals(0,f.repository.getLibrarySyncCursor(null).localMaxSeq)
        assertEquals(checkpoint.filesRevision,com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.revision(f.context.filesDir))
        f.backup.cloudWork.reset();f.requestPaths.clear()
        val result=f.service.syncNow(manual=true)
        val own=WatchRssBackupArchive.read(completedNotesObjects(f).getValue("private-library.wrss").inputStream(),tolerateCloudEntries=true)
        val archived=own.articles.any{it.articleId==article.articleId&&it.contentText==body}
        repeat(2){assertFalse(f.service.syncNow(manual=true).snapshotUploaded)}
        println("R3_WRSS_RESTORE postPublishIdle=2 sqlSeq=${f.db.syncChangeLogDao().maxSeq()} cloudSeq=${f.backup.cloudChangeSequence()} producerExports=${f.backup.cloudWork.exports} fingerprints=${f.backup.cloudWork.fingerprints} uploaded=${result.snapshotUploaded} archived=$archived receipt=${f.state.cycleCheckpoint()!=null}")
        assertTrue("a successful WRSS restore must publish its new private article instead of accepting IDLE",archived)
        assertTrue(result.snapshotUploaded)
        assertR3IdleWithin(f)
    }
    @Test fun reviewR3WrssNoResetControlPublishesAndConverges()=runBlocking<Unit> {
        val f=fixture();f.reader.ensureSeeded();assertR3IdleWithin(f)
        suspend fun archive(articles:List<PhoneArticleEntity>,meta:List<AppMetaEntity>):ByteArray {
            val out=java.io.ByteArrayOutputStream()
            WatchRssBackupArchive.write(WatchRssBackupSnapshot(exportedAt=1,appVersion="",dataStructureVersion=WatchRssBackupArchive.CURRENT_DATA_STRUCTURE_VERSION,
                sources=emptyList(),articles=articles,savedItems=emptyList(),readerSnapshot=f.reader.exportSnapshot(),appMeta=meta),out)
            return out.toByteArray()
        }
        // A real first restore puts the otherwise healthy library at an acknowledged MAX(seq)=0.
        val meta=listOf(AppMetaEntity("r3-backup-config","config"))
        f.backup.importFrom(archive(emptyList(),meta).inputStream(),BackupImportMode.MERGE)
        assertTrue(f.service.syncNow(manual=true).snapshotUploaded)
        val checkpoint=requireNotNull(f.state.cycleCheckpoint())
        assertEquals(0,f.db.syncChangeLogDao().maxSeq())
        assertEquals(f.revision.toString(),f.recordStore.cursor(f.client.scopeId(session)))
        val body="restored inline private article"
        val article=PhoneArticleEntity("r3-restored-inline","phone","https://fixture.invalid/restored-inline","Restored","Site","",null,body,null,
            CloudSnapshotCodec.sha256(body.toByteArray()),1,10,true,10,1,null,null,false,0,0,false,0,0,false,0)
        f.backup.importFrom(archive(listOf(article),meta).inputStream(),BackupImportMode.MERGE,resetSyncHistory=false)
        assertEquals(body,f.repository.getArticle(article.articleId)!!.contentText)
        assertTrue(f.backup.cloudChangeSequence()>checkpoint.localMaxSeq)
        assertEquals(checkpoint.filesRevision,com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.revision(f.context.filesDir))
        f.backup.cloudWork.reset();f.requestPaths.clear()
        val result=f.service.syncNow(manual=true)
        val own=WatchRssBackupArchive.read(completedNotesObjects(f).getValue("private-library.wrss").inputStream(),tolerateCloudEntries=true)
        val archived=own.articles.any{it.articleId==article.articleId&&it.contentText==body}
        println("R3_WRSS_NO_RESET_CONTROL producerExports=${f.backup.cloudWork.exports} fingerprints=${f.backup.cloudWork.fingerprints} uploaded=${result.snapshotUploaded} archived=$archived receipt=${f.state.cycleCheckpoint()!=null}")
        assertTrue("retaining the change log publishes the same restored private article",archived)
        assertR3IdleWithin(f)
    }
    @Test fun fix5HistoryAndAccountCleanupCannotHideAChangeAfterCheckpoint()=runBlocking<Unit> {
        val f=fixture();assertR3IdleWithin(f)
        var checkpoint=requireNotNull(f.state.cycleCheckpoint())
        val steps=listOf<Pair<String,suspend ()->Unit>>(
            "history DAO" to { f.db.syncChangeLogDao().deleteAll() },
            "BLE full resync" to { f.repository.resetLibrarySyncPeerState() },
            "clear phone library" to { f.repository.clearLibrary() },
            "cloud library state reset" to { f.state.clearLibraryState(preserveDeviceSequence=true) },
            "cloud account scope clear" to { f.state.clearScope() },
            "account switch clearing content" to { f.service.resolveLibraryOwner(merge=false) }
        )
        for((index,step) in steps.withIndex()) {
            notes(f).save("fix5-cleanup-$index","Changed","after acknowledged ${checkpoint.localMaxSeq}")
            val dirty=f.backup.cloudChangeSequence()
            assertTrue(step.first,dirty>checkpoint.localMaxSeq)
            step.second()
            assertTrue("${step.first} must retain the outstanding change",f.backup.cloudChangeSequence()>=dirty)
            assertR3IdleWithin(f)
            val next=requireNotNull(f.state.cycleCheckpoint())
            assertTrue("${step.first} must never repeat the older acknowledged value",next.localMaxSeq>checkpoint.localMaxSeq)
            println("FIX5_CLEANUP ${step.first}: ${checkpoint.localMaxSeq} -> ${next.localMaxSeq}")
            checkpoint=next
        }
    }


    private suspend fun liveFixture(): Fixture {
        val f = Fixture(accountSession = session.copy(userId = before))
        fixtures += f
        f.initialize()
        f.recordStore.close()
        f.service = PhoneCloudSyncService(f.context, f.account, f.backup, f.repository, notes(f), "phone", f.client,
            keyManager = f.keys, settings = f.state, cache = f.cache, syncV2Database = { f.db },
            migrationPreferences = CloudMigrationPreferences(null, f.migrationPreferences))
        // Exercise the production track even when the default debug build disables it.
        val product = PhoneCloudSyncService::class.java.getDeclaredField("syncV2Product\$delegate")
            .apply { isAccessible = true }.get(f.service) as Lazy<*>
        org.robolectric.util.ReflectionHelpers.setField(product.value, "enabled", { true })
        f.keys.syncV2Write(before, "sync-v3-active", "1")
        f.v3Snapshot = JSONArray()
        return f
    }

    @Test fun foregroundRetriesFailedBootstrapOnlyWhileAutomaticSyncAllowed() = runBlocking {
        val f = liveFixture()
        val poller = PhoneCloudHeadPoller({ 0L }, { 0L })
        f.failBootstrap = true
        assertTrue(runCatching { f.service.syncNow() }.isFailure)
        assertFalse(f.service.hasCloudHeadRuntime())
        val paths = f.requestPaths.toList()
        assertTrue(paths.any { it.endsWith("/cloud/bootstrap") })
        assertFalse(f.service.pollCloudHead(poller) { false })
        f.sessionStore.save(f.accountSession.copy(expiresAtMillis = 1L))
        assertFalse(f.service.pollCloudHead(poller) { true })
        f.sessionStore.save(f.accountSession)
        val scope = f.client.scopeId(f.accountSession)
        f.state.setResetPause(scope, "recovery")
        assertFalse(f.service.pollCloudHead(poller) { true })
        f.state.setResetPause(scope, null)
        f.service.setSyncPaused(true, before)
        assertFalse(f.service.pollCloudHead(poller) { true })
        f.service.setSyncPaused(false, before)
        f.service.setBluetoothSyncActive(true)
        assertFalse(f.service.pollCloudHead(poller) { true })
        f.service.setBluetoothSyncActive(false)
        f.state.ownerUserId = "another-account"
        assertFalse(f.service.pollCloudHead(poller) { true })
        f.state.ownerUserId = before
        assertEquals(paths, f.requestPaths)
        f.failBootstrap = false
        assertTrue(f.service.pollCloudHead(poller) { true })
        assertTrue(f.service.hasCloudHeadRuntime())
        assertTrue(f.service.pollCloudHead(poller) { true })
        assertTrue(poller.available.value)
    }

    @Test fun unchangedV3HeadCompensatesForRecoverableNotesOnly() = runBlocking {
        val f = liveFixture()
        val scope = f.client.scopeId(f.accountSession)
        val ring = SyncV3Keys(before) { key }
        val store = SyncV3RoomStore(f.db, scope, ring, "phone", {})
        var now = 0L
        val poller = PhoneCloudHeadPoller({ now }, { 0L })
        assertTrue(f.service.syncNow().completed)
        assertTrue(f.service.pollCloudHead(poller) { true })
        val bad = SyncV3EntityKey("note", "corrupt")
        val good = SyncV3EntityKey("note", "recoverable")
        store.quarantinePull(bad, "1", "client_aead_invalid", 1)
        val snapshot = requireNotNull(f.v3Snapshot)
        snapshot.put(JSONObject().put("entityType", "note").put("entityId", bad.id).put("revision", "1"))
        fun snapshots() = f.requestPaths.count { it.endsWith("/sync/v3/bootstrap") }
        val initial = snapshots()
        now += 600_000
        assertTrue(f.service.pollCloudHead(poller) { true })
        assertEquals(initial, snapshots())
        snapshot.put(SyncV3OpCodec(ring).seal("note", good.id, 1, "1735689600000-0000-watch",
            JSONObject().put("noteId", good.id).put("title", "Recovered").put("contentBytes", 0)
                .put("contentSha256", com.lightningstudio.watchrss.phone.syncv3.v3Cid(byteArrayOf())), false)
            .put("revision", "1").put("deleted", false))
        store.quarantinePull(good, "1", "client_key_unavailable", 1)
        now += 600_000
        assertTrue(f.service.pollCloudHead(poller) { true })
        assertEquals(initial + 1, snapshots())
        assertEquals("Recovered", notes(f).note(good.id)?.title)
        assertEquals(listOf(bad), store.pullQuarantined().map { it.key })
        now += 600_000
        assertTrue(f.service.pollCloudHead(poller) { true })
        assertEquals(initial + 1, snapshots())
    }

    @Test fun legacyCleanupRequiresLocalAdoptionAndGuardsEntireScope() = runBlocking {
        val f = fixture()
        val user = f.accountSession.userId
        val scope = f.client.scopeId(f.accountSession)
        f.client.useEpoch(f.accountSession, epoch)
        f.state.observeContentGeneration(f.generation, false) {}
        f.client.useContentGeneration(f.accountSession, f.generation)
        f.recordStore.close()
        f.service = PhoneCloudSyncService(f.context, f.account, f.backup, f.repository, notes(f), "phone", f.client,
            keyManager = f.keys, settings = f.state, cache = f.cache, syncV2Database = { f.db },
            formatWritePolicy = CloudFormatWritePolicy(true, false),
            migrationPreferences = CloudMigrationPreferences(null, f.migrationPreferences))
        val db = f.db.openHelper.writableDatabase
        val store = com.lightningstudio.watchrss.phone.syncv3.SyncV3RoomStore(f.db, scope,
            com.lightningstudio.watchrss.phone.syncv3.SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) },
            "phone", {})
        assertNull(store.cursor())
        db.execSQL("INSERT INTO syncv3_cursor(scope,library,seq) VALUES(?,?,'0')", arrayOf(scope, "fixture-library"))
        val cacheName = "a".repeat(64)
        val root = java.io.File(f.context.filesDir, "syncv2")
        val local = root.resolve("$cacheName/blob").apply { parentFile!!.mkdirs(); writeText("local") }
        val foreign = root.resolve("${"b".repeat(64)}/blob").apply { parentFile!!.mkdirs(); writeText("foreign") }
        f.keys.syncV2Write(user, "sync-v3-active", "1")
        val receipt = JSONObject().put("scope", scope).put("epoch", epoch).put("generation", f.generation)
            .put("cacheName", cacheName).put("libraryId", "fixture-library").put("needsReview", false)
        f.cache.clearPendingManifest(scope, "11111111-1111-4111-8111-111111111119")
        f.recordStore.release(scope, "old-quarantine")
        for (invalid in listOf(null, JSONObject(receipt.toString()).put("epoch", "other"),
            JSONObject(receipt.toString()).put("scope", "other"),
            JSONObject(receipt.toString()).put("generation", "other"),
            JSONObject(receipt.toString()).put("libraryId", "previous-library"),
            JSONObject(receipt.toString()).put("needsReview", true))) {
            f.keys.syncV2Write(user, "sync-v3-adopted", invalid?.toString())
            assertEquals(0L, f.service.cleanRetiredLegacyCache())
            assertTrue(local.exists())
            assertNotNull(f.recordStore.record(scope, "stale-cas"))
        }
        f.keys.syncV2Write(user, "sync-v3-adopted", receipt.toString())
        f.recordStore.pending(scope, "draft", "keep")
        assertEquals(0L, f.service.cleanRetiredLegacyCache())
        assertEquals("keep", f.recordStore.pendingValue(scope, "draft"))
        assertTrue(local.exists())
        f.recordStore.pending(scope, "draft", null)
        f.recordStore.quarantine(scope, QuarantinedCloudRecord("q", "7", 3, "isolated", "{}"))
        assertEquals(0L, f.service.cleanRetiredLegacyCache())
        assertTrue(local.exists())
        assertEquals("q", f.recordStore.quarantined(scope).single().id)
        f.recordStore.release(scope, "q")
        for ((table, fields) in mapOf(
            "syncv3_pending_body" to "'note','hash'",
            "syncv3_pending_hlc" to "'note','id','token','hlc'",
            "sync3_quarantine" to "'note','id','1','isolated',1,0",
            "sync3_publish_quarantine" to "'note','id','token','isolated',1,0,1,0,''"
        )) {
            db.execSQL("INSERT INTO $table VALUES(?,$fields)", arrayOf(scope))
            assertEquals(table, 0L, f.service.cleanRetiredLegacyCache())
            assertTrue(table, local.exists())
            assertNotNull(table, f.recordStore.record(scope, "stale-cas"))
            db.execSQL("DELETE FROM $table WHERE scope=?", arrayOf(scope))
        }
        f.recordStore.save("another-account", "row", "1", "hash")
        for (name in listOf("oid.part", "oid.object.bad", "oid.local2-0", "metadata.next")) {
            val unfinished = local.parentFile!!.resolve(name).apply { writeText("held") }
            assertEquals(0L, f.service.cleanRetiredLegacyCache())
            assertEquals("held", unfinished.readText())
            assertNotNull(f.recordStore.record(scope, "stale-cas"))
            unfinished.delete()
        }
        assertTrue(f.service.cleanRetiredLegacyCache() >= 5)
        assertFalse(local.exists())
        assertEquals("foreign", foreign.readText())
        assertNotNull(f.recordStore.record("another-account", "row"))
        assertNull(f.recordStore.record(scope, "stale-cas"))
        assertEquals(0L, f.service.cleanRetiredLegacyCache())
    }

}
