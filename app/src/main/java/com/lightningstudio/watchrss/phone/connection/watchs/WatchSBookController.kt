package com.lightningstudio.watchrss.phone.connection.watchs

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class WatchSBookController(context: Context, val source: WatchSBookSource) {
    private val app = context.applicationContext
    val bindings = WatchSBleBindings.android(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var bindingForeground = false
    private var serviceForeground = false
    private var radio: Job? = null
    private var expiration: Job? = null
    private val selected = MutableStateFlow<WatchSBookTransfer?>(null)
    val transfer = selected.asStateFlow()

    fun bindingForeground(value: Boolean) {
        bindingForeground = value
        if (!value) bindings.cancel()
        refreshRadio()
    }

    fun beginBinding() {
        bindings.begin()
        expiration?.cancel()
        expiration = scope.launch {
            while (bindings.ui.value.let { it.waiting || it.request != null }) {
                delay(500)
                bindings.expire()
            }
        }
        refreshRadio()
    }

    fun start(snapshot: WatchSBookSnapshot) {
        check(selected.value == null)
        val transfer = WatchSBookTransfer(snapshot, SystemClock::elapsedRealtime)
        selected.value = transfer
        try {
            WatchSBookService.start(app)
        } catch (error: Exception) {
            transfer.fail("无法启动蓝牙发送")
        }
    }

    fun serviceForeground(value: Boolean) {
        serviceForeground = value
        refreshRadio()
    }

    fun dismiss() {
        val done = selected.value ?: return
        check(done.status.value.finished)
        selected.value = null
        done.close()
    }

    private fun needed() = bindingForeground || serviceForeground

    private fun refreshRadio() {
        if (!needed()) {
            radio?.cancel()
            radio = null
        } else if (radio == null) {
            radio = scope.launch {
                while (isActive && needed()) {
                    WatchSBleGattServer(app, this, ::needed) { alive ->
                        WatchSBleEndpoint(bindings, { selected.value }, alive)
                    }.use { server ->
                        if (server.radioAvailable() == false) {
                            selected.value?.bluetoothDisabled()
                        } else if (server.start()) {
                            selected.value?.advertisingStarted()
                            while (isActive && needed() && server.radioAvailable() != false) delay(500)
                            if (isActive && needed() && server.radioAvailable() == false) selected.value?.bluetoothDisabled()
                        } else if (server.radioAvailable() == false) {
                            selected.value?.bluetoothDisabled()
                        } else {
                            selected.value?.advertisingFailed()
                        }
                    }
                    delay(500)
                }
            }
        }
    }
}
