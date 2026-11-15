package net.machang.backup

/**
 * Process-wide view of a running backup session, so the file library can
 * render its 「备份中 x%」 badge (§6.1) while MainActivity / the auto-backup
 * worker drives the actual transfer.
 *
 * Single-file progress only: [percent] is the in-flight file's percent
 * (bytes of that file already accounted, starting at its resume offset,
 * over that file's full size). It is never a batch or session cumulative
 * percent, so it cannot step back when a new batch is decided, and it
 * restarts at the next file's own progress when the file changes.
 */
object BackupProgress {
    @Volatile var active: Boolean = false
    @Volatile var currentPath: String? = null
    @Volatile var fileBytesDone: Long = 0
    @Volatile var fileBytesTotal: Long = 0

    /**
     * Smoothed upload rate of the in-flight file in bytes/sec, sampled
     * inside [update] (see there). 0 until two samples exist, and reset
     * whenever the file changes — it is a live-transfer figure only, never
     * shown for scanning/hashing phases (they do not call update with
     * advancing bytes, and MainActivity renders nothing while it is 0).
     */
    @Volatile var speedBps: Double = 0.0
    private var samplePath: String? = null
    private var sampleBytes: Long = 0
    private var sampleTimeMs: Long = 0

    /** Percent of the in-flight file only; 0 when no file is in flight. */
    val percent: Int
        get() = if (fileBytesTotal > 0) {
            (fileBytesDone * 100 / fileBytesTotal).toInt().coerceIn(0, 100)
        } else {
            0
        }

    /**
     * Manual-session pause state. [pauseRequested] is set the moment the
     * user taps 暂停备份 (the session is still winding down at its next
     * checkpoint); [paused] is set once that session has actually ended
     * via the pause, and stays until the next manual session starts —
     * MainActivity renders 已暂停 + 继续备份 from it, so the state
     * survives the Activity being recreated. Process-wide on purpose,
     * but ONLY the manual flow sets these: the auto-backup worker drives
     * its own BackupClient and never touches the pause flags.
     */
    @Volatile var pauseRequested: Boolean = false
    @Volatile var paused: Boolean = false

    fun requestPause() {
        pauseRequested = true
    }

    fun begin() {
        active = true
        currentPath = null
        fileBytesDone = 0
        fileBytesTotal = 0
        speedBps = 0.0
        samplePath = null
        sampleBytes = 0
        sampleTimeMs = 0
    }

    fun update(fileSent: Long, fileTotal: Long, path: String) {
        currentPath = path
        fileBytesDone = fileSent
        fileBytesTotal = fileTotal
        // Rate sampling: deltas of the per-file counter (which starts at
        // the resume offset, so resumed bytes never inflate the rate).
        // Samples are taken at most every ~250 ms and EMA-smoothed, so the
        // 64 KiB-chunk callback cadence cannot make the figure jitter.
        val now = android.os.SystemClock.elapsedRealtime()
        if (path != samplePath) {
            samplePath = path
            sampleBytes = fileSent
            sampleTimeMs = now
            speedBps = 0.0
            return
        }
        val dt = now - sampleTimeMs
        if (dt >= 250) {
            val inst = (fileSent - sampleBytes).coerceAtLeast(0) * 1000.0 / dt
            speedBps = if (speedBps <= 0.0) inst else speedBps * 0.65 + inst * 0.35
            sampleBytes = fileSent
            sampleTimeMs = now
        }
    }

    fun end() {
        active = false
        currentPath = null
        speedBps = 0.0
        samplePath = null
    }
}
