package net.machang.backup;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * FsClient (M4c) — client for the receiver's file service (protocol v2,
 * HELLO mode "fs"): LIST the PC-side backup records, READ file ranges
 * (download-back with offset resume, and the ranged reads behind playback),
 * THUMB for PC-generated thumbnails, and INTEL for photo-intelligence
 * phase-1 metadata (only when the HELLO_ACK advertises "intel":1).
 *
 * One instance = one socket. All operations are synchronized: a connection
 * is used from one thread at a time (the Media3 DataSource opens its own).
 * Blocking — call from worker threads.
 */
public final class FsClient implements Closeable {

    public static final class Record {
        public String path;
        public long size;
        public String sha256;
        public long backedAt;
        public String integrity;
        public boolean thumb;
    }

    public interface Progress {
        void onProgress(long done, long total);
    }

    /**
     * 照片智能一期摘要（INTEL 命令）：拍摄时间（epoch 毫秒）、WGS-84
     * 坐标、离线匹配的市级标签、设备名。字段可空——照片没这项就没这项，
     * 与接收端 photo_meta 的空值口径一致。
     */
    public static final class IntelMeta {
        public Long takenAt;
        public Double lat;
        public Double lon;
        public String city;
        public String camera;
    }

    private final String host;
    private final int port;
    private final String userId;
    private final String deviceId;
    private final String deviceToken;
    private final IntSupplier routeCostSupplier;

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    /** HELLO_ACK 是否带 "intel":1（照片智能一期能力位）；老接收端为 false。 */
    private boolean intelCapable;
    /** HELLO_ACK 是否带 "search":1（手机搜电脑记录能力位）；老接收端为 false。 */
    private boolean searchCapable;

    public FsClient(String host, int port, String userId, String deviceId,
                    String deviceToken, IntSupplier routeCostSupplier) {
        this.host = host;
        this.port = port;
        this.userId = userId;
        this.deviceId = deviceId;
        this.deviceToken = deviceToken;
        this.routeCostSupplier = routeCostSupplier != null ? routeCostSupplier : () -> -1;
    }

    public synchronized void connect() throws IOException {
        if (socket != null) return;
        Socket s = new Socket();
        s.connect(new java.net.InetSocketAddress(host, port), 8_000);
        s.setSoTimeout(120_000);
        // Buffered (walkthrough #7): Wire.readLine consumes byte-wise,
        // and on this fs socket every response is a self-contained line
        // (no raw byte streams share it, unlike the backup socket), so
        // buffering is safe and turns LIST/READ replies from per-byte
        // syscalls into bulk reads.
        InputStream i = new BufferedInputStream(s.getInputStream());
        OutputStream o = new BufferedOutputStream(s.getOutputStream());
        int routeCost = -1;
        try {
            routeCost = routeCostSupplier.getAsInt();
        } catch (Exception ignore) { /* -1 = unknown */ }
        Wire.writeLine(o, "HELLO {\"version\":2,\"user_id\":\"" + MiniJson.esc(userId)
                + "\",\"device_id\":\"" + MiniJson.esc(deviceId)
                + "\",\"device_token\":\"" + MiniJson.esc(deviceToken)
                + "\",\"route_cost\":" + routeCost + ",\"mode\":\"fs\"}");
        String resp = Wire.readLine(i);
        if (resp == null || !resp.startsWith("HELLO_ACK")) {
            try { s.close(); } catch (IOException ignore) { }
            throw new IOException("fs handshake refused: " + resp);
        }
        // 能力位协商（设计 §5.2）：ack 里没有 "intel":1 就当对方是老
        // 接收端，hasIntel() 为 false，调用方不发 INTEL、不显示入口。
        intelCapable = resp.contains("\"intel\":1");
        searchCapable = resp.contains("\"search\":1");
        socket = s;
        in = i;
        out = o;
    }

    private String rpc(String json) throws IOException {
        connect();
        Wire.writeLine(out, json);
        String resp = Wire.readLine(in);
        if (resp == null) throw new IOException("fs connection closed by receiver");
        return resp;
    }

