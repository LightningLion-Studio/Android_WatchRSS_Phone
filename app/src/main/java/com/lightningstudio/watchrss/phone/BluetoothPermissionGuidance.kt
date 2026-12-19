package com.lightningstudio.watchrss.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** S 及以上同时要求连接与广播权限，否则手表无法发现手机侧连接服务。 */
private val bluetoothPermissions = arrayOf(
    Manifest.permission.BLUETOOTH_CONNECT,
    Manifest.permission.BLUETOOTH_ADVERTISE
)

internal fun hasBluetoothConnectPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S || bluetoothPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

/** 连接/同步/预览前，或首次启动时调用；[skipIfSettingsRequired] 为真且只能去设置开启时直接取消。 */
internal fun explainBluetoothPermissions(
    context: Context,
    permissions: Array<String>,
    skipIfSettingsRequired: Boolean = false,
    onRequest: () -> Unit,
    onCancel: () -> Unit
) {
    val preferences = context.getSharedPreferences("bluetooth_permission_guidance", Context.MODE_PRIVATE)
    val needsSettings = context is Activity && permissions.any {
        preferences.getBoolean(it, false) && !ActivityCompat.shouldShowRequestPermissionRationale(context, it)
    }
    if (needsSettings && skipIfSettingsRequired) {
        onCancel()
        return
    }
    val discovery = Manifest.permission.BLUETOOTH_ADVERTISE in permissions
    AlertDialog.Builder(context)
        .setTitle("连接手表需要附近设备权限")
        .setMessage(buildString {
            append("蓝牙连接权限用于读取已配对手表并交换资料。")
            if (discovery) append("蓝牙广播权限用于让手表发现手机上的连接服务。")
            append("不会因此申请定位、相机或麦克风权限。拒绝后仍可导入和阅读本地资料。")
            if (needsSettings) append("系统已不再弹出授权窗口，请在应用设置中允许附近设备权限，返回后重新点击操作。")
        })
        .setPositiveButton(if (needsSettings) "应用设置" else "继续授权") { _, _ ->
            if (needsSettings) {
                onCancel()
                openBluetoothPermissionSettings(context)
            } else {
                preferences.edit().apply { permissions.forEach { putBoolean(it, true) } }.apply()
                onRequest()
            }
        }
        .setNegativeButton("暂不授权") { _, _ -> onCancel() }
        .setOnCancelListener { onCancel() }
        .show()
}

internal fun showBluetoothPermissionDenied(context: Context) {
    AlertDialog.Builder(context)
        .setTitle("暂时无法连接手表")
        .setMessage("附近设备权限未允许。导入和本地阅读仍可使用。需要连接时，可到应用设置 → 权限 → 附近设备开启；返回后重新点击同步或预览。")
        .setPositiveButton("应用设置") { _, _ -> openBluetoothPermissionSettings(context) }
        .setNegativeButton("继续使用本地功能", null)
        .show()
}

private fun openBluetoothPermissionSettings(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }.onFailure {
        LatestToast.show(context, "无法打开设置，请从系统应用管理中开启附近设备权限", Toast.LENGTH_LONG)
    }
}
