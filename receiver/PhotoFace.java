import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtProvider;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * 照片智能三期（docs/photo-intelligence-design.md §4.2）：离线人脸
 * 检测 + 特征嵌入 —— SCRFD-500M 检测（insightface buffalo_s 包的
 * det_500m.onnx，三尺度输出含 5 点关键点）+ MobileFaceNet 识别
 * （同包 w600k_mbf.onnx，512 维 embedding），模型在
 * lib/models/face/（来源与字节数见 receiver/BUILD.md）。与二期
 * 共用 ONNX Runtime，引擎懒加载与 provider 策略仿 {@link PhotoOcr}。
 *
 * <p>预处理 / 后处理全部纯 Java（不引 OpenCV）：检测走 640×640
 * letterbox + SCRFD anchor 解码 + NMS；关键点相似变换对齐到
 * 112×112 后再喂识别模型。
 *
 * <p>本类只出「脸框 + embedding」：归组（聚类）在
 * BackupReceiver.assignFacePerson，embedding 只落 PC 本地记录库，
 * 绝不经任何接口下发（设计 §4.3 隐私红线）。与 PhotoIntel /
 * PhotoOcr 同纪律：方法永不抛进备份链路，异常收敛为 FaceOutcome
 * 的 status（done / failed / skipped）。
 */
final class PhotoFace {

    /** 聚类并入阈值：新脸与组质心余弦 ≥ 此值才并入，否则新建组（宁拆勿并）。 */
    static final double CLUSTER_THRESHOLD = 0.50;

    /** embedding 维数（w600k_mbf 输出）。 */
    static final int EMB_DIM = 512;

    /** 一张检出的脸：bbox 是原图（EXIF 转正后）像素坐标；embedding 已 L2 归一化。 */
    static final class DetectedFace {
        int x, y, w, h;
        double score;
        float[] embedding;

        /** faces.bbox 的存储形状：原图坐标 JSON 对象。 */
        String bboxJson() {
            return "{\"x\":" + x + ",\"y\":" + y + ",\"w\":" + w + ",\"h\":" + h + "}";
        }
    }

    /** 人脸阶段结局：done 时 faces 可为空（照片里没人脸也是 done）。 */
    static final class FaceOutcome {
        final String status;
        final List<DetectedFace> faces;
        final String error;

        private FaceOutcome(String status, List<DetectedFace> faces, String error) {
            this.status = status;
            this.faces = faces;
            this.error = error;
        }

        static FaceOutcome done(List<DetectedFace> faces) {
            return new FaceOutcome(PhotoIntel.DONE, faces, null);
        }

        static FaceOutcome failed(String e) {
            return new FaceOutcome(PhotoIntel.FAILED, null, e);
        }

        static FaceOutcome skipped(String why) {
            return new FaceOutcome(PhotoIntel.SKIPPED, null, why);
        }
    }

    // ---------------------------------------------------------------- 入口

    /** 检测前长边上限（降采样提速；bbox 按比例映射回原图）。 */
    private static final int DET_MAX_SIDE = 1280;

    /**
     * 对一张已落盘图片做检测 + 逐脸嵌入。orientation 是 photo_meta
     * 里的 EXIF 方向（可为 null）：先转正再检，bbox/关键点都落在
     * 转正后的原图坐标系里。只处理 ImageIO 可解码的图片；HEIC /
     * WebP 等解不了的标 skipped（与 OCR 同口径）。
     */
    static FaceOutcome analyze(Path stored, String relPath, Integer orientation) {
        try {
            String ext = extOf(relPath);
            if (ext.equals("heic") || ext.equals("heif") || ext.equals("webp")) {
                return FaceOutcome.skipped("format not decodable: " + ext);
            }
            BufferedImage img;
            try {
                img = ImageIO.read(stored.toFile());
            } catch (Exception e) {
                return FaceOutcome.failed("image decode failed: " + brief(e));
            }
            if (img == null) return FaceOutcome.failed("image decode failed (unsupported format)");
            Engine eng = engine();
            if (eng == null) {
                return FaceOutcome.skipped("face unavailable: " + engineError);
            }
            img = PhotoOcr.applyOrientation(img, orientation);
            return eng.process(img);
        } catch (Throwable t) {
            return FaceOutcome.failed(brief(t));
        }
    }

    // ---------------------------------------------------------------- 引擎（懒加载单例，仿 PhotoOcr）

    private static volatile Engine engine;
    private static volatile String engineError;

