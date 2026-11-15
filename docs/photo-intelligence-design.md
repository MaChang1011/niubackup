# 照片智能设计（EXIF 元数据 / OCR 文字 / 人物分类）

- 状态：**设计稿，待评审**（2026-11-14）。按项目规矩：本稿 + 原型（`docs/prototype/index.html` 新增 §05，设计稿 v1.7）经评审定版后才写实现代码。
- 一句话：备份完成后，**在用户自己的 PC 上**离线分析已备份照片，提取三类信息——①拍摄元数据（时间、地点、设备）；②照片中的文字；③出镜人物（按人聚类）。结果只存 PC 本地记录库，桌面端与手机端经现有通道读取展示。**服务端永远不接触这些结果**，与产品设计 §9「平台留存最小化」一致。

## 1. 总体架构：分析管线（Analyzer）

### 1.1 定位
- 分析是备份的**下游**，不是备份的一部分：文件终检落盘、记录入库、回执签发之后才排队分析；分析失败、积压、未完成，都不影响备份的完成语义与手机删原件的判定。
- 引擎内新增一条与缩略图队列并列的**分析队列**：单工作线程、低优先级、有界（满了丢弃，靠补跑兜底，见 §1.3）。三期各是一个阶段（stage），同一文件按 `exif → ocr → face` 顺序流过，各阶段独立开关、独立状态。

### 1.2 触发与调度
- **增量触发**：`recordVerified()` 写完记录后投递该文件的分析任务（与现有缩略图投递同点位）。
- **空闲补跑**：引擎空闲时（无备份会话、CPU 空闲）扫描 `analysis_state` 中未完成的行分批补跑，含存量回填（§6）与失败重试（每阶段最多自动重试 2 次，之后只等手动「重新分析」）。
- **节流**：同一时刻只跑一个分析任务；OCR 与人脸阶段额外做降采样预处理（见各期说明）。备份会话进行中时分析线程让行（只保留 EXIF 这种毫秒级阶段）。

### 1.3 数据流向（读接口）
- 桌面端：经控制 API（ControlApi）新增只读端点（§5.1）。
- 手机端：经直连文件服务（fs 协议）新增只读命令（§5.2），HELLO 能力位协商 `intel:1`；PC 不可达时手机展示本地缓存的最近一份结果并标注时间（沿 §6.2 记录页口径）。
- 服务端：**零改动、零上报**。会话日志仍是计数级，不含任何分析结果。

## 2. 数据模型（PC 本地记录库 records.db）

原则：**不动 `files` 主表**，全部用新表以 `file_id` 关联，迁移只做「建表 if not exists」，与现有建表口径一致。

```sql
-- 三阶段统一状态（一行一阶段）
CREATE TABLE analysis_state (
  file_id INTEGER NOT NULL, stage TEXT NOT NULL,      -- exif | ocr | face
  status  TEXT NOT NULL,                              -- pending | done | failed | skipped
  error   TEXT, updated_at INTEGER NOT NULL,
  PRIMARY KEY (file_id, stage));

-- 一期：拍摄元数据
CREATE TABLE photo_meta (
  file_id INTEGER PRIMARY KEY,
  taken_at INTEGER,                                   -- 拍摄时间 epoch ms（EXIF 优先，回退文件 mtime）
  lat REAL, lon REAL,                                 -- 原始 WGS-84；无 GPS 为 NULL
  camera TEXT,                                        -- 厂商 + 型号拼接
  width INTEGER, height INTEGER, orientation INTEGER);

-- 二期：图中文字
CREATE TABLE photo_text (
  file_id INTEGER PRIMARY KEY,
  text TEXT NOT NULL, engine TEXT, updated_at INTEGER NOT NULL);
CREATE VIRTUAL TABLE photo_text_fts USING fts5(text, content='photo_text', content_rowid='file_id');

-- 三期：人脸与人物（embedding 只存本地，见 §4.3 隐私）
CREATE TABLE faces (
  id INTEGER PRIMARY KEY, file_id INTEGER NOT NULL,
  x REAL, y REAL, w REAL, h REAL,                     -- 相对坐标 0..1
  embedding BLOB,                                     -- 512 维 float32，约 2 KB/脸
  person_id INTEGER);
CREATE TABLE persons (
  id INTEGER PRIMARY KEY, name TEXT,                  -- 命名是用户动作，未命名为 NULL
  cover_face_id INTEGER, hidden INTEGER DEFAULT 0,    -- hidden=1 不进人物列表（如误检组）
  face_count INTEGER DEFAULT 0);
```