    public synchronized List<Record> list() throws IOException {
        String resp = rpc("{\"op\":\"LIST\"}");
        List<Record> outList = new ArrayList<>();
        for (String obj : ReceiptStore.arrayObjects(resp, "files")) {
            Record r = new Record();
            r.path = MiniJson.str(obj, "path");
            r.size = MiniJson.num(obj, "size", -1);
            r.sha256 = MiniJson.str(obj, "sha256");
            r.backedAt = MiniJson.num(obj, "backed_at", 0);
            r.integrity = MiniJson.str(obj, "integrity");
            r.thumb = obj.contains("\"thumb\":true");
            if (r.path != null) outList.add(r);
        }
        return outList;
    }

    /** One ranged read; returns fewer bytes at EOF, empty past EOF. */
    public synchronized byte[] read(String path, long offset, int len) throws IOException {
        String resp = rpc("{\"op\":\"READ\",\"path\":\"" + MiniJson.esc(path)
                + "\",\"offset\":" + offset + ",\"len\":" + len + "}");
        String data = MiniJson.str(resp, "data");
        if (data == null) throw new IOException("READ failed: " + resp);
        return Base64.getDecoder().decode(data);
    }

    /** Thumbnail JPEG bytes, or null when the PC has none for this file. */
    public synchronized byte[] thumb(String path) throws IOException {
        String resp = rpc("{\"op\":\"THUMB\",\"path\":\"" + MiniJson.esc(path) + "\"}");
        String thumb = MiniJson.str(resp, "thumb");
        return thumb == null ? null : Base64.getDecoder().decode(thumb);
    }

    /**
     * 照片智能一期能力位：接收端在 fs 的 HELLO_ACK 里发了 "intel":1
     * 才为 true。connect() 之后才有意义（rpc 会先 connect）。
     */
    public synchronized boolean hasIntel() {
        return intelCapable;
    }

