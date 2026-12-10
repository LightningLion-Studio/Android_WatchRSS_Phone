package com.lightningstudio.watchrss.phone.connection.bluetooth

import android.bluetooth.*
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
import java.io.*
import java.util.concurrent.*

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[35],shadows=[DirectProbeCancellationTest.SocketShadow::class])
class DirectProbeCancellationTest {
    @Implements(BluetoothSocket::class)
    class SocketShadow {
        lateinit var state:BlockingIo
        @Implementation fun connect(){state.connect()}
        @Implementation fun getInputStream():InputStream=state.inputOverride ?: state.input
        @Implementation fun getOutputStream():OutputStream=state.output
        @Implementation fun close(){state.close()}
    }
    class BlockingIo(val blockConnect:Boolean) {
        val entered=CountDownLatch(1);val closed=CountDownLatch(1)
        var connectCalls=0
        var inputOverride:InputStream?=null
        val closeCalls=java.util.concurrent.atomic.AtomicInteger()
        val output=ByteArrayOutputStream()
        val input=object:InputStream(){override fun read():Int {entered.countDown();closed.await();throw IOException("socket closed")}}
        fun connect(){connectCalls++;if(blockConnect){entered.countDown();closed.await();throw IOException("socket closed")}}
        fun close(){closeCalls.incrementAndGet();closed.countDown()}
    }
    private val context=RuntimeEnvironment.getApplication()
    private val client=PhoneBluetoothSyncClient(context,BluetoothDebugLog(context))
    private val device=BluetoothAdapter.getDefaultAdapter().getRemoteDevice("11:22:33:44:55:66")
    private val timer=Executors.newSingleThreadScheduledExecutor()
    @After fun close(){timer.shutdownNow()}
    private fun socket(io:BlockingIo):BluetoothSocket=Shadow.newInstanceOf(BluetoothSocket::class.java).also {
        Shadow.extract<SocketShadow>(it).state=io;client.probeSocketFactory={_->it}
    }
    private fun blocked(blockConnect:Boolean,cancelExplicitly:Boolean,prefix:ByteArray=byteArrayOf())=runBlocking<Unit> {
        val io=BlockingIo(blockConnect);socket(io)
        if(prefix.isNotEmpty())io.inputOverride=SequenceInputStream(ByteArrayInputStream(prefix),io.input)
        // A broken implementation must fail in finite time without leaking a reader thread.
        timer.schedule({io.close()},1200,TimeUnit.MILLISECONDS)
        val started=System.nanoTime()
        val job=async(Dispatchers.IO) {
            withTimeout(150){client.probeDirectPersistentOnce(device,"phone","probe-test",false)}
        }
        assertTrue(io.entered.await(2,TimeUnit.SECONDS))
        if(cancelExplicitly)job.cancel()
        try {job.await();fail("probe survived cancellation")}catch(_:kotlinx.coroutines.CancellationException){}
        val elapsed=(System.nanoTime()-started)/1_000_000
        assertEquals(0L,io.closed.count)
        println("DIRECT_PROBE_BLOCKING_IO connect=$blockConnect explicitCancel=$cancelExplicitly prefixBytes=${prefix.size} elapsedMs=$elapsed closed=true")
        assertTrue("Cancellation took $elapsed ms; close must interrupt native IO",elapsed<700)
    }
    @Test fun cancellationWhileSocketIsCreatedClosesItBeforeConnect()=runBlocking<Unit> {
        val io=BlockingIo(false);val socket=socket(io)
        val creating=CountDownLatch(1);val release=CountDownLatch(1)
        client.probeSocketFactory={creating.countDown();release.await();socket}
        val job=async(Dispatchers.IO){client.probeDirectPersistentOnce(device,"phone","creating",false)}
        assertTrue(creating.await(2,TimeUnit.SECONDS));job.cancel();release.countDown()
        try{job.await();fail("cancel ignored")}catch(_:kotlinx.coroutines.CancellationException){}
        assertTrue(io.closed.await(500,TimeUnit.MILLISECONDS));assertEquals(0,io.connectCalls)
    }
    @Test fun timeoutClosesPartiallyReceivedFrameBody() {
        val frame=ByteArrayOutputStream().also{BluetoothSyncProtocol.writeFrame(it,org.json.JSONObject().put("success",true))}.toByteArray()
        blocked(false,false,frame.copyOf(6))
    }
    @Test fun timeoutClosesNeverReturningConnect()=blocked(true,false)
    @Test fun timeoutClosesNeverReturningReadFrame()=blocked(false,false)
    @Test fun cancelClosesNeverReturningConnect()=blocked(true,true)
    @Test fun cancelClosesNeverReturningReadFrame()=blocked(false,true)

    @Test fun unhintedSelectionProbesPairedWatchesBeforeSendingLibraryData() = runBlocking {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val first = adapter.getRemoteDevice("00:01:02:03:04:05")
        val second = adapter.getRemoteDevice("10:11:12:13:14:15")
        Shadows.shadowOf(first).setName("OPPO Watch A")
        Shadows.shadowOf(second).setName("OPPO Watch B")
        val devices = linkedSetOf(first, second)
        for (both in listOf(false, true)) {
            val opened = mutableListOf<BluetoothDevice>()
            val sockets = devices.associateWith { candidate ->
                val bytes = ByteArrayOutputStream()
                BluetoothSyncProtocol.writeFrame(bytes, org.json.JSONObject().put("success", true)
                    .put("version", if (both || candidate == second) LibrarySyncPayload.PROTOCOL_VERSION else 0).put("deviceId", candidate.address))
                socket(BlockingIo(false).apply { inputOverride = bytes.toByteArray().inputStream() })
            }
            client.probeSocketFactory = { candidate -> opened.add(candidate); sockets.getValue(candidate) }
            if (both) {
                val failure = runCatching { client.selectBondedWatchDevice(devices, null, null) }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().contains("选择目标手表"))
            } else assertEquals(second, client.selectBondedWatchDevice(devices, null, null))
            assertEquals(devices, opened.toSet())
        }
    }


    @Test fun cachedAndActiveListenersBothReachTheWatchPicker() = runBlocking {
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager.adapter
        Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN)
        Shadows.shadowOf(adapter).setEnabled(true)
        val watches = listOf("00:10:20:30:40:50", "00:10:20:30:40:51").map { address ->
            adapter.getRemoteDevice(address).also { Shadows.shadowOf(it).setName("OPPO Watch $address") }
        }
        Shadows.shadowOf(adapter).setBondedDevices(watches.toSet())
        Shadows.shadowOf(manager).addDevice(BluetoothProfile.GATT, BluetoothProfile.STATE_CONNECTED, watches.last())
        client.rememberOpenedPairing(watches.first().address)
        val sockets = watches.associateWith {
            val frame = ByteArrayOutputStream()
            BluetoothSyncProtocol.writeFrame(frame, org.json.JSONObject().put("success", true)
                .put("deviceId", it.address).put("version", LibrarySyncPayload.PROTOCOL_VERSION))
            socket(BlockingIo(false).apply { inputOverride = frame.toByteArray().inputStream() })
        }
        client.probeSocketFactory = sockets::getValue
        val batch = client.probeLibrarySyncDevices("phone", allowIpUpgrade = false)
        assertEquals(watches.map { it.address }, batch.results.filter { it.reachable }.map { it.device.address })
        assertNull(batch.sessionLease)
    }

}
