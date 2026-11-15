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
 * MeshSidecar — a supervised easytier-core child process joining THIS user's
 * nb- network (M4c). The receiver writes the TOML config from the account
 * provisioning (schema validated against easytier-core 2.7.0
 * easytier-core/src/config/toml.rs: top-level identity + [network_identity]
 * + [[peer]], `listeners = []`, `[secure_mode] enabled`), then launches the
 * core with its own RPC portal and
 * supervises it: on exit it is relaunched (rewriting the config first, so a
 * rotated network secret is picked up).
 *
 * Secure mode: the first launch tries `[secure_mode] enabled = true`. If the
 * process dies within the probe window for a non-privilege reason, it is
 * retried once without secure mode and the fallback is logged loudly —
 * 2.6.4 exposes no stable node public key to pin (see docs/m4b-notes.md),
 * so product clients run on the per-network legacy keys in that case.
 *
 * Linux privilege note: creating the TUN device needs CAP_NET_ADMIN or
 * root. A user-level launch fails with "tun device error / Operation not
 * permitted"; that failure is classified separately (secure mode is NOT
 * degraded for it). Installers must grant the capability (setcap on the
 * sidecar binary or a root systemd unit) — see docs/m4c-notes.md.
 */
final class MeshSidecar {

    static final int RPC_PORT = 15891;

    private final Path dataDir;
    private final AccountLink.State st;
    private final String binOverride;
    private final int rpcPort = RPC_PORT;

    private volatile boolean stop;
    private volatile Process proc;
    private volatile boolean secureMode = true;
    private volatile boolean secureFellBack;
    private Thread supervisor;
    /** 最近一次成功启动的时刻（监督线程按「存活时长 + 日志尾」分类退出）。 */
    private volatile long launchedAtMs;
    /** 最近一次退出的故障分类：tun-permission / secure-handshake / other / ""（尚无）。 */
    private volatile String lastFailureClass = "";

    MeshSidecar(Path dataDir, AccountLink.State st, String binOverride) {
        this.dataDir = dataDir;
        this.st = st;
        this.binOverride = binOverride;
    }

    Path configFile() { return dataDir.resolve("easytier.toml"); }
    Path logFile() { return dataDir.resolve("easytier.log"); }
    boolean secureModeActive() { return secureMode && !secureFellBack; }
    boolean isAlive() { return proc != null && proc.isAlive(); }
    /** 已降级：曾因 secure 握手类故障回退到非 secure 运行（/status 的 mesh.degraded）。 */
    boolean degraded() { return secureFellBack; }
    String lastFailureClass() { return lastFailureClass; }

    String resolveBin() {
        List<String> candidates = new ArrayList<>();
        if (binOverride != null) candidates.add(binOverride);
        String env = System.getenv("NB_EASYTIER_BIN");
        if (env != null && !env.isEmpty()) candidates.add(env);
        try { // sibling of the jar/classes (jpackage app dir carries the sidecar here)
            Path code = Paths.get(MeshSidecar.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path dir = Files.isDirectory(code) ? code : code.getParent();
            if (dir != null) candidates.add(dir.resolve("easytier-core").toString());
        } catch (Exception ignore) { }
        candidates.add(dataDir.resolve("sidecar").resolve("easytier-core").toString());
        candidates.add("easytier-core");
        for (String c : candidates) {
            if (c.equals("easytier-core")) {
                if (BackupReceiver.onPath("easytier-core")) return c;
            } else if (Files.isExecutable(Paths.get(c))) {
                return c;
            }
        }
        return null;
    }

    void writeConfig() throws IOException {
        StringBuilder b = new StringBuilder();
        b.append("instance_name = \"niubackup-pc\"\n");
        b.append("hostname = \"niubackup-pc\"\n");
        b.append("ipv4 = \"").append(st.pcIp).append("/24\"\n");
        b.append("dhcp = false\n");
        b.append("listeners = []\n\n");
        b.append("[network_identity]\n");
        b.append("network_name = \"").append(tomlEsc(st.networkName)).append("\"\n");
        b.append("network_secret = \"").append(tomlEsc(st.networkSecret)).append("\"\n\n");
        b.append("[[peer]]\n");
        b.append("uri = \"").append(tomlEsc(st.publicNode)).append("\"\n");
        if (secureMode && !secureFellBack) {
            // easytier-core 2.7.0 schema (easytier-core/src/config/toml.rs:
            // Config.secure_mode is a top-level field): secure mode is its
            // own [secure_mode] section. The 2.6.4 spelling
            // `[flags] secure_mode = true` is rejected by 2.7.0.
            b.append("\n[secure_mode]\nenabled = true\n");
        }
        Files.writeString(configFile(), b.toString(), StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(configFile(),
                    PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignore) { }
    }

    private static String tomlEsc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private boolean launch() {
        try {
            writeConfig();
            String bin = resolveBin();
            if (bin == null) {
                BackupReceiver.log("mesh sidecar: easytier-core binary not found "
                        + "(set --mesh-bin or NB_EASYTIER_BIN)");
                return false;
            }
            // Clear an orphaned instance of THIS config (a previous receiver
            // process that died without stopping its child) — it would hold
            // the TUN address and RPC portal and make this launch fail.
            try {
                new ProcessBuilder("pkill", "-f",
                        "easytier-core -c " + configFile()).start().waitFor();
                Thread.sleep(500);
            } catch (Exception ignore) { }
            ProcessBuilder pb = new ProcessBuilder(bin, "-c", configFile().toString(),
                    "--rpc-portal", "127.0.0.1:" + rpcPort);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile().toFile()));
            proc = pb.start();
            launchedAtMs = System.currentTimeMillis();
            BackupReceiver.log("mesh sidecar started: bin=" + bin + " network="
                    + st.networkName + " ip=" + st.pcIp + " peer=" + st.publicNode
                    + " secure_mode=" + (secureMode && !secureFellBack)
                    + " (log: " + logFile() + ")");
            return true;
        } catch (Exception e) {
            BackupReceiver.log("mesh sidecar launch failed: " + e);
            return false;
        }
    }

