package net.machang.backup;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ReceiptStore (M4c) — the phone-side store of PC-signed completion receipts.
 *
 * M4a kept only the latest receipt (last-receipt.json). For the §6.1 status
 * badges and the §6.4 free-up-space gate the phone needs the UNION of all
 * sessions' receipts: every verified signed receipt block is kept, and
 * {@link #loadMerged} verifies each signature (ECDSA P-256; against the
 * PINNED PC key when one is stored — see {@link #setPinnedPubkey} — and
 * only otherwise against the public key embedded in the block) and merges
 * the file lists — a file
 * counts as "backed up" only when it appears in a receipt whose signature
 * verifies.
 *
 * Storage: receipts are issued per file since 2026-10-31 (one block can
 * arrive per backed-up file — thousands per library), so save() appends
 * one block per line to receipts/receipts.jsonl instead of writing one
 * file per receipt. loadMerged reads the jsonl AND the legacy layout
 * (receipts/receipt-*.json from the session-receipt era, plus
 * last-receipt.json), so evidence stored by older builds keeps counting.
 */
public final class ReceiptStore {

    public static final class ReceiptFile {
        public String path;
        public long size;
        public String sha256;
        public long ts;
    }

    private ReceiptStore() { }

    // ------------------------------------------------------ key pinning

    /**
     * The account's PC receipt-signing key, pinned from provisioning
     * (walkthrough fix #2). While a pin is known, receipt verification
     * trusts ONLY this key and ignores the public key embedded in each
     * block — an embedded key proves nothing on its own (anyone can sign
     * a block with their own key and attach the matching key). The
     * embedded key remains the fallback only until the first provisioning
     * fetch lands a pin (and in dev mode, where no provisioning exists).
     * The live PC's key is a persistent data-dir key, so receipts issued
     * before the pin existed verify against it unchanged.
     */
    private static volatile String pinnedPubkey;

    public static void setPinnedPubkey(String pub) {
        pinnedPubkey = (pub == null || pub.isEmpty()) ? null : pub;
    }

    static String pinnedPubkey() {
        return pinnedPubkey;
    }

    /** Load the pin from SecureStore (any Context; call at app/activity
     *  start and after a provisioning fetch). */
    public static void refreshPinnedPubkey(android.content.Context ctx) {
        try {
            setPinnedPubkey(SecureStore.INSTANCE.get(ctx, SecureStore.KEY_PC_PUBKEY));
        } catch (Throwable ignore) {
            // Best effort: verification keeps whatever pin it had.
        }
    }

    /**
     * Verify one receipt block: against the pinned PC key when pinned,
     * else against the block's embedded key (dev fallback).
     */
    static boolean verifyReceipt(String doc, String sig, String embeddedPub) {
        String pin = pinnedPubkey;
        String key = pin != null ? pin : embeddedPub;
        return key != null && BackupClient.verifyEcdsa(doc, sig, key);
    }

    static File receiptsDir(File filesDir) {
        return new File(filesDir, "receipts");
    }

    private static final Object SAVE_LOCK = new Object();

    // ---- loadMerged result cache (walkthrough fix #12) ----
    private static volatile String cacheFingerprint;
    private static volatile Map<String, ReceiptFile> cacheMerged;

    /** Appends since the last compaction pass (guarded by SAVE_LOCK). */
    private static int appendsSinceCompact;
    private static final int COMPACT_EVERY_APPENDS = 2000;

    /**
     * Persist one signed block ({receipt, signature, pubkey} JSON) verbatim:
     * appended as ONE line to receipts/receipts.jsonl (a stored block never
     * contains a raw newline — the document rides inside it as a JSON
     * object with escaped strings). Appends are serialized on SAVE_LOCK;
     * readers tolerate a torn final line (it fails verification and is
     * skipped, and the file it covered is re-receipted on a later session).
     */
    public static void save(File filesDir, String storedJson) {
        try {
            File dir = receiptsDir(filesDir);
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            File f = new File(dir, "receipts.jsonl");
            byte[] line = (storedJson + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (SAVE_LOCK) {
                Files.write(f.toPath(), line,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                if (++appendsSinceCompact >= COMPACT_EVERY_APPENDS) {
                    appendsSinceCompact = 0;
                    compactLocked(f);
                }
            }
        } catch (Exception ignore) {
            // A failed receipt save must never fail the backup itself; the
            // caller still has last-receipt.json from the M4a path.
        }
    }

    /**
     * Rewrite receipts.jsonl keeping, per file path, only the blocks that
     * are the NEWEST voucher for at least one path (a file's evidence is
     * its newest block; older blocks vouching only for superseded files
     * are dead weight). Blocks that cannot be parsed are kept —
     * unjudgeable evidence is never dropped. Runs under SAVE_LOCK from
     * save(); best effort: on any failure the append-only file is left
     * exactly as it was.
     */
    private static void compactLocked(File jsonl) {
        try {
            List<String> lines = new ArrayList<>();
            for (String line : Files.readAllLines(jsonl.toPath(), StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (!t.isEmpty()) lines.add(t);
            }
            // path -> {ts, blockIndex} of its newest voucher block
            Map<String, long[]> newest = new HashMap<>();
            List<List<String>> blockPaths = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                List<String> paths = new ArrayList<>();
                try {
                    String doc = extractDoc(lines.get(i));
                    if (doc != null) {
                        long ts = MiniJson.num(doc, "ts", 0);
                        for (String obj : arrayObjects(doc, "files")) {
                            String p = MiniJson.str(obj, "path");
                            if (p == null) continue;
                            paths.add(p);
                            long[] cur = newest.get(p);
                            if (cur == null || ts > cur[0]
                                    || (ts == cur[0] && i > (int) cur[1])) {
                                newest.put(p, new long[]{ts, i});
                            }
                        }
                    }
                } catch (Exception ignore) {
                    // Unparseable block: kept by the isEmpty rule below.
                }
                blockPaths.add(paths);
            }
            StringBuilder kept = new StringBuilder();
            int keptCount = 0;
            for (int i = 0; i < lines.size(); i++) {
                List<String> paths = blockPaths.get(i);
                boolean keep = paths.isEmpty(); // unjudgeable: keep
                if (!keep) {
                    for (String p : paths) {
                        long[] nw = newest.get(p);
                        if (nw != null && nw[1] == i) {
                            keep = true;
                            break;
                        }
                    }
                }
                if (keep) {
                    kept.append(lines.get(i)).append('\n');
                    keptCount++;
                }
            }
            if (keptCount >= lines.size()) return; // nothing to reclaim
            File tmp = new File(jsonl.getParentFile(), "receipts.jsonl.tmp");
            Files.write(tmp.toPath(), kept.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(tmp.toPath(), jsonl.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicUnsupported) {
                Files.move(tmp.toPath(), jsonl.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignore) {
            // Housekeeping only; the append-only file stays valid.
        }
    }

    /**
     * All signature-verified receipt entries, keyed by path (newest wins),
     * merged from every stored receipt: the append-only receipts.jsonl,
     * any legacy receipt-*.json files, and the legacy last-receipt.json.
     */
    public static Map<String, ReceiptFile> loadMerged(File filesDir) {
        // Result cache (walkthrough fix #12): verification is the
        // expensive part (one ECDSA check per stored block, thousands of
        // blocks) and callers re-merge on every page refresh. The
        // fingerprint covers every input file, so any append,
        // compaction or legacy-file change misses the cache and
        // re-verifies from disk.
        String fp = fingerprint(filesDir);
        if (fp != null && fp.equals(cacheFingerprint) && cacheMerged != null) {
            return cacheMerged;
        }
        Map<String, ReceiptFile> out = new HashMap<>();
        List<String> blocks = new ArrayList<>();
        File dir = receiptsDir(filesDir);
        File jsonl = new File(dir, "receipts.jsonl");
        if (jsonl.isFile()) {
            try {
                for (String line : Files.readAllLines(jsonl.toPath(), StandardCharsets.UTF_8)) {
                    String t = line.trim();
                    if (!t.isEmpty()) blocks.add(t);
                }
            } catch (Exception ignore) {
                // Unreadable jsonl: the legacy files below still count.
            }
        }
        List<File> files = new ArrayList<>();
        File[] kids = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (kids != null) {
            for (File k : kids) files.add(k);
        }
        File legacy = new File(filesDir, "last-receipt.json");
        if (legacy.isFile()) files.add(legacy);
        for (File f : files) {
            try {
                blocks.add(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            } catch (Exception ignore) {
                // Skip unreadable receipt files; others still count.
            }
        }
        for (String stored : blocks) {
            try {
                String doc = extractDoc(stored);
                String sig = MiniJson.str(stored, "signature");
                String pub = MiniJson.str(stored, "pubkey");
                if (doc == null || sig == null) continue;
                if (pub == null && pinnedPubkey == null) continue;
                if (!verifyReceipt(doc, sig, pub)) continue; // forged/corrupt: ignore
                long ts = MiniJson.num(doc, "ts", 0);
                for (String obj : arrayObjects(doc, "files")) {
                    ReceiptFile rf = new ReceiptFile();
                    rf.path = MiniJson.str(obj, "path");
                    rf.size = MiniJson.num(obj, "size", -1);
                    rf.sha256 = MiniJson.str(obj, "sha256");
                    rf.ts = ts;
                    if (rf.path == null || rf.sha256 == null) continue;
                    ReceiptFile prev = out.get(rf.path);
                    if (prev == null || ts >= prev.ts) out.put(rf.path, rf);
                }
            } catch (Exception ignore) {
                // Skip unreadable receipt files; others still count.
            }
        }
        if (fp != null) {
            cacheFingerprint = fp;
            cacheMerged = out;
        }
        return out;
    }

    /** Fingerprint of every file loadMerged reads; null when unstat-able. */
    private static String fingerprint(File filesDir) {
        try {
            File dir = receiptsDir(filesDir);
            File jsonl = new File(dir, "receipts.jsonl");
            StringBuilder sb = new StringBuilder();
            sb.append(jsonl.isFile() ? jsonl.length() : -1).append('/')
                    .append(jsonl.isFile() ? jsonl.lastModified() : -1);
            File legacy = new File(filesDir, "last-receipt.json");
            sb.append('|').append(legacy.isFile() ? legacy.length() : -1)
                    .append('/').append(legacy.isFile() ? legacy.lastModified() : -1);
            File[] kids = dir.listFiles((d, name) -> name.endsWith(".json"));
            long total = 0;
            long maxMt = 0;
            int n = 0;
            if (kids != null) {
                for (File k : kids) {
                    n++;
                    total += k.length();
                    maxMt = Math.max(maxMt, k.lastModified());
                }
            }
            sb.append('|').append(n).append('/').append(total).append('/').append(maxMt);
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The receipt document inside a stored block. handleSignedReceipt
     * embeds it as a raw JSON object ({"receipt":{...},"signature":...}),
     * which MiniJson.str cannot read (it expects a quoted string value);
     * accept that form by brace-matching the object span — string-aware,
     * like arrayObjects — and the quoted-string form as a fallback.
     */
    static String extractDoc(String stored) {
        int i = stored.indexOf("\"receipt\"");
        if (i < 0) return null;
        int colon = stored.indexOf(':', i);
        if (colon < 0) return null;
        int j = colon + 1;
        while (j < stored.length() && (stored.charAt(j) == ' ' || stored.charAt(j) == '\t')) j++;
        if (j >= stored.length()) return null;
        if (stored.charAt(j) == '"') return MiniJson.str(stored, "receipt");
        if (stored.charAt(j) != '{') return null;
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int k = j; k < stored.length(); k++) {
            char c = stored.charAt(k);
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
                if (depth == 0) return stored.substring(j, k + 1);
            }
        }
        return null;
    }

    /** Set of sha256 values vouched for by any verified receipt (any path). */
    public static Set<String> backedShas(File filesDir) {
        Set<String> out = new HashSet<>();
        for (ReceiptFile rf : loadMerged(filesDir).values()) out.add(rf.sha256);
        return out;
    }

    /** Split a JSON array field into its object literals (flat objects). */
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
}
