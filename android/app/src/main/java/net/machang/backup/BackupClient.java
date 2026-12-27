package net.machang.backup;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

/**
 * BackupClient — Android port of the M1 BackupSender (same wire protocol,
 * same receiver). Scans a source directory (DCIM), hashes every file
 * (SHA-256), offers the manifest to the BackupReceiver on the laptop, and
 * sends only the files the receiver asks for, starting at the resume offset
 * it offers. Progress and the final receipt go to the {@link Logger}.
 *
 * M3.5: SHA-256 results are kept in a persistent {@link HashCache} in the
 * app's files dir, so repeat scans of an unchanged library are
 * metadata-only, and a first hash interrupted halfway resumes where it
 * stopped. The wire protocol is unchanged (v1).
 *
 * Hotfix (2026-10-31): the scan tolerates per-file failures. A file that
 * cannot be stat'ed / opened / read — ColorOS {@code .trashed-*} entries
 * are the proven case (EACCES on open), as are files deleted mid-scan —
 * is skipped and counted in {@link #lastSkippedCount} instead of aborting
 * the whole session before it even connects. Skipped files are simply
 * absent from the manifest (no record, no receipt implications).
 *
 * Batch sessions (protocol v2 extension): when the receiver's HELLO_ACK
 * advertises {@code "batch":1}, the client enumerates once and then loops —
 * hash up to the batch limit (200 files / 256 MiB), offer that batch,
 * transfer its files — so the first files land while the rest of the
 * library is still hashing. A wanted file that cannot be opened when its
 * turn comes is reported as FILE-ERROR instead of the FILE header and
 * counts failed without aborting the session. Receivers without the
 * token get the pre-batch flow byte-for-byte (full scan before the
 * backup connection; capability is probed on a throwaway fs-mode HELLO).
 *
 * Stream-hash sessions (batch + {@code "streamhash":1}): the scan is
 * METADATA-ONLY — no hash cache, no content reads before sending; the
 * manifest carries an empty sha256. Each file is SHA-256'd while it
 * streams (a resumed file's already-sent prefix is hashed from local
 * storage first), the receiver answers DONE with the hash IT computed
 * over the assembled file, and the two are compared here. A mismatch is
 * reported as HASH-MISMATCH in the slot where the next FILE header would
 * go; the receiver then deletes its copy and marks the record bad.
 *
 * M4a (protocol v2): when user_id / device_id / device token are configured,
 * the client speaks protocol v2 — HELLO carries the identity plus the
 * EasyTier route cost to the PC (1 = p2p direct, &gt;=2 relay, -1 unknown;
 * the receiver enforces the direct-only gate). After the session it stores
 * the receiver's signed completion receipt (ECDSA P-256) into the app files
 * dir as last-receipt.json and logs whether the signature verifies against
 * the public key included in the receipt. Without v2 credentials it falls
 * back to the legacy v1 HELLO (for the still-running v1 receiver).
 *
 * Pure JDK APIs, safe on Android (minSdk 26). Blocking: run on a worker thread.
 */
public class BackupClient {

    public interface Logger {
        void log(String msg);
    }

    /** Single-file transfer progress (file-library 「备份中 x%」 badge).
     *  onProgress reports the in-flight file only: bytes of that file
     *  already accounted (starting at its resume offset) over that
     *  file's full size. It is never a batch or session cumulative
     *  total, so the UI percentage cannot step back when a new batch
     *  is decided. */
    public interface ProgressListener {
        void onProgress(long fileSentBytes, long fileTotalBytes, String currentPath);
    }

    /**
     * Optional local file-index feed (the Android library page's SQLite
     * index): the engine reports per-file metadata as it scans, confirmed
     * backups as they land or are receiver-skipped, and the files of a
     * signature-verified receipt when one arrives — so the library page
     * can render backup state without ever hashing the library itself.
     * Null (the default) disables the feed; the PC sender and v1-only
     * clients never set one. Every call is guarded: a sink failure can
     * never disturb a session.
     */
    public interface IndexSink {
        /** One scanned file (sha256 null when unknown, e.g. stream-hash). */
        void onMeta(String path, long size, long mtime, String sha256);
        /** The PC holds this exact file (DONE, or receiver-skipped as
         *  already stored); sha256 null when the session never learned it. */
        void onBacked(String path, long size, long mtime, String sha256);
        /** A file listed by a signature-verified session receipt. */
        void onReceiptFile(String path, long size, String sha256);
        /** Flush any buffered events (session end). */
        void flush();
    }

    private volatile IndexSink indexSink;

    /** Attach the local file-index feed (Android only; see IndexSink). */
    public void setIndexSink(IndexSink sink) {
        this.indexSink = sink;
    }

    private void sinkMeta(Entry e) {
        IndexSink s = indexSink;
        if (s == null) return;
        String sha = (e.sha == null || e.sha.isEmpty()) ? null : e.sha;
        try {
            s.onMeta(e.path, e.size, e.mtime, sha);
        } catch (Throwable ignore) { /* the index must never break a session */ }
    }

    private void sinkBacked(Entry e, String sha256) {
        IndexSink s = indexSink;
        if (s == null) return;
        try {
            s.onBacked(e.path, e.size, e.mtime, sha256);
        } catch (Throwable ignore) { /* the index must never break a session */ }
    }

    private void sinkFlush() {
        IndexSink s = indexSink;
        if (s == null) return;
        try {
            s.flush();
        } catch (Throwable ignore) { /* the index must never break a session */ }
    }

    /** Stats of the most recent session (for the session-log report). */
    public volatile int lastOkCount;
    public volatile int lastFailCount;
    public volatile long lastBytesSent;
    /** Files the most recent scan skipped as unreadable (see class doc). */
    public volatile int lastSkippedCount;

    // ---- cooperative pause (manual sessions) ----
    // Set from another thread (the UI's 暂停备份 button) via requestStop();
    // a session polls it at safe checkpoints only: between files, between
    // batches, and at 64 KiB chunk boundaries inside a payload copy. A stop
    // seen between files takes the normal BYE epilogue, so every pending
    // per-file receipt is collected first. A stop seen mid-file aborts
    // that file by closing the connection — the protocol has no in-file
    // abort, and the receiver keeps the bytes that already arrived as its
    // .part, so the next session resumes from exactly that offset.
    // Receipts already verified + stored are never touched by a pause;
    // one still queued at the receiver is re-issued through the next
    // session's skip decisions, so pausing loses no evidence.
    private volatile boolean stopRequested;
    /** True when the most recent session ended because requestStop() fired. */
    public volatile boolean lastStoppedByPause;

    /**
     * Ask the running session to pause at the next checkpoint. Safe to
     * call from any thread, idempotent, and a no-op once the session is
     * over. The flag is per-instance: the auto-backup worker drives its
     * own BackupClient instance and is never paused by the manual UI.
     */
    public void requestStop() {
        stopRequested = true;
    }

    /** Thrown out of a payload copy loop when a pause lands mid-file. */
    private static final class StopRequestedException extends IOException {
        StopRequestedException() {
            super("pause requested mid-transfer");
        }
    }

    static final int PROTO = 1;
    public static final String DEFAULT_HOST = "10.200.0.2"; // laptop, mesh address
    public static final int DEFAULT_PORT = 28741;           // BackupReceiver
    public static final String DEVICE_NAME = "android-phone";