    /** Tail of the sidecar log, for failure-cause classification. */
    private String logTail() {
        try {
            if (!Files.isRegularFile(logFile())) return "";
            byte[] all = Files.readAllBytes(logFile());
            int from = Math.max(0, all.length - 4096);
            return new String(all, from, all.length - from, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 按日志尾给一次失败分类：tun-permission（权限问题，不是 secure
     * 失败）/ secure-handshake（secure 握手类）/ other。不只启动探活
     * 窗口用——监督线程每次重拉前都按「本次存活时长 + 日志尾」重新
     * 分类（走查 #9：约一分钟一轮的慢退出故障此前永远归不了类）。
     */
    String classifyFailure() {
        String tail = logTail();
        if (tail.contains("tun") && tail.contains("not permitted")) return "tun-permission";
        if (tail.contains("secure") || tail.contains("private key")
                || tail.contains("handshake") || tail.contains("decrypt")) {
            return "secure-handshake";
        }
        return "other";
    }

    /** Start the sidecar (with the secure-mode fallback) + supervision thread. */
    void start() {
        if (!launch()) return;
        // Probe: a process that dies almost immediately gets classified by
        // its log tail. A TUN permission failure is NOT a secure-mode
        // failure (the sidecar needs CAP_NET_ADMIN or root — a packaging /
        // install-time concern); only other startup deaths degrade secure
        // mode, once.
        try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
        if (!isAlive()) {
            String cls = classifyFailure();
            lastFailureClass = cls;
            if ("tun-permission".equals(cls)) {
                BackupReceiver.log("mesh sidecar cannot create its TUN device: "
                        + "easytier-core needs CAP_NET_ADMIN or root on Linux "
                        + "(install-time privilege; not a secure-mode failure). "
                        + "Supervisor keeps retrying; see " + logFile());
            } else if (secureMode && !secureFellBack) {
                secureFellBack = true;
                BackupReceiver.log("mesh sidecar exited immediately with secure_mode=true"
                        + " (failure class: " + cls + "); retrying without secure mode"
                        + " (2.6.4 fallback, see docs)");
                if (!launch()) return;
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
            }
        }
        if (!isAlive()) {
            BackupReceiver.log("mesh sidecar is not running after launch attempts; "
                    + "see " + logFile());
        }
        supervisor = new Thread(() -> {
            long backoffMs = 5000;
            while (!stop) {
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException e) {
                    return;
                }
                if (stop) return;
                if (!isAlive()) {
                    // 持续分类（走查 #9）：按本次存活时长 + 日志尾归类，
                    // secure 握手类故障在监督期同样触发降级（降级状态
                    // 经 /status 的 mesh.degraded 对外可见），不再只靠
                    // 启动后 3 秒的探活窗口。
                    long livedMs = System.currentTimeMillis() - launchedAtMs;
                    String cls = classifyFailure();
                    lastFailureClass = cls;
                    BackupReceiver.log("mesh sidecar exited after " + livedMs
                            + " ms (failure class: " + cls + "); relaunching");
                    if ("secure-handshake".equals(cls) && secureMode && !secureFellBack) {
                        secureFellBack = true;
                        BackupReceiver.log("mesh sidecar degraded: secure-mode "
                                + "handshake failure classified from log tail; "
                                + "relaunching without secure mode");
                    } else if ("tun-permission".equals(cls)) {
                        BackupReceiver.log("mesh sidecar: TUN permission failure — "
                                + "easytier-core needs CAP_NET_ADMIN or root "
                                + "(install-time privilege)");
                    }
                    launch();
                    try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                    backoffMs = isAlive() ? 5000 : Math.min(60_000, backoffMs * 2);
                } else {
                    backoffMs = 5000;
                }
            }
        }, "mesh-sidecar");
        supervisor.setDaemon(true);
        supervisor.start();
    }

    void stopSidecar() {
        stop = true;
        if (supervisor != null) supervisor.interrupt();
        Process p = proc;
        if (p != null) p.destroy();
    }
}