    private static Engine engine() {
        Engine e = engine;
        if (e != null) return e;
        synchronized (PhotoFace.class) {
            if (engine != null) return engine;
            try {
                engine = new Engine();
                BackupReceiver.log("photo face: engine ready (providers="
                        + OrtEnvironment.getAvailableProviders() + ")");
            } catch (Throwable t) {
                engineError = brief(t);
                BackupReceiver.log("photo face: engine init failed: " + engineError);
                return null;
            }
            return engine;
        }
    }

    private static final String[] MODEL_FILES = {"det_500m.onnx", "w600k_mbf.onnx"};

    /**
     * 模型文件定位（仿 PhotoOcr 的三级回退）：classpath 资源
     * /models/face/ → 工作目录 lib/models/face（仓内直跑）→ 代码
     * 位置旁的 ../lib/models/face（引擎包布局 app/lib/models/face）。
     */
    private static byte[] loadModelBytes(String name) throws Exception {
        try (InputStream in = PhotoFace.class.getResourceAsStream("/models/face/" + name)) {
            if (in != null) return in.readAllBytes();
        } catch (Exception ignore) { }
        for (Path cand : new Path[]{
                Paths.get("lib", "models", "face", name),
                codeDirSiblingLib(name)}) {
            if (cand != null && Files.isRegularFile(cand)) {
                return Files.readAllBytes(cand);
            }
        }
        return null;
    }

    private static Path codeDirSiblingLib(String name) {
        try {
            File loc = new File(PhotoFace.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path dir = loc.isFile() ? loc.toPath().getParent() : loc.toPath();
            return dir == null || dir.getParent() == null ? null
                    : dir.getParent().resolve("lib").resolve("models")
                            .resolve("face").resolve(name);
        } catch (Exception e) {
            return null;
        }
    }

    /** 一个尺度的三路输出名（score / bbox / kps）。 */
    private static final class DetOut {
        final int stride;
        final String scoreName, bboxName, kpsName;

        DetOut(int stride, String scoreName, String bboxName, String kpsName) {
            this.stride = stride;
            this.scoreName = scoreName;
            this.bboxName = bboxName;
            this.kpsName = kpsName;
        }
    }

    /** 解码中间形：检测图（≤1280）坐标下的框 + 5 点关键点。 */
    private static final class RawFace {
        float x1, y1, x2, y2, score;
        float[] kps; // 10 个数：5 点 × (x, y)
    }

    static final class Engine {
        final OrtEnvironment env;
        final OrtSession det, rec;
        final String detIn, recIn;
        final List<DetOut> detOuts; // stride 8 / 16 / 32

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
            detIn = det.getInputNames().iterator().next();
            recIn = rec.getInputNames().iterator().next();
            detOuts = classifyDetOutputs(det);
        }

        /** provider 策略与 PhotoOcr 一致：有 CUDA 用 GPU，否则 CPU；分析是后台任务，限 2 线程。 */
        private static OrtSession.SessionOptions sessionOptions() throws OrtException {
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            try {
                if (OrtEnvironment.getAvailableProviders().contains(OrtProvider.CUDA)) {
                    opts.addCUDA(0);
                    BackupReceiver.log("photo face: CUDA provider enabled");
                }
            } catch (OrtException e) {
                BackupReceiver.log("photo face: CUDA enable failed, CPU fallback: "
                        + e.getMessage());
            }
            opts.setIntraOpNumThreads(2);
            return opts;
        }

        /**
         * 把 SCRFD 的 9 个输出按形状分类：列数 1=score、4=bbox、
         * 10=kps；同列数里行数大→小依次对应 stride 8/16/32（640
         * 输入下 anchor 总数 12800/3200/800）。导出图的输出名是数字
         * 节点名、不可读，只能靠形状认——这也是 insightface 各移植
         * 的通行做法。
         */
        private static List<DetOut> classifyDetOutputs(OrtSession det) throws OrtException {
            Map<Integer, List<String>> byCols = new HashMap<>();
            Map<String, Long> rows = new HashMap<>();
            for (Map.Entry<String, NodeInfo> e : det.getOutputInfo().entrySet()) {
                TensorInfo ti = (TensorInfo) e.getValue().getInfo();
                long[] shape = ti.getShape();
                if (shape.length != 2) {
                    throw new IllegalStateException("unexpected det output shape for "
                            + e.getKey());
                }
                rows.put(e.getKey(), shape[0]);
                byCols.computeIfAbsent((int) shape[1], k -> new ArrayList<>()).add(e.getKey());
            }
            List<String> scores = byCols.get(1), bboxes = byCols.get(4), kpss = byCols.get(10);
            if (scores == null || bboxes == null || kpss == null
                    || scores.size() != 3 || bboxes.size() != 3 || kpss.size() != 3) {
                throw new IllegalStateException("det outputs not SCRFD-shaped: " + byCols.keySet());
            }
            Comparator<String> byRowsDesc = (a, b) -> Long.compare(
                    rows.getOrDefault(b, -1L), rows.getOrDefault(a, -1L));
            scores.sort(byRowsDesc);
            bboxes.sort(byRowsDesc);
            kpss.sort(byRowsDesc);
            int[] strides = {8, 16, 32};
            List<DetOut> out = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                out.add(new DetOut(strides[i], scores.get(i), bboxes.get(i), kpss.get(i)));
            }
            return out;
        }

