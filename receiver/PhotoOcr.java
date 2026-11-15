import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtProvider;
import ai.onnxruntime.OrtSession;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * 照片智能二期（docs/photo-intelligence-design.md §4.1，引擎口径已定版：
 * ONNX 版，与三期共用 ONNX Runtime）：离线 OCR —— RapidOCR 的
 * PP-OCRv4 mobile 三件（det / rec / cls，ONNX 格式）+ ppocr_keys_v1
 * 字典，模型与字典在 lib/models/ocr/（来源见 receiver/BUILD.md）。
 *
 * <p>预处理 / 后处理全部纯 Java 实现（不引 OpenCV）：det 走 DBNet
 * 概率图 → 二值化 → 连通域 → 凸包最小外接矩形 → unclip 近似扩张；
 * 文本框经单应变换透视矫正裁出，cls 判 180° 旋转，rec 做 CTC 贪心
 * 解码。推理走 ONNX Runtime Java 绑定（com.microsoft.onnxruntime）。
 *
 * <p>与 {@link PhotoIntel} 同纪律：方法永不抛进备份链路，一切异常
 * 收敛为 OcrOutcome 的 status（done / failed / skipped）。结果只写
 * PC 本地记录库（photo_text），不进任何上报通道（设计 §9 红线）。
 */
final class PhotoOcr {

    /** 一条识别出的文字块：box 是原图坐标的四边形（8 个数，tl→tr→br→bl）。 */
    static final class Block {
        float[] box;
        String text;
        float score;
    }

    /** OCR 结局：done 时带全文与块 JSON；failed/skipped 时带原因摘要。 */
    static final class OcrOutcome {
        final String status;
        final String text;
        final String blocksJson;
        final String error;

        private OcrOutcome(String status, String text, String blocksJson, String error) {
            this.status = status;
            this.text = text;
            this.blocksJson = blocksJson;
            this.error = error;
        }

        static OcrOutcome done(String text, String blocksJson) {
            return new OcrOutcome(PhotoIntel.DONE, text, blocksJson, null);
        }

        static OcrOutcome failed(String e) {
            return new OcrOutcome(PhotoIntel.FAILED, null, null, e);
        }

        static OcrOutcome skipped(String why) {
            return new OcrOutcome(PhotoIntel.SKIPPED, null, null, why);
        }
    }

    // ---------------------------------------------------------------- 入口

    /** 识别前长边上限（设计 §4.1：降采样提速、控内存）。 */
    private static final int MAX_SIDE = 1920;

    /**
     * 识别一张已落盘图片中的文字。orientation 是 photo_meta 里的 EXIF
     * 方向（可为 null）：先按它把像素转正再识别，否则相机照片里的
     * 文字是躺着的。只处理图片；解码不了的格式（HEIC/WebP 等
     * ImageIO 不支持的）标 skipped 而非 failed。
     */
    static OcrOutcome recognize(Path stored, String relPath, Integer orientation) {
        try {
            String ext = extOf(relPath);
            if (ext.equals("heic") || ext.equals("heif") || ext.equals("webp")) {
                return OcrOutcome.skipped("format not decodable: " + ext);
            }
            BufferedImage img;
            try {
                img = ImageIO.read(stored.toFile());
            } catch (Exception e) {
                return OcrOutcome.failed("image decode failed: " + brief(e));
            }
            if (img == null) return OcrOutcome.failed("image decode failed (unsupported format)");
            Engine eng = engine();
            if (eng == null) {
                return OcrOutcome.skipped("ocr unavailable: " + engineError);
            }
            img = applyOrientation(img, orientation);
            img = downscale(img, MAX_SIDE);
            List<float[]> quads = eng.detect(img);
            List<Block> blocks = new ArrayList<>();
            for (float[] quad : quads) {
                BufferedImage crop = warpCrop(img, quad);
                if (crop == null) continue;
                if (crop.getHeight() > crop.getWidth() * 1.5) {
                    crop = rotate90Ccw(crop); // 竖排文字框：转正再识别（RapidOCR 同口径）
                }
                boolean flipped = eng.needsFlip180(crop);
                String[] rs = eng.recognizeLine(flipped ? rotate180(crop) : crop);
                if ((rs == null || rs[0].isEmpty()) && flipped) {
                    // cls 误判兜底：翻转后一个字都认不出来时，回退到未
                    // 翻转的裁图再认一次——紧裁的纯拉丁文本行上 cls 偶
                    // 有 >0.9 的误报（2026-11-14 自测实测：Invoice 行）。
                    // 只在翻转分支才付第二次 rec 的成本。
                    rs = eng.recognizeLine(crop);
                }
                if (rs == null || rs[0].isEmpty()) continue;
                Block b = new Block();
                b.box = quad;
                b.text = rs[0];
                b.score = Float.parseFloat(rs[1]);
                blocks.add(b);
            }
            sortReadingOrder(blocks);
            StringBuilder text = new StringBuilder();
            StringBuilder json = new StringBuilder("[");
            for (int i = 0; i < blocks.size(); i++) {
                Block b = blocks.get(i);
                if (i > 0) {
                    text.append('\n');
                    json.append(',');
                }
                text.append(b.text);
                json.append("{\"box\":[");
                for (int k = 0; k < 8; k++) {
                    if (k > 0) json.append(',');
                    json.append(Math.round(b.box[k]));
                }
                json.append("],\"text\":\"").append(MiniJson.esc(b.text))
                        .append("\",\"score\":")
                        .append(String.format(Locale.ROOT, "%.3f", b.score))
                        .append('}');
            }
            json.append(']');
            return OcrOutcome.done(text.toString(), json.toString());
        } catch (Throwable t) {
            return OcrOutcome.failed(brief(t));
        }
    }

