package com.lightningstudio.watchrss.phone.support

import com.lightningstudio.watchrss.phone.PhoneCompanionContainer
import com.lightningstudio.watchrss.phone.connection.bluetooth.WatchDebugLogForegroundRestricted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 客服页与客服弹窗共用的诊断日志采集：手机 logcat + 可读取的手表日志，统一脱敏。 */
class DiagnosticLogCollector(private val container: PhoneCompanionContainer) {
    suspend fun collect(): Pair<String, String> {
        var watchHint: String? = null
        val watch = withTimeoutOrNull(WATCH_LOG_TIMEOUT_MS) {
            try {
                container.bluetoothSyncManager.collectWatchDebugLog().text
            } catch (e: CancellationException) {
                throw e
            } catch (e: WatchDebugLogForegroundRestricted) {
                watchHint = e.message
                null
            } catch (_: Exception) {
                null
            }
        }
        val phone = withContext(Dispatchers.IO) {
            var process: Process? = null
            try {
                process = ProcessBuilder(
                    "logcat", "-d", "-t", PHONE_LOG_LINES, "--pid=${android.os.Process.myPid()}"
                ).start()
                process.inputStream.bufferedReader().use { it.readText().takeLast(MAX_PHONE_LOG_CHARS) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ""
            } finally {
                process?.destroy()
            }
        }
        val text = withContext(Dispatchers.IO) {
            redactSupportLog(
                container.bluetoothDebugLog.snapshot(watch) +
                    "\n===== Phone application log =====\n" + phone
            )
        }
        val detail = if (watch == null) {
            "本次上传了手机诊断日志。" + (watchHint ?: "未能读取手表日志。")
        } else {
            "已包含手机和手表诊断日志。"
        }
        return text to detail
    }

    private companion object {
        const val WATCH_LOG_TIMEOUT_MS = 12_000L
        const val PHONE_LOG_LINES = "1500"
        const val MAX_PHONE_LOG_CHARS = 250_000
    }
}
