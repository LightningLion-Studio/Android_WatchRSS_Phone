package com.lightningstudio.watchrss.phone.syncv2

import android.content.Context
import com.lightningstudio.watchrss.phone.syncv3.SyncV3LegacyNotes
import com.lightningstudio.watchrss.phone.syncv3.SyncV3MigrationPreflight
import com.lightningstudio.watchrss.phone.syncv3.SyncV3SourceManifest
import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.cloud.CloudKeyManager
import com.lightningstudio.watchrss.phone.cloud.CloudHeadReply
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2CommitWindow
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Exception
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.ARTICLE_CONTENT_MARKER_PREFIX
import com.lightningstudio.watchrss.phone.data.local.ArticleContentStore
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.local.hasReadableArticleBody
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.network.CloudHttpDeadline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/** One cumulative budget for ordinary sync work, excluding a staged account action. */
internal class SyncV2RoundBudget(millis: Long) {
    private var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)

    fun remaining(): Long {
        val nanos = deadline - System.nanoTime()
        if (nanos <= 0) throw SyncV2CloudError("sync_timeout")
        return TimeUnit.NANOSECONDS.toMillis(nanos).coerceAtLeast(1)
    }

    suspend fun <T : Any> run(work: suspend () -> T): T {
        val millis = remaining()
        val httpDeadline = CloudHttpDeadline.after(millis)
        try {
            val result = withTimeoutOrNull(millis) { withContext(httpDeadline) { work() } }
                ?: throw SyncV2CloudError("sync_timeout")
            remaining()
            return result
        } catch (error: InterruptedIOException) {
            if (httpDeadline.expired()) throw SyncV2CloudError("sync_timeout")
            remaining()
            throw error
        }
    }

    suspend fun <T> exclude(work: suspend () -> T): T {
        val started = System.nanoTime()
        try {
            return work()
        } finally {
            deadline += System.nanoTime() - started
        }
    }
}

private const val MAX_ARTICLE_MARKER_BYTES = 256

private val V3_FENCE_BLOCKERS = listOf("pendingChoice", "pendingPublish", "pendingAccountAction")

// The SQL probe must keep the same blank-text semantics as Kotlin's reader.
private val articleBodyWhitespace = buildString {
    for (character in Char.MIN_VALUE..Char.MAX_VALUE) {
        if (character.isWhitespace()) append(character)
    }
}

// Return a file marker or a representative value for blank/nonblank inline content.
private fun articleBodyAvailabilitySql(column: String): String = """
    CASE
        WHEN substr($column, 1, ${ARTICLE_CONTENT_MARKER_PREFIX.length}) = '$ARTICLE_CONTENT_MARKER_PREFIX'
             AND length(CAST($column AS BLOB)) <= $MAX_ARTICLE_MARKER_BYTES THEN $column
        WHEN length(CAST(ltrim($column, ?1) AS BLOB)) > 0 THEN '1'
        ELSE ''
    END
""".trimIndent()

