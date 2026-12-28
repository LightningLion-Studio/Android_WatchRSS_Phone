package com.lightningstudio.watchrss.phone.cloud

import com.lightningstudio.watchrss.phone.offline.DownloadPriority
import com.lightningstudio.watchrss.phone.offline.DownloadPriorityGate

/** The current bulk chunk may finish; subsequent chunks wait for foreground readers & catalog sync. */
internal class CloudReadingPriority(
    private val gate: DownloadPriorityGate = DownloadPriorityGate()
) {
    suspend fun <T> foreground(block: suspend () -> T): T =
        gate.withCatalogOrForeground(block)

    suspend fun awaitBackgroundTurn() {
        gate.awaitTurn(DownloadPriority.BACKGROUND_FULL_PREFETCH)
    }
}
