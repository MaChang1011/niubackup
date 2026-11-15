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
 * AccountLink — the receiver's client for the M4b account service (M4c).
 *
 * Bootstrap is the only password moment: {@link #loginFlow} logs in with the
 * account credentials, registers (or reuses) this PC as a pc device — sending
 * the receipt-signing public key — and persists everything later steps need
 * into &lt;dataDir&gt;/account.json (mode 600): user id, PC device id + token,
 * refresh token, and the mesh provisioning (per-user network name/secret +
 * public node). Registration is approval (login-is-network, 2026-10-31);
 * the historical self-approve call in loginFlow is a legacy no-op.
 * (QR login — the phone approving a ticket that makes the service register
 * this PC — lands on the same device row and account.json shape.)
 *
 * After bootstrap everything runs on the PC device token: device list,
 * license, provisioning, and the (now no-op) approve call.
 * {@link #syncOnce} merges the service view into the receiver's local SQLite:
 * approved/revoked flags and the license land in the same tables the M4a
 * standalone mode uses, so HELLO validation is identical afterwards. Token
 * hashes are NOT synced (the API never exposes stored hashes); a device's
 * hash is learned by BackupReceiver.authenticateAccount after a successful
 * online /api/license/validate.
 */
final class AccountLink {

    static final String DEFAULT_PC_IP = "10.99.0.2";

    static final class State {
        String server, account, userId, pcDeviceId, pcDeviceToken, refreshToken;
        String networkName, networkSecret, publicNode, pcIp;
        transient Path dataDir;

        Path file() { return dataDir.resolve("account.json"); }

        void save() throws IOException {
            String json = "{"
                    + "\"server\":\"" + MiniJson.esc(server)
                    + "\",\"account\":\"" + MiniJson.esc(account)
                    + "\",\"user_id\":\"" + MiniJson.esc(userId)
                    + "\",\"pc_device_id\":\"" + MiniJson.esc(pcDeviceId)
                    + "\",\"pc_device_token\":\"" + MiniJson.esc(pcDeviceToken)
                    + "\",\"refresh_token\":\"" + MiniJson.esc(refreshToken == null ? "" : refreshToken)
                    + "\",\"network_name\":\"" + MiniJson.esc(networkName)
                    + "\",\"network_secret\":\"" + MiniJson.esc(networkSecret)
                    + "\",\"public_node\":\"" + MiniJson.esc(publicNode)
                    + "\",\"pc_ip\":\"" + MiniJson.esc(pcIp)
                    + "\"}";
            Files.createDirectories(dataDir);
            Files.writeString(file(), json, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignore) { /* non-POSIX fs */ }
        }
    }

    static State load(Path dataDir) {
        Path f = dataDir.resolve("account.json");
        if (!Files.isRegularFile(f)) return null;
        try {
            String json = Files.readString(f, StandardCharsets.UTF_8);
            State st = new State();
            st.dataDir = dataDir;
            st.server = MiniJson.str(json, "server");
            st.account = MiniJson.str(json, "account");
            st.userId = MiniJson.str(json, "user_id");
            st.pcDeviceId = MiniJson.str(json, "pc_device_id");
            st.pcDeviceToken = MiniJson.str(json, "pc_device_token");
            st.refreshToken = MiniJson.str(json, "refresh_token");
            st.networkName = MiniJson.str(json, "network_name");
            st.networkSecret = MiniJson.str(json, "network_secret");
            st.publicNode = MiniJson.str(json, "public_node");
            st.pcIp = MiniJson.str(json, "pc_ip");
            if (st.server == null || st.userId == null || st.pcDeviceToken == null) return null;
            if (st.pcIp == null) st.pcIp = DEFAULT_PC_IP;
            st.server = normalize(st.server);
            return st;
        } catch (Exception e) {
            return null;
        }
    }

    static String normalize(String server) {
        String s = server.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * This PC's persistent device identity (design §3.2): a random UUID
     * minted once into &lt;dataDir&gt;/device-identity.json (mode 600) and
     * NEVER deleted afterwards — in particular logoutSession removes only
     * account.json, so identity and session stay separate. Every device
     * registration (password login, QR ticket) presents this uuid and the
     * service upserts onto the same device row: re-login keeps the PC's
     * device number instead of minting a new one and revoking the old.
     * The identity dies only with the data dir itself (reinstall / wipe).
     */
    static String deviceUuid(Path dataDir) throws IOException {
        Path f = dataDir.resolve("device-identity.json");
        if (Files.isRegularFile(f)) {
            try {
                String uuid = MiniJson.str(Files.readString(f, StandardCharsets.UTF_8),
                        "device_uuid");
                if (uuid != null && !uuid.isBlank()) return uuid.trim();
            } catch (Exception ignore) { /* regenerate below */ }
        }
        String uuid = UUID.randomUUID().toString();
        Files.createDirectories(dataDir);
        Files.writeString(f, "{\"device_uuid\":\"" + uuid
                + "\",\"created_at_ms\":" + System.currentTimeMillis() + "}",
                StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignore) { /* non-POSIX fs */ }
        return uuid;
    }

    // ------------------------------------------------------------- HTTP core

    static final class ApiResult {
        final int status; final String body;
        ApiResult(int status, String body) { this.status = status; this.body = body; }
        boolean ok() { return status >= 200 && status < 300; }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    static ApiResult http(String method, String url, String bearer, String json)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json");
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if ("GET".equals(method)) {
            b.GET();
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(json == null ? "" : json));
        }
        HttpResponse<String> resp = HTTP.send(b.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new ApiResult(resp.statusCode(), resp.body());
    }

    static ApiResult http(State st, String method, String path, String bearer, String json)
            throws IOException, InterruptedException {
        return http(method, st.server + path, bearer, json);
    }

    static String requireOk(ApiResult r, String what) throws IOException {
        if (!r.ok()) throw new IOException(what + " failed: HTTP " + r.status + " " + r.body);
        return r.body;
    }

    // ------------------------------------------------------------- API calls

    /** POST /api/auth/login → {access, refresh}. */
    static String[] login(String server, String account, String password) throws Exception {
        ApiResult r = http("POST", normalize(server) + "/api/auth/login", null,
                "{\"account\":\"" + MiniJson.esc(account)
                        + "\",\"password\":\"" + MiniJson.esc(password) + "\"}");
        requireOk(r, "login");
        return new String[]{MiniJson.str(r.body, "access_token"),
                MiniJson.str(r.body, "refresh_token")};
    }

    /** Outcome of a session-restore attempt against the stored refresh token. */
    enum RefreshResult { OK, REJECTED, UNREACHABLE }

    /**
     * Session persistence (2026-10-31): POST /api/auth/refresh (rotating)
     * with the state's refresh token — the pair the server issued at login
     * (access 2 h, refresh 30 days, each refresh mints a fresh 30-day
     * refresh token, so a client that reaches the service at least once a
     * month stays signed in indefinitely; no password is ever stored).
     * OK: st.refreshToken replaced by the rotated one and account.json
     * re-saved. REJECTED: the server answered 401/403 — the session is dead
     * (refresh revoked/expired or the user disabled); the caller drops the
     * saved state and asks for the password again. UNREACHABLE: transport
     * failure or no refresh token stored — the session may still be fine,
     * keep the saved state untouched.
     */
    static RefreshResult refreshSession(State st) {
        if (st == null || st.refreshToken == null || st.refreshToken.isEmpty()) {
            return RefreshResult.UNREACHABLE;
        }
        ApiResult r;
        try {
            r = http("POST", st.server + "/api/auth/refresh", null,
                    "{\"refresh_token\":\"" + MiniJson.esc(st.refreshToken) + "\"}");
        } catch (Exception e) {
            return RefreshResult.UNREACHABLE;
        }
        if (r.status == 401 || r.status == 403) return RefreshResult.REJECTED;
        if (!r.ok()) return RefreshResult.UNREACHABLE;
        String next = MiniJson.str(r.body, "refresh_token");
        if (next == null || next.isEmpty()) return RefreshResult.UNREACHABLE;
        st.refreshToken = next;
        try {
            st.save();
        } catch (IOException ignore) { /* next launch retries with the old token */ }
        return RefreshResult.OK;
    }

    /**
     * Sign out: best-effort server-side revocation, then wipe the local
     * state file. /api/auth/logout revokes whatever bearer it is given;
     * presenting the refresh token kills the stored session (the access
     * half is short-lived and the PC never keeps one). After this returns,
     * this PC holds no account credential material until the next login.
     * The device identity (device-identity.json) is NOT touched: it is
     * not a credential, and keeping it is what lets the next login return
     * to the same server device row.
     */
    static void logoutSession(State st) {
        if (st == null) return;
        if (st.refreshToken != null && !st.refreshToken.isEmpty()) {
            try {
                http("POST", st.server + "/api/auth/logout", st.refreshToken, "");
            } catch (Exception ignore) { /* best effort */ }
        }
        try {
            Files.deleteIfExists(st.file());
        } catch (Exception ignore) { }
    }

    /** POST /api/license/validate (no bearer) → {valid, reason, expiresEpochMsOrNull}. */
    static String[] validate(String server, String deviceId, String token) throws Exception {
        long idNum;
        try {
            idNum = Long.parseLong(deviceId.trim());
        } catch (NumberFormatException e) {
            throw new IOException("device_id is not numeric: " + deviceId);
        }
        ApiResult r = http("POST", normalize(server) + "/api/license/validate", null,
                "{\"device_id\":" + idNum + ",\"device_token\":\"" + MiniJson.esc(token) + "\"}");
        requireOk(r, "validate");
        boolean valid = r.body.contains("\"valid\":true");
        String reason = MiniJson.str(r.body, "reason");
        String exp = MiniJson.str(r.body, "expires_at");
        String expMs = null;
        if (exp != null) {
            try { expMs = Long.toString(Instant.parse(exp).toEpochMilli()); }
            catch (Exception ignore) { }
        }
        return new String[]{valid ? "true" : "false", reason == null ? "" : reason, expMs};
    }

    /** GET /api/license → {expiresMs, maxPhones, maxPcs, quotaBytes, userId}. */
    static long[] license(State st, String bearer) throws Exception {
        ApiResult r = http(st, "GET", "/api/license", bearer, null);
        requireOk(r, "license");
        String exp = MiniJson.str(r.body, "expires_at");
        long expMs = exp == null ? -1 : Instant.parse(exp).toEpochMilli();
        return new long[]{expMs,
                MiniJson.num(r.body, "max_phones", 2),
                MiniJson.num(r.body, "max_pcs", 1),
                MiniJson.num(r.body, "quota_bytes", 0),
                MiniJson.num(r.body, "user_id", -1)};
    }

    /** GET /api/provisioning → {publicNode, networkName, networkSecret}. */
    static String[] provisioning(State st, String bearer) throws Exception {
        ApiResult r = http(st, "GET", "/api/provisioning", bearer, null);
        requireOk(r, "provisioning");
        return new String[]{MiniJson.str(r.body, "public_node"),
                MiniJson.str(r.body, "network_name"),
                MiniJson.str(r.body, "network_secret")};
    }

    /** GET /api/devices → rows {id, kind, name, approved, revoked}. */
    static List<String[]> listDevices(State st, String bearer) throws Exception {
        ApiResult r = http(st, "GET", "/api/devices", bearer, null);
        requireOk(r, "device list");
        List<String[]> out = new ArrayList<>();
        for (String obj : arrayObjects(r.body, "devices")) {
            out.add(new String[]{
                    Long.toString(MiniJson.num(obj, "id", -1)),
                    MiniJson.str(obj, "kind"),
                    MiniJson.str(obj, "name"),
                    Boolean.toString(obj.contains("\"approved\":true")),
                    Boolean.toString(obj.contains("\"revoked\":true"))});
        }
        return out;
    }

    /** Split a top-level JSON array field into its object literals. */
    static List<String> arrayObjects(String json, String key) {
        List<String> out = new ArrayList<>();
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return out;
        i = json.indexOf('[', i);
        if (i < 0) return out;
        int depth = 0, start = -1;
        boolean inStr = false, esc = false;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; continue; }
            if (c == '{') { if (depth == 0) start = j; depth++; }
            if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    out.add(json.substring(start, j + 1));
                    start = -1;
                }
            }
            if (c == ']' && depth == 0) break;
        }
        return out;
    }

    /** POST /api/devices/{id}/approve with the PC device token → response body. */
    static String approveWithDevice(State st, String deviceId) throws Exception {
        ApiResult r = http(st, "POST", "/api/devices/" + deviceId + "/approve",
                st.pcDeviceToken, "");
        if (!r.ok()) {
            throw new IOException("approve failed: HTTP " + r.status + " " + r.body);
        }
        return r.body;
    }

    /** The stored session is dead (refresh rejected): password required again. */
    static final class SessionDead extends Exception {
        SessionDead(String m) { super(m); }
    }

    // ------------------------------------------------------- QR pc-login

    /**
     * POST /api/pc-login/tickets {device_name, device_uuid} → {ticket_id,
     * secret, expires_at} (design v1.4 扫码登录）. The ticket is a one-time
     * login offer: the desktop renders {t, s, srv} as a QR code and the
     * account holder approves it from the phone. The device_uuid rides in
     * the ticket (never in the QR payload) so the approve upserts this
     * PC's existing device row. expires_at comes back raw — the control
     * API normalizes it for the frontend countdown.
     */
    static String[] createPcLoginTicket(String server, String deviceName,
                                        String deviceUuid) throws Exception {
        ApiResult r = http("POST", normalize(server) + "/api/pc-login/tickets", null,
                "{\"device_name\":\"" + MiniJson.esc(deviceName)
                        + "\",\"device_uuid\":\"" + MiniJson.esc(deviceUuid) + "\"}");
        requireOk(r, "pc-login ticket create");
        return new String[]{MiniJson.str(r.body, "ticket_id"),
                MiniJson.str(r.body, "secret"), MiniJson.str(r.body, "expires_at")};
    }

    /** GET /api/pc-login/tickets/{id}?secret= — raw passthrough (the
     *  caller interprets status / HTTP 404|410 = expired). */
    static ApiResult pcLoginTicketStatus(String server, String ticketId, String secret)
            throws IOException, InterruptedException {
        String url = normalize(server) + "/api/pc-login/tickets/"
                + URLEncoder.encode(ticketId, StandardCharsets.UTF_8)
                + "?secret=" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
        return http("GET", url, null, null);
    }

    /** A JSON field that may be encoded as a string or a bare number. */
    static String strOrNum(String json, String key) {
        String s = MiniJson.str(json, key);
        if (s != null) return s;
        long n = MiniJson.num(json, key, Long.MIN_VALUE);
        return n == Long.MIN_VALUE ? null : Long.toString(n);
    }

    /**
     * QR-login bootstrap: the phone approved a pc-login ticket and the
     * service registered THIS PC, handing back one-time credentials
     * {account, user_id, pc_device_id, device_token, refresh_token}.
     * Lands on exactly the account.json shape [loginFlow] produces, so
     * session persistence, sync and the mesh sidecar behave identically.
     *
     * The credentials are ONE-TIME (the ticket dies at approval), so the
     * state is saved BEFORE anything that can fail; provisioning + sync
     * are then best-effort — the periodic sync repairs them if the
     * service hiccups, because syncOnce itself re-fetches provisioning.
     */
    static State qrLoginFlow(Path dataDir, BackupReceiver.Store store, String server,
                             String credsJson, String pcIpOverride) throws Exception {
        State st = new State();
        st.dataDir = dataDir;
        st.server = normalize(server);
        st.account = MiniJson.str(credsJson, "account");
        st.userId = strOrNum(credsJson, "user_id");
        st.pcDeviceId = strOrNum(credsJson, "pc_device_id");
        st.pcDeviceToken = MiniJson.str(credsJson, "device_token");
        st.refreshToken = MiniJson.str(credsJson, "refresh_token");
        if (st.pcDeviceToken == null || st.userId == null || st.pcDeviceId == null) {
            throw new IOException("pc-login credentials incomplete");
        }
        st.pcIp = pcIpOverride != null ? pcIpOverride : DEFAULT_PC_IP;
        // Provisioning fills these in AFTER this first save (the one-time
        // credentials must land first); keep them non-null so save() never
        // serializes a null, whatever MiniJson variant is on the classpath.
        if (st.networkName == null) st.networkName = "";
        if (st.networkSecret == null) st.networkSecret = "";
        if (st.publicNode == null) st.publicNode = "";
        st.save();
        try {
            String[] prov = provisioning(st, st.pcDeviceToken);
            st.publicNode = prov[0];
            st.networkName = prov[1];
            st.networkSecret = prov[2];
            st.save();
        } catch (Exception e) {
            BackupReceiver.log("qr login: provisioning deferred (" + e.getMessage() + ")");
        }
        try {
            AccountLink.syncOnce(st, store);
        } catch (Exception e) {
            BackupReceiver.log("qr login: initial sync deferred (" + e.getMessage() + ")");
        }
        return st;
    }

    /**
     * Mint a short-lived account access token from the stored refresh token
     * (rotating it + re-saving, exactly like refreshSession). Some service
     * calls — device revoke — accept only an account session, not the PC
     * device token that approve/sync/provisioning run on.
     */
    static String accessViaRefresh(State st) throws Exception {
        if (st.refreshToken == null || st.refreshToken.isEmpty()) {
            throw new SessionDead("no refresh token stored");
        }
        ApiResult r = http("POST", st.server + "/api/auth/refresh", null,
                "{\"refresh_token\":\"" + MiniJson.esc(st.refreshToken) + "\"}");
        if (r.status == 401 || r.status == 403) {
            throw new SessionDead("refresh rejected: HTTP " + r.status);
        }
        requireOk(r, "refresh");
        String next = MiniJson.str(r.body, "refresh_token");
        if (next != null && !next.isEmpty()) {
            st.refreshToken = next;
            try { st.save(); } catch (IOException ignore) { }
        }
        String access = MiniJson.str(r.body, "access_token");
        if (access == null) throw new IOException("refresh returned no access_token");
        return access;
    }

    /**
     * POST /api/devices/{id}/revoke with an account session (see
     * accessViaRefresh — the device token gets a 401 here) → response body.
     */
    static String revokeWithSession(State st, String deviceId) throws Exception {
        String session = accessViaRefresh(st);
        ApiResult r = http(st, "POST", "/api/devices/" + deviceId + "/revoke",
                session, "");
        if (!r.ok()) {
            throw new IOException("revoke failed: HTTP " + r.status + " " + r.body);
        }
        return r.body;
    }

    // ------------------------------------------------------------- flows

    /**
     * Full bootstrap: password login → (reuse or register the PC device —
     * the service approves at registration since login-is-network; the
     * approve calls below are legacy no-ops kept for older services) →
     * provisioning → save account.json → one sync. Returns the state.
     */
    static State loginFlow(Path dataDir, BackupReceiver.Store store, String server,
                           String account, String password, String pubkeyB64,
                           String pcIpOverride) throws Exception {
        server = normalize(server);
        String[] pair = login(server, account, password);
        String session = pair[0];

        State st = new State();
        st.dataDir = dataDir;
        st.server = server;
        st.account = account;
        st.refreshToken = pair[1];

        long[] lic = license(st, session);
        st.userId = Long.toString(lic[4]);

        // Reuse a previous PC registration for this same server+account when
        // it is still live — the license caps PCs at 1, so re-registering
        // blindly would hit device_limit.
        State old = load(dataDir);
        boolean reused = false;
        if (old != null && old.server.equals(server) && old.account.equals(account)
                && old.pcDeviceId != null && old.pcDeviceToken != null) {
            try {
                for (String[] d : listDevices(old, old.pcDeviceToken)) {
                    if (d[0].equals(old.pcDeviceId) && !"true".equals(d[4])) {
                        st.pcDeviceId = old.pcDeviceId;
                        st.pcDeviceToken = old.pcDeviceToken;
                        st.pcIp = old.pcIp;
                        reused = true;
                        if (!"true".equals(d[3])) {
                            http(st, "POST", "/api/devices/" + st.pcDeviceId + "/approve",
                                    session, "");
                        }
                        break;
                    }
                }
            } catch (Exception ignore) { /* fall through to fresh registration */ }
        }
        if (!reused) {
            if (old != null && old.pcDeviceId != null && old.server.equals(server)
                    && old.account.equals(account)) {
                // Free the single PC slot held by our previous registration.
                try {
                    http(st, "POST", "/api/devices/" + old.pcDeviceId + "/revoke", session, "");
                } catch (Exception ignore) { }
            }
            String hostname;
            try {
                hostname = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                hostname = "niubackup-pc";
            }
            String regBody = "{\"kind\":\"pc\",\"name\":\"" + MiniJson.esc(hostname)
                    + "\",\"pc_pubkey\":\"" + MiniJson.esc(pubkeyB64)
                    + "\",\"device_uuid\":\"" + MiniJson.esc(deviceUuid(dataDir)) + "\"}";
            ApiResult r = http(st, "POST", "/api/devices/register", session, regBody);
            if (r.status == 409 && r.body.contains("device_limit")) {
                // Reinstall case: a previous registration of this user still
                // holds the single PC slot. The caller authenticated with the
                // account password, so reclaiming the slot is legitimate:
                // revoke the stale pc devices and retry once.
                for (String[] d : listDevices(st, session)) {
                    if ("pc".equals(d[1]) && !"true".equals(d[4])) {
                        http(st, "POST", "/api/devices/" + d[0] + "/revoke", session, "");
                    }
                }
                r = http(st, "POST", "/api/devices/register", session, regBody);
            }
            requireOk(r, "pc device register");
            st.pcDeviceId = Long.toString(MiniJson.num(r.body, "device_id", -1));
            st.pcDeviceToken = MiniJson.str(r.body, "device_token");
            ApiResult ap = http(st, "POST", "/api/devices/" + st.pcDeviceId + "/approve",
                    session, "");
            requireOk(ap, "pc device self-approve");
        }
        if (pcIpOverride != null) st.pcIp = pcIpOverride;
        if (st.pcIp == null) st.pcIp = DEFAULT_PC_IP;

        String[] prov = provisioning(st, st.pcDeviceToken);
        st.publicNode = prov[0];
        st.networkName = prov[1];
        st.networkSecret = prov[2];
        st.save();
        syncOnce(st, store);
        return st;
    }

    /**
     * One refresh cycle against the service: device states + license into the
     * local store, provisioning rotation pickup. Runs on the PC device token.
     */
    static String syncOnce(State st, BackupReceiver.Store store) throws Exception {
        List<String[]> devices = listDevices(st, st.pcDeviceToken);
        int approved = 0, pending = 0;
        for (String[] d : devices) {
            boolean ap = "true".equals(d[3]);
            boolean rv = "true".equals(d[4]);
            if (ap && !rv) approved++; else if (!rv) pending++;
            String hash = d[0].equals(st.pcDeviceId)
                    ? Hash.hex(BackupReceiver.sha256(st.pcDeviceToken)) : null;
            store.syncDevice(st.userId, d[0], d[2], d[1], ap, rv, hash);
        }
        long[] lic = license(st, st.pcDeviceToken);
        store.upsertLicense(st.userId, lic[0], (int) lic[1], (int) lic[2]);
        store.setMeta("quota_bytes", Long.toString(lic[3]));
        store.setMeta("license_expires_at", Long.toString(lic[0]));
        String[] prov = provisioning(st, st.pcDeviceToken);
        if (prov[1] != null && (!prov[1].equals(st.networkName)
                || !prov[2].equals(st.networkSecret) || !prov[0].equals(st.publicNode))) {
            st.networkName = prov[1];
            st.networkSecret = prov[2];
            st.publicNode = prov[0];
            st.save();
        }
        store.setMeta("last_sync_ok", Long.toString(System.currentTimeMillis()));
        return "synced " + devices.size() + " devices (" + approved + " approved, "
                + pending + " pending), "
                + (lic[0] < 0 || lic[0] > 4_102_444_800_000L // <0 = none on file; >2100 = perpetual sentinel
                        ? "license perpetual"
                        : "license expires " + new java.util.Date(lic[0]).toString())
                + ", network " + st.networkName;
    }
}