体积估算（1 万张照片）：meta 约 1 KB/张、OCR 文本均值数百字节、人脸按 1.5 张/照片计约 3 KB/张——总量十几 MB 级，可接受。

## 3. 一期：EXIF 元数据

- **实现**：纯 Java 库 metadata-extractor（读 EXIF/XMP/IPTC），作为第三个 jar 随引擎包分发（与 sqlite-jdbc、slf4j-api 并列）。零原生依赖，三平台一致——符合「依赖跨平台或随包捆绑」口径。
- **覆盖**：JPEG/HEIC/PNG 的拍摄时间、GPS、设备型号、尺寸、方向。HEIC 的 EXIF 由该库直接解析（不依赖 ffmpeg/ImageMagick）。
- **视频附带**：视频走已随包的 ffprobe（如可用）读 creation_time 与 location 标签，读不到不算失败，标 `skipped`。
- **地点口径（重要）**：只存 WGS-84 原始坐标。国内地图服务用 GCJ-02 坐标系、直接标点会偏移数百米——一期**不做地名反查、不上地图**，详情里只显示坐标与「有位置信息」标记；地名/地图留作一期之后的独立议题（离线城市库或用户自选地图源，评审时定，见 §7 问题 1）。
- **时间口径**：`taken_at` 优先 EXIF DateTimeOriginal（注意 EXIF 多数无时区，按来源设备时区即手机本地时间解释，与现有记录页「备份完成时间」是两个字段、界面上分开标注）。

## 4. 二期与三期

### 4.1 二期：OCR 图中文字
- **引擎**：Tesseract 按平台随包捆绑（win/mac/linux 各一份二进制，方式与 ffmpeg、easytier-core 相同），语言包 `chi_sim + eng`。体积预算每平台约 40–80 MB（含语言数据，**估算，选型时实测**）。
- **调用**：复用现有 `runTool` 路径（超时、退出码处理与 ffmpeg 分支同构）；识别前把图长边降到约 2000 px 提速；只处理图片，视频跳过。
- **存储与检索**：全文进 `photo_text` + FTS5 索引；桌面与手机搜索框统一语义——「搜文件名 / 搜图中文字」一次查两处（文件名走 files 表、文字走 FTS）。
- **预期管理**：印刷体中英文可用；手写、艺术字、低清截图命中率有限。界面在无结果时明示「未识别到文字」而不是留白猜测。
- **默认开关**：建议**默认关**、设置里开启（CPU 成本最高的一期），评审定（§7 问题 2）。

### 4.2 三期：人物分类
- **链路**：人脸检测（YuNet 或 SCRFD 级小模型）→ 对齐裁剪 → 特征提取（ArcFace 类嵌入模型）→ 增量聚类。
- **运行方式**：ONNX Runtime（Java 绑定）+ 两个 ONNX 模型随包捆绑；检测模型 MB 级、嵌入模型约 100 MB 级（**估算，选型实测**）。与 OCR 一样全离线。
- **聚类策略**：保守合并——新脸与已有各组代表脸比余弦相似度，过高阈才并入，否则新建组；**宁可同一人拆两组（用户可手动合并），不可两人错并一组**。提供「合并人物」「这不是同一人（拆分）」「隐藏此组」三个纠错动作。
- **垫步**：三期可先上半步——只做检测、记录 `face_count` 与人脸框，不做嵌入与聚类（界面先有「含人脸」筛选），验证检测质量后再决定是否上嵌入。
- **命名**：`persons.name` 只能由用户填写，产品不做任何身份识别、不关联通讯录。

