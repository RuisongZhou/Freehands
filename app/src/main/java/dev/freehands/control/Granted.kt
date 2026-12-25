package dev.freehands.control

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import dev.freehands.access.HandsService
import dev.freehands.adb.AdbLink
import dev.freehands.shell.ShellGrant

/** What is on right now, asked of the system each time. */
object Granted {
    fun has(context: Context, item: ShellGrant): Boolean = when (item) {
        ShellGrant.ACCESSIBILITY -> HandsService.service.value != null
        ShellGrant.SECURE_SETTINGS -> permission(context, "WRITE_SECURE_SETTINGS")
        ShellGrant.KEEP_ALIVE -> AdbLink.usbOn(context)
        ShellGrant.NOTIFICATIONS -> permission(context, "POST_NOTIFICATIONS")
        ShellGrant.MICROPHONE -> permission(context, "RECORD_AUDIO")
        ShellGrant.OVERLAY -> Settings.canDrawOverlays(context)
        ShellGrant.AUTOSTART -> op(context, ShellGrant.OP_AUTOSTART)
        ShellGrant.BACKGROUND_START -> op(context, ShellGrant.OP_BACKGROUND_START)
        ShellGrant.BATTERY ->
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }

    /** A vendor's numbered op; there is no public call for those. */
    private fun op(context: Context, code: Int) = runCatching {
        val int = Int::class.javaPrimitiveType
        AppOpsManager::class.java.getMethod("checkOpNoThrow", int, int, String::class.java)
            .invoke(context.getSystemService(AppOpsManager::class.java), code, Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    private fun permission(context: Context, name: String) =
        context.checkSelfPermission("android.permission.$name") == PackageManager.PERMISSION_GRANTED
}
