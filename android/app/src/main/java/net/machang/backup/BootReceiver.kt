package net.machang.backup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Boot recovery for scheduled auto-backup: once the user unlocks the
 * phone after a reboot, re-enqueue the periodic work when the toggle
 * was on. Holding RECEIVE_BOOT_COMPLETED also lets WorkManager's own
 * reschedule receiver run; this explicit re-enqueue keeps the recovery
 * visible in the log instead of depending on that alone.
 *
 * The mesh is deliberately NOT started here: Android 12+ refuses
 * background foreground-service starts on several OEM builds, and
 * [AutoBackupWorker] already brings the mesh up (best effort) when its
 * window arrives.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            AutoBackupWorker.rescheduleIfEnabled(context)
        } catch (t: Throwable) {
            AppLog.log("开机恢复自动备份失败: ${t.message}")
        }
    }
}
