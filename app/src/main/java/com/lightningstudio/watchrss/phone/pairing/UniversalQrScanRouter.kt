package com.lightningstudio.watchrss.phone.pairing

/**
 * Resolved destination for a QR payload scanned by the universal QR scanner.
 *
 * New QR capabilities (e.g. RSS URLs, login QR codes, note links) can add new subtypes here
 * and register a matching [UniversalQrScanHandler] in [UniversalQrScanRouter.defaultHandlers].
 */
sealed interface UniversalQrScanRoute {
    /** Valid Watch online pairing QR descriptor parsed by [WatchPairingQr.parse]. */
    class WatchPairing(val qr: WatchPairingQr) : UniversalQrScanRoute {
        override fun toString(): String = "WatchPairing($qr)"
    }

    /** Any QR payload not recognized (or expired/invalid) by the registered handlers. */
    data class Unsupported(
        val rawText: String,
        val message: String = DEFAULT_UNSUPPORTED_MESSAGE
    ) : UniversalQrScanRoute {
        override fun toString(): String = "Unsupported(length=${rawText.length}, message=$message)"
    }

    companion object {
        const val DEFAULT_UNSUPPORTED_MESSAGE = "暂仅支持手表扫码配对"
    }
}

/**
 * Pluggable matcher for a single QR code capability.
 * Return a non-null [UniversalQrScanRoute] to claim the payload, or `null` to pass to the next handler.
 */
fun interface UniversalQrScanHandler {
    fun match(rawText: String, nowMillis: Long): UniversalQrScanRoute?
}

/**
 * Extensible universal QR scan dispatcher.
 *
 * Evaluates registered [handlers] in order and falls back to [UniversalQrScanRoute.Unsupported]
 * with a user-friendly message when no handler claims the scanned payload.
 */
class UniversalQrScanRouter(
    private val handlers: List<UniversalQrScanHandler> = defaultHandlers(),
    private val now: () -> Long = System::currentTimeMillis,
    private val unsupportedMessage: String = UniversalQrScanRoute.DEFAULT_UNSUPPORTED_MESSAGE
) {
    fun route(rawText: String, nowMillis: Long = now()): UniversalQrScanRoute {
        val normalized = rawText.trim()
        if (normalized.isEmpty()) {
            return UniversalQrScanRoute.Unsupported(
                rawText = rawText,
                message = unsupportedMessage
            )
        }
        for (handler in handlers) {
            handler.match(normalized, nowMillis)?.let { return it }
        }
        return UniversalQrScanRoute.Unsupported(
            rawText = normalized,
            message = unsupportedMessage
        )
    }

    companion object {
        const val WATCH_PAIRING_PREFIX = "wrss-pair:"

        fun watchPairingHandler(): UniversalQrScanHandler = UniversalQrScanHandler { raw, nowMillis ->
            if (!raw.startsWith(WATCH_PAIRING_PREFIX, ignoreCase = true)) return@UniversalQrScanHandler null
            val normalized = WATCH_PAIRING_PREFIX + raw.substring(WATCH_PAIRING_PREFIX.length)
            try {
                UniversalQrScanRoute.WatchPairing(WatchPairingQr.parse(normalized, nowMillis))
            } catch (error: PairingException) {
                UniversalQrScanRoute.Unsupported(
                    rawText = normalized,
                    message = error.message?.takeIf { it.isNotBlank() }
                        ?: UniversalQrScanRoute.DEFAULT_UNSUPPORTED_MESSAGE
                )
            }
        }

        fun defaultHandlers(): List<UniversalQrScanHandler> = listOf(
            watchPairingHandler()
        )
    }
}
