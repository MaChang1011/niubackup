import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.spec.*;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * BackupReceiver — PC-side receiver for NiuBackup （牛备）, protocol v2 (M4a).
 *
 * Extends the M1 v1 receiver with:
 *  - Identity: SQLite record store (sqlite-jdbc) holding users / devices
 *    (token stored as SHA-256 hash only) / licenses / files / sessions.
 *  - Protocol v2 HELLO (JSON): auth (device exists + approved + not revoked +
 *    token hash match) -&gt; license not expired -&gt; direct-only gate (§5.5:
 *    client route_cost and, when easytier-cli is available, the receiver's own
 *    peer cost; relay rejected unless env NB_ALLOW_RELAY=1 downgrades it to a
 *    warning; unknown = allow + log).
 *  - Multi-user layout: files land in &lt;target&gt;/users/&lt;userId&gt;/devices/&lt;deviceId&gt;/.
 *  - Manifest decisions consult the files table (receiver-side index) instead
 *    of re-hashing stored copies.
 *  - Resume (§5.3): .part offset resume as v1, plus a .part.meta sidecar
 *    (source size+mtime); if the source changed since the partial transfer,
 *    the stale .part is discarded so versions are never spliced.
 *  - Signed completion receipts: the receiver signs a receipt (user_id,
 *    device_id, ts, verified files[] with sha256) with its
 *    ECDSA key — per file, the moment that file verifies (see
 *    buildFileReceiptDoc), plus a whole-session receipt after BYE.
 *    ECDSA P-256 keypair (SHA256withECDSA; keys persisted under the data dir)
 *    and returns {receipt, signature, pubkey} inside the RECEIPT message.
 *  - File-service mode (HELLO mode="fs"): LIST / READ (base64 ranged chunk,
 *    1 MB cap) / THUMB over the same authenticated connection.
 *  - Thumbnails at ingest (§7.1): jpg/png via ImageIO, videos via ffmpeg,
 *    HEIC via ffmpeg — 320px long edge into &lt;dataDir&gt;/thumbs/.
 *    Thumbnail failures never fail a backup.
 *  - --verify mode: re-hash stored files against the files table, report
 *    mismatches, update integrity flags.
 *  - --seed mode: create user + device, print a fresh device token ONCE
 *    (only its hash is stored), license expiring in --days days (negative =
 *    already expired, for tests).
 *  - --allow-v1: also accept the legacy v1 HELLO (no auth) into
 *    &lt;target&gt;/&lt;device&gt;/ (transition compatibility; default OFF).
 *  - M4c account mode (--account, after a one-time --login): the receiver logs
 *    in to the account service (M4b), registers THIS PC as a pc device with
 *    the receipt-signing public key, fetches the per-user mesh provisioning,
 *    and keeps the local users/devices/licenses tables synced from the
 *    service (approved/revoked state + license; device token hashes are
 *    learned from successful online /api/license/validate calls, since the
 *    service API never returns stored hashes). HELLOs validate against the
 *    local cache — with the design's offline grace: a previously-synced,
 *    previously-validated device keeps working while the server is down.
 *    Unknown devices are verified online at HELLO time when reachable.
 *    Since 2026-10-31 the service approves devices at registration
 *    (login-is-network: same account = same mesh network, no manual
 *    approval step), so account-mode peers appear in the synced allowlist
 *    as approved the moment they register; revocation still propagates
 *    through the same sync. --approve/--devices/--sync remain as operator
 *    commands over the stored PC device token — approve is now a harmless
 *    no-op against current services, kept for older ones; a supervised
 *    easytier-core sidecar joins the issued nb- network (see MeshSidecar).
 *  - Concurrency (2026-10-31): sessions are handled on a bounded pool of
 *    worker threads, so fs sessions (records / library / playback) are
 *    served WHILE a backup runs — the old sequential accept→handle→close
 *    loop starved them in the backlog for the whole backup and the phone's
 *    Records page showed nothing. At most ONE backup session per device
 *    runs at a time (a second backup HELLO gets HELLO_ERR BUSY) because
 *    ingest mutates per-device .part state; fs sessions are unlimited.
 *    See Store for the database thread-safety scheme.
 *
 * Data dir (default &lt;target&gt;/.niubackup): records.db, receiver-key.pkcs8 (600),
 * receiver-key.pub, thumbs/, account.json (account mode, 600), easytier.toml.
 *
 * Build/run: see receiver/BUILD.md.
 */
public class BackupReceiver {

    static final int PROTO_V2 = 2;
    static final int DEFAULT_PORT = 28741;
    /**
     * Default account-service address for --login / the control API's login
     * when neither --server nor NB_SERVER is given (user decision
     * 2026-10-31): the PUBLIC endpoint, because login must work before any
     * mesh exists. An explicitly passed/env/saved address always wins.
     */
    static final String DEFAULT_SERVER = "http://36.133.114.164:18090";
    static final long MAX_READ_CHUNK = 1024 * 1024;
    static final int THUMB_EDGE = 320;

    final int port;
    final Path targetRoot;
    final String bind;
    final Path dataDir;
    final boolean allowV1;
    final boolean allowRelay;

    Store store;
    PrivateKey signKey;
    PublicKey signPub;
    boolean ffmpegPresent;

    // M4c account mode (set from main before serve())
    boolean accountMode;
    AccountLink.State acct;
    int syncSeconds = 300;
    MeshSidecar sidecar;
    volatile long lastSyncOkMs = 0;
    static volatile ServerSocket currentServer;

    /**
     * Device dirs (absolute, normalized) with a backup session currently
     * running. Guards the per-device .part/.part.meta ingest state: a
     * second concurrent backup for the same device would corrupt resume
     * offsets, so it is rejected BUSY at HELLO time. Keyed by device dir,
     * which is unique per (user, device) in v2 and per device name in v1.
     */
    final Set<String> activeBackupDirs = ConcurrentHashMap.newKeySet();

    /**
     * Live per-device backup progress (2026-10-31): one entry per active
     * backup session, mutated by the session's worker thread as each
     * manifest round and each file transfer advances. The control API's
     * /progress endpoint snapshots these; the Tauri shell polls at 1.5 s.
     */
    static final class Progress {
        final String deviceDirKey;
        final String deviceId;
        final String deviceName;
        volatile String state;            // "idle" | "running" | "done"
        volatile int roundIndex = 0;
        volatile int roundTotal = -1;
        volatile int roundFileIndex = 0;
        volatile int roundFileTotal = 0;
        volatile long roundBytesDone = 0;
        volatile long roundBytesTotal = 0;
        volatile long sessionBytesOk = 0;
        volatile long sessionBytesSkipped = 0;
        volatile long sessionBytesFailed = 0;
        volatile int filesOk = 0, filesSkipped = 0, filesFailed = 0;
        volatile String currentPath = "";
        volatile long updatedAtMs;
        Progress(String deviceDirKey, String deviceId, String deviceName) {
            this.deviceDirKey = deviceDirKey;
            this.deviceId = deviceId;
            this.deviceName = deviceName;
            this.state = "idle";
            this.updatedAtMs = System.currentTimeMillis();
        }
        void touch() { updatedAtMs = System.currentTimeMillis(); }
    }
    final ConcurrentHashMap<String, Progress> progressByDir = new ConcurrentHashMap<>();