    // ---------------------------------------------------------------- 引擎（懒加载单例）

    private static volatile Engine engine;
    private static volatile String engineError;

    private static Engine engine() {
        Engine e = engine;
        if (e != null) return e;
        synchronized (PhotoOcr.class) {
            if (engine != null) return engine;
            try {
                engine = new Engine();
                BackupReceiver.log("photo ocr: engine ready (providers="
                        + OrtEnvironment.getAvailableProviders() + ")");
            } catch (Throwable t) {
                engineError = brief(t);
                BackupReceiver.log("photo ocr: engine init failed: " + engineError);
                return null;
            }
            return engine;
        }
    }

    private static final String[] MODEL_FILES = {
            "ch_PP-OCRv4_det_mobile.onnx",
            "ch_PP-OCRv4_rec_mobile.onnx",
            "ch_ppocr_mobile_v2.0_cls_mobile.onnx",
            "ppocr_keys_v1.txt"};

    /**
     * 模型文件定位（仿一期 CityIndex 的三级回退）：classpath 资源
     * /models/ocr/（引擎包若把模型放进 classes 根）→ 工作目录
     * lib/models/ocr（仓内直跑）→ 代码位置旁的 ../lib/models/ocr
     * （引擎包布局：app/classes 的同级 app/lib/models/ocr）。
     */
    private static byte[] loadModelBytes(String name) throws Exception {
        try (InputStream in = PhotoOcr.class.getResourceAsStream("/models/ocr/" + name)) {
            if (in != null) return in.readAllBytes();
        } catch (Exception ignore) { }
        for (Path cand : new Path[]{
                Paths.get("lib", "models", "ocr", name),
                codeDirSiblingLib(name)}) {
            if (cand != null && Files.isRegularFile(cand)) {
                return Files.readAllBytes(cand);
            }
        }
        return null;
    }

