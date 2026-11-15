package cn.niubackup.server;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fail-fast deployment checks (walkthrough #39). The datasource password
 * comes from the environment (server.env on the server); with an empty
 * default, a deployment that forgot DB_PASS would start half-configured
 * and fail later with errors unrelated to the real cause. Refuse to boot
 * instead, so the misconfiguration is the first and only error.
 */
@Component
public class StartupChecks {

    public StartupChecks(@Value("${spring.datasource.password:}") String dbPassword) {
        if (dbPassword == null || dbPassword.isBlank()) {
            throw new IllegalStateException(
                    "spring.datasource.password is blank — set DB_PASS (see server.env); " +
                    "refusing to start half-configured");
        }
    }
}
