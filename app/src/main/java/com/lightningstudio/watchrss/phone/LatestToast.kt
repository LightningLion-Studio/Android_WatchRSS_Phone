package com.lightningstudio.watchrss.phone

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.atomic.AtomicLong

/** Keeps the newest phone-app toast visible and drops stale requests queued from background work. */
internal object LatestToast {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestId = AtomicLong()
    private var currentToast: Toast? = null

    fun show(context: Context, message: String, duration: Int = Toast.LENGTH_SHORT) {
        val request = requestId.incrementAndGet()
        val appContext = context.applicationContext
        mainHandler.post {
            if (request != requestId.get()) return@post
            currentToast?.cancel()
            currentToast = Toast.makeText(appContext, message, duration).also(Toast::show)
        }
    }
}