    private static Path codeDirSiblingLib(String name) {
        try {
            File loc = new File(PhotoOcr.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path dir = loc.isFile() ? loc.toPath().getParent() : loc.toPath();
            return dir == null || dir.getParent() == null ? null
                    : dir.getParent().resolve("lib").resolve("models")
                            .resolve("ocr").resolve(name);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> loadDict(byte[] bytes) throws Exception {
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new java.io.ByteArrayInputStream(bytes),
                        StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                out.add(line);
            }
        }
        // 文件末行若为空行不算字符（ppocr_keys_v1 正常无此情况，防一手）。
        while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    static final class Engine {
        final OrtEnvironment env;
        final OrtSession det, rec, cls;
        final String detIn, recIn, clsIn;
        final List<String> dict;

        Engine() throws Exception {
            byte[][] files = new byte[MODEL_FILES.length][];
            for (int i = 0; i < MODEL_FILES.length; i++) {
                files[i] = loadModelBytes(MODEL_FILES[i]);
                if (files[i] == null) {
                    throw new IllegalStateException("model file not found: " + MODEL_FILES[i]);
                }
            }
            env = OrtEnvironment.getEnvironment();
            try (OrtSession.SessionOptions opts = sessionOptions()) {
                det = env.createSession(files[0], opts);
            }
            try (OrtSession.SessionOptions opts = sessionOptions()) {
                rec = env.createSession(files[1], opts);
            }
            try (OrtSession.SessionOptions opts = sessionOptions()) {
                cls = env.createSession(files[2], opts);
            }
            detIn = det.getInputNames().iterator().next();
            recIn = rec.getInputNames().iterator().next();
            clsIn = cls.getInputNames().iterator().next();
            dict = loadDict(files[3]);
        }

        /**
         * 执行提供者策略：运行时若提供 CUDA 则优先 GPU，否则 CPU。
         * 当前随包的是 CPU 工件（Maven Central 的
         * com.microsoft.onnxruntime:onnxruntime，不含 CUDA provider，
         * getAvailableProviders 只报 CPU）；日后换成 onnxruntime_gpu
         * 工件即可自动点亮，无需改代码。本机 Intel 核显无 CUDA
         * 路径，实际跑 CPU。
         */
        private static OrtSession.SessionOptions sessionOptions() throws OrtException {
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            try {
                if (OrtEnvironment.getAvailableProviders().contains(OrtProvider.CUDA)) {
                    opts.addCUDA(0);
                    BackupReceiver.log("photo ocr: CUDA provider enabled");
                }
            } catch (OrtException e) {
                BackupReceiver.log("photo ocr: CUDA enable failed, CPU fallback: "
                        + e.getMessage());
            }
            // 分析是后台任务，别抢满 CPU 影响备份与桌面交互。
            opts.setIntraOpNumThreads(2);
            return opts;
        }

        // ------------------------------------------------------------ det

        private static final int DET_LIMIT_SIDE = 960;
        private static final float DET_THRESH = 0.3f;
        private static final double DET_BOX_THRESH = 0.5;
        private static final double DET_UNCLIP_RATIO = 1.5;
        private static final int MAX_BOXES = 300;

        /**
         * DBNet 检测：返回原图坐标下的文本框四边形列表（每框 8 个数，
         * tl→tr→br→bl）。后处理是近似实现：概率图二值化 → 连通域 →
         * 以连通域像素集的凸包最小外接矩形代替轮廓多边形，unclip 用
         * DB 公式 distance = area * ratio / perimeter（area/perimeter
         * 都按像素集估算）。对印刷体行文本足够；极端旋转/粘连文本的
         * 框精度弱于 OpenCV 轮廓版，心里有数。
         */
        List<float[]> detect(BufferedImage img) throws OrtException {
            int W = img.getWidth(), H = img.getHeight();
            double ratio = Math.max(W, H) > DET_LIMIT_SIDE
                    ? (double) DET_LIMIT_SIDE / Math.max(W, H) : 1.0;
            int newW = Math.max(32, (int) Math.round(W * ratio / 32.0) * 32);
            int newH = Math.max(32, (int) Math.round(H * ratio / 32.0) * 32);
            double ratioW = (double) newW / W, ratioH = (double) newH / H;
            BufferedImage resized = resize(img, newW, newH);
            float[] data = new float[3 * newW * newH];
            int[] px = resized.getRGB(0, 0, newW, newH, null, 0, newW);
            // PaddleOCR 口径：OpenCV 读图的 BGR 通道序不交换，直接按
            // mean/std 逐通道归一化（mean/std 数组也按这个序应用）。
            float[] mean = {0.485f, 0.456f, 0.406f};
            float[] std = {0.229f, 0.224f, 0.225f};
            for (int i = 0; i < px.length; i++) {
                int rgb = px[i];
                data[i] = ((rgb & 0xFF) / 255f - mean[0]) / std[0];                 // B
                data[newW * newH + i] = (((rgb >> 8) & 0xFF) / 255f - mean[1]) / std[1]; // G
                data[2 * newW * newH + i] = (((rgb >> 16) & 0xFF) / 255f - mean[2]) / std[2]; // R
            }
            float[][] prob;
            try (OnnxTensor tensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(data), new long[]{1, 3, newH, newW});
                 OrtSession.Result res = det.run(java.util.Collections.singletonMap(detIn, tensor))) {
                float[][][][] out = (float[][][][]) res.get(0).getValue();
                prob = out[0][0];
            }
            int ph = prob.length, pw = prob[0].length;
            boolean[] bin = new boolean[pw * ph];
            for (int y = 0; y < ph; y++) {
                for (int x = 0; x < pw; x++) {
                    bin[y * pw + x] = prob[y][x] > DET_THRESH;
                }
            }
            List<Comp> comps = components(bin, pw, ph, prob);
            comps.sort((a, b) -> Double.compare(b.score, a.score));
            List<float[]> boxes = new ArrayList<>();
            for (Comp c : comps) {
                if (boxes.size() >= MAX_BOXES) break;
                if (c.score < DET_BOX_THRESH) continue;
                double[][] rect = minAreaRect(c.boundary);
                if (rect == null) continue;
                // unclip 近似：矩形四边各外扩 d（DB 公式）。
                double d = c.area * DET_UNCLIP_RATIO / Math.max(1, c.perimeter);
                double[][] exp = expandRect(rect, d);
                double wSide = Math.min(dist(exp[0], exp[1]), dist(exp[3], exp[2]));
                double hSide = Math.min(dist(exp[0], exp[3]), dist(exp[1], exp[2]));
                if (Math.min(wSide, hSide) < 3) continue;
                float[] quad = new float[8];
                double sx = (double) pw / newW, sy = (double) ph / newH;
                for (int k = 0; k < 4; k++) {
                    double cx = clamp(exp[k][0], 0, pw - 1) / sx / ratioW;
                    double cy = clamp(exp[k][1], 0, ph - 1) / sy / ratioH;
                    quad[k * 2] = (float) cx;
                    quad[k * 2 + 1] = (float) cy;
                }
                boxes.add(orderQuad(quad));
            }
            return boxes;
        }

        // ------------------------------------------------------------ cls

        /** cls 模型：裁剪图是倒置文本（180°）且置信 >0.9 时返回 true。 */
        boolean needsFlip180(BufferedImage crop) throws OrtException {
            BufferedImage r = resize(crop, 80, 48);
            float[] data = normTensor(r, 80, 48);
            try (OnnxTensor tensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(data), new long[]{1, 3, 48, 80});
                 OrtSession.Result res = cls.run(java.util.Collections.singletonMap(clsIn, tensor))) {
                float[][] out = (float[][]) res.get(0).getValue();
                return out[0].length > 1 && out[0][1] > 0.9f;
            }
        }

        // ------------------------------------------------------------ rec

        /**
         * rec 模型 + CTC 贪心解码。返回 [文本, 平均置信]；无字返回
         * ["", "0"]。字典口径（PaddleOCR）：输出 0 号是 blank，k 号
         * 对应字典第 k-1 个字符；若模型输出类别数 = 字典行数 + 2，
         * 最后一类是空格（use_space_char 的追加位）。
         */
        String[] recognizeLine(BufferedImage crop) throws OrtException {
            int h = 48;
            int w = (int) Math.round(h * (double) crop.getWidth() / crop.getHeight());
            w = Math.max(16, Math.min(3200, w));
            BufferedImage r = resize(crop, w, h);
            float[] data = normTensor(r, w, h);
            float[][][] out;
            try (OnnxTensor tensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(data), new long[]{1, 3, h, w});
                 OrtSession.Result res = rec.run(java.util.Collections.singletonMap(recIn, tensor))) {
                out = (float[][][]) res.get(0).getValue();
            }
            float[][] steps = out[0];
            int classes = steps[0].length;
            StringBuilder sb = new StringBuilder();
            double scoreSum = 0;
            int scoreN = 0;
            int prev = -1;
            for (float[] step : steps) {
                int best = 0;
                float bestV = step[0];
                for (int i = 1; i < classes; i++) {
                    if (step[i] > bestV) {
                        bestV = step[i];
                        best = i;
                    }
                }
                if (best != 0 && best != prev) {
                    String ch = charOf(best, classes);
                    if (ch != null) {
                        sb.append(ch);
                        scoreSum += bestV;
                        scoreN++;
                    }
                }
                prev = best;
            }
            double score = scoreN == 0 ? 0 : scoreSum / scoreN;
            return new String[]{sb.toString(),
                    String.format(Locale.ROOT, "%.4f", score)};
        }