    private final Logger logger;
    private final File cacheDir; // app files dir; null -> cache inside scanned root
    private final String userId;       // v2 identity; null -> legacy v1
    private final String deviceId;
    private final String deviceToken;
    private final IntSupplier routeCostSupplier; // EasyTier peer cost to the PC; -1 = unknown
    private boolean allowRelay; // user opt-in: backup may go over relay

    public void setAllowRelay(boolean allowRelay) { this.allowRelay = allowRelay; }

    public BackupClient(Logger logger) {
        this(logger, null);
    }

    public BackupClient(Logger logger, File cacheDir) {
        this(logger, cacheDir, null, null, null, () -> -1);
    }

    public BackupClient(Logger logger, File cacheDir, String userId, String deviceId,
                        String deviceToken, IntSupplier routeCostSupplier) {
        Logger base = logger != null ? logger : msg -> { };
        // Durability: mirror every session log line to <filesDir>/backup-log.txt
        // so a real-device session can be diagnosed after the fact (the on-screen
        // AppLog is in-memory only). Session lines never contain the device
        // token or key material — the client never logs them.
        if (cacheDir != null) {
            FileLog fileLog = new FileLog(cacheDir);
            this.logger = msg -> {
                base.log(msg);
                fileLog.write(msg);
            };
        } else {
            this.logger = base;
        }
        this.cacheDir = cacheDir;
        this.userId = userId;
        this.deviceId = deviceId;
        this.deviceToken = deviceToken;
        this.routeCostSupplier = routeCostSupplier != null ? routeCostSupplier : () -> -1;
    }

    private boolean v2() {
        return userId != null && !userId.isEmpty()
                && deviceId != null && !deviceId.isEmpty()
                && deviceToken != null && !deviceToken.isEmpty();
    }

    /**
     * Append-only mirror of the session log at {@code <filesDir>/backup-log.txt},
     * rotated once past ~512 KiB (one previous generation kept). Strictly
     * best effort: every failure is swallowed — the file log must never
     * disturb a backup session.
     */
    private static final class FileLog {
        private static final long MAX_BYTES = 512L * 1024;
        private final File dir;
        private BufferedWriter writer;

        FileLog(File dir) {
            this.dir = dir;
            try {
                writer = open();
                writer.write("==== backup session log opened "
                        + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date()) + " ====");
                writer.newLine();
                writer.flush();
            } catch (Throwable ignore) {
                writer = null;
            }
        }

