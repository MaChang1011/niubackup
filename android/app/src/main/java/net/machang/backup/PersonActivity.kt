package net.machang.backup

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/**
 * 人物页（照片智能三期，原型 §05 第四屏的下钻页）：某一个人的全部
 * 照片网格，尽量薄——数据经 fs PERSON_PHOTOS 取路径列表（接收端
 * 按会话 (user, device) 作用域回，与文件库 LIST 同口径）；缩略图
 * 优先本地解码、本地没有时走 PC 的 THUMB（与文件库同一套路）；
 * 点照片进 PhotoPreviewActivity（与文件库 openPreview 同一套
 * extras）。取数失败只显示一行提示，不崩、不弹错。
 */
class PersonActivity : Activity() {

    companion object {
        const val EXTRA_ID = "person_id"
        const val EXTRA_NAME = "person_name"
        const val EXTRA_COUNT = "person_count"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var gridView: GridView
    private var paths: List<String> = emptyList()

    private val thumbIo = Executors.newFixedThreadPool(3)
    private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val pcThumbInFlight = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val personId = intent.getLongExtra(EXTRA_ID, -1)
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotEmpty() } ?: "未命名"
        val count = intent.getIntExtra(EXTRA_COUNT, 0)
        val page = Ui.page(this, Ui.Page.LIBRARY, name)
        val col = page.content
        statusView = TextView(this).apply {
            text = if (count > 0) "共 $count 张 · 正在从电脑读取…" else "正在从电脑读取…"
            textSize = 12f
            setTextColor(Ui.SLATE)
            setPadding(Ui.dp(this@PersonActivity, 16),
                Ui.dp(this@PersonActivity, Ui.PAGE_TOP),
                Ui.dp(this@PersonActivity, 16), Ui.dp(this@PersonActivity, 4))
        }
        col.addView(statusView)
        gridView = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = Ui.dp(this@PersonActivity, 110)
            horizontalSpacing = Ui.dp(this@PersonActivity, 6)
            verticalSpacing = Ui.dp(this@PersonActivity, 6)
            setPadding(Ui.dp(this@PersonActivity, 16), Ui.dp(this@PersonActivity, 6),
                Ui.dp(this@PersonActivity, 16), Ui.dp(this@PersonActivity, 8))
            adapter = PersonAdapter()
            setOnItemClickListener { _, _, pos, _ -> openPreview(pos) }
        }
        col.addView(gridView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        load(personId)
    }

    private fun dcimDir(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)

    private fun load(personId: Long) {
        Thread {
            var list: List<String>? = null
            try {
                val fs = PcConn.createFsClient(this)
                if (fs != null) {
                    try {
                        list = fs.personPhotos(personId)
                    } finally {
                        fs.close()
                    }
                }
            } catch (t: Throwable) {
                list = null
            }
            val got = list
            main.post {
                if (got == null) {
                    statusView.text = "读取失败：电脑不在线，或接收端版本较旧。"
                } else {
                    paths = got
                    statusView.text = "共 ${got.size} 张"
                    (gridView.adapter as BaseAdapter).notifyDataSetChanged()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ 网格与缩略图

    private inner class PersonAdapter : BaseAdapter() {
        override fun getCount(): Int = paths.size
        override fun getItem(position: Int): Any = paths[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val path = paths[position]
            val cellSize = Ui.dp(this@PersonActivity, 110)
            val cell = (convertView as? LinearLayout) ?: buildCell(cellSize)
            val frame = cell.getChildAt(0) as FrameLayout
            val image = frame.getChildAt(0) as ImageView
            val name = cell.getChildAt(1) as TextView
            bindThumb(path, image)
            name.text = path.substringAfterLast('/')
            return cell
        }

        private fun buildCell(cellSize: Int): LinearLayout {
            val cell = LinearLayout(this@PersonActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(1, 1, 1, 1)
            }
            val frame = FrameLayout(this@PersonActivity).apply {
                layoutParams = LinearLayout.LayoutParams(cellSize, cellSize)
                background = Ui.rounded(this@PersonActivity, Ui.SLATE_BG, Ui.R_TILE)
                clipToOutline = true
            }
            frame.addView(
                ImageView(this@PersonActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            cell.addView(frame)
            cell.addView(TextView(this@PersonActivity).apply {
                textSize = 11f
                setTextColor(Ui.INK)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, Ui.dp(this@PersonActivity, 3), 0, 0)
            })
            return cell
        }
    }

    private fun bindThumb(path: String, image: ImageView) {
        val local = File(dcimDir(), path)
        val isLocal = local.isFile
        val key = if (isLocal) "f:" + local.absolutePath else "pc:" + path
        image.tag = key
        thumbCache.get(key)?.let {
            image.setImageBitmap(it)
            return
        }
        image.setImageResource(android.R.drawable.ic_menu_gallery)
        if (isLocal) {
            thumbIo.execute {
                val bmp = decodeLocalThumb(local)
                if (bmp != null) {
                    thumbCache.put(key, bmp)
                    main.post { if (image.tag == key) image.setImageBitmap(bmp) }
                }
            }
        } else {
            fetchPcThumb(path, key, image)
        }
    }

    private fun decodeLocalThumb(file: File): Bitmap? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0) {
            null
        } else {
            var sample = 1
            while (opts.outWidth / sample > 256 || opts.outHeight / sample > 256) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample })
        }
    } catch (t: Throwable) {
        null
    }

    /** 与文件库 fetchPcThumb 同套路：每个 key 至多一个在途 THUMB 请求。 */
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
                            main.post { if (image.tag == key) image.setImageBitmap(bmp) }
                        }
                    }
                } finally {
                    fs.close()
                }
            } catch (t: Throwable) {
                // 占位图保留。
            } finally {
                synchronized(pcThumbInFlight) { pcThumbInFlight.remove(key) }
            }
        }
    }

    // ------------------------------------------------------------ 预览

    /** 与文件库 openPreview 同一套 extras；状态按本地文件在不在判定。 */
    private fun openPreview(pos: Int) {
        val sizes = LongArray(paths.size)
        val dates = LongArray(paths.size)
        val locals = BooleanArray(paths.size)
        val statuses = IntArray(paths.size)
        val shas = ArrayList<String>()
        paths.forEachIndexed { i, p ->
            val f = File(dcimDir(), p)
            val isLocal = f.isFile
            locals[i] = isLocal
            sizes[i] = if (isLocal) f.length() else 0L
            dates[i] = if (isLocal) f.lastModified() else 0L
            statuses[i] = if (isLocal) {
                PhotoPreviewActivity.ST_BACKED
            } else {
                PhotoPreviewActivity.ST_PC_ONLY
            }
            shas += ""
        }
        startActivity(
            Intent(this, PhotoPreviewActivity::class.java)
                .putStringArrayListExtra(PhotoPreviewActivity.EXTRA_PATHS, ArrayList(paths))
                .putExtra(PhotoPreviewActivity.EXTRA_INDEX, pos)
                .putExtra(PhotoPreviewActivity.EXTRA_SIZES, sizes)
                .putExtra(PhotoPreviewActivity.EXTRA_DATES, dates)
                .putExtra(PhotoPreviewActivity.EXTRA_LOCALS, locals)
                .putExtra(PhotoPreviewActivity.EXTRA_STATUSES, statuses)
                .putExtra(PhotoPreviewActivity.EXTRA_KIND, PhotoPreviewActivity.KIND_LIBRARY)
                .putExtra(PhotoPreviewActivity.EXTRA_SHAS, shas)
        )
    }
}
