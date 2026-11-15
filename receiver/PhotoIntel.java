import com.drew.imaging.ImageMetadataReader;
import com.drew.lang.GeoLocation;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.exif.GpsDirectory;
import com.drew.metadata.jpeg.JpegDirectory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 照片智能一期（docs/photo-intelligence-design.md §3；§8 问题 1 已定版：
 * 离线城市库进一期）：EXIF 元数据提取 + 离线城市就近匹配 + 视频元数据。
 *
 * <p>全部在 PC 本地离线完成，结果只写 PC 记录库（photo_meta /
 * analysis_state），不进任何上报通道（设计 §9 红线）。图片解析用
 * metadata-extractor（纯 Java，随引擎包分发，见 receiver/BUILD.md）；
 * 视频走 ffprobe 读 creation_time / location 标签，不做画面分析
 * （§8 问题 5 已定）。坐标存原始 WGS-84、不纠偏；城市只是就近
 * 中心点的市级标签，&gt;300 km 宁可不给（设计 §8 问题 1 定版口径）。
 *
 * <p>本类的方法永不抛进备份链路：{@link #analyze} 兜底捕获一切异常，
 * 以 Outcome 的 status 落账（done / failed / skipped）。
 */
final class PhotoIntel {

    static final String STAGE_EXIF = "exif";
    static final String STAGE_OCR = "ocr";
    static final String STAGE_FACE = "face";
    static final String DONE = "done";
    static final String FAILED = "failed";
    static final String SKIPPED = "skipped";

    /** 解析结果（读不到的字段就是 null，不猜）。 */
    static final class Meta {
        Long takenAt;
        Double lat, lon;
        String city, camera;
        Integer width, height, orientation;
    }

    /** 一次分析的结局：status + （done 时的）meta + （failed/skipped 时的）原因摘要。 */
    static final class Outcome {
        final String status;
        final Meta meta;
        final String error;

        private Outcome(String status, Meta meta, String error) {
            this.status = status;
            this.meta = meta;
            this.error = error;
        }

        static Outcome done(Meta m) { return new Outcome(DONE, m, null); }
        static Outcome failed(String e) { return new Outcome(FAILED, null, e); }
        static Outcome skipped(String why) { return new Outcome(SKIPPED, null, why); }
    }

    // ---------------------------------------------------------------- 入口

    /**
     * 分析一个已落盘文件。图片走 EXIF；视频走 ffprobe；其余直接 skipped。
     * srcMtime/backedAt 是 taken_at 的回退链（设计 §3：EXIF 优先，回退
     * 文件 mtime——这里用记录行里 ingest 时存的源 mtime，再回退备份时间）。
     */
    static Outcome analyze(Path stored, String relPath, long srcMtime, long backedAt) {
        String ext = extOf(relPath);
        try {
            if (isVideoExt(ext)) return analyzeVideo(stored, srcMtime, backedAt);
            if (!isImageExt(ext)) return Outcome.skipped("not a photo or video");
            return analyzeImage(stored, ext, srcMtime, backedAt);
        } catch (Throwable t) {
            return Outcome.failed(brief(t));
        }
    }

    // ---------------------------------------------------------------- 图片 EXIF

    private static Outcome analyzeImage(Path stored, String ext, long srcMtime, long backedAt) {
        Metadata md;
        try {
            md = ImageMetadataReader.readMetadata(stored.toFile());
        } catch (Exception e) {
            // HEIC 读不到不算错（设计任务口径）：标 skipped，不进 failed。
            if (ext.equals("heic") || ext.equals("heif")) {
                return Outcome.skipped("heic metadata unreadable: " + brief(e));
            }
            return Outcome.failed(brief(e));
        }
        Meta m = new Meta();
        ExifSubIFDDirectory sub = md.getFirstDirectoryOfType(ExifSubIFDDirectory.class);
        ExifIFD0Directory ifd0 = md.getFirstDirectoryOfType(ExifIFD0Directory.class);
        if (sub != null) {
            m.takenAt = exifEpoch(strOrNull(sub, ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL), null);
            m.width = intOrNull(sub, ExifSubIFDDirectory.TAG_EXIF_IMAGE_WIDTH, m.width);
            m.height = intOrNull(sub, ExifSubIFDDirectory.TAG_EXIF_IMAGE_HEIGHT, m.height);
        }
        if (ifd0 != null) {
            if (m.takenAt == null) {
                m.takenAt = exifEpoch(strOrNull(ifd0, ExifIFD0Directory.TAG_DATETIME), null);
            }
            m.camera = cameraOf(strOrNull(ifd0, ExifIFD0Directory.TAG_MAKE),
                    strOrNull(ifd0, ExifIFD0Directory.TAG_MODEL));
            m.orientation = intOrNull(ifd0, ExifIFD0Directory.TAG_ORIENTATION, m.orientation);
            m.width = intOrNull(ifd0, ExifIFD0Directory.TAG_IMAGE_WIDTH, m.width);
            m.height = intOrNull(ifd0, ExifIFD0Directory.TAG_IMAGE_HEIGHT, m.height);
        }
        if (m.width == null || m.height == null) {
            JpegDirectory jpg = md.getFirstDirectoryOfType(JpegDirectory.class);
            if (jpg != null) {
                try { if (m.width == null) m.width = jpg.getImageWidth(); } catch (Exception ignore) { }
                try { if (m.height == null) m.height = jpg.getImageHeight(); } catch (Exception ignore) { }
            }
        }
        GpsDirectory gps = md.getFirstDirectoryOfType(GpsDirectory.class);
        if (gps != null) {
            try {
                GeoLocation loc = gps.getGeoLocation();
                if (loc != null && !(loc.getLatitude() == 0.0 && loc.getLongitude() == 0.0)) {
                    m.lat = loc.getLatitude();
                    m.lon = loc.getLongitude();
                }
            } catch (Exception ignore) { }
        }
        if (m.takenAt == null) m.takenAt = srcMtime > 0 ? srcMtime : backedAt;
        if (m.lat != null && m.lon != null) m.city = CityIndex.nearest(m.lat, m.lon);
        return Outcome.done(m);
    }

    private static final DateTimeFormatter EXIF_DT =
            DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss");

    /**
     * EXIF 墙钟时间（无时区）→ epoch ms，按本机时区解释。不能用
     * Directory.getDate / getDateOriginal：metadata-extractor 2.19 在
     * 没有 OffsetTime 标签时把 EXIF 时间当 UTC 换算，凭空多出一个
     * 本地时区偏移（2026-11-14 自测实测 +8h）；getString 的原始串
     * 是准的，所以自己解析。
     */
    private static Long exifEpoch(String text, Long fallback) {
        if (text != null) {
            try {
                return LocalDateTime.parse(text.trim(), EXIF_DT)
                        .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (Exception ignore) { }
        }
        return fallback;
    }

    /** 厂商 + 型号拼接：型号已含厂商前缀时不重复（Canon / Canon EOS R5）。 */
    private static String cameraOf(String make, String model) {
        if (make != null) make = make.trim();
        if (model != null) model = model.trim();
        if (make == null || make.isEmpty()) return (model == null || model.isEmpty()) ? null : model;
        if (model == null || model.isEmpty()) return make;
        if (model.toLowerCase(Locale.ROOT).startsWith(make.toLowerCase(Locale.ROOT))) return model;
        return make + " " + model;
    }

    // ---------------------------------------------------------------- 视频（只读元数据）

    private static final Pattern ISO_GEO = Pattern.compile("^([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)");

    private static Outcome analyzeVideo(Path stored, long srcMtime, long backedAt) {
        if (!BackupReceiver.onPath("ffprobe")) return Outcome.skipped("ffprobe unavailable");
        String json = runCapture(Arrays.asList("ffprobe", "-v", "quiet",
                "-print_format", "json", "-show_format", "-show_streams",
                stored.toString()), 30);
        if (json == null) return Outcome.skipped("ffprobe produced nothing");
        Meta m = new Meta();
        String ct = MiniJson.str(json, "creation_time");
        if (ct != null) {
            try {
                m.takenAt = Instant.parse(ct.trim()).toEpochMilli();
            } catch (Exception ignore) { }
        }
        String loc = MiniJson.str(json, "location");
        if (loc == null) loc = MiniJson.str(json, "location-eng");
        if (loc != null) {
            Matcher g = ISO_GEO.matcher(loc.trim());
            if (g.find()) {
                try {
                    m.lat = Double.parseDouble(g.group(1));
                    m.lon = Double.parseDouble(g.group(2));
                } catch (Exception ignore) { }
            }
        }
        if (m.takenAt == null) return Outcome.skipped("no creation_time in video metadata");
        if (m.lat != null && m.lon != null) m.city = CityIndex.nearest(m.lat, m.lon);
        return Outcome.done(m);
    }

    /** 跑外部工具并收 stdout（runTool 的带输出版；失败/超时/非零退出返回 null）。 */
    private static String runCapture(List<String> cmd, int timeoutSec) {
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Thread gobbler = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    in.transferTo(bos);
                } catch (Exception ignore) { }
            });
            gobbler.setDaemon(true);
            gobbler.start();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            gobbler.join(2000);
            return p.exitValue() == 0 ? bos.toString(StandardCharsets.UTF_8) : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 城市就近匹配

    /**
     * 离线城市库：lib/cities.csv（name,lat,lon），数据来自 GeoNames
     * cities1000 数据集（https://download.geonames.org/export/dump/，
     * CC-BY 许可），裁剪口径：中国地级市全量 + 人口门槛（见
     * receiver/BUILD.md 的数据说明）。Haversine 最近点，&gt;300 km
     * 返回 null——宁可不给，不给错的。
     *
     * <p>载入顺序：classpath 资源 /cities.csv（引擎包把 csv 放在
     * classes 根）→ 工作目录 lib/cities.csv（仓内直跑）→ 代码位置
     * 旁的 ../lib/cities.csv。都找不到则城市恒为 null，EXIF 其余
     * 字段不受影响。
     */
    static final class CityIndex {
        private static final double MAX_KM = 300.0;
        private static final CityIndex INSTANCE = load();

        private final String[] names;
        private final double[] lats, lons;

        private CityIndex(String[] names, double[] lats, double[] lons) {
            this.names = names;
            this.lats = lats;
            this.lons = lons;
        }

        static String nearest(double lat, double lon) {
            return INSTANCE.nearestCity(lat, lon);
        }

        String nearestCity(double lat, double lon) {
            if (names == null) return null;
            double best = Double.MAX_VALUE;
            int bestIdx = -1;
            for (int i = 0; i < names.length; i++) {
                double d = haversineKm(lat, lon, lats[i], lons[i]);
                if (d < best) {
                    best = d;
                    bestIdx = i;
                }
            }
            return bestIdx >= 0 && best <= MAX_KM ? names[bestIdx] : null;
        }

        private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
            double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
            double dp = Math.toRadians(lat2 - lat1), dl = Math.toRadians(lon2 - lon1);
            double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                    + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
            return 6371.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        }

        private static CityIndex load() {
            InputStream in = null;
            String source = null;
            try {
                in = PhotoIntel.class.getResourceAsStream("/cities.csv");
                if (in != null) source = "classpath";
            } catch (Exception ignore) { }
            if (in == null) {
                for (Path cand : new Path[]{
                        Paths.get("lib", "cities.csv"),
                        codeDirSiblingLib()}) {
                    try {
                        if (cand != null && Files.isRegularFile(cand)) {
                            in = Files.newInputStream(cand);
                            source = cand.toString();
                            break;
                        }
                    } catch (Exception ignore) { }
                }
            }
            if (in == null) {
                BackupReceiver.log("photo intel: cities.csv not found — city matching disabled");
                return new CityIndex(null, null, null);
            }
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                java.util.List<String> ns = new java.util.ArrayList<>();
                java.util.List<Double> la = new java.util.ArrayList<>(), lo = new java.util.ArrayList<>();
                String line;
                boolean header = true;
                while ((line = r.readLine()) != null) {
                    if (header) { header = false; continue; }
                    int i1 = line.lastIndexOf(',');
                    int i2 = i1 < 0 ? -1 : line.lastIndexOf(',', i1 - 1);
                    if (i2 <= 0) continue;
                    try {
                        ns.add(line.substring(0, i2).trim());
                        la.add(Double.parseDouble(line.substring(i2 + 1, i1).trim()));
                        lo.add(Double.parseDouble(line.substring(i1 + 1).trim()));
                    } catch (NumberFormatException ignore) { }
                }
                String[] names = ns.toArray(new String[0]);
                double[] lats = new double[names.length], lons = new double[names.length];
                for (int i = 0; i < names.length; i++) {
                    lats[i] = la.get(i);
                    lons[i] = lo.get(i);
                }
                BackupReceiver.log("photo intel: cities.csv loaded (" + names.length
                        + " cities, source: " + source + ", GeoNames CC-BY)");
                return new CityIndex(names, lats, lons);
            } catch (Exception e) {
                BackupReceiver.log("photo intel: cities.csv load failed: " + e);
                return new CityIndex(null, null, null);
            }
        }

        /** classes/jar 所在目录的 ../lib/cities.csv（引擎包与仓内布局的兜底）。 */
        private static Path codeDirSiblingLib() {
            try {
                File loc = new File(PhotoIntel.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI());
                Path dir = loc.isFile() ? loc.toPath().getParent() : loc.toPath();
                return dir == null || dir.getParent() == null ? null
                        : dir.getParent().resolve("lib").resolve("cities.csv");
            } catch (Exception e) {
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static String extOf(String path) {
        String name = path == null ? "" : path;
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** relPath 是否图片（扩展名口径与 isImageExt 一致；二期 OCR 阶段分流用）。 */
    static boolean isImagePath(String relPath) {
        return isImageExt(extOf(relPath));
    }

    private static boolean isImageExt(String ext) {
        switch (ext) {
            case "jpg": case "jpeg": case "png": case "gif": case "bmp":
            case "webp": case "heic": case "heif":
                return true;
            default:
                return false;
        }
    }

    private static boolean isVideoExt(String ext) {
        switch (ext) {
            case "mp4": case "mov": case "mkv": case "avi": case "webm":
            case "3gp": case "m4v":
                return true;
            default:
                return false;
        }
    }

    private static Integer intOrNull(com.drew.metadata.Directory dir, int tag, Integer prev) {
        if (prev != null) return prev;
        try {
            Integer v = dir.getInteger(tag);
            return v;
        } catch (Exception e) {
            return prev;
        }
    }

    private static String strOrNull(com.drew.metadata.Directory dir, int tag) {
        try {
            String s = dir.getString(tag);
            return s == null || s.trim().isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static String brief(Throwable t) {
        String s = String.valueOf(t);
        return s.length() > 160 ? s.substring(0, 160) : s;
    }
}
