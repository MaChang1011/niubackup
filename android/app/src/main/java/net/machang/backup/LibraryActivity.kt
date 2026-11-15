package net.machang.backup

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * 文件库 page (design §6.1 + approved mockup v1.1): DCIM as a thumbnail grid,
 * merged with backup state.
 *
 * State comes from the local SQLite file index ([FileIndexDb]), which the
 * backup engine feeds as sessions run; this page renders straight from the
 * index (milliseconds) and refreshes it in the background with a
 * metadata-only MediaStore diff — it NEVER scans or hashes DCIM content
 * (the old scan-on-open hashed all ~6,300 files and wedged the page).
 *
 * Every cell carries one of four badges, merged from three sources:
 *   未备份 — local file with no matching verified receipt / PC record;
 *   备份中 x% — the file a running session is currently sending;
 *   已备份 — the index confirms the PC holds this (path, size, mtime), or a
 *             signature-verified receipt / the PC's live LIST vouches for
 *             it with matching size (and matching sha whenever a sha is
 *             known — stream-hash sessions may never learn one);
 *   仅PC有 — in the receipts / PC records but no longer on the phone
 *             (restorable via §6.3 download-back, streamable via playback).
 *
 * Mockup behaviors: filter chips （全部/照片/视频/未备份）, video tiles show a
 * duration chip, 仅PC有 tiles are dimmed with a PC overlay, tapping an image
 * tile opens the full-screen photo preview, and SELECTION MODE (long-press,
 * or tapping a backed video) shows an action bar at the top of the content
 * area — 取消 / 已选 N 项 / 释放空间 (the scarce orange CTA) — under the app
 * bar, which itself never moves or changes, with the mandatory 释放安全
 * card above the nav bar. The §6.4 free-up-space flow behind it is unchanged:
 * receipt-gated, live integrity cross-check when the PC is reachable,
 * explicit confirmation, then a MediaStore delete with system consent.
 */
class LibraryActivity : Activity() {

    enum class Status(val label: String, val kind: Ui.StatusKind) {
        NOT_BACKED("未备份", Ui.StatusKind.NONE),
        BACKING_UP("备份中", Ui.StatusKind.RUN),
        BACKED("已备份", Ui.StatusKind.OK),
        PC_ONLY("仅PC有", Ui.StatusKind.PC)
    }

    data class Item(
        val path: String,
        val size: Long,
        val sha: String?,
        val local: Boolean,
        var status: Status,
        val receiptVerified: Boolean,
        val liveIntegrity: String?
    )

    private enum class Filter(val label: String) {
        ALL("全部"), PHOTO("照片"), VIDEO("视频"), NOT_BACKED("未备份")
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var countView: TextView
    private lateinit var chipsRow: LinearLayout
    private lateinit var selBar: LinearLayout
    private lateinit var selCount: TextView
    private lateinit var safetyCard: LinearLayout
    private lateinit var safetyText: TextView
    private lateinit var personsWrap: LinearLayout
    private lateinit var personsRow: LinearLayout
    /** 人物条渲染代次：异步头像回填只认最新一次渲染（与网格 bind 的 tag 守卫同口径）。 */
    private var personsGen = 0
    private lateinit var chipsOuter: LinearLayout
    // ---- 手机搜电脑记录（fs SEARCH）：能力位由 refreshDiff 的连接
    // 学到（hasSearch），老接收端 / 取不到时 searchWrap 整块隐藏。
    private lateinit var searchWrap: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchKindRow: LinearLayout
    private lateinit var cityChip: TextView
    private var searchCapable = false
    private var searchMode = false
    private var searchKind = ""
    private var searchCity = ""
    private var searchLoc = 0
    private var searchCities: List<FsClient.CityCount> = emptyList()
    private var allSearchItems: List<Item> = emptyList()
    private var searchHitsByPath: Map<String, FsClient.SearchHit> = emptyMap()
    private var searchGen = 0
    private val searchDebounce = Runnable { runSearch() }
    private lateinit var gridView: GridView
    private lateinit var prevPageBtn: Button
    private lateinit var nextPageBtn: Button
    private lateinit var pageLabel: TextView

    /** The current page's items — the ONLY items the grid renders
     *  (design v1.3 pagination: 48/page). */
    private var pageItems: List<Item> = emptyList()
    private var pageIndex = 0
    private var totalCount = 0

    /** Latest snapshot of the local file index (see [FileIndexDb]). */
    @Volatile
    private var indexRows: Map<String, FileIndexDb.Row> = emptyMap()
    private var receipts: Map<String, ReceiptStore.ReceiptFile> = emptyMap()
    private var lastLiveMap: Map<String, FsClient.Record> = emptyMap()
    private val selected = HashSet<String>()

    /** Item snapshots for everything in [selected], kept across pages:
     *  the selection set is global by path (design v1.3: 分页不清空选择）,
     *  and the selection bar / free-up flow read counts from here, not
     *  from the currently rendered page. */
    private val selectionInfo = HashMap<String, Item>()
    private val downloadPct = HashMap<String, Int>()
    private val durations = HashMap<String, Long>()
    private var liveOk: Boolean = false
    private var liveByPath: Map<String, FsClient.Record> = emptyMap()
    private var filterMode = Filter.ALL
    private var poller: Runnable? = null
    private var createdOnce = false
    private var wasPaused = false

    private val thumbIo = Executors.newFixedThreadPool(3)
    private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    /** "pc:" keys with a THUMB fetch currently running (bind guard). */
    private val pcThumbInFlight = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = Ui.page(this, Ui.Page.LIBRARY, "文件库")
        ReceiptStore.refreshPinnedPubkey(this)
        val col = page.content

