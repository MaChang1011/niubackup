package net.machang.backup

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

/**
 * One-tap cleanup of backed-up phone originals (§6.4 一键化; design
 * docs/one-tap-cleanup-design.md; mockup §06). The manual multi-select
 * free-up flow in [LibraryActivity] is untouched — this helper is the
 * scan + precheck half behind the 我的 page storage card, and it applies
 * THE SAME two gates with the same semantics:
 *
 *  Gate 1 (always): a signature-verified receipt must vouch for the
 *  local file — see [receiptVouches]. Nothing without a vouching
 *  receipt is ever a candidate.
 *  Gate 2 (when the PC is reachable): the live fs LIST must hold an
 *  integrity-ok record with matching size (and matching sha whenever
 *  one is known). An unreachable PC degrades to Gate 1 only, flagged
 *  via [Precheck.checkedLive] so the UI can say so.
 *
 * There is deliberately NO deletion and NO scheduling in here:
 * deletion happens only from the storage card's button, through the
 * Activity's system-consent flow.
 */
object CleanupHelper {

    enum class Scope { ALL, IMAGE, VIDEO }

    /** One local original that passed Gate 1 (path relative to DCIM). */
    data class Candidate(
        val path: String,
        val file: File,
        val size: Long,
        val sha: String?
    )

    /** Gate-1 scan over everything MediaStore knows under DCIM. */
    data class Eligible(
        val files: List<Candidate>,
        val totalMediaBytes: Long,
        val count: Int,
        val totalBytes: Long,
        val photoCount: Int,
        val videoCount: Int,
        val photoBytes: Long,
        val videoBytes: Long
    )

    /** After Gate 2: the final deletable list (still scope-filterable). */
    data class Precheck(
        val files: List<Candidate>,
        val totalBytes: Long,
        val excluded: Int,
        val checkedLive: Boolean
    )

    fun dcimDir(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)

    /** Total bytes of the primary external storage volume (0 = unknown). */
    fun totalStorageBytes(): Long = try {
        val sf = StatFs(Environment.getExternalStorageDirectory().path)
        sf.blockCountLong * sf.blockSizeLong
    } catch (t: Throwable) {
        0L
    }

    /**
     * §6.4 evidence check — keep in sync with
     * LibraryActivity.receiptVouches: a verified receipt vouches for
     * the file when path+size match and either the sha is known to
     * match, or no local sha is known and the index recorded this
     * receipt against the file's exact (size, mtime) during the session
     * (receipt_verified — the index clears it whenever the file's size
     * or mtime later changes).
     */
    private fun receiptVouches(
        receipts: Map<String, ReceiptStore.ReceiptFile>,
        rows: Map<String, FileIndexDb.Row>,
        path: String,
        size: Long,
        sha: String?
    ): Boolean {
        val rf = receipts[path] ?: return false
        if (rf.size != size) return false
        if (sha != null) return rf.sha256 == sha
        val row = rows[path] ?: return false
        return row.receiptVerified && row.size == size
    }

    private fun inScope(c: Candidate, scope: Scope): Boolean = when (scope) {
        Scope.ALL -> true
        Scope.IMAGE -> MediaStoreHelper.isImageName(c.file.name)
        Scope.VIDEO -> MediaStoreHelper.isVideoName(c.file.name)
    }

    /**
     * Re-filter an already-prechecked list by scope, WITHOUT re-running
     * Gate 2. Safe by invariant: [precheck] ran the live check on the
     * ALL superset, and filtering only ever removes entries — a file
     * that passed Gate 2 in the superset still passed, and nothing new
     * can enter the list here.
     */
    fun filterScope(files: List<Candidate>, scope: Scope): List<Candidate> =
        if (scope == Scope.ALL) files else files.filter { inScope(it, scope) }

    /**
     * Enumerate local DCIM media (the same sources the library page
     * merges: MediaStore metadata + verified receipts + the local file
     * index) and keep only originals a verified receipt vouches for.
     */
    fun scanLocal(context: Context): Eligible {
        // Receipt verification must trust the pinned PC key (walkthrough
        // #2), exactly as the library page arranges before loadMerged.
        ReceiptStore.refreshPinnedPubkey(context)
        val root = dcimDir()
        val metas = MediaStoreHelper.listDcimMetadata(context, root)
        val receipts = ReceiptStore.loadMerged(context.filesDir)
        val rows = try {
            FileIndexDb.get(context).loadAll()
        } catch (t: Throwable) {
            // Conservative fallback: without the index, the no-sha
            // branch of Gate 1 can never pass — candidates only shrink.
            emptyMap()
        }
        var totalMedia = 0L
        val eligible = ArrayList<Candidate>()
        for (m in metas) {
            val f = File(root, m.relPath)
            if (!f.isFile) continue
            if (m.size > 0) totalMedia += m.size
            val sha = rows[m.relPath]?.sha256
            if (receiptVouches(receipts, rows, m.relPath, m.size, sha)) {
                eligible += Candidate(m.relPath, f, m.size, sha)
            }
        }
        eligible.sortBy { it.path }
        var photoCount = 0
        var videoCount = 0
        var photoBytes = 0L
        var videoBytes = 0L
        var totalBytes = 0L
        for (c in eligible) {
            totalBytes += c.size
            when {
                MediaStoreHelper.isImageName(c.file.name) -> {
                    photoCount++
                    photoBytes += c.size
                }
                MediaStoreHelper.isVideoName(c.file.name) -> {
                    videoCount++
                    videoBytes += c.size
                }
            }
        }
        return Eligible(
            eligible, totalMedia, eligible.size, totalBytes,
            photoCount, videoCount, photoBytes, videoBytes
        )
    }

    /**
     * Gate 1 (via [scanLocal]) + scope filter + Gate 2. The Gate-2 block
     * mirrors LibraryActivity.startFreeUpSpace verbatim: live integrity
     * cross-check, suspect or missing records excluded — never silently
     * deleted; any failure to reach the PC leaves checkedLive false.
     */
    fun precheck(context: Context, scope: Scope): Precheck {
        val scan = scanLocal(context)
        var finalList = filterScope(scan.files, scope)
        var excluded = 0
        var checkedLive = false
        try {
            val fs = PcConn.createFsClient(context)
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
        return Precheck(finalList, finalList.sumOf { it.size }, excluded, checkedLive)
    }
}