        // ------------------------------------------------------------ 全流程

        /** 检测（在 ≤1280 的降采样图上）→ 逐脸对齐 + 嵌入（在原图上）。 */
        FaceOutcome process(BufferedImage orig) throws Exception {
            BufferedImage detImg = downscale(orig, DET_MAX_SIDE);
            List<RawFace> raw = detect(detImg);
            double fx = (double) orig.getWidth() / detImg.getWidth();
            double fy = (double) orig.getHeight() / detImg.getHeight();
            List<DetectedFace> out = new ArrayList<>();
            for (RawFace rf : raw) {
                double[] kps = new double[10];
                for (int k = 0; k < 5; k++) {
                    kps[2 * k] = rf.kps[2 * k] * fx;
                    kps[2 * k + 1] = rf.kps[2 * k + 1] * fy;
                }
                BufferedImage aligned = alignCrop(orig, kps);
                if (aligned == null) continue;
                float[] emb = embed(aligned);
                if (emb == null) continue;
                DetectedFace df = new DetectedFace();
                df.x = clampInt((int) Math.round(rf.x1 * fx), 0, orig.getWidth() - 1);
                df.y = clampInt((int) Math.round(rf.y1 * fy), 0, orig.getHeight() - 1);
                int x2 = clampInt((int) Math.round(rf.x2 * fx), 0, orig.getWidth());
                int y2 = clampInt((int) Math.round(rf.y2 * fy), 0, orig.getHeight());
                df.w = Math.max(1, x2 - df.x);
                df.h = Math.max(1, y2 - df.y);
                df.score = rf.score;
                df.embedding = emb;
                out.add(df);
            }
            return FaceOutcome.done(out);
        }

        // ------------------------------------------------------------ 检测（SCRFD）

        private static final int DET_SIZE = 640;
        private static final int NUM_ANCHORS = 2;
        private static final float SCORE_THRESH = 0.5f;
        private static final double NMS_IOU = 0.4;