    /**
     * 缩略图后台队列（走查 #5）：单线程、有界 256。生成缩略图（ImageIO
     * 全图解码 / ffmpeg 解码）最坏耗时几十秒，不能堵停等式的传输
     * 主链；recordVerified 只投递、生成完回填记录行。队列满直接丢弃
     * （记录行 thumb 留 null，前端回退类型图标）。守护线程，随进程退出。
     */
    final ExecutorService thumbExecutor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(256),
            task -> {
                Thread t = new Thread(task, "nb-thumb");
                t.setDaemon(true);
                return t;
            });

    /**
     * 照片智能一期分析队列：与缩略图队列并列，单线程、有界 256、
     * 守护线程 nb-intel。分析（EXIF 解析）是备份的下游，失败/丢弃
     * 都不影响备份语义；队列满丢弃的由启动补跑线程扫表兜底（见
     * startIntelBackfill）。
     */
    final ExecutorService intelExecutor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(256),
            task -> {
                Thread t = new Thread(task, "nb-intel");
                t.setDaemon(true);
                return t;
            });

    /**
     * 三期聚类质心缓存（进程级、懒加载）：personId → 归一化质心，
     * 与成员数。nb-intel 是单线程串行跑 face 阶段，天然串行；
     * synchronized(faceCluster) 只是把控制 API 的一键清除
     * （invalidateFaceClusterCache）也纳进同一把锁。质心从 faces
     * 表重建（成员 embedding 均值再归一化），进程重启自动恢复，
     * 无需落盘。
     */
    final Map<Long, float[]> faceCentroids = new HashMap<>();
    final Map<Long, Integer> faceCentroidCounts = new HashMap<>();
    boolean faceCentroidsLoaded = false;

    /** Claim the single backup slot for a device dir; false when already running. */
    boolean tryBeginBackup(Path deviceDir) {
        String key = deviceDir.toAbsolutePath().normalize().toString();
        if (!activeBackupDirs.add(key)) return false;
        String deviceId = deviceDir.getFileName() == null ? "" : deviceDir.getFileName().toString();
        progressByDir.put(key, new Progress(key, deviceId, deviceId));
        return true;
    }

    void endBackup(Path deviceDir) {
        String key = deviceDir.toAbsolutePath().normalize().toString();
        activeBackupDirs.remove(key);
        // 条目保留并标 done（走查 #28）：壳在会话刚结束时还能从 /progress
        // 读到终态，30 秒后由 ControlApi.progress() 顺带清理。此前是先
        // remove 再给已摘下的孤儿对象赋值，done 态永远传不出去。
        Progress p = progressByDir.get(key);
        if (p != null) {
            p.state = "done";
            p.touch();
        }
    }

    /** Push the current round's live progress into the device's Progress object. */
    void pushRoundProgress(Progress p, RoundResult rr, int skippedCount) {
        p.filesOk = rr.filesOk;
        p.filesSkipped = skippedCount;
        p.filesFailed = rr.filesFailed;
        p.roundFileIndex = rr.roundFileIndex;
        p.roundFileTotal = rr.roundFileTotal;
        p.roundBytesDone = rr.roundBytesDone;
        p.roundBytesTotal = rr.roundBytesTotal;
        p.currentPath = rr.currentPath;
        p.touch();
    }

    // Tauri shell control API (--control): loopback-only JSON HTTP API.
    // controlOnly = the process parked with no saved session, serving ONLY
    // the control API until the shell drives a login and restarts us.
    boolean controlOnly;
    ControlApi controlApi;

    /** Close the currently-serving socket (used by the PC operator UI's stop button). */
    public static void stopCurrentServer() {
        ServerSocket ss = currentServer;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignore) { }
        }
    }

    public BackupReceiver(int port, Path targetRoot, String bind, Path dataDir, boolean allowV1) {
        this.port = port;
        this.targetRoot = targetRoot;
        this.bind = bind;
        this.dataDir = dataDir;
        this.allowV1 = allowV1;
        this.allowRelay = "1".equals(System.getenv("NB_ALLOW_RELAY"));
    }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        int port = DEFAULT_PORT;
        String envPort = System.getenv("BACKUP_PORT");
        if (envPort != null) port = Integer.parseInt(envPort.trim());
        Path target = Paths.get(System.getProperty("user.home"), "PhoneBackup");
        String envDir = System.getenv("BACKUP_DIR");
        if (envDir != null && !envDir.isEmpty()) target = Paths.get(envDir);
        String bind = System.getenv("BACKUP_BIND");
        Path dataDir = null;
        boolean allowV1 = false, seed = false, verify = false;
        boolean login = false, logout = false, accountMode = false, syncCmd = false, devicesCmd = false;
        boolean noMesh = false, control = false;
        String server = System.getenv("NB_SERVER");
        String approveId = null, meshBin = null, pcIp = null;
        int syncSeconds = 300;
        String envSync = System.getenv("NB_SYNC_SECONDS");
        if (envSync != null) syncSeconds = Integer.parseInt(envSync.trim());
        Map<String, String> opt = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--allow-v1": allowV1 = true; break;
                case "--seed": seed = true; break;
                case "--verify": verify = true; break;
                case "--login": login = true; break;
                case "--logout": logout = true; break;
                case "--account": accountMode = true; break;
                case "--sync": syncCmd = true; break;
                case "--devices": devicesCmd = true; break;
                case "--no-mesh": noMesh = true; break;
                case "--control": control = true; break;
                case "--approve": approveId = args[++i]; break;
                case "--server": server = args[++i]; break;
                case "--mesh-bin": meshBin = args[++i]; break;
                case "--pc-ip": pcIp = args[++i]; break;
                case "--sync-seconds": syncSeconds = Integer.parseInt(args[++i]); break;
                case "--port": port = Integer.parseInt(args[++i]); break;
                case "--target": target = Paths.get(args[++i]); break;
                case "--bind": bind = args[++i]; break;
                case "--data-dir": dataDir = Paths.get(args[++i]); break;
                default: opt.put(args[i], i + 1 < args.length ? args[i + 1] : ""); break;
            }
        }
        if (dataDir == null) dataDir = target.resolve(".niubackup");
        // In account mode the default bind is the product-mesh IP from the
        // saved account state; resolve it before constructing the receiver.
        AccountLink.State earlyState = accountMode ? AccountLink.load(dataDir) : null;
        if (accountMode && earlyState != null && (bind == null || bind.isEmpty())) {
            bind = earlyState.pcIp;
        }
        BackupReceiver r = new BackupReceiver(port, target, bind, dataDir, allowV1);
        r.openStore();

        // ---- M4c one-shot account commands ----
        if (login) {
            String account = opt.containsKey("--account-user") ? opt.get("--account-user")
                    : System.getenv("NB_ACCOUNT");
            String password = opt.containsKey("--account-pass") ? opt.get("--account-pass")
                    : System.getenv("NB_PASSWORD");
            if (server == null) server = DEFAULT_SERVER;
            if (account == null || password == null) {
                System.err.println("usage: --login [--server <url>] with credentials in "
                        + "NB_ACCOUNT / NB_PASSWORD (or --account-user / --account-pass)");
                System.exit(2);
            }
            r.loadOrCreateKeys();
            AccountLink.State st = AccountLink.loginFlow(dataDir, r.store, server, account,
                    password, r.pubkeyB64(), pcIp);
            System.out.println("login ok: user_id=" + st.userId + " pc_device_id=" + st.pcDeviceId
                    + " network=" + st.networkName + " public_node=" + st.publicNode
                    + " pc_ip=" + st.pcIp);
            System.out.println("account state saved to " + dataDir.resolve("account.json")
                    + " (mode 600; the pc device token is stored there, never printed)");
            return;
        }
        if (logout) {
            AccountLink.State st = AccountLink.load(dataDir);
            if (st == null) {
                System.out.println("no saved session in " + dataDir + " (already logged out)");
                return;
            }
            AccountLink.logoutSession(st);
            System.out.println("logged out: refresh token revoked server-side (best effort), "
                    + dataDir.resolve("account.json") + " removed");
            return;
        }
        if (approveId != null || syncCmd || devicesCmd) {
            AccountLink.State st = AccountLink.load(dataDir);
            if (st == null) {
                System.err.println("no account state in " + dataDir + " — run --login first");
                System.exit(2);
            }
            if (server != null) st.server = server;
            if (approveId != null) {
                try {
                    String res = AccountLink.approveWithDevice(st, approveId);
                    System.out.println("approve device " + approveId + ": " + res);
                } catch (Exception e) {
                    // e.g. approving a revoked device: the service answers
                    // 409 device_revoked (revocation is terminal). Report it
                    // as a one-line operator error, not a stack trace.
                    System.err.println("approve device " + approveId + " failed: " + e.getMessage());
                    System.exit(1);
                }
            }
            if (devicesCmd) {
                System.out.println("server devices for user " + st.userId + ":");
                for (String[] d : AccountLink.listDevices(st, st.pcDeviceToken)) {
                    System.out.println("  id=" + d[0] + " kind=" + d[1] + " name=" + d[2]
                            + " approved=" + d[3] + " revoked=" + d[4]);
                }
            }
            if (syncCmd) {
                System.out.println(AccountLink.syncOnce(st, r.store));
            }
            return;
        }

        if (seed) { r.seed(opt); return; }
        if (verify) { System.exit(r.verifyAll() ? 0 : 1); }
        r.loadOrCreateKeys();
        r.detectTools();

        // ---- M4c account-mode serve ----
        if (accountMode) {
            AccountLink.State st = earlyState;
            if (st == null && control) {
                // Tauri shell mode with no saved session yet: serve ONLY the
                // loopback control API so the shell can drive
                // POST /account/login. The login persists account.json and
                // answers restart_required; the shell then restarts this
                // process and it comes up as a full account-mode receiver.
                r.accountMode = true;
                r.controlOnly = true;
                r.startControlApi();
                log("control-only mode: no saved account session in " + dataDir
                        + "; waiting for login via the loopback control API");
                new CountDownLatch(1).await();
                return;
            }
            if (st == null) {
                System.err.println("account mode requested but no account state in "
                        + dataDir + " — run --login first");
                System.exit(2);
            }
            if (server != null) st.server = server;
            r.accountMode = true;
            r.acct = st;
            r.syncSeconds = Math.max(5, syncSeconds);
            try {
                log(AccountLink.syncOnce(st, r.store));
                r.lastSyncOkMs = System.currentTimeMillis();
            } catch (Exception e) {
                log("initial account sync failed (continuing on cached state): " + e.getMessage());
            }
            if (!noMesh) {
                r.sidecar = new MeshSidecar(dataDir, st, meshBin);
                final MeshSidecar sc = r.sidecar;
                Runtime.getRuntime().addShutdownHook(new Thread(sc::stopSidecar));
                r.sidecar.start();
                waitForBindAddress(bind, 45);
            }
            r.startSyncThread();
        }
        if (control) r.startControlApi();
        r.serve();
    }

    /** Start the loopback control API (Tauri shell). Failures are logged, never fatal. */
    void startControlApi() {
        try {
            controlApi = new ControlApi(this);
            controlApi.start();
        } catch (Exception e) {
            log("control API failed to start: " + e);
            controlApi = null;
        }
    }

    /** In account+mesh mode the TUN address appears asynchronously; wait for it. */
    static void waitForBindAddress(String bind, int timeoutSec) {
        if (bind == null || bind.isEmpty() || bind.equals("0.0.0.0")) return;
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            try {
                Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
                while (nis.hasMoreElements()) {
                    Enumeration<InetAddress> addrs = nis.nextElement().getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        if (addrs.nextElement().getHostAddress().equals(bind)) return;
                    }
                }
            } catch (Exception ignore) { }
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
        log("warning: bind address " + bind + " not seen on any interface after "
                + timeoutSec + "s; serve() bind will retry/fail as usual");
    }

    /** Periodic allowlist/license refresh for account mode (daemon thread). */
    void startSyncThread() {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(syncSeconds * 1000L);
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    String summary = AccountLink.syncOnce(acct, store);
                    lastSyncOkMs = System.currentTimeMillis();
                    log("account sync: " + summary);
                } catch (Exception e) {
                    String age = lastSyncOkMs == 0 ? "never"
                            : ((System.currentTimeMillis() - lastSyncOkMs) / 1000) + "s ago";
                    log("account sync failed (last ok " + age + "); "
                            + "validating from cache: " + e.getMessage());
                }
            }
        }, "account-sync");
        t.setDaemon(true);
        t.start();
        log("account sync thread started (every " + syncSeconds + "s)");
    }

    void openStore() throws Exception {
        Files.createDirectories(dataDir);
        store = new Store(dataDir.resolve("records.db"));
    }

    void detectTools() {
        ffmpegPresent = onPath("ffmpeg");
        log("tools: ffmpeg=" + ffmpegPresent
                + ", easytier-cli=" + onPath("easytier-cli"));
    }

    static boolean onPath(String exe) {
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String dir : path.split(File.pathSeparator)) {
            if (Files.isExecutable(Paths.get(dir, exe))) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ seed

    /** Create (or re-issue) a user + device. Prints the token exactly once. */
    void seed(Map<String, String> opt) throws Exception {
        String user = opt.get("--user");
        String device = opt.get("--device");
        if (user == null || device == null) {
            System.err.println("usage: --seed --user <id> --device <id> [--name <label>] "
                    + "[--kind phone|pc] [--days 365]");
            System.exit(2);
        }
        if (!user.equals(sanitizeDevice(user)) || !device.equals(sanitizeDevice(device))) {
            System.err.println("user/device ids may only contain [A-Za-z0-9._-]");
            System.exit(2);
        }
        String name = opt.getOrDefault("--name", device);
        String kind = opt.getOrDefault("--kind", "phone");
        long days = Long.parseLong(opt.getOrDefault("--days", "365"));
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String token = Hash.hex(raw);
        long expires = System.currentTimeMillis() + days * 86_400_000L;
        store.seedUserDevice(user, device, name, kind, Hash.hex(sha256(token)), expires);
        System.out.println("user_id: " + user);
        System.out.println("device_id: " + device);
        System.out.println("device_token: " + token + "   (shown once; only its SHA-256 hash is stored)");
        System.out.println("license_expires_at: " + expires + " (" + new java.util.Date(expires) + ")");
    }

    // ------------------------------------------------------------------ verify

    /** Re-hash every recorded file; returns true when everything checks out. */
    boolean verifyAll() throws Exception {
        List<FileRow> rows = store.allFiles();
        int ok = 0, mismatch = 0, missing = 0;
        for (FileRow f : rows) {
            Path p = targetRoot.resolve("users").resolve(f.userId)
                    .resolve("devices").resolve(f.deviceId).resolve(f.relPath);
            if (!Files.isRegularFile(p)) {
                missing++;
                store.setIntegrity(f.id, "missing");
                System.out.println("MISSING  " + f.userId + "/" + f.deviceId + "/" + f.relPath);
            } else if (Files.size(p) == f.size && Hash.sha256(p).equals(f.sha256)) {
                ok++;
                if (!"ok".equals(f.integrity)) store.setIntegrity(f.id, "ok");
            } else {
                mismatch++;
                store.setIntegrity(f.id, "suspect");
                System.out.println("MISMATCH " + f.userId + "/" + f.deviceId + "/" + f.relPath);
            }
        }
        System.out.println("verify: " + rows.size() + " files, " + ok + " ok, "
                + mismatch + " mismatch, " + missing + " missing");
        return mismatch == 0 && missing == 0;
    }

    // ------------------------------------------------------------------ keys

    void loadOrCreateKeys() throws Exception {
        Path priv = dataDir.resolve("receiver-key.pkcs8");
        Path pub = dataDir.resolve("receiver-key.pub");
        KeyFactory kf = KeyFactory.getInstance("EC");
        if (Files.isRegularFile(priv) && Files.isRegularFile(pub)) {
            signKey = kf.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(priv)));
            signPub = kf.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pub)));
        } else {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            signKey = kp.getPrivate();
            signPub = kp.getPublic();
            Files.write(priv, signKey.getEncoded());
            Files.write(pub, signPub.getEncoded());
            try {
                Files.setPosixFilePermissions(priv,
                        PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignore) { /* non-POSIX fs */ }
        }
        log("receipt signing key: ECDSA P-256, pubkey=" + pubkeyB64());
    }

    String pubkeyB64() {
        return Base64.getEncoder().encodeToString(signPub.getEncoded());
    }

    String sign(String payload) throws Exception {
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(signKey);
        s.update(payload.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    // ------------------------------------------------------------------ serve

    void serve() throws IOException {
        Files.createDirectories(targetRoot);
        InetAddress addr = (bind == null || bind.isEmpty()) ? null : InetAddress.getByName(bind);
        ServerSocket ss = null;
        // In account+mesh mode the TUN address may appear a moment after the
        // sidecar starts; retry the bind briefly instead of dying.
        for (int attempt = 0; attempt < 30 && ss == null; attempt++) {
            try {
                ss = new ServerSocket(port, 50, addr);
            } catch (BindException e) {
                if (!accountMode) throw e;
                if (attempt == 0) log("bind " + bind + ":" + port + " not ready yet, retrying…");
                try { Thread.sleep(2000); } catch (InterruptedException ie) { throw new IOException(ie); }
            }
        }
        if (ss == null) throw new BindException("cannot bind " + bind + ":" + port);
        currentServer = ss;
        // Sessions run CONCURRENTLY (2026-10-31): a backup session can last
        // hours, and fs sessions must be answered while one is in flight.
        // Bounded pool of named daemon worker threads; when the pool and
        // its queue are saturated the just-accepted socket is closed at
        // once rather than left waiting unanswered in the backlog.
        AtomicInteger sessionSeq = new AtomicInteger();
        ThreadFactory sessionThreads = task -> {
            Thread t = new Thread(task, "nb-session-" + sessionSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        ExecutorService pool = new ThreadPoolExecutor(
                4, 32, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(128), sessionThreads);
        try (ServerSocket server = ss) {
            log("listening on " + (addr == null ? "*" : addr.getHostAddress()) + ":" + port
                    + ", target dir " + targetRoot + ", data dir " + dataDir
                    + ", allowV1=" + allowV1 + ", allowRelay=" + allowRelay
                    + ", accountMode=" + accountMode);
            startIntelBackfill();
            while (true) {
                Socket s;
                try {
                    s = server.accept();
                } catch (SocketException closed) {
                    log("server socket closed, serve loop ending");
                    return;
                }
                log("connection from " + s.getRemoteSocketAddress());
                try {
                    pool.execute(() -> {
                        try {
                            handle(s);
                        } catch (Exception e) {
                            log("session error: " + e);
                        } finally {
                            try { s.close(); } catch (IOException ignore) { }
                        }
                    });
                } catch (RejectedExecutionException full) {
                    log("session pool saturated, dropping connection from "
                            + s.getRemoteSocketAddress());
                    try { s.close(); } catch (IOException ignore) { }
                }
            }
        } finally {
            pool.shutdownNow();
            if (currentServer == ss) currentServer = null;
        }
    }

    void handle(Socket s) throws Exception {
        s.setSoTimeout(120_000);
        // 会话入口、唯一一处包装（走查 #15）：readLine 逐字节读行与 copyN
        // 成块读文件字节共用这一个缓冲流——读行从此走内存缓冲、协议语义
        // 不变。不要再对 in 做第二次包装（见 Wire 类注释）。
        InputStream in = new BufferedInputStream(s.getInputStream(), 64 * 1024);
        OutputStream out = new BufferedOutputStream(s.getOutputStream());

        String hello = Wire.readLine(in);
        if (hello == null || !hello.startsWith("HELLO ")) {
            Wire.writeLine(out, "ERR expected HELLO");
            return;
        }
        String rest = hello.substring(6).trim();
        if (rest.startsWith("{")) {
            handleV2(s, in, out, rest);
        } else if (allowV1) {
            handleV1(in, out, rest);
        } else {
            Wire.writeLine(out, "ERR legacy v1 protocol disabled (start receiver with --allow-v1 to accept)");
            log("rejected legacy v1 HELLO (allowV1 off)");
        }
    }

    // ------------------------------------------------------------------ v2 auth + gate

    static final class Auth {
        String userId, deviceId, mode;
        int routeCost;
        DeviceRow device;
    }

    /** Returns null on success (auth filled), or the HELLO_ERR code to send. */
    String authenticate(String json, String clientIp, Auth auth) throws Exception {
        long version = MiniJson.num(json, "version", 0);
        if (version != PROTO_V2) return "VERSION";
        auth.userId = MiniJson.str(json, "user_id");
        auth.deviceId = MiniJson.str(json, "device_id");
        String token = MiniJson.str(json, "device_token");
        auth.mode = MiniJson.str(json, "mode");
        if (auth.mode == null) auth.mode = "backup";
        auth.routeCost = (int) MiniJson.num(json, "route_cost", -1);
        if (auth.userId == null || auth.deviceId == null || token == null) return "AUTH";

        DeviceRow dev;
        if (accountMode) {
            String acctErr = authenticateAccount(auth, token);
            if (acctErr != null) return acctErr;
            dev = auth.device;
        } else {
            dev = store.findDevice(auth.userId, auth.deviceId);
            if (dev == null || !dev.approved || dev.revoked) {
                log("auth fail (unknown/unapproved/revoked device) user=" + auth.userId + " device=" + auth.deviceId);
                return "AUTH";
            }
            byte[] presented = sha256(token);
            byte[] expected = hexToBytes(dev.tokenHash);
            if (!MessageDigest.isEqual(presented, expected)) {
                log("auth fail (token mismatch) user=" + auth.userId + " device=" + auth.deviceId);
                return "AUTH";
            }
            auth.device = dev;
        }

        // No license-expiry gate: licenses are perpetual since 2026-10-31
        // (the product is open-source/free). Identity, approval and
        // revocation checks above still apply unchanged.

        // Direct-only gate (§5.5): client declaration first, then our own view.
        String relayWhy = null;
        if (auth.routeCost >= 2) relayWhy = "client route_cost=" + auth.routeCost;
        Integer ownCost = receiverSideCost(clientIp);
        if (ownCost != null && ownCost >= 2) relayWhy = "receiver-side peer cost=" + ownCost;
        if (auth.routeCost == -1 && ownCost == null) {
            log("direct check: route unknown (client -1, easytier-cli unavailable/no peer) — allowing, logged");
        }
        if (relayWhy != null) {
            if ("fs".equals(auth.mode) || MiniJson.num(json, "allow_relay", 0) == 1) {
                // 查看记录/下载回传允许走中转（用户 2026-12-27 拍板）：
                // fs 是只读小流量，备份上传仍只许直连。
                log("direct check: " + relayWhy + " — RELAY ALLOWED (" + ("fs".equals(auth.mode) ? "fs view/download" : "user opted in to relay backup") + ")");
            } else if (allowRelay) {
                log("direct check: " + relayWhy + " — RELAY ALLOWED by NB_ALLOW_RELAY=1 (dev override)");
            } else {
                log("direct check: " + relayWhy + " — rejecting (NOT_DIRECT)");
                return "NOT_DIRECT";
            }
        } else {
            log("direct check: ok (client route_cost=" + auth.routeCost + ", receiver cost=" + ownCost + ")");
        }
        if (!auth.mode.equals("backup") && !auth.mode.equals("fs")) return "MODE";
        return null;
    }

    /**
     * Account-mode identity resolution (M4c). The receiver serves exactly one
     * account. Order:
     *  1. A locally-known revoked device is rejected immediately.
     *  2. A locally-known approved device whose token hash matches validates
     *     from cache (offline grace — the periodic sync keeps the cache's
     *     approved/revoked/license state fresh).
     *  3. Anything else (unknown device, or approved-but-hash-not-yet-learned)
     *     is verified ONLINE via /api/license/validate; on success the token
     *     hash is learned into the cache so later offline sessions work.
     *     A token mismatch on a device whose hash IS known never falls back
     *     online — a wrong token stays wrong.
     * Returns null (auth.device filled) or the HELLO_ERR code.
     */
    String authenticateAccount(Auth auth, String token) throws Exception {
        if (!auth.userId.equals(acct.userId)) {
            log("auth fail (other account's user) user=" + auth.userId);
            return "AUTH";
        }
        DeviceRow dev = store.findDevice(auth.userId, auth.deviceId);
        if (dev != null && dev.revoked) {
            log("auth fail (device revoked, cached) device=" + auth.deviceId);
            return "AUTH";
        }
        boolean hashKnown = dev != null && dev.tokenHash != null && !dev.tokenHash.isEmpty();
        if (dev != null && dev.approved && hashKnown
                && MessageDigest.isEqual(sha256(token), hexToBytes(dev.tokenHash))) {
            String age = lastSyncOkMs == 0 ? "never (offline grace)"
                    : ((System.currentTimeMillis() - lastSyncOkMs) / 1000) + "s ago";
            log("auth ok from cache: device=" + auth.deviceId + " (last sync " + age + ")");
            auth.device = dev;
            return null;
        }
        if (dev != null && dev.approved && hashKnown) {
            log("auth fail (token mismatch, cached hash) device=" + auth.deviceId);
            return "AUTH";
        }
        // Online verification path (unknown device or hash not yet learned).
        String[] v;
        try {
            v = AccountLink.validate(acct.server, auth.deviceId, token);
        } catch (Exception e) {
            log("auth fail (device unknown locally and account service unreachable: "
                    + e.getMessage() + ") device=" + auth.deviceId);
            return "AUTH";
        }
        if (!"true".equals(v[0])) {
            log("auth fail (server validate: " + v[1] + ") device=" + auth.deviceId);
            return "AUTH";
        }
        // Learn the device + hash so future sessions validate offline.
        store.syncDevice(auth.userId, auth.deviceId,
                dev != null ? dev.name : auth.deviceId,
                dev != null ? dev.kind : "phone",
                true, false, Hash.hex(sha256(token)));
        if (v[2] != null) {
            store.touchLicenseExpiry(auth.userId, Long.parseLong(v[2]));
        }
        log("auth ok via online validate (hash learned): device=" + auth.deviceId);
        auth.device = store.findDevice(auth.userId, auth.deviceId);
        return null;
    }

    /** receiverSideCost 的缓存条目：cost 可为 null（未知），atMs 为查询时刻。 */
    private static final class CostEntry {
        final Integer cost;
        final long atMs;
        CostEntry(Integer cost, long atMs) { this.cost = cost; this.atMs = atMs; }
    }

    private static final ConcurrentHashMap<String, CostEntry> COST_CACHE = new ConcurrentHashMap<>();
    private static final long COST_CACHE_MS = 5000;

    /**
     * Our own view of the tunnel to the client: parse `easytier-cli peer` for the
     * row of the client IP. Cost 1 = p2p, >=2 = relay(n). Null = unknown
     * (CLI missing, timed out, or the peer is not listed — e.g. same-host tests).
     *
     * The CLI must be pointed at the sidecar's RPC portal
     * (MeshSidecar.RPC_PORT): without --rpc-portal it queries the default
     * portal, finds no such instance there, and this check silently always
     * returned null — the §5.5 receiver-side re-check never actually ran.
     * Results, null included, are cached per client IP for COST_CACHE_MS
     * so a burst of HELLOs does not fork a CLI process per attempt.
     */
    static Integer receiverSideCost(String clientIp) {
        if (clientIp == null || !onPath("easytier-cli")) return null;
        CostEntry hit = COST_CACHE.get(clientIp);
        if (hit != null && System.currentTimeMillis() - hit.atMs < COST_CACHE_MS) {
            return hit.cost;
        }
        Integer cost = queryReceiverSideCost(clientIp);
        COST_CACHE.put(clientIp, new CostEntry(cost, System.currentTimeMillis()));
        return cost;
    }

    private static Integer queryReceiverSideCost(String clientIp) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("etpeer", ".txt");
            Process p = new ProcessBuilder("easytier-cli",
                    "--rpc-portal", "127.0.0.1:" + MeshSidecar.RPC_PORT, "peer")
                    .redirectOutput(tmp.toFile())
                    .redirectErrorStream(true)
                    .start();
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            Pattern relay = Pattern.compile("relay\\((\\d+)\\)");
            for (String line : Files.readAllLines(tmp, StandardCharsets.UTF_8)) {
                if (!line.contains(clientIp)) continue;
                Matcher m = relay.matcher(line);
                if (m.find()) return Integer.parseInt(m.group(1));
                if (line.contains("p2p")) return 1;
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignore) { }
        }
    }

    void handleV2(Socket s, InputStream in, OutputStream out, String json) throws Exception {
        String clientIp = s.getInetAddress() == null ? null : s.getInetAddress().getHostAddress();
        Auth auth = new Auth();
        String err = authenticate(json, clientIp, auth);
        if (err != null) {
            Wire.writeLine(out, "HELLO_ERR {\"code\":\"" + err + "\"}");
            return;
        }
        if (auth.mode.equals("fs")) {
            // fs sessions are read-only and unlimited — no backup slot.
            // intel:1 — 照片智能一期能力位（设计 §5.2）：本会话可发
            // INTEL 命令取单文件拍摄元数据。只加在 fs 的 ack 上；备份
            // 模式不发。老客户端只判 HELLO_ACK 前缀，多一个字段无感。
            // search:1 — 手机搜电脑记录能力位：本会话可发 SEARCH 命令。
            Wire.writeLine(out, "HELLO_ACK {\"ok\":true,\"batch\":1,\"streamhash\":1,\"intel\":1,\"search\":1}");
            log("v2 session start: user=" + auth.userId + " device=" + auth.deviceId + " mode=" + auth.mode);
            handleFs(in, out, auth);
            return;
        }
        Path deviceDir = targetRoot.resolve("users").resolve(auth.userId)
                .resolve("devices").resolve(auth.deviceId);
        if (!tryBeginBackup(deviceDir)) {
            Wire.writeLine(out, "HELLO_ERR {\"code\":\"BUSY\"}");
            log("backup HELLO rejected (BUSY — a session for this device is already running):"
                    + " user=" + auth.userId + " device=" + auth.deviceId);
            return;
        }
        try {
            Wire.writeLine(out, "HELLO_ACK {\"ok\":true,\"batch\":1,\"streamhash\":1}");
            log("v2 session start: user=" + auth.userId + " device=" + auth.deviceId + " mode=" + auth.mode);
            Files.createDirectories(deviceDir);
            runBackupSession(in, out, deviceDir, auth);
        } finally {
            endBackup(deviceDir);
        }
    }

    // ------------------------------------------------------------------ v1 legacy

    void handleV1(InputStream in, OutputStream out, String rest) throws Exception {
        String[] hp = rest.split(" ");
        String device = sanitizeDevice(hp.length > 0 ? hp[0] : "unknown");
        int clientProto = hp.length > 1 ? parseInt(hp[1], 0) : 0;
        if (clientProto != 1) {
            Wire.writeLine(out, "ERR protocol version mismatch, server speaks 2 (v1 via --allow-v1)");
            return;
        }
        Path deviceDir = targetRoot.resolve(device);
        if (!tryBeginBackup(deviceDir)) {
            Wire.writeLine(out, "ERR busy: another backup session for this device is in progress");
            log("legacy v1 HELLO rejected (BUSY): device=" + device);
            return;
        }
        try {
            Wire.writeLine(out, "OK 1");
            Files.createDirectories(deviceDir);
            log("legacy v1 session, device=" + device);
            runBackupSession(in, out, deviceDir, null);
        } finally {
            endBackup(deviceDir);
        }
    }

    // ------------------------------------------------------------------ backup session (v1 flow, v2-aware)

    /**
     * The manifest/decision/transfer flow, round-based since the batch
     * extension (protocol v2): a backup session is one or more manifest
     * rounds over one connection. Legacy clients send exactly one round
     * terminated by MANIFEST-END; batch-capable clients (the HELLO_ACK
     * advertised {@code "batch":1}) send rounds terminated by BATCH-END
     * and close the session with BYE, so the first files land while the
     * client is still hashing the rest of the library. Each round is
     * decided and transferred with the established logic; session totals
     * accumulate across rounds, ONE session row is written and the
     * RECEIPT carries a signed completion receipt over the whole session.
     * When {@code auth} is non-null (v2), decisions consult the files
     * table, verified files are recorded and thumbnails are generated.
     * Legacy v1 (auth == null) behaves exactly like the M1 receiver.
     *
     * <p>Batch rounds also carry the FILE-ERROR escape: a client that
     * cannot open a wanted file when its turn comes (deleted/unreadable
     * between scan and send) sends {@code FILE-ERROR {path,error}}
     * instead of the FILE header; the file counts failed for the session
     * and the batch continues. In legacy single-manifest rounds the same
     * line is a protocol violation, exactly like any other unexpected
     * header.
     *
     * <p>Stream-hash rounds (the HELLO_ACK advertised
     * {@code "streamhash":1}; entries carry {@code "sha256":""}): the
     * scan was metadata-only, so decisions key on size+mtime against the
     * files table, transfers are verified by the RECEIVER hashing the
     * assembled file (its hash goes into the DONE reply, the record and
     * the signed receipt), and the client cross-checks that hash against
     * its own stream-computed one. A mismatch is reported with
     * {@code HASH-MISMATCH {path}} in the slot where the next FILE header
     * would go — inside the round's transfer loop, or, for the round's
     * last file, as the first line before the next round / BYE (handled
     * below via the pending-mismatch window).
     */
    void runBackupSession(InputStream in, OutputStream out, Path deviceDir, Auth auth) throws Exception {
        List<String> ok = new ArrayList<>();
        Progress prog = progressByDir.get(deviceDir.toAbsolutePath().normalize().toString());
        if (prog != null) prog.state = "running";
        List<String> skipped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<Entry> allEntries = new ArrayList<>(); // every round, for the signed receipt
        long sessionBytes = 0;
        boolean byeConsumed = false;
        int rounds = 0;
        // Stream-hash: the last stream entry whose DONE cross-check window
        // is still open (the client may answer HASH-MISMATCH as the first
        // line of the next round instead of inside the transfer loop).
        Entry pendingMismatch = null;
        // Per-file receipts: the same stream entry's signed receipt is held
        // back while its cross-check window is open (a HASH-MISMATCH would
        // delete the copy, and no receipt may vouch for a deleted file) and
        // flushed the moment the window closes without a matching verdict.
        Entry pendingReceipt = null;
        while (true) {
            // ---- read one manifest round ----
            List<Entry> round = new ArrayList<>();
            String terminator = null;
            String line;
            boolean firstLine = true;
            while ((line = Wire.readLine(in)) != null) {
                boolean first = firstLine;
                firstLine = false;
                if (first && pendingMismatch != null) {
                    boolean mismatchHit = false;
                    if (line.startsWith("HASH-MISMATCH ")) {
                        String fpath = MiniJson.str(line.substring("HASH-MISMATCH ".length()), "path");
                        if (fpath != null && fpath.equals(pendingMismatch.path)) {
                            applyHashMismatch(auth, pendingMismatch, ok, failed);
                            mismatchHit = true;
                        } else {
                            log("ignoring HASH-MISMATCH for unexpected path: " + line);
                        }
                    }
                    if (mismatchHit) {
                        pendingMismatch = null;
                        pendingReceipt = null; // rejected file: its receipt dies with the copy
                        continue;
                    }
                    // Any other first line closes the window cleanly: the
                    // stream file stands, so its per-file receipt goes out.
                    flushFileReceipt(out, auth, pendingReceipt);
                    pendingReceipt = null;
                    pendingMismatch = null;
                }
                if (line.equals("BATCH-END") || line.equals("MANIFEST-END") || line.equals("BYE")) {
                    terminator = line;
                    break;
                }
                Entry e = new Entry();
                e.path = MiniJson.str(line, "path");
                e.size = MiniJson.num(line, "size", -1);
                e.mtime = MiniJson.num(line, "mtime", 0);
                e.sha = MiniJson.str(line, "sha256");
                if (e.path != null && e.size >= 0 && e.sha != null) round.add(e);
            }
            if ("BYE".equals(terminator)) { byeConsumed = true; break; }
            rounds++;
            if (prog != null) {
                prog.roundIndex = rounds;
                prog.touch();
            }
            boolean batchRound = "BATCH-END".equals(terminator);
            RoundResult rr = runManifestRound(in, out, deviceDir, auth, round, batchRound,
                    ok, skipped, failed, prog);
            pendingMismatch = rr.pendingMismatch;
            pendingReceipt = rr.pendingReceipt;
            sessionBytes += rr.bytes;
            if (prog != null) {
                prog.sessionBytesOk += rr.sessionBytesOk;
                prog.sessionBytesSkipped += rr.sessionBytesSkipped;
                prog.sessionBytesFailed += rr.sessionBytesFailed;
                prog.touch();
            }
            allEntries.addAll(round);
            if (rr.byeReceived) { byeConsumed = true; break; }
            if (terminator == null || "MANIFEST-END".equals(terminator) || rr.senderGone) break;
            // BATCH-END: the sender either starts another round or sends BYE.
        }

        // The last stream file's cross-check window may still be open here
        // (session ended by BYE/EOF/vanish without a further line): the
        // client never reported a mismatch, so the file stands and its
        // per-file receipt precedes the session receipt.
        flushFileReceipt(out, auth, pendingReceipt);
        pendingReceipt = null;
        pendingMismatch = null;
        if (!byeConsumed) Wire.readLine(in); // BYE (best effort)
        String receipt = receiptJson(ok, skipped, failed);
        if (auth != null) {
            String signedDoc = buildSignedReceipt(auth, allEntries, ok);
            String signed = ",\"signed\":{\"receipt\":\"" + MiniJson.esc(signedDoc)
                    + "\",\"signature\":\"" + sign(signedDoc)
                    + "\",\"pubkey\":\"" + pubkeyB64() + "\"}";
            receipt = receipt.substring(0, receipt.length() - 1) + signed + "}";
            String result = failed.isEmpty() ? "ok" : (ok.isEmpty() && skipped.isEmpty() ? "failed" : "partial");
            store.insertSession(auth.deviceId, ok.size(), sessionBytes, result);
        }
        try {
            Wire.writeLine(out, "RECEIPT " + receipt);
        } catch (IOException ignore) { }
        log("session done: ok=" + ok.size() + " skipped=" + skipped.size() + " failed=" + failed.size()
                + (rounds > 1 ? " rounds=" + rounds : ""));
    }

    /** Outcome of one manifest round: bytes received + whether the sender vanished mid-transfer. */
    static final class RoundResult {
        long bytes;
        boolean senderGone;
        /** Progress snapshot for the control API /progress endpoint. */
        int roundFileTotal;      // files actually to receive this round (after skip)
        int roundFileIndex;      // index of the in-flight file (1-based)
        long roundBytesTotal;    // size of the in-flight file
        long roundBytesDone;     // bytes of the in-flight file written so far
        long sessionBytesOk;     // bytes of files counted ok this round
        long sessionBytesSkipped;
        long sessionBytesFailed;
        int filesOk, filesSkipped, filesFailed;
        String currentPath = "";
        /** The client sent BYE mid-round (a paused session): the round's
         *  un-sent wants are simply not transferred — neither ok nor
         *  failed — and the session closes through the normal epilogue. */
        boolean byeReceived;
        /** Last stream-hash entry whose DONE was sent in this round and whose
         *  HASH-MISMATCH window is still open at round end (the verdict may
         *  arrive as the first line of the next round / before BYE). */
        Entry pendingMismatch;
        /** The same entry's per-file receipt, held back while its
         *  cross-check window is open and flushed by the session loop (or
         *  dropped when the verdict is HASH-MISMATCH). */
        Entry pendingReceipt;
    }

    /**
     * Decide + transfer ONE manifest round (the pre-batch session body):
     * decision lines for the files to receive, READY, then the
     * stop-and-wait transfer. Session accumulators (ok/skipped/failed)
     * are appended to; returns the round's byte count. When
     * {@code batchRound} is set, a {@code FILE-ERROR} line in place of a
     * FILE header counts that file failed and the round continues.
     */
    RoundResult runManifestRound(InputStream in, OutputStream out, Path deviceDir, Auth auth,
                                 List<Entry> manifest, boolean batchRound,
                                 List<String> ok, List<String> skipped, List<String> failed,
                                 Progress prog) throws Exception {
        RoundResult rr = new RoundResult();
        // ---- decide ----
        List<Entry> toSend = new ArrayList<>();
        Map<String, Entry> byPath = new HashMap<>();
        // 决策前整轮预取文件行（走查 #6）：逐个 findFile 是一轮几百次
        // 监视器往返；预取失败回退逐个查（fileRows=null）。轮内对同一
        // 路径的记录写入发生在该路径决策之后，不影响其他路径的判定。
        Map<String, FileRow> fileRows = null;
        if (auth != null) {
            try {
                List<String> paths = new ArrayList<>(manifest.size());
                for (Entry e : manifest) paths.add(e.path);
                fileRows = store.findFiles(auth.userId, auth.deviceId, paths);
            } catch (Exception ex) {
                log("file-row prefetch failed, per-file fallback: " + ex);
                fileRows = null;
            }
        }
        for (Entry e : manifest) {
            Path dest = safeResolve(deviceDir, e.path);
            if (dest == null) {
                log("rejecting unsafe path: " + e.path);
                failed.add(e.path);
                continue;
            }
            e.dest = dest;
            e.part = dest.resolveSibling(dest.getFileName().toString() + ".part");
            e.meta = dest.resolveSibling(dest.getFileName().toString() + ".part.meta");
            byPath.put(e.path, e);
            // Stream-hash entry (batch rounds only): the client scanned
            // metadata-only and does not know the content hash yet.
            e.stream = batchRound && (e.sha == null || e.sha.isEmpty());

            // Receiver-side index: a matching files-table row + present copy = skip,
            // no re-hash of the stored file (the M3.5 receiver bottleneck fix).
            // Stream-hash entries key the row match on size+mtime instead of
            // the (unknown) content hash; the row's stored hash stands.
            if (auth != null) {
                FileRow row = fileRows != null ? fileRows.get(e.path)
                        : store.findFile(auth.userId, auth.deviceId, e.path);
                if (row != null && "ok".equals(row.integrity)
                        && Files.isRegularFile(dest) && Files.size(dest) == e.size
                        && (e.stream
                            ? (row.size == e.size && row.mtime == e.mtime)
                            : (row.size == e.size && row.sha256.equals(e.sha)))) {
                    skipped.add(e.path);
                    rr.sessionBytesSkipped += e.size;
                    if (prog != null) { prog.sessionBytesSkipped += e.size; prog.touch(); }
                    // Per-file receipt for the skip: the record already
                    // vouches for this exact content, so the phone gets its
                    // deletion-gate evidence even if the session dies later.
                    sendFileReceipt(out, auth, e.path, e.size, row.sha256);
                    continue;
                }
            }
            if (!e.stream && Files.isRegularFile(dest) && Files.size(dest) == e.size
                    && Hash.sha256(dest).equals(e.sha)) {
                skipped.add(e.path);
                rr.sessionBytesSkipped += e.size;
                if (auth != null) {
                    recordVerified(auth, e, dest);
                    sendFileReceipt(out, auth, e.path, e.size, e.sha);
                }
                continue;
            }
            long offset = 0;
            if (Files.isRegularFile(e.part)) {
                long plen = Files.size(e.part);
                Boolean metaMatch = partMetaMatches(e);
                if (Boolean.FALSE.equals(metaMatch)) {
                    // Source size/mtime changed since the partial transfer:
                    // the old progress belongs to another version — discard (§5.3).
                    log("discarding stale .part (source changed): " + e.path);
                    Files.deleteIfExists(e.part);
                    Files.deleteIfExists(e.meta);
                } else if (plen == e.size) {
                    if (e.stream) {
                        // Stream-hash: the .part IS the assembled file; the
                        // receiver's own hash of it becomes the record +
                        // receipt hash (no manifest hash exists to compare).
                        e.sha = Hash.sha256(e.part);
                        promote(e);
                        ok.add(e.path);
                        if (auth != null) {
                            recordVerified(auth, e, dest);
                            sendFileReceipt(out, auth, e.path, e.size, e.sha);
                        }
                        log("completed from leftover .part (stream-hash, receiver-hashed): "
                                + e.path);
                        continue;
                    }
                    if (Hash.sha256(e.part).equals(e.sha)) {
                        promote(e);
                        ok.add(e.path);
                        if (auth != null) {
                            recordVerified(auth, e, dest);
                            sendFileReceipt(out, auth, e.path, e.size, e.sha);
                        }
                        log("completed from leftover .part: " + e.path);
                        continue;
                    }
                    Files.deleteIfExists(e.part);
                    Files.deleteIfExists(e.meta);
                } else if (plen < e.size) {
                    offset = plen;
                } else {
                    Files.deleteIfExists(e.part);
                    Files.deleteIfExists(e.meta);
                }
            }
            e.offset = offset;
            toSend.add(e);
            Wire.writeLine(out, "{\"path\":\"" + MiniJson.esc(e.path) + "\",\"offset\":" + offset + "}");
        }
        Wire.writeLine(out, "READY");
        rr.roundFileTotal = toSend.size();
        rr.roundFileIndex = 0;
        rr.roundBytesTotal = 0;
        rr.roundBytesDone = 0;
        log("manifest: " + manifest.size() + " files, " + skipped.size() + " skipped, "
                + toSend.size() + " to receive" + (batchRound ? " (batch round)" : ""));

        rr.filesSkipped = skipped.size();
        rr.sessionBytesSkipped = 0; // skipped bytes not tracked per-file; the count is what the UI shows
        rr.filesOk = 0;
        rr.filesFailed = 0;
        // ---- transfer, stop-and-wait per file ----
        Entry lastStreamDone = null; // stream entry whose cross-check window is open
        Entry pendingReceipt = null; // that entry's per-file receipt, held for the window
        for (int i = 0; i < toSend.size(); i++) {
            String hdr = Wire.readLine(in);
            if (hdr == null) {
                for (int j = i; j < toSend.size(); j++) failed.add(toSend.get(j).path);
                rr.filesFailed += toSend.size() - i;
                log("sender stopped early");
                rr.senderGone = true;
                break;
            }
            // Stream-hash cross-check window: the line right after a
            // stream DONE may be the client's HASH-MISMATCH verdict for
            // THAT file instead of this file's header.
            if (batchRound && lastStreamDone != null && hdr.startsWith("HASH-MISMATCH ")) {
                String fjson = hdr.substring("HASH-MISMATCH ".length());
                String fpath = MiniJson.str(fjson, "path");
                if (fpath != null && fpath.equals(lastStreamDone.path)) {
                    applyHashMismatch(auth, lastStreamDone, ok, failed);
                    pendingReceipt = null; // rejected: no receipt for a deleted copy
                } else {
                    log("ignoring HASH-MISMATCH for unexpected path: " + hdr);
                    flushFileReceipt(out, auth, pendingReceipt); // window closed cleanly
                    pendingReceipt = null;
                }
                lastStreamDone = null;
                hdr = Wire.readLine(in);
                if (hdr == null) {
                    for (int j = i; j < toSend.size(); j++) failed.add(toSend.get(j).path);
                    rr.filesFailed += toSend.size() - i;
                    log("sender stopped early");
                    rr.senderGone = true;
                    break;
                }
            } else if (lastStreamDone != null) {
                // Any other line closes the cross-check window: the stream
                // file stands, so its held per-file receipt goes out now.
                flushFileReceipt(out, auth, pendingReceipt);
                pendingReceipt = null;
                lastStreamDone = null;
            }
            if (hdr.equals("BYE")) {
                // Cooperative pause: the client ends the session with
                // wants still outstanding in this round. Those files are
                // not failures — they were never started — so leave them
                // uncounted and let the session epilogue run (deferred
                // stream receipt flush + whole-session receipt + the
                // session row). Without this, BYE fell into the
                // "sender stopped early" path below and the epilogue's
                // best-effort BYE read then deadlocked against the
                // client's receipt drain until the read timeout.
                rr.byeReceived = true;
                break;
            }
            if (batchRound && hdr.startsWith("FILE-ERROR ")) {
                // The sender cannot open this file (deleted/unreadable since
                // the scan). No bytes follow and no reply is expected — the
                // sender has already moved on to the next file.
                String fjson = hdr.substring("FILE-ERROR ".length());
                String fpath = MiniJson.str(fjson, "path");
                if (fpath == null || !fpath.equals(toSend.get(i).path)) {
                    for (int j = i; j < toSend.size(); j++) failed.add(toSend.get(j).path);
                    rr.filesFailed += toSend.size() - i;
                    log("protocol violation in FILE-ERROR header: " + hdr);
                    rr.senderGone = true;
                    break;
                }
                failed.add(fpath);
                rr.filesFailed++;
                log("sender could not open " + fpath + " (" + MiniJson.str(fjson, "error")
                        + ") — counted failed, batch continues");
                continue;
            }
            if (!hdr.startsWith("FILE ")) {
                for (int j = i; j < toSend.size(); j++) failed.add(toSend.get(j).path);
                log("sender stopped early");
                rr.senderGone = true;
                break;
            }
            String fjson = hdr.substring(5);
            String fpath = MiniJson.str(fjson, "path");
            long bytes = MiniJson.num(fjson, "bytes", -1);
            Entry e = byPath.get(fpath);
            if (e == null || bytes < 0 || bytes != e.size - e.offset) {
                for (int j = i; j < toSend.size(); j++) failed.add(toSend.get(j).path);
                rr.filesFailed += toSend.size() - i;
                log("protocol violation in FILE header: " + hdr);
                rr.senderGone = true;
                break;
            }
            // Progress: mark this file in flight before the transfer starts.
            rr.roundFileIndex = i + 1;
            rr.currentPath = e.path;
            rr.roundBytesTotal = e.size;
            rr.roundBytesDone = e.offset;
            if (prog != null) pushRoundProgress(prog, rr, skipped.size());
            Files.createDirectories(e.dest.getParent());
            if (e.offset == 0) {
                Files.deleteIfExists(e.part);
                Files.deleteIfExists(e.meta);
            }
            writePartMeta(e); // records source size+mtime for cross-session invalidation
            // 边收边算（走查 #8，仅非流式路径）：摘要覆盖「.part 已有前缀
            // + 本次新收字节」，落盘后直接比对清单哈希，免去整文件重读；
            // 续传时前缀先从 .part 补喂一遍（只读 offset 字节，仍小于
            // 整文件）。流式路径口径不变（下方对组装好的文件整体算）。
            MessageDigest rxDigest = null;
            if (!e.stream) {
                rxDigest = Hash.digest();
                if (e.offset > 0) {
                    try (InputStream pin = Files.newInputStream(e.part)) {
                        byte[] pbuf = new byte[64 * 1024];
                        long left = e.offset;
                        while (left > 0) {
                            int r = pin.read(pbuf, 0, (int) Math.min(pbuf.length, left));
                            if (r == -1) break;
                            rxDigest.update(pbuf, 0, r);
                            left -= r;
                        }
                    }
                }
            }
            try (OutputStream fos = Files.newOutputStream(e.part,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                final long baseOffset = e.offset;
                copyN(in, fos, bytes, written -> {
                    rr.roundBytesDone = baseOffset + written;
                    if (prog != null) pushRoundProgress(prog, rr, skipped.size());
                }, rxDigest);
            }
            rr.bytes += bytes;
            rr.roundBytesDone = rr.roundBytesTotal; // file complete
            if (prog != null) {
                pushRoundProgress(prog, rr, skipped.size());
                // File will be counted ok or failed below; for live progress we
                // update session bytes the moment the transfer completes (optimistic).
                prog.sessionBytesOk += e.size;
                prog.touch();
            }
            if (e.stream) {
                // Stream-hash: the receiver hashes the ASSEMBLED file;
                // that hash becomes the record + receipt value and goes
                // back in DONE so the client can cross-check it against
                // the hash it computed while streaming.
                String assembled = Hash.sha256(e.part);
                e.sha = assembled;
                promote(e);
                Files.deleteIfExists(e.meta);
                ok.add(e.path);
                if (auth != null) recordVerified(auth, e, e.dest);
                rr.filesOk++;
                rr.sessionBytesOk += e.size;
                rr.currentPath = "";
                Wire.writeLine(out, "DONE {\"path\":\"" + MiniJson.esc(e.path)
                        + "\",\"sha256\":\"" + assembled + "\"}");
                log("received " + e.path + " (" + e.size + " bytes, resumed at " + e.offset
                        + ", stream-hash sha256=" + assembled + ")");
                lastStreamDone = e;
                // The per-file receipt is HELD until the cross-check window
                // closes: a HASH-MISMATCH verdict deletes this copy, and no
                // receipt may vouch for a deleted file.
                pendingReceipt = e;
            } else if (Hash.hex(rxDigest.digest()).equals(e.sha)) {
                promote(e);
                Files.deleteIfExists(e.meta);
                ok.add(e.path);
                if (auth != null) recordVerified(auth, e, e.dest);
                rr.filesOk++;
                rr.sessionBytesOk += e.size;
                rr.currentPath = "";
                Wire.writeLine(out, "DONE {\"path\":\"" + MiniJson.esc(e.path) + "\"}");
                // Receiver-side verification against the manifest hash is
                // final (no client cross-check in hashed mode): sign now.
                sendFileReceipt(out, auth, e.path, e.size, e.sha);
                log("received " + e.path + " (" + e.size + " bytes, resumed at " + e.offset + ")");
            } else {
                Files.deleteIfExists(e.part);
                Files.deleteIfExists(e.meta);
                failed.add(e.path);
                rr.filesFailed++;
                rr.sessionBytesFailed += e.size;
                rr.currentPath = "";
                Wire.writeLine(out, "FAIL {\"path\":\"" + MiniJson.esc(e.path)
                        + "\",\"error\":\"sha256 mismatch\"}");
                log("FAILED (sha256 mismatch): " + e.path);
            }
        }
        rr.pendingMismatch = lastStreamDone;
        rr.pendingReceipt = pendingReceipt;
        return rr;
    }

    /**
     * Stream-hash only: the client's cross-check rejected the copy this
     * receiver just assembled (its stream hash differs from the DONE
     * hash). The stored copy cannot be trusted: delete it, mark the
     * files-table row integrity "bad", and move the file from ok to
     * failed for the session (so it also leaves the signed receipt).
     * The content-addressed thumbnail is left alone — other files with
     * identical content may legitimately reference it.
     */
    void applyHashMismatch(Auth auth, Entry e, List<String> ok, List<String> failed) {
        try { Files.deleteIfExists(e.dest); } catch (IOException ignore) { }
        try { Files.deleteIfExists(e.part); } catch (IOException ignore) { }
        try { Files.deleteIfExists(e.meta); } catch (IOException ignore) { }
        if (auth != null) {
            try {
                store.markFileBad(auth.userId, auth.deviceId, e.path);
            } catch (Exception ex) {
                log("mark-bad failed for " + e.path + ": " + ex);
            }
        }
        ok.remove(e.path);
        failed.add(e.path);
        log("HASH-MISMATCH from client for " + e.path
                + " — stored copy deleted, record marked bad, counted failed");
    }

    /** Files-table write for a file whose stored copy is verified (transferred or already present). */
    void recordVerified(Auth auth, Entry e, Path stored) {
        // 缩略图异步化（走查 #5）：记录先落库——缩略图已存在（内容寻址，
        // 同内容复用）就直接带上；不存在则投递后台队列、生成后回填，
        // 传输主链不等它。队列满丢弃，thumb 暂留 null（前端回退图标）。
        String thumb = existingThumb(e.sha);
        try {
            store.upsertFile(auth.userId, auth.deviceId, e.path, e.size, e.mtime, e.sha,
                    System.currentTimeMillis(), "ok", thumb);
        } catch (Exception ex) {
            log("record write failed for " + e.path + ": " + ex);
        }
        if (thumb == null) submitThumbnail(auth, e, stored);
        submitIntel(auth, e, stored);
    }

    /** 已生成过的缩略图文件名（内容寻址 <sha256>.jpg），没有返回 null。 */
    String existingThumb(String sha256) {
        if (sha256 == null) return null;
        Path out = dataDir.resolve("thumbs").resolve(sha256 + ".jpg");
        return Files.isRegularFile(out) ? out.getFileName().toString() : null;
    }

    /** 投递一个后台缩略图任务：生成后回填记录行；队列满直接丢弃。 */
    void submitThumbnail(Auth auth, Entry e, Path stored) {
        try {
            thumbExecutor.execute(() -> {
                try {
                    String thumb = makeThumbnail(stored, e.sha);
                    if (thumb != null) {
                        store.updateFileThumb(auth.userId, auth.deviceId, e.path, thumb);
                    }
                } catch (Exception ex) {
                    log("thumbnail failed for " + e.path + ": " + ex);
                }
            });
        } catch (RejectedExecutionException full) {
            // 队列已满：丢弃这张缩略图（记录行 thumb 保持 null）。
        }
    }

    /** 投递一个照片智能一期分析任务：队列满直接丢弃（补跑兜底）。 */
    void submitIntel(Auth auth, Entry e, Path stored) {
        try {
            intelExecutor.execute(() -> {
                try {
                    FileRow row = store.findFile(auth.userId, auth.deviceId, e.path);
                    if (row != null) runIntelAnalysis(row, stored);
                } catch (Exception ex) {
                    log("photo intel failed for " + e.path + ": " + ex);
                }
            });
        } catch (RejectedExecutionException full) {
            // 队列已满：丢弃，启动补跑会重新扫到这个文件。
        }
    }

    /** 在 nb-intel 线程上执行一次分析并落账（meta 行 + 状态行）。 */
    void runIntelAnalysis(FileRow row, Path stored) {
        PhotoIntel.Outcome o = PhotoIntel.analyze(stored, row.relPath, row.mtime, row.backedAt);
        try {
            if (o.meta != null) {
                store.upsertPhotoMeta(row.id, o.meta.takenAt, o.meta.lat, o.meta.lon,
                        o.meta.city, o.meta.camera, o.meta.width, o.meta.height,
                        o.meta.orientation);
            }
            store.setAnalysisState(row.id, PhotoIntel.STAGE_EXIF, o.status, o.error);
        } catch (Exception ex) {
            log("photo intel store write failed for " + row.relPath + ": " + ex);
        }
        // 二期衔接：同一文件在同一条 nb-intel 线程里 exif 之后串行跑 OCR。
        runOcrStage(row, stored);
        // 三期衔接：OCR 之后再串行跑人脸阶段。
        runFaceStage(row, stored);
    }

    /**
     * 照片智能二期：OCR 阶段（增量路径由 runIntelAnalysis 衔接，存量
     * 由回填线程单独投递）。非图片直接落 skipped；开关（meta 表的
     * intel.ocr.enabled，默认开）关时落 skipped(off)。识别本身在
     * PhotoOcr 里收敛为 OcrOutcome、永不抛；这里的兜底只防 Store
     * 写入异常牵连分析线程。
     */
    void runOcrStage(FileRow row, Path stored) {
        try {
            if (!PhotoIntel.isImagePath(row.relPath)) {
                store.setAnalysisState(row.id, PhotoIntel.STAGE_OCR,
                        PhotoIntel.SKIPPED, "not an image");
                return;
            }
            if (!ocrEnabled()) {
                store.setAnalysisState(row.id, PhotoIntel.STAGE_OCR,
                        PhotoIntel.SKIPPED, "off");
                return;
            }
            Integer orientation = null;
            try {
                PhotoMeta pm = store.getPhotoMetaRo(row.id);
                if (pm != null) orientation = pm.orientation;
            } catch (Exception ignore) {
                // 拿不到方向就按未旋转处理，不阻断识别。
            }
            PhotoOcr.OcrOutcome o = PhotoOcr.recognize(stored, row.relPath, orientation);
            if (PhotoIntel.DONE.equals(o.status)) {
                store.upsertPhotoText(row.id, o.text, o.blocksJson);
            }
            store.setAnalysisState(row.id, PhotoIntel.STAGE_OCR, o.status, o.error);
        } catch (Exception ex) {
            log("photo ocr failed for " + row.relPath + ": " + ex);
            try {
                store.setAnalysisState(row.id, PhotoIntel.STAGE_OCR,
                        PhotoIntel.FAILED, String.valueOf(ex));
            } catch (Exception ignore) { }
        }
    }

    /** OCR 开关：meta 表 intel.ocr.enabled，缺省（未设）为开；"0"/"false" 为关。 */
    boolean ocrEnabled() {
        try {
            String v = store.getMeta("intel.ocr.enabled");
            return v == null || !("0".equals(v.trim())
                    || "false".equalsIgnoreCase(v.trim()));
        } catch (Exception e) {
            return true; // 读不到开关按默认开，别让开关故障关停功能
        }
    }

    /** 人脸开关：meta 表 intel.face.enabled，缺省（未设）为开；口径与 OCR 开关一致。 */
    boolean faceEnabled() {
        try {
            String v = store.getMeta("intel.face.enabled");
            return v == null || !("0".equals(v.trim())
                    || "false".equalsIgnoreCase(v.trim()));
        } catch (Exception e) {
            return true; // 读不到开关按默认开，别让开关故障关停功能
        }
    }

    /**
     * 照片智能三期：人脸阶段（增量路径由 runIntelAnalysis 在 OCR 后
     * 衔接，存量由回填线程单独投递）。非图片直接落 skipped；开关
     * （intel.face.enabled，默认开）关时落 skipped(off)。检测 +
     * 嵌入在 PhotoFace 里收敛为 FaceOutcome；检出的脸先经聚类定
     * person 再落 faces 表（embedding 只存本地、永不下发）。
     */
    void runFaceStage(FileRow row, Path stored) {
        try {
            if (!PhotoIntel.isImagePath(row.relPath)) {
                store.setAnalysisState(row.id, PhotoIntel.STAGE_FACE,
                        PhotoIntel.SKIPPED, "not an image");
                return;
            }
            if (!faceEnabled()) {
                store.setAnalysisState(row.id, PhotoIntel.STAGE_FACE,
                        PhotoIntel.SKIPPED, "off");
                return;
            }
            Integer orientation = null;
            try {
                PhotoMeta pm = store.getPhotoMetaRo(row.id);
                if (pm != null) orientation = pm.orientation;
            } catch (Exception ignore) {
                // 拿不到方向就按未旋转处理，不阻断检测。
            }
            PhotoFace.FaceOutcome o = PhotoFace.analyze(stored, row.relPath, orientation);
            if (PhotoIntel.DONE.equals(o.status) && o.faces != null) {
                // 重跑同一张图先清旧脸再写新脸（单线程串行、无并发写）。
                store.deleteFacesOfFile(row.id);
                for (PhotoFace.DetectedFace df : o.faces) {
                    long personId = assignFacePerson(df.embedding);
                    FaceInsert ins = new FaceInsert();
                    ins.personId = personId;
                    ins.bbox = df.bboxJson();
                    ins.detScore = df.score;
                    ins.embedding = PhotoFace.embeddingBytes(df.embedding);
                    long faceId = store.insertFace(row.id, ins);
                    if (faceId > 0) store.offerPersonCover(personId, faceId, df.score);
                }
            }
            store.setAnalysisState(row.id, PhotoIntel.STAGE_FACE, o.status, o.error);
        } catch (Exception ex) {
            log("photo face failed for " + row.relPath + ": " + ex);
            try {
                store.setAnalysisState(row.id, PhotoIntel.STAGE_FACE,
                        PhotoIntel.FAILED, String.valueOf(ex));
            } catch (Exception ignore) { }
        }
    }

    /**
     * 聚类归组（设计红线：宁可拆组不可错并）：新脸 embedding 与各
     * person 质心算余弦，≥ 阈值（PhotoFace.CLUSTER_THRESHOLD）才
     * 归入最高分的人物，否则新建人物。归入后质心按成员数增量
     * 更新；回填批量与增量走同一条路径逐个归入，不做事后合并。
     */
    long assignFacePerson(float[] embedding) throws Exception {
        synchronized (faceCentroids) {
            ensureFaceCentroids();
            long bestId = -1;
            double best = -1;
            for (Map.Entry<Long, float[]> e : faceCentroids.entrySet()) {
                double s = PhotoFace.cosine(embedding, e.getValue());
                if (s > best) {
                    best = s;
                    bestId = e.getKey();
                }
            }
            if (bestId > 0 && best >= PhotoFace.CLUSTER_THRESHOLD) {
                int n = faceCentroidCounts.getOrDefault(bestId, 1);
                float[] c = faceCentroids.get(bestId);
                double[] sum = new double[PhotoFace.EMB_DIM];
                for (int i = 0; i < PhotoFace.EMB_DIM; i++) {
                    sum[i] = (double) c[i] * n + embedding[i];
                }
                faceCentroids.put(bestId, PhotoFace.normalize(sum));
                faceCentroidCounts.put(bestId, n + 1);
                return bestId;
            }
            long pid = store.createPerson();
            faceCentroids.put(pid, PhotoFace.normalize(embedding.clone()));
            faceCentroidCounts.put(pid, 1);
            return pid;
        }
    }

    /** 质心缓存懒加载：从 faces 表按 person 汇总成员 embedding 求均值质心。 */
    private void ensureFaceCentroids() throws Exception {
        if (faceCentroidsLoaded) return;
        for (Long pid : store.allPersonIds()) {
            List<byte[]> embs = store.personEmbeddings(pid);
            if (embs.isEmpty()) continue;
            double[] sum = new double[PhotoFace.EMB_DIM];
            int n = 0;
            for (byte[] b : embs) {
                float[] v = PhotoFace.bytesToEmbedding(b);
                if (v == null) continue;
                for (int i = 0; i < PhotoFace.EMB_DIM; i++) sum[i] += v[i];
                n++;
            }
            if (n > 0) {
                faceCentroids.put(pid, PhotoFace.normalize(sum));
                faceCentroidCounts.put(pid, n);
            }
        }
        faceCentroidsLoaded = true;
    }

    /** 一键清除人脸数据后调：质心缓存整体作废（下次归组时按空表重建）。 */
    void invalidateFaceClusterCache() {
        synchronized (faceCentroids) {
            faceCentroids.clear();
            faceCentroidCounts.clear();
            faceCentroidsLoaded = false;
        }
    }

    /** 记录行 → 本地副本路径（账号模式布局优先，v1 布局兜底）；不在盘上返回 null。 */
    Path storedPathFor(FileRow row) {
        Path p = safeResolve(targetRoot.resolve("users").resolve(row.userId)
                .resolve("devices").resolve(row.deviceId), row.relPath);
        if (p != null && Files.isRegularFile(p)) return p;
        p = safeResolve(targetRoot.resolve(row.deviceId), row.relPath);
        return p != null && Files.isRegularFile(p) ? p : null;
    }

    private volatile boolean intelBackfillStarted;

    /**
     * 存量回填（设计 §6 的补跑）：serve() 进入监听后启动。每一分钟
     * 扫一批（≤200）尚无 analysis_state(exif) 行的文件投进分析
     * 队列，备份会话进行中让行；扫空即退。副本不在盘上的直接落
     * failed，避免同一批每分钟重扫。顺序按 backed_at 倒序（新
     * 照片先分析完，用户最常看的部分先受益）。
     */
    void startIntelBackfill() {
        if (intelBackfillStarted) return;
        intelBackfillStarted = true;
        Thread t = new Thread(() -> {
            long submittedTotal = 0;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException ie) {
                    return;
                }
                try {
                    if (store == null) continue;
                    if (!activeBackupDirs.isEmpty()) continue; // 会话进行中让行
                    List<FileRow> batch = store.listFilesMissingIntel(200);
                    if (batch.isEmpty()) {
                        // 二期补跑：exif 扫空后接着补 OCR——exif 已 done
                        // 但尚无 ocr 状态行的图片（口径见
                        // listFilesMissingOcr），纪律与 exif 批一致。
                        List<FileRow> ocrBatch = store.listFilesMissingOcr(200);
                        if (ocrBatch.isEmpty()) {
                            // 三期补跑：OCR 扫空后再补人脸——exif 已 done
                            // 但尚无 face 状态行的图片（口径见
                            // listFilesMissingFace），纪律一致；投递时
                            // runFaceStage 只跑人脸阶段。
                            List<FileRow> faceBatch = store.listFilesMissingFace(200);
                            if (faceBatch.isEmpty()) {
                                if (submittedTotal > 0) {
                                    log("photo intel backfill complete: " + submittedTotal + " files submitted");
                                }
                                return;
                            }
                            int faceSubmitted = 0;
                            for (FileRow row : faceBatch) {
                                Path stored = storedPathFor(row);
                                if (stored == null) {
                                    store.setAnalysisState(row.id, PhotoIntel.STAGE_FACE,
                                            PhotoIntel.FAILED, "stored file missing");
                                    continue;
                                }
                                try {
                                    intelExecutor.execute(() -> runFaceStage(row, stored));
                                    faceSubmitted++;
                                } catch (RejectedExecutionException full) {
                                    break; // 队列满：剩余的下一分钟再扫
                                }
                            }
                            submittedTotal += faceSubmitted;
                            log("photo intel backfill (face): submitted " + faceSubmitted
                                    + ", remaining " + store.countFilesMissingFace());
                            continue;
                        }
                        int ocrSubmitted = 0;
                        for (FileRow row : ocrBatch) {
                            Path stored = storedPathFor(row);
                            if (stored == null) {
                                store.setAnalysisState(row.id, PhotoIntel.STAGE_OCR,
                                        PhotoIntel.FAILED, "stored file missing");
                                continue;
                            }
                            try {
                                intelExecutor.execute(() -> runOcrStage(row, stored));
                                ocrSubmitted++;
                            } catch (RejectedExecutionException full) {
                                break; // 队列满：剩余的下一分钟再扫
                            }
                        }
                        submittedTotal += ocrSubmitted;
                        log("photo intel backfill (ocr): submitted " + ocrSubmitted
                                + ", remaining " + store.countFilesMissingOcr());
                        continue;
                    }
                    int submitted = 0;
                    for (FileRow row : batch) {
                        Path stored = storedPathFor(row);
                        if (stored == null) {
                            store.setAnalysisState(row.id, PhotoIntel.STAGE_EXIF,
                                    PhotoIntel.FAILED, "stored file missing");
                            continue;
                        }
                        try {
                            intelExecutor.execute(() -> runIntelAnalysis(row, stored));
                            submitted++;
                        } catch (RejectedExecutionException full) {
                            break; // 队列满：剩余的下一分钟再扫
                        }
                    }
                    submittedTotal += submitted;
                    log("photo intel backfill: submitted " + submitted
                            + ", remaining " + store.countFilesMissingIntel());
                } catch (Exception ex) {
                    log("photo intel backfill error: " + ex);
                }
            }
        }, "nb-intel-backfill");
        t.setDaemon(true);
        t.start();
    }

    /** The signed completion receipt document (exact string that gets signed). */
    String buildSignedReceipt(Auth auth, List<Entry> manifest, List<String> okPaths) {
        Map<String, Entry> byPath = new HashMap<>();
        for (Entry e : manifest) byPath.put(e.path, e);
        StringBuilder b = new StringBuilder();
        b.append("{\"user_id\":\"").append(MiniJson.esc(auth.userId))
         .append("\",\"device_id\":\"").append(MiniJson.esc(auth.deviceId))
         .append("\",\"ts\":").append(System.currentTimeMillis())
         .append(",\"files\":[");
        boolean first = true;
        for (String p : okPaths) {
            Entry e = byPath.get(p);
            if (e == null) continue;
            if (!first) b.append(',');
            first = false;
            b.append("{\"path\":\"").append(MiniJson.esc(e.path))
             .append("\",\"size\":").append(e.size)
             .append(",\"sha256\":\"").append(e.sha).append("\"}");
        }
        return b.append("]}").toString();
    }

    /**
     * Per-file receipts (2026-10-31, replacing session-only issuance as the
     * primary evidence): the same signed document shape as the session
     * receipt, narrowed to ONE file, emitted the moment that file's backup
     * is beyond dispute — a transfer whose hash verified (DONE), a skip
     * whose files-table record matched, or a leftover .part this receiver
     * just verified. A session that dies mid-way therefore still leaves
     * phone-side proof for every file it completed, which is what the
     * §6.4 free-up-space gate consumes; the BYE session receipt is still
     * sent as well (whole-session summary, older clients' semantics).
     * Stream-hash transfers are the one exception: their receipt is held
     * until the client's HASH-MISMATCH cross-check window closes, because
     * a mismatch deletes the stored copy.
     */
    String buildFileReceiptDoc(Auth auth, String path, long size, String sha256) {
        return "{\"user_id\":\"" + MiniJson.esc(auth.userId)
                + "\",\"device_id\":\"" + MiniJson.esc(auth.deviceId)
                + "\",\"ts\":" + System.currentTimeMillis()
                + ",\"files\":[{\"path\":\"" + MiniJson.esc(path)
                + "\",\"size\":" + size
                + ",\"sha256\":\"" + sha256 + "\"}]}";
    }

    /** Emit one per-file signed RECEIPT line. No-op for v1 (auth == null). */
    void sendFileReceipt(OutputStream out, Auth auth, String path, long size, String sha256) {
        if (auth == null || path == null || sha256 == null) return;
        try {
            String doc = buildFileReceiptDoc(auth, path, size, sha256);
            Wire.writeLine(out, "RECEIPT {\"signed\":{\"receipt\":\"" + MiniJson.esc(doc)
                    + "\",\"signature\":\"" + sign(doc)
                    + "\",\"pubkey\":\"" + pubkeyB64() + "\"}}");
        } catch (Exception ex) {
            // Evidence, not payload: never let a receipt failure break the
            // transfer; the session receipt can still cover this file.
            log("per-file receipt send failed for " + path + ": " + ex);
        }
    }

    /** Flush a held per-file receipt (null-safe; used when a window closes). */
    void flushFileReceipt(OutputStream out, Auth auth, Entry e) {
        if (e != null) sendFileReceipt(out, auth, e.path, e.size, e.sha);
    }

    /** True = meta matches manifest, False = stale, null = no meta (v1 leftovers). */
    Boolean partMetaMatches(Entry e) {
        if (!Files.isRegularFile(e.meta)) return null;
        try {
            String json = Files.readString(e.meta, StandardCharsets.UTF_8);
            return MiniJson.num(json, "size", -1) == e.size
                    && MiniJson.num(json, "mtime", -1) == e.mtime;
        } catch (IOException ex) {
            return null;
        }
    }

    void writePartMeta(Entry e) {
        try {
            Files.writeString(e.meta, "{\"size\":" + e.size + ",\"mtime\":" + e.mtime + "}",
                    StandardCharsets.UTF_8);
        } catch (IOException ignore) { }
    }

    // ------------------------------------------------------------------ file service (mode=fs)

    void handleFs(InputStream in, OutputStream out, Auth auth) throws Exception {
        Path deviceDir = targetRoot.resolve("users").resolve(auth.userId)
                .resolve("devices").resolve(auth.deviceId);
        String line;
        while ((line = Wire.readLine(in)) != null) {
            String op = MiniJson.str(line, "op");
            if (op == null) {
                Wire.writeLine(out, "{\"ok\":false,\"error\":\"missing op\"}");
                continue;
            }
            switch (op) {
                case "LIST": {
                    List<FileRow> rows = store.listFiles(auth.userId, auth.deviceId);
                    StringBuilder b = new StringBuilder("{\"ok\":true,\"files\":[");
                    boolean first = true;
                    for (FileRow f : rows) {
                        if (!first) b.append(',');
                        first = false;
                        b.append("{\"path\":\"").append(MiniJson.esc(f.relPath))
                         .append("\",\"size\":").append(f.size)
                         .append(",\"sha256\":\"").append(f.sha256)
                         .append("\",\"backed_at\":").append(f.backedAt)
                         .append(",\"integrity\":\"").append(f.integrity)
                         .append("\",\"thumb\":").append(f.thumb != null).append('}');
                    }
                    Wire.writeLine(out, b.append("]}").toString());
                    break;
                }
                case "READ": {
                    String path = MiniJson.str(line, "path");
                    long offset = MiniJson.num(line, "offset", 0);
                    long len = MiniJson.num(line, "len", 0);
                    FileRow row = path == null ? null : store.findFile(auth.userId, auth.deviceId, path);
                    Path file = row == null ? null : safeResolve(deviceDir, path);
                    if (row == null || file == null || !Files.isRegularFile(file)) {
                        Wire.writeLine(out, "{\"ok\":false,\"error\":\"not found\"}");
                        break;
                    }
                    len = Math.max(0, Math.min(len, MAX_READ_CHUNK));
                    long avail = Math.max(0, Files.size(file) - Math.max(0, offset));
                    int n = (int) Math.min(len, avail);
                    byte[] buf = new byte[n];
                    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
                        // 一次定位（走查 #17）：在线播放 seek 时不再从
                        // 文件头一路 skip 到 offset。
                        ch.position(Math.max(0, offset));
                        ByteBuffer bb = ByteBuffer.wrap(buf);
                        while (bb.hasRemaining()) {
                            if (ch.read(bb) == -1) break;
                        }
                        if (bb.position() < n) buf = Arrays.copyOf(buf, bb.position());
                    }
                    Wire.writeLine(out, "{\"ok\":true,\"path\":\"" + MiniJson.esc(path)
                            + "\",\"offset\":" + offset + ",\"len\":" + buf.length
                            + ",\"data\":\"" + Base64.getEncoder().encodeToString(buf) + "\"}");
                    break;
                }
                case "THUMB": {
                    String path = MiniJson.str(line, "path");
                    FileRow row = path == null ? null : store.findFile(auth.userId, auth.deviceId, path);
                    String b64 = null;
                    if (row != null && row.thumb != null) {
                        Path t = dataDir.resolve("thumbs").resolve(row.thumb);
                        if (Files.isRegularFile(t)) {
                            b64 = Base64.getEncoder().encodeToString(Files.readAllBytes(t));
                        }
                    }
                    Wire.writeLine(out, "{\"ok\":true,\"thumb\":"
                            + (b64 == null ? "null" : "\"" + b64 + "\"") + "}");
                    break;
                }
                case "INTEL": {
                    // 照片智能一期（设计 §5.2）：单文件拍摄元数据摘要。
                    // 定位与取数复用控制 API /records/{id}/intel 的同一条
                    // Store 读路径——findFile 按会话 (user, device, path)
                    // 定位 files 行（与 READ/THUMB 同口径），getPhotoMetaRo
                    // 按 file_id 取 photo_meta，不另写 SQL。
                    // 无行 / 无 meta / 文件不属于本会话用户，一律回
                    // no_meta：不区分「不存在」与「不属于你」，不泄露。
                    // 异常只回错误行，不断会话。
                    String path = MiniJson.str(line, "path");
                    String resp;
                    try {
                        FileRow row = path == null ? null
                                : store.findFile(auth.userId, auth.deviceId, path);
                        PhotoMeta pm = row == null ? null : store.getPhotoMetaRo(row.id);
                        if (pm == null) {
                            resp = "{\"ok\":false,\"error\":\"no_meta\"}";
                        } else {
                            StringBuilder b = new StringBuilder("{\"ok\":true");
                            b.append(",\"taken_at\":")
                             .append(pm.takenAt == null ? "null" : String.valueOf(pm.takenAt));
                            b.append(",\"lat\":")
                             .append(pm.lat == null ? "null" : pm.lat.toString());
                            b.append(",\"lon\":")
                             .append(pm.lon == null ? "null" : pm.lon.toString());
                            b.append(",\"city\":");
                            if (pm.city == null) b.append("null");
                            else b.append('\"').append(MiniJson.esc(pm.city)).append('\"');
                            b.append(",\"camera\":");
                            if (pm.camera == null) b.append("null");
                            else b.append('\"').append(MiniJson.esc(pm.camera)).append('\"');
                            resp = b.append('}').toString();
                        }
                    } catch (Exception ex) {
                        resp = "{\"ok\":false,\"error\":\"internal error\"}";
                    }
                    Wire.writeLine(out, resp);
                    break;
                }
                case "PERSONS": {
                    // 照片智能三期：人物列表（精简版）。作用域与 LIST
                    // 完全同一口径——按会话 (user, device) 取数：只统计
                    // 本设备文件上的人脸，封面也取作用域内 det_score
                    // 最高的脸，保证 cover_path 手机能经 THUMB 取到
                    // （人物实体本身是账号级的，跨设备聚合走控制 API）。
                    // cover_bbox 是 faces.bbox 原样 JSON（原图坐标），
                    // cover_width/height 给手机换算裁切比例用。异常只
                    // 回错误行，不断会话（与 INTEL 同纪律）。
                    String resp;
                    try {
                        List<PersonRow> persons = store.listPersonsRo(
                                auth.userId, auth.deviceId);
                        StringBuilder b = new StringBuilder("{\"ok\":true,\"persons\":[");
                        boolean firstP = true;
                        for (PersonRow p : persons) {
                            if (!firstP) b.append(',');
                            firstP = false;
                            b.append("{\"id\":").append(p.id).append(",\"name\":");
                            if (p.name == null) b.append("null");
                            else b.append('\"').append(MiniJson.esc(p.name)).append('\"');
                            b.append(",\"count\":").append(p.count);
                            b.append(",\"cover_path\":");
                            if (p.coverPath == null) b.append("null");
                            else b.append('\"').append(MiniJson.esc(p.coverPath)).append('\"');
                            b.append(",\"cover_bbox\":")
                             .append(p.coverBbox == null ? "null" : p.coverBbox);
                            b.append(",\"cover_width\":")
                             .append(p.coverWidth == null ? "null"
                                     : String.valueOf(p.coverWidth));
                            b.append(",\"cover_height\":")
                             .append(p.coverHeight == null ? "null"
                                     : String.valueOf(p.coverHeight));
                            b.append('}');
                        }
                        resp = b.append("]}").toString();
                    } catch (Exception ex) {
                        resp = "{\"ok\":false,\"error\":\"internal error\"}";
                    }
                    Wire.writeLine(out, resp);
                    break;
                }
                case "PERSON_PHOTOS": {
                    // 三期：某人物在本 (user, device) 作用域内的照片
                    // 路径列表（与 PERSONS 同口径），备份时间倒序。
                    String resp;
                    long pid = MiniJson.num(line, "person_id", -1);
                    if (pid < 0) {
                        resp = "{\"ok\":false,\"error\":\"missing person_id\"}";
                    } else {
                        try {
                            List<String> paths = store.listPersonPathsFs(
                                    auth.userId, auth.deviceId, pid);
                            StringBuilder b = new StringBuilder("{\"ok\":true,\"paths\":[");
                            boolean firstP = true;
                            for (String p : paths) {
                                if (!firstP) b.append(',');
                                firstP = false;
                                b.append('\"').append(MiniJson.esc(p)).append('\"');
                            }
                            resp = b.append("]}").toString();
                        } catch (Exception ex) {
                            resp = "{\"ok\":false,\"error\":\"internal error\"}";
                        }
                    }
                    Wire.writeLine(out, resp);
                    break;
                }
                case "SEARCH": {
                    // 手机搜电脑记录：文字（文件名 ∪ 图中文字）、类型、
                    // 地点（城市精确 / 有定位 / 无定位）筛选；作用域与
                    // LIST/PERSONS 同为会话 (user, device)。检索复用
                    // Store 内 /gallery/search 同一套文字检索（device
                    // 作用域变体），见 Store.searchFilesFsRo。异常只回
                    // 错误行，不断会话（与 INTEL/PERSONS 同纪律）。
                    String resp;
                    try {
                        String q = MiniJson.str(line, "q");
                        String kind = MiniJson.str(line, "kind");
                        String city = MiniJson.str(line, "city");
                        int loc = (int) MiniJson.num(line, "loc", 0);
                        int limit = (int) MiniJson.num(line, "limit", 50);
                        limit = Math.max(1, Math.min(limit, 200));
                        Store.FsSearchResult r = store.searchFilesFsRo(
                                auth.userId, auth.deviceId, q, kind, city, loc, limit);
                        StringBuilder b = new StringBuilder("{\"ok\":true,\"total\":")
                                .append(r.total).append(",\"results\":[");
                        boolean firstH = true;
                        for (Store.FsSearchHit h : r.hits) {
                            if (!firstH) b.append(',');
                            firstH = false;
                            b.append("{\"path\":\"").append(MiniJson.esc(h.relPath))
                             .append("\",\"kind\":\"").append(MiniJson.esc(h.kind))
                             .append("\",\"taken_at\":")
                             .append(h.takenAt == null ? "null" : String.valueOf(h.takenAt))
                             .append(",\"city\":");
                            if (h.city == null) b.append("null");
                            else b.append('\"').append(MiniJson.esc(h.city)).append('\"');
                            b.append(",\"snippet\":");
                            if (h.snippet == null) b.append("null");
                            else b.append('\"').append(MiniJson.esc(h.snippet)).append('\"');
                            b.append('}');
                        }
                        b.append("],\"cities\":[");
                        boolean firstC = true;
                        for (Store.FsCityCount cc : r.cities) {
                            if (!firstC) b.append(',');
                            firstC = false;
                            b.append("{\"city\":\"").append(MiniJson.esc(cc.city))
                             .append("\",\"count\":").append(cc.count).append('}');
                        }
                        resp = b.append("]}").toString();
                    } catch (Exception ex) {
                        resp = "{\"ok\":false,\"error\":\"internal error\"}";
                    }
                    Wire.writeLine(out, resp);
                    break;
                }
                default:
                    Wire.writeLine(out, "{\"ok\":false,\"error\":\"unknown op\"}");
            }
        }
        log("fs session end: user=" + auth.userId + " device=" + auth.deviceId);
    }

    // ------------------------------------------------------------------ thumbnails (§7.1)

    /** Returns the thumbnail file name under dataDir/thumbs, or null. Never throws fatally. */
    String makeThumbnail(Path stored, String sha256) throws IOException {
        Path thumbsDir = dataDir.resolve("thumbs");
        Files.createDirectories(thumbsDir);
        Path out = thumbsDir.resolve(sha256 + ".jpg");
        if (Files.isRegularFile(out)) return out.getFileName().toString();
        String name = stored.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        // Generate into a unique temp file, then rename into place: with
        // concurrent sessions, two devices can ingest identical content
        // (same sha → same thumb path) at the same time. Temp + rename
        // means writers never interleave into one file, and fs THUMB
        // readers only ever see a complete thumbnail.
        Path tmp = Files.createTempFile(thumbsDir, "thumb-", ".jpg");
        try {
            boolean ok = false;
            if (ext.equals("jpg") || ext.equals("jpeg") || ext.equals("png")
                    || ext.equals("gif") || ext.equals("bmp")) {
                ok = thumbViaImageIO(stored, tmp);
            } else if (ext.equals("heic") || ext.equals("heif")) {
                // HEIC 静帧走 ffmpeg 原生 HEVC 解码（8.0.1 已实测可直接解
                // hvc1 出 320px JPEG）；三平台统一用随包捆绑的 ffmpeg，
                // 不再依赖目标机装 ImageMagick。失败回退图标，与其它
                // 分支的失败语义一致。
                if (ffmpegPresent) {
                    ok = runTool(Arrays.asList("ffmpeg", "-y", "-i", stored.toString(),
                            "-frames:v", "1", "-vf", "scale=" + THUMB_EDGE + ":-1",
                            tmp.toString()), 60);
                }
            } else if (ext.equals("mp4") || ext.equals("mov") || ext.equals("mkv")
                    || ext.equals("avi") || ext.equals("webm") || ext.equals("3gp") || ext.equals("m4v")) {
                if (ffmpegPresent) {
                    ok = runTool(Arrays.asList("ffmpeg", "-y", "-ss", "1", "-i", stored.toString(),
                            "-frames:v", "1", "-vf", "scale=" + THUMB_EDGE + ":-2",
                            tmp.toString()), 60);
                }
            }
            if (ok && Files.isRegularFile(tmp) && Files.size(tmp) > 0) {
                try {
                    Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
                }
                return out.getFileName().toString();
            }
            return null;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    boolean thumbViaImageIO(Path src, Path out) {
        try {
            BufferedImage img = ImageIO.read(src.toFile());
            if (img == null) return false;
            int w = img.getWidth(), h = img.getHeight();
            double scale = Math.min(1.0, (double) THUMB_EDGE / Math.max(w, h));
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));
            BufferedImage scaled = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, nw, nh, null);
            g.dispose();
            return ImageIO.write(scaled, "jpg", out.toFile());
        } catch (Exception e) {
            return false;
        }
    }

    static boolean runTool(List<String> cmd, int timeoutSec) {
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ shared helpers

    void promote(Entry e) throws IOException {
        // 落盘保证（走查 #3）：回执是手机删原件的门禁凭证，签发前文件必须
        // 真正落盘、不能只活在页缓存里。promote 前把 .part 的内容+元数据
        // force 刷盘，改名并还原 mtime 后再把所在目录项 force 一次——
        // 断电/崩溃后已签回执的文件依然完整在盘。全仓仅此一处 fsync。
        try (FileChannel ch = FileChannel.open(e.part, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
        try {
            Files.move(e.part, e.dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(e.part, e.dest, StandardCopyOption.REPLACE_EXISTING);
        }
        if (e.mtime > 0) {
            Files.setLastModifiedTime(e.dest, java.nio.file.attribute.FileTime.fromMillis(e.mtime));
        }
        Path dir = e.dest.toAbsolutePath().getParent();
        if (dir != null) {
            try (FileChannel dch = FileChannel.open(dir, StandardOpenOption.READ)) {
                dch.force(true);
            } catch (Exception ignore) {
                // 个别文件系统不允许 force 目录：文件本体已 force，
                // 目录项刷盘尽力而为即可。
            }
        }
    }

    static void copyN(InputStream in, OutputStream out, long n) throws IOException {
        copyN(in, out, n, null);
    }

    /** Same as copyN but reports progress every PROGRESS_STEP bytes via the callback. */
    static final long PROGRESS_STEP = 256L * 1024;
    static void copyN(InputStream in, OutputStream out, long n,
                      java.util.function.LongConsumer onProgress) throws IOException {
        copyN(in, out, n, onProgress, null);
    }

    /** copyN 进阶版：字节流经时同步喂给 digest（接收端边收边算用）。 */
    static void copyN(InputStream in, OutputStream out, long n,
                      java.util.function.LongConsumer onProgress,
                      MessageDigest digest) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = n, done = 0, nextReport = PROGRESS_STEP;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r == -1) throw new EOFException("stream ended with " + left + " bytes missing");
            out.write(buf, 0, r);
            if (digest != null) digest.update(buf, 0, r);
            left -= r;
            done += r;
            if (onProgress != null) {
                while (done >= nextReport) {
                    onProgress.accept(done);
                    nextReport += PROGRESS_STEP;
                }
            }
        }
    }

    static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() == -1) throw new EOFException("file shorter than offset");
                skipped = 1;
            }
            left -= skipped;
        }
    }

    static Path safeResolve(Path base, String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.startsWith("\\")) return null;
        Path p = base;
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) return null;
            p = p.resolve(seg);
        }
        Path norm = p.normalize();
        return norm.startsWith(base.normalize()) ? norm : null;
    }

    static String sanitizeDevice(String d) {
        StringBuilder b = new StringBuilder();
        for (char c : d.toCharArray()) {
            b.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.' ? c : '_');
        }
        String s = b.toString();
        return (s.isEmpty() || s.equals(".") || s.equals("..")) ? "unknown" : s;
    }

    static String receiptJson(List<String> ok, List<String> skipped, List<String> failed) {
        return "{\"ok\":" + arr(ok) + ",\"skipped\":" + arr(skipped) + ",\"failed\":" + arr(failed) + "}";
    }

    static String arr(List<String> items) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) b.append(',');
            b.append('"').append(MiniJson.esc(items.get(i))).append('"');
        }
        return b.append(']').toString();
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static byte[] hexToBytes(String hex) {
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    static int parseInt(String s, int dflt) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return dflt; }
    }

    // In-memory log ring for the control API's GET /logs (the Tauri shell).
    static final int LOG_RING_MAX = 400;
    static final ArrayDeque<String> LOG_RING = new ArrayDeque<>();

    static void log(String m) {
        String line = "[" + LocalTime.now().withNano(0) + "] " + m;
        System.out.println(line);
        synchronized (LOG_RING) {
            LOG_RING.addLast(line);
            while (LOG_RING.size() > LOG_RING_MAX) LOG_RING.removeFirst();
        }
    }

    static List<String> logTail(int n) {
        synchronized (LOG_RING) {
            List<String> all = new ArrayList<>(LOG_RING);
            return new ArrayList<>(all.subList(Math.max(0, all.size() - n), all.size()));
        }
    }

    static final class Entry {
        String path; long size; long mtime; String sha;
        long offset; Path dest; Path part; Path meta;
        /** Stream-hash entry: batch round + empty manifest sha (set at decide time). */
        boolean stream;
    }

    static final class DeviceRow {
        String id, userId, name, kind, tokenHash, pcPubkey;
        boolean approved, revoked;
    }

    static final class FileRow {
        long id; String userId, deviceId, relPath, sha256, integrity, thumb;
        long size, backedAt;
        /** Source mtime recorded at ingest (stream-hash skip decisions key on size+mtime). */
        long mtime;
    }

    /** 照片智能一期结果行（photo_meta 表；字段语义见 PhotoIntel）。 */
    static final class PhotoMeta {
        long fileId;
        Long takenAt;
        Double lat, lon;
        String city, camera;
        Integer width, height, orientation;
    }

    /** 三期：一行人脸（faces 表的写入载体）。 */
    static final class FaceInsert {
        long personId;
        String bbox;
        double detScore;
        byte[] embedding;
    }

    /**
     * 三期：人物聚合行（列表接口的形状）。cover* 来自封面脸：
     * 账号口径取 persons.cover_face_id 指向的脸，fs 口径取作用域
     * 内 det_score 最高的脸（见 Store.personsList）。count 是该
     * 人物在作用域内的脸数（设计 §5 示例口径）。
     */
    static final class PersonRow {
        long id;
        String name;
        int hidden;
        int count;
        Long coverFaceId;
        Long coverFileId;
        String coverPath;
        String coverBbox;
        Integer coverWidth, coverHeight;
    }

    // ------------------------------------------------------------------ SQLite store

    /**
     * The record store — and the process-wide database thread-safety
     * scheme: ONE Store instance holds ONE JDBC Connection, and EVERY
     * method is synchronized on the Store monitor, so all database access
     * is serialized no matter which thread calls (session worker threads,
     * the account-sync thread, control-API threads, one-shot commands in
     * this process). A bare JDBC Connection is NOT thread-safe; the
     * monitor is what makes sharing this one safe. WAL + busy_timeout
     * additionally cover short-lived EXTERNAL processes (--seed, --verify,
     * --devices/--approve CLI runs) opening the same file while the
     * server is up.
     *
     * Read separation (走查 #6): the control API's read-only queries
     * (the ...Ro methods: /status storage, /devices, /sessions,
     * /records) run on a SECOND, read-only connection guarded by its
     * own lock. WAL gives it snapshot reads that neither block nor are
     * blocked by the writer, so the desktop UI stays responsive while
     * a backup is ingesting. The read-only connection never writes; if
     * it cannot be opened (exotic filesystem), the ...Ro methods fall
     * back to the monitored write connection. Rules for future code:
     * never touch {@code db} outside a synchronized Store method; never
     * touch {@code roDb} outside {@code roLock}; keep statements short
     * (a lock is held for the duration of each call — no network or
     * disk I/O inside Store).
     */
    static final class Store {
        private final Connection db;
        /** WAL 只读连接（控制 API 只读查询专用）；打开失败为 null，...Ro 方法回退主连接。 */
        private final Connection roDb;
        private final Object roLock = new Object();
        /** photo_text 的 FTS5 索引是否建成（构造时建虚表实测，失败为 false，搜索回退 LIKE）。 */
        private boolean photoTextFts;

        Store(Path file) throws Exception {
            Class.forName("org.sqlite.JDBC");
            db = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
            try (Statement st = db.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000");
                try {
                    st.execute("PRAGMA journal_mode = WAL");
                } catch (SQLException ignore) {
                    // Keep the default journal mode if WAL is unavailable
                    // (e.g. exotic filesystem); correctness does not depend
                    // on it — the Store monitor is the in-process scheme.
                }
                st.execute("CREATE TABLE IF NOT EXISTS users ("
                        + "id TEXT PRIMARY KEY, created_at INTEGER NOT NULL DEFAULT 0)");
                st.execute("CREATE TABLE IF NOT EXISTS devices ("
                        + "id TEXT PRIMARY KEY, user_id TEXT NOT NULL, name TEXT, kind TEXT, "
                        + "token_hash TEXT NOT NULL, pc_pubkey TEXT, "
                        + "approved INTEGER NOT NULL DEFAULT 0, revoked INTEGER NOT NULL DEFAULT 0)");
                st.execute("CREATE TABLE IF NOT EXISTS licenses ("
                        + "user_id TEXT PRIMARY KEY, expires_at INTEGER NOT NULL, "
                        + "max_phones INTEGER NOT NULL DEFAULT 2, max_pcs INTEGER NOT NULL DEFAULT 1)");
                st.execute("CREATE TABLE IF NOT EXISTS files ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, user_id TEXT NOT NULL, "
                        + "device_id TEXT NOT NULL, rel_path TEXT NOT NULL, size INTEGER NOT NULL, "
                        + "sha256 TEXT NOT NULL, backed_at INTEGER NOT NULL, "
                        + "integrity TEXT NOT NULL DEFAULT 'ok', thumb TEXT, "
                        + "mtime INTEGER NOT NULL DEFAULT 0, "
                        + "UNIQUE(user_id, device_id, rel_path))");
                // Migration for pre-stream-hash databases: files.mtime did
                // not exist before. Rows written earlier keep mtime = 0,
                // which simply never matches a real source mtime — a
                // stream-hash session re-receives such a file once and the
                // row is then complete. Safe, no backfill attempted.
                boolean hasMtime = false;
                try (ResultSet cols = db.getMetaData().getColumns(null, null, "files", "mtime")) {
                    hasMtime = cols.next();
                }
                if (!hasMtime) {
                    st.execute("ALTER TABLE files ADD COLUMN mtime INTEGER NOT NULL DEFAULT 0");
                }
                st.execute("CREATE TABLE IF NOT EXISTS sessions ("
                        + "ts INTEGER NOT NULL, device_id TEXT NOT NULL, files_ok INTEGER NOT NULL, "
                        + "bytes INTEGER NOT NULL, result TEXT NOT NULL)");
                st.execute("CREATE TABLE IF NOT EXISTS meta ("
                        + "k TEXT PRIMARY KEY, v TEXT)");
                // 照片智能一期（设计 §2）：不动 files 主表，新表以
                // file_id 关联。photo_meta 存 EXIF 提取结果（city 是
                // 离线就近匹配的市级标签）；analysis_state 记每阶段
                // 状态，本轮只用 stage='exif'。
                st.execute("CREATE TABLE IF NOT EXISTS photo_meta ("
                        + "file_id INTEGER PRIMARY KEY, taken_at INTEGER, "
                        + "lat REAL, lon REAL, city TEXT, camera TEXT, "
                        + "width INTEGER, height INTEGER, orientation INTEGER)");
                st.execute("CREATE TABLE IF NOT EXISTS analysis_state ("
                        + "file_id INTEGER NOT NULL, stage TEXT NOT NULL, "
                        + "status TEXT NOT NULL, error TEXT, "
                        + "updated_at INTEGER NOT NULL, "
                        + "PRIMARY KEY (file_id, stage))");
                // 照片智能二期（设计 §2）：图中文字全文 + FTS5 索引。
                // photo_text_fts 是外部内容表（content=photo_text、
                // content_rowid=file_id），三条触发器负责与 photo_text
                // 同步增删改；tokenize=trigram 让中文子串可查
                // （unicode61 会把整段中文当一个 token，按词搜不到）。
                // 建虚表失败（个别平台 SQLite 未编入 FTS5）不致命：
                // photoTextFts=false，搜索回退 LIKE（见 searchPhotoText）。
                st.execute("CREATE TABLE IF NOT EXISTS photo_text ("
                        + "file_id INTEGER PRIMARY KEY, text TEXT, "
                        + "blocks TEXT, updated_at INTEGER NOT NULL)");
                try {
                    st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS photo_text_fts "
                            + "USING fts5(text, content='photo_text', "
                            + "content_rowid='file_id', tokenize='trigram')");
                    st.execute("CREATE TRIGGER IF NOT EXISTS photo_text_ai "
                            + "AFTER INSERT ON photo_text BEGIN "
                            + "INSERT INTO photo_text_fts(rowid, text) "
                            + "VALUES (new.file_id, new.text); END");
                    st.execute("CREATE TRIGGER IF NOT EXISTS photo_text_ad "
                            + "AFTER DELETE ON photo_text BEGIN "
                            + "INSERT INTO photo_text_fts(photo_text_fts, rowid, text) "
                            + "VALUES ('delete', old.file_id, old.text); END");
                    st.execute("CREATE TRIGGER IF NOT EXISTS photo_text_au "
                            + "AFTER UPDATE ON photo_text BEGIN "
                            + "INSERT INTO photo_text_fts(photo_text_fts, rowid, text) "
                            + "VALUES ('delete', old.file_id, old.text); "
                            + "INSERT INTO photo_text_fts(rowid, text) "
                            + "VALUES (new.file_id, new.text); END");
                    photoTextFts = true;
                } catch (SQLException ftsFail) {
                    photoTextFts = false;
                    log("photo text: FTS5 unavailable, search falls back to LIKE: "
                            + ftsFail.getMessage());
                }
                // ---- 照片智能三期：人脸与人物（docs/photo-intelligence-
                // design.md §2）。embedding 是 512×float32 的 BLOB，
                // 只存 PC 本地记录库、绝不经任何接口下发；bbox 是
                // 转正后原图坐标的 JSON {x,y,w,h}（像素）。
                st.execute("CREATE TABLE IF NOT EXISTS faces (id INTEGER PRIMARY KEY, "
                        + "file_id INTEGER, person_id INTEGER, bbox TEXT, "
                        + "det_score REAL, embedding BLOB, created_at INTEGER)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_faces_file ON faces(file_id)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_faces_person "
                        + "ON faces(person_id)");
                st.execute("CREATE TABLE IF NOT EXISTS persons (id INTEGER PRIMARY KEY, "
                        + "name TEXT, cover_face_id INTEGER, "
                        + "hidden INTEGER DEFAULT 0, created_at INTEGER)");
            }
            // 只读连接在建表后打开（只读模式要求库文件已存在）；打开
            // 失败不致命，...Ro 只读方法会回退到主连接（监视器方案）。
            Connection ro = null;
            try {
                org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig();
                cfg.setReadOnly(true);
                cfg.setBusyTimeout(5000);
                ro = DriverManager.getConnection(
                        "jdbc:sqlite:" + file.toAbsolutePath(), cfg.toProperties());
            } catch (Exception ignore) {
                ro = null;
            }
            roDb = ro;
        }

        // ---- M4c account-mode sync support ----

        synchronized String getMeta(String k) throws SQLException {
            return getMeta(db, k);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        String getMetaRo(String k) throws SQLException {
            if (roDb == null) return getMeta(k);
            synchronized (roLock) { return getMeta(roDb, k); }
        }

        private String getMeta(Connection c, String k) throws SQLException {
            try (PreparedStatement q = c.prepareStatement("SELECT v FROM meta WHERE k = ?")) {
                q.setString(1, k);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        }

        synchronized void setMeta(String k, String v) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO meta(k, v) VALUES(?, ?) "
                            + "ON CONFLICT(k) DO UPDATE SET v = excluded.v")) {
                q.setString(1, k);
                q.setString(2, v);
                q.executeUpdate();
            }
        }

        /**
         * Upsert a device row from the account service's view. A null
         * tokenHash keeps the locally stored hash (the service API never
         * returns stored hashes; hashes are learned at validate time).
         */
        synchronized void syncDevice(String userId, String deviceId, String name, String kind,
                                     boolean approved, boolean revoked,
                                     String tokenHashOrNull) throws SQLException {
            // token_hash is NOT NULL in the local schema: an unknown hash is
            // stored as "" (authenticate treats "" as "not learned yet"), and
            // an upsert with an unknown hash never clobbers a learned one.
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO devices(id, user_id, name, kind, token_hash, approved, revoked) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?) "
                            + "ON CONFLICT(id) DO UPDATE SET user_id = excluded.user_id, "
                            + "name = excluded.name, kind = excluded.kind, "
                            + "approved = excluded.approved, revoked = excluded.revoked, "
                            + "token_hash = CASE WHEN excluded.token_hash = '' "
                            + "THEN devices.token_hash ELSE excluded.token_hash END")) {
                q.setString(1, deviceId);
                q.setString(2, userId);
                q.setString(3, name);
                q.setString(4, kind);
                q.setString(5, tokenHashOrNull == null ? "" : tokenHashOrNull);
                q.setInt(6, approved ? 1 : 0);
                q.setInt(7, revoked ? 1 : 0);
                q.executeUpdate();
            }
        }

        synchronized void upsertLicense(String userId, long expiresAt, int maxPhones,
                                        int maxPcs) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT OR REPLACE INTO licenses(user_id, expires_at, max_phones, max_pcs) "
                            + "VALUES(?, ?, ?, ?)")) {
                q.setString(1, userId);
                q.setLong(2, expiresAt);
                q.setInt(3, maxPhones);
                q.setInt(4, maxPcs);
                q.executeUpdate();
            }
        }

        /** Update only the expiry (insert with defaults when absent). */
        synchronized void touchLicenseExpiry(String userId, long expiresAt) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO licenses(user_id, expires_at) VALUES(?, ?) "
                            + "ON CONFLICT(user_id) DO UPDATE SET expires_at = excluded.expires_at")) {
                q.setString(1, userId);
                q.setLong(2, expiresAt);
                q.executeUpdate();
            }
        }

        synchronized List<DeviceRow> listDevices(String userId) throws SQLException {
            return listDevices(db, userId);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        List<DeviceRow> listDevicesRo(String userId) throws SQLException {
            if (roDb == null) return listDevices(userId);
            synchronized (roLock) { return listDevices(roDb, userId); }
        }

        private List<DeviceRow> listDevices(Connection c, String userId) throws SQLException {
            List<DeviceRow> out = new ArrayList<>();
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT * FROM devices WHERE user_id = ? ORDER BY id")) {
                q.setString(1, userId);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        DeviceRow d = new DeviceRow();
                        d.id = rs.getString("id");
                        d.userId = rs.getString("user_id");
                        d.name = rs.getString("name");
                        d.kind = rs.getString("kind");
                        d.tokenHash = rs.getString("token_hash");
                        d.pcPubkey = rs.getString("pc_pubkey");
                        d.approved = rs.getInt("approved") != 0;
                        d.revoked = rs.getInt("revoked") != 0;
                        out.add(d);
                    }
                }
            }
            return out;
        }

        synchronized void seedUserDevice(String user, String device, String name, String kind,
                                         String tokenHash, long licenseExpires) throws SQLException {
            try (PreparedStatement u = db.prepareStatement(
                    "INSERT OR IGNORE INTO users(id, created_at) VALUES(?, ?)")) {
                u.setString(1, user);
                u.setLong(2, System.currentTimeMillis());
                u.executeUpdate();
            }
            try (PreparedStatement d = db.prepareStatement(
                    "INSERT OR REPLACE INTO devices(id, user_id, name, kind, token_hash, "
                            + "pc_pubkey, approved, revoked) VALUES(?, ?, ?, ?, ?, "
                            + "(SELECT pc_pubkey FROM devices WHERE id = ?), 1, 0)")) {
                d.setString(1, device);
                d.setString(2, user);
                d.setString(3, name);
                d.setString(4, kind);
                d.setString(5, tokenHash);
                d.setString(6, device);
                d.executeUpdate();
            }
            try (PreparedStatement l = db.prepareStatement(
                    "INSERT OR REPLACE INTO licenses(user_id, expires_at) VALUES(?, ?)")) {
                l.setString(1, user);
                l.setLong(2, licenseExpires);
                l.executeUpdate();
            }
        }

        synchronized DeviceRow findDevice(String userId, String deviceId) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT * FROM devices WHERE id = ? AND user_id = ?")) {
                q.setString(1, deviceId);
                q.setString(2, userId);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) return null;
                    DeviceRow d = new DeviceRow();
                    d.id = rs.getString("id");
                    d.userId = rs.getString("user_id");
                    d.name = rs.getString("name");
                    d.kind = rs.getString("kind");
                    d.tokenHash = rs.getString("token_hash");
                    d.pcPubkey = rs.getString("pc_pubkey");
                    d.approved = rs.getInt("approved") != 0;
                    d.revoked = rs.getInt("revoked") != 0;
                    return d;
                }
            }
        }

        /** License expiry (epoch millis), or -1 when the user has no license row. */
        synchronized long licenseExpiresAt(String userId) throws SQLException {
            return licenseExpiresAt(db, userId);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        long licenseExpiresAtRo(String userId) throws SQLException {
            if (roDb == null) return licenseExpiresAt(userId);
            synchronized (roLock) { return licenseExpiresAt(roDb, userId); }
        }

        private long licenseExpiresAt(Connection c, String userId) throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT expires_at FROM licenses WHERE user_id = ?")) {
                q.setString(1, userId);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : -1;
                }
            }
        }

        /**
         * 按 rel_path 批量取文件行（走查 #6）：清单决策阶段一轮内预取，
         * 避免逐文件 findFile 的监视器往返。每 500 个路径一条 IN 查询。
         */
        synchronized Map<String, FileRow> findFiles(String userId, String deviceId,
                                                    Collection<String> relPaths)
                throws SQLException {
            Map<String, FileRow> out = new HashMap<>();
            List<String> paths = new ArrayList<>(relPaths);
            for (int from = 0; from < paths.size(); from += 500) {
                List<String> chunk = paths.subList(from, Math.min(from + 500, paths.size()));
                StringBuilder sql = new StringBuilder(
                        "SELECT * FROM files WHERE user_id = ? AND device_id = ? AND rel_path IN (");
                for (int i = 0; i < chunk.size(); i++) sql.append(i == 0 ? "?" : ", ?");
                sql.append(')');
                try (PreparedStatement q = db.prepareStatement(sql.toString())) {
                    q.setString(1, userId);
                    q.setString(2, deviceId);
                    for (int i = 0; i < chunk.size(); i++) q.setString(3 + i, chunk.get(i));
                    try (ResultSet rs = q.executeQuery()) {
                        while (rs.next()) {
                            FileRow row = toFileRow(rs);
                            out.put(row.relPath, row);
                        }
                    }
                }
            }
            return out;
        }

        synchronized FileRow findFile(String userId, String deviceId, String relPath) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT * FROM files WHERE user_id = ? AND device_id = ? AND rel_path = ?")) {
                q.setString(1, userId);
                q.setString(2, deviceId);
                q.setString(3, relPath);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? toFileRow(rs) : null;
                }
            }
        }

        synchronized List<FileRow> listFiles(String userId, String deviceId) throws SQLException {
            List<FileRow> out = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT * FROM files WHERE user_id = ? AND device_id = ? ORDER BY rel_path")) {
                q.setString(1, userId);
                q.setString(2, deviceId);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.add(toFileRow(rs));
                }
            }
            return out;
        }

        synchronized List<FileRow> allFiles() throws SQLException {
            List<FileRow> out = new ArrayList<>();
            try (Statement st = db.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM files ORDER BY user_id, device_id, rel_path")) {
                while (rs.next()) out.add(toFileRow(rs));
            }
            return out;
        }

        synchronized void upsertFile(String userId, String deviceId, String relPath, long size,
                                     long mtime, String sha256, long backedAt, String integrity,
                                     String thumb) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO files(user_id, device_id, rel_path, size, mtime, sha256, backed_at, integrity, thumb) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?) "
                            + "ON CONFLICT(user_id, device_id, rel_path) DO UPDATE SET "
                            + "size = excluded.size, mtime = excluded.mtime, sha256 = excluded.sha256, "
                            + "backed_at = excluded.backed_at, integrity = excluded.integrity, "
                            + "thumb = excluded.thumb")) {
                q.setString(1, userId);
                q.setString(2, deviceId);
                q.setString(3, relPath);
                q.setLong(4, size);
                q.setLong(5, mtime);
                q.setString(6, sha256);
                q.setLong(7, backedAt);
                q.setString(8, integrity);
                q.setString(9, thumb);
                q.executeUpdate();
            }
        }

        /** 回填缩略图文件名（异步生成完成后调用，见 recordVerified）。 */
        synchronized void updateFileThumb(String userId, String deviceId, String relPath,
                                          String thumb) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "UPDATE files SET thumb = ? WHERE user_id = ? AND device_id = ? AND rel_path = ?")) {
                q.setString(1, thumb);
                q.setString(2, userId);
                q.setString(3, deviceId);
                q.setString(4, relPath);
                q.executeUpdate();
            }
        }

        /** Stream-hash cross-check failure: keep the row (and its receiver
         *  hash) but flag the stored copy as untrusted. */
        synchronized void markFileBad(String userId, String deviceId, String relPath)
                throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "UPDATE files SET integrity = 'bad' WHERE user_id = ? AND device_id = ? AND rel_path = ?")) {
                q.setString(1, userId);
                q.setString(2, deviceId);
                q.setString(3, relPath);
                q.executeUpdate();
            }
        }

        synchronized void setIntegrity(long id, String integrity) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "UPDATE files SET integrity = ? WHERE id = ?")) {
                q.setString(1, integrity);
                q.setLong(2, id);
                q.executeUpdate();
            }
        }

        synchronized void insertSession(String deviceId, int filesOk, long bytes,
                                        String result) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO sessions(ts, device_id, files_ok, bytes, result) VALUES(?, ?, ?, ?, ?)")) {
                q.setLong(1, System.currentTimeMillis());
                q.setString(2, deviceId);
                q.setInt(3, filesOk);
                q.setLong(4, bytes);
                q.setString(5, result);
                q.executeUpdate();
            }
        }

        /** Recent sessions, newest first (PC UI session log view). */
        synchronized List<String[]> listSessions(int limit) throws SQLException {
            return listSessions(db, limit);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        List<String[]> listSessionsRo(int limit) throws SQLException {
            if (roDb == null) return listSessions(limit);
            synchronized (roLock) { return listSessions(roDb, limit); }
        }

        private List<String[]> listSessions(Connection c, int limit) throws SQLException {
            List<String[]> out = new ArrayList<>();
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT ts, device_id, files_ok, bytes, result FROM sessions"
                            + " ORDER BY rowid DESC LIMIT ?")) {
                q.setInt(1, limit);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        out.add(new String[]{
                                String.valueOf(rs.getLong(1)), rs.getString(2),
                                String.valueOf(rs.getInt(3)),
                                String.valueOf(rs.getLong(4)), rs.getString(5)});
                    }
                }
            }
            return out;
        }

        /** One page of a user's files, newest backup first (control API GET /records). */
        synchronized List<FileRow> listFilesPage(String userId, int limit, int offset)
                throws SQLException {
            return listFilesPage(db, userId, limit, offset);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        List<FileRow> listFilesPageRo(String userId, int limit, int offset)
                throws SQLException {
            if (roDb == null) return listFilesPage(userId, limit, offset);
            synchronized (roLock) { return listFilesPage(roDb, userId, limit, offset); }
        }

        private List<FileRow> listFilesPage(Connection c, String userId, int limit, int offset)
                throws SQLException {
            List<FileRow> out = new ArrayList<>();
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT * FROM files WHERE user_id = ? "
                            + "ORDER BY backed_at DESC, id DESC LIMIT ? OFFSET ?")) {
                q.setString(1, userId);
                q.setInt(2, limit);
                q.setInt(3, offset);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.add(toFileRow(rs));
                }
            }
            return out;
        }

        synchronized int countFiles(String userId) throws SQLException {
            return countFiles(db, userId);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        int countFilesRo(String userId) throws SQLException {
            if (roDb == null) return countFiles(userId);
            synchronized (roLock) { return countFiles(roDb, userId); }
        }

        private int countFiles(Connection c, String userId) throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT COUNT(*) FROM files WHERE user_id = ?")) {
                q.setString(1, userId);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        synchronized FileRow findFileById(long id) throws SQLException {
            return findFileById(db, id);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        FileRow findFileByIdRo(long id) throws SQLException {
            if (roDb == null) return findFileById(id);
            synchronized (roLock) { return findFileById(roDb, id); }
        }

        private FileRow findFileById(Connection c, long id) throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT * FROM files WHERE id = ?")) {
                q.setLong(1, id);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? toFileRow(rs) : null;
                }
            }
        }

        /** Total stored bytes for one user (PC UI quota display). */
        synchronized long filesBytesTotal(String userId) throws SQLException {
            return filesBytesTotal(db, userId);
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        long filesBytesTotalRo(String userId) throws SQLException {
            if (roDb == null) return filesBytesTotal(userId);
            synchronized (roLock) { return filesBytesTotal(roDb, userId); }
        }

        private long filesBytesTotal(Connection c, String userId) throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT COALESCE(SUM(size), 0) FROM files WHERE user_id = ?")) {
                q.setString(1, userId);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0;
                }
            }
        }

        private static FileRow toFileRow(ResultSet rs) throws SQLException {
            FileRow f = new FileRow();
            f.id = rs.getLong("id");
            f.userId = rs.getString("user_id");
            f.deviceId = rs.getString("device_id");
            f.relPath = rs.getString("rel_path");
            f.size = rs.getLong("size");
            f.sha256 = rs.getString("sha256");
            f.backedAt = rs.getLong("backed_at");
            f.integrity = rs.getString("integrity");
            f.thumb = rs.getString("thumb");
            f.mtime = rs.getLong("mtime");
            return f;
        }

        // ---- 照片智能一期（photo_meta / analysis_state） ----

        synchronized void upsertPhotoMeta(long fileId, Long takenAt, Double lat, Double lon,
                String city, String camera, Integer width, Integer height,
                Integer orientation) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT OR REPLACE INTO photo_meta (file_id, taken_at, lat, lon, "
                            + "city, camera, width, height, orientation) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                q.setLong(1, fileId);
                if (takenAt == null) q.setNull(2, java.sql.Types.BIGINT); else q.setLong(2, takenAt);
                if (lat == null) q.setNull(3, java.sql.Types.REAL); else q.setDouble(3, lat);
                if (lon == null) q.setNull(4, java.sql.Types.REAL); else q.setDouble(4, lon);
                if (city == null) q.setNull(5, java.sql.Types.VARCHAR); else q.setString(5, city);
                if (camera == null) q.setNull(6, java.sql.Types.VARCHAR); else q.setString(6, camera);
                if (width == null) q.setNull(7, java.sql.Types.INTEGER); else q.setInt(7, width);
                if (height == null) q.setNull(8, java.sql.Types.INTEGER); else q.setInt(8, height);
                if (orientation == null) q.setNull(9, java.sql.Types.INTEGER); else q.setInt(9, orientation);
                q.executeUpdate();
            }
        }

        synchronized void setAnalysisState(long fileId, String stage, String status,
                String error) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT OR REPLACE INTO analysis_state (file_id, stage, status, error, "
                            + "updated_at) VALUES (?, ?, ?, ?, ?)")) {
                q.setLong(1, fileId);
                q.setString(2, stage);
                q.setString(3, status);
                if (error == null) q.setNull(4, java.sql.Types.VARCHAR); else q.setString(4, error);
                q.setLong(5, System.currentTimeMillis());
                q.executeUpdate();
            }
        }

        private PhotoMeta getPhotoMeta(Connection c, long fileId) throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT * FROM photo_meta WHERE file_id = ?")) {
                q.setLong(1, fileId);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? toPhotoMeta(rs) : null;
                }
            }
        }

        /** 只读连接版（控制 API 专用，见类注释的读分离说明）。 */
        PhotoMeta getPhotoMetaRo(long fileId) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return getPhotoMeta(db, fileId); }
            }
            synchronized (roLock) { return getPhotoMeta(roDb, fileId); }
        }

        private Map<Long, PhotoMeta> photoMetas(Connection c, List<Long> ids)
                throws SQLException {
            Map<Long, PhotoMeta> out = new HashMap<>();
            for (int from = 0; from < ids.size(); from += 500) {
                List<Long> chunk = ids.subList(from, Math.min(ids.size(), from + 500));
                StringBuilder marks = new StringBuilder();
                for (int i = 0; i < chunk.size(); i++) {
                    if (i > 0) marks.append(',');
                    marks.append('?');
                }
                try (PreparedStatement q = c.prepareStatement(
                        "SELECT * FROM photo_meta WHERE file_id IN (" + marks + ")")) {
                    for (int i = 0; i < chunk.size(); i++) q.setLong(i + 1, chunk.get(i));
                    try (ResultSet rs = q.executeQuery()) {
                        while (rs.next()) {
                            PhotoMeta pm = toPhotoMeta(rs);
                            out.put(pm.fileId, pm);
                        }
                    }
                }
            }
            return out;
        }

        /** 一页记录的 photo_meta 批量取（/records 增补字段用），只读连接版。 */
        Map<Long, PhotoMeta> photoMetasRo(List<Long> ids) throws SQLException {
            if (ids.isEmpty()) return new HashMap<>();
            if (roDb == null) {
                synchronized (this) { return photoMetas(db, ids); }
            }
            synchronized (roLock) { return photoMetas(roDb, ids); }
        }

        /** 分析状态一行（status, error），无行返回 null；只读连接版。 */
        String[] getAnalysisStateRo(long fileId, String stage) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return analysisState(db, fileId, stage); }
            }
            synchronized (roLock) { return analysisState(roDb, fileId, stage); }
        }

        private String[] analysisState(Connection c, long fileId, String stage)
                throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT status, error FROM analysis_state WHERE file_id = ? AND stage = ?")) {
                q.setLong(1, fileId);
                q.setString(2, stage);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) return null;
                    return new String[]{rs.getString(1), rs.getString(2)};
                }
            }
        }

        /** 尚无 analysis_state(exif) 行的文件（补跑扫描），按备份时间倒序。 */
        synchronized List<FileRow> listFilesMissingIntel(int limit) throws SQLException {
            List<FileRow> out = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT f.* FROM files f LEFT JOIN analysis_state a "
                            + "ON a.file_id = f.id AND a.stage = 'exif' "
                            + "WHERE a.file_id IS NULL "
                            + "ORDER BY f.backed_at DESC, f.id DESC LIMIT ?")) {
                q.setInt(1, limit);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.add(toFileRow(rs));
                }
            }
            return out;
        }

        synchronized int countFilesMissingIntel() throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT COUNT(*) FROM files f LEFT JOIN analysis_state a "
                            + "ON a.file_id = f.id AND a.stage = 'exif' "
                            + "WHERE a.file_id IS NULL");
                    ResultSet rs = q.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }

        // ---- 照片智能二期（photo_text / FTS5 搜索 / ocr 补跑） ----

        /** 图片扩展名的 SQL 过滤（别名 f），与 PhotoIntel.isImageExt 保持一致。 */
        private static final String IMG_EXT_WHERE =
                "(LOWER(f.rel_path) LIKE '%.jpg' OR LOWER(f.rel_path) LIKE '%.jpeg' "
                + "OR LOWER(f.rel_path) LIKE '%.png' OR LOWER(f.rel_path) LIKE '%.gif' "
                + "OR LOWER(f.rel_path) LIKE '%.bmp' OR LOWER(f.rel_path) LIKE '%.webp' "
                + "OR LOWER(f.rel_path) LIKE '%.heic' OR LOWER(f.rel_path) LIKE '%.heif')";

        synchronized void upsertPhotoText(long fileId, String text, String blocksJson)
                throws SQLException {
            // 用 UPSERT 而非 INSERT OR REPLACE：REPLACE 的隐含删除不
            // 触发 AFTER DELETE 触发器，FTS 索引会与内容表失步直至
            // CORRUPT_VTAB（2026-11-14 集成自测实测）；UPSERT 的冲突
            // 路径走 UPDATE，正好触发 photo_text_au 的索引维护。
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO photo_text (file_id, text, blocks, updated_at) "
                            + "VALUES (?, ?, ?, ?) "
                            + "ON CONFLICT(file_id) DO UPDATE SET text = excluded.text, "
                            + "blocks = excluded.blocks, updated_at = excluded.updated_at")) {
                q.setLong(1, fileId);
                q.setString(2, text);
                q.setString(3, blocksJson);
                q.setLong(4, System.currentTimeMillis());
                q.executeUpdate();
            }
        }

        private String[] getPhotoText(Connection c, long fileId) throws SQLException {
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT text, blocks FROM photo_text WHERE file_id = ?")) {
                q.setLong(1, fileId);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) return null;
                    return new String[]{rs.getString(1), rs.getString(2)};
                }
            }
        }

        /** 只读连接版（控制 API 专用）。无行返回 null；返回 [text, blocks]。 */
        String[] getPhotoTextRo(long fileId) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return getPhotoText(db, fileId); }
            }
            synchronized (roLock) { return getPhotoText(roDb, fileId); }
        }

        /** 某阶段各状态计数（/intel/status 用），只读连接版。 */
        Map<String, Integer> analysisCountsRo(String stage) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return analysisCounts(db, stage); }
            }
            synchronized (roLock) { return analysisCounts(roDb, stage); }
        }

        private Map<String, Integer> analysisCounts(Connection c, String stage)
                throws SQLException {
            Map<String, Integer> out = new HashMap<>();
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT status, COUNT(*) FROM analysis_state WHERE stage = ? "
                            + "GROUP BY status")) {
                q.setString(1, stage);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.put(rs.getString(1), rs.getInt(2));
                }
            }
            return out;
        }

        /** /intel/status 的 pending 口径：尚无该阶段状态行的文件数（ocr/face 只数图片）。 */
        int intelPendingRo(String stage) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return intelPending(db, stage); }
            }
            synchronized (roLock) { return intelPending(roDb, stage); }
        }

        private int intelPending(Connection c, String stage) throws SQLException {
            String sql = "SELECT COUNT(*) FROM files f LEFT JOIN analysis_state a "
                    + "ON a.file_id = f.id AND a.stage = ? WHERE a.file_id IS NULL"
                    + (PhotoIntel.STAGE_OCR.equals(stage)
                            || PhotoIntel.STAGE_FACE.equals(stage)
                            ? " AND " + IMG_EXT_WHERE : "");
            try (PreparedStatement q = c.prepareStatement(sql)) {
                q.setString(1, stage);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        /** exif 已 done 但尚无 ocr 行的图片（OCR 补跑扫描），按备份时间倒序。 */
        synchronized List<FileRow> listFilesMissingOcr(int limit) throws SQLException {
            List<FileRow> out = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT f.* FROM files f "
                            + "JOIN analysis_state e ON e.file_id = f.id "
                            + "AND e.stage = 'exif' AND e.status = 'done' "
                            + "LEFT JOIN analysis_state a ON a.file_id = f.id "
                            + "AND a.stage = 'ocr' "
                            + "WHERE a.file_id IS NULL AND " + IMG_EXT_WHERE + " "
                            + "ORDER BY f.backed_at DESC, f.id DESC LIMIT ?")) {
                q.setInt(1, limit);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.add(toFileRow(rs));
                }
            }
            return out;
        }

        synchronized int countFilesMissingOcr() throws SQLException {
            try (Statement q = db.createStatement();
                    ResultSet rs = q.executeQuery(
                            "SELECT COUNT(*) FROM files f "
                                    + "JOIN analysis_state e ON e.file_id = f.id "
                                    + "AND e.stage = 'exif' AND e.status = 'done' "
                                    + "LEFT JOIN analysis_state a ON a.file_id = f.id "
                                    + "AND a.stage = 'ocr' "
                                    + "WHERE a.file_id IS NULL AND " + IMG_EXT_WHERE)) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }

        /** exif 已 done 但尚无 face 行的图片（人脸补跑扫描），按备份时间倒序。 */
        synchronized List<FileRow> listFilesMissingFace(int limit) throws SQLException {
            List<FileRow> out = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT f.* FROM files f "
                            + "JOIN analysis_state e ON e.file_id = f.id "
                            + "AND e.stage = 'exif' AND e.status = 'done' "
                            + "LEFT JOIN analysis_state a ON a.file_id = f.id "
                            + "AND a.stage = 'face' "
                            + "WHERE a.file_id IS NULL AND " + IMG_EXT_WHERE + " "
                            + "ORDER BY f.backed_at DESC, f.id DESC LIMIT ?")) {
                q.setInt(1, limit);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.add(toFileRow(rs));
                }
            }
            return out;
        }

        synchronized int countFilesMissingFace() throws SQLException {
            try (Statement q = db.createStatement();
                    ResultSet rs = q.executeQuery(
                            "SELECT COUNT(*) FROM files f "
                                    + "JOIN analysis_state e ON e.file_id = f.id "
                                    + "AND e.stage = 'exif' AND e.status = 'done' "
                                    + "LEFT JOIN analysis_state a ON a.file_id = f.id "
                                    + "AND a.stage = 'face' "
                                    + "WHERE a.file_id IS NULL AND " + IMG_EXT_WHERE)) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }

        // ------------------------------------------------ 三期：人脸 / 人物

        /** 重跑一张照片的人脸前先清它旧的人脸行（封面行靠 ON DELETE 口径见 offerPersonCover）。 */
        synchronized void deleteFacesOfFile(long fileId) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "DELETE FROM faces WHERE file_id = ?")) {
                q.setLong(1, fileId);
                q.executeUpdate();
            }
        }

        /** 插入一张脸并回新 id。 */
        synchronized long insertFace(long fileId, FaceInsert f) throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "INSERT INTO faces(file_id, person_id, bbox, det_score, "
                            + "embedding, created_at) VALUES (?, ?, ?, ?, ?, ?)")) {
                q.setLong(1, fileId);
                q.setLong(2, f.personId);
                q.setString(3, f.bbox);
                q.setDouble(4, f.detScore);
                q.setBytes(5, f.embedding);
                q.setLong(6, System.currentTimeMillis());
                q.executeUpdate();
            }
            try (Statement q = db.createStatement();
                    ResultSet rs = q.executeQuery("SELECT last_insert_rowid()")) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        }

        /** 新建一个未命名人物（聚类新建组用），回新 id。 */
        synchronized long createPerson() throws SQLException {
            try (Statement q = db.createStatement()) {
                q.executeUpdate("INSERT INTO persons(created_at) VALUES ("
                        + System.currentTimeMillis() + ")");
            }
            try (Statement q = db.createStatement();
                    ResultSet rs = q.executeQuery("SELECT last_insert_rowid()")) {
                return rs.next() ? rs.getLong(1) : -1;
            }
        }

        /** 人物封面：尚无封面、或新脸检测分更高时才换（封面只升不降，避免抖动）。 */
        synchronized void offerPersonCover(long personId, long faceId, double score)
                throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "UPDATE persons SET cover_face_id = ? WHERE id = ? AND ("
                            + "cover_face_id IS NULL OR cover_face_id NOT IN "
                            + "(SELECT id FROM faces) OR ? > COALESCE((SELECT det_score "
                            + "FROM faces WHERE id = cover_face_id), -1))")) {
                q.setLong(1, faceId);
                q.setLong(2, personId);
                q.setDouble(3, score);
                q.executeUpdate();
            }
        }

        /** 聚类质心重建用：某人全部成员 embedding（原始字节）。 */
        synchronized List<byte[]> personEmbeddings(long personId) throws SQLException {
            List<byte[]> out = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT embedding FROM faces WHERE person_id = ?")) {
                q.setLong(1, personId);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        byte[] b = rs.getBytes(1);
                        if (b != null) out.add(b);
                    }
                }
            }
            return out;
        }

        /** 全部人物 id（质心缓存懒加载用，含 hidden 的——hidden 只是不展示）。 */
        synchronized List<Long> allPersonIds() throws SQLException {
            List<Long> out = new ArrayList<>();
            try (Statement q = db.createStatement();
                    ResultSet rs = q.executeQuery("SELECT id FROM persons")) {
                while (rs.next()) out.add(rs.getLong(1));
            }
            return out;
        }

        /**
         * 一键清除人脸数据（设计 §4.3）：删 faces / persons 全部行、
         * 清 face 阶段状态行，并把开关 intel.face.enabled 置关（清完
         * 不再自动重跑；用户重新打开开关后回填会自然补跑）。返回
         * 删除计数 {faces, persons}。
         */
        synchronized int[] wipeFaceData() throws SQLException {
            int nf, np;
            try (Statement q = db.createStatement()) {
                nf = q.executeUpdate("DELETE FROM faces");
                np = q.executeUpdate("DELETE FROM persons");
                q.executeUpdate("DELETE FROM analysis_state WHERE stage = 'face'");
            }
            setMeta("intel.face.enabled", "0");
            return new int[]{nf, np};
        }

        /**
         * 人物列表（只读连接版）。deviceId 为 null = 账号口径（控制
         * API）：封面取 persons.cover_face_id；非空 = fs 口径，与
         * LIST 相同的 (user, device) 定位：只统计本设备文件上的
         * 脸，封面取作用域内 det_score 最高的脸（保证封面图手机
         * 能经 THUMB 取到）。hidden 的不列；按脸数降序。
         */
        List<PersonRow> listPersonsRo(String userId, String deviceId) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return personsList(db, userId, deviceId); }
            }
            synchronized (roLock) { return personsList(roDb, userId, deviceId); }
        }

        private List<PersonRow> personsList(Connection c, String userId, String deviceId)
                throws SQLException {
            List<PersonRow> out = new ArrayList<>();
            String scope = deviceId == null ? "" : " AND f.device_id = ?";
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT p.id, p.name, p.hidden, p.cover_face_id, COUNT(*) "
                            + "FROM persons p "
                            + "JOIN faces fa ON fa.person_id = p.id "
                            + "JOIN files f ON f.id = fa.file_id "
                            + "WHERE p.hidden = 0 AND f.user_id = ?" + scope + " "
                            + "GROUP BY p.id ORDER BY COUNT(*) DESC, p.id ASC")) {
                q.setString(1, userId);
                if (deviceId != null) q.setString(2, deviceId);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        PersonRow p = new PersonRow();
                        p.id = rs.getLong(1);
                        p.name = rs.getString(2);
                        p.hidden = rs.getInt(3);
                        long cover = rs.getLong(4);
                        p.coverFaceId = rs.wasNull() ? null : cover;
                        p.count = rs.getInt(5);
                        out.add(p);
                    }
                }
            }
            for (PersonRow p : out) fillPersonCover(c, p, userId, deviceId);
            return out;
        }

        /** 补 PersonRow 的封面字段（封面脸 → 文件路径 + bbox + 原图尺寸）。 */
        private void fillPersonCover(Connection c, PersonRow p, String userId,
                String deviceId) throws SQLException {
            String sql;
            if (deviceId == null) {
                if (p.coverFaceId == null) return; // 无封面（理论上不出现）
                sql = "SELECT f.id, f.rel_path, fa.bbox FROM faces fa "
                        + "JOIN files f ON f.id = fa.file_id "
                        + "WHERE fa.id = ? AND f.user_id = ?";
            } else {
                sql = "SELECT f.id, f.rel_path, fa.bbox FROM faces fa "
                        + "JOIN files f ON f.id = fa.file_id "
                        + "WHERE fa.person_id = ? AND f.user_id = ? "
                        + "AND f.device_id = ? "
                        + "ORDER BY fa.det_score DESC LIMIT 1";
            }
            try (PreparedStatement q = c.prepareStatement(sql)) {
                if (deviceId == null) {
                    q.setLong(1, p.coverFaceId);
                    q.setString(2, userId);
                } else {
                    q.setLong(1, p.id);
                    q.setString(2, userId);
                    q.setString(3, deviceId);
                }
                try (ResultSet rs = q.executeQuery()) {
                    if (rs.next()) {
                        p.coverFileId = rs.getLong(1);
                        p.coverPath = rs.getString(2);
                        p.coverBbox = rs.getString(3);
                    }
                }
            }
            if (p.coverFileId != null) {
                try (PreparedStatement q = c.prepareStatement(
                        "SELECT width, height FROM photo_meta WHERE file_id = ?")) {
                    q.setLong(1, p.coverFileId);
                    try (ResultSet rs = q.executeQuery()) {
                        if (rs.next()) {
                            int w = rs.getInt(1);
                            p.coverWidth = rs.wasNull() ? null : w;
                            int h = rs.getInt(2);
                            p.coverHeight = rs.wasNull() ? null : h;
                        }
                    }
                }
            }
        }

        /** 某人物的文件分页（控制 API /gallery/persons/{id}/photos 用），去重 + 备份时间倒序。 */
        List<FileRow> listPersonFilesPageRo(long personId, String userId, int limit,
                int offset) throws SQLException {
            if (roDb == null) {
                synchronized (this) {
                    return personFilesPage(db, personId, userId, null, limit, offset);
                }
            }
            synchronized (roLock) {
                return personFilesPage(roDb, personId, userId, null, limit, offset);
            }
        }

        int countPersonFilesRo(long personId, String userId) throws SQLException {
            if (roDb == null) {
                synchronized (this) { return personFilesCount(db, personId, userId, null); }
            }
            synchronized (roLock) { return personFilesCount(roDb, personId, userId, null); }
        }

        private List<FileRow> personFilesPage(Connection c, long personId, String userId,
                String deviceId, int limit, int offset) throws SQLException {
            List<FileRow> out = new ArrayList<>();
            String scope = deviceId == null ? "" : " AND f.device_id = ?";
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT f.* FROM files f WHERE f.user_id = ?" + scope + " AND f.id IN "
                            + "(SELECT file_id FROM faces WHERE person_id = ?) "
                            + "ORDER BY f.backed_at DESC, f.id DESC LIMIT ? OFFSET ?")) {
                q.setString(1, userId);
                int i = 2;
                if (deviceId != null) q.setString(i++, deviceId);
                q.setLong(i++, personId);
                q.setInt(i++, limit);
                q.setInt(i, offset);
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) out.add(toFileRow(rs));
                }
            }
            return out;
        }

        private int personFilesCount(Connection c, long personId, String userId,
                String deviceId) throws SQLException {
            String scope = deviceId == null ? "" : " AND f.device_id = ?";
            try (PreparedStatement q = c.prepareStatement(
                    "SELECT COUNT(*) FROM files f WHERE f.user_id = ?" + scope
                            + " AND f.id IN (SELECT file_id FROM faces "
                            + "WHERE person_id = ?)")) {
                q.setString(1, userId);
                if (deviceId != null) q.setString(2, deviceId);
                q.setLong(deviceId == null ? 2 : 3, personId);
                try (ResultSet rs = q.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        }

        /** fs PERSON_PHOTOS：某人物在本 (user, device) 作用域内的文件路径，备份时间倒序。 */
        List<String> listPersonPathsFs(String userId, String deviceId, long personId)
                throws SQLException {
            if (roDb == null) {
                synchronized (this) {
                    return personPaths(db, userId, deviceId, personId);
                }
            }
            synchronized (roLock) { return personPaths(roDb, userId, deviceId, personId); }
        }

        private List<String> personPaths(Connection c, String userId, String deviceId,
                long personId) throws SQLException {
            List<FileRow> rows = personFilesPage(c, personId, userId, deviceId, 5000, 0);
            List<String> out = new ArrayList<>();
            for (FileRow r : rows) out.add(r.relPath);
            return out;
        }

        /**
         * 改名（命名只由用户显式提交）：先校验该人物在本账号文件
         * 上确有脸（防越权改到别的账号的人物——人物本身是账号内
         * 实体，其脸必挂在本账号文件上），再更新。
         */
        synchronized boolean renamePersonForUser(long personId, String userId, String name)
                throws SQLException {
            try (PreparedStatement q = db.prepareStatement(
                    "SELECT COUNT(*) FROM faces fa JOIN files f ON f.id = fa.file_id "
                            + "WHERE fa.person_id = ? AND f.user_id = ?")) {
                q.setLong(1, personId);
                q.setString(2, userId);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) == 0) return false;
                }
            }
            try (PreparedStatement q = db.prepareStatement(
                    "UPDATE persons SET name = ? WHERE id = ?")) {
                if (name == null) q.setNull(1, Types.VARCHAR);
                else q.setString(1, name);
                q.setLong(2, personId);
                return q.executeUpdate() > 0;
            }
        }

        /** /gallery/search 的命中行。 */
        static final class TextHit {
            long fileId;
            String relPath;
            Long takenAt;
            String snippet;
        }

        /**
         * 图中文字搜索（/gallery/search 用），只读连接版。≥3 字的词走
         * FTS5（trigram）MATCH——整串加引号按短语查，避免用户输入被
         * 当成 FTS 语法；短词（trigram 凑不出三元组）与 FTS 不可用时
         * 走 LIKE 子串匹配兜底。userId 非空时按账号过滤（控制 API
         * 的账号口径）。
         */
        List<TextHit> searchPhotoTextRo(String query, int limit, String userId)
                throws SQLException {
            return searchPhotoTextRo(query, limit, userId, null);
        }

        /**
         * searchPhotoTextRo 的 device 作用域变体（fs SEARCH 用）：口径
         * 与账号版完全一致（同 FTS/LIKE 选路、同 snippet 风格），只多
         * 一条 f.device_id 过滤——供 (user, device) 作用域的会话检索
         * 复用同一套实现，不另写一份。deviceId 为 null 时不限设备。
         */
        List<TextHit> searchPhotoTextRo(String query, int limit, String userId,
                String deviceId) throws SQLException {
            if (roDb == null) {
                synchronized (this) {
                    return searchPhotoText(db, query, limit, userId, deviceId);
                }
            }
            synchronized (roLock) {
                return searchPhotoText(roDb, query, limit, userId, deviceId);
            }
        }

        private List<TextHit> searchPhotoText(Connection c, String query, int limit,
                String userId, String deviceId) throws SQLException {
            List<TextHit> out = new ArrayList<>();
            String q = query == null ? "" : query.trim();
            if (q.isEmpty()) return out;
            String scope = (userId != null ? " AND f.user_id = ?" : "")
                    + (deviceId != null ? " AND f.device_id = ?" : "");
            if (photoTextFts && q.length() >= 3) {
                String sql = "SELECT f.id, f.rel_path, pm.taken_at, "
                        + "snippet(photo_text_fts, 0, '[', ']', '…', 16) "
                        + "FROM photo_text_fts JOIN files f ON f.id = photo_text_fts.rowid "
                        + "LEFT JOIN photo_meta pm ON pm.file_id = f.id "
                        + "WHERE photo_text_fts MATCH ?"
                        + scope
                        + " ORDER BY f.backed_at DESC LIMIT ?";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    int i = 1;
                    ps.setString(i++, "\"" + q.replace("\"", "\"\"") + "\"");
                    if (userId != null) ps.setString(i++, userId);
                    if (deviceId != null) ps.setString(i++, deviceId);
                    ps.setInt(i, limit);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) out.add(toTextHit(rs, rs.getString(4)));
                    }
                }
                return out;
            }
            String like = "%" + q.replace("\\", "\\\\").replace("%", "\\%")
                    .replace("_", "\\_") + "%";
            String sql = "SELECT f.id, f.rel_path, pm.taken_at, pt.text "
                    + "FROM photo_text pt JOIN files f ON f.id = pt.file_id "
                    + "LEFT JOIN photo_meta pm ON pm.file_id = f.id "
                    + "WHERE pt.text LIKE ? ESCAPE '\\'"
                    + scope
                    + " ORDER BY f.backed_at DESC LIMIT ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, like);
                if (userId != null) ps.setString(i++, userId);
                    if (deviceId != null) ps.setString(i++, deviceId);
                ps.setInt(i, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(toTextHit(rs, likeSnippet(rs.getString(4), q)));
                    }
                }
            }
            return out;
        }

        private TextHit toTextHit(ResultSet rs, String snippet) throws SQLException {
            TextHit h = new TextHit();
            h.fileId = rs.getLong(1);
            h.relPath = rs.getString(2);
            long ta = rs.getLong(3);
            h.takenAt = rs.wasNull() ? null : ta;
            h.snippet = snippet;
            return h;
        }

        /** LIKE 路径的摘录：命中处 ±24 字、省略号、方括号标命中（与 FTS snippet 同风格）。 */
        private static String likeSnippet(String text, String q) {
            if (text == null) return "";
            int idx = text.toLowerCase(Locale.ROOT).indexOf(q.toLowerCase(Locale.ROOT));
            if (idx < 0) idx = 0;
            int end = Math.min(text.length(), idx + q.length());
            int from = Math.max(0, idx - 24);
            int to = Math.min(text.length(), end + 24);
            StringBuilder b = new StringBuilder();
            if (from > 0) b.append('…');
            b.append(text, from, idx).append('[')
                    .append(text, idx, end)
                    .append(']').append(text, end, to);
            if (to < text.length()) b.append('…');
            return b.toString().replace('\n', ' ');
        }

        /** fs SEARCH 的命中行（手机搜电脑记录）。 */
        static final class FsSearchHit {
            String relPath;
            String kind;
            Long takenAt;
            String city;
            String snippet;
        }

        /** fs SEARCH 的城市计数（手机端地点筛选对话框用）。 */
        static final class FsCityCount {
            String city;
            int count;
        }

        /** fs SEARCH 的整包结果：total 是过滤后总数，hits 是前 limit 条。 */
        static final class FsSearchResult {
            int total;
            List<FsSearchHit> hits = new ArrayList<>();
            List<FsCityCount> cities = new ArrayList<>();
        }

        /**
         * 手机搜电脑记录（fs SEARCH），只读连接版。作用域与 fs LIST
         * 一致：(userId, deviceId) 本设备文件。q 非空 = 文件名 LIKE
         * 命中 ∪ 图中文字命中（searchPhotoText 的 device 作用域
         * 变体，snippet 只挂文字命中）；q 为空 = 纯筛选浏览。过滤：
         * kind 走 ControlApi.kindOf 同口径（作用域行数是本设备文件
         * 量级，逐行在内存里判）；city 精确匹配 photo_meta.city；
         * loc=1 要求 lat 非空，loc=2 要求 city 与 lat 皆空（无
         * photo_meta 行经 LEFT JOIN 读作全空，即无定位）。排序：
         * taken_at 优先、缺失用 backed_at，倒序。cities 是在
         * (作用域, q, kind) 下忽略 city/loc 过滤的城市计数（降序、
         * 上限 30），供手机端地点对话框在选城市前先拿到分布。
         */
        FsSearchResult searchFilesFsRo(String userId, String deviceId, String q,
                String kind, String city, int loc, int limit) throws SQLException {
            if (roDb == null) {
                synchronized (this) {
                    return searchFilesFs(db, userId, deviceId, q, kind, city, loc, limit);
                }
            }
            synchronized (roLock) {
                return searchFilesFs(roDb, userId, deviceId, q, kind, city, loc, limit);
            }
        }

        private FsSearchResult searchFilesFs(Connection c, String userId,
                String deviceId, String q, String kind, String city, int loc,
                int limit) throws SQLException {
            FsSearchResult res = new FsSearchResult();
            String query = q == null ? "" : q.trim();
            // 候选集：q 非空时先收窄到 文件名命中 ∪ 文字命中（文字
            // 命中内部上限 1000 条，作用域总量是本设备文件数，同量级）。
            Set<Long> candidates = null;
            Map<Long, String> snippets = new HashMap<>();
            if (!query.isEmpty()) {
                candidates = new HashSet<>();
                for (TextHit h : searchPhotoText(c, query, 1000, userId, deviceId)) {
                    candidates.add(h.fileId);
                    snippets.put(h.fileId, h.snippet);
                }
                String like = "%" + query.replace("\\", "\\\\").replace("%", "\\%")
                        .replace("_", "\\_") + "%";
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT id FROM files WHERE user_id = ? AND device_id = ?"
                                + " AND rel_path LIKE ? ESCAPE '\\'")) {
                    ps.setString(1, userId);
                    ps.setString(2, deviceId);
                    ps.setString(3, like);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) candidates.add(rs.getLong(1));
                    }
                }
                if (candidates.isEmpty()) return res;
            }
            StringBuilder sql = new StringBuilder(
                    "SELECT f.id, f.rel_path, pm.taken_at, pm.city, pm.lat "
                            + "FROM files f LEFT JOIN photo_meta pm ON pm.file_id = f.id "
                            + "WHERE f.user_id = ? AND f.device_id = ?");
            if (candidates != null) {
                sql.append(" AND f.id IN (");
                boolean first = true;
                for (Long ignored : candidates) {
                    if (!first) sql.append(',');
                    first = false;
                    sql.append('?');
                }
                sql.append(')');
            }
            sql.append(" ORDER BY COALESCE(pm.taken_at, f.backed_at) DESC");
            Map<String, Integer> cityCounts = new HashMap<>();
            try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
                int i = 1;
                ps.setString(i++, userId);
                ps.setString(i++, deviceId);
                if (candidates != null) {
                    for (Long id : candidates) ps.setLong(i++, id);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long id = rs.getLong(1);
                        String relPath = rs.getString(2);
                        long ta = rs.getLong(3);
                        Long takenAt = rs.wasNull() ? null : ta;
                        String rowCity = rs.getString(4);
                        double la = rs.getDouble(5);
                        Double lat = rs.wasNull() ? null : la;
                        String rowKind = ControlApi.kindOf(relPath);
                        if (kind != null && !kind.isEmpty() && !kind.equals(rowKind)) {
                            continue;
                        }
                        // cities 在 (q, kind) 下计数，忽略 city/loc 过滤。
                        if (rowCity != null && !rowCity.isEmpty()) {
                            cityCounts.merge(rowCity, 1, Integer::sum);
                        }
                        if (city != null && !city.isEmpty() && !city.equals(rowCity)) {
                            continue;
                        }
                        if (loc == 1 && lat == null) continue;
                        if (loc == 2 && !((rowCity == null || rowCity.isEmpty())
                                && lat == null)) {
                            continue;
                        }
                        res.total++;
                        if (res.hits.size() < limit) {
                            FsSearchHit h = new FsSearchHit();
                            h.relPath = relPath;
                            h.kind = rowKind;
                            h.takenAt = takenAt;
                            h.city = rowCity;
                            h.snippet = snippets.get(id);
                            res.hits.add(h);
                        }
                    }
                }
            }
            List<Map.Entry<String, Integer>> sorted =
                    new ArrayList<>(cityCounts.entrySet());
            sorted.sort((a, b) -> b.getValue().compareTo(a.getValue()));
            for (Map.Entry<String, Integer> e : sorted) {
                if (res.cities.size() >= 30) break;
                FsCityCount cc = new FsCityCount();
                cc.city = e.getKey();
                cc.count = e.getValue();
                res.cities.add(cc);
            }
            return res;
        }

        private static PhotoMeta toPhotoMeta(ResultSet rs) throws SQLException {
            PhotoMeta pm = new PhotoMeta();
            pm.fileId = rs.getLong("file_id");
            long ta = rs.getLong("taken_at");
            pm.takenAt = rs.wasNull() ? null : ta;
            double la = rs.getDouble("lat");
            pm.lat = rs.wasNull() ? null : la;
            double lo = rs.getDouble("lon");
            pm.lon = rs.wasNull() ? null : lo;
            pm.city = rs.getString("city");
            pm.camera = rs.getString("camera");
            int w = rs.getInt("width");
            pm.width = rs.wasNull() ? null : w;
            int h = rs.getInt("height");
            pm.height = rs.wasNull() ? null : h;
            int o = rs.getInt("orientation");
            pm.orientation = rs.wasNull() ? null : o;
            return pm;
        }
    }
}