        private BufferedWriter open() throws IOException {
            File f = new File(dir, "backup-log.txt");
            if (f.length() > MAX_BYTES) {
                File prev = new File(dir, "backup-log.txt.1");
                try { java.nio.file.Files.deleteIfExists(prev.toPath()); } catch (Throwable ignore) { }
                try {
                    java.nio.file.Files.move(f.toPath(), prev.toPath());
                } catch (Throwable ignore) {
                    try { java.nio.file.Files.deleteIfExists(f.toPath()); } catch (Throwable ignore2) { }
                }
            }
            return new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f, true), StandardCharsets.UTF_8));
        }

        synchronized void write(String msg) {
            if (writer == null) return;
            try {
                // Rotate mid-session too: a long stream-hash session logs
                // one line per file and can pass the cap on its own.
                if (new File(dir, "backup-log.txt").length() > MAX_BYTES) {
                    try { writer.close(); } catch (Throwable ignore) { }
                    writer = open();
                }
                writer.write(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date()));
                writer.write(' ');
                writer.write(msg);
                writer.newLine();
                writer.flush();
            } catch (Throwable ignore) {
                // Never let logging break the session.
            }
        }
    }

    /** Runs one backup session for {@code rootDir}. Returns the number of failed files. */
    public int runBackup(File rootDir) {
        return runBackup(DEFAULT_HOST, DEFAULT_PORT, DEVICE_NAME, rootDir, null);
    }

    public int runBackup(String host, int port, String device, File rootDir) {
        return runBackup(host, port, device, rootDir, null);
    }

    public int runBackup(String host, int port, String device, File rootDir,
                         ProgressListener progress) {
        lastStoppedByPause = false;
        if (!v2()) {
            // Legacy v1 (the still-running M1 receiver): unchanged flow —
            // full scan first, then the single-manifest session.
            List<Entry> entries;
            try {
                entries = scan(rootDir);
            } catch (IOException e) {
                logger.log("扫描目录失败: " + e.getMessage());
                return 1;
            }
            logScanSummary(rootDir, entries.size());
            if (entries.isEmpty()) {
                logger.log("没有可备份的文件。若 DCIM 里明明有照片，请到系统设置给本应用「所有文件访问」权限后再试。");
                return 0;
            }
            Socket rawSocket = new Socket();
            try (Socket s = rawSocket) {
                rawSocket.connect(new java.net.InetSocketAddress(host, port), 10_000);
                s.setSoTimeout(120_000);
                InputStream in = s.getInputStream();
                OutputStream out = new BufferedOutputStream(s.getOutputStream());
                drainIn = in;
                Wire.writeLine(out, "HELLO " + device + " " + PROTO);
                String ok = Wire.readLine(in);
                if (ok == null || !ok.startsWith("OK")) {
                    logger.log("握手被拒绝: " + ok);
                    return 1;
                }
                return runSingleManifest(in, out, rootDir, entries, progress);
            } catch (IOException e) {
                logger.log("连接/传输失败: " + e.getMessage());
                return 1;
            }
        }

        // ---- protocol v2 ----
        // Phase 1 (cheap metadata walk) happens before any connection, so
        // an empty library keeps today's no-session behavior.
        List<File> files = enumerateFiles(rootDir);
        if (files.isEmpty()) {
            lastSkippedCount = 0;
            logger.log("已扫描 0 个文件 (" + rootDir.getAbsolutePath() + ")");
            logger.log("没有可备份的文件。若 DCIM 里明明有照片，请到系统设置给本应用「所有文件访问」权限后再试。");
            return 0;
        }
        // Batching is used only when the receiver advertises it (HELLO_ACK
        // "batch":1). A non-batch receiver must see today's flow unchanged —
        // in particular the full scan BEFORE the backup connection, because
        // a connection that sits silent through a long first hash would be
        // killed by the receiver's session read timeout. Capability is
        // therefore probed on a throwaway fs-mode HELLO, which writes no
        // backup session state on the receiver.
        //
        // The probe also gates the session itself: if the receiver never
        // answers (or answers HELLO_ERR), there is no usable session to be
        // had right now, and silently degrading to the pre-connection full
        // hash below would burn many minutes hashing the whole library in
        // front of a dead door — on a cold cache that is EVERY file. That
        // failure mode shipped once (2026-10-31): the phone hashed 6,220
        // files for 10+ minutes, sending nothing, because the desktop
        // engine was not up yet when the probe ran. So the probe retries
        // briefly and the session then fails fast and loud. Only a
        // receiver that answers HELLO_ACK *without* batch takes the
        // legacy pre-hash path.
        Caps caps = probeCapsWithRetry(host, port);
        if (caps == null) {
            logger.log("无法连接电脑端（能力探测无应答），本次备份未开始。"
                    + "请确认电脑端牛备已打开并登录、手机与电脑已组网后重试。");
            return 1;
        }
        if (caps.errCode != null) {
            logger.log("电脑端拒绝了探测连接（" + caps.errCode + "），本次备份未开始。");
            return 1;
        }
        boolean batchCapable = caps.batch;
        boolean streamCapable = caps.stream;
        HashSession hs = null; // lazy: stream-hash sessions never hash up front
        List<Entry> entries = null;
        if (!batchCapable) {
            hs = new HashSession(rootDir, files.size());
            try {
                entries = hs.hashAll(rootDir, files);
            } finally {
                hs.persistCacheQuietly();
            }
            hs.finish();
            lastSkippedCount = hs.skippedCount;
            logScanSummary(rootDir, entries.size());
            if (entries.isEmpty()) {
                logger.log("没有可备份的文件。若 DCIM 里明明有照片，请到系统设置给本应用「所有文件访问」权限后再试。");
                return 0;
            }
        }
        Socket rawSocket = new Socket();
        try (Socket s = rawSocket) {
            rawSocket.connect(new java.net.InetSocketAddress(host, port), 10_000);
            s.setSoTimeout(120_000);
            InputStream in = s.getInputStream();
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            drainIn = in;
            int routeCost = -1;
            try {
                routeCost = routeCostSupplier.getAsInt();
            } catch (Exception ignore) { /* best effort; -1 = unknown */ }
            Wire.writeLine(out, "HELLO {\"version\":2,\"user_id\":\"" + MiniJson.esc(userId)
                    + "\",\"device_id\":\"" + MiniJson.esc(deviceId)
                    + "\",\"device_token\":\"" + MiniJson.esc(deviceToken)
                    + "\",\"route_cost\":" + routeCost + ",\"allow_relay\":" + (allowRelay ? 1 : 0) + ",\"mode\":\"backup\"}");
            String resp = Wire.readLine(in);
            if (resp == null || !resp.startsWith("HELLO_ACK")) {
                logger.log("v2 握手被拒绝: " + resp);
                return 1;
            }
            logger.log("协议 v2 握手成功（cost=" + routeCost + (routeCost >= 2 ? "，中转" : "，直连") + "）");
            if (batchCapable && MiniJson.num(resp, "batch", 0) == 1) {
                boolean streamHash = streamCapable && MiniJson.num(resp, "streamhash", 0) == 1;
                if (!streamHash && hs == null) hs = new HashSession(rootDir, files.size());
                return runBatchSession(in, out, rootDir, files, hs, streamHash, progress);
            }
            if (entries == null) {
                // The probe advertised batch but this HELLO_ACK does not.
                // The old fallback hashed the whole library on the live
                // connection — on a cold cache a many-minute stall that
                // the receiver's read timeout would kill mid-hash anyway.
                // Nothing has been offered yet, so stop cleanly instead:
                // BYE and no partial state on either side.
                logger.log("电脑端未按探测结果启用分批模式，本次备份已停止（未发送任何文件）。"
                        + "请确认电脑端牛备为最新版本后重试。");
                try { Wire.writeLine(out, "BYE"); } catch (IOException ignore) { }
                return 1;
            }
            return runSingleManifest(in, out, rootDir, entries, progress);
        } catch (IOException e) {
            logger.log("连接/传输失败: " + e.getMessage());
            return 1;
        }
    }

    private void logScanSummary(File rootDir, int entryCount) {
        logger.log("已扫描 " + entryCount + " 个文件 (" + rootDir.getAbsolutePath() + ")");
        if (lastSkippedCount > 0) {
            logger.log("已跳过 " + lastSkippedCount + " 个无法读取的文件（逐条见上方扫描日志）");
        }
    }

    /** One capability-probe outcome. */
    private static final class Caps {
        boolean batch;
        boolean stream;
        /** Non-null when the receiver answered HELLO_ERR (it is alive and
         *  v2-speaking, but refuses this client right now). */
        String errCode;
    }

    /**
     * Probe with retries: a single no-answer is retried twice (1.5 s
     * apart) because the usual cause is transient — the mesh peer or the
     * desktop engine still coming up. Returns the first positive outcome
     * (HELLO_ACK caps or a HELLO_ERR code), or null when the receiver
     * never answered at all.
     */
    private Caps probeCapsWithRetry(String host, int port) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            Caps c = probeOnce(host, port);
            if (c != null) return c;
            if (attempt < 3) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Capability probe on a throwaway fs-mode connection: the caps come
     * from the receiver's HELLO_ACK ({@code "batch":1} /
     * {@code "streamhash":1}); a HELLO_ERR is reported via
     * {@link Caps#errCode}; anything else (timeout, refused, EOF, an
     * unrecognized greeting) is "no answer" → null. fs sessions write
     * no backup session state on the receiver, so probing is side-effect
     * free apart from one session log pair.
     */
    private Caps probeOnce(String host, int port) {
        Socket rawSocket = new Socket();
        try (Socket s = rawSocket) {
            rawSocket.connect(new java.net.InetSocketAddress(host, port), 6_000);
            s.setSoTimeout(10_000);
            InputStream in = s.getInputStream();
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            int routeCost = -1;
            try {
                routeCost = routeCostSupplier.getAsInt();
            } catch (Exception ignore) { /* best effort; -1 = unknown */ }
            Wire.writeLine(out, "HELLO {\"version\":2,\"user_id\":\"" + MiniJson.esc(userId)
                    + "\",\"device_id\":\"" + MiniJson.esc(deviceId)
                    + "\",\"device_token\":\"" + MiniJson.esc(deviceToken)
                    + "\",\"route_cost\":" + routeCost + ",\"mode\":\"fs\"}");
            String resp = Wire.readLine(in);
            if (resp == null) return null;
            if (resp.startsWith("HELLO_ACK")) {
                Caps c = new Caps();
                c.batch = MiniJson.num(resp, "batch", 0) == 1;
                c.stream = MiniJson.num(resp, "streamhash", 0) == 1;
                return c;
            }
            if (resp.startsWith("HELLO_ERR")) {
                Caps c = new Caps();
                c.errCode = MiniJson.str(resp, "code");
                if (c.errCode == null || c.errCode.isEmpty()) c.errCode = resp;
                return c;
            }
            return null; // unrecognized greeting: no usable answer
        } catch (Exception e) {
            return null;
        }
    }

    // ---- session line input: buffered lines + opportunistic receipt drain
    // Session reads after the HELLO_ACK go through nextLine(), which owns
    // a small byte buffer: the payload copy loops non-blockingly top it up
    // (drainReceipts) so per-file receipts released by the receiver while
    // a transfer is in flight are verified + stored immediately instead of
    // waiting for the next verdict read — a process death mid-transfer
    // then cannot strand an already-issued receipt in the socket buffer.
    private final ByteArrayOutputStream linePending = new ByteArrayOutputStream();
    private final ArrayDeque<String> readyLines = new ArrayDeque<>();
    private InputStream drainIn; // the running session's socket input

    /** Move every complete line in linePending into readyLines (in order). */
    private void extractLines() {
        byte[] all = linePending.toByteArray();
        int start = 0;
        for (int i = 0; i < all.length; i++) {
            if (all[i] == '\n') {
                int len = i - start;
                if (len > 0 && all[start + len - 1] == '\r') len--;
                readyLines.add(new String(all, start, len, StandardCharsets.UTF_8));
                start = i + 1;
            }
        }
        linePending.reset();
        if (start < all.length) linePending.write(all, start, all.length - start);
    }

    /** Next session line (queued lines first), or null at EOF — the same
     *  contract as Wire.readLine, including a final unterminated line. */
    private String nextLine(InputStream in) throws IOException {
        extractLines();
        if (!readyLines.isEmpty()) return readyLines.poll();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            linePending.write(chunk, 0, n);
            extractLines();
            if (!readyLines.isEmpty()) return readyLines.poll();
        }
        if (linePending.size() > 0) {
            byte[] rest = linePending.toByteArray();
            linePending.reset();
            int len = rest.length;
            if (len > 0 && rest[len - 1] == '\r') len--;
            return new String(rest, 0, len, StandardCharsets.UTF_8);
        }
        return null;
    }

    /**
     * Non-blocking drain used by the payload copy loops: pull whatever
     * has already arrived into the line buffer and verify + store any
     * complete RECEIPT lines on the spot. Any other complete line (none
     * is expected mid-transfer) stays queued for nextLine(), in order.
     */
    private void drainReceipts() {
        InputStream in = drainIn;
        if (in == null) return;
        try {
            byte[] chunk = new byte[8192];
            int avail;
            while ((avail = in.available()) > 0) {
                int n = in.read(chunk, 0, Math.min(avail, chunk.length));
                if (n <= 0) break;
                linePending.write(chunk, 0, n);
            }
            extractLines();
            java.util.Iterator<String> it = readyLines.iterator();
            while (it.hasNext()) {
                String l = it.next();
                if (l.startsWith("RECEIPT ")) {
                    it.remove();
                    if (v2()) handleSignedReceipt(l.substring("RECEIPT ".length()));
                }
            }
        } catch (IOException ignore) {
            // Non-fatal: the verdict read after the transfer surfaces any
            // real connection failure.
        }
    }

    /** Decision lines up to READY: {path -> resume offset} for the files to send. */
    private Map<String, Long> readDecisions(InputStream in) throws IOException {
        Map<String, Long> wanted = new LinkedHashMap<>();
        String line;
        while ((line = nextLine(in)) != null) {
            if (line.equals("READY")) break;
            if (line.startsWith("RECEIPT ")) {
                // Per-file receipts ride along with the decisions (evidence
                // for skipped / already-complete files): verify + store
                // them exactly like a session receipt.
                if (v2()) handleSignedReceipt(line.substring("RECEIPT ".length()));
                continue;
            }
            String p = MiniJson.str(line, "path");
            long off = MiniJson.num(line, "offset", -1);
            if (p != null && off >= 0) wanted.put(p, off);
        }
        return wanted;
    }

    /**
     * The per-file verdict read (DONE / FAIL): per-file RECEIPT lines may
     * precede or follow the verdict (a transferred file's receipt, or the
     * previous stream file's receipt released when its cross-check window
     * closed) — verify + store each one and keep reading for the verdict.
     */
    private String readVerdict(InputStream in) throws IOException {
        String line;
        while ((line = nextLine(in)) != null) {
            if (line.startsWith("RECEIPT ")) {
                if (v2()) handleSignedReceipt(line.substring("RECEIPT ".length()));
                continue;
            }
            return line;
        }
        return null;
    }

    /**
     * Post-BYE receipt drain: the receiver may send several RECEIPT lines
     * here — trailing per-file receipts first, the whole-session receipt
     * last — before it closes. Each signed one is verified + stored (v2);
     * any other line is logged and ends the drain. Returns true when at
     * least one RECEIPT line arrived.
     */
    private boolean readReceiptsAfterBye(InputStream in) throws IOException {
        boolean any = false;
        String line;
        while ((line = nextLine(in)) != null) {
            if (!line.startsWith("RECEIPT ")) {
                logger.log("回执: " + line);
                break;
            }
            any = true;
            if (v2()) handleSignedReceipt(line.substring("RECEIPT ".length()));
        }
        return any;
    }

    /**
     * The pre-batch session body on an established connection: one
     * manifest, the receiver's decisions, stop-and-wait transfers, BYE,
     * and the RECEIPT (verified + stored when signed, v2 only).
     */
    private int runSingleManifest(InputStream in, OutputStream out, File rootDir,
                                  List<Entry> entries, ProgressListener progress) {
        int failures = 0;
        // Hoisted above the try so a mid-file pause abort (caught below)
        // can still report the counts of what completed before it.
        int skipped = 0;
        int okCount = 0;
        // Session cumulative bytes, for lastBytesSent summaries only.
        // Progress callbacks use a per-file counter instead.
        long[] sentBytes = {0};
        boolean stopped = false;
        try {
            for (Entry e : entries) {
                Wire.writeLine(out, "{\"path\":\"" + MiniJson.esc(e.path) + "\",\"size\":" + e.size
                        + ",\"mtime\":" + e.mtime + ",\"sha256\":\"" + e.sha + "\"}");
            }
            Wire.writeLine(out, "MANIFEST-END");

            Map<String, Long> wanted = readDecisions(in);
            skipped = entries.size() - wanted.size();
            logger.log("接收端需要 " + wanted.size() + " 个文件，跳过 " + skipped + " 个");
            for (Entry e : entries) {
                // Not wanted = the receiver already holds this exact file.
                if (!wanted.containsKey(e.path)) sinkBacked(e, e.sha);
            }

            Map<String, Entry> byPath = new HashMap<>();
            for (Entry e : entries) byPath.put(e.path, e);
            for (Map.Entry<String, Long> w : wanted.entrySet()) {
                // Pause checkpoint: between files — the session then
                // finishes through the normal BYE epilogue below.
                if (stopRequested) {
                    stopped = true;
                    break;
                }
                Entry e = byPath.get(w.getKey());
                long offset = w.getValue();
                long bytes = e.size - offset;
                Wire.writeLine(out, "FILE {\"path\":\"" + MiniJson.esc(e.path)
                        + "\",\"bytes\":" + bytes + "}");
                try (InputStream fis = new FileInputStream(new File(rootDir, e.path))) {
                    skipFully(fis, offset);
                    long[] fileSent = {offset};
                    copyN(fis, out, bytes, progress, fileSent, e.size, e.path);
                }
                sentBytes[0] += bytes;
                out.flush();
                String res = readVerdict(in);
                if (res != null && res.startsWith("DONE")) {
                    okCount++;
                    sinkBacked(e, e.sha);
                    logger.log("  已发送 " + e.path + " (" + bytes + " 字节，偏移 " + offset + ")");
                } else {
                    failures++;
                    logger.log("  失败 " + e.path + " -> " + res);
                }
            }
            lastOkCount = okCount + skipped;
            lastFailCount = failures;
            lastBytesSent = sentBytes[0];

            Wire.writeLine(out, "BYE");
            boolean gotReceipt = readReceiptsAfterBye(in);
            if (v2() && !gotReceipt) {
                logger.log("回执未取得：BYE 后未收到签名回执，本轮文件在手机侧无回执凭证");
            }
            sinkFlush();
        } catch (StopRequestedException stop) {
            // Mid-file pause: the FILE header already promised bytes the
            // receiver is still waiting for, so no graceful close exists —
            // returning lets the caller close the socket, and the receiver
            // keeps the arrived prefix as .part for the next session's
            // resume. Files completed before this one already collected
            // their receipts during the session.
            sinkFlush();
            lastOkCount = okCount + skipped;
            lastFailCount = failures;
            lastBytesSent = sentBytes[0];
            lastStoppedByPause = true;
            logger.log("已暂停：当前文件传输中断，接收端保留已收部分，下次从断点续传");
            return failures;
        } catch (IOException e) {
            sinkFlush();
            logger.log("连接/传输失败: " + e.getMessage());
            return Math.max(failures, 1);
        }
        if (stopped) {
            lastStoppedByPause = true;
            logger.log("已暂停：本轮到此为止（已完成文件的回执已在上方收齐，未传完的下次续传）");
            return failures;
        }
        String tail = lastSkippedCount > 0
                ? "，另跳过 " + lastSkippedCount + " 个无法读取的文件" : "";
        logger.log((failures == 0 ? "全部文件已就位 ✔" : failures + " 个文件失败") + tail);
        return failures;
    }

    // ------------------------------------------------------------- batch mode

    static final int DEFAULT_BATCH_FILES = 200;
    static final long DEFAULT_BATCH_BYTES = 256L * 1024 * 1024;

    /** Batch file-count limit (-Dnb.batch.files wins; default 200). */
    static int batchFilesLimit() {
        String v = System.getProperty("nb.batch.files");
        if (v != null) {
            try {
                int n = Integer.parseInt(v.trim());
                if (n > 0) return n;
            } catch (NumberFormatException ignore) { }
        }
        return DEFAULT_BATCH_FILES;
    }

    /** Batch byte limit (-Dnb.batch.bytes wins; default 256 MiB). */
    static long batchBytesLimit() {
        String v = System.getProperty("nb.batch.bytes");
        if (v != null) {
            try {
                long n = Long.parseLong(v.trim());
                if (n > 0) return n;
            } catch (NumberFormatException ignore) { }
        }
        return DEFAULT_BATCH_BYTES;
    }

    /**
     * Batch session (v2 + the receiver advertised "batch":1): hash up to
     * the batch limit, offer that batch (BATCH-END), transfer its files,
     * and continue — the first files land while the rest of the library
     * is still hashing. The receiver signs a per-file receipt the moment
     * each file verifies (transferred, skipped, or completed from a
     * leftover .part), and BYE closes the session with a whole-session
     * signed receipt as well. A wanted file that
     * cannot be opened when its turn comes is reported as FILE-ERROR
     * instead of the FILE header (it may have vanished between scan and
     * send); it counts failed and the session continues. Progress is
     * single-file only: each file reports its own bytes over its own
     * size, so the UI percentage never steps back when a new batch
     * lands. With streamHash the
     * per-batch step is metadata-only and each file is hashed while it
     * streams (see the class doc).
     */
    private int runBatchSession(InputStream in, OutputStream out, File rootDir,
                                List<File> files, HashSession hs, boolean streamHash,
                                ProgressListener progress) {
        int failures = 0;
        // Hoisted above the try so a mid-file pause abort (caught below)
        // can still report the counts of what completed before it.
        int okCount = 0, receiverSkipped = 0, offered = 0;
        // Session cumulative bytes, for lastBytesSent summaries only.
        // Progress callbacks use a per-file counter instead.
        long[] sentBytes = {0};
        boolean stopped = false;
        MetaSession ms = null;
        try {
            int filesLimit = batchFilesLimit();
            long bytesLimit = batchBytesLimit();
            logger.log("分批备份模式：每批最多 " + filesLimit + " 个文件 / "
                    + (bytesLimit / (1024 * 1024)) + " MiB，扫一批传一批");
            if (streamHash) {
                logger.log("边传边算模式：不预先计算哈希，边传输边校验");
                logger.log("扫描完成（元数据）：" + files.size() + " 个文件");
                ms = new MetaSession(files.size());
            }
            String pendingMismatch = null; // stream-hash verdict owed for the previous file
            int idx = 0, batchNo = 0;
            while (idx < files.size()) {
                // Pause checkpoint: between batches — finish via BYE.
                if (stopRequested) {
                    stopped = true;
                    break;
                }
                List<Entry> batch = new ArrayList<>();
                long batchBytes = 0;
                while (idx < files.size() && batch.size() < filesLimit
                        && (batch.isEmpty() || batchBytes < bytesLimit)) {
                    Entry e = streamHash ? ms.metaOne(rootDir, files.get(idx++))
                            : hs.hashOne(rootDir, files.get(idx++));
                    if (e != null) {
                        batch.add(e);
                        batchBytes += e.size;
                    }
                }
                if (stopRequested) {
                    // The stop landed while slicing this batch: nothing of
                    // it was offered yet, so abandoning it is protocol-free.
                    stopped = true;
                    break;
                }
                if (batch.isEmpty()) continue; // this slice was all unreadable skips
                batchNo++;
                offered += batch.size();
                for (Entry e : batch) {
                    Wire.writeLine(out, "{\"path\":\"" + MiniJson.esc(e.path) + "\",\"size\":" + e.size
                            + ",\"mtime\":" + e.mtime + ",\"sha256\":\"" + e.sha + "\"}");
                }
                Wire.writeLine(out, "BATCH-END");

                Map<String, Long> wanted = readDecisions(in);
                int skippedHere = batch.size() - wanted.size();
                receiverSkipped += skippedHere;
                for (Entry e : batch) {
                    // Not wanted = the receiver's stored copy matched this
                    // (size, mtime) with integrity ok: it is backed up.
                    // Stream-hash skips never reveal the stored sha.
                    if (!wanted.containsKey(e.path)) {
                        sinkBacked(e, streamHash ? null : e.sha);
                    }
                }
                Map<String, Entry> byPath = new HashMap<>();
                for (Entry e : batch) byPath.put(e.path, e);
                logger.log("批次 " + batchNo + "：本批 " + batch.size() + " 个文件，接收端需要 "
                        + wanted.size() + " 个，跳过 " + skippedHere + " 个");
                for (Map.Entry<String, Long> w : wanted.entrySet()) {
                    // Pause checkpoint: between files — the batch-end
                    // HASH-MISMATCH flush below still runs, then BYE.
                    if (stopRequested) {
                        stopped = true;
                        break;
                    }
                    Entry e = byPath.get(w.getKey());
                    long offset = w.getValue();
                    long bytes = e.size - offset;
                    if (pendingMismatch != null) {
                        // The verdict for the PREVIOUS file goes in the
                        // slot where this file's header would go.
                        Wire.writeLine(out, "HASH-MISMATCH {\"path\":\""
                                + MiniJson.esc(pendingMismatch) + "\"}");
                        pendingMismatch = null;
                    }
                    InputStream fis;
                    try {
                        fis = new FileInputStream(new File(rootDir, e.path));
                        try {
                            // Stream-hash reads the prefix back for
                            // hashing during the send instead of skipping.
                            if (!streamHash) skipFully(fis, offset);
                        } catch (IOException skipErr) {
                            try { fis.close(); } catch (IOException ignore) { }
                            throw skipErr;
                        }
                    } catch (IOException openErr) {
                        // Open BEFORE the FILE header: a file deleted or made
                        // unreadable since its hash degrades to FILE-ERROR —
                        // the receiver expects no bytes and no reply is awaited.
                        Wire.writeLine(out, "FILE-ERROR {\"path\":\"" + MiniJson.esc(e.path)
                                + "\",\"error\":\"" + MiniJson.esc(String.valueOf(openErr.getMessage())) + "\"}");
                        failures++;
                        logger.log("  文件无法打开，本次跳过 " + e.path + " (" + openErr.getMessage() + ")");
                        continue;
                    }
                    Wire.writeLine(out, "FILE {\"path\":\"" + MiniJson.esc(e.path)
                            + "\",\"bytes\":" + bytes + "}");
                    String clientSha = null;
                    long[] fileSent = {offset};
                    try (InputStream f = fis) {
                        if (streamHash) {
                            MessageDigest md = Hash.digest();
                            if (offset > 0) hashPrefix(f, md, offset);
                            copyNHash(f, out, bytes, md, progress, fileSent, e.size, e.path);
                            clientSha = Hash.hex(md.digest());
                        } else {
                            copyN(f, out, bytes, progress, fileSent, e.size, e.path);
                        }
                    }
                    sentBytes[0] += bytes;
                    out.flush();
                    String res = readVerdict(in);
                    if (res != null && res.startsWith("DONE")) {
                        String rsha = streamHash ? MiniJson.str(res, "sha256") : null;
                        if (streamHash && (rsha == null || !rsha.equals(clientSha))) {
                            failures++;
                            pendingMismatch = e.path;
                            logger.log("  哈希不一致 " + e.path + "：本机=" + clientSha
                                    + " 接收端=" + rsha + "，将通知接收端删除该副本");
                        } else {
                            okCount++;
                            sinkBacked(e, streamHash ? rsha : e.sha);
                            logger.log("  已发送 " + e.path + " (" + bytes + " 字节，偏移 " + offset + ")"
                                    + (streamHash ? "，哈希校验一致" : ""));
                        }
                    } else {
                        failures++;
                        logger.log("  失败 " + e.path + " -> " + res);
                    }
                }
                if (pendingMismatch != null) {
                    // Last file of the batch: the verdict goes out before
                    // the next batch's manifest (or BYE).
                    Wire.writeLine(out, "HASH-MISMATCH {\"path\":\""
                            + MiniJson.esc(pendingMismatch) + "\"}");
                    pendingMismatch = null;
                }
                if (stopped) break;
            }
            if (streamHash) {
                lastSkippedCount = ms.skippedCount;
            } else {
                hs.finish();
                lastSkippedCount = hs.skippedCount;
            }
            lastOkCount = okCount + receiverSkipped;
            lastFailCount = failures;
            lastBytesSent = sentBytes[0];
            logScanSummary(rootDir, offered);

            Wire.writeLine(out, "BYE");
            boolean gotReceipt = readReceiptsAfterBye(in);
            if (!gotReceipt) {
                // Without signed receipts nothing on this phone can vouch
                // for the session's files (§6.4 stays empty) — say so loudly
                // in the (now persisted) log so the break is findable later.
                logger.log("回执未取得：BYE 后未收到签名回执，本轮文件在手机侧无回执凭证");
            }
            sinkFlush();
            if (stopped) lastStoppedByPause = true;
            if (offered == 0 && !stopped) {
                logger.log("没有可备份的文件。若 DCIM 里明明有照片，请到系统设置给本应用「所有文件访问」权限后再试。");
                return 0;
            }
        } catch (StopRequestedException stop) {
            // Mid-file pause: returning closes the connection (the
            // caller's try-with-resources); the receiver keeps the bytes
            // that arrived as .part and the next session resumes from
            // exactly that offset. A stream-hash verdict can never be
            // owed at this point — a pending mismatch is always flushed
            // before the next FILE header goes out.
            sinkFlush();
            if (streamHash) {
                lastSkippedCount = ms.skippedCount;
            } else if (hs != null) {
                hs.finish();
                lastSkippedCount = hs.skippedCount;
            }
            lastOkCount = okCount + receiverSkipped;
            lastFailCount = failures;
            lastBytesSent = sentBytes[0];
            lastStoppedByPause = true;
            logger.log("已暂停：当前文件传输中断，接收端保留已收部分，下次从断点续传");
            return failures;
        } catch (IOException e) {
            if (hs != null) hs.persistCacheQuietly();
            sinkFlush();
            logger.log("连接/传输失败: " + e.getMessage());
            return Math.max(failures, 1);
        }
        if (lastStoppedByPause) {
            logger.log("已暂停：本轮到此为止（已完成文件的回执已在上方收齐，未传完的下次续传）");
            return failures;
        }
        String tail = lastSkippedCount > 0
                ? "，另跳过 " + lastSkippedCount + " 个无法读取的文件" : "";
        logger.log((failures == 0 ? "全部文件已就位 ✔" : failures + " 个文件失败") + tail);
        return failures;
    }

    /**
     * The v2 RECEIPT carries a signed completion receipt: {receipt, signature,
     * pubkey}. Verify the ECDSA P-256 signature — against the PINNED PC key
     * when provisioning supplied one (the embedded key is then ignored;
     * see ReceiptStore.verifyReceipt), otherwise against the included
     * public key — persist the whole signed block to the app files dir
     * (last-receipt.json) as the phone-side proof of backup, and log the
     * verification result.
     */
    private void handleSignedReceipt(String receiptJson) {
        String doc = MiniJson.str(receiptJson, "receipt");
        String sig = MiniJson.str(receiptJson, "signature");
        String pub = MiniJson.str(receiptJson, "pubkey");
        if (doc == null || sig == null || pub == null) {
            logger.log("回执不含签名块 (receipt=" + (doc != null ? "有" : "无")
                    + " signature=" + (sig != null ? "有" : "无")
                    + " pubkey=" + (pub != null ? "有" : "无") + ")");
            return;
        }
        boolean valid = ReceiptStore.verifyReceipt(doc, sig, pub);
        logger.log("回执签名验证: " + (valid ? "通过 ✔" : "失败 ✘"));
        if (cacheDir != null) {
            File f = new File(cacheDir, "last-receipt.json");
            String stored = "{\"receipt\":" + doc + ",\"signature\":\"" + sig
                    + "\",\"pubkey\":\"" + pub + "\"}";
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f), StandardCharsets.UTF_8))) {
                w.write(stored);
                logger.log("签名回执已保存: " + f.getAbsolutePath());
            } catch (IOException e) {
                logger.log("回执保存失败: " + e.getMessage());
            }
            // M4c: also keep the receipt in the generalized store — but only
            // a VERIFIED receipt may vouch for a file (§6.4 deletion gate).
            if (valid) {
                ReceiptStore.save(cacheDir, stored);
                // Feed the local file index: each receipt file pins its
                // (path, size, sha256) as receipt-verified evidence.
                IndexSink s = indexSink;
                if (s != null) {
                    try {
                        for (String obj : ReceiptStore.arrayObjects(doc, "files")) {
                            String p = MiniJson.str(obj, "path");
                            String sha = MiniJson.str(obj, "sha256");
                            long sz = MiniJson.num(obj, "size", -1);
                            if (p != null && sha != null) s.onReceiptFile(p, sz, sha);
                        }
                    } catch (Throwable ignore) { /* index feed is best effort */ }
                }
            }
        }
        sinkFlush();
    }

    static boolean verifyEcdsa(String payload, String sigB64, String pubB64) {
        try {
            KeyFactory kf = KeyFactory.getInstance("EC");
            PublicKey pub = kf.generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)));
            Signature v = Signature.getInstance("SHA256withECDSA");
            v.initVerify(pub);
            v.update(payload.getBytes(StandardCharsets.UTF_8));
            return v.verify(Base64.getDecoder().decode(sigB64));
        } catch (Exception e) {
            return false;
        }
    }

    /** Phase 1 of the scan: collect candidate files (cheap metadata walk only). */
    private List<File> enumerateFiles(File root) {
        List<File> files = new ArrayList<>();
        collectFiles(root, files);
        // Compute each relative path ONCE and sort by the precomputed
        // strings: relPath() runs URI relativize, and calling it inside
        // the comparator cost O(n log n) URI parses over a
        // multi-thousand-file library (walkthrough #11).
        Map<File, String> rel = new HashMap<>();
        for (File f : files) rel.put(f, relPath(root, f));
        Collections.sort(files, (a, b) -> rel.get(a).compareTo(rel.get(b)));
        return files;
    }

    /**
     * Metadata-only scan state for stream-hash sessions: stat only — no
     * hash cache, no content reads; entries carry an empty sha. Same
     * per-file skip tolerance and logging shape as {@link HashSession}.
     */
    private final class MetaSession {
        final int total;
        int done;
        int skippedCount;

        MetaSession(int total) {
            this.total = total;
        }

        /** Stat one enumerated file; null when it was skipped as unreadable. */
        Entry metaOne(File root, File f) {
            String path = relPath(root, f);
            Entry e = null;
            try {
                e = new Entry();
                e.path = path;
                e.size = f.length();
                e.mtime = f.lastModified();
                e.sha = ""; // unknown until the file streams (stream-hash)
            } catch (Exception ex) { // per-file stat failure -> skip
                skippedCount++;
                logger.log("跳过无法读取的文件: " + path + " (" + ex.getMessage() + ")");
                e = null;
            }
            if (e != null) sinkMeta(e);
            done++;
            if (done % 200 == 0 || done == total) {
                logger.log("扫描进度（元数据）: " + done + "/" + total);
            }
            return e;
        }
    }

    /**
     * Phase 2 state: hashes enumerated files on demand against the
     * persistent cache. Per-file failures skip just that file (see the
     * class doc) — a file that cannot be stat'ed / opened / read is
     * counted in {@link #skippedCount} and never aborts the scan. Used
     * all-at-once by {@link #scan} and incrementally by the batch
     * session, so both paths share the exact skip logging.
     */
    private final class HashSession {
        final HashCache cache;
        final int total;
        int done;
        int skippedCount;

        HashSession(File root, int total) {
            this.total = total;
            File cacheFile = cacheDir != null
                    ? new File(cacheDir, HashCache.FILE_NAME)
                    : new File(root, HashCache.FILE_NAME);
            this.cache = HashCache.load(cacheFile);
        }

        /** Hash one enumerated file; null when it was skipped as unreadable. */
        Entry hashOne(File root, File f) {
            String path = relPath(root, f);
            Entry e = null;
            try {
                e = new Entry();
                e.path = path;
                e.size = f.length();
                e.mtime = f.lastModified();
                e.sha = cache.sha256(e.path, f, e.size, e.mtime);
            } catch (Exception ex) { // per-file stat/open/read failure -> skip
                skippedCount++;
                logger.log("跳过无法读取的文件: " + path + " (" + ex.getMessage() + ")");
                e = null;
            }
            if (e != null) sinkMeta(e);
            done++;
            if (done % 200 == 0 || done == total) {
                logger.log("哈希进度: " + done + "/" + total
                        + "，新算 " + cache.hashedCount() + "，命中缓存 " + cache.hitCount());
            }
            return e;
        }

        List<Entry> hashAll(File root, List<File> files) {
            List<Entry> list = new ArrayList<>(files.size());
            for (File f : files) {
                Entry e = hashOne(root, f);
                if (e != null) list.add(e);
            }
            return list;
        }

        /** Flush the cache (best effort) and log the cache summary line. */
        void finish() {
            try {
                cache.persistIfDirty();
            } catch (IOException e) {
                // Cache persistence is bookkeeping: the hashes are all
                // computed in memory already, so losing the flush must
                // not fail the scan.
                logger.log("哈希缓存保存失败（不影响本次备份）: " + e.getMessage());
            }
            logger.log("哈希缓存: 命中 " + cache.hitCount() + "，新算 " + cache.hashedCount());
        }

        /** Force the cache to disk without the finish() stats line —
         *  for session exit paths that end by exception, so an
         *  interrupted scan never loses the hashes computed so far. */
        void persistCacheQuietly() {
            try {
                cache.persistIfDirty();
            } catch (IOException ignore) {
                // Bookkeeping only, like finish().
            }
        }
    }

    public List<Entry> scan(File root) throws IOException {
        List<File> files = enumerateFiles(root);
        HashSession hs = new HashSession(root, files.size());
        List<Entry> list;
        try {
            list = hs.hashAll(root, files);
        } finally {
            hs.persistCacheQuietly();
        }
        hs.finish();
        lastSkippedCount = hs.skippedCount;
        if (hs.skippedCount > 0) {
            logger.log("扫描完成: " + list.size() + " 个文件可备份，已跳过 "
                    + hs.skippedCount + " 个无法读取的文件");
        }
        return list;
    }

    private static String relPath(File root, File f) {
        return root.toURI().relativize(f.toURI()).getPath();
    }

    private static void collectFiles(File dir, List<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return; // unreadable (scoped storage) — skip silently
        for (File f : kids) {
            // A single pathological entry must never abort the walk.
            try {
                if (f.isDirectory()) {
                    collectFiles(f, out);
                } else if (f.isFile()) {
                    out.add(f);
                }
            } catch (Exception ignore) { /* skip this entry/subtree */ }
        }
    }

    static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() == -1) throw new EOFException("file shorter than resume offset");
                skipped = 1;
            }
            left -= skipped;
        }
    }

    static void copyN(InputStream in, OutputStream out, long n) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r == -1) throw new EOFException("source file shrank during send");
            out.write(buf, 0, r);
            left -= r;
        }
    }

    /** copyN variant reporting single-file progress. Instance
     *  method (not static) so each chunk can drainReceipts(): receipts the
     *  receiver releases mid-transfer are stored without waiting for the
     *  verdict read at the end of the file. fileSentBytes starts at the
     *  file's resume offset and fileTotalBytes is the file's full size. */
    void copyN(InputStream in, OutputStream out, long n, ProgressListener progress,
               long[] fileSentBytes, long fileTotalBytes, String currentPath) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = n;
        while (left > 0) {
            // Pause checkpoint: chunk boundary of an in-flight file.
            if (stopRequested) throw new StopRequestedException();
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r == -1) throw new EOFException("source file shrank during send");
            out.write(buf, 0, r);
            left -= r;
            fileSentBytes[0] += r;
            if (progress != null) {
                progress.onProgress(fileSentBytes[0], fileTotalBytes, currentPath);
            }
            drainReceipts();
        }
    }

    /** Stream-hash: read and hash n bytes WITHOUT sending (the resume
     *  prefix [0, offset) of a partially transferred file), so the digest
     *  ends up covering the whole file. */
    static void hashPrefix(InputStream in, MessageDigest md, long n) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r == -1) throw new EOFException("source file shorter than resume offset");
            md.update(buf, 0, r);
            left -= r;
        }
    }

    /** Stream-hash: copyN-with-progress that also feeds every sent byte
     *  into md. Instance method for drainReceipts(), like copyN above. */
    void copyNHash(InputStream in, OutputStream out, long n, MessageDigest md,
                   ProgressListener progress, long[] fileSentBytes, long fileTotalBytes,
                   String currentPath) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = n;
        while (left > 0) {
            // Pause checkpoint: chunk boundary of an in-flight file.
            if (stopRequested) throw new StopRequestedException();
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r == -1) throw new EOFException("source file shrank during send");
            md.update(buf, 0, r);
            out.write(buf, 0, r);
            left -= r;
            fileSentBytes[0] += r;
            if (progress != null) {
                progress.onProgress(fileSentBytes[0], fileTotalBytes, currentPath);
            }
            drainReceipts();
        }
    }

    static final class Entry {
        String path; long size; long mtime; String sha;
    }
}