/** Host account values come from the currently authenticated v1 client on every request. */
internal class SyncV2PhoneProduct(private val context:Context,private val database:()->PhoneCompanionDatabase,
    private val keys:CloudKeyManager,private val current:()->Account?,
    private val verifyKeys:(Account,Map<Int,ByteArray>)->Unit,private val approved:(String)->Boolean,
    private val enabled:()->Boolean={BuildConfig.SYNC_V2},
    private val signals:()->SyncV2TransportSignals={SyncV2AndroidTransport.sample(context)},
    private val clock:()->Long=android.os.SystemClock::elapsedRealtime,
    private val contentEnabled:Boolean=true,
    private val onAuthenticationResponse:(String,Int,String)->Unit={_,_,_->},
    private val cloudResetSupported: Boolean = false,
    private val onCloudReset: (String, Boolean) -> Unit = { _, _ -> }) {
    data class Account(val userId:String,val backendBaseUrl:String,val legacyDeviceId:String,val epoch:String,val generation:String,
        val bearer:String,val apiKey:String,val deviceAuthorization:String?,val sessionGeneration:Long=0, val resetScope: String? = null) {
        fun owner()=listOf(userId,backendBaseUrl,legacyDeviceId,epoch,generation,sessionGeneration.toString(), resetScope.orEmpty())
        val accountId get()=userId.replace("-","").lowercase()
    }
    data class Result(
        val enabled: Boolean,
        val reason: String? = null,
        val awaitingChoice: Boolean = false,
        val pendingAction: Boolean = false,
        val pendingBodies: Boolean = false,
        val quotaBlocked: Boolean = false,
        val appliedHead: Boolean = false
    )
    private val mutex=Mutex()
    private val generation=SyncV2Lifetime.Generation()
    @Volatile private var opening:SyncV2Lifetime?=null
    @Volatile private var runtime:Runtime?=null
    @Volatile private var announcement:JSONObject?=null
    private val _uiPort=MutableStateFlow<SyncV2PhoneUiPort?>(null)
    val uiPort:StateFlow<SyncV2PhoneUiPort?> = _uiPort
    val productEnabled: Boolean get() = enabled()

    /** Called before v1 credential deletion, even while start is waiting for HTTP. */
    fun release() {
        generation.invalidate()
        opening?.close();runtime?.life?.close()
        opening=null;runtime=null;announcement=null;_uiPort.value=null
    }
    fun observeBootstrap(syncV2: JSONObject?) {
        if (syncV2 == null && announcement != null) release()
    }

    internal fun hasHeadRuntimeFor(userId: String): Boolean = runtime?.account?.userId == userId

    internal fun headOwner(userId: String): List<String>? {
        val live = runtime?.takeIf { it.account.userId == userId } ?: return null
        val owner = live.account.owner()
        return try {
            if (current()?.owner() == owner) owner + live.identity.repoId else null
        } catch (_: IllegalStateException) {
            null
        }
    }

    internal suspend fun probeHead(
        owner: List<String>,
        etag: String?,
        deviceAuthorization: String? = current()?.deviceAuthorization
    ): CloudHeadReply? {
        if (!mutex.tryLock()) return null
        return try {
            val live = runtime ?: return null
            if (headOwner(live.account.userId) != owner) return null
            live.client.accountHead(etag, deviceAuthorization)
        } finally {
            mutex.unlock()
        }
    }

    internal fun hasPendingHeadPublication(owner: List<String>): Boolean {
        val live = runtime ?: return false
        return headOwner(live.account.userId) == owner && live.projection.hasPendingHeadPublication()
    }

    internal fun captureBluetoothWindow(owner: String): B2CommitWindow? {
        val live = runtime?.takeIf { it.account.userId == owner } ?: return null
        val inbox = SyncV2BluetoothInbox(live.projection, context.filesDir)
        return B2CommitWindow(prepareInbox = inbox::prepare, prepareLegacy = inbox::prepareLegacy,
            currentHead = live.projection::bluetoothHeadIsCurrent) {
            if (runtime !== live || current()?.owner() != live.account.owner()) {
                throw B2Exception("AUTH_REVOKED")
            }
            try {
                live.projection.bluetoothVersion()
            } catch (_: IllegalStateException) {
                throw B2Exception("BUSINESS_REJECTED")
            }
        }
    }

    internal fun legacyRollbackWindow(): String? = runtime?.projection?.let {
        it.scope + ":" + it.legacyRollbackGeneration()
    }

    internal fun binaryWindowKey(): String? {
        val live = runtime ?: return null
        return try {
            bluetoothBodyHandoffKey(live.projection.bluetoothVersion().head)
        } catch (_: IllegalStateException) {
            null
        }
    }

    fun captureLegacyMetadata(peer:String,version:Int,cursor:String,payload:JSONObject) {
        if(!enabled() || announcement==null)return
        val live=runtime?:return
        runCatching {live.life.guard {
            live.projection.receiveLegacy(SyncV2Projection.LegacyInput(peer,version,cursor,JSONObject().put("legacy-frame",payload.toString())),null,false)
        }}.onFailure{_uiPort.value?.failed(it)}
    }
    suspend fun sync(
        syncV2: JSONObject?,
        manual: Boolean = false,
        restoreCurrent: Boolean = false,
        expectedUserId: String? = null,
        initializeOnly: Boolean = false,
        roundBudget: SyncV2RoundBudget? = null
    ): Result = withContext(Dispatchers.IO) {
        if(!enabled() || syncV2==null) {
            release()
            return@withContext Result(false,if(!enabled())"feature_disabled"else"not_announced")
        }
        val lockOwner = Any()
        try {
            if (roundBudget == null) mutex.lock(lockOwner) else roundBudget.run { mutex.lock(lockOwner) }
            syncLocked(syncV2, manual, restoreCurrent, expectedUserId, initializeOnly, roundBudget)
        } catch(error:SyncV2CloudError) {
            // A closed v2 gate pauses this round without entering the retired legacy lane.
            if(error.code!="feature_disabled")throw error
            _uiPort.value?.disabled()
            Result(false,"feature_disabled")
        } finally {
            if (mutex.holdsLock(lockOwner)) mutex.unlock(lockOwner)
        }
    }

    internal data class V3FenceHead(
        val books: Map<String, SyncV2BodyCodec.MigrationCarrier>,
        val sourceIds: Map<String, String>,
        val detachedRssState: List<JSONObject>,
        val assets: Map<String, SyncV2BodyCodec.MigrationCarrier> = emptyMap(),
        val source: SyncV3SourceManifest = SyncV3SourceManifest.empty(),
        val frozenNoteCopies: Map<String, SyncV3LegacyNotes.Copy> = emptyMap()
    )

    // Reopen the authenticated projection on a cold start. A free mutex says
    // nothing about operations that survived the previous process.
    internal suspend fun readyForV3Migration(syncV2: JSONObject, userId: String): Boolean = withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) return@withContext false
        try {
            SyncV2CloudClient.runCancellable { migrationBlocker(migrationRuntime(syncV2, userId)) == null }
        } catch (error: SyncV2CloudError) {
            if (error.code !in setOf("current_library_missing", "feature_disabled")) throw error
            false
        } finally {
            mutex.unlock()
        }
    }

    data class RetiredRepository(val cacheName: String? = null, val needsReview: Boolean = false)

    internal suspend fun settleRetiredRepository(userId: String, service: JSONObject?): RetiredRepository =
        mutex.withLock {
            release()
            val account = current()?.takeIf { it.userId == userId } ?: SyncV2Codec.fail("authentication_required")
            fun checkOwner() {
                if (current()?.owner() != account.owner()) SyncV2Codec.fail("authentication_required")
            }
            fun record(name: String) = keys.syncV2Read(userId, name)?.let(::JSONObject)
            fun scoped(name: String) = account.resetScope?.let { "$name/$it" } ?: name
            if (record(scoped("secret/pending")) != null) return@withLock RetiredRepository(needsReview = true)
            val pin = record(scoped("pin")) ?: return@withLock RetiredRepository()
            val scope = SyncV2Codec.scope(pin.getJSONObject("scope"))
            if (account.resetScope != null && account.resetScope != scope) SyncV2Codec.fail("scope_mismatch")
            val repo = JSONObject(scope).getString("repoId")
            val key = record("local/$repo")?.getString("key")?.let { SyncV2Codec.unhex(it, 32) }
                ?: return@withLock RetiredRepository(needsReview = true)
            // Pin installation precedes creation of the encrypted projection on first bootstrap.
            try {
                val clean = SyncV2CloudClient.runCancellable {
                    val db = database().openHelper.writableDatabase
                    val hasState = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='syncv2_state'").use { it.moveToFirst() } &&
                        db.query("SELECT 1 FROM syncv2_state WHERE scope=?", arrayOf(scope)).use { it.moveToFirst() }
                    if (!hasState) return@runCancellable false
                    SyncV2UnconfirmedWrite.recoverExisting(db, scope)
                    SyncV2Retirement(db, scope, account.accountId,
                        pin.getString("descriptorOid"), key).settle(::checkOwner) { device, request ->
                        val pinned = record("service-pin") ?: SyncV2Codec.fail("identity_conflict")
                        val trust = SyncV2ServiceTrust.fromBootstrap(account.accountId, service ?: pinned, pinned) {}
                        try {
                            SyncV2CloudClient(SyncV2Origin.endpoint(account.backendBaseUrl), {
                                val a = current()?.takeIf { it.owner() == account.owner() }
                                    ?: SyncV2Codec.fail("authentication_required")
                                SyncV2CloudClient.Session(a.userId, a.legacyDeviceId, a.epoch, a.generation, scope,
                                    device, a.bearer, a.apiKey, a.deviceAuthorization)
                            }, trust, true, authenticatedBackend = account.backendBaseUrl.toHttpUrl(),
                                onAuthenticationResponse = onAuthenticationResponse).use { client ->
                                client.capabilities()
                                client.requestResult(request)
                            }
                        } catch (error: SyncV2CloudError) {
                            if (error.code != "feature_disabled") throw error
                            JSONObject().put("status", "unavailable")
                        }
                    }
                }
                RetiredRepository(syncV2CacheName(account.backendBaseUrl, account.accountId, repo), !clean)
            } finally { key.fill(0) }
        }

    private fun migrationBlocker(live: Runtime): String? {
        val state = live.projection.state().body
        return V3_FENCE_BLOCKERS.firstOrNull { !state.isNull(it) }
    }

    private fun migrationRuntime(syncV2: JSONObject, userId: String): Runtime {
        val account = current()?.takeIf { it.userId == userId } ?: SyncV2Codec.fail("authentication_required")
        if (runtime?.account?.owner() != account.owner()) release()
        if (runtime?.serviceAnnouncement?.let { it != SyncV2Codec.canonical(syncV2) } == true)
            throw SyncV2CloudError("service_key_changed")
        announcement = JSONObject(syncV2.toString())
        val live = runtime ?: open(account, syncV2, allowCreate = false)
        live.life.check()
        live.keys.refreshAuthenticated(keys, account.userId) { verifyKeys(account, it) }
        return live
    }

    /**
     * A v3 fence freezes v2 publication, so persisted v2 work must settle before the fence is requested.
     * Reconciles a persisted signed publish. Returns null once nothing blocks the fence. Otherwise
     * returns the blocking state field or the error code, and the ordinary v2 round reports it.
     */
    internal suspend fun settleBeforeV3Fence(
        syncV2: JSONObject, userId: String, roundBudget: SyncV2RoundBudget? = null
    ): String? = withContext(Dispatchers.IO) {
        suspend fun settle(): String {
            if (!mutex.tryLock()) return "client_migration_v2_busy"
            try {
                return SyncV2CloudClient.runCancellable {
                    val live = migrationRuntime(syncV2, userId)
                    live.cloud.resumePublish()
                    migrationBlocker(live)?.let { return@runCancellable it }
                    SyncV3MigrationPreflight.localBlocker(database().openHelper.readableDatabase)
                        ?.let { return@runCancellable it }
                    // Inspect the authenticated current metadata, including on cold start.
                    // Do not apply cloud rows to the business tables or publish here.
                    live.cloud.readCurrentResult()
                    migrationBlocker(live) ?: SyncV3MigrationPreflight.cloudBlocker {
                        after -> live.projection.cloudRowsPage(after)
                    }.orEmpty()
                }
            } finally {
                mutex.unlock()
            }
        }
        try {
            (if (roundBudget == null) settle() else roundBudget.run { settle() }).ifEmpty { null }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            syncV2ErrorCode(error) ?: error.javaClass.simpleName.ifBlank { "unknown" }
        }
    }

    /** Read the authenticated v2 control head under the product's own lock. No v2 publication. */
    internal suspend fun followV3Fence(
        syncV2: JSONObject, userId: String, fence: JSONObject
    ): V3FenceHead = withContext(Dispatchers.IO) {
        mutex.withLock {
            SyncV2CloudClient.runCancellable {
                val live = migrationRuntime(syncV2, userId)
                if (migrationBlocker(live) != null)
                    SyncV2Codec.fail("client_migration_v2_busy")

                val head = fence.opt("commitOid") as? String
                val receipt = live.actions.refresh(checkHead = { revision, oid ->
                    verifyV3FenceHead(fence, revision, oid)
                })
                val after = live.projection.state().body
                if (receipt.getBoolean("projectionPaused") || !after.isNull("pendingChoice") ||
                    head != null && after.optJSONObject("appliedAccount")?.optString("oid") != head)
                    SyncV2Codec.fail("client_migration_head_unavailable")
                val control = live.projection.cloudRows()
                if (control.any { it.has(SyncV2NoteWiring.ISOLATED_KEY) })
                    SyncV2Codec.fail("client_migration_head_unavailable")
                val sparse = control.filter { record ->
                    record.getJSONObject("meta").getString("kind") in setOf("source", "rss-state")
                }.map { record ->
                    val meta = record.getJSONObject("meta")
                    record.put("value", SyncV2Business.join(meta.getString("kind"), meta, record.getJSONObject("state")))
                }
                val sources = sparse.filter { it.getJSONObject("meta").getString("kind") == "source" }
                    .associate { record -> record.getJSONObject("value").let { it.getString("url") to it.optString("sourceId") } }
                val cached = mutableSetOf<Pair<String, String>>()
                for ((url, id) in sources) {
                    val canonical = runCatching { com.lightningstudio.watchrss.phone.cloud.CloudRssSourceIdentity.sourceKey(url) }
                        .getOrNull() ?: continue
                    live.projection.accountDatabase.controlQuery("""
                        SELECT articleId FROM phone_articles WHERE rssSourceUrl=? AND
                        (isRead=1 OR readingPositionChangedAt>0 OR favoriteSaved=1 OR watchLaterSaved=1
                         OR favoriteChangedAt>0 OR watchLaterChangedAt>0 OR deletedAt>0)
                    """, arrayOf(url)).use { rows ->
                        while (rows.moveToNext()) {
                            val hash = SyncV2Codec.hex(SyncV2Codec.sha(SyncV2Codec.utf8(rows.getString(0))))
                            cached.add(canonical to hash)
                            if (id.isNotEmpty()) cached.add(id to hash)
                        }
                    }
                }
                val detached = sparse.filter { it.getJSONObject("meta").getString("kind") == "rss-state" }
                    .map { it.getJSONObject("value") }.filter {
                        (it.getString("sourceId") to it.getString("articleIdHash")) !in cached
                    }
                val copies = SyncV3LegacyNotes.fromControl(control)
                V3FenceHead(live.bodies?.migrationCarriers("book").orEmpty(), sources, detached,
                    live.bodies?.migrationCarriers("asset").orEmpty(),
                    source = SyncV3SourceManifest.fromControl(control, copies.keys, copies), frozenNoteCopies = copies)
            }
        }
    }

    private suspend fun syncLocked(
        syncV2: JSONObject, manual: Boolean, restoreCurrent: Boolean, expectedUserId: String?,
        initializeOnly: Boolean, roundBudget: SyncV2RoundBudget?
    ): Result {
        suspend fun prepare(): Runtime {
            val context = kotlin.coroutines.coroutineContext
            return SyncV2CloudClient.runCancellable {
                val account=current()?:SyncV2Codec.fail("authentication_required")
                if (expectedUserId != null && account.userId != expectedUserId) {
                    SyncV2Codec.fail("authentication_required")
                }
                val old=runtime
                if(old!=null && old.account.owner()!=account.owner()) {
                    release()
                }
                announcement = JSONObject(syncV2.toString())
                if(runtime?.serviceAnnouncement?.let{it!=SyncV2Codec.canonical(syncV2)}==true) {
                    val error=SyncV2CloudError("service_key_changed");_uiPort.value?.failed(error);throw error
                }
                val live=runtime?:open(account,syncV2,allowCreate=!restoreCurrent)
                live.life.check()
                live.life.guard {live.keys.refreshAuthenticated(keys,account.userId){verifyKeys(account,it)}}
                live.projection.captureResetSources(context::ensureActive)
                if (initializeOnly) {
                    if (live.signingDeviceId() == null) {
                        // Establish authenticated time before building a new signing binding.
                        live.cloud.readCurrent()
                        live.actions.prepareSigning()
                    }
                }
                live
            }
        }
        val live = if (roundBudget == null) prepare() else roundBudget.run { prepare() }
        if (initializeOnly) return Result(true)
        return try {
            val unchanged=live.round(manual, restoreCurrent, roundBudget)
            suspend fun report() = SyncV2CloudClient.runCancellable {
                if(unchanged)_uiPort.value?.refreshUnchanged() else _uiPort.value?.refresh()
                val pendingBodies=live.bodyResult.pending>0 || live.bodyResult.errors.isNotEmpty() ||
                    (!unchanged && live.hasMissingImportedArticleBody(FileArticleContentStore(context)))
                if(pendingBodies)live.invalidateBodyWatermark()
                val state = live.projection.state().body
                Result(
                    enabled = true,
                    awaitingChoice = !state.isNull("pendingChoice"),
                    pendingAction = !state.isNull("pendingAccountAction") ||
                        !state.isNull("pendingAppliedAck") ||
                        (restoreCurrent && !state.isNull("pendingPublish")),
                    pendingBodies = pendingBodies,
                    quotaBlocked = "quota_exceeded" in live.bodyResult.errors,
                    appliedHead = !state.isNull("account") && state.optJSONObject("appliedAccount")?.optString("oid") ==
                        state.getJSONObject("account").getString("oid") && state.isNull("pendingAppliedAck")
                )
            }
            if (roundBudget == null) report() else roundBudget.run { report() }
        } catch(e:Throwable) {
            live.invalidateBodyWatermark()
            if (e !is CancellationException) _uiPort.value?.failed(e)
            throw e
        }
    }
    private fun open(account:Account,syncV2:JSONObject,allowCreate:Boolean):Runtime {
        val owner=account.owner();val serviceAnnouncement=SyncV2Codec.canonical(syncV2)
        val life=SyncV2Lifetime(generation) {enabled() && announcement?.let{SyncV2Codec.canonical(it)}==serviceAnnouncement && current()?.owner()==owner}
        opening=life
        try {
            life.own(keys.onAccountRelease(account.userId){release()})
            val ring=life.guard {life.own(SyncV2ContentKeys.authenticated(keys,account.userId){verifyKeys(account,it)})}
            val store=SyncV2AccountStore(keys,account.userId,life,account.resetScope)
            val resetScope = account.resetScope?.let(::JSONObject)
            val room = database()
            val db = room.openHelper.writableDatabase
            val resetSources = account.resetScope?.let {
                val depot = File(context.noBackupFilesDir, "cloud-reset/${account.accountId}")
                life.own(SyncV2ResetSources.open(db, store, it, context.filesDir, depot))
            }
            val aliases=SyncV2DeviceAlias(store,account.accountId,account.legacyDeviceId,account.epoch,account.generation)
            val trust=SyncV2ServiceTrust.fromBootstrap(account.accountId,syncV2,store.read("service-pin")){store.write("service-pin",it)}
            val time=life.own(SyncV2TrustedTime(clock))
            val base=SyncV2Origin.endpoint(account.backendBaseUrl)
            fun client(scope:JSONObject,deviceId:String):SyncV2CloudClient=life.own(SyncV2CloudClient(base,{
                life.check();val current=current()?:SyncV2Codec.fail("authentication_required")
                SyncV2CloudClient.Session(current.userId,current.legacyDeviceId,current.epoch,current.generation,SyncV2Codec.scope(scope),deviceId,current.bearer,current.apiKey,current.deviceAuthorization)
            },trust,true,authenticatedBackend=account.backendBaseUrl.toHttpUrl(),trustedTime=time,onAuthenticationResponse=onAuthenticationResponse, cloudResetSupported=cloudResetSupported,
                onCloudReset=onCloudReset))
            val pending=store.pending()
            var capsule:JSONObject?=null
            var discovery=client(resetScope ?: JSONObject().put("repoId","00".repeat(16)).put("libraryEpoch","1").put("contentGeneration","1"),"00".repeat(16))
            var descriptor:JSONObject?=null
            val initRejected=pending?.optBoolean("initRejected")==true
            if(pending==null || initRejected || !allowCreate) {
                discovery.capabilities()
                descriptor=try{discovery.descriptor().takeUnless{it.isNull("descriptor")}}catch(e:SyncV2CloudError){if(e.code!="object_missing")throw e;null}
            }
            if(!allowCreate && descriptor==null)throw SyncV2CloudError("current_library_missing")
            if(initRejected && descriptor==null)SyncV2Codec.fail("object_missing")
            if(descriptor==null) {
                if(resetScope==null && pending==null && store.read("pin")!=null)SyncV2Codec.fail("identity_conflict")
                val candidate=life.guard {
                    val alias=aliases.bootstrap(pending)
                    SyncV2RepoBootstrap.prepareStored(account.accountId,account.legacyDeviceId,account.epoch,account.generation,ring.newestVersion,ring::read,store::pending,store::pending,resetScope) {alias}
                }
                discovery=client(candidate.scope,candidate.descriptor.getJSONObject("body").getString("creatorDeviceId"))
                discovery.capabilities()
                descriptor=try {
                    discovery.repoInit(candidate.descriptor,candidate.recoveryCapsule)
                    capsule=candidate.recoveryCapsule
                    JSONObject().put("descriptor",candidate.descriptor).put("descriptorOid",SyncV2Codec.oid("repo-descriptor",candidate.descriptor)).put("recoveryOid",SyncV2Codec.oid("id-key-recovery",candidate.recoveryCapsule))
                } catch(e:SyncV2CloudError) {
                    if(e.code!="ref_conflict")throw e
                    // Persist the CAS rejection before GET. An unknown outcome still replays exact bytes.
                    life.guard {store.pending((store.pending()?:SyncV2Codec.fail("identity_conflict")).put("initRejected",true))}
                    discovery.descriptor()
                }
            }
            life.check()
            val descriptorBody=descriptor!!.getJSONObject("descriptor").getJSONObject("body")
            if (account.resetScope != null && SyncV2Codec.scope(descriptorBody.getJSONObject("scope")) != account.resetScope) {
                SyncV2Codec.fail("scope_mismatch")
            }
            val wrappingVersion=SyncV2Wire.uint(descriptorBody,"wrappingKeyVersion",4294967295)
            if(wrappingVersion==0L)SyncV2Codec.fail("invalid_schema")
            ring.read(wrappingVersion)
            val recoveryOid=descriptor.getString("recoveryOid")
            val recovery=capsule?:SyncV2Wire.parse(discovery.recovery(recoveryOid),8192,true)
            val identity=life.guard {life.own(store.install(descriptor.getJSONObject("descriptor"),recovery,descriptor.getString("descriptorOid"),recoveryOid,ring))}
            val local=life.guard {store.localKey(identity.repoId).also{raw->life.own(AutoCloseable{raw.fill(0)})}}
            val path=syncV2CacheName(account.backendBaseUrl, account.accountId, identity.repoId)
            val vault=life.guard {life.own(SyncV2SigningVault(store,identity.repoId,File(context.noBackupFilesDir,"syncv2/$path.sequence"),life,aliases.installed(identity.repoId)))}
            if(vault.signerOrNull()!=null)aliases.reconcile(vault,descriptor.getJSONObject("descriptor")) {author->
                client(identity.scope,author.deviceId).use {probe->
                    probe.capabilities();probe.checkpoint()
                    val window=probe.negotiate();val known=probe.signingKeys(window.getString("windowId"))
                    val bindings=known.getJSONArray("bindings");val authors=probe.authors(identity,approved)
                    var registered=false
                    for(i in 0 until bindings.length()) {
                        val binding=bindings.getJSONObject(i);authors.accept(binding,known.getString("revocationRevision"))
                        val b=binding.getJSONObject("body")
                        if(b.getString("deviceId")==author.deviceId) {
                            if(b.getString("keyId")!=author.keyId || b.getString("publicKey")!=SyncV2Codec.b64(SyncV2Codec.unhex(author.publicHex,65)) ||
                                binding.getJSONObject("deviceMapping").getJSONObject("body").getString("legacyDeviceId")!=account.legacyDeviceId)SyncV2Codec.fail("device_alias_recovery_required")
                            registered=true
                        }
                    }
                    if(registered)true else try {
                        probe.registerSigningKey(identity.signingBinding(author,time.now()?:SyncV2Codec.fail("trusted_time_unavailable"),known.getString("revocationRevision")))
                        true
                    } catch(e:SyncV2CloudError) {if(e.code=="invalid_schema")false else throw e}
                }
            }
            val signer=vault.signerOrNull()
            val deviceId=signer?.deviceId?:"00".repeat(16)
            val control=client(identity.scope,deviceId)
            val contentClient=client(identity.scope,deviceId)
            val projection=life.guard {life.own(SyncV2Projection(db,identity,local,true,
                noteSegments=BuildConfig.SYNC_OBJECTS_V2_NOTE_SEGMENTS,lifetime=life,sequenceAllocator=vault::reserve,resetSources=resetSources).also{it.install()})}
            val content=life.guard {life.own(SyncV2ContentStore(File(context.filesDir,"syncv2/$path"),identity.scopeJson,local.copyOf()))}
            val cloud=SyncV2CloudSync(control,identity,projection,approved,ring::read,{time.now()?:System.currentTimeMillis()},context.filesDir)
            val actions=life.guard {life.own(SyncV2AccountActions(control,identity,projection,signer,ring::read,approved,context.filesDir,true,time::now,
                noteSegmentsRead=BuildConfig.SYNC_OBJECTS_V2_NOTE_SEGMENTS,currentKeyVersion={ring.newestVersion},
                // The projection commits on SupportSQLiteDatabase. Notify Room before sending the ACK.
                onBusinessApplied = { room.invalidationTracker.refreshVersionsAsync() }))}
            val worker=SyncV2ContentWorker(contentClient,identity,content,signals,enabled=contentEnabled,clock=clock,now={time.now()?:System.currentTimeMillis()},approvedDevice={device->
                val bindings=projection.state().body.optJSONArray("signingBindings")
                bindings!=null && (0 until bindings.length()).any {index->
                    val b=bindings.getJSONObject(index)
                    b.getJSONObject("body").getString("deviceId")==device && approved(b.getJSONObject("deviceMapping").getJSONObject("body").getString("legacyDeviceId"))
                }
            })
            val articles=signer?.let{SyncV2ArticlePublisher(projection,identity,ring,it,contentClient,content,worker,context.filesDir,life::check,clock)}
            val bodies=signer?.let{SyncV2BodyChannel(projection,identity,ring,it,control,SyncV2BodyRepository(projection.accountDatabase,context.filesDir),
                File(context.filesDir,"syncv2/$path/bodies"),life,approved,signals,{time.now()?:System.currentTimeMillis()})}
            val result=Runtime(account.copy(bearer="",apiKey="",deviceAuthorization=null),life,ring,identity,vault,projection,cloud,actions,control,articles,bodies,time,contentEnabled,serviceAnnouncement)
            life.guard {
                val port=SyncV2PhoneUiPort(this,result)
                life.own(AutoCloseable(port::close))
                runtime=result;_uiPort.value=port;opening=null
            }
            return result
        }catch(e:Throwable){life.close();if(opening===life)opening=null;throw e}
    }
    internal suspend fun <T> action(port:SyncV2PhoneUiPort, refresh: Boolean = true,
        reportFailure: Boolean = true, run:(Runtime)->T):T =
        withRuntimeAction(port, reportFailure) { live ->
            SyncV2CloudClient.runCancellable { run(live).also { if (refresh) port.refresh() } }
        }

    internal suspend fun <T> withRuntimeAction(port: SyncV2PhoneUiPort, reportFailure: Boolean = true,
        run: suspend (Runtime) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            val live=runtime?:SyncV2Codec.fail("authentication_required")
            if(_uiPort.value!==port)SyncV2Codec.fail("authentication_required")
            live.life.check()
            try {
                run(live)
            } catch (error: Throwable) {
                if (reportFailure && error !is CancellationException) port.failed(error)
                throw error
            }
        }
    }
    internal class Runtime(val account:Account,val life:SyncV2Lifetime,val keys:SyncV2ContentKeys,val identity:SyncV2Identity,
        val vault:SyncV2SigningVault,val projection:SyncV2Projection,val cloud:SyncV2CloudSync,val actions:SyncV2AccountActions,
        val client:SyncV2CloudClient,val articles:SyncV2ArticlePublisher?,val bodies:SyncV2BodyChannel?,val time:SyncV2TrustedTime,val contentEnabled:Boolean,val serviceAnnouncement:String) {
        var lastSyncedAt:Long?=null
        var bodyResult=SyncV2BodyChannel.Result(0,emptyList())
        private data class BodyWatermark(val stateVersion: String, val keyVersion: Long, val contentEnabled: Boolean) {
            fun encode() = JSONObject().put("stateVersion", stateVersion).put("keyVersion", keyVersion)
                .put("contentEnabled", contentEnabled)
        }
        private fun bodyWatermark() = projection.bodyWatermark()?.let {
            BodyWatermark(it.getString("stateVersion"), it.getLong("keyVersion"), it.optBoolean("contentEnabled"))
        }
        private fun currentBodyWatermark() = BodyWatermark(actions.foregroundVersion(), keys.newestVersion, contentEnabled)
        fun invalidateBodyWatermark() { projection.saveBodyWatermark(null) }

        fun signingDeviceId():String? {
            life.check();val signer=vault.signerOrNull()?:return null
            val bindings=projection.state().body.optJSONArray("signingBindings")?:return null
            return signer.deviceId.takeIf {id->(0 until bindings.length()).any {index->
                val b=bindings.getJSONObject(index).getJSONObject("body")
                b.optString("deviceId")==id && b.optString("publicKey")==SyncV2Codec.b64(SyncV2Codec.unhex(signer.publicHex,65))
            }}
        }
        // Article recipes can be published, but the phone has no article recipe receiver yet.
        fun hasMissingImportedArticleBody(store: ArticleContentStore): Boolean = life.guard {
            val db = projection.accountDatabase
            val missing = db.controlQuery(
                """SELECT articleId, url, ${articleBodyAvailabilitySql("contentText")}, ${articleBodyAvailabilitySql("contentHtml")}
                    FROM phone_articles
                    WHERE deleted=0 AND independentSaved=1
                    AND (url LIKE '%watchrss.local/import%' OR url LIKE '%watchrss://import/%')""",
                arrayOf(articleBodyWhitespace)
            ).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val url = rows.getString(1)
                        if (ImportedContentIds.isImportedContentUrl(url) &&
                            !hasReadableArticleBody(url, rows.getString(2), rows.getString(3), store)
                        ) add(rows.getString(0))
                    }
                }
            }
            missing.any { id ->
                db.controlQuery("SELECT 1 FROM syncv2_cloud_rows WHERE scope=? AND entity_key=?",
                    arrayOf(projection.scope, identity.entity("article", id))).use { it.moveToFirst() }
            }
        }

        suspend fun round(
            manual: Boolean = false,
            restoreCurrent: Boolean = false,
            outerBudget: SyncV2RoundBudget? = null
        ): Boolean {
            life.check()
            val budget = SyncV2RoundBudget(290_000)
            fun remaining(): Long = minOf(budget.remaining(), outerBudget?.remaining() ?: Long.MAX_VALUE)
            suspend fun <T : Any> bounded(work: () -> T): T {
                suspend fun phase() = budget.run {
                    SyncV2CloudClient.runCancellable(work)
                }
                return if (outerBudget == null) phase() else outerBudget.run { phase() }
            }

            try {
                val (priorBodies, pendingAction) = bounded {
                    val previous = bodyWatermark()
                    invalidateBodyWatermark()
                    prepareRound(restoreCurrent, ::remaining)
                    Pair(previous, !projection.state().body.isNull("pendingAccountAction"))
                }
                if (pendingAction) {
                    if (restoreCurrent) return false
                    suspend fun resume() = budget.exclude {
                        SyncV2CloudClient.runCancellable {
                            // Refresh would invalidate the captured state version before resume.
                            // A restart has not authenticated this HTTP client's capabilities yet.
                            client.ensureCapabilities()
                            if (time.now() == null) client.checkpoint()
                            actions.resume()
                        }
                    }
                    if (outerBudget == null) resume() else outerBudget.exclude { resume() }
                }
                return bounded { finishRound(manual, restoreCurrent, ::remaining, priorBodies) }
            } catch (error: Exception) {
                runCatching { invalidateBodyWatermark() }.exceptionOrNull()?.let(error::addSuppressed)
                if (error is InterruptedIOException || error.message == "budget_paused") remaining()
                throw error
            }
        }

        private fun prepareRound(restoreCurrent: Boolean, remaining: () -> Long) {
            if(vault.signerOrNull()==null) {
                actions.refresh(budgetMillis=remaining())
                SyncV2Codec.fail("signing_state_unavailable")
            }
            // Reconcile the original signed attempt before any new-account or new-source guard.
            if (!restoreCurrent) cloud.resumePublish()
        }

        private fun finishRound(
            manual: Boolean,
            restoreCurrent: Boolean,
            remaining: () -> Long,
            priorBodies: BodyWatermark?
        ): Boolean {
            // Refresh verifies the current head and applies it. A second read before refresh
            // repeats the checkpoint and signing-key requests on every foreground catch-up.
            val refresh=actions.refresh(budgetMillis = remaining()) { status ->
                if (restoreCurrent && status == "empty-account") {
                    throw SyncV2CloudError("current_library_missing")
                }
                if (signingDeviceId() == null) actions.prepareSigning()
            }
            if(!restoreCurrent && refresh.getBoolean("unchanged") &&
                priorBodies==currentBodyWatermark() &&
                priorBodies?.stateVersion==refresh.getString("stateVersion")) {
                lastSyncedAt=time.now()
                projection.saveBodyWatermark(priorBodies.encode())
                return true
            }

            // Capture before body discovery so a concurrent business or file write
            // cannot be stamped as checked by this round.
            val bodyStart=currentBodyWatermark()
            val referenceErrors=if(contentEnabled)life.guard{bodies?.refreshReferences()?:emptyList()}else emptyList()
            if((refresh.getBoolean("projectionPaused") || !projection.isWindowComplete()) &&
                projection.runWindow(budgetMillis=remaining()).paused)SyncV2Codec.fail("budget_paused")
            val resetAdditions = !restoreCurrent && projection.prepareResetPublication()
            if (resetAdditions && !projection.isWindowComplete() &&
                projection.runWindow(budgetMillis = remaining()).paused) SyncV2Codec.fail("budget_paused")
            var st=projection.state()
            if (!st.body.isNull("pendingChoice") || (restoreCurrent && !st.body.isNull("pendingPublish"))) return false
            val unacknowledged = st.revision != st.body.optString("acknowledgedLocalRevision", "0")
            if (restoreCurrent) {
                if (unacknowledged || st.body.optBoolean("unknownEditBase")) {
                    projection.requestConcurrentChoice()
                } else {
                    actions.flushAppliedAck()
                    val result = bodies?.sync(manual, downloadOnly = true) ?: SyncV2BodyChannel.Result(0, emptyList())
                    bodyResult = SyncV2BodyChannel.Result(result.pending + referenceErrors.size,
                        (referenceErrors + result.errors).distinct())
                    if (projection.state().body.isNull("pendingAppliedAck")) lastSyncedAt = time.now()
                }
                return false
            }
            val localDirty=unacknowledged || st.body.isNull("activeGeneration")
            val restoredOriginals = actions.restoredOriginalIds()
            val bodyPublications = restoredOriginals + if (contentEnabled) bodies?.pendingPublications().orEmpty() else emptySet()
            val dirty = localDirty || bodyPublications.isNotEmpty() || projection.publicationIds().isNotEmpty()
            if(dirty) {
                val publicationRevision=st.revision
                val accountHead=st.body.optJSONObject("account")
                if(!resetAdditions && localDirty && accountHead!=null && (st.body.optBoolean("unknownEditBase") || st.body.optJSONObject("editBase")?.optString("accountOid")!=accountHead.getString("oid"))) {
                    projection.requestConcurrentChoice();return false
                }
                actions.prepareSigning()
                try {
                    cloud.publishIndex(vault.signer, keys.read(keys.newestVersion), keys.newestVersion,
                        publicationRevision, resetAdditions, bodyPublications,
                        prepareContent = if (contentEnabled) { ids, held ->
                            val contentIds = ids?.filterTo(linkedSetOf()) {
                                projection.accountCatalog.kindOf(it) in setOf("article", "book", "asset")
                            }
                            if (contentIds?.isEmpty() == true) false else {
                                bodies?.bindPrepared(contentIds, held)
                                if (client.contentWriteAllowed() && !articles!!.runPage(remaining(), contentIds, held)) {
                                    SyncV2Codec.fail("budget_paused")
                                }
                                true
                            }
                        } else null,
                        observePublished = { hint -> actions.refresh(budgetMillis = remaining(), published = hint) }
                    )
                } catch (error: SyncV2ProtocolError) {
                    if (error.code != "merge_unavailable" || projection.state().body.isNull("pendingChoice")) throw error
                    return false
                }
            } else actions.flushAppliedAck()
            if(contentEnabled) {
                val result=bodies?.sync(manual)?:SyncV2BodyChannel.Result(0,emptyList())
                bodyResult=SyncV2BodyChannel.Result(result.pending+referenceErrors.size,(referenceErrors+result.errors).distinct())
            }
            st=projection.state()
            if(!st.body.isNull("appliedAccount") && st.body.isNull("pendingAppliedAck"))lastSyncedAt=time.now()
            if(bodyResult.pending==0 && bodyResult.errors.isEmpty() && projection.isUnchangedAccount(st) &&
                bodyStart==currentBodyWatermark())projection.saveBodyWatermark(bodyStart.encode())
            return false
        }
    }
}

internal fun verifyV3FenceHead(fence: JSONObject, serverRevision: String, commitOid: String?) {
    val expectedRevision = fence.getString("serverRevision")
    if (SyncV2Codec.d64(expectedRevision) != SyncV2Codec.d64(serverRevision) ||
        (fence.opt("commitOid") as? String) != commitOid) {
        SyncV2Codec.fail("client_migration_head_unavailable")
    }
}
