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
 * ControlApi — the loopback control API for the Tauri desktop shell
 * (--control). Binds 127.0.0.1 ONLY: the first free port in 28799..28808
 * wins, and the chosen port + a random per-process control token are
 * written to &lt;dataDir&gt;/control.json (mode 600). Every request must
 * carry the token in the X-Control-Token header. The shell is the only
 * intended client; the backup protocol socket is untouched.
 *
 * Login/logout ride the existing AccountLink flows (account.json is the
 * persisted session — see docs/session-persistence.md). Both answer
 * restart_required: the shell restarts the engine process so identity,
 * mesh bind and sidecar all come up under the new state, exactly as a
 * fresh launch would see it.
 */
final class ControlApi {

    static final int BASE_PORT = 28799;
    static final int PORT_TRIES = 10;

    private final BackupReceiver r;
    private HttpServer server;
    private String token;
    private int port = -1;

    ControlApi(BackupReceiver r) {
        this.r = r;
    }

    Path file() { return r.dataDir.resolve("control.json"); }

    void start() throws IOException {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        token = Hash.hex(raw);
        IOException last = null;
        for (int i = 0; i < PORT_TRIES && server == null; i++) {
            try {
                server = HttpServer.create(
                        new InetSocketAddress("127.0.0.1", BASE_PORT + i), 0);
                port = BASE_PORT + i;
            } catch (BindException e) {
                last = e;
            }
        }
        if (server == null) throw last != null ? last : new IOException("no control port free");
        server.createContext("/", this::dispatch);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(t -> {
            Thread th = new Thread(t, "control-api");
            th.setDaemon(true);
            return th;
        }));
        server.start();
        writeFile();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(file()); } catch (Exception ignore) { }
        }));
        BackupReceiver.log("control API listening on 127.0.0.1:" + port
                + " (token in " + file() + ")");
    }

    private void writeFile() throws IOException {
        String json = "{\"port\":" + port
                + ",\"token\":\"" + token + "\""
                + ",\"pid\":" + ProcessHandle.current().pid()
                + ",\"started_at_ms\":" + System.currentTimeMillis()
                + ",\"data_dir\":\"" + MiniJson.esc(r.dataDir.toString()) + "\"}";
        Files.createDirectories(r.dataDir);
        Files.writeString(file(), json, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(file(),
                    PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignore) { /* non-POSIX fs */ }
    }

    // ------------------------------------------------------------- plumbing

    private void dispatch(HttpExchange ex) {
        try {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            if ("OPTIONS".equals(method)) {
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                ex.getResponseHeaders().set("Access-Control-Allow-Headers",
                        "X-Control-Token, Content-Type");
                ex.sendResponseHeaders(204, -1);
                return;
            }
            String presented = ex.getRequestHeaders().getFirst("X-Control-Token");
            if (presented == null || !MessageDigest.isEqual(
                    presented.getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8))) {
                sendJson(ex, 401, "{\"ok\":false,\"error\":\"bad control token\"}");
                return;
            }
            route(ex, method, path);
        } catch (Exception e) {
            try {
                sendJson(ex, 500, "{\"ok\":false,\"error\":\""
                        + MiniJson.esc(String.valueOf(e)) + "\"}");
            } catch (Exception ignore) { }
        } finally {
            ex.close();
        }
    }

    private void route(HttpExchange ex, String method, String path) throws Exception {
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        if ("GET".equals(method) && path.equals("/status")) { status(ex); return; }
        if ("GET".equals(method) && path.equals("/devices")) { devices(ex); return; }
        if ("POST".equals(method) && path.startsWith("/devices/")
                && path.endsWith("/approve")) {
            String id = path.substring("/devices/".length(),
                    path.length() - "/approve".length());
            approve(ex, id);
            return;
        }
        if ("POST".equals(method) && path.startsWith("/devices/")
                && path.endsWith("/revoke")) {
            String id = path.substring("/devices/".length(),
                    path.length() - "/revoke".length());
            revoke(ex, id);
            return;
        }
        if ("GET".equals(method) && path.equals("/sessions")) {
            sessions(ex, parseInt(q.get("limit"), 50));
            return;
        }
        if ("GET".equals(method) && path.equals("/records")) {
            records(ex, parseInt(q.get("limit"), 50), parseInt(q.get("offset"), 0));
            return;
        }
        if ("GET".equals(method) && path.startsWith("/records/")) {
            String rest = path.substring("/records/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                long id = parseLong(rest.substring(0, slash), -1);
                String what = rest.substring(slash + 1);
                if (id >= 0 && what.equals("thumb")) { recordBytes(ex, id, true); return; }
                if (id >= 0 && what.equals("preview")) { recordBytes(ex, id, false); return; }
                if (id >= 0 && what.equals("intel")) { recordIntel(ex, id); return; }
            }
        }
        if ("GET".equals(method) && path.equals("/gallery/search")) {
            gallerySearch(ex, q.get("q"), parseInt(q.get("limit"), 50));
            return;
        }
        if ("GET".equals(method) && path.equals("/gallery/persons")) {
            galleryPersons(ex);
            return;
        }
        if (path.startsWith("/gallery/persons/")) {
            String rest = path.substring("/gallery/persons/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                long pid = parseLong(rest.substring(0, slash), -1);
                String what = rest.substring(slash + 1);
                if (pid >= 0 && "GET".equals(method) && what.equals("photos")) {
                    personPhotos(ex, pid, parseInt(q.get("limit"), 50),
                            parseInt(q.get("offset"), 0));
                    return;
                }
                if (pid >= 0 && "POST".equals(method) && what.equals("name")) {
                    personRename(ex, pid);
                    return;
                }
            }
        }
        if ("POST".equals(method) && path.equals("/intel/face/wipe")) {
            faceWipe(ex);
            return;
        }
        if ("GET".equals(method) && path.equals("/intel/status")) { intelStatus(ex); return; }
        if ("POST".equals(method) && path.equals("/intel/settings")) { intelSettings(ex); return; }
        if ("GET".equals(method) && path.equals("/progress")) { progress(ex); return; }
        if ("GET".equals(method) && path.equals("/logs")) {
            logs(ex, parseInt(q.get("tail"), 200));
            return;
        }
        if ("POST".equals(method) && path.equals("/account/login")) { login(ex); return; }
        if ("POST".equals(method) && path.equals("/account/qr-ticket")) { qrTicketCreate(ex); return; }
        if ("GET".equals(method) && path.startsWith("/account/qr-ticket/")) {
            qrTicketPoll(ex, path.substring("/account/qr-ticket/".length()),
                    q.get("secret"));
            return;
        }
        if ("POST".equals(method) && path.equals("/account/logout")) { logout(ex); return; }
        if ("POST".equals(method) && path.equals("/sync")) { sync(ex); return; }
        sendJson(ex, 404, "{\"ok\":false,\"error\":\"no such endpoint\"}");
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static int parseInt(String s, int dflt) {
        try { return s == null ? dflt : Integer.parseInt(s.trim()); }
        catch (Exception e) { return dflt; }
    }

    private static long parseLong(String s, long dflt) {
        try { return s == null ? dflt : Long.parseLong(s.trim()); }
        catch (Exception e) { return dflt; }
    }

    private void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private void sendBytes(HttpExchange ex, byte[] b, String contentType,
                           String extraKey, String extraVal) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        if (extraKey != null) ex.getResponseHeaders().set(extraKey, extraVal);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }

    private String body(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** 409 when an endpoint needs an account session the engine doesn't have. */
    private boolean needAccount(HttpExchange ex) throws IOException {
        if (r.acct != null) return true;
        sendJson(ex, 409, "{\"ok\":false,\"error\":\"no_account\","
                + "\"detail\":\"no saved session; POST /account/login first\"}");
        return false;
    }

    // ------------------------------------------------------------- endpoints

    private void status(HttpExchange ex) throws Exception {
        StringBuilder b = new StringBuilder("{\"ok\":true");
        b.append(",\"receiver\":{\"serving\":").append(BackupReceiver.currentServer != null)
         .append(",\"backup_port\":").append(r.port)
         .append(",\"bind\":").append(r.bind == null ? "null"
                 : "\"" + MiniJson.esc(r.bind) + "\"")
         .append(",\"target_dir\":\"").append(MiniJson.esc(r.targetRoot.toString()))
         .append("\",\"data_dir\":\"").append(MiniJson.esc(r.dataDir.toString()))
         .append("\",\"account_mode\":").append(r.accountMode)
         .append(",\"control_only\":").append(r.controlOnly).append('}');
        // mesh
        b.append(",\"mesh\":");
        if (r.sidecar == null) {
            b.append("{\"state\":\"off\"}");
        } else {
            b.append("{\"state\":\"").append(r.sidecar.isAlive() ? "up" : "down")
             .append("\",\"secure_mode\":").append(r.sidecar.secureModeActive())
             .append(",\"degraded\":").append(r.sidecar.degraded())
             .append(",\"last_failure\":").append(r.sidecar.lastFailureClass().isEmpty()
                     ? "null" : "\"" + MiniJson.esc(r.sidecar.lastFailureClass()) + "\"")
             .append(",\"peers\":").append(peersJson()).append('}');
        }
        // account + license + storage
        if (r.acct == null) {
            b.append(",\"account\":null");
        } else {
            long exp = r.store.licenseExpiresAtRo(r.acct.userId);
            String quota = r.store.getMetaRo("quota_bytes");
            Long[] disk = diskSpace(r.targetRoot);
            b.append(",\"account\":{\"account\":\"").append(MiniJson.esc(r.acct.account))
             .append("\",\"user_id\":\"").append(MiniJson.esc(r.acct.userId))
             .append("\",\"server\":\"").append(MiniJson.esc(r.acct.server))
             .append("\",\"network\":\"").append(MiniJson.esc(r.acct.networkName))
             .append("\",\"pc_ip\":\"").append(MiniJson.esc(r.acct.pcIp))
             .append("\",\"pc_device_id\":\"").append(MiniJson.esc(r.acct.pcDeviceId))
             .append("\"}")
             .append(",\"license_expires_at\":").append(exp < 0 ? "null" : Long.toString(exp))
             .append(",\"storage\":{\"used_bytes\":").append(r.store.filesBytesTotalRo(r.acct.userId))
             .append(",\"quota_bytes\":").append(quota == null ? "null" : quota)
             .append(",\"files\":").append(r.store.countFilesRo(r.acct.userId))
             .append(",\"disk_total_bytes\":").append(disk == null ? "null" : Long.toString(disk[0]))
             .append(",\"disk_free_bytes\":").append(disk == null ? "null" : Long.toString(disk[1]))
             .append('}')
             .append(",\"last_sync_ok_ms\":").append(r.lastSyncOkMs);
        }
        b.append(",\"server_time_ms\":").append(System.currentTimeMillis()).append('}');
        sendJson(ex, 200, b.toString());
    }

    /**
     * {total, usable} bytes of the volume holding p, or null when the
     * volume cannot be read — the desktop storage page is disk-based
     * (the license quota is gone: open-source/perpetual), so /status
     * reports real capacity and the UI never has to invent numbers.
     */
    private static Long[] diskSpace(Path p) {
        try {
            Path q = p;
            while (q != null && !Files.exists(q)) q = q.getParent();
            if (q == null) return null;
            FileStore fs = Files.getFileStore(q);
            return new Long[]{fs.getTotalSpace(), fs.getUsableSpace()};
        } catch (Exception e) {
            return null;
        }
    }

    /** peers 成功结果的缓存时长：/status 被壳 5 秒一轮询，每次 fork CLI 太浪费。 */
    private static final long PEERS_CACHE_MS = 8000;
    private volatile String peersCache;
    private volatile long peersCacheAtMs;

    /**
     * Best-effort peer view from the sidecar's easytier-cli RPC portal.
     * 成功结果缓存 PEERS_CACHE_MS（走查 #20）；失败（"null"）不缓存，
     * 下一次 /status 立即重试。
     */
    private String peersJson() {
        long now = System.currentTimeMillis();
        String cached = peersCache;
        if (cached != null && now - peersCacheAtMs < PEERS_CACHE_MS) return cached;
        String fresh = queryPeersJson();
        if (fresh.startsWith("[")) {
            peersCache = fresh;
            peersCacheAtMs = now;
        }
        return fresh;
    }

    private String queryPeersJson() {
        if (!BackupReceiver.onPath("easytier-cli")) return "null";
        Path tmp = null;
        try {
            tmp = Files.createTempFile("etpeerctl", ".txt");
            Process p = new ProcessBuilder("easytier-cli",
                    "--rpc-portal", "127.0.0.1:" + MeshSidecar.RPC_PORT, "peer")
                    .redirectOutput(tmp.toFile())
                    .redirectErrorStream(true)
                    .start();
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "null";
            }
            Pattern relay = Pattern.compile("relay\\((\\d+)\\)");
            StringBuilder b = new StringBuilder("[");
            boolean first = true;
            for (String line : Files.readAllLines(tmp, StandardCharsets.UTF_8)) {
                if (!line.contains("10.99.")) continue;
                String ip = null;
                for (String tok : line.split("\\s+")) {
                    if (tok.startsWith("10.99.")) { ip = tok; break; }
                }
                if (ip == null) continue;
                int cost;
                Matcher m = relay.matcher(line);
                if (m.find()) cost = Integer.parseInt(m.group(1));
                else if (line.contains("p2p")) cost = 1;
                else continue;
                if (!first) b.append(',');
                first = false;
                b.append("{\"ipv4\":\"").append(ip).append("\",\"cost\":").append(cost)
                 .append(",\"route\":\"").append(cost == 1 ? "p2p" : "relay").append("\"}");
            }
            return b.append(']').toString();
        } catch (Exception e) {
            return "null";
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignore) { }
        }
    }

    private void devices(HttpExchange ex) throws Exception {
        if (!needAccount(ex)) return;
        List<BackupReceiver.DeviceRow> rows = r.store.listDevicesRo(r.acct.userId);
        StringBuilder bound = new StringBuilder(), pending = new StringBuilder();
        for (BackupReceiver.DeviceRow d : rows) {
            String o = "{\"id\":\"" + MiniJson.esc(d.id)
                    + "\",\"name\":\"" + MiniJson.esc(d.name == null ? "" : d.name)
                    + "\",\"kind\":\"" + MiniJson.esc(d.kind == null ? "" : d.kind)
                    + "\",\"approved\":" + d.approved
                    + ",\"revoked\":" + d.revoked
                    + ",\"is_this_pc\":" + d.id.equals(r.acct.pcDeviceId) + "}";
            StringBuilder dst = (d.approved || d.revoked) ? bound : pending;
            if (dst.length() > 0) dst.append(',');
            dst.append(o);
        }
        sendJson(ex, 200, "{\"ok\":true,\"bound\":[" + bound + "],\"pending\":[" + pending + "]}");
    }

    private void approve(HttpExchange ex, String deviceId) throws Exception {
        if (!needAccount(ex)) return;
        try {
            String res = AccountLink.approveWithDevice(r.acct, deviceId);
            String syncNote = null;
            try {
                AccountLink.syncOnce(r.acct, r.store);
                r.lastSyncOkMs = System.currentTimeMillis();
            } catch (Exception e) {
                syncNote = e.getMessage();
            }
            StringBuilder b = new StringBuilder("{\"ok\":true,\"result\":");
            if (res != null && res.trim().startsWith("{")) b.append(res.trim());
            else b.append('"').append(MiniJson.esc(res == null ? "" : res)).append('"');
            if (syncNote != null) {
                b.append(",\"sync_warning\":\"").append(MiniJson.esc(syncNote)).append('"');
            }
            sendJson(ex, 200, b.append('}').toString());
        } catch (Exception e) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\""
                    + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    private void revoke(HttpExchange ex, String deviceId) throws Exception {
        if (!needAccount(ex)) return;
        try {
            String res = AccountLink.revokeWithSession(r.acct, deviceId);
            try {
                AccountLink.syncOnce(r.acct, r.store);
                r.lastSyncOkMs = System.currentTimeMillis();
            } catch (Exception ignore) { /* local view refreshes on next sync */ }
            StringBuilder b = new StringBuilder("{\"ok\":true,\"result\":");
            if (res != null && res.trim().startsWith("{")) b.append(res.trim());
            else b.append('"').append(MiniJson.esc(res == null ? "" : res)).append('"');
            sendJson(ex, 200, b.append('}').toString());
        } catch (AccountLink.SessionDead e) {
            sendJson(ex, 401, "{\"ok\":false,\"error\":\"session_expired\","
                    + "\"detail\":\"" + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\""
                    + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    /**
     * Live backup progress per active device (2026-10-31): the Tauri
     * shell polls this at 1.5 s to drive the real-time backup-progress
     * banner on the overview page. Snapshots the in-memory progressByDir
     * map; each active device carries its current manifest round, the
     * in-flight file's path/bytes, session-level ok/skipped/failed
     * counters, and the last-updated timestamp so the shell can decay
     * a stalled session into "idle" without waiting for the worker
     * thread to clear it.
     */
    private void progress(HttpExchange ex) throws Exception {
        // 顺带清理 endBackup 留下的 done 条目（保留 30 秒供壳读终态）。
        long purgeNow = System.currentTimeMillis();
        r.progressByDir.values().removeIf(
                p -> "done".equals(p.state) && purgeNow - p.updatedAtMs > 30_000);
        StringBuilder b = new StringBuilder("{\"ok\":true,\"devices\":[");
        boolean first = true;
        for (BackupReceiver.Progress p : r.progressByDir.values()) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"device_id\":\"")
             .append(MiniJson.esc(p.deviceId)).append("\",\"device_name\":\"")
             .append(MiniJson.esc(p.deviceName)).append("\",\"state\":\"")
             .append(MiniJson.esc(p.state)).append("\",\"round_index\":")
             .append(p.roundIndex).append(",\"round_total\":")
             .append(p.roundTotal).append(",\"round_file_index\":")
             .append(p.roundFileIndex).append(",\"round_file_total\":")
             .append(p.roundFileTotal).append(",\"round_bytes_done\":")
             .append(p.roundBytesDone).append(",\"round_bytes_total\":")
             .append(p.roundBytesTotal).append(",\"session_bytes_ok\":")
             .append(p.sessionBytesOk).append(",\"session_bytes_skipped\":")
             .append(p.sessionBytesSkipped).append(",\"session_bytes_failed\":")
             .append(p.sessionBytesFailed).append(",\"files_ok\":")
             .append(p.filesOk).append(",\"files_skipped\":")
             .append(p.filesSkipped).append(",\"files_failed\":")
             .append(p.filesFailed).append(",\"current_path\":\"")
             .append(MiniJson.esc(p.currentPath)).append("\",\"updated_at_ms\":")
             .append(p.updatedAtMs).append("}");
        }
        sendJson(ex, 200, b.append("]} ").toString());
    }

    private void sessions(HttpExchange ex, int limit) throws Exception {
        List<String[]> rows = r.store.listSessionsRo(Math.max(1, Math.min(limit, 200)));
        StringBuilder b = new StringBuilder("{\"ok\":true,\"sessions\":[");
        boolean first = true;
        for (String[] s : rows) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"ts\":").append(s[0])
             .append(",\"device_id\":\"").append(MiniJson.esc(s[1]))
             .append("\",\"files_ok\":").append(s[2])
             .append(",\"bytes\":").append(s[3])
             .append(",\"result\":\"").append(MiniJson.esc(s[4])).append("\"}");
        }
        sendJson(ex, 200, b.append("]}").toString());
    }

    private void records(HttpExchange ex, int limit, int offset) throws Exception {
        if (!needAccount(ex)) return;
        limit = Math.max(1, Math.min(limit, 200));
        offset = Math.max(0, offset);
        List<BackupReceiver.FileRow> rows =
                r.store.listFilesPageRo(r.acct.userId, limit, offset);
        int total = r.store.countFilesRo(r.acct.userId);
        // 照片智能一期增补：本页的 photo_meta 批量取（只读连接），
        // 列表只带 taken_at / has_location / city 三个角标字段，
        // 坐标明细只在 /records/{id}/intel 里给。
        List<Long> pageIds = new ArrayList<>();
        for (BackupReceiver.FileRow f : rows) pageIds.add(f.id);
        Map<Long, BackupReceiver.PhotoMeta> metas = r.store.photoMetasRo(pageIds);
        StringBuilder b = new StringBuilder("{\"ok\":true,\"total\":").append(total)
                .append(",\"records\":[");
        boolean first = true;
        for (BackupReceiver.FileRow f : rows) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"id\":").append(f.id)
             .append(",\"device_id\":\"").append(MiniJson.esc(f.deviceId))
             .append("\",\"path\":\"").append(MiniJson.esc(f.relPath))
             .append("\",\"size\":").append(f.size)
             .append(",\"sha256\":\"").append(f.sha256)
             .append("\",\"backed_at\":").append(f.backedAt)
             .append(",\"integrity\":\"").append(MiniJson.esc(f.integrity))
             .append("\",\"thumb\":").append(f.thumb != null)
             .append(",\"kind\":\"").append(kindOf(f.relPath))
             .append("\",\"mime\":\"").append(mimeOf(f.relPath)).append("\"");
            BackupReceiver.PhotoMeta pm = metas.get(f.id);
            b.append(",\"taken_at\":")
             .append(pm != null && pm.takenAt != null ? String.valueOf(pm.takenAt) : "null")
             .append(",\"has_location\":")
             .append(pm != null && pm.lat != null && pm.lon != null);
            if (pm != null && pm.city != null) {
                b.append(",\"city\":\"").append(MiniJson.esc(pm.city)).append("\"");
            }
            b.append('}');
        }
        sendJson(ex, 200, b.append("]}").toString());
    }

    /**
     * GET /records/{id}/intel — 照片智能一期：单文件的 photo_meta
     * 全量 + exif 阶段状态。meta 还没生成（未分析）时 meta=null、
     * exif_status=null，前端据此静默不显示「拍摄信息」。
     */
    private void recordIntel(HttpExchange ex, long id) throws Exception {
        if (!needAccount(ex)) return;
        BackupReceiver.FileRow f = r.store.findFileByIdRo(id);
        if (f == null || !f.userId.equals(r.acct.userId)) {
            sendJson(ex, 404, "{\"ok\":false,\"error\":\"no such record\"}");
            return;
        }
        BackupReceiver.PhotoMeta pm = r.store.getPhotoMetaRo(id);
        String[] st = r.store.getAnalysisStateRo(id, PhotoIntel.STAGE_EXIF);
        StringBuilder b = new StringBuilder("{\"ok\":true,\"id\":").append(id);
        b.append(",\"exif_status\":");
        if (st == null) b.append("null");
        else b.append("\"").append(MiniJson.esc(st[0])).append("\"");
        if (st != null && st[1] != null) {
            b.append(",\"exif_error\":\"").append(MiniJson.esc(st[1])).append("\"");
        }
        if (pm == null) {
            b.append(",\"meta\":null");
        } else {
            b.append(",\"meta\":{\"taken_at\":")
             .append(pm.takenAt == null ? "null" : String.valueOf(pm.takenAt))
             .append(",\"lat\":").append(pm.lat == null ? "null" : pm.lat.toString())
             .append(",\"lon\":").append(pm.lon == null ? "null" : pm.lon.toString())
             .append(",\"city\":");
            if (pm.city == null) b.append("null");
            else b.append("\"").append(MiniJson.esc(pm.city)).append("\"");
            b.append(",\"camera\":");
            if (pm.camera == null) b.append("null");
            else b.append("\"").append(MiniJson.esc(pm.camera)).append("\"");
            b.append(",\"width\":").append(pm.width == null ? "null" : String.valueOf(pm.width))
             .append(",\"height\":").append(pm.height == null ? "null" : String.valueOf(pm.height))
             .append(",\"orientation\":")
             .append(pm.orientation == null ? "null" : String.valueOf(pm.orientation))
             .append('}');
        }
        // 照片智能二期增补：ocr 阶段状态 + 文本摘要（前 200 字）。
        String[] ost = r.store.getAnalysisStateRo(id, PhotoIntel.STAGE_OCR);
        b.append(",\"ocr_status\":");
        if (ost == null) b.append("null");
        else b.append("\"").append(MiniJson.esc(ost[0])).append("\"");
        if (ost != null && ost[1] != null) {
            b.append(",\"ocr_error\":\"").append(MiniJson.esc(ost[1])).append("\"");
        }
        String[] pt = r.store.getPhotoTextRo(id);
        if (pt == null || pt[0] == null) {
            b.append(",\"ocr_text\":null}");
        } else {
            String summary = pt[0].length() > 200 ? pt[0].substring(0, 200) : pt[0];
            b.append(",\"ocr_text\":\"").append(MiniJson.esc(summary)).append("\"}");
        }
        sendJson(ex, 200, b.toString());
    }

    /**
     * GET /gallery/search?q=<词>&limit=50 — 照片智能二期：搜图中
     * 文字（Store 内按词长选 FTS5/LIKE）。返回命中文件的
     * id/path/taken_at + 带方括号标注的文本片段 snippet。
     */
    private void gallerySearch(HttpExchange ex, String query, int limit) throws Exception {
        if (!needAccount(ex)) return;
        limit = Math.max(1, Math.min(limit, 200));
        String q = query == null ? "" : query;
        List<BackupReceiver.Store.TextHit> hits =
                r.store.searchPhotoTextRo(q, limit, r.acct.userId);
        StringBuilder b = new StringBuilder("{\"ok\":true,\"query\":\"")
                .append(MiniJson.esc(q)).append("\",\"hits\":[");
        boolean first = true;
        for (BackupReceiver.Store.TextHit h : hits) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"id\":").append(h.fileId)
             .append(",\"path\":\"").append(MiniJson.esc(h.relPath)).append("\"")
             .append(",\"taken_at\":")
             .append(h.takenAt == null ? "null" : String.valueOf(h.takenAt))
             .append(",\"snippet\":\"").append(MiniJson.esc(h.snippet)).append("\"}");
        }
        sendJson(ex, 200, b.append("]}").toString());
    }

    /**
     * GET /gallery/persons — 照片智能三期：本账号人物列表（账号
     * 口径：跨设备聚合）。hidden 的不列，按脸数降序。只回聚合
     * 信息（id/名字/脸数/封面文件与脸框），embedding 绝不下发。
     */
    private void galleryPersons(HttpExchange ex) throws Exception {
        if (!needAccount(ex)) return;
        List<BackupReceiver.PersonRow> persons =
                r.store.listPersonsRo(r.acct.userId, null);
        StringBuilder b = new StringBuilder("{\"ok\":true,\"persons\":[");
        boolean first = true;
        for (BackupReceiver.PersonRow p : persons) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"id\":").append(p.id).append(",\"name\":");
            if (p.name == null) b.append("null");
            else b.append('\"').append(MiniJson.esc(p.name)).append('\"');
            b.append(",\"count\":").append(p.count)
             .append(",\"cover_file_id\":")
             .append(p.coverFileId == null ? "null" : String.valueOf(p.coverFileId))
             .append(",\"cover_bbox\":")
             .append(p.coverBbox == null ? "null" : p.coverBbox)
             .append('}');
        }
        sendJson(ex, 200, b.append("]}").toString());
    }

    /**
     * GET /gallery/persons/{id}/photos?limit&offset — 某人物在本
     * 账号下的文件列表，行形状与 /records 完全一致（复用其字段
     * 拼装，故这里单独一份同口径代码），前端两个列表可共用渲染。
     */
    private void personPhotos(HttpExchange ex, long personId, int limit, int offset)
            throws Exception {
        if (!needAccount(ex)) return;
        limit = Math.max(1, Math.min(limit, 200));
        offset = Math.max(0, offset);
        List<BackupReceiver.FileRow> rows =
                r.store.listPersonFilesPageRo(personId, r.acct.userId, limit, offset);
        int total = r.store.countPersonFilesRo(personId, r.acct.userId);
        List<Long> pageIds = new ArrayList<>();
        for (BackupReceiver.FileRow f : rows) pageIds.add(f.id);
        Map<Long, BackupReceiver.PhotoMeta> metas = r.store.photoMetasRo(pageIds);
        StringBuilder b = new StringBuilder("{\"ok\":true,\"total\":").append(total)
                .append(",\"records\":[");
        boolean first = true;
        for (BackupReceiver.FileRow f : rows) {
            if (!first) b.append(',');
            first = false;
            b.append("{\"id\":").append(f.id)
             .append(",\"device_id\":\"").append(MiniJson.esc(f.deviceId))
             .append("\",\"path\":\"").append(MiniJson.esc(f.relPath))
             .append("\",\"size\":").append(f.size)
             .append(",\"sha256\":\"").append(f.sha256)
             .append("\",\"backed_at\":").append(f.backedAt)
             .append(",\"integrity\":\"").append(MiniJson.esc(f.integrity))
             .append("\",\"thumb\":").append(f.thumb != null)
             .append(",\"kind\":\"").append(kindOf(f.relPath))
             .append("\",\"mime\":\"").append(mimeOf(f.relPath)).append("\"");
            BackupReceiver.PhotoMeta pm = metas.get(f.id);
            b.append(",\"taken_at\":")
             .append(pm != null && pm.takenAt != null ? String.valueOf(pm.takenAt) : "null")
             .append(",\"has_location\":")
             .append(pm != null && pm.lat != null && pm.lon != null);
            if (pm != null && pm.city != null) {
                b.append(",\"city\":\"").append(MiniJson.esc(pm.city)).append("\"");
            }
            b.append('}');
        }
        sendJson(ex, 200, b.append("]}").toString());
    }

    /**
     * POST /gallery/persons/{id}/name {name} — 给人物改名。命名
     * 只由用户显式提交（系统不做任何自动命名）；空名清回未命名，
     * 长度上限 64 字。本账号下查无此人物回 404。
     */
    private void personRename(HttpExchange ex, long personId) throws Exception {
        if (!needAccount(ex)) return;
        String name = MiniJson.str(body(ex), "name");
        if (name != null) {
            name = name.trim();
            if (name.isEmpty()) name = null;
            else if (name.length() > 64) name = name.substring(0, 64);
        }
        boolean ok = r.store.renamePersonForUser(personId, r.acct.userId, name);
        if (!ok) {
            sendJson(ex, 404, "{\"ok\":false,\"error\":\"no such person\"}");
            return;
        }
        sendJson(ex, 200, "{\"ok\":true}");
    }

    /**
     * POST /intel/face/wipe — 一键清除人脸数据（设计 §4.3）：删
     * faces/persons 全部行、清 face 阶段状态并把人脸开关置关，
     * 同时作废进程内的聚类质心缓存。回删除计数。
     */
    private void faceWipe(HttpExchange ex) throws Exception {
        if (!needAccount(ex)) return;
        int[] n = r.store.wipeFaceData();
        r.invalidateFaceClusterCache();
        sendJson(ex, 200, "{\"ok\":true,\"faces\":" + n[0] + ",\"persons\":" + n[1] + "}");
    }

    /**
     * GET /intel/status — 照片智能各阶段进度：每阶段 done/failed/
     * skipped 计数 + pending（尚无该阶段状态行的文件数；ocr/face
     * 的 pending 只数图片，与补跑口径一致）。外加两期开关当前值。
     */
    private void intelStatus(HttpExchange ex) throws Exception {
        StringBuilder b = new StringBuilder("{\"ok\":true,\"stages\":{");
        appendStageCounts(b, PhotoIntel.STAGE_EXIF);
        b.append(',');
        appendStageCounts(b, PhotoIntel.STAGE_OCR);
        b.append(',');
        appendStageCounts(b, PhotoIntel.STAGE_FACE);
        String v = r.store.getMetaRo("intel.ocr.enabled");
        boolean ocrOn = v == null || !("0".equals(v.trim())
                || "false".equalsIgnoreCase(v.trim()));
        String fv = r.store.getMetaRo("intel.face.enabled");
        boolean faceOn = fv == null || !("0".equals(fv.trim())
                || "false".equalsIgnoreCase(fv.trim()));
        b.append("},\"ocr_enabled\":").append(ocrOn)
         .append(",\"face_enabled\":").append(faceOn).append('}');
        sendJson(ex, 200, b.toString());
    }

    /**
     * POST /intel/settings {ocr_enabled?:bool, face_enabled?:bool} —
     * 照片智能开关写入（Store meta 键 intel.ocr.enabled /
     * intel.face.enabled，写 "1"=开、"0"=关，与 BackupReceiver 读取
     * 侧口径一致：缺省/非 "0"/"false" 均为开）。只写本次请求给出
     * 的键，两键都不给则只回状态不写。响应与 GET /intel/status
     * 同形状，前端一次往返即可刷新整块设置区。
     */
    private void intelSettings(HttpExchange ex) throws Exception {
        String b = body(ex);
        Boolean ocr = jsonBool(b, "ocr_enabled");
        Boolean face = jsonBool(b, "face_enabled");
        if (ocr != null) r.store.setMeta("intel.ocr.enabled", ocr ? "1" : "0");
        if (face != null) r.store.setMeta("intel.face.enabled", face ? "1" : "0");
        intelStatus(ex);
    }

    /** 宽松取 JSON 对象里的布尔键（MiniJson 无布尔解析，这里按字面量扫）。 */
    private static Boolean jsonBool(String json, String key) {
        if (json == null) return null;
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        int colon = json.indexOf(':', i + key.length() + 2);
        if (colon < 0) return null;
        int j = colon + 1;
        while (j < json.length() && Character.isWhitespace(json.charAt(j))) j++;
        if (json.startsWith("true", j)) return Boolean.TRUE;
        if (json.startsWith("false", j)) return Boolean.FALSE;
        return null;
    }

    private void appendStageCounts(StringBuilder b, String stage) throws Exception {
        Map<String, Integer> counts = r.store.analysisCountsRo(stage);
        b.append('"').append(stage).append("\":{\"done\":")
         .append(counts.getOrDefault("done", 0))
         .append(",\"failed\":").append(counts.getOrDefault("failed", 0))
         .append(",\"skipped\":").append(counts.getOrDefault("skipped", 0))
         .append(",\"pending\":").append(r.store.intelPendingRo(stage))
         .append('}');
    }

    private void recordBytes(HttpExchange ex, long id, boolean thumbOnly) throws Exception {
        BackupReceiver.FileRow f = r.store.findFileByIdRo(id);
        if (f == null) {
            sendJson(ex, 404, "{\"ok\":false,\"error\":\"no such record\"}");
            return;
        }
        Path thumbPath = null;
        if (f.thumb != null) {
            Path name = Paths.get(f.thumb).getFileName();
            if (name != null) thumbPath = r.dataDir.resolve("thumbs").resolve(name);
        }
        boolean hasThumb = thumbPath != null && Files.isRegularFile(thumbPath);
        if (thumbOnly) {
            if (!hasThumb) {
                sendJson(ex, 404, "{\"ok\":false,\"error\":\"no thumbnail\"}");
                return;
            }
            sendBytes(ex, Files.readAllBytes(thumbPath), "image/jpeg", null, null);
            return;
        }
        // preview: full bytes for web-renderable images; poster frame for
        // videos; the JPEG thumb stands in for HEIC (WebKit cannot render it).
        String kind = kindOf(f.relPath);
        String mime = mimeOf(f.relPath);
        if (kind.equals("image") && !mime.equals("image/heic") && !mime.equals("image/heif")) {
            Path stored = BackupReceiver.safeResolve(r.targetRoot.resolve("users")
                    .resolve(f.userId).resolve("devices").resolve(f.deviceId), f.relPath);
            if (stored == null || !Files.isRegularFile(stored)) {
                sendJson(ex, 404, "{\"ok\":false,\"error\":\"stored file missing\"}");
                return;
            }
            sendBytes(ex, Files.readAllBytes(stored), mime, null, null);
            return;
        }
        if (hasThumb) {
            sendBytes(ex, Files.readAllBytes(thumbPath), "image/jpeg",
                    "X-Preview-Fallback", "thumb");
            return;
        }
        sendJson(ex, 404, "{\"ok\":false,\"error\":\"no preview available\"}");
    }

    private void logs(HttpExchange ex, int tail) throws IOException {
        List<String> lines = BackupReceiver.logTail(Math.max(1, Math.min(tail, 400)));
        StringBuilder b = new StringBuilder("{\"ok\":true,\"lines\":[");
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) b.append(',');
            b.append('"').append(MiniJson.esc(lines.get(i))).append('"');
        }
        sendJson(ex, 200, b.append("]}").toString());
    }

    private void login(HttpExchange ex) throws Exception {
        String json = body(ex);
        String server = MiniJson.str(json, "server");
        String account = MiniJson.str(json, "account");
        String password = MiniJson.str(json, "password");
        if (server == null || server.isEmpty()) server = BackupReceiver.DEFAULT_SERVER;
        if (account == null || password == null || account.isEmpty() || password.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"account and password are required\"}");
            return;
        }
        try {
            r.loadOrCreateKeys();
            AccountLink.State st = AccountLink.loginFlow(r.dataDir, r.store,
                    server, account, password, r.pubkeyB64(), null);
            r.acct = st;
            r.accountMode = true;
            BackupReceiver.log("control API: login ok for " + st.account
                    + " (user " + st.userId + "); engine restart required to serve under it");
            sendJson(ex, 200, "{\"ok\":true,\"restart_required\":true"
                    + ",\"user_id\":\"" + MiniJson.esc(st.userId)
                    + "\",\"account\":\"" + MiniJson.esc(st.account)
                    + "\",\"network\":\"" + MiniJson.esc(st.networkName) + "\"}");
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            int code = msg.contains("401") ? 401 : msg.contains("403") ? 403 : 502;
            sendJson(ex, code, "{\"ok\":false,\"error\":\"" + MiniJson.esc(msg) + "\"}");
        }
    }

    /** Server the in-flight QR ticket was created against (the poll must
     *  hit the same service; the QR payload carries it for the phone). */
    private volatile String qrTicketServer;

    /**
     * 扫码登录 step 1 (design v1.4): create a one-time pc-login ticket at
     * the account service and hand the shell everything it renders —
     * the QR payload is ONLY {t, s, srv} (no credential material), the
     * countdown runs off expires_at_ms.
     */
    private void qrTicketCreate(HttpExchange ex) throws Exception {
        if (r.acct != null) {
            sendJson(ex, 409, "{\"ok\":false,\"error\":\"already_logged_in\"}");
            return;
        }
        String json = body(ex);
        String server = MiniJson.str(json, "server");
        if (server == null || server.isEmpty()) server = BackupReceiver.DEFAULT_SERVER;
        server = AccountLink.normalize(server);
        String hostname;
        try {
            hostname = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            hostname = "niubackup-pc";
        }
        try {
            String[] t = AccountLink.createPcLoginTicket(server, hostname,
                    AccountLink.deviceUuid(r.dataDir));
            if (t[0] == null || t[1] == null) {
                sendJson(ex, 502, "{\"ok\":false,\"error\":\"ticket response incomplete\"}");
                return;
            }
            qrTicketServer = server;
            long expMs = normalizeExpires(t[2]);
            String payload = "{\"t\":\"" + MiniJson.esc(t[0])
                    + "\",\"s\":\"" + MiniJson.esc(t[1])
                    + "\",\"srv\":\"" + MiniJson.esc(server) + "\"}";
            sendJson(ex, 200, "{\"ok\":true,\"ticket_id\":\"" + MiniJson.esc(t[0])
                    + "\",\"secret\":\"" + MiniJson.esc(t[1])
                    + "\",\"expires_at_ms\":" + expMs
                    + ",\"server\":\"" + MiniJson.esc(server)
                    + "\",\"qr_payload\":\"" + MiniJson.esc(payload) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\""
                    + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    /** expires_at arrives as epoch ms, epoch s, or an ISO-8601 string. */
    private static long normalizeExpires(String raw) {
        if (raw != null && !raw.isEmpty()) {
            try {
                long n = Long.parseLong(raw.trim());
                return n < 10_000_000_000L ? n * 1000 : n;
            } catch (NumberFormatException ignore) { }
            try {
                return Instant.parse(raw.trim()).toEpochMilli();
            } catch (Exception ignore) { }
        }
        // Contract lifetime is 2 minutes; fall back to exactly that.
        return System.currentTimeMillis() + 120_000;
    }

    /** The object literal containing "device_token" (top-level or nested). */
    private static String credsObject(String bodyJson) {
        int i = bodyJson.indexOf("\"device_token\"");
        if (i < 0) return null;
        int start = bodyJson.lastIndexOf('{', i);
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int j = start; j < bodyJson.length(); j++) {
            char c = bodyJson.charAt(j);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; continue; }
            if (c == '{') depth++;
            if (c == '}') {
                depth--;
                if (depth == 0) return bodyJson.substring(start, j + 1);
            }
        }
        return null;
    }

    /**
     * 扫码登录 step 2: poll the ticket. Non-approved states pass through
     * ({status}); on approved the engine immediately runs the QR login
     * flow — persisting account.json via the same shape as password
     * login — and answers restart_required so the shell restarts the
     * engine under the new identity.
     */
    private void qrTicketPoll(HttpExchange ex, String ticketId, String secret) throws Exception {
        if (secret == null || secret.isEmpty()) {
            sendJson(ex, 400, "{\"ok\":false,\"error\":\"secret required\"}");
            return;
        }
        String server = qrTicketServer != null ? qrTicketServer
                : (r.acct != null ? r.acct.server : BackupReceiver.DEFAULT_SERVER);
        AccountLink.ApiResult res;
        try {
            res = AccountLink.pcLoginTicketStatus(server, ticketId, secret);
        } catch (Exception e) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\""
                    + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
            return;
        }
        if (res.status == 404 || res.status == 410) {
            sendJson(ex, 200, "{\"ok\":true,\"status\":\"expired\"}");
            return;
        }
        if (!res.ok()) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\"ticket poll HTTP "
                    + res.status + "\"}");
            return;
        }
        String st = MiniJson.str(res.body, "status");
        if (st == null) st = "pending";
        if (!"approved".equals(st)) {
            sendJson(ex, 200, "{\"ok\":true,\"status\":\"" + MiniJson.esc(st) + "\"}");
            return;
        }
        String creds = credsObject(res.body);
        if (creds == null) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\"approved but no credentials\"}");
            return;
        }
        try {
            r.loadOrCreateKeys();
            AccountLink.State state = AccountLink.qrLoginFlow(
                    r.dataDir, r.store, server, creds, null);
            r.acct = state;
            r.accountMode = true;
            qrTicketServer = null;
            BackupReceiver.log("control API: QR login ok for " + state.account
                    + " (user " + state.userId + "); engine restart required");
            sendJson(ex, 200, "{\"ok\":true,\"status\":\"approved\",\"restart_required\":true"
                    + ",\"user_id\":\"" + MiniJson.esc(state.userId)
                    + "\",\"account\":\"" + MiniJson.esc(state.account)
                    + "\",\"network\":\"" + MiniJson.esc(state.networkName) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\""
                    + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    private void logout(HttpExchange ex) throws IOException {
        AccountLink.State st = r.acct;
        if (st == null) st = AccountLink.load(r.dataDir);
        if (st != null) AccountLink.logoutSession(st);
        r.acct = null;
        BackupReceiver.log("control API: logged out (saved session wiped)");
        sendJson(ex, 200, "{\"ok\":true,\"restart_required\":true}");
    }

    private void sync(HttpExchange ex) throws Exception {
        if (!needAccount(ex)) return;
        try {
            String summary = AccountLink.syncOnce(r.acct, r.store);
            r.lastSyncOkMs = System.currentTimeMillis();
            BackupReceiver.log("control API sync: " + summary);
            sendJson(ex, 200, "{\"ok\":true,\"summary\":\""
                    + MiniJson.esc(summary) + "\"}");
        } catch (Exception e) {
            sendJson(ex, 502, "{\"ok\":false,\"error\":\""
                    + MiniJson.esc(String.valueOf(e.getMessage())) + "\"}");
        }
    }

    // ------------------------------------------------------------- media types

    static String kindOf(String path) {
        String ext = extOf(path);
        switch (ext) {
            case "jpg": case "jpeg": case "png": case "gif": case "bmp":
            case "webp": case "heic": case "heif":
                return "image";
            case "mp4": case "mov": case "mkv": case "avi": case "webm":
            case "3gp": case "m4v":
                return "video";
            default:
                return "other";
        }
    }

    static String mimeOf(String path) {
        switch (extOf(path)) {
            case "jpg": case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "bmp": return "image/bmp";
            case "webp": return "image/webp";
            case "heic": return "image/heic";
            case "heif": return "image/heif";
            case "mp4": case "m4v": return "video/mp4";
            case "mov": return "video/quicktime";
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "avi": return "video/x-msvideo";
            case "3gp": return "video/3gpp";
            default: return "application/octet-stream";
        }
    }

    private static String extOf(String path) {
        String name = path == null ? "" : path;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