/**
 * Persistent SHA-256 cache (M3.5) — Android twin of the PC sender's cache.
 * One line per file: relpath TAB size TAB mtimeMillis TAB sha256hex, stored
 * as ".machang-hashcache" in the app's files dir. An entry is reused only
 * when BOTH size and mtime still match, so any edit forces a re-hash. New
 * hashes are flushed incrementally — every 2000 files and at scan end — via
 * a temp file + rename, so an interrupted first hash over the 300 GB DCIM
 * library resumes where it stopped instead of starting over.
 */
final class HashCache {
    static final String FILE_NAME = ".machang-hashcache";
    private static final String TMP_NAME = FILE_NAME + ".tmp";
    private static final int FLUSH_EVERY = 2000;

    private final File file;
    private final Map<String, String[]> entries = new LinkedHashMap<>(); // path -> {size, mtime, sha}
    private int hits, hashed;
    private boolean dirty;

    private HashCache(File file) { this.file = file; }

    static HashCache load(File file) {
        HashCache c = new HashCache(file);
        if (file.isFile()) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String[] f = line.split("\t", -1);
                    if (f.length == 4) c.entries.put(f[0], new String[]{f[1], f[2], f[3]});
                }
            } catch (IOException e) {
                c.entries.clear(); // unreadable cache: start fresh
            }
        }
        return c;
    }

    String sha256(String relPath, File f, long size, long mtime) throws IOException {
        String[] e = entries.get(relPath);
        if (e != null && e[0].equals(Long.toString(size)) && e[1].equals(Long.toString(mtime))) {
            hits++;
            return e[2];
        }
        String sha = Hash.sha256(f);
        entries.put(relPath, new String[]{Long.toString(size), Long.toString(mtime), sha});
        hashed++;
        dirty = true;
        if (hashed % FLUSH_EVERY == 0) {
            // A cache-write hiccup must not be attributed to the file just
            // hashed (the scan loop skips any file whose sha256() throws).
            // dirty stays set, so the flush is retried on a later round.
            try { persist(); } catch (IOException ignore) { /* retried later */ }
        }
        return sha;
    }

    void persistIfDirty() throws IOException {
        if (dirty) persist();
    }

    void persist() throws IOException {
        File tmp = new File(file.getParentFile(), TMP_NAME);
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            for (Map.Entry<String, String[]> e : entries.entrySet()) {
                String[] v = e.getValue();
                w.write(e.getKey()); w.write('\t');
                w.write(v[0]); w.write('\t');
                w.write(v[1]); w.write('\t');
                w.write(v[2]); w.write('\n');
            }
        }
        if (!tmp.renameTo(file)) {
            // Some filesystems refuse to rename over an existing file.
            if (file.exists() && !file.delete()) {
                throw new IOException("cannot replace hash cache " + file);
            }
            if (!tmp.renameTo(file)) {
                throw new IOException("cannot persist hash cache " + file);
            }
        }
        dirty = false;
    }

    int hitCount() { return hits; }
    int hashedCount() { return hashed; }
}

