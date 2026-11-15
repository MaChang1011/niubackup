package cn.niubackup.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retention cleanup (walkthrough #23/#24). Several tables previously only
 * ever grew:
 *
 *  - pc_login_tickets: rows lived forever. An approved-but-never-claimed
 *    ticket carries a SEALED PLAINTEXT payload (device token + refresh
 *    token) that the design says must exist only between approval and
 *    claim — deleting every row past its 2-minute TTL destroys stale
 *    payloads wholesale instead of letting them linger indefinitely.
 *  - session_logs: count-level rows kept for 180 days.
 *  - auth_tokens / admin_tokens: rows whose expiry passed 30 days ago,
 *    and rows revoked 30+ days ago (aged by created_at; there is no
 *    revoked_at column), are deleted.
 *
 * Runs hourly; each statement is a single set-based DELETE.
 */
@Component
public class CleanupTasks {

    private static final Logger log = LoggerFactory.getLogger(CleanupTasks.class);

    private final JdbcTemplate jdbc;

    public CleanupTasks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(cron = "0 23 * * * *")
    public void cleanup() {
        int tickets = jdbc.update("DELETE FROM pc_login_tickets WHERE expires_at < now()");
        int logs = jdbc.update(
                "DELETE FROM session_logs WHERE ts < now() - interval '180 days'");
        int tokens = jdbc.update(
                "DELETE FROM auth_tokens WHERE expires_at < now() - interval '30 days' " +
                "OR (revoked AND created_at < now() - interval '30 days')");
        int adminTokens = jdbc.update(
                "DELETE FROM admin_tokens WHERE expires_at < now() - interval '30 days' " +
                "OR (revoked AND created_at < now() - interval '30 days')");
        if (tickets + logs + tokens + adminTokens > 0) {
            log.info("cleanup: tickets={} session_logs={} auth_tokens={} admin_tokens={}",
                    tickets, logs, tokens, adminTokens);
        }
    }
}
