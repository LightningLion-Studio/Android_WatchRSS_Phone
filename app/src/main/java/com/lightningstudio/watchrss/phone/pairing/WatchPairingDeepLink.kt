package com.lightningstudio.watchrss.phone.pairing

import android.content.Intent

/**
 * Extractor and normalizer for external `wrss-pair:` DeepLink intents.
 *
 * Only normalizes the scheme prefix to lowercase while preserving the case-sensitive payload.
 */
object WatchPairingDeepLink {
    const val SCHEME = "wrss-pair"
    private const val PREFIX = "$SCHEME:"

    fun extractRawUri(intent: Intent?): String? {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return null
        val data = intent.data
        if (data != null && !data.scheme.equals(SCHEME, ignoreCase = true)) return null
        val raw = intent.dataString ?: data?.toString() ?: return null
        return normalize(raw)
    }

    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (!trimmed.startsWith(PREFIX, ignoreCase = true)) return null
        return PREFIX + trimmed.substring(PREFIX.length)
    }
}
