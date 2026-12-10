package com.lightningstudio.watchrss.phone.connection.bluetooth

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PairingTargetOrderTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val client = PhoneBluetoothSyncClient(context, BluetoothDebugLog(context))
    private val stale = "11:11:11:11:11:11"
    private val worn = "22:22:22:22:22:22"
    private val spare = "33:33:33:33:33:33"

    @Before fun bond() {
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(manager.adapter).setEnabled(true)
        // Name order puts the unreachable old watch first.
        val names = mapOf(stale to "OPPO Watch S2", worn to "OPPO Watch X2", spare to "Spare Watch", "44:44:44:44:44:44" to "Headset")
        shadowOf(manager.adapter).setBondedDevices(names.mapTo(mutableSetOf()) { (address, name) ->
            manager.adapter.getRemoteDevice(address).also { shadowOf(it).setName(name) }
        })
    }

    private fun targets(pinned: String? = null) = runBlocking { client.pairingTargets(pinned).map { it.address } }

    @Test fun connectedWatchLeadsTheBondedCandidatesAndTheRestRemainAsFallback() {
        assertEquals(listOf(stale, worn, spare), targets())
        shadowOf(manager).addDevice(BluetoothProfile.GATT, BluetoothProfile.STATE_CONNECTED, manager.adapter.getRemoteDevice(worn))
        assertEquals(listOf(worn, stale, spare), targets())
    }

    @Test fun pinnedAddressYieldsThatWatchAlone() {
        shadowOf(manager).addDevice(BluetoothProfile.GATT, BluetoothProfile.STATE_CONNECTED, manager.adapter.getRemoteDevice(worn))
        assertEquals(listOf(spare), targets(spare.lowercase()))
        val missing = runCatching { targets("55:55:55:55:55:55") }.exceptionOrNull()
        assertEquals(WatchQrNotOpenedReason.NOT_PAIRED, (missing as WatchQrUnavailable).reason)
    }

    @Test fun connectedWatchOutranksTheLastSyncedWatchAndNameOrderBreaksTies() {
        val order = orderWatchCandidates(listOf(stale, worn, spare), setOf(worn), spare.lowercase()) { it }
        assertEquals(listOf(worn, spare, stale), order)
        assertEquals(listOf(spare, stale, worn), orderWatchCandidates(listOf(stale, worn, spare), emptySet(), spare) { it })
        assertEquals(listOf(stale, worn, spare), orderWatchCandidates(listOf(stale, worn, spare), emptySet(), null) { it })
    }
}