### 4.3 隐私红线（三期共同，一票否决项）
- 全部分析与结果**只在 PC 本地**；embedding 是生物特征数据，与回执密钥同级对待：不进服务端、不进日志、不随任何上报通道外发。
- 设置页提供「删除全部智能分析数据」（清 photo_meta/photo_text/faces/persons 并重置 analysis_state），与「删除备份文件」分开、互不连带。
- 隐私政策文案需同步增补一条：「照片的地点、文字与人物分析在您的电脑本地完成，平台不获取」——列入上线检查单。

## 5. 接口增补（只读）

### 5.1 控制 API（桌面端）
- `GET /records` 响应增补可选字段：`taken_at / has_location / face_count`（列表角标用，不带坐标明细）。
- `GET /records/{id}/intel`：单文件全量——meta 明细、OCR 全文、人物列表（person_id、组内封面脸框）。
- `GET /gallery/persons`：人物组列表（封面、张数、命名）。
- `GET /gallery/search?q=`：文件名 + FTS 文字联合搜索（分页口径同 /records）。
- `GET /intel/status`：三阶段开关与进度（done/pending/failed 计数），供设置页展示。

### 5.2 fs 协议（手机端）
- HELLO 能力位新增 `intel:1`；新命令 `intel.meta`（按文件取 meta 摘要）、`intel.persons`、`intel.search`。老版本手机连新 PC 时能力位缺失即隐藏入口，不报错（沿现有能力协商口径）。

## 6. 存量回填
- 升级后首启：给 `files` 表中无 `analysis_state` 行的文件批量建 pending 行，由空闲补跑消化；进度在设置页可见，可暂停。
- 回填顺序按备份时间倒序（新照片先分析完，用户最常看的部分先受益）。

## 7. 分期与验收

| 期 | 内容 | 验收（可复现） |
|---|---|---|
| 一期 | EXIF + 视频元数据、详情展示、按地点有无/拍摄时间筛选 | 存量回填后随机抽 10 张，与手机相册「详情」逐项对：拍摄时间一致、坐标误差 < 0.001°、设备型号一致 |
| 二期 | OCR + 全文搜索 | 准备 10 张含中英文印刷体的截图/证件图，搜其中关键词，10/10 命中到图 |
| 三期·半步 | 人脸检测与计数筛选 | 100 张抽样照片人脸计数人工核对，漏检率单独记录、不设硬门槛（为全步选型提供数据） |
| 三期·全步 | 嵌入 + 聚类 + 命名/合并/拆分 | 指定一位家人 20 张照片，聚类后该人主要组纯度 ≥ 90%（人工数），且不与他人错并 |

## 8. 待评审拍板的问题
1. **地点粒度**：**已定（2026-11-14 用户）：离线城市库进一期**——城市中心点就近匹配（数据目标 ≤5MB，>300km 不给城市，宁缺勿错），只到市级、不上地图。
2. **OCR 默认开关**：默认关（省 CPU、用户自选开）还是默认开（开箱即有搜索）？
3. **三期包体**：人物全步约 +100–150 MB 安装包增量（估算），可接受？或做成可选下载组件（首次开启人物功能时再拉模型）？
4. **手机端人物页**：手机文件库里做人物入口，还是人物只在桌面端、手机只用搜索与详情？
5. **视频**：~~一期视频只读元数据；视频里的人脸/字幕 OCR 不做，确认？~~ **已定（2026-11-14 用户）：视频只读元数据，不做画面分析（不抽帧 OCR、不做人脸）。**

---
关联：产品设计 §6.1/§6.2（文件库与记录）、§7.1（记录库与缩略图）、§9（隐私）；原型 §05（设计稿 v1.7）。
