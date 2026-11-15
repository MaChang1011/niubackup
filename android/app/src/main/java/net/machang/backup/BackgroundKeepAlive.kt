package net.machang.backup

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Background keep-alive helpers for auto-backup reliability.
 *
 * Battery optimisation has a public API (state query + system request
 * dialog). The OEM "autostart / background run" switches have none, so
 * the best an app can do is deep-link the user to the vendor page for
 * their brand, falling back to this app's system details page.
 */
object BackgroundKeepAlive {

    fun isBatteryWhitelisted(ctx: android.content.Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = ctx.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /** Ask the system to exempt this app from battery optimisation;
     *  falls back to the optimisation list on builds where the direct
     *  request intent is unavailable. */
    fun openBatterySettings(act: Activity) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${act.packageName}")
        }
        try {
            act.startActivity(direct)
            return
        } catch (t: Throwable) {
            // fall through to the list page
        }
        try {
            act.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (t: Throwable) {
            AppLog.log("打开电池优化设置失败: ${t.message}")
        }
    }

    private val AUTOSTART_PAGES = listOf(
        // Xiaomi / Redmi (MIUI)
        ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoBootManagementActivity"
        ),
        // Huawei / Honor (EMUI / MagicOS)
        ComponentName(
            "com.huawei.systemmanager",
            "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        ),
        ComponentName(
            "com.huawei.systemmanager",
            "com.huawei.systemmanager.optimize.process.ProtectActivity"
        ),
        // OPPO / realme (ColorOS)
        ComponentName(
            "com.coloros.safecenter",
            "com.coloros.safecenter.permission.startup.StartupAppListActivity"
        ),
        ComponentName(
            "com.oppo.safe",
            "com.oppo.safe.permission.startup.StartupAppListActivity"
        ),
        // vivo / iQOO (Funtouch / OriginOS)
        ComponentName(
            "com.vivo.permissionmanager",
            "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
        )
    )

    /** Deep-link to this brand's autostart settings; brands without a
     *  known page (stock Android, Samsung, ...) land on app details. */
    fun openAutostartSettings(act: Activity) {
        for (cn in AUTOSTART_PAGES) {
            try {
                act.startActivity(Intent().apply { component = cn })
                return
            } catch (t: Throwable) {
                // page not present on this build; try the next brand
            }
        }
        try {
            act.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${act.packageName}")
                }
            )
        } catch (t: Throwable) {
            AppLog.log("打开应用设置失败: ${t.message}")
        }
    }
}
