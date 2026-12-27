package net.machang.backup

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.function.IntSupplier
import kotlin.concurrent.thread

/**
 * 备份 (Home) page, laid out per the approved design mockup (v1.1,
 * updated v1.2–v1.5): header title + persistent mesh status pill →
 * 账户与组网 card (status rows only — the mesh is fully automatic since
 * v1.2, started by [MeshAuto] at launch / login / backup time) →
 * 立即备份 big button, which transforms IN PLACE into the
 * progress card while a session runs (no page jump, no modal) → 上次备份
 * card (summary + auto-backup toggle + live conditions dots) → 日志 card
 * (latest human-readable lines only).
 *
 * Account forms, settings and developer overrides live in [AccountActivity];
 * the file library and PC records are their own pages (bottom navigation).
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_VPN = 1001
        private const val REQ_PERMS = 1002
        private const val PREFS = "settings"
        private const val KEY_AUTO = "auto_backup"
        private const val KEY_LAST_SESSION = "last_session_summary"
    }

    private lateinit var meshPill: LinearLayout
    private lateinit var accountValue: TextView
    private lateinit var meshStateValue: TextView
    private lateinit var targetValue: TextView
    private lateinit var backupButton: Button
    private lateinit var progressCard: LinearLayout
    private lateinit var progressBadgeSlot: LinearLayout
    private lateinit var progressFile: TextView
    private lateinit var progressSize: TextView
    private lateinit var progressBar: Ui.ProgressBarView
    private lateinit var progressSpeed: TextView
    private lateinit var pauseButton: Button

    /** The manual session's client while one runs (null otherwise), so
     *  the pause button can ask THAT instance to stop. The auto-backup
     *  worker's client is a different instance and stays unaffected. */
    @Volatile
    private var runningClient: BackupClient? = null
    private lateinit var sessionLine: TextView
    private lateinit var bgBatteryLine: TextView
    private lateinit var bgAutostartLine: TextView
    private lateinit var logView: TextView

    private val condDots = HashMap<String, View>()
    private val handler = Handler(Looper.getMainLooper())

    /** Single reused thread for the 2 s conditions poll (its route-cost
     *  JNI call): the poll used to spawn a fresh thread every 2 s
     *  (walkthrough #29). */
    private val condExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var poller: Runnable? = null

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        // Receipt verification pins the account's PC key (walkthrough
        // #2); load it into ReceiptStore for this process.
        ReceiptStore.refreshPinnedPubkey(this)
        AppLog.listener = { _ -> runOnUiThread { renderLog() } }
        renderLog()
        requestStoragePermissions()
        AppLog.log("应用就绪。组网全自动：登录账号后会自动加入你的专属网络。")
        // Saved-session restore (once per process): rotate the stored
        // refresh token when the access token has lapsed; a definitive
        // server rejection flips the status card to 登录已过期. Offline
        // cold starts keep the saved login untouched.
        SessionRestore.restoreAsync(this) { outcome ->
            if (outcome == SessionRestore.Outcome.EXPIRED) {
                AppLog.log("登录已过期，请到「我的」页重新登录")
            }
            runOnUiThread { if (!isFinishing) refreshStatusCard() }
        }
        // 组网全自动 (design v1.2): app launch pulls the mesh up on its
        // own — no manual 启动组网 anywhere. The first time, Android's
        // VPN consent dialog appears (system-forced); after that the
        // mesh just comes up. No-op when not logged in yet.
        MeshAuto.ensure(this, REQ_VPN)
    }

    override fun onResume() {
        super.onResume()
        refreshStatusCard()
        refreshBackgroundHints()
        startPolling()
    }

    /** Turning auto-backup on is the one moment the user is thinking
     *  about background runs: if the app is still battery-optimised,
     *  offer the system whitelist request right there. Declining is
     *  fine — the hint row under the toggle stays as the way back. */
    private fun maybePromptBatteryWhitelist() {
        if (BackgroundKeepAlive.isBatteryWhitelisted(this)) return
        android.app.AlertDialog.Builder(this)
            .setTitle("允许后台运行")
            .setMessage("自动备份需要在后台长期运行，系统电池优化可能会把它杀掉。建议把牛备设为不受电池优化限制，这样充电 + WiFi 时能按时自动备份。")
            .setNegativeButton("以后再说", null)
            .setPositiveButton("去设置") { _, _ ->
                BackgroundKeepAlive.openBatterySettings(this)
            }
            .show()
    }

    private fun refreshBackgroundHints() {
        if (!::bgBatteryLine.isInitialized) return
        bgBatteryLine.text =
            if (BackgroundKeepAlive.isBatteryWhitelisted(this)) {
                "电池优化：已豁免，后台不易被省电杀掉 ✓"
            } else {
                "电池优化：未豁免，自动备份可能被省电限制，点此设置 ›"
            }
    }

    override fun onPause() {
        stopPolling()
        super.onPause()
    }

    override fun onDestroy() {
        AppLog.listener = null
        super.onDestroy()
    }

    /** Tab switches are instant in both directions (see [Ui.navBar]). */
    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                MeshAuto.start(this)
                AppLog.log("组网启动中…")
            } else {
                MeshState.markFailed("未授予 VPN 权限")
                AppLog.log("VPN 权限被拒绝，组网未启动")
            }
        }
    }

    // --------------------------------------------------------------- status

    private fun refreshStatusCard() {
        val account = SecureStore.get(this, SecureStore.KEY_ACCOUNT)
        targetValue.text = "${PcConn.pcHost(this)} · 电脑备份目录"
        accountValue.text = account ?: if (SessionRestore.expiredHintPending(this)) {
            "登录已过期 — 去「我的」页重新登录"
        } else {
            "未登录 — 去「我的」页注册或登录"
        }
        // 组网状态 is rendered by the conditions poller (it owns the
        // route-cost check); see refreshConditionsAsync.
    }

    private fun refreshSessionLine() {
        if (BackupProgress.active) {
            // Design rule: the big button transforms in place into the
            // progress card while a session runs.
            backupButton.visibility = View.GONE
            progressCard.visibility = View.VISIBLE
            val path = BackupProgress.currentPath ?: ""
            progressFile.text = path.substringAfterLast('/').ifEmpty { "准备中…" }
            // Prototype 口径: the file row's right side is bytes done/total;
            // the percent lives in the badge and the bar.
            progressSize.text =
                "${Ui.humanSize(BackupProgress.fileBytesDone)} / ${Ui.humanSize(BackupProgress.fileBytesTotal)}"
            progressBar.setPercent(BackupProgress.percent)
            progressSpeed.text = speedLine()
            progressBadgeSlot.removeAllViews()
            progressBadgeSlot.addView(
                Ui.badge(this, "备份中 · ${BackupProgress.percent}%", Ui.StatusKind.RUN)
            )
            // Pause belongs to the manual session only: during a worker
            // session there is no manual client to stop, so hide it.
            pauseButton.visibility = if (runningClient != null) View.VISIBLE else View.GONE
            if (BackupProgress.pauseRequested) {
                pauseButton.text = "正在暂停…"
                pauseButton.isEnabled = false
            } else {
                pauseButton.text = "暂停备份"
                pauseButton.isEnabled = true
            }
        } else {
            progressCard.visibility = View.GONE
            backupButton.visibility = View.VISIBLE
            backupButton.text = if (BackupProgress.paused) "继续备份" else "立即备份"
        }
        sessionLine.text =
            prefs().getString(KEY_LAST_SESSION, "暂无记录 — 完成一次备份后显示摘要")
                ?: "暂无记录 — 完成一次备份后显示摘要"
    }


    /** 「8.4 MB/s · 当前文件剩余约 1 分钟」; empty while no rate sample yet. */
    private fun speedLine(): String {
        val bps = BackupProgress.speedBps
        if (bps <= 0) return ""
        val rate = if (bps < 1024 * 1024) {
            "%.0f KB/s".format(bps / 1024.0)
        } else {
            "%.1f MB/s".format(bps / 1024.0 / 1024)
        }
        val left = BackupProgress.fileBytesTotal - BackupProgress.fileBytesDone
        if (left <= 0) return rate
        val etaSec = (left / bps).toLong()
        val eta = when {
            etaSec < 90 -> "约 1 分钟"
            etaSec < 3600 -> "约 ${(etaSec + 59) / 60} 分钟"
            else -> "约 ${etaSec / 3600} 小时 ${(etaSec % 3600 + 59) / 60} 分钟"
        }
        return "$rate · 当前文件剩余$eta"
    }

    // ------------------------------------------------------- conditions UI

    private fun startPolling() {
        stopPolling()
        val r = object : Runnable {
            override fun run() {
                refreshSessionLine()
                refreshConditionsAsync()
                handler.postDelayed(this, 2000)
            }
        }
        poller = r
        handler.post(r)
    }

    private fun stopPolling() {
        poller?.let { handler.removeCallbacks(it) }
        poller = null
    }

    /**
     * Live auto-backup conditions: 充电 / WiFi / 空闲 / 直连 dots (green when
     * met, hollow slate otherwise). Route cost is a JNI call, off-thread.
     * Also drives the header mesh pill （直连 / 等待直连）.
     */
    private fun refreshConditionsAsync() {
        val charging = isCharging()
        val wifi = isOnWifi()
        val idle = isIdle()
        condExecutor.execute {
            val direct = try {
                EasyTierBridge.peerRouteCost(PcConn.pcHost(this)) == 1
            } catch (t: Throwable) {
                false
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                setDot("充电", charging)
                setDot("WiFi", wifi)
                setDot("空闲", idle)
                setDot("直连", direct)
                // Status pill + 组网状态 row read the shared MeshState:
                // the mesh is automatic now, the UI only reports it.
                val phase = MeshState.phase
                when {
                    direct -> {
                        Ui.setPill(meshPill, "网络已连接 · 直连", Ui.StatusKind.OK)
                        meshStateValue.text = "已同网 · 同账号 · 直连"
                    }
                    phase == MeshState.Phase.FAILED -> {
                        Ui.setPill(meshPill, "组网失败", Ui.StatusKind.PC)
                        meshStateValue.text =
                            "失败：${MeshState.failureReason ?: "未知原因"}"
                    }
                    phase == MeshState.Phase.STARTING -> {
                        Ui.setPill(meshPill, "组网中", Ui.StatusKind.WAIT)
                        meshStateValue.text = "组网中…"
                    }
                    phase == MeshState.Phase.UP -> {
                        Ui.setPill(meshPill, "等待直连", Ui.StatusKind.WAIT)
                        meshStateValue.text = "已同网 · 同账号 · 等待直连"
                    }
                    else -> {
                        Ui.setPill(meshPill, "组网未连接", Ui.StatusKind.PC)
                        meshStateValue.text = "未连接"
                    }
                }
            }
        }
    }

    private fun setDot(key: String, on: Boolean) {
        val dot = condDots[key] ?: return
        dot.background = if (on) {
            Ui.circleDrawable(this, Ui.OK)
        } else {
            Ui.rounded(this, Color.TRANSPARENT, 999, Ui.SLATE, 1).apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
            }
        }
    }

    private fun isCharging(): Boolean {
        val bm = getSystemService(BatteryManager::class.java)
        if (bm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return bm.isCharging
        }
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun isIdle(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm.isDeviceIdleMode
    }

    // --------------------------------------------------------------- backup

    private fun onManualBackup() {
        val identity = PcConn.identity(this)
        val host = PcConn.pcHost(this)
        val port = PcConn.pcPort(this)
        // 发起备份前自动拉起组网 (design v1.2): if the mesh is down this
        // kicks it (or shows the one-time VPN consent); the session below
        // then waits briefly for the peer before connecting.
        MeshAuto.ensure(this, REQ_VPN)
        AppLog.log("开始备份 DCIM → $host:$port…")
        thread(name = "backup") {
            if (EasyTierBridge.peerRouteCost(host) < 0 && PcConn.meshStartIntent(this) != null) {
                AppLog.log("组网建立中，等待电脑上线…")
                var waited = 0
                while (EasyTierBridge.peerRouteCost(host) < 0 && waited < 60_000) {
                    Thread.sleep(3_000)
                    waited += 3_000
                }
            }
            val dcim = File(Environment.getExternalStorageDirectory(), "DCIM")
            val logger = BackupClient.Logger { msg -> AppLog.log(msg) }
            val client = if (identity != null) {
                BackupClient(
                    logger, filesDir, identity.userId, identity.deviceId, identity.token,
                    IntSupplier { EasyTierBridge.peerRouteCost(host) }
                ).apply {
                    // Feed the library page's local file index as the
                    // session runs (metadata / backed / receipt events).
                    setAllowRelay(PcConn.allowRelayBackup(this@MainActivity))
                    setIndexSink(FileIndexDb.sink(this@MainActivity))
                }
            } else {
                BackupClient(logger, filesDir)
            }
            runningClient = client
            BackupProgress.paused = false
            BackupProgress.pauseRequested = false
            BackupProgress.begin()
            val failures = try {
                client.runBackup(host, port, BackupClient.DEVICE_NAME, dcim) { sent, total, path ->
                    BackupProgress.update(sent, total, path)
                }
            } finally {
                BackupProgress.end()
                if (runningClient === client) runningClient = null
            }
            val stoppedByPause = client.lastStoppedByPause
            if (stoppedByPause) BackupProgress.paused = true
            BackupProgress.pauseRequested = false
            val summary = buildString {
                append("上次备份: ")
                append(SimpleDateFormat("HH:mm", Locale.US).format(Date()))
                if (stoppedByPause) append(" · 已暂停")
                append(" · 成功 ${client.lastOkCount} 个 · ${Ui.humanSize(client.lastBytesSent)}")
                if (failures > 0) append(" · 失败 $failures 个")
                if (client.lastSkippedCount > 0) append(" · 跳过 ${client.lastSkippedCount} 个无法读取")
            }
            prefs().edit().putString(KEY_LAST_SESSION, summary).apply()
            if (identity != null && PcConn.isAccountMode(this)) {
                try {
                    AccountClient(PcConn.serverUrl(this)).postSessionLog(
                        identity.token, client.lastOkCount, client.lastBytesSent,
                        if (stoppedByPause) "paused" else if (failures == 0) "ok" else "partial"
                    )
                    AppLog.log("会话记录已上报（仅计数）")
                } catch (t: Throwable) {
                    AppLog.log("会话记录上报失败（不影响备份）: ${t.message}")
                }
            }
        }
    }

    /**
     * 暂停备份: ask the running manual session to stop at its next
     * checkpoint (between files / batches, or the chunk boundary of an
     * in-flight file). The client finishes gracefully — BYE epilogue
     * when between files, connection close mid-file with the receiver's
     * .part kept for resume — and this page then shows 已暂停 + 继续备份.
     */
    private fun onPauseBackup() {
        val client = runningClient ?: return
        BackupProgress.requestPause()
        client.requestStop()
        AppLog.log("已请求暂停：将在当前文件传完后停下；大文件会在块边界中断，未传完部分下次续传")
        refreshSessionLine()
    }


    // ------------------------------------------------------------------ UI

    private fun renderLog() {
        if (!::logView.isInitialized) return
        // Home shows only the latest human lines (mockup: 3–4 lines).
        val lines = AppLog.snapshot().trimEnd('\n').split('\n').filter { it.isNotBlank() }
        logView.text = lines.takeLast(6).joinToString("\n")
    }

    private fun requestStoragePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            perms += Manifest.permission.READ_MEDIA_IMAGES
            perms += Manifest.permission.READ_MEDIA_VIDEO
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms += Manifest.permission.POST_NOTIFICATIONS
            }
        } else {
            perms += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val missing = perms.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    private fun buildUi() {
        val page = Ui.page(this, Ui.Page.HOME, "备份")
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)
        page.content.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        meshPill = Ui.pill(this, "组网未连接", Ui.StatusKind.PC)
        page.headerRight.addView(meshPill)

        // ---- 账户与组网 card (design v1.4/v1.5): status rows only —
        // the mesh is fully automatic, there is no mesh button anymore.
        col.addView(Ui.cardBlock(this) {
            accountValue = Ui.kvValue(this@MainActivity, "")
            addView(Ui.kvRow(this@MainActivity, "账号", accountValue))
            meshStateValue = Ui.kvValue(this@MainActivity, "未连接")
            addView(Ui.kvRow(this@MainActivity, "组网状态", meshStateValue))
            targetValue = Ui.kvValue(this@MainActivity, "")
            addView(Ui.kvRow(this@MainActivity, "备份目标", targetValue))
            addView(
                Ui.subText(
                    this@MainActivity,
                    "组网全自动：打开 App 即组网，备份只走直连、不走中继。"
                ),
                Ui.spaced(Ui.matchWrap(), 6, this@MainActivity)
            )
        })

        // ---- 立即备份 big button (transforms into the progress card)
        backupButton = Ui.bigButton(this, "立即备份").apply {
            setOnClickListener { onManualBackup() }
        }
        col.addView(backupButton)

        // ---- progress card (hidden until a session runs)
        progressCard = Ui.cardBlock(this) {
            val headRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            headRow.addView(TextView(this@MainActivity).apply {
                text = "本次进度"
                textSize = 12f
                setTextColor(Ui.SLATE)
                typeface = Ui.font(700)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            progressBadgeSlot = LinearLayout(this@MainActivity)
            headRow.addView(progressBadgeSlot)
            addView(headRow)
            val fileRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, Ui.dp(this@MainActivity, 8))
            }
            progressFile = TextView(this@MainActivity).apply {
                textSize = 13.5f
                setTextColor(Ui.INK)
                typeface = Ui.font(800)
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            fileRow.addView(
                progressFile,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            progressSize = TextView(this@MainActivity).apply {
                textSize = 11.5f
                setTextColor(Ui.SLATE)
            }
            fileRow.addView(progressSize)
            addView(fileRow)
            progressBar = Ui.progressBar(this@MainActivity, Ui.RUN)
            addView(progressBar)
            progressSpeed = TextView(this@MainActivity).apply {
                textSize = 11.5f
                setTextColor(Ui.SLATE)
            }
            addView(progressSpeed, Ui.spaced(Ui.matchWrap(), 7, this@MainActivity))
            pauseButton = Ui.ghostButton(this@MainActivity, "暂停备份").apply {
                setOnClickListener { onPauseBackup() }
            }
            addView(pauseButton, Ui.spaced(Ui.matchWrap(), 10, this@MainActivity))
            addView(
                Ui.subText(this@MainActivity, "正在经直连传输；断点续传已启用，中断后可继续。"),
                Ui.spaced(Ui.matchWrap(), 8, this@MainActivity)
            )
        }
        progressCard.visibility = View.GONE
        col.addView(progressCard)

        // ---- 上次备份 card (+ auto-backup toggle + conditions dots)
        col.addView(Ui.cardBlock(this) {
            addView(Ui.sectionTitle(this@MainActivity, "上次备份"))
            sessionLine = TextView(this@MainActivity).apply {
                textSize = 13f
                setTextColor(Ui.INK)
                typeface = Ui.font(700)
            }
            addView(sessionLine)
            addView(Ui.hairline(this@MainActivity))
            val autoBox = CheckBox(this@MainActivity).apply {
                text = "自动备份（充电 + WiFi + 空闲 + 直连时）"
                textSize = 13.5f
                setTextColor(Ui.INK)
                minHeight = Ui.dp(this@MainActivity, 44)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    buttonTintList = android.content.res.ColorStateList.valueOf(Ui.BRAND_600)
                }
                isChecked = prefs().getBoolean(KEY_AUTO, false)
                setOnCheckedChangeListener { _, checked ->
                    prefs().edit().putBoolean(KEY_AUTO, checked).apply()
                    AutoBackupWorker.setEnabled(this@MainActivity, checked)
                    AppLog.log(if (checked) "自动备份已开启" else "自动备份已关闭")
                    if (checked) maybePromptBatteryWhitelist()
                }
            }
            addView(autoBox, Ui.spaced(Ui.matchWrap(), 2, this@MainActivity))
            val relayBox = CheckBox(this@MainActivity).apply {
                text = "允许中转备份（打不通直连时经中转传，速度较慢）"
                textSize = 13.5f
                setTextColor(Ui.INK)
                minHeight = Ui.dp(this@MainActivity, 44)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    buttonTintList = android.content.res.ColorStateList.valueOf(Ui.BRAND_600)
                }
                isChecked = PcConn.allowRelayBackup(this@MainActivity)
                setOnCheckedChangeListener { _, checked ->
                    PcConn.setAllowRelayBackup(this@MainActivity, checked)
                    AppLog.log(if (checked) "已允许中转备份" else "已关闭中转备份（只走直连）")
                }
            }
            addView(relayBox, Ui.spaced(Ui.matchWrap(), 2, this@MainActivity))
            val condRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
            }
            for (label in listOf("充电", "WiFi", "空闲", "直连")) {
                val group = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val dot = View(this@MainActivity).apply {
                    background = Ui.circleDrawable(this@MainActivity, Ui.SLATE_BG)
                }
                condDots[label] = dot
                group.addView(
                    dot,
                    LinearLayout.LayoutParams(
                        Ui.dp(this@MainActivity, 8), Ui.dp(this@MainActivity, 8)
                    ).apply { rightMargin = Ui.dp(this@MainActivity, 5) }
                )
                group.addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 12f
                    setTextColor(Ui.INK_2)
                })
                condRow.addView(
                    group,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
            addView(condRow)
            bgBatteryLine = Ui.subText(this@MainActivity).apply {
                setTextColor(Ui.BRAND_600)
                setOnClickListener {
                    BackgroundKeepAlive.openBatterySettings(this@MainActivity)
                }
            }
            addView(bgBatteryLine, Ui.spaced(Ui.matchWrap(), 8, this@MainActivity))
            bgAutostartLine = Ui.subText(this@MainActivity).apply {
                setTextColor(Ui.BRAND_600)
                text = "国产手机还需允许「自启动 / 后台运行」，点此打开设置 ›"
                setOnClickListener {
                    BackgroundKeepAlive.openAutostartSettings(this@MainActivity)
                }
            }
            addView(bgAutostartLine, Ui.spaced(Ui.matchWrap(), 4, this@MainActivity))
            refreshBackgroundHints()
        })

        // ---- 日志 card (latest lines only)
        col.addView(Ui.cardBlock(this) {
            addView(Ui.sectionTitle(this@MainActivity, "日志"))
            logView = TextView(this@MainActivity).apply {
                textSize = 10.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(Ui.INK_2)
                setLineSpacing(0f, 1.6f)
            }
            addView(logView)
        })
        col.addView(View(this), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 12)
        ))
    }
}
