package com.lightningstudio.watchrss.phone.connection.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class, manifest=Config.NONE, sdk=[35])
class PairingCandidateTest {
    @Test fun activeX2PrecedesAlphabeticallyEarlierS2WithoutCachedAddress() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val manager = app.getSystemService(BluetoothManager::class.java)
        val adapter = manager.adapter
        shadowOf(adapter).setEnabled(true)
        val s2 = adapter.getRemoteDevice("00:00:00:00:00:02")
        val x2 = adapter.getRemoteDevice("00:00:00:00:00:03")
        shadowOf(s2).setName("OPPO Watch S2")
        shadowOf(x2).setName("OPPO Watch X2")
        shadowOf(adapter).setBondedDevices(setOf(s2, x2))
        shadowOf(manager).addDevice(BluetoothProfile.GATT, BluetoothProfile.STATE_CONNECTED, x2)
        val client = PhoneBluetoothSyncClient(app, BluetoothDebugLog(app))
        assertEquals(listOf(x2.address, s2.address), client.pairingTargets("test", null).map { it.address })
        assertEquals(listOf(s2.address, x2.address), client.pairingTargets("test", s2.address).map { it.address })
    }
}
