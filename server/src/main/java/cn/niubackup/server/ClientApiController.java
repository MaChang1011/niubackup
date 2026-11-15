package cn.niubackup.server;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Endpoints used by paired clients: mesh provisioning, license state and
 * validation, and count-level session log reporting.
 *
 * Devices are approved at registration (login-is-network, design §3.2), so
 * provisioning and session validation hinge on identity, revocation and
 * account state only. Disabled users and revoked devices are refused
 * everywhere.
 */
@RestController
@RequestMapping("/api")
public class ClientApiController {

    private final JdbcTemplate jdbc;
    private final AuthResolver auth;

    @Value("${nb.public-node}")
    private String publicNode;

    public ClientApiController(JdbcTemplate jdbc, AuthResolver auth) {
        this.jdbc = jdbc;
        this.auth = auth;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Util.body("ok", true, "service", "niubackup-server");
    }

    @GetMapping("/provisioning")
    public ResponseEntity<?> provisioning(HttpServletRequest http) {
        Long userId = auth.userId(http);
        if (userId == null) {
            Map<String, Object> device = auth.device(http);
            if (device == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Util.error("unauthorized"));
            }
            userId = ((Number) device.get("user_id")).longValue();
        }
        if (!auth.userActive(userId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Util.error("user_disabled"));
        }
        Map<String, Object> net = jdbc.queryForMap(
                "SELECT network_name, network_secret FROM networks WHERE user_id=?", userId);
        // pc_pubkey is a contract field for the Android client: it pins the
        // PC's receipt-signing key at pairing time so receipt verification
        // does not have to trust a key carried inside the receipt itself.
        // The account's live PC (newest non-revoked pc device that carries
        // a key); null when the account has no keyed PC yet.
        List<Map<String, Object>> pcs = jdbc.queryForList(
                "SELECT pc_pubkey FROM devices WHERE user_id=? AND kind='pc' AND NOT revoked " +
                "AND pc_pubkey IS NOT NULL ORDER BY id DESC LIMIT 1", userId);
        Object pcPubkey = pcs.isEmpty() ? null : pcs.get(0).get("pc_pubkey");
        return ResponseEntity.ok(Util.body(
                "public_node", publicNode,
                "network_name", net.get("network_name"),
                "network_secret", net.get("network_secret"),
                "pc_pubkey", pcPubkey));
    }

    @GetMapping("/license")
    public ResponseEntity<?> license(HttpServletRequest http) {
        Long userId = auth.callerUserId(http);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Util.error("unauthorized"));
        }
        Map<String, Object> lic = jdbc.queryForMap("SELECT * FROM licenses WHERE user_id=?", userId);
        boolean valid = licenseCurrentlyValid(userId, lic);
        return ResponseEntity.ok(Util.body(
                "user_id", userId,
                "starts_at", ts(lic.get("starts_at")),
                "expires_at", ts(lic.get("expires_at")),
                "max_phones", lic.get("max_phones"),
                "max_pcs", lic.get("max_pcs"),
                "quota_bytes", lic.get("quota_bytes"),
                "valid", valid));
    }

    /**
     * Gate used by the PC receiver before accepting a backup session.
     * Always answers 200 with {valid, reason} for well-formed requests.
     */
    @PostMapping("/license/validate")
    public ResponseEntity<?> validate(@RequestBody Map<String, Object> req) {
        Long deviceId = Util.lng(req, "device_id");
        String token = Util.str(req, "device_token");
        if (deviceId == null || token == null) {
            return ResponseEntity.badRequest().body(Util.error("invalid_input"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM devices WHERE id=?", deviceId);
        if (rows.isEmpty()) {
            // Same answer as a token mismatch: distinguishing "no such
            // device" would hand out a device-existence oracle for the
            // incrementing device ids. (Clients only branch on `valid`;
            // the reason string is logged/displayed verbatim.)
            return ResponseEntity.ok(Util.body("valid", false, "reason", "bad_token"));
        }
        Map<String, Object> d = rows.get(0);
        if (!Util.hashEquals(Util.sha256Hex(token), d.get("token_hash"))) {
            return ResponseEntity.ok(Util.body("valid", false, "reason", "bad_token"));
        }
        if (Boolean.TRUE.equals(d.get("revoked"))) {
            return ResponseEntity.ok(Util.body("valid", false, "reason", "device_revoked"));
        }
        // No approval gate: devices are approved at registration
        // (login-is-network, 2026-10-31), so not_approved no longer exists.
        long userId = ((Number) d.get("user_id")).longValue();
        if (!auth.userActive(userId)) {
            return ResponseEntity.ok(Util.body("valid", false, "reason", "user_disabled"));
        }
        Map<String, Object> lic = jdbc.queryForMap("SELECT * FROM licenses WHERE user_id=?", userId);
        // No expiry gate: licenses are perpetual (open-source free, decided
        // 2026-10-31). expires_at is reported for information only and is
        // never compared against the clock.
        return ResponseEntity.ok(Util.body("valid", true, "reason", "ok",
                "expires_at", ts(lic.get("expires_at"))));
    }

    /**
     * Count-level session reporting (design §8): by construction only
     * files_count / bytes / result are read from the body — no filename or
     * hash fields exist in this API or its table.
     */
    @PostMapping("/session-logs")
    public ResponseEntity<?> sessionLog(HttpServletRequest http, @RequestBody Map<String, Object> req) {
        Map<String, Object> device = auth.device(http);
        if (device == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Util.error("unauthorized"));
        }
        // auth.device() already excludes revoked devices; registration is
        // approval (login-is-network), so nothing else gates reporting.
        long userId = ((Number) device.get("user_id")).longValue();
        if (!auth.userActive(userId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Util.error("user_disabled"));
        }
        Integer files = Util.integer(req, "files_count");
        Long bytes = Util.lng(req, "bytes");
        String result = Util.str(req, "result");
        if (files == null || bytes == null || result == null) {
            return ResponseEntity.badRequest().body(Util.error("invalid_input"));
        }
        jdbc.update("INSERT INTO session_logs(user_id, device_id, files_count, bytes, result) VALUES (?,?,?,?,?)",
                userId, ((Number) device.get("id")).longValue(), files, bytes, result);
        return ResponseEntity.status(HttpStatus.CREATED).body(Util.body("ok", true));
    }

    private boolean licenseCurrentlyValid(long userId, Map<String, Object> lic) {
        // Perpetual licensing (2026-10-31): a license is valid while the
        // account is active; expiry no longer exists as a concept.
        return auth.userActive(userId);
    }

    private static String ts(Object o) {
        return o instanceof Timestamp t ? t.toInstant().toString() : String.valueOf(o);
    }
}