/** Line I/O on the raw socket stream (never buffered: lines and file bytes share the stream). */
final class Wire {
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(128);
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            b.write(c);
        }
        if (!any) return null;
        byte[] bytes = b.toByteArray();
        int len = bytes.length;
        if (len > 0 && bytes[len - 1] == '\r') len--;
        return new String(bytes, 0, len, StandardCharsets.UTF_8);
    }

    static void writeLine(OutputStream out, String line) throws IOException {
        out.write(line.getBytes(StandardCharsets.UTF_8));
        out.write('\n');
        out.flush();
    }
}

final class Hash {
    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String hex(byte[] d) {
        StringBuilder b = new StringBuilder(d.length * 2);
        for (byte x : d) {
            b.append(Character.forDigit((x >> 4) & 0xF, 16));
            b.append(Character.forDigit(x & 0xF, 16));
        }
        return b.toString();
    }

    static String sha256(File f) throws IOException {
        MessageDigest md = digest();
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }
}

/**
 * The bare minimum of JSON for our flat control messages: string escaping on
 * the way out, and flat "key": "string" / "key": number extraction on the way
 * in. Both ends are ours and the shape is fixed, so a real parser would be
 * overkill. (Identical to the M1 sender's MiniJson.)
 */
final class MiniJson {
    static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.toString();
    }

    static String str(String json, String key) {
        int i = afterKey(json, key);
        if (i < 0) return null;
        i = skipWs(json, i);
        if (i >= json.length() || json.charAt(i) != '"') return null;
        StringBuilder b = new StringBuilder();
        i++;
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') return b.toString();
            if (c == '\\' && i < json.length()) {
                char e = json.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'u':
                        if (i + 4 <= json.length()) {
                            b.append((char) Integer.parseInt(json.substring(i, i + 4), 16));
                            i += 4;
                        }
                        break;
                    default: b.append(e); break;
                }
            } else {
                b.append(c);
            }
        }
        return null;
    }

    static long num(String json, String key, long dflt) {
        int i = afterKey(json, key);
        if (i < 0) return dflt;
        i = skipWs(json, i);
        int start = i;
        if (i < json.length() && json.charAt(i) == '-') i++;
        while (i < json.length() && Character.isDigit(json.charAt(i))) i++;
        if (i == start) return dflt;
        try { return Long.parseLong(json.substring(start, i)); }
        catch (NumberFormatException e) { return dflt; }
    }

    /** Index just past the ':' of "key", or -1. */
    private static int afterKey(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return -1;
        i = json.indexOf(':', i + key.length() + 2);
        return i < 0 ? -1 : i + 1;
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        return i;
    }
}