        /**
         * SCRFD 解码（insightface 参考实现的口径）：输入按
         * (v−127.5)/128 归一化、BGR 通道序，letterbox 到 640×640
         * （黑边、左上锚定）；每尺度每格 2 个同心 anchor，bbox 输出
         * 是相对 anchor 中心的距离（单位 stride，解码时乘 stride），
         * score 已是 sigmoid 后的概率（导出图内含 Sigmoid）。
         * 返回检测图坐标下的框 + 关键点，已过 NMS。
         */
        List<RawFace> detect(BufferedImage img) throws OrtException {
            int W = img.getWidth(), H = img.getHeight();
            double scale = Math.min((double) DET_SIZE / W, (double) DET_SIZE / H);
            int newW = Math.max(1, (int) Math.round(W * scale));
            int newH = Math.max(1, (int) Math.round(H * scale));
            BufferedImage canvas = new BufferedImage(DET_SIZE, DET_SIZE,
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D g = canvas.createGraphics();
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, DET_SIZE, DET_SIZE);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, newW, newH, null);
            g.dispose();
            int[] px = canvas.getRGB(0, 0, DET_SIZE, DET_SIZE, null, 0, DET_SIZE);
            float[] data = new float[3 * DET_SIZE * DET_SIZE];
            int plane = DET_SIZE * DET_SIZE;
            for (int i = 0; i < px.length; i++) {
                int rgb = px[i];
                data[i] = ((rgb & 0xFF) - 127.5f) / 128f;                    // B
                data[plane + i] = (((rgb >> 8) & 0xFF) - 127.5f) / 128f;     // G
                data[2 * plane + i] = (((rgb >> 16) & 0xFF) - 127.5f) / 128f; // R
            }
            Map<String, float[][]> outs = new HashMap<>();
            try (OnnxTensor tensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(data), new long[]{1, 3, DET_SIZE, DET_SIZE});
                 OrtSession.Result res = det.run(Collections.singletonMap(detIn, tensor))) {
                for (DetOut d : detOuts) {
                    outs.put(d.scoreName, (float[][]) res.get(d.scoreName)
                            .orElseThrow().getValue());
                    outs.put(d.bboxName, (float[][]) res.get(d.bboxName)
                            .orElseThrow().getValue());
                    outs.put(d.kpsName, (float[][]) res.get(d.kpsName)
                            .orElseThrow().getValue());
                }
            }
            List<RawFace> cands = new ArrayList<>();
            for (DetOut d : detOuts) {
                float[][] scores = outs.get(d.scoreName);
                float[][] bboxes = outs.get(d.bboxName);
                float[][] kpss = outs.get(d.kpsName);
                int fm = DET_SIZE / d.stride;
                for (int i = 0; i < scores.length; i++) {
                    float sc = scores[i][0];
                    if (sc < SCORE_THRESH) continue;
                    int cell = i / NUM_ANCHORS;
                    double acx = (cell % fm) * (double) d.stride;
                    double acy = (cell / fm) * (double) d.stride;
                    float[] bb = bboxes[i];
                    RawFace rf = new RawFace();
                    rf.score = sc;
                    rf.x1 = (float) ((acx - bb[0] * d.stride) / scale);
                    rf.y1 = (float) ((acy - bb[1] * d.stride) / scale);
                    rf.x2 = (float) ((acx + bb[2] * d.stride) / scale);
                    rf.y2 = (float) ((acy + bb[3] * d.stride) / scale);
                    if (rf.x2 <= rf.x1 || rf.y2 <= rf.y1) continue;
                    rf.kps = new float[10];
                    float[] kp = kpss[i];
                    for (int k = 0; k < 5; k++) {
                        rf.kps[2 * k] = (float) ((acx + kp[2 * k] * d.stride) / scale);
                        rf.kps[2 * k + 1] = (float) ((acy + kp[2 * k + 1] * d.stride) / scale);
                    }
                    cands.add(rf);
                }
            }
            return nms(cands);
        }

        /** 按分数降序贪心 NMS（IoU > 0.4 抑制）。 */
        private static List<RawFace> nms(List<RawFace> cands) {
            cands.sort((a, b) -> Float.compare(b.score, a.score));
            List<RawFace> keep = new ArrayList<>();
            boolean[] dead = new boolean[cands.size()];
            for (int i = 0; i < cands.size(); i++) {
                if (dead[i]) continue;
                RawFace a = cands.get(i);
                keep.add(a);
                for (int j = i + 1; j < cands.size(); j++) {
                    if (!dead[j] && iou(a, cands.get(j)) > NMS_IOU) dead[j] = true;
                }
            }
            return keep;
        }

        private static double iou(RawFace a, RawFace b) {
            double x1 = Math.max(a.x1, b.x1), y1 = Math.max(a.y1, b.y1);
            double x2 = Math.min(a.x2, b.x2), y2 = Math.min(a.y2, b.y2);
            double inter = Math.max(0, x2 - x1) * Math.max(0, y2 - y1);
            double union = (a.x2 - a.x1) * (double) (a.y2 - a.y1)
                    + (b.x2 - b.x1) * (double) (b.y2 - b.y1) - inter;
            return union <= 0 ? 0 : inter / union;
        }

        // ------------------------------------------------------------ 对齐 + 识别

        /** ArcFace 112×112 参考五点（与检测关键点同为图像坐标口径）。 */
        private static final double[][] REF_112 = {
                {38.2946, 51.6963}, {73.5318, 51.5014}, {56.0252, 71.7366},
                {41.5493, 92.3655}, {70.7299, 92.2041}};

        /**
         * 五点相似变换对齐：最小二乘求 (旋转 + 等比缩放 + 平移)，
         * 把原图采样成 112×112 标准脸（双线性，界外填黑）。
         * 退化（关键点共点等）返回 null。
         */
        private static BufferedImage alignCrop(BufferedImage img, double[] kps) {
            double smx = 0, smy = 0, dmx = 0, dmy = 0;
            for (int i = 0; i < 5; i++) {
                smx += kps[2 * i];
                smy += kps[2 * i + 1];
                dmx += REF_112[i][0];
                dmy += REF_112[i][1];
            }
            smx /= 5;
            smy /= 5;
            dmx /= 5;
            dmy /= 5;
            double num1 = 0, num2 = 0, den = 0;
            for (int i = 0; i < 5; i++) {
                double px = kps[2 * i] - smx, py = kps[2 * i + 1] - smy;
                double qx = REF_112[i][0] - dmx, qy = REF_112[i][1] - dmy;
                num1 += px * qx + py * qy;
                num2 += px * qy - py * qx;
                den += px * px + py * py;
            }
            if (den < 1e-9) return null;
            double a = num1 / den, b = num2 / den;
            // 正向：dst = [[a, -b], [b, a]] · src + t
            double tx = dmx - (a * smx - b * smy);
            double ty = dmy - (b * smx + a * smy);
            double det = a * a + b * b;
            if (det < 1e-12) return null;
            int W = img.getWidth(), H = img.getHeight();
            int[] src = img.getRGB(0, 0, W, H, null, 0, W);
            BufferedImage out = new BufferedImage(112, 112, BufferedImage.TYPE_INT_RGB);
            int[] dst = new int[112 * 112];
            for (int y = 0; y < 112; y++) {
                for (int x = 0; x < 112; x++) {
                    double ux = x - tx, uy = y - ty;
                    double sx = (a * ux + b * uy) / det;
                    double sy = (-b * ux + a * uy) / det;
                    dst[y * 112 + x] = bilinear(src, W, H, sx, sy);
                }
            }
            out.setRGB(0, 0, 112, 112, dst, 0, 112);
            return out;
        }

        /** 识别：RGB 通道序、(v−127.5)/128，输出 512 维并 L2 归一化。 */
        float[] embed(BufferedImage aligned) throws OrtException {
            int[] px = aligned.getRGB(0, 0, 112, 112, null, 0, 112);
            int plane = 112 * 112;
            float[] data = new float[3 * plane];
            for (int i = 0; i < px.length; i++) {
                int rgb = px[i];
                data[i] = (((rgb >> 16) & 0xFF) - 127.5f) / 128f;            // R
                data[plane + i] = (((rgb >> 8) & 0xFF) - 127.5f) / 128f;     // G
                data[2 * plane + i] = ((rgb & 0xFF) - 127.5f) / 128f;        // B
            }
            try (OnnxTensor tensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(data), new long[]{1, 3, 112, 112});
                 OrtSession.Result res = rec.run(Collections.singletonMap(recIn, tensor))) {
                float[][] out = (float[][]) res.get(0).getValue();
                if (out.length == 0 || out[0].length != EMB_DIM) return null;
                return normalize(out[0].clone());
            }
        }
    }

    // ---------------------------------------------------------------- 向量工具（聚类共用）

    static float[] normalize(float[] v) {
        double n = 0;
        for (float f : v) n += (double) f * f;
        n = Math.sqrt(n);
        float[] out = new float[v.length];
        if (n < 1e-12) return out;
        for (int i = 0; i < v.length; i++) out[i] = (float) (v[i] / n);
        return out;
    }

    static float[] normalize(double[] v) {
        double n = 0;
        for (double d : v) n += d * d;
        n = Math.sqrt(n);
        float[] out = new float[v.length];
        if (n < 1e-12) return out;
        for (int i = 0; i < v.length; i++) out[i] = (float) (v[i] / n);
        return out;
    }

    /** 余弦相似度（两向量都已归一化时即点积；这里不假设，照算）。 */
    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return -1;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na < 1e-12 || nb < 1e-12) return -1;
        return dot / Math.sqrt(na * nb);
    }

    /** embedding ↔ BLOB（512 × float32，小端，自家读写闭环）。 */
    static byte[] embeddingBytes(float[] v) {
        ByteBuffer bb = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : v) bb.putFloat(f);
        return bb.array();
    }

    static float[] bytesToEmbedding(byte[] b) {
        if (b == null || b.length != EMB_DIM * 4) return null;
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[EMB_DIM];
        for (int i = 0; i < EMB_DIM; i++) out[i] = bb.getFloat();
        return out;
    }

    // ---------------------------------------------------------------- 图像小工具

    private static BufferedImage downscale(BufferedImage img, int maxSide) {
        int w = img.getWidth(), h = img.getHeight();
        int m = Math.max(w, h);
        if (m <= maxSide) return img;
        double s = (double) maxSide / m;
        int nw = Math.max(1, (int) Math.round(w * s));
        int nh = Math.max(1, (int) Math.round(h * s));
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    private static int bilinear(int[] src, int W, int H, double sx, double sy) {
        if (sx < -1 || sy < -1 || sx > W || sy > H) return 0x000000;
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
        if (x < 0 || y < 0 || x >= W || y >= H) return 0x000000;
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

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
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
