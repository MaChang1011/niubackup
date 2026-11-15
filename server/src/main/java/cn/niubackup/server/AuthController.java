package cn.niubackup.server;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * Account lifecycle: register (with a perpetual license + per-user mesh
 * network), login, refresh (rotating), logout. Access/refresh tokens are
 * opaque random strings; only their SHA-256 hashes are stored (§13.7).
 *
 * Licensing has no expiry: the product is open-source and free (decided
 * 2026-10-31, cancelling the original 14-day trial). expires_at is written
 * as a far-future sentinel so every client/receiver version treats the
 * license as valid forever; account disable, device revocation and device
 * caps remain enforced.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** Sentinel for "no expiry": licenses are perpetual (see class docs). */
    private static final Instant PERPETUAL_EXPIRY = Instant.parse("9999-12-31T00:00:00Z");
    private static final long DEFAULT_QUOTA_BYTES = 1L << 40; // 1 TiB default quota

    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder encoder;

    public AuthController(JdbcTemplate jdbc, BCryptPasswordEncoder encoder) {
        this.jdbc = jdbc;
        this.encoder = encoder;
    }

    @PostMapping("/register")
    @Transactional
    public ResponseEntity<?> register(@RequestBody Map<String, Object> req) {
        String account = Util.str(req, "account");
        String password = Util.str(req, "password");
        if (account == null || account.length() < 3 || account.length() > 128
                || password == null || password.length() < 8) {
            return ResponseEntity.badRequest().body(Util.error("invalid_input"));
        }
        // BCrypt silently truncates inputs past 72 BYTES — refuse longer
        // passwords instead of letting the tail be ignored without a word.
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            return ResponseEntity.badRequest().body(Util.error("password_too_long"));
        }
        long userId;
        try {
            // RETURNING id: pgjdbc + RETURN_GENERATED_KEYS yields the whole row,
            // which breaks GeneratedKeyHolder.getKey(); RETURNING is exact.
            userId = jdbc.queryForObject(
                    "INSERT INTO users(account, password_hash) VALUES (?,?) RETURNING id",
                    Long.class, account, encoder.encode(password));
        } catch (DuplicateKeyException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Util.error("account_exists"));
        }

        Instant now = Instant.now();
        jdbc.update("INSERT INTO licenses(user_id, starts_at, expires_at, max_phones, max_pcs, quota_bytes) VALUES (?,?,?,?,?,?)",
                userId, Timestamp.from(now), Timestamp.from(PERPETUAL_EXPIRY),
                2, 1, DEFAULT_QUOTA_BYTES);
        // Per-user mesh network (design §4: one network per household).
        String networkName = "nb-" + userId + "-" + Util.randSuffix(8);
        jdbc.update("INSERT INTO networks(user_id, network_name, network_secret) VALUES (?,?,?)",
                userId, networkName, Util.newHexSecret(24));

        return ResponseEntity.status(HttpStatus.CREATED).body(Util.body(
                "user_id", userId,
                "account", account,
                "license_expires_at", jdbc.queryForObject(
                        "SELECT expires_at FROM licenses WHERE user_id=?", Timestamp.class, userId).toInstant().toString(),
                "network_name", networkName));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Map<String, Object> req) {
        String account = Util.str(req, "account");
        String password = Util.str(req, "password");
        if (account == null || password == null) {
            return ResponseEntity.badRequest().body(Util.error("invalid_input"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, password_hash, status FROM users WHERE account=?", account);
        if (rows.isEmpty() || !encoder.matches(password, (String) rows.get(0).get("password_hash"))) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Util.error("bad_credentials"));
        }
        Map<String, Object> user = rows.get(0);
        if (!"active".equals(user.get("status"))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Util.error("user_disabled"));
        }
        long userId = ((Number) user.get("id")).longValue();
        return ResponseEntity.ok(issuePair(userId));
    }

    @PostMapping("/refresh")
    @Transactional
    public ResponseEntity<?> refresh(@RequestBody Map<String, Object> req) {
        String refresh = Util.str(req, "refresh_token");
        if (refresh == null) {
            return ResponseEntity.badRequest().body(Util.error("invalid_input"));
        }
        // Atomic rotation: a single conditional UPDATE revokes the presented
        // token and yields its owner. Two concurrent refreshes of the same
        // token cannot both pass — the loser updates 0 rows — so a stolen
        // refresh token can no longer race the legitimate client into a
        // second live pair. Revoke + status check + issuePair commit or
        // roll back together in this one transaction. (If the account turns
        // out disabled, the presented token stays revoked: a disabled
        // account's session is over either way, see session-persistence.)
        List<Long> rows = jdbc.queryForList(
                "UPDATE auth_tokens SET revoked=true WHERE token_hash=? AND kind='refresh' " +
                "AND NOT revoked AND expires_at > now() RETURNING user_id",
                Long.class, Util.sha256Hex(refresh));
        if (rows.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Util.error("invalid_refresh_token"));
        }
        long userId = rows.get(0);
        String status = jdbc.queryForObject("SELECT status FROM users WHERE id=?", String.class, userId);
        if (!"active".equals(status)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Util.error("user_disabled"));
        }
        return ResponseEntity.ok(issuePair(userId));
    }

    @PostMapping("/logout")
    public ResponseEntity<?> logout(HttpServletRequest req) {
        String t = AuthResolver.bearer(req);
        if (t != null) {
            jdbc.update("UPDATE auth_tokens SET revoked=true WHERE token_hash=?", Util.sha256Hex(t));
        }
        return ResponseEntity.ok(Util.body("ok", true));
    }

    private Map<String, Object> issuePair(long userId) {
        Instant now = Instant.now();
        String access = Util.newToken();
        String refresh = Util.newToken();
        jdbc.update("INSERT INTO auth_tokens(user_id, token_hash, kind, expires_at) VALUES (?,?,?,?)",
                userId, Util.sha256Hex(access), "access", Timestamp.from(now.plus(2, ChronoUnit.HOURS)));
        jdbc.update("INSERT INTO auth_tokens(user_id, token_hash, kind, expires_at) VALUES (?,?,?,?)",
                userId, Util.sha256Hex(refresh), "refresh", Timestamp.from(now.plus(30, ChronoUnit.DAYS)));
        return Util.body("access_token", access, "refresh_token", refresh,
                "token_type", "Bearer", "expires_in", 7200);
    }
}