        private String charOf(int idx, int classes) {
            // idx 是 1 起的字符位（0=blank 已在调用处排除）。
            if (idx >= 1 && idx <= dict.size()) return dict.get(idx - 1);
            if (idx == dict.size() + 1 && classes == dict.size() + 2) return " ";
            return null;
        }

        /** rec/cls 共用归一化：BGR、(v/255 − 0.5) / 0.5，NCHW 布局。 */
        private float[] normTensor(BufferedImage img, int w, int h) {
            int[] px = img.getRGB(0, 0, w, h, null, 0, w);
            float[] data = new float[3 * w * h];
            for (int i = 0; i < px.length; i++) {
                int rgb = px[i];
                data[i] = (rgb & 0xFF) / 127.5f - 1f;
                data[w * h + i] = ((rgb >> 8) & 0xFF) / 127.5f - 1f;
                data[2 * w * h + i] = ((rgb >> 16) & 0xFF) / 127.5f - 1f;
            }
            return data;
        }
    }

    // ---------------------------------------------------------------- 连通域 + 几何

    private static final class Comp {
        List<double[]> boundary = new ArrayList<>();
        int area;
        int perimeter;
        double score;
    }

    /** 8 邻域连通域标记；顺带收集边界点、面积、周长近似与平均概率分。 */
    private static List<Comp> components(boolean[] bin, int w, int h, float[][] prob) {
        List<Comp> out = new ArrayList<>();
        boolean[] seen = new boolean[w * h];
        int[] stack = new int[w * h];
        for (int start = 0; start < w * h; start++) {
            if (!bin[start] || seen[start]) continue;
            Comp c = new Comp();
            int sp = 0;
            stack[sp++] = start;
            seen[start] = true;
            double scoreSum = 0;
            List<Integer> members = new ArrayList<>();
            while (sp > 0) {
                int cur = stack[--sp];
                int cx = cur % w, cy = cur / w;
                members.add(cur);
                c.area++;
                scoreSum += prob[cy][cx];
                boolean boundary = false;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = cx + dx, ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) {
                            boundary = true;
                            continue;
                        }
                        int ni = ny * w + nx;
                        if (!bin[ni]) {
                            boundary = true;
                        } else if (!seen[ni]) {
                            seen[ni] = true;
                            stack[sp++] = ni;
                        }
                    }
                }
                if (boundary) {
                    c.boundary.add(new double[]{cx, cy});
                    c.perimeter++;
                }
            }
            if (c.area >= 10 && !c.boundary.isEmpty()) {
                c.score = scoreSum / c.area;
                out.add(c);
            }
        }
        return out;
    }

    /** 单调链凸包（返回逆时针点列，不含重复首尾）。 */
    private static List<double[]> convexHull(List<double[]> pts) {
        List<double[]> p = new ArrayList<>(pts);
        p.sort((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0])
                : Double.compare(a[1], b[1]));
        // 去重
        List<double[]> u = new ArrayList<>();
        for (double[] q : p) {
            if (!u.isEmpty()) {
                double[] last = u.get(u.size() - 1);
                if (last[0] == q[0] && last[1] == q[1]) continue;
            }
            u.add(q);
        }
        if (u.size() <= 1) return u;
        List<double[]> lower = new ArrayList<>(), upper = new ArrayList<>();
        for (double[] q : u) {
            while (lower.size() >= 2
                    && cross(lower.get(lower.size() - 2), lower.get(lower.size() - 1), q) <= 0) {
                lower.remove(lower.size() - 1);
            }
            lower.add(q);
        }
        for (int i = u.size() - 1; i >= 0; i--) {
            double[] q = u.get(i);
            while (upper.size() >= 2
                    && cross(upper.get(upper.size() - 2), upper.get(upper.size() - 1), q) <= 0) {
                upper.remove(upper.size() - 1);
            }
            upper.add(q);
        }
        lower.remove(lower.size() - 1);
        upper.remove(upper.size() - 1);
        lower.addAll(upper);
        return lower;
    }

    private static double cross(double[] o, double[] a, double[] b) {
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    }

    /** 凸包上的最小面积外接矩形（旋转卡尺的简化版：逐边对齐求包围盒）。 */
    private static double[][] minAreaRect(List<double[]> pts) {
        List<double[]> hull = convexHull(pts);
        if (hull.isEmpty()) return null;
        if (hull.size() == 1) {
            double[] q = hull.get(0);
            return new double[][]{{q[0], q[1]}, {q[0] + 1, q[1]},
                    {q[0] + 1, q[1] + 1}, {q[0], q[1] + 1}};
        }
        double bestArea = Double.MAX_VALUE;
        double[][] best = null;
        int n = hull.size();
        for (int i = 0; i < n; i++) {
            double[] a = hull.get(i), b = hull.get((i + 1) % n);
            double ang = Math.atan2(b[1] - a[1], b[0] - a[0]);
            double cos = Math.cos(-ang), sin = Math.sin(-ang);
            double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
            double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (double[] q : hull) {
                double rx = q[0] * cos - q[1] * sin;
                double ry = q[0] * sin + q[1] * cos;
                minX = Math.min(minX, rx);
                maxX = Math.max(maxX, rx);
                minY = Math.min(minY, ry);
                maxY = Math.max(maxY, ry);
            }
            double area = (maxX - minX) * (maxY - minY);
            if (area < bestArea) {
                bestArea = area;
                double cosB = Math.cos(ang), sinB = Math.sin(ang);
                double[][] corners = {{minX, minY}, {maxX, minY}, {maxX, maxY}, {minX, maxY}};
                best = new double[4][2];
                for (int k = 0; k < 4; k++) {
                    best[k][0] = corners[k][0] * cosB - corners[k][1] * sinB;
                    best[k][1] = corners[k][0] * sinB + corners[k][1] * cosB;
                }
            }
        }
        return best;
    }

    /** 矩形四边各外扩 d：按中心 + 两轴半长 + d 重组四角。 */
    private static double[][] expandRect(double[][] rect, double d) {
        double cx = (rect[0][0] + rect[2][0]) / 2, cy = (rect[0][1] + rect[2][1]) / 2;
        double ux = rect[1][0] - rect[0][0], uy = rect[1][1] - rect[0][1];
        double vx = rect[3][0] - rect[0][0], vy = rect[3][1] - rect[0][1];
        double lu = Math.hypot(ux, uy), lv = Math.hypot(vx, vy);
        if (lu < 1e-6 || lv < 1e-6) return rect;
        ux /= lu;
        uy /= lu;
        vx /= lv;
        vy /= lv;
        double hu = lu / 2 + d, hv = lv / 2 + d;
        return new double[][]{
                {cx - hu * ux - hv * vx, cy - hu * uy - hv * vy},
                {cx + hu * ux - hv * vx, cy + hu * uy - hv * vy},
                {cx + hu * ux + hv * vx, cy + hu * uy + hv * vy},
                {cx - hu * ux + hv * vx, cy - hu * uy + hv * vy}};
    }

    /** 四点排序为 tl→tr→br→bl。 */
    private static float[] orderQuad(float[] q) {
        double[][] p = new double[4][2];
        for (int i = 0; i < 4; i++) {
            p[i][0] = q[i * 2];
            p[i][1] = q[i * 2 + 1];
        }
        return orderQuad(p);
    }

    private static float[] orderQuad(double[][] p) {
        int tl = 0, br = 0, tr = 0, bl = 0;
        double bestTl = Double.MAX_VALUE, bestBr = -Double.MAX_VALUE;
        double bestTr = -Double.MAX_VALUE, bestBl = Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            double s = p[i][0] + p[i][1];
            double d = p[i][0] - p[i][1];
            if (s < bestTl) { bestTl = s; tl = i; }
            if (s > bestBr) { bestBr = s; br = i; }
            if (d > bestTr) { bestTr = d; tr = i; }
            if (d < bestBl) { bestBl = d; bl = i; }
        }
        int[] idx = {tl, tr, br, bl};
        float[] out = new float[8];
        for (int i = 0; i < 4; i++) {
            out[i * 2] = (float) p[idx[i]][0];
            out[i * 2 + 1] = (float) p[idx[i]][1];
        }
        return out;
    }

    private static double dist(double[] a, double[] b) {
        return Math.hypot(a[0] - b[0], a[1] - b[1]);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------------------------------------------------------------- 图像小工具

    private static BufferedImage resize(BufferedImage img, int w, int h) {
        if (img.getWidth() == w && img.getHeight() == h) return img;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static BufferedImage downscale(BufferedImage img, int maxSide) {
        int w = img.getWidth(), h = img.getHeight();
        int m = Math.max(w, h);
        if (m <= maxSide) return img;
        double s = (double) maxSide / m;
        return resize(img, Math.max(1, (int) Math.round(w * s)),
                Math.max(1, (int) Math.round(h * s)));
    }

    /** EXIF 方向转正（逐像素索引映射，1..8 全口径；null/1 原样返回）。 */
    static BufferedImage applyOrientation(BufferedImage img, Integer orientation) {
        if (orientation == null || orientation == 1) return img;
        int o = orientation;
        if (o < 2 || o > 8) return img;
        int W = img.getWidth(), H = img.getHeight();
        int[] src = img.getRGB(0, 0, W, H, null, 0, W);
        boolean swap = o >= 5;
        int OW = swap ? H : W, OH = swap ? W : H;
        int[] dst = new int[OW * OH];
        for (int y = 0; y < OH; y++) {
            for (int x = 0; x < OW; x++) {
                int sx, sy;
                switch (o) {
                    case 2 -> { sx = W - 1 - x; sy = y; }
                    case 3 -> { sx = W - 1 - x; sy = H - 1 - y; }
                    case 4 -> { sx = x; sy = H - 1 - y; }
                    case 5 -> { sx = y; sy = x; }
                    case 6 -> { sx = y; sy = H - 1 - x; }
                    case 7 -> { sx = W - 1 - y; sy = H - 1 - x; }
                    case 8 -> { sx = W - 1 - y; sy = x; }
                    default -> { sx = x; sy = y; }
                }
                dst[y * OW + x] = src[sy * W + sx];
            }
        }
        BufferedImage out = new BufferedImage(OW, OH, BufferedImage.TYPE_INT_RGB);
        out.setRGB(0, 0, OW, OH, dst, 0, OW);
        return out;
    }

    private static BufferedImage rotate180(BufferedImage img) {
        int W = img.getWidth(), H = img.getHeight();
        int[] src = img.getRGB(0, 0, W, H, null, 0, W);
        int[] dst = new int[src.length];
        for (int i = 0; i < src.length; i++) dst[src.length - 1 - i] = src[i];
        BufferedImage out = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        out.setRGB(0, 0, W, H, dst, 0, W);
        return out;
    }

    private static BufferedImage rotate90Ccw(BufferedImage img) {
        int W = img.getWidth(), H = img.getHeight();
        int[] src = img.getRGB(0, 0, W, H, null, 0, W);
        int OW = H, OH = W;
        int[] dst = new int[src.length];
        for (int y = 0; y < OH; y++) {
            for (int x = 0; x < OW; x++) {
                dst[y * OW + x] = src[x * W + (W - 1 - y)];
            }
        }
        BufferedImage out = new BufferedImage(OW, OH, BufferedImage.TYPE_INT_RGB);
        out.setRGB(0, 0, OW, OH, dst, 0, OW);
        return out;
    }

    /**
     * 按四边形从原图透视矫正裁出文本行（单应变换 + 双线性采样，
     * RapidOCR 的 getRotateCropImage 等价物）。quad 已排序
     * tl→tr→br→bl；目标宽/高取对边长的较大者。
     */
    private static BufferedImage warpCrop(BufferedImage img, float[] quad) {
        double[] tl = {quad[0], quad[1]}, tr = {quad[2], quad[3]};
        double[] br = {quad[4], quad[5]}, bl = {quad[6], quad[7]};
        int w = (int) Math.round(Math.max(dist(tl, tr), dist(bl, br)));
        int h = (int) Math.round(Math.max(dist(tl, bl), dist(tr, br)));
        if (w < 2 || h < 2) return null;
        double[][] srcPts = {tl, tr, br, bl};
        double[][] dstPts = {{0, 0}, {w, 0}, {w, h}, {0, h}};
        double[] hom = homography(dstPts, srcPts); // dst → src
        if (hom == null) return null;
        int W = img.getWidth(), H = img.getHeight();
        int[] src = img.getRGB(0, 0, W, H, null, 0, W);
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int[] dst = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double den = hom[6] * x + hom[7] * y + hom[8];
                double sx = (hom[0] * x + hom[1] * y + hom[2]) / den;
                double sy = (hom[3] * x + hom[4] * y + hom[5]) / den;
                dst[y * w + x] = bilinear(src, W, H, sx, sy);
            }
        }
        out.setRGB(0, 0, w, h, dst, 0, w);
        return out;
    }

    private static int bilinear(int[] src, int W, int H, double sx, double sy) {
        if (sx < -1 || sy < -1 || sx > W || sy > H) return 0xFFFFFF;
        int x0 = (int) Math.floor(sx), y0 = (int) Math.floor(sy);
        double fx = sx - x0, fy = sy - y0;
        int c00 = pxAt(src, W, H, x0, y0), c10 = pxAt(src, W, H, x0 + 1, y0);
        int c01 = pxAt(src, W, H, x0, y0 + 1), c11 = pxAt(src, W, H, x0 + 1, y0 + 1);
        int r = chan(c00, c10, c01, c11, fx, fy, 16);
        int g = chan(c00, c10, c01, c11, fx, fy, 8);
        int b = chan(c00, c10, c01, c11, fx, fy, 0);
        return (r << 16) | (g << 8) | b;
    }

    private static int pxAt(int[] src, int W, int H, int x, int y) {
        if (x < 0 || y < 0 || x >= W || y >= H) return 0xFFFFFF;
        return src[y * W + x];
    }

    private static int chan(int c00, int c10, int c01, int c11,
                            double fx, double fy, int shift) {
        double v = ((c00 >> shift) & 0xFF) * (1 - fx) * (1 - fy)
                + ((c10 >> shift) & 0xFF) * fx * (1 - fy)
                + ((c01 >> shift) & 0xFF) * (1 - fx) * fy
                + ((c11 >> shift) & 0xFF) * fx * fy;
        return (int) Math.round(v);
    }

    /** 4 点对应求单应矩阵（dst→src 方向，h8 归一为 1），8×8 高斯消元。 */
    private static double[] homography(double[][] from, double[][] to) {
        double[][] A = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double X = from[i][0], Y = from[i][1];
            double x = to[i][0], y = to[i][1];
            A[i * 2] = new double[]{X, Y, 1, 0, 0, 0, -x * X, -x * Y, x};
            A[i * 2 + 1] = new double[]{0, 0, 0, X, Y, 1, -y * X, -y * Y, y};
        }
        for (int col = 0; col < 8; col++) {
            int piv = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(A[r][col]) > Math.abs(A[piv][col])) piv = r;
            }
            if (Math.abs(A[piv][col]) < 1e-12) return null;
            double[] tmp = A[col];
            A[col] = A[piv];
            A[piv] = tmp;
            for (int r = 0; r < 8; r++) {
                if (r == col) continue;
                double f = A[r][col] / A[col][col];
                for (int c = col; c < 9; c++) A[r][c] -= f * A[col][c];
            }
        }
        double[] h = new double[9];
        for (int i = 0; i < 8; i++) h[i] = A[i][8] / A[i][i];
        h[8] = 1;
        return h;
    }

    /** 阅读顺序：先按纵向重叠分行，行内按 x，全局按行顶。 */
    private static void sortReadingOrder(List<Block> blocks) {
        blocks.sort(Comparator.comparingDouble(PhotoOcr::centerY));
        List<List<Block>> lines = new ArrayList<>();
        for (Block b : blocks) {
            double top = minY(b), bot = maxY(b);
            List<Block> placed = null;
            for (List<Block> line : lines) {
                double lt = Double.MAX_VALUE, lb = -Double.MAX_VALUE;
                for (Block o : line) {
                    lt = Math.min(lt, minY(o));
                    lb = Math.max(lb, maxY(o));
                }
                double overlap = Math.min(bot, lb) - Math.max(top, lt);
                double minH = Math.min(bot - top, lb - lt);
                if (minH > 0 && overlap > 0.5 * minH) {
                    placed = line;
                    break;
                }
            }
            if (placed == null) {
                placed = new ArrayList<>();
                lines.add(placed);
            }
            placed.add(b);
        }
        lines.sort(Comparator.comparingDouble(l -> {
            double t = Double.MAX_VALUE;
            for (Block b : l) t = Math.min(t, minY(b));
            return t;
        }));
        blocks.clear();
        for (List<Block> line : lines) {
            line.sort(Comparator.comparingDouble(PhotoOcr::minX));
            blocks.addAll(line);
        }
    }

    private static double centerY(Block b) {
        return (minY(b) + maxY(b)) / 2;
    }

    private static double minY(Block b) {
        return Math.min(Math.min(b.box[1], b.box[3]), Math.min(b.box[5], b.box[7]));
    }

    private static double maxY(Block b) {
        return Math.max(Math.max(b.box[1], b.box[3]), Math.max(b.box[5], b.box[7]));
    }

    private static double minX(Block b) {
        return Math.min(Math.min(b.box[0], b.box[2]), Math.min(b.box[4], b.box[6]));
    }

    private static String extOf(String path) {
        String name = path == null ? "" : path;
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String brief(Throwable t) {
        String s = String.valueOf(t);
        return s.length() > 160 ? s.substring(0, 160) : s;
    }
}