    /**
     * 单文件的拍摄元数据摘要（INTEL 命令）。无能力位时不发命令直接
     * 返回 null；无 meta、响应异常、连接失败同样返回 null——调用方
     * 据此静默不显示，不区分原因、不弹错。
     */
    public synchronized IntelMeta intelMeta(String path) {
        try {
            connect();
            if (!intelCapable) return null;
            String resp = rpc("{\"op\":\"INTEL\",\"path\":\"" + MiniJson.esc(path) + "\"}");
            if (resp == null || !resp.contains("\"ok\":true")) return null;
            IntelMeta m = new IntelMeta();
            long t = MiniJson.num(resp, "taken_at", -1);
            m.takenAt = t >= 0 ? t : null;
            m.lat = dbl(resp, "lat");
            m.lon = dbl(resp, "lon");
            m.city = MiniJson.str(resp, "city");
            m.camera = MiniJson.str(resp, "camera");
            return m;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 手机搜电脑记录能力位：接收端在 fs 的 HELLO_ACK 里发了
     * "search":1 才为 true。connect() 之后才有意义。
     */
    public synchronized boolean hasSearch() {
        return searchCapable;
    }

    /** SEARCH 命中行：拍摄时间 / 城市 / 文字片段可空（没这项就没这项）。 */
    public static final class SearchHit {
        public String path;
        public String kind;
        public Long takenAt;
        public String city;
        public String snippet;
    }

    /** SEARCH 的城市计数（地点筛选对话框的分布数据）。 */
    public static final class CityCount {
        public String city;
        public int count;
    }

    /** SEARCH 整包结果：total 为过滤后总数，hits 为前 limit 条。 */
    public static final class SearchResult {
        public int total;
        public List<SearchHit> hits = new ArrayList<>();
        public List<CityCount> cities = new ArrayList<>();
    }

    /**
     * 搜电脑记录（SEARCH 命令）：文字（文件名 ∪ 图中文字）、类型、
     * 地点（城市 / 有定位 / 无定位）筛选，作用域是本会话的
     * (user, device) 电脑记录。kind/city 传空串 = 不限；loc 0 = 不限
     * 地点、1 = 有定位、2 = 无定位。无能力位 / 老接收端回 unknown
     * op / 任何失败都返回 null——调用方据此隐藏搜索区或提示，
     * 不弹错（与 persons() 同口径）。
     */
    public synchronized SearchResult search(String q, String kind, String city,
                                            int loc, int limit) {
        try {
            connect();
            if (!searchCapable) return null;
            String resp = rpc("{\"op\":\"SEARCH\",\"q\":\""
                    + MiniJson.esc(q == null ? "" : q)
                    + "\",\"kind\":\"" + MiniJson.esc(kind == null ? "" : kind)
                    + "\",\"city\":\"" + MiniJson.esc(city == null ? "" : city)
                    + "\",\"loc\":" + loc + ",\"limit\":" + limit + "}");
            if (resp == null || !resp.contains("\"ok\":true")) return null;
            SearchResult r = new SearchResult();
            r.total = (int) MiniJson.num(resp, "total", 0);
            for (String obj : ReceiptStore.arrayObjects(resp, "results")) {
                SearchHit h = new SearchHit();
                h.path = MiniJson.str(obj, "path");
                h.kind = MiniJson.str(obj, "kind");
                long t = MiniJson.num(obj, "taken_at", -1);
                h.takenAt = t >= 0 ? t : null;
                h.city = MiniJson.str(obj, "city");
                h.snippet = MiniJson.str(obj, "snippet");
                if (h.path != null) r.hits.add(h);
            }
            for (String obj : ReceiptStore.arrayObjects(resp, "cities")) {
                CityCount cc = new CityCount();
                cc.city = MiniJson.str(obj, "city");
                cc.count = (int) MiniJson.num(obj, "count", 0);
                if (cc.city != null) r.cities.add(cc);
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 照片智能三期人物（PERSONS 命令）：id、名字（未命名为 null）、
     * 脸数、封面照片路径与脸框。coverBbox 是接收端 faces.bbox 的
     * 原始 JSON 文本（原图坐标 {x,y,w,h}），配合 coverWidth/Height
     * 换算成比例后从封面缩略图里裁脸渲染头像。
     */
    public static final class Person {
        public long id;
        public String name;
        public int count;
        public String coverPath;
        public String coverBbox;
        public Integer coverWidth;
        public Integer coverHeight;
    }

    /**
     * 人物列表（PERSONS 命令，一期/二期接收端没有此 op）。返回
     * null = 取不到（无能力位 / 老接收端回 unknown op / 连接失败），
     * 调用方整条人物条隐藏；返回空列表 = 接收端明确说还没有人物，
     * 同样隐藏，但语义上区分「没问到」与「问到了、没有」。
     */
    public synchronized List<Person> persons() {
        try {
            connect();
            if (!intelCapable) return null;
            String resp = rpc("{\"op\":\"PERSONS\"}");
            if (resp == null || !resp.contains("\"ok\":true")) return null;
            List<Person> outList = new ArrayList<>();
            for (String obj : ReceiptStore.arrayObjects(resp, "persons")) {
                Person p = new Person();
                p.id = MiniJson.num(obj, "id", -1);
                p.name = MiniJson.str(obj, "name");
                p.count = (int) MiniJson.num(obj, "count", 0);
                p.coverPath = MiniJson.str(obj, "cover_path");
                p.coverBbox = rawObject(obj, "cover_bbox");
                long w = MiniJson.num(obj, "cover_width", -1);
                long h = MiniJson.num(obj, "cover_height", -1);
                p.coverWidth = w > 0 ? (int) w : null;
                p.coverHeight = h > 0 ? (int) h : null;
                if (p.id >= 0) outList.add(p);
            }
            return outList;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 某人物的照片路径列表（PERSON_PHOTOS 命令）。取不到返回
     * null（同 persons() 的口径），人物页据此显示加载失败。
     */
    public synchronized List<String> personPhotos(long personId) {
        try {
            connect();
            if (!intelCapable) return null;
            String resp = rpc("{\"op\":\"PERSON_PHOTOS\",\"person_id\":" + personId + "}");
            if (resp == null || !resp.contains("\"ok\":true")) return null;
            return strArray(resp, "paths");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 取一个值为 JSON 对象的字段原文（如 cover_bbox:{...}）：
     * MiniJson 没有取嵌套对象的能力，这里按括号配平截取；值为
     * null 或字段缺失时返回 null。
     */
    private static String rawObject(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        i = json.indexOf(':', i + key.length() + 2);
        if (i < 0) return null;
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != '{') return null;
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                if (--depth == 0) return json.substring(i, j + 1);
            }
        }
        return null;
    }

    /** 取一个字符串数组字段（如 paths:["a","b"]）的元素（已反转义）。 */
    private static List<String> strArray(String json, String key) {
        List<String> outList = new ArrayList<>();
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return outList;
        i = json.indexOf('[', i + key.length() + 2);
        if (i < 0) return outList;
        i++;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == ']') break;
            if (c == '"') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < json.length()) {
                    char d = json.charAt(i);
                    if (d == '\\' && i + 1 < json.length()) {
                        char e = json.charAt(++i);
                        switch (e) {
                            case 'n': sb.append('\n'); break;
                            case 't': sb.append('\t'); break;
                            case 'r': sb.append('\r'); break;
                            case 'u':
                                if (i + 4 < json.length()) {
                                    try {
                                        sb.append((char) Integer.parseInt(
                                                json.substring(i + 1, i + 5), 16));
                                    } catch (NumberFormatException ignore) { }
                                    i += 4;
                                }
                                break;
                            default: sb.append(e);
                        }
                        i++;
                        continue;
                    }
                    if (d == '"') { i++; break; }
                    sb.append(d);
                    i++;
                }
                outList.add(sb.toString());
                continue;
            }
            i++;
        }
        return outList;
    }

    /**
     * 取一个 JSON 小数字段的值。MiniJson 只有整数解析（num），坐标
     * 是小数，故在这里按同样的「找键 → 跳冒号」口径取数值 token 再
     * 解析；字段缺失或值为 null 时返回 null。
     */
    private static Double dbl(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        i = json.indexOf(':', i + key.length() + 2);
        if (i < 0) return null;
        i++;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        int start = i;
        while (i < json.length() && "-+.0123456789eE".indexOf(json.charAt(i)) >= 0) i++;
        if (i == start) return null;
        try {
            return Double.parseDouble(json.substring(start, i));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Download a PC copy into destDir with offset resume (§6.3): progress is
     * the &lt;name&gt;.part file next to the destination; an interrupted
     * download continues where it stopped. Returns the completed file.
     *
     * When {@code expectedSha256} is known (the PC record's hash), the
     * assembled file is verified against it before finalizing and a
     * mismatch deletes the .part and fails — without it, a stale
     * same-size .part left by another version of the file would be
     * spliced in unnoticed (walkthrough #32).
     */
    public File download(String path, long totalSize, String expectedSha256,
                         File destDir, Progress progress)
            throws IOException {
        if (!destDir.isDirectory() && !destDir.mkdirs()) {
            throw new IOException("cannot create " + destDir);
        }
        String base = path;
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        File dest = new File(destDir, base);
        File part = new File(destDir, base + ".part");
        long offset = part.isFile() ? part.length() : 0;
        if (offset > totalSize) { // stale partial from another version: restart
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            offset = 0;
        }
        try (RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
            raf.seek(offset);
            long done = offset;
            while (done < totalSize) {
                int want = (int) Math.min(512 * 1024, totalSize - done);
                byte[] chunk = read(path, done, want);
                if (chunk.length == 0) throw new IOException("unexpected EOF at " + done);
                raf.write(chunk);
                done += chunk.length;
                if (progress != null) progress.onProgress(done, totalSize);
            }
        }
        if (expectedSha256 != null && !expectedSha256.isEmpty()) {
            String actual = Hash.sha256(part);
            if (!actual.equalsIgnoreCase(expectedSha256)) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                throw new IOException("download integrity check failed for " + path
                        + ": sha256 mismatch (part deleted)");
            }
        }
        if (dest.exists() && !dest.delete()) {
            throw new IOException("cannot replace " + dest);
        }
        if (!part.renameTo(dest)) throw new IOException("cannot finalize " + dest);
        return dest;
    }

    @Override
    public synchronized void close() {
        if (socket != null) {
            try { socket.close(); } catch (IOException ignore) { }
            socket = null;
            in = null;
            out = null;
        }
    }
}
