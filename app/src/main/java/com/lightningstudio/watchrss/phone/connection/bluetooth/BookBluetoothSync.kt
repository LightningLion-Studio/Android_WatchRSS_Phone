package com.lightningstudio.watchrss.phone.connection.bluetooth

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.lightningstudio.watchrss.phone.data.book.*
import com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec
import org.json.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64

/** Bounded display title is authorized for local diagnostics; never body, URL or exception text. */
data class BookSyncIssue(val bookIdPrefix:String,val code:String,val title:String?=null,val reason:String=code) {
    internal companion object {
        fun displayTitle(raw:Any?):String?=(raw as? String)?.replace(Regex("[\\p{Cc}\\p{Cf}]")," ")?.trim()?.take(120)?.takeIf{it.isNotBlank()}
    }
}

/** The same immutable package used in WRSS. Exchange is the existing authenticated/paired session. */
internal class BookBluetoothSync(private val store:ImportedBookStore,private val deviceId:String,
    private val staging:File,private val exchange:suspend(JSONObject)->JSONObject) {
    private var deltaPeer:String?=null
    private var appliedExchange:(suspend(JSONObject,(JSONObject)->Unit)->BluetoothSyncExchange)?=null
    private val titles=mutableMapOf<String,String>()
    private val rejected=linkedSetOf<String>()
    private val itemIssues=mutableListOf<BookSyncIssue>()
    val issues:List<BookSyncIssue> get()=itemIssues.toList()
    val booksComplete:Boolean get()=itemIssues.isEmpty()
    var diagnosticItem:(String,String,String)->Unit={_,_,_->}
    var onIssue:(BookSyncIssue)->Unit={}
    private fun reject(id:String,code:String,reason:String=code) {
        if(!rejected.add(id))return
        val issue=BookSyncIssue(id.takeIf{it.matches(Regex("[0-9a-f]{64}"))}?.take(8)?:"invalid",code,titles[id],reason)
        itemIssues+=issue;trace("book-item-isolated:id=${issue.bookIdPrefix}:code=$code:reason=$reason");onIssue(issue)
    }
    var checkOwner: () -> Unit = {}
    var admitOwnerCommit: () -> Unit = {}
    var commitOwner: (suspend (suspend () -> Int) -> Int)? = null

    private suspend fun write(block: suspend () -> Int): Int = commitOwner?.invoke(block) ?: block()
    var rollbackWindow: () -> String? = { null }
    var domainFastPath = false
    var resumeChunks=false
    var onApplied:(Int)->Unit={}
    var onProgress:(Int)->Unit={}
    var trace:(String)->Unit={}
    fun enableReadingDelta(peer:String,exchange:suspend(JSONObject,(JSONObject)->Unit)->BluetoothSyncExchange):BookBluetoothSync {
        require(peer.isNotBlank());deltaPeer=peer;appliedExchange=exchange;return this
    }
    private fun recordApplied(count:Int){if(count>0)onApplied(count)}
    private fun metadataReceipt(value:JSONObject):String = BookSync.canonical(JSONObject().apply {
        listOf("bookId","fingerprint","title","chapterCount","deletedChapters","deletionClock",
            "deleted","deletedAt","updatedAt","sourceDeviceId").forEach { put(it,value.get(it)) }
        put("sourceUrl",value.optString("sourceUrl"));put("kind",value.optString("kind"))
    })
    private fun request(phase:String)=JSONObject().put("action","syncBooks").put("version",1).put("deviceId",deviceId).put("phase",phase)
    private suspend fun send(request:JSONObject):JSONObject {
        currentCoroutineContext().ensureActive()
        checkOwner()
        return exchange(request).also {
            currentCoroutineContext().ensureActive()
            checkOwner()
            require(it.optBoolean("success")&&it.optString("action")=="syncBooks"&&it.optInt("version")==1) {"手表书籍同步失败"}
        }
    }
    private suspend fun localManifests(readingOnly: Boolean = false) = store.legacyBluetoothManifests(readingOnly) { id, title, reason ->
        BookSyncIssue.displayTitle(title)?.let { titles[id] = it }
        reject(id, "book_manifest_invalid", reason)
    }
    suspend fun sync(syncBooks:Boolean=true,syncReading:Boolean=true):Int {
        rejected.clear();itemIssues.clear();titles.clear()
        val previous=store.onDiagnostic
        store.onDiagnostic={trace(it)}
        return try { syncWindow(syncBooks,syncReading) } finally {store.onDiagnostic=previous}
    }
    private suspend fun syncWindow(syncBooks:Boolean,syncReading:Boolean):Int {
        var applied=0
        var peerReadingDelta=true
        var lastReportedPercent = -1
        fun reportStageProgress(percent: Int) {
            val clamped = percent.coerceIn(0, 100)
            if (clamped > lastReportedPercent) {
                lastReportedPercent = clamped
                onProgress(clamped)
            }
        }
        if(syncBooks) {
        var started=System.nanoTime()
        val local=localManifests()
        local.forEach{state->BookSyncIssue.displayTitle(state.opt("title"))?.let{titles[state.getString("bookId")]=it}}
        trace("manifest-prepared:books=${local.size}:ms=${(System.nanoTime()-started)/1_000_000}")
        val response=send(request("manifest").put("books",JSONArray(local)).put("supportsBookSyncV1",true).put("supportsBookReadingDeltaV1",true))
        peerReadingDelta=response.opt("supportsBookReadingDeltaV1")!=false && response.opt("supportsBookSyncV1")!=false
        started=System.nanoTime()
        require(response.getString("phase")=="manifest")
        val candidates=response.getJSONArray("books").let {a->(0 until a.length()).mapNotNull{index->
            val raw=a.optJSONObject(index)
            val id=raw?.optString("bookId").orEmpty()
            BookSyncIssue.displayTitle(raw?.opt("title"))?.let{titles.putIfAbsent(id,it)}
            try {validateBookPackage{if(raw==null)throw InvalidBookPackageException("manifest_not_object");raw.also(BookSync::validateBluetooth)}}
            catch(e:InvalidBookPackageException){reject(id,"book_manifest_invalid",e.reason);null}
        }}
        candidates.groupBy{it.getString("bookId")}.filterValues{it.size>1}.keys.forEach{reject(it,"book_manifest_invalid","manifest_duplicate_book_id")}
        val remote=candidates.filter{it.getString("bookId") !in rejected}
        var metadataApplied=0
        val sentMetadata=local.associateBy { it.getString("bookId") }
        remote.forEach { state ->
            sentMetadata[state.getString("bookId")]?.let { sent ->
                if (sent.optJSONObject("lifecycle")?.let(BookSync::canonical) != state.optJSONObject("lifecycle")?.let(BookSync::canonical)) {
                    reject(state.getString("bookId"), "book_manifest_invalid", "manifest_lifecycle_mismatch")
                    return@forEach
                }
                val receipt = metadataReceipt(sent)
                if (metadataReceipt(state) == receipt) currentCoroutineContext()[LibrarySyncRecovery]
                    ?.confirmedProgress("sendBookMetadata", CloudSnapshotCodec.sha256(receipt.toByteArray()))
            }
            try {val count=write { store.merge(state, checkOwner) };metadataApplied+=count;applied+=count;recordApplied(count)}
            catch(e:InvalidBookPackageException){reject(state.getString("bookId"),"book_manifest_invalid",e.reason)}
        }
        trace("manifest-merged:books=${remote.size}:applied=$metadataApplied:ms=${(System.nanoTime()-started)/1_000_000}")
        reportStageProgress(5)
        started=System.nanoTime()
        val byId=local.associateBy{it.getString("bookId")}
        val missing=response.getJSONArray("missingBookIds")
        val validUploadIds = mutableListOf<String>()
        for (i in 0 until missing.length()) {
            val id = missing.optString(i)
            if (id in rejected) continue
            val state = byId[id]
            if (state == null || state.getBoolean("deleted") || !state.getBoolean("contentAvailable")) {
                reject(id, "book_manifest_invalid", when {
                    state == null -> "manifest_requested_unknown_book"
                    state.getBoolean("deleted") -> "manifest_requested_deleted_book"
                    else -> "manifest_requested_body_unavailable"
                })
                continue
            }
            validUploadIds += id
        }
        val pullCandidates = remote.filter {
            it.getString("bookId") !in rejected && !it.getBoolean("deleted") &&
                it.opt("contentAvailable") == true && store.packageFile(it.getString("bookId")) == null
        }
        val uploadStart = 5
        val uploadEnd = if (pullCandidates.isEmpty()) 90 else 48
        val pullStart = if (validUploadIds.isEmpty()) 5 else 48
        val pullEnd = 90
        val uploadTotal = validUploadIds.size.coerceAtLeast(1)
        for ((uploadIndex, id) in validUploadIds.withIndex()) {
            val state = byId.getValue(id)
            val (file, packageHash) = requireNotNull(store.packageForSync(id))
            val count = ((file.length() + CHUNK - 1) / CHUNK).toInt()
            val size = file.length()
            val fingerprint = state.getString("fingerprint")
            val missingIndices = if (resumeChunks) {
                val status = send(request("missingChunks").put("bookId",id).put("fingerprint",fingerprint)
                    .put("packageSha256",packageHash).put("byteCount",size))
                require(status.getString("phase")=="missingChunks" && status.getString("bookId")==id &&
                    status.getString("packageSha256")==packageHash && status.getLong("byteCount")==size)
                val missing = status.getJSONArray("missing")
                require(missing.length() <= count)
                List(missing.length()) { missing.getInt(it).also { index -> require(index in 0 until count) } }
                    .also { require(it.zipWithNext().all { (before,after) -> before < after }) }
            } else (0 until count).toList()
            val bookStart = uploadStart + ((uploadEnd - uploadStart).toDouble() * uploadIndex / uploadTotal)
            val bookEnd = uploadStart + ((uploadEnd - uploadStart).toDouble() * (uploadIndex + 1) / uploadTotal)
            val alreadyPresent = (count - missingIndices.size).coerceAtLeast(0)
            if (alreadyPresent > 0 && count > 0) {
                reportStageProgress((bookStart + (bookEnd - bookStart) * alreadyPresent / count).toInt())
            }
            RandomAccessFile(file,"r").use { input ->
                for ((position,index) in missingIndices.withIndex()) {
                    input.seek(index.toLong() * CHUNK)
                    val bytes = ByteArray(minOf(CHUNK.toLong(),size-input.filePointer).toInt())
                    input.readFully(bytes)
                    val ack=send(request("body").put("bookId",id).put("fingerprint",fingerprint).put("packageSha256",packageHash)
                        .put("byteCount",size).put("chunkIndex",index).put("chunkCount",count).put("dataBase64",Base64.getEncoder().encodeToString(bytes)).apply {
                            if (resumeChunks && position == missingIndices.lastIndex) put("finishingMissingBody",true)
                        })
                    require(ack.getString("phase")=="body"&&ack.getBoolean("received"))
                    if(position==missingIndices.lastIndex)require(ack.getBoolean("complete"))
                    currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress("sendBookChunk", "$id|$packageHash|$index")
                    val completedChunks = alreadyPresent + position + 1
                    val fraction = if (count <= 0) 1.0 else completedChunks.toDouble() / count.toDouble()
                    reportStageProgress((bookStart + (bookEnd - bookStart) * fraction).toInt())
                }
            }
        }
        staging.mkdirs()
        val pullTotal = pullCandidates.size.coerceAtLeast(1)
        for((pullIndex, state) in pullCandidates.withIndex()) {
            val id=state.getString("bookId");if(store.packageFile(id)!=null)continue
            val fingerprint = state.getString("fingerprint")
            var tmp: File? = null
            var deleteAfter = !resumeChunks
            val bookStart = pullStart + ((pullEnd - pullStart).toDouble() * pullIndex / pullTotal)
            val bookEnd = pullStart + ((pullEnd - pullStart).toDouble() * (pullIndex + 1) / pullTotal)
            try {
                val info = if (resumeChunks) send(request("packageInfo").put("bookId",id).put("fingerprint",fingerprint))
                    else send(request("pull").put("bookId",id).put("chunkIndex",0))
                val (expectedSha, expectedSize) = validateBookPackage {
                    require(info.getString("phase") == if (resumeChunks) "packageInfo" else "body")
                    require(info.getString("bookId")==id && info.getString("fingerprint")==fingerprint)
                    val digest = info.getString("packageSha256")
                    val bytes = BookSync.integer(info, "byteCount")
                    require(digest.matches(Regex("[0-9a-f]{64}")) && bytes in 1..536870912L)
                    digest to bytes
                }
                val count = ((expectedSize+CHUNK-1)/CHUNK).toInt()
                val partial = if (resumeChunks) File(staging,"$id-$expectedSha-$expectedSize.part").also { path ->
                    staging.listFiles()?.filter { it.name.startsWith("$id-") && it != path }?.forEach(File::delete)
                } else File.createTempFile("book-pull-",".part",staging)
                tmp = partial
                RandomAccessFile(partial,"rw").use { out ->
                    val prefix = out.length().let { if (it == expectedSize) it else it / CHUNK * CHUNK }
                    validateBookPackage { require(prefix in 0..expectedSize) }
                    out.setLength(prefix)
                    out.seek(prefix)
                    val first = if (prefix==expectedSize) count else (prefix/CHUNK).toInt()
                    if (first > 0 && count > 0) {
                        reportStageProgress((bookStart + (bookEnd - bookStart) * first / count).toInt())
                    }
                    for (index in first until count) {
                        val chunk = if (!resumeChunks && index==0) info else
                            send(request("pull").put("bookId",id).put("chunkIndex",index).apply {
                                if(resumeChunks)put("packageSha256",expectedSha).put("byteCount",expectedSize)
                            })
                        val data = validateBookPackage {
                            require(chunk.getString("phase")=="body"&&chunk.getString("bookId")==id&&chunk.getString("fingerprint")==fingerprint&&chunk.getInt("chunkIndex")==index)
                            require(chunk.getString("packageSha256")==expectedSha&&chunk.getLong("byteCount")==expectedSize&&chunk.getInt("chunkCount")==count)
                            Base64.getDecoder().decode(chunk.getString("dataBase64")).also {
                                require(it.size==minOf(CHUNK.toLong(),expectedSize-index.toLong()*CHUNK).toInt())
                            }
                        }
                        out.write(data)
                        if (resumeChunks) out.fd.sync()
                        currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress("receiveBookChunk", "$id|$expectedSha|$index")
                        val fraction = if (count <= 0) 1.0 else (index + 1).toDouble() / count.toDouble()
                        reportStageProgress((bookStart + (bookEnd - bookStart) * fraction).toInt())
                    }
                }
                val digest = MessageDigest.getInstance("SHA-256")
                partial.inputStream().use { input ->
                    val buffer = ByteArray(CHUNK)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer,0,n)
                    }
                }
                validateBookPackage {require(partial.length()==expectedSize&&digest.digest().joinToString(""){"%02x".format(it)}==expectedSha)}
                val owner = currentCoroutineContext()
                val revision = BookPackageFiles.Revision(expectedSha, expectedSize)
                store.receiveVerifiedPackage(id, partial, revision, admitOwnerCommit, commitOwner) {
                    owner.ensureActive()
                    checkOwner()
                }.let { applied += it; recordApplied(it) }
                deleteAfter = true
            } catch(e:InvalidBookPackageException) {
                deleteAfter = true
                reject(id,"book_package_invalid",e.reason)
            } finally {
                if (deleteAfter) tmp?.delete()
            }

        }
        if (domainFastPath && booksComplete && missing.length() > 0) {
            val confirmed = send(request("manifest").put("books", JSONArray(localManifests()))
                .put("supportsBookSyncV1", true).put("supportsBookReadingDeltaV1", true))
            require(confirmed.optString("phase") == "manifest" &&
                confirmed.getJSONArray("missingBookIds").length() == 0) { "手表未确认书籍落盘" }
        }
        for(id in (remote.asSequence()+local.asSequence()).map{it.getString("bookId")}.filter{it !in rejected}.distinct())diagnosticItem(id,"applied","none")
        trace("packages-ready:ms=${(System.nanoTime()-started)/1_000_000}")
        reportStageProgress(95)
        }
        if(!syncReading) {
            reportStageProgress(100)
            return applied
        }
        // A filtered reading set cannot acknowledge a full peer root. Keep the journal intact for repair.
        if (!syncBooks) localManifests(readingOnly = true)
        if(deltaPeer!=null && peerReadingDelta && booksComplete) {
            return (applied+BookReadingDeltaSync(store,deviceId,requireNotNull(deltaPeer),::send,requireNotNull(appliedExchange),onApplied,trace,
                rollbackWindow, checkOwner, admitOwnerCommit, commitOwner).sync()).also {
                reportStageProgress(100)
            }
        }
        val localReading=store.readingStates().filterNot { it.getString("bookId") in rejected }
        var localOffset=0;var remoteOffset=0L;var more=true
        do {
            val batch=localReading.drop(localOffset).take(100);localOffset+=batch.size
            val page=send(request("reading").put("states",JSONArray(batch)).put("after",remoteOffset))
            require(page.getString("phase")=="reading")
            val rows=page.getJSONArray("states");require(rows.length()<=100)
            val incoming=(0 until rows.length()).map { rows.getJSONObject(it) }
                .filterNot { it.optString("bookId") in rejected }.onEach(BookSync::validateReading)
            more=page.getBoolean("hasMore");val next=BookSync.integer(page,"nextAfter");require(next>=remoteOffset&&(!more||next>remoteOffset))
            write { store.mergeReadingBatch(incoming, checkOwner) }.let{applied+=it;recordApplied(it)};remoteOffset=next
        }while(localOffset<localReading.size||more)
        reportStageProgress(100)
        return applied
    }
    companion object {const val CHUNK=65536}
}
