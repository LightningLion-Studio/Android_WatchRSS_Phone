package com.lightningstudio.watchrss.phone.connection.bluetooth

import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.importer.WebArticleImporter
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds

/** Normalize only the wire copy. Frozen v14 receivers trim these fields before checking the digest. */
private fun PhoneArticleEntity.wireCopy(id: String): PhoneArticleEntity {
    val link = url.trim()
    return copy(
        articleId = id, url = link, sourceDeviceId = sourceDeviceId.trim(),
        title = title.trim().ifBlank { link }, siteName = siteName.trim(), excerpt = excerpt.trim(),
        imageUrl = imageUrl?.trim()?.ifBlank { null }, rssSourceUrl = rssSourceUrl?.trim()?.ifBlank { null },
        rssSourceTitle = rssSourceTitle?.trim()?.ifBlank { null }
    )
}

/** A local cache receipt still describes the stored row. Only the outbound manifest is normalized. */
internal fun PhoneArticleEntity.bluetoothMetadataHash(storedHash: String): String {
    val wire = wireCopy(articleId)
    return if (wire == this && storedHash.isNotBlank()) storedHash else ArticleSyncBody.metadataHashFor(wire)
}

/** Identity-only rows never supply article metadata. Full rows also support rewriting legacy URL IDs. */
internal class BluetoothArticleIdentityProjection private constructor(
    private val byId: MutableMap<String, Identity>,
    aliases: Map<String, String>,
    private val canonical: Boolean,
    legacyIds: Map<String, String>
) {
    internal data class Identity(
        val articleId: String, val url: String, val rssSourceUrl: String?,
        val metadata: PhoneArticleEntity? = null
    )

    constructor(rows: List<PhoneArticleEntity>, aliases: Map<String, String>, canonical: Boolean) : this(
        rows.associateTo(linkedMapOf()) { it.articleId to Identity(it.articleId, it.url, it.rssSourceUrl, it) },
        aliases, canonical, emptyMap()
    )

    companion object {
        fun indexed(rows: List<Identity>, aliases: Map<String, String>, legacyIds: Map<String, String>) =
            BluetoothArticleIdentityProjection(rows.associateByTo(linkedMapOf()) { it.articleId },
                aliases, true, legacyIds)
    }

    private val legacy=legacyIds.toMutableMap()
    private fun legacyId(row:Identity)=legacy[row.articleId]?:WebArticleImporter.stableArticleId(row.url)
    private val aliases=aliases.toMutableMap()
    private val publicRows get()=byId.values.filter { !it.rssSourceUrl.isNullOrBlank() && !ImportedContentIds.isImportedContentUrl(it.rssSourceUrl) &&
        !ImportedContentIds.isImportedContentUrl(it.url) }
    private var publicIds=publicRows.mapTo(hashSetOf()){it.articleId}
    private var aliasesById=aliases.entries.groupBy({it.value},{it.key})
    // The URL hash may be a real independently saved article. It is only an alias
    // when unoccupied, including after a previously migrated ID is used again.
    private fun uniqueAliases() = publicRows.groupBy(::legacyId)
        .filter { (old, rows) ->
            val target = aliases[old]?.takeIf { it in byId }
            old !in byId && rows.size == 1 && (target == null || target == rows.single().articleId)
        }
        .mapValues { it.value.single().articleId }
    private var unambiguousLegacy = uniqueAliases()
    fun acceptAliases(migrations:Map<String,String>) {
        if(migrations.isEmpty())return
        for((old,id) in migrations) {
            legacy.remove(old)?.let { if (id !in byId) legacy[id] = it }
            byId.remove(old)?.let { row ->
                if (id !in byId) byId[id] = row.copy(articleId = id, metadata = row.metadata?.copy(articleId = id))
            }
            aliases[old]=id
        }
        publicIds=publicRows.mapTo(hashSetOf()){it.articleId}
        aliasesById=aliases.entries.groupBy({it.value},{it.key})
        unambiguousLegacy = uniqueAliases()
    }
    fun local(id:String):String = if (id in byId) id else aliases[id]?.takeIf { it in byId } ?: unambiguousLegacy[id] ?: id
    fun wire(id:String):String {
        val row=byId[local(id)]?:return id
        return if(!canonical && unambiguousLegacy[legacyId(row)]==row.articleId) legacyId(row)else row.articleId
    }
    fun outgoing(article:PhoneArticleEntity):PhoneArticleEntity {
        val projected = article.wireCopy(wire(article.articleId))
        if(projected==article)return article
        return projected.copy(syncMetadataHash=ArticleSyncBody.metadataHashFor(projected))
    }
    fun incoming(article:PhoneArticleEntity):PhoneArticleEntity {
        val id=local(article.articleId)
        return if(id==article.articleId)article else article.copy(articleId=id,syncMetadataHash="")
    }
    private fun legacyIds(row: Identity?, id: String): List<String> {
        if (!canonical || row == null || row.articleId !in publicIds) return emptyList()
        val old = legacyId(row).takeIf { unambiguousLegacy[it] == row.articleId }
        return (aliasesById[row.articleId].orEmpty() + listOfNotNull(old))
            .filter { it != id && it !in byId }.distinct()
    }

    /** Used before batching, so alias bytes count toward the frame limit. */
    fun outgoingAliases(articles:List<PhoneArticleEntity>):Map<String,List<String>> = articles.associate {
        it.articleId to legacyIds(byId[local(it.articleId)],it.articleId)
    }.filterValues { it.isNotEmpty() }

    fun manifest(entry:ArticleSyncManifestEntry):ArticleSyncManifestEntry {
        val id = wire(entry.articleId)
        val row = byId[local(entry.articleId)]
        val metadata = row?.metadata?.wireCopy(id)
        return entry.copy(
            articleId = id,
            sourceDeviceId = metadata?.sourceDeviceId ?: entry.sourceDeviceId,
            metadataHash = metadata?.let(ArticleSyncBody::metadataHashFor) ?: entry.metadataHash,
            legacyArticleIds = legacyIds(row, id)
        )
    }
    fun localManifest(entry:ArticleSyncManifestEntry)=entry.copy(articleId=local(entry.articleId))
    fun request(request:ArticleBodyRequest)=request.copy(articleId=wire(request.articleId))
    fun incoming(payload:ChunkedArticlePayload)=payload.copy(article=incoming(payload.article))
}