        // ---- selection-mode action bar: lives at the top of the CONTENT
        // area; the scaffold app bar above it stays fixed and untouched.
        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, Ui.PAGE_TOP),
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 8))
            visibility = View.GONE
            val cancel = TextView(this@LibraryActivity).apply {
                text = "取消"
                textSize = 12.5f
                setTextColor(Ui.BRAND_600)
                typeface = Ui.font(600)
                isClickable = true
                setOnClickListener {
                    selected.clear()
                    selectionInfo.clear()
                    (gridView.adapter as BaseAdapter).notifyDataSetChanged()
                    updateSelectionUi()
                }
            }
            addView(cancel)
            selCount = TextView(this@LibraryActivity).apply {
                textSize = 14f
                setTextColor(Ui.INK)
                typeface = Ui.font(900)
                gravity = Gravity.CENTER
            }
            addView(selCount, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ))
            addView(Ui.accentButton(this@LibraryActivity, "释放空间").apply {
                textSize = 11.5f
                setPadding(Ui.dp(this@LibraryActivity, 12), Ui.dp(this@LibraryActivity, 7),
                    Ui.dp(this@LibraryActivity, 12), Ui.dp(this@LibraryActivity, 7))
                setOnClickListener { startFreeUpSpace() }
            })
        }
        col.addView(selBar)

        // ---- 手机搜电脑记录（fs SEARCH，原型外增补）：搜索框 +
        // 类型 chips + 地点 chip，位于人物条之上。能力位在
        // refreshDiff 里学到后才整块显示（见 searchCapable）。
        searchWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, Ui.PAGE_TOP),
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 2))
            val row1 = LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            searchInput = Ui.field(this@LibraryActivity, "搜照片里的文字、文件名").apply {
                isSingleLine = true
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        main.removeCallbacks(searchDebounce)
                        main.postDelayed(searchDebounce, 300)
                    }
                })
            }
            row1.addView(searchInput, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val clearBtn = TextView(this@LibraryActivity).apply {
                text = "清空"
                textSize = 12.5f
                setTextColor(Ui.BRAND_600)
                typeface = Ui.font(600)
                isClickable = true
                setPadding(Ui.dp(this@LibraryActivity, 10), 0, 0, 0)
                setOnClickListener { clearSearch() }
            }
            row1.addView(clearBtn)
            addView(row1)
            val row2 = LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            searchKindRow = LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row2.addView(searchKindRow)
            cityChip = Ui.filterChip(this@LibraryActivity, "地点 · 全部", false)
            cityChip.setOnClickListener { showCityDialog() }
            row2.addView(cityChip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = Ui.dp(this@LibraryActivity, 6) })
            addView(row2, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@LibraryActivity, 8) })
        }
        col.addView(searchWrap)
        buildSearchKindChips()
        page.headerRight.addView(Ui.xsButton(this, "刷新").apply {
            setOnClickListener { refresh() }
        })

        // ---- filter chips + count
        chipsOuter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, Ui.PAGE_TOP),
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 2))
        }
        chipsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipsOuter.addView(chipsRow, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        countView = TextView(this).apply {
            textSize = 11f
            setTextColor(Ui.SLATE)
        }
        chipsOuter.addView(countView)
        col.addView(chipsOuter)
        buildChips()

        // ---- 照片智能三期：人物条（原型 §05 第四屏）。数据来自 fs
        // PERSONS（refreshDiff 里与 LIST 同一条连接顺带取）；没有
        // 人物、或对端是老接收端时整条保持隐藏，这里只建空壳。
        personsWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 8),
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 2))
            addView(TextView(this@LibraryActivity).apply {
                text = "人物"
                textSize = 12f
                setTextColor(Ui.SLATE)
                typeface = Ui.font(700)
            })
            val scroll = HorizontalScrollView(this@LibraryActivity).apply {
                isHorizontalScrollBarEnabled = false
            }
            personsRow = LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            scroll.addView(personsRow)
            addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@LibraryActivity, 6) })
        }
        col.addView(personsWrap)

        statusView = TextView(this).apply {
            text = "正在读取本地文件索引…"
            textSize = 12f
            setTextColor(Ui.SLATE)
            setPadding(Ui.dp(this@LibraryActivity, 16), 2, Ui.dp(this@LibraryActivity, 16), 4)
        }
        col.addView(statusView)

        gridView = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = Ui.dp(this@LibraryActivity, 110)
            horizontalSpacing = Ui.dp(this@LibraryActivity, 6)
            verticalSpacing = Ui.dp(this@LibraryActivity, 6)
            setPadding(
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 6),
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 8)
            )
            adapter = GridAdapter()
            setOnItemClickListener { _, _, pos, _ -> onItemTap(visibleItems()[pos]) }
            setOnItemLongClickListener { _, _, pos, _ ->
                val item = visibleItems()[pos]
                if (item.status == Status.BACKED) {
                    selected += item.path
                    selectionInfo[item.path] = item
                    (adapter as BaseAdapter).notifyDataSetChanged()
                    updateSelectionUi()
                    true
                } else {
                    false
                }
            }
        }
        // Grid area: the grid plus a centered empty state over it (the
        // same centered-hint treatment as the records page's empty card).
        val gridWrap = FrameLayout(this)
        gridWrap.addView(
            gridView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        emptyView = TextView(this).apply {
            text = "没有可显示的文件。\n完成一次备份后，这里会显示每个文件的备份状态。"
            textSize = 12f
            setTextColor(Ui.SLATE)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.5f)
            setPadding(
                Ui.dp(this@LibraryActivity, 40), 0,
                Ui.dp(this@LibraryActivity, 40), 0
            )
            visibility = View.GONE
        }
        gridWrap.addView(
            emptyView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        col.addView(
            gridWrap,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // ---- pager (design v1.3: bottom-persistent 上一页 / 页码 / 下一页，
        // explicit pages — never infinite scroll)
        val pager = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 4),
                Ui.dp(this@LibraryActivity, 16), Ui.dp(this@LibraryActivity, 4)
            )
        }
        prevPageBtn = Ui.ghostButton(this, "上一页").apply {
            setOnClickListener { turnPage(-1) }
        }
        pager.addView(prevPageBtn)
        pageLabel = TextView(this).apply {
            text = "第 1 / 1 页"
            textSize = 12f
            setTextColor(Ui.SLATE)
            gravity = Gravity.CENTER
        }
        pager.addView(pageLabel, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        nextPageBtn = Ui.ghostButton(this, "下一页").apply {
            setOnClickListener { turnPage(1) }
        }
        pager.addView(nextPageBtn)
        col.addView(pager)

        // ---- 释放安全 card (mandatory before delete; mockup)
        safetyCard = Ui.cardBlock(this) {
            val row = LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(Ui.badge(this@LibraryActivity, "可安全释放", Ui.StatusKind.OK))
            safetyText = TextView(this@LibraryActivity).apply {
                textSize = 11.5f
                setTextColor(Ui.INK_2)
                setLineSpacing(0f, 1.45f)
                setPadding(Ui.dp(this@LibraryActivity, 10), 0, 0, 0)
            }
            row.addView(safetyText, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ))
            addView(row)
        }
        safetyCard.visibility = View.GONE
        col.addView(safetyCard)

        refresh()
        createdOnce = true
        // Poll while visible so 备份中 badges tick with the running session.
        val poll = object : Runnable {
            override fun run() {
                applyProgressBadges()
                main.postDelayed(this, 700)
            }
        }
        poller = poll
        main.post(poll)
    }

    override fun onResume() {
        super.onResume()
        // singleTop tab: returning to this page re-reads state (the activity
        // is reused, not recreated, when navigated to via the bottom bar).
        if (createdOnce && wasPaused) refresh()
    }

    override fun onPause() {
        wasPaused = true
        super.onPause()
    }

    override fun onDestroy() {
        poller?.let { main.removeCallbacks(it) }
        super.onDestroy()
    }

    /** Tab switches are instant in both directions (see [Ui.navBar]). */
    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    // -------------------------------------------------------------- filters

    private fun buildChips() {
        chipsRow.removeAllViews()
        for (f in Filter.values()) {
            val chip = Ui.filterChip(this, f.label, f == filterMode)
            chip.setOnClickListener {
                if (filterMode != f) {
                    filterMode = f
                    // Design rule: a filter change returns to page 1.
                    pageIndex = 0
                    buildChips()
                    refresh()
                }
            }
            chipsRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = Ui.dp(this@LibraryActivity, 6) })
        }
    }

    /** The grid's data source: the current page only (design v1.3). */
    private fun visibleItems(): List<Item> = pageItems

    private fun nameOf(item: Item): String = item.path.substringAfterLast('/')

    private fun updateCount() {
        countView.text = "$totalCount 项"
    }

    private fun totalPages(): Int =
        if (totalCount <= 0) 1 else (totalCount + PAGE_SIZE - 1) / PAGE_SIZE

    private fun renderPager() {
        pageLabel.text = "第 ${pageIndex + 1} / ${totalPages()} 页"
        prevPageBtn.isEnabled = pageIndex > 0
        nextPageBtn.isEnabled = pageIndex < totalPages() - 1
    }

    private fun turnPage(delta: Int) {
        val target = (pageIndex + delta).coerceIn(0, totalPages() - 1)
        if (target == pageIndex) return
        pageIndex = target
        if (searchMode) {
            applySearchPage()
            return
        }
        // Recompute just this page from the cached sources (index SQL
        // page + last receipts/live snapshots) — no rescan, no refetch.
        thread(name = "library-page") {
            val data = computePage(FileIndexDb.get(this), receipts, lastLiveMap)
            main.post {
                applyPage(data)
            }
        }
    }

    // ---------------------------------------------------------------- data

    private fun dcimDir(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)

    // Refresh coalescing: overlapping triggers (onCreate, onResume,
    // post-download, post-delete) collapse into at most one extra pass.
    private val refreshLock = Object()
    private var refreshActive = false
    private var refreshPending = false

    /**
     * Two-phase refresh, index-first:
     *  1. Render immediately from the local file index + stored receipts
     *     (a SQLite read — milliseconds, no DCIM walk at all).
     *  2. In the background, freshen the index with a metadata-only
     *     MediaStore diff, merge the live PC LIST when reachable, and
     *     re-render. No content is read and no hash is computed anywhere
     *     on this page.
     */
    private fun refresh() {
        synchronized(refreshLock) {
            if (refreshActive) {
                refreshPending = true
                return
            }
            refreshActive = true
        }
        thread(name = "library-refresh") {
            var rerun = false
            try {
                val db = FileIndexDb.get(this)
                val receipts0 = ReceiptStore.loadMerged(filesDir)
                val first = computePage(db, receipts0, emptyMap())
                main.post {
                    receipts = receipts0
                    lastLiveMap = emptyMap()
                    applyPage(first)
                }
                refreshDiff(db)
            } finally {
                synchronized(refreshLock) {
                    rerun = refreshPending
                    refreshPending = false
                    refreshActive = false
                }
                if (rerun) refresh()
            }
        }
    }

    private class PageData(val total: Int, val items: List<Item>)

    /**
     * Compute the current page for the active filter (design v1.3).
     *
     * 全部/照片/视频 page through the index in SQL (COUNT + LIMIT/OFFSET,
     * path order — the same order the old full merge produced), merging
     * backup state for just those rows; 仅PC有 items sort after all
     * locals and fill the tail pages. 未备份 is the one exception: its
     * backed-ness is a three-source merge (index + receipts + live
     * LIST), so its candidate list is merged in memory and the page
     * window is cut from it — rendering is still page-bounded (48).
     */
    private fun computePage(
        db: FileIndexDb,
        receiptsMap: Map<String, ReceiptStore.ReceiptFile>,
        liveMap: Map<String, FsClient.Record>
    ): PageData {
        if (filterMode == Filter.NOT_BACKED) {
            val merged = buildItems(db.loadAll(), receiptsMap, liveMap)
            val nb = merged.filter { it.status == Status.NOT_BACKED }
            return PageData(nb.size, pageSlice(nb))
        }
        val kind = when (filterMode) {
            Filter.PHOTO -> FileIndexDb.Kind.IMAGE
            Filter.VIDEO -> FileIndexDb.Kind.VIDEO
            else -> FileIndexDb.Kind.ALL
        }
        val localTotal = db.count(kind)
        val localPaths = db.loadAllPaths()
        val pcOnly = buildPcOnlyItems(receiptsMap, liveMap, localPaths)
        val total = localTotal + pcOnly.size
        val pages = if (total <= 0) 1 else (total + PAGE_SIZE - 1) / PAGE_SIZE
        if (pageIndex > pages - 1) pageIndex = pages - 1
        if (pageIndex < 0) pageIndex = 0
        val start = pageIndex * PAGE_SIZE
        val out = ArrayList<Item>(PAGE_SIZE)
        if (start < localTotal) {
            val rows = db.loadPage(kind, PAGE_SIZE, start)
            val byPath = LinkedHashMap<String, FileIndexDb.Row>()
            for (r in rows) byPath[r.path] = r
            out += buildLocalItems(byPath, receiptsMap, liveMap)
        }
        if (out.size < PAGE_SIZE) {
            val pcStart = maxOf(0, start - localTotal)
            if (pcStart < pcOnly.size) {
                out += pcOnly.subList(
                    pcStart, minOf(pcOnly.size, pcStart + (PAGE_SIZE - out.size))
                )
            }
        }
        return PageData(total, out)
    }

    private fun pageSlice(list: List<Item>): List<Item> {
        val pages = if (list.isEmpty()) 1 else (list.size + PAGE_SIZE - 1) / PAGE_SIZE
        if (pageIndex > pages - 1) pageIndex = pages - 1
        if (pageIndex < 0) pageIndex = 0
        val start = pageIndex * PAGE_SIZE
        if (start >= list.size) return emptyList()
        return list.subList(start, minOf(list.size, start + PAGE_SIZE))
    }

    /** LIST 视图的页面渲染入口：搜索态下不让后台刷新把网格冲回 LIST。 */
    private fun applyPage(data: PageData) {
        if (searchMode) return
        renderPage(data)
    }

    /** Render one computed page (main thread). LIST 与搜索结果共用。 */
    private fun renderPage(data: PageData) {
        totalCount = data.total
        pageItems = data.items
        emptyView.text = if (searchMode) {
            "没有匹配的结果。\n换个关键词，或放宽类型 / 地点筛选试试。"
        } else {
            "没有可显示的文件。\n完成一次备份后，这里会显示每个文件的备份状态。"
        }
        emptyView.visibility = if (data.total == 0) View.VISIBLE else View.GONE
        (gridView.adapter as BaseAdapter).notifyDataSetChanged()
        updateCount()
        renderPager()
    }

    /** Phase 2 of [refresh]: metadata diff + live merge + final render. */
    private fun refreshDiff(db: FileIndexDb) {
        // Freshness diff: MediaStore metadata (path/size/mtime) vs the
        // index. mtime compares at SECOND granularity because MediaStore's
        // DATE_MODIFIED is seconds while the index also carries the
        // engine's millisecond mtimes.
        try {
            val metas = MediaStoreHelper.listDcimMetadata(this, dcimDir())
            val current = db.loadAll()
            val changed = ArrayList<FileIndexDb.Meta>()
            val seen = HashSet<String>()
            for (m in metas) {
                seen += m.relPath
                val row = current[m.relPath]
                when {
                    row == null || row.size != m.size ->
                        changed += FileIndexDb.Meta(m.relPath, m.size, m.mtimeMs, null)
                    row.mtime == 0L ->
                        // Receipt-created placeholder: adopt the real
                        // mtime, keep its backup evidence.
                        db.refreshMtime(m.relPath, m.mtimeMs)
                    row.mtime / 1000 != m.mtimeMs / 1000 ->
                        changed += FileIndexDb.Meta(m.relPath, m.size, m.mtimeMs, null)
                }
            }
            if (changed.isNotEmpty()) db.upsertMetaBatch(changed)
            // Vanished locals: MediaStore alone can lag the filesystem, so
            // a row is dropped only when the file is actually gone (a stat,
            // not a read). If it later shows up in receipts/LIST it renders
            // as 仅PC有, as before.
            val gone = current.keys.filter { it !in seen && !File(dcimDir(), it).exists() }
            if (gone.isNotEmpty()) db.deletePaths(gone)
        } catch (t: Throwable) {
            // Freshness is best effort; the index render stands.
        }

        val mergedReceipts = ReceiptStore.loadMerged(filesDir)
        var live: List<FsClient.Record>? = null
        var persons: List<FsClient.Person>? = null
        try {
            val fs = PcConn.createFsClient(this)
            if (fs != null) {
                fs.connect()
                live = fs.list()
                if (fs.hasSearch()) searchCapable = true
                // 三期人物与 LIST 同一条连接顺带取；persons() 的失败
                // 在 FsClient 内收敛为 null，不牵连 live 的结果。
                if (fs.hasIntel()) persons = fs.persons()
                fs.close()
            }
        } catch (t: Throwable) {
            live = null
        }
        val liveMap = HashMap<String, FsClient.Record>()
        if (live != null) {
            RecordsCache.save(this, live)
            for (r in live) liveMap[r.path] = r
            db.applyPcRecords(live)
        }
        val rows = db.loadAll()
        val page = computePage(db, mergedReceipts, liveMap)
        main.post {
            receipts = mergedReceipts
            indexRows = rows
            liveOk = live != null
            liveByPath = liveMap
            lastLiveMap = liveMap
            // Selection survives paging (global by path); prune only
            // entries whose file vanished from every source.
            val alive = rows.keys + mergedReceipts.keys + liveMap.keys
            selected.retainAll(alive)
            selectionInfo.keys.retainAll(alive)
            if (searchCapable) searchWrap.visibility = View.VISIBLE
            if (!searchMode) {
                statusView.text = if (liveOk) "电脑记录为实时" else "电脑离线（按回执判断）"
            }
            renderPersons(persons)
            applyPage(page)
            updateSelectionUi()
        }
    }

    /**
     * Merge the three state sources into grid items. Local rows come from
     * the index; a local file counts as 已备份 when the index already
     * confirms the PC holds its (path, size, mtime), or a verified receipt
     * vouches for it (see [receiptVouches]), or the live LIST holds an
     * integrity-ok record with matching size (and matching sha whenever
     * the index knows one), or a known sha appears in any verified
     * receipt (renamed-file fallback, as before).
     */
    private fun buildItems(
        rows: Map<String, FileIndexDb.Row>,
        receiptsMap: Map<String, ReceiptStore.ReceiptFile>,
        liveMap: Map<String, FsClient.Record>
    ): List<Item> = buildLocalItems(rows, receiptsMap, liveMap) +
        buildPcOnlyItems(receiptsMap, liveMap, rows.keys)

    /** Local half of the merge (also used per-page by [computePage]). */
    private fun buildLocalItems(
        rows: Map<String, FileIndexDb.Row>,
        receiptsMap: Map<String, ReceiptStore.ReceiptFile>,
        liveMap: Map<String, FsClient.Record>
    ): List<Item> {
        val backedShas = HashSet<String>()
        for (rf in receiptsMap.values) backedShas += rf.sha256
        val merged = ArrayList<Item>()
        for ((path, row) in rows) {
            val rf = receiptsMap[path]
            val live = liveMap[path]
            val receiptHit = row.receiptVerified && rf != null && rf.size == row.size &&
                (row.sha256 == null || rf.sha256 == row.sha256)
            val liveHit = live != null && "ok" == live.integrity && live.size == row.size &&
                (row.sha256 == null || live.sha256 == row.sha256)
            val shaHit = row.sha256 != null && backedShas.contains(row.sha256)
            val backed = row.status == FileIndexDb.STATUS_BACKED || receiptHit || liveHit || shaHit
            merged += Item(
                path, row.size,
                row.sha256 ?: live?.sha256 ?: rf?.sha256,
                local = true,
                status = if (backed) Status.BACKED else Status.NOT_BACKED,
                receiptVerified = receiptHit,
                liveIntegrity = live?.integrity ?: row.pcIntegrity
            )
        }
        return merged
    }

    /** PC-only half of the merge: in receipts / live LIST, not on the phone. */
    private fun buildPcOnlyItems(
        receiptsMap: Map<String, ReceiptStore.ReceiptFile>,
        liveMap: Map<String, FsClient.Record>,
        localPaths: Set<String>
    ): List<Item> {
        val pcOnlyPaths = (receiptsMap.keys + liveMap.keys).filter { it !in localPaths }
        val out = ArrayList<Item>()
        for (p in pcOnlyPaths.sorted()) {
            val rec = liveMap[p]
            val rf = receiptsMap[p]
            out += Item(
                p, rec?.size ?: rf?.size ?: -1, rec?.sha256 ?: rf?.sha256,
                local = false, status = Status.PC_ONLY,
                receiptVerified = rf != null, liveIntegrity = rec?.integrity
            )
        }
        return out
    }

    /**
     * §6.4 evidence check, aligned with stream-hash semantics: a verified
     * receipt vouches for [item] when path+size match and either the sha
     * is known to match, or no local sha is known and the index recorded
     * this receipt against the item's exact (size, mtime) during the
     * session (receipt_verified — the index clears it whenever the file's
     * size or mtime later changes).
     */
    private fun receiptVouches(item: Item): Boolean {
        val rf = receipts[item.path] ?: return false
        if (rf.size != item.size) return false
        val sha = item.sha
        if (sha != null) return rf.sha256 == sha
        val row = indexRows[item.path] ?: return false
        return row.receiptVerified && row.size == item.size
    }

    private fun applyProgressBadges() {
        if (!BackupProgress.active) return
        var changed = false
        for (it in pageItems) {
            if (it.local && it.path == BackupProgress.currentPath &&
                it.status != Status.BACKED
            ) {
                it.status = Status.BACKING_UP
                changed = true
            }
        }
        if (changed) (gridView.adapter as BaseAdapter).notifyDataSetChanged()
    }

    // ------------------------------------------------------------ selection

    private fun updateSelectionUi() {
        val selecting = selected.isNotEmpty()
        // Only the in-content action bar appears; the app bar above it
        // stays fixed and visible, so entering/leaving selection mode
        // never shifts the page's top chrome.
        selBar.visibility = if (selecting) View.VISIBLE else View.GONE
        safetyCard.visibility = if (selecting) View.VISIBLE else View.GONE
        if (!selecting) return
        // Counts come from the cross-page selection snapshots, not the
        // rendered page (design v1.3: 选择跨页保留已选计数）.
        val chosen = selectionInfo.values.toList()
        val verified = chosen.count { c -> receiptVouches(c) }
        val bytes = chosen.sumOf { it.size }
        selCount.text = "已选 ${chosen.size} 项"
        safetyText.text = "所选 ${chosen.size} 项中 $verified 项持有已验证回执，预计释放 " +
            "${Ui.humanSize(bytes)}。点「释放空间」时将逐项复核回执与电脑记录，未通过校验的文件会自动排除、不会删除。"
    }

    private fun onItemTap(item: Item) {
        if (selected.isNotEmpty()) {
            // Selection mode (entered by long-press): a tap only toggles
            // releasable (backed-up) items — it never opens the preview or
            // the player. Leaving selection mode stays as it was: clear
            // the selection via 取消 in the selection bar.
            if (item.status == Status.BACKED) {
                if (!selected.add(item.path)) {
                    selected.remove(item.path)
                    selectionInfo.remove(item.path)
                } else {
                    selectionInfo[item.path] = item
                }
                (gridView.adapter as BaseAdapter).notifyDataSetChanged()
                updateSelectionUi()
            }
            return
        }
        // Images open the full-screen preview (mockup 照片预览页）.
        if (MediaStoreHelper.isImageName(nameOf(item))) {
            openPreview(item)
            return
        }
        // Videos open the player (design v1.1): the local file when the
        // phone still holds a backed-up copy, otherwise the PC copy
        // streamed over the tunnel. A plain tap never selects — selection
        // is long-press only.
        if (MediaStoreHelper.isPlayableName(nameOf(item))) {
            val localFile = File(dcimDir(), item.path)
            when {
                item.local && localFile.isFile && item.status == Status.BACKED ->
                    startActivity(
                        Intent(this, PlayerActivity::class.java)
                            .putExtra(PlayerActivity.EXTRA_PATH, item.path)
                            .putExtra(PlayerActivity.EXTRA_SIZE, item.size)
                            .putExtra(
                                PlayerActivity.EXTRA_LOCAL_FILE,
                                localFile.absolutePath
                            )
                    )
                item.status == Status.BACKED ->
                    startActivity(
                        Intent(this, PlayerActivity::class.java)
                            .putExtra(PlayerActivity.EXTRA_PATH, item.path)
                            .putExtra(PlayerActivity.EXTRA_SIZE, item.size)
                    )
                item.status == Status.PC_ONLY -> showPcOnlyActions(item)
                else -> Toast.makeText(
                    this, "该文件尚未备份，去「备份」页点「立即备份」", Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        when (item.status) {
            Status.BACKED -> Toast.makeText(
                this, "已备份到电脑 · 长按可多选并释放空间", Toast.LENGTH_SHORT
            ).show()
            Status.PC_ONLY -> showPcOnlyActions(item)
            else -> Toast.makeText(
                this, "该文件尚未备份，去「备份」页点「立即备份」", Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** PC-only item actions: stream-play (videos) / download back. */
    private fun showPcOnlyActions(item: Item) {
        val name = nameOf(item)
        val options = mutableListOf<String>()
        if (MediaStoreHelper.isPlayableName(name)) options += "播放（流式）"
        options += "下载回手机"
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(options.toTypedArray()) { _, which ->
                if (options[which].startsWith("播放")) {
                    startActivity(
                        Intent(this, PlayerActivity::class.java)
                            .putExtra(PlayerActivity.EXTRA_PATH, item.path)
                            .putExtra(PlayerActivity.EXTRA_SIZE, item.size)
                    )
                } else {
                    downloadBack(item)
                }
            }
            .show()
    }

    private fun openPreview(tapped: Item) {
        val images = visibleItems().filter { MediaStoreHelper.isImageName(nameOf(it)) }
        val idx = images.indexOfFirst { it.path == tapped.path }
        if (idx < 0) return
        val paths = ArrayList<String>()
        val sizes = LongArray(images.size)
        val dates = LongArray(images.size)
        val locals = BooleanArray(images.size)
        val statuses = IntArray(images.size)
        images.forEachIndexed { i, it ->
            paths += it.path
            sizes[i] = it.size
            locals[i] = it.local
            statuses[i] = when (it.status) {
                Status.BACKED -> PhotoPreviewActivity.ST_BACKED
                Status.PC_ONLY -> PhotoPreviewActivity.ST_PC_ONLY
                Status.BACKING_UP -> PhotoPreviewActivity.ST_BACKING
                Status.NOT_BACKED -> PhotoPreviewActivity.ST_NOT_BACKED
            }
            dates[i] = when {
                it.local -> File(dcimDir(), it.path).lastModified()
                liveByPath[it.path] != null -> liveByPath[it.path]!!.backedAt
                else -> receipts[it.path]?.ts ?: 0L
            }
        }
        startActivity(
            Intent(this, PhotoPreviewActivity::class.java)
                .putStringArrayListExtra(PhotoPreviewActivity.EXTRA_PATHS, paths)
                .putExtra(PhotoPreviewActivity.EXTRA_INDEX, idx)
                .putExtra(PhotoPreviewActivity.EXTRA_SIZES, sizes)
                .putExtra(PhotoPreviewActivity.EXTRA_DATES, dates)
                .putExtra(PhotoPreviewActivity.EXTRA_LOCALS, locals)
                .putExtra(PhotoPreviewActivity.EXTRA_STATUSES, statuses)
                .putExtra(PhotoPreviewActivity.EXTRA_KIND, PhotoPreviewActivity.KIND_LIBRARY)
                .putExtra(PhotoPreviewActivity.EXTRA_SHAS,
                    ArrayList(images.map { it.sha ?: "" }))
        )
    }

    private fun downloadBack(item: Item) {
        thread(name = "library-download") {
            try {
                val fs = PcConn.createFsClient(this) ?: throw IllegalStateException("无设备身份")
                val tmp = fs.download(item.path, item.size, item.sha, File(cacheDir, "restore-tmp")) { done, total ->
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    if (downloadPct[item.path] != pct) {
                        downloadPct[item.path] = pct
                        main.post { (gridView.adapter as BaseAdapter).notifyDataSetChanged() }
                    }
                }
                fs.close()
                val uri = MediaStoreHelper.publishToRestoreFolder(
                    this, tmp, item.path.substringAfterLast('/')
                )
                main.post {
                    downloadPct.remove(item.path)
                    Toast.makeText(
                        this,
                        if (uri != null) "已下载到 DCIM/NiuBackupRestore" else "保存到相册失败",
                        Toast.LENGTH_LONG
                    ).show()
                    refresh()
                }
            } catch (t: Throwable) {
                main.post {
                    downloadPct.remove(item.path)
                    Toast.makeText(this, "下载失败: ${t.message}", Toast.LENGTH_LONG).show()
                    (gridView.adapter as BaseAdapter).notifyDataSetChanged()
                }
            }
        }
    }

    // ------------------------------------------------- 手机搜电脑记录（fs SEARCH）

    /** 搜索态判定：关键词非空，或任一筛选偏离默认。 */
    private fun isSearchActive(): Boolean =
        searchInput.text.toString().isNotBlank() || searchKind.isNotEmpty() ||
            searchCity.isNotEmpty() || searchLoc != 0

    private fun buildSearchKindChips() {
        searchKindRow.removeAllViews()
        val kinds = listOf("" to "全部", "image" to "照片", "video" to "视频")
        for ((kind, label) in kinds) {
            val chip = Ui.filterChip(this, label, searchKind == kind)
            chip.setOnClickListener {
                if (searchKind != kind) {
                    searchKind = kind
                    buildSearchKindChips()
                    scheduleSearch()
                }
            }
            searchKindRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = Ui.dp(this@LibraryActivity, 6) })
        }
    }

    private fun cityChipLabel(): String = when {
        searchCity.isNotEmpty() -> "地点 · $searchCity"
        searchLoc == 1 -> "地点 · 有定位"
        searchLoc == 2 -> "地点 · 无定位"
        else -> "地点 · 全部"
    }

    /** filterChip 的选中样式在创建时定死，换标签时按原位重建。 */
    private fun updateCityChip() {
        val parent = cityChip.parent as? ViewGroup ?: return
        val lp = cityChip.layoutParams as LinearLayout.LayoutParams
        val idx = parent.indexOfChild(cityChip)
        parent.removeView(cityChip)
        cityChip = Ui.filterChip(this, cityChipLabel(),
            searchLoc != 0 || searchCity.isNotEmpty())
        cityChip.setOnClickListener { showCityDialog() }
        parent.addView(cityChip, idx, lp)
    }

    /** 地点单选：全部地点 / 有定位 / 无定位 + 最近一次响应的城市计数。 */
    private fun showCityDialog() {
        val labels = ArrayList<String>()
        labels += "全部地点"
        labels += "有定位"
        labels += "无定位"
        for (cc in searchCities) labels += "${cc.city}（${cc.count}）"
        val checked = when {
            searchCity.isNotEmpty() ->
                3 + searchCities.indexOfFirst { it.city == searchCity }.coerceAtLeast(0)
            searchLoc == 1 -> 1
            searchLoc == 2 -> 2
            else -> 0
        }
        AlertDialog.Builder(this)
            .setTitle("地点")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                when {
                    which == 0 -> { searchCity = ""; searchLoc = 0 }
                    which == 1 -> { searchCity = ""; searchLoc = 1 }
                    which == 2 -> { searchCity = ""; searchLoc = 2 }
                    else -> { searchCity = searchCities[which - 3].city; searchLoc = 0 }
                }
                dlg.dismiss()
                updateCityChip()
                scheduleSearch()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun scheduleSearch() {
        main.removeCallbacks(searchDebounce)
        main.postDelayed(searchDebounce, 300)
    }

    /**
     * 跑一次 SEARCH 并切到搜索态渲染。关键词与筛选都回到默认时退出
     * 搜索态（见 [exitSearchMode]）。结果按 PersonActivity 的口径转
     * Item：本机有原件 = 已备份、本机没有 = 仅PC有——网格渲染、
     * 缩略图（本地解码 / PC THUMB）与预览 extras 因此与人物页同路，
     * 不另写一套。
     */
    private fun runSearch() {
        if (!searchCapable) return
        if (!isSearchActive()) {
            exitSearchMode()
            return
        }
        val gen = ++searchGen
        val q = searchInput.text.toString().trim()
        val kind = searchKind
        val city = searchCity
        val loc = searchLoc
        if (!searchMode) {
            searchMode = true
            applySearchChrome()
        }
        statusView.text = "正在搜索电脑记录…"
        thread(name = "library-search") {
            var result: FsClient.SearchResult? = null
            try {
                val fs = PcConn.createFsClient(this)
                if (fs != null) {
                    try {
                        result = fs.search(q, kind, city, loc, 200)
                    } finally {
                        fs.close()
                    }
                }
            } catch (t: Throwable) {
                result = null
            }
            val r = result
            main.post {
                if (gen != searchGen || !searchMode) return@post
                if (r == null) {
                    statusView.text = "搜索失败：电脑不在线，或接收端版本较旧。"
                    allSearchItems = emptyList()
                    searchHitsByPath = emptyMap()
                    applySearchPage()
                    return@post
                }
                searchCities = r.cities
                updateCityChip()
                val byPath = HashMap<String, FsClient.SearchHit>()
                val items = ArrayList<Item>()
                for (h in r.hits) {
                    byPath[h.path] = h
                    items += hitToItem(h)
                }
                searchHitsByPath = byPath
                allSearchItems = items
                pageIndex = 0
                statusView.text = "共 ${r.total} 条 · 来自电脑记录"
                applySearchPage()
            }
        }
    }

    private fun hitToItem(h: FsClient.SearchHit): Item {
        val f = File(dcimDir(), h.path)
        val isLocal = f.isFile
        val live = lastLiveMap[h.path]
        return Item(
            h.path,
            if (isLocal) f.length() else (live?.size ?: -1),
            live?.sha256,
            local = isLocal,
            status = if (isLocal) Status.BACKED else Status.PC_ONLY,
            receiptVerified = false,
            liveIntegrity = live?.integrity
        )
    }

    /** 搜索结果分页渲染（与 LIST 共用 pager 与 [renderPage]）。 */
    private fun applySearchPage() {
        val total = allSearchItems.size
        val pages = if (total <= 0) 1 else (total + PAGE_SIZE - 1) / PAGE_SIZE
        if (pageIndex > pages - 1) pageIndex = pages - 1
        if (pageIndex < 0) pageIndex = 0
        val start = pageIndex * PAGE_SIZE
        val slice = if (start >= total) emptyList()
        else allSearchItems.subList(start, minOf(total, start + PAGE_SIZE))
        renderPage(PageData(total, slice))
    }

    private fun exitSearchMode() {
        if (!searchMode) return
        searchMode = false
        searchGen++
        allSearchItems = emptyList()
        searchHitsByPath = emptyMap()
        applySearchChrome()
        refresh()
    }

    /** 清空关键词与全部筛选，回到 LIST 视图。 */
    private fun clearSearch() {
        searchInput.setText("")
        if (searchKind.isNotEmpty() || searchCity.isNotEmpty() || searchLoc != 0) {
            searchKind = ""
            searchCity = ""
            searchLoc = 0
            buildSearchKindChips()
            updateCityChip()
        }
        main.removeCallbacks(searchDebounce)
        exitSearchMode()
    }

    /** 搜索态隐藏 LIST 的筛选 chips：两套筛选语义不同，同屏会打架。 */
    private fun applySearchChrome() {
        chipsOuter.visibility = if (searchMode) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------ §6.4 flow

    private fun startFreeUpSpace() {
        // Candidates come from the cross-page selection snapshots.
        val candidates = selectionInfo.values
            .filter { it.status == Status.BACKED && it.path in selected }
            .sortedBy { it.path }
        if (candidates.isEmpty()) {
            Toast.makeText(this, "先点选标有「已备份」的文件", Toast.LENGTH_SHORT).show()
            return
        }
        thread(name = "freeup-precheck") {
            // Gate 1 (always): a signature-verified receipt must vouch for
            // the file — same sha256 as the current local copy, or, when no
            // local sha is known (stream-hash), the index's receipt flag
            // for this exact (size, mtime). See receiptVouches.
            receipts = ReceiptStore.loadMerged(filesDir)
            try {
                indexRows = FileIndexDb.get(this).loadAll()
            } catch (t: Throwable) {
                // Keep the previous snapshot; the gate degrades to sha-only.
            }
            val receiptOk = candidates.filter { c -> receiptVouches(c) }
            // Gate 2 (when the PC is reachable): live integrity cross-check —
            // suspect or missing records are excluded, never silently deleted.
            var excluded = candidates.size - receiptOk.size
            var finalList = receiptOk
            var checkedLive = false
            try {
                val fs = PcConn.createFsClient(this)
                if (fs != null) {
                    fs.connect()
                    val live = fs.list()
                    fs.close()
                    val byPath = live.associateBy { it.path }
                    val before = finalList.size
                    finalList = finalList.filter { c ->
                        val r = byPath[c.path]
                        r != null && "ok" == r.integrity && r.size == c.size &&
                            (c.sha == null || r.sha256 == c.sha)
                    }
                    excluded += before - finalList.size
                    checkedLive = true
                }
            } catch (t: Throwable) {
                checkedLive = false
            }
            val totalBytes = finalList.sumOf { it.size }
            main.post { confirmFreeUpSpace(finalList, totalBytes, excluded, checkedLive) }
        }
    }

    private fun confirmFreeUpSpace(
        list: List<Item>, totalBytes: Long, excluded: Int, checkedLive: Boolean
    ) {
        if (list.isEmpty()) {
            Toast.makeText(this, "没有通过校验的可删除文件", Toast.LENGTH_LONG).show()
            return
        }
        val sb = StringBuilder()
        sb.append("将删除本机上的 ${list.size} 个文件（共 ${Ui.humanSize(totalBytes)}），")
        sb.append("它们已完整备份到你的电脑（${PcConn.pcHost(this)} 的备份目录）。")
        sb.append("删除后可随时从电脑下载回手机。")
        if (!checkedLive) {
            sb.append("\n\n注意：本次未连接电脑做实时核对，依据的是手机保存的备份回执。")
        }
        if (excluded > 0) {
            sb.append("\n\n另有 $excluded 个文件未通过校验，已自动排除。")
        }
        AlertDialog.Builder(this)
            .setTitle("释放空间")
            .setMessage(sb.toString())
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> executeDelete(list) }
            .show()
    }

    private fun executeDelete(list: List<Item>) {
        val files = list.map { File(dcimDir(), it.path) }
        val pending = MediaStoreHelper.createDeleteRequest(this, files)
        if (pending != null) {
            try {
                startIntentSenderForResult(
                    pending.intentSender, REQ_DELETE, null, 0, 0, 0
                )
            } catch (t: Throwable) {
                Toast.makeText(this, "调起系统确认失败: ${t.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            // Pre-API-30 inline path (or nothing found): verify by existence.
            reportDeleteResult(files)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DELETE) {
            val files = selectionInfo.values
                .filter { it.path in selected && it.status == Status.BACKED }
                .map { File(dcimDir(), it.path) }
            reportDeleteResult(files)
        }
    }

    private fun reportDeleteResult(files: List<File>) {
        val gone = files.count { !it.exists() }
        Toast.makeText(
            this,
            "已删除 $gone 个文件，空间已释放；它们仍在电脑上（仅PC有）",
            Toast.LENGTH_LONG
        ).show()
        selected.clear()
        selectionInfo.clear()
        refresh()
    }

    // ------------------------------------------------------------ 人物条（三期）

    /**
     * 渲染人物条：null（老接收端 / 取数失败）与空列表都整条隐藏。
     * 头像 = 封面照片 THUMB 里按人脸 bbox 裁出的脸、裁成圆形；裁
     * 不到时保留色块 + 首字占位（原型 §05 的占位口径）。
     */
    private fun renderPersons(persons: List<FsClient.Person>?) {
        if (persons.isNullOrEmpty()) {
            personsWrap.visibility = View.GONE
            return
        }
        val gen = ++personsGen
        personsRow.removeAllViews()
        val palette = intArrayOf(
            Ui.BRAND_600, Color.rgb(0xB7, 0x79, 0x1F), Color.rgb(0x5B, 0x7C, 0x99),
            Color.rgb(0x7A, 0x5C, 0x9E), Color.rgb(0x3E, 0x7C, 0x59))
        persons.forEachIndexed { idx, p ->
            personsRow.addView(personCell(p, palette[idx % palette.size], gen))
        }
        personsWrap.visibility = View.VISIBLE
    }

    private fun personCell(p: FsClient.Person, color: Int, gen: Int): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Ui.dp(this@LibraryActivity, 6), Ui.dp(this@LibraryActivity, 2),
                Ui.dp(this@LibraryActivity, 6), Ui.dp(this@LibraryActivity, 2))
            isClickable = true
            setOnClickListener {
                startActivity(Intent(this@LibraryActivity, PersonActivity::class.java)
                    .putExtra(PersonActivity.EXTRA_ID, p.id)
                    .putExtra(PersonActivity.EXTRA_NAME, p.name ?: "")
                    .putExtra(PersonActivity.EXTRA_COUNT, p.count))
            }
        }
        val frame = FrameLayout(this).apply {
            background = Ui.circleDrawable(this@LibraryActivity, color)
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(img, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val letter = TextView(this).apply {
            text = p.name?.firstOrNull()?.toString() ?: "?"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Ui.font(800)
            gravity = Gravity.CENTER
        }
        frame.addView(letter, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        cell.addView(frame, LinearLayout.LayoutParams(
            Ui.dp(this, 40), Ui.dp(this, 40)))
        cell.addView(TextView(this).apply {
            text = p.name ?: "未命名"
            textSize = 11f
            setTextColor(Ui.INK)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(
            Ui.dp(this, 56), ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ui.dp(this@LibraryActivity, 3) })
        cell.addView(TextView(this).apply {
            text = "${p.count} 张"
            textSize = 10f
            setTextColor(Ui.SLATE)
            gravity = Gravity.CENTER
        })
        if (p.coverPath != null) loadPersonAvatar(p, gen) { bmp ->
            img.setImageBitmap(circleCrop(bmp))
            letter.visibility = View.GONE
        }
        return cell
    }

    /** 封面 THUMB → 人脸裁切位图（后台，与网格缩略图共用 thumbIo 线程池）。 */
    private fun loadPersonAvatar(p: FsClient.Person, gen: Int, cb: (Bitmap) -> Unit) {
        val path = p.coverPath ?: return
        thumbIo.execute {
            var bmp: Bitmap? = null
            try {
                val fs = PcConn.createFsClient(this@LibraryActivity)
                if (fs != null) {
                    try {
                        val bytes = fs.thumb(path)
                        if (bytes != null) {
                            val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (full != null) bmp = cropFaceRegion(full, p)
                        }
                    } finally {
                        fs.close()
                    }
                }
            } catch (t: Throwable) {
                // 头像取不到就保留占位，不报错。
            }
            val got = bmp
            if (got != null) main.post { if (gen == personsGen) cb(got) }
        }
    }

    /**
     * 按 faces.bbox（原图坐标）+ 原图尺寸换算比例，在 THUMB 位图上
     * 裁脸：以脸框中心取 max(宽, 高)×1.8 的正方形并夹回图内；
     * bbox / 尺寸缺失或坏了时退回中央正方形裁切。
     */
    private fun cropFaceRegion(full: Bitmap, p: FsClient.Person): Bitmap {
        val w = full.width
        val h = full.height
        var side = minOf(w, h)
        var cx = w / 2f
        var cy = h / 2f
        try {
            val bbox = p.coverBbox?.let { JSONObject(it) }
            val iw = p.coverWidth ?: 0
            val ih = p.coverHeight ?: 0
            if (bbox != null && iw > 0 && ih > 0) {
                val fx = bbox.getDouble("x") / iw
                val fy = bbox.getDouble("y") / ih
                val fw = bbox.getDouble("w") / iw
                val fh = bbox.getDouble("h") / ih
                cx = ((fx + fw / 2) * w).toFloat()
                cy = ((fy + fh / 2) * h).toFloat()
                side = (maxOf(fw * w, fh * h) * 1.8).toInt()
                    .coerceIn(16, maxOf(w, h))
            }
        } catch (t: Throwable) {
            // bbox 解析失败：中央裁切兜底。
        }
        val x = (cx - side / 2).toInt().coerceIn(0, maxOf(0, w - side))
        val y = (cy - side / 2).toInt().coerceIn(0, maxOf(0, h - side))
        val s = minOf(side, w - x, h - y).coerceAtLeast(1)
        return Bitmap.createBitmap(full, x, y, s, s)
    }

    /** 正方形位图裁成圆形（头像用）。 */
    private fun circleCrop(src: Bitmap): Bitmap {
        val size = minOf(src.width, src.height)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val clip = Path().apply {
            addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW)
        }
        canvas.clipPath(clip)
        canvas.drawBitmap(src, (size - src.width) / 2f, (size - src.height) / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG))
        return out
    }

    // ------------------------------------------------------------ thumbnails

    private fun bindThumbnail(item: Item, image: ImageView) {
        val key = if (item.local) "f:" + File(dcimDir(), item.path).absolutePath else "pc:" + item.path
        image.tag = key
        thumbCache.get(key)?.let {
            image.setImageBitmap(it)
            return
        }
        image.setImageResource(android.R.drawable.ic_menu_gallery)
        if (!item.local) {
            // PC-only (§7.1): no local bytes to decode — fetch the
            // PC-generated thumbnail over the fs channel instead of
            // leaving the placeholder forever (walkthrough #30; the
            // same THUMB call the 记录 page uses), cached in the same
            // LruCache under this item's "pc:" key.
            fetchPcThumb(item.path, key, image)
            return
        }
        val file = File(dcimDir(), item.path)
        thumbIo.execute {
            val bmp = decodeThumb(file, item.path)
            if (bmp != null) {
                thumbCache.put(key, bmp)
                main.post {
                    if (image.tag == key) image.setImageBitmap(bmp)
                }
            }
        }
    }

    /** Fetch a PC-only item's thumbnail via fs THUMB, at most one
     *  in-flight fetch per key; the result lands in [thumbCache] under
     *  the same "pc:" key the binder checks first. Any failure just
     *  leaves the placeholder — a later bind may retry. */
    private fun fetchPcThumb(path: String, key: String, image: ImageView) {
        synchronized(pcThumbInFlight) {
            if (!pcThumbInFlight.add(key)) return
        }
        thumbIo.execute {
            try {
                val fs = PcConn.createFsClient(this) ?: return@execute
                try {
                    val bytes = fs.thumb(path)
                    if (bytes != null) {
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            thumbCache.put(key, bmp)
                            main.post {
                                if (image.tag == key) image.setImageBitmap(bmp)
                            }
                        }
                    }
                } finally {
                    fs.close()
                }
            } catch (t: Throwable) {
                // Placeholder stays.
            } finally {
                synchronized(pcThumbInFlight) { pcThumbInFlight.remove(key) }
            }
        }
    }

    private fun decodeThumb(file: File, relPath: String): Bitmap? {
        if (!file.isFile) return null
        val name = file.name.lowercase()
        return try {
            if (MediaStoreHelper.isVideoName(name)) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.let { durations[relPath] = it }
                    mmr.getFrameAtTime(0)?.let { scaleToWidth(it, 256) }
                } finally {
                    try {
                        mmr.release()
                    } catch (t: Throwable) {
                        // ignore
                    }
                }
            } else {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                if (opts.outWidth <= 0) return null
                var sample = 1
                while (opts.outWidth / sample > 256 || opts.outHeight / sample > 256) sample *= 2
                BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                )
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun scaleToWidth(bmp: Bitmap, width: Int): Bitmap {
        if (bmp.width <= width) return bmp
        val h = (bmp.height * width.toFloat() / bmp.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, width, h, true)
    }

    // --------------------------------------------------------------- adapter

    private inner class GridAdapter : BaseAdapter() {
        override fun getCount(): Int = visibleItems().size
        override fun getItem(position: Int): Any = visibleItems()[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = visibleItems()[position]
            val cellSize = Ui.dp(this@LibraryActivity, 110)
            val cell = (convertView as? LinearLayout) ?: buildCell(cellSize)
            val frame = cell.getChildAt(0) as FrameLayout
            val image = frame.getChildAt(0) as ImageView
            val badge = frame.getChildAt(1) as TextView
            val check = frame.getChildAt(2) as TextView
            val duration = frame.getChildAt(3) as TextView
            val pcOverlay = frame.getChildAt(4) as View
            val name = cell.getChildAt(1) as TextView

            // Selection outline: 2.5dp brand stroke inset (mockup).
            frame.background = if (item.path in selected) {
                Ui.rounded(this@LibraryActivity, Ui.SLATE_BG, Ui.R_TILE, Ui.BRAND_600, 3)
            } else {
                Ui.rounded(this@LibraryActivity, Ui.SLATE_BG, Ui.R_TILE)
            }
            bindThumbnail(item, image)
            // 搜索态：命中行第二行给文字片段（无片段时给城市），
            // 让 OCR 命中肉眼可辨（与桌面图库的命中呈现同口径）。
            val hit = if (searchMode) searchHitsByPath[item.path] else null
            val sub = hit?.snippet?.replace('\n', ' ') ?: hit?.city?.let { "📍 $it" }
            if (sub != null) {
                name.maxLines = 2
                name.text = item.path.substringAfterLast('/') + "\n" + sub
            } else {
                name.maxLines = 1
                name.text = item.path.substringAfterLast('/')
            }
            val pct = downloadPct[item.path]
            badge.text = when {
                pct != null -> "下载中 $pct%"
                item.status == Status.BACKING_UP -> "备份中 ${BackupProgress.percent}%"
                else -> item.status.label
            }
            val kind = if (pct != null) Ui.StatusKind.RUN else item.status.kind
            badge.setTextColor(kind.text)
            badge.background = Ui.rounded(this@LibraryActivity, kind.bg, Ui.R_BADGE)
            check.visibility = if (item.path in selected) View.VISIBLE else View.GONE
            // Duration chip for local videos; ▶ marker when duration unknown.
            val durMs = durations[item.path]
            duration.visibility = when {
                !MediaStoreHelper.isVideoName(nameOf(item)) -> View.GONE
                durMs != null -> {
                    duration.text = fmtDuration(durMs)
                    View.VISIBLE
                }
                else -> {
                    duration.text = "▶"
                    View.VISIBLE
                }
            }
            pcOverlay.visibility = if (item.local) View.GONE else View.VISIBLE
            return cell
        }

        private fun buildCell(cellSize: Int): LinearLayout {
            val cell = LinearLayout(this@LibraryActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(1, 1, 1, 1)
            }
            val frame = FrameLayout(this@LibraryActivity).apply {
                layoutParams = LinearLayout.LayoutParams(cellSize, cellSize)
                background = Ui.rounded(this@LibraryActivity, Ui.SLATE_BG, Ui.R_TILE)
                clipToOutline = true
            }
            frame.addView(
                ImageView(this@LibraryActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            // Status badge, pinned bottom-left with a 5dp inset (mockup).
            frame.addView(
                TextView(this@LibraryActivity).apply {
                    textSize = 10.5f
                    typeface = Ui.font(700)
                    setPadding(
                        Ui.dp(this@LibraryActivity, 7), Ui.dp(this@LibraryActivity, 4),
                        Ui.dp(this@LibraryActivity, 7), Ui.dp(this@LibraryActivity, 4)
                    )
                    elevation = Ui.dp(this@LibraryActivity, 2).toFloat()
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ).apply {
                    leftMargin = Ui.dp(this@LibraryActivity, 5)
                    bottomMargin = Ui.dp(this@LibraryActivity, 5)
                }
            )
            // Selection tick: brand circle with white ✓, top-right.
            frame.addView(
                TextView(this@LibraryActivity).apply {
                    text = "✓"
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = Ui.circleDrawable(this@LibraryActivity, Ui.BRAND_600)
                    visibility = View.GONE
                },
                FrameLayout.LayoutParams(
                    Ui.dp(this@LibraryActivity, 19), Ui.dp(this@LibraryActivity, 19),
                    Gravity.TOP or Gravity.END
                ).apply {
                    topMargin = Ui.dp(this@LibraryActivity, 5)
                    rightMargin = Ui.dp(this@LibraryActivity, 5)
                }
            )
            // Duration chip, bottom-right (mockup: dark scrim, radius 5).
            frame.addView(
                TextView(this@LibraryActivity).apply {
                    textSize = 9.5f
                    typeface = Ui.font(700)
                    setTextColor(Color.WHITE)
                    background = Ui.rounded(
                        this@LibraryActivity,
                        Color.argb(0x8C, 0x08, 0x18, 0x1E), 5
                    )
                    setPadding(
                        Ui.dp(this@LibraryActivity, 5), Ui.dp(this@LibraryActivity, 2),
                        Ui.dp(this@LibraryActivity, 5), Ui.dp(this@LibraryActivity, 2)
                    )
                    visibility = View.GONE
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    rightMargin = Ui.dp(this@LibraryActivity, 5)
                    bottomMargin = Ui.dp(this@LibraryActivity, 5)
                }
            )
            // 仅PC有 dim + centered PC marker (mockup).
            val pcOverlay = LinearLayout(this@LibraryActivity).apply {
                gravity = Gravity.CENTER
                setBackgroundColor(Color.argb(0x57, 0x26, 0x36, 0x42))
                visibility = View.GONE
                addView(TextView(this@LibraryActivity).apply {
                    text = "PC"
                    textSize = 12f
                    typeface = Ui.font(800)
                    setTextColor(Color.WHITE)
                    background = Ui.rounded(
                        this@LibraryActivity, Color.TRANSPARENT, 999, Color.WHITE, 1
                    )
                    setPadding(
                        Ui.dp(this@LibraryActivity, 8), Ui.dp(this@LibraryActivity, 4),
                        Ui.dp(this@LibraryActivity, 8), Ui.dp(this@LibraryActivity, 4)
                    )
                })
            }
            frame.addView(
                pcOverlay,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            cell.addView(frame)
            cell.addView(
                TextView(this@LibraryActivity).apply {
                    textSize = 11f
                    setTextColor(Ui.INK_2)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(2, Ui.dp(this@LibraryActivity, 3), 2, 0)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            return cell
        }
    }

    private fun fmtDuration(ms: Long): String {
        val totalSec = ms / 1000
        return "%02d:%02d".format(totalSec / 60, totalSec % 60)
    }


    companion object {
        private const val REQ_DELETE = 4711

        /** Design v1.3: library pages hold 48 items (6,269 ≈ 131 pages). */
        const val PAGE_SIZE = 48
    }
}
