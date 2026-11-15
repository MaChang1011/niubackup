# PC receiver / sender — build & run (M4a, protocol v2)

JDK 21. Third-party dependencies: sqlite-jdbc (receiver record store),
metadata-extractor + xmpcore (photo-intelligence phase 1, EXIF
parsing) and onnxruntime (photo-intelligence phase 2, OCR — plus the
model files under `lib/models/ocr/`, see below); everything else is
JDK stdlib.

## Fetch the dependency jars (once)

```bash
mkdir -p lib
curl -o lib/sqlite-jdbc-3.47.1.0.jar \
  https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.47.1.0/sqlite-jdbc-3.47.1.0.jar
curl -o lib/slf4j-api-2.0.16.jar \
  https://repo1.maven.org/maven2/org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar
curl -o lib/metadata-extractor-2.19.0.jar \
  https://repo1.maven.org/maven2/com/drewnoakes/metadata-extractor/2.19.0/metadata-extractor-2.19.0.jar
curl -o lib/xmpcore-6.1.11.jar \
  https://repo1.maven.org/maven2/com/adobe/xmpcore/6.1.11/xmpcore-6.1.11.jar
curl -o lib/onnxruntime-1.19.2.jar \
  https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime/1.19.2/onnxruntime-1.19.2.jar
```

(If repo1.maven.org is slow from your network, any Maven Central
mirror serves the identical artifact — verify against the official
`.sha1` published on repo1: onnxruntime-1.19.2.jar sha1
`b54699472d9ead8dc3d58d834457d03b815124a9`, 93,522,952 bytes.)

`lib/cities.csv` is a checked-in data file (not a jar): the offline
city index for photo-intelligence phase 1 — derived from the GeoNames
cities1000 dump (https://download.geonames.org/export/dump/, CC-BY),
trimmed to name,lat,lon with all China prefecture-level seats plus
population thresholds (7,495 rows, ~215 KB). It is loaded as the
classpath resource `/cities.csv`, so copy it into the compile output
dir (and into the engine package's classes root when packaging);
the loader falls back to `./lib/cities.csv` when run from the repo.

Photo-intelligence phase 2 (OCR) adds four model files under
`lib/models/ocr/` — RapidOCR's PP-OCRv4 mobile models in ONNX form
plus the recognition dictionary, from the RapidAI org's model repo on
ModelScope (https://modelscope.cn/models/RapidAI/RapidOCR):

```bash
mkdir -p lib/models/ocr
B=https://modelscope.cn/models/RapidAI/RapidOCR/resolve/master
curl -o lib/models/ocr/ch_PP-OCRv4_det_mobile.onnx \
  $B/onnx/PP-OCRv4/det/ch_PP-OCRv4_det_mobile.onnx          # 4,745,517 B
curl -o lib/models/ocr/ch_PP-OCRv4_rec_mobile.onnx \
  $B/onnx/PP-OCRv4/rec/ch_PP-OCRv4_rec_mobile.onnx          # 10,857,958 B
curl -o lib/models/ocr/ch_ppocr_mobile_v2.0_cls_mobile.onnx \
  $B/onnx/PP-OCRv4/cls/ch_ppocr_mobile_v2.0_cls_mobile.onnx # 585,532 B
curl -o lib/models/ocr/ppocr_keys_v1.txt \
  $B/paddle/PP-OCRv4/rec/ch_PP-OCRv4_rec_mobile/ppocr_keys_v1.txt # 26,249 B
```

`PhotoOcr` locates the model files like the city index: classpath
resource `/models/ocr/...` first, then `./lib/models/ocr/`, then
`../lib/models/ocr/` relative to the code location — in the packaged
engine layout (`app/classes` + `app/lib`) that last fallback resolves
to `app/lib/models/ocr/`, so copy the four files there when packaging.

Photo-intelligence phase 3 (faces) adds two model files under
`lib/models/face/` — the insightface buffalo_s pack's SCRFD-500M
detector and MobileFaceNet recognizer, as loose ONNX files from the
ModelScope mirror repo `SiYuan044/buffalo_s`
(https://modelscope.cn/models/SiYuan044/buffalo_s; byte sizes match
the official buffalo_s pack exactly):

```bash
mkdir -p lib/models/face
B=https://modelscope.cn/models/SiYuan044/buffalo_s/resolve/master
curl -o lib/models/face/det_500m.onnx $B/det_500m.onnx     # 2,524,817 B
curl -o lib/models/face/w600k_mbf.onnx $B/w600k_mbf.onnx   # 13,616,099 B
```

`PhotoFace` locates them with the same three-level fallback
(`/models/face/...` → `./lib/models/face/` → code-location
`../lib/models/face/`), so copy both files to
`app/lib/models/face/` when packaging. Phase 3 needs **no new jar**
and **no lib.rs classpath change** — it reuses the phase-2
`onnxruntime-1.19.2.jar`, already in the shell's list.

**Engine classpath warning:** the desktop shell
(`desktop/src-tauri/src/lib.rs`) builds the engine classpath from an
explicit jar-name list — dropping a jar into `app/lib` is NOT enough.
Deploying phase 2 must add `onnxruntime-1.19.2.jar` to that list (the
phase-1 jars metadata-extractor/xmpcore are already listed). If the
jar is missing, OCR engine init fails and the ocr stage degrades to
`skipped` — backups and the exif stage are unaffected.

(`lib/*.jar` is git-ignored; the jars are build inputs, not source.)

## Compile (from the repo root; receiver and sender are compiled
separately — see the note below)

```bash
CP=lib/sqlite-jdbc-3.47.1.0.jar:lib/slf4j-api-2.0.16.jar:lib/metadata-extractor-2.19.0.jar:lib/xmpcore-6.1.11.jar:lib/onnxruntime-1.19.2.jar
javac -cp $CP -d out receiver/BackupReceiver.java receiver/AccountLink.java \
  receiver/MeshSidecar.java receiver/ControlApi.java receiver/PhotoIntel.java \
  receiver/PhotoOcr.java receiver/PhotoFace.java \
  lib/java/Wire.java lib/java/Hash.java lib/java/MiniJson.java
cp lib/cities.csv out/   # classpath resource for the city index (see above)
javac -d out sender/BackupSender.java \
  lib/java/Wire.java lib/java/Hash.java lib/java/MiniJson.java
```

Layout note (2026-11-08): the receiver's top-level types live in their
own files under `receiver/` (same default package), and the
`Wire`/`Hash`/`MiniJson` helpers are shared sources in `lib/java/` —
each side compiles them in explicitly. The pre-2026-11 per-file private
copies are gone, so the historical "duplicate class: Wire/Hash"
combined-compile failure is gone with them; the two ends are STILL
compiled separately, each from an empty output dir (build discipline —
the sender stays a standalone tool, and the laptop build tree keeps the
sender's classes in a separate output dir). Both commands were
re-verified from clean on 2026-11-08 in the repo and in the laptop tree
(`~/niubackup/receiver` + `~/niubackup/sender`, the laptop root is
isomorphic to this repo). The old Swing operator UI `NiuPcApp` was
retired to `archive/NiuPcApp.java` on 2026-11-08 (the Tauri desktop
shell is the PC UI now) and is no longer part of the build.

## Seed a user + device (prints the device token ONCE; only its hash is stored)

```bash
java -cp out:$CP BackupReceiver --seed \
  --target ~/PhoneBackup --data-dir ~/PhoneBackup/.niubackup \
  --user u1 --device phone1 --days 365
# --days -1 seeds an already-expired license (testing)
```

## Run the v2 receiver

```bash
java -cp out:$CP BackupReceiver \
  --port 28742 --bind 10.200.0.2 \
  --target ~/PhoneBackup --data-dir ~/PhoneBackup/.niubackup
# --allow-v1   also accept the legacy v1 HELLO into <target>/<device>/
# env NB_ALLOW_RELAY=1   downgrade the direct-only gate to a logged warning (dev)
```

Data dir contents: `records.db` (SQLite), `receiver-key.pkcs8` (ECDSA P-256
receipt-signing key, mode 600), `receiver-key.pub`, `thumbs/<sha256>.jpg`.

## Verify stored files against the record store

```bash
java -cp out:$CP BackupReceiver --verify \
  --target ~/PhoneBackup --data-dir ~/PhoneBackup/.niubackup
# exit 0 = all ok; prints MISMATCH/MISSING lines and updates integrity flags
```

## Sender (test client)

Build note: compile the sender on its own (second command above) —
`sender/BackupSender.java` plus the three shared helpers in
`lib/java/`; it has no other dependencies and does not need `$CP`.


```bash
# backup (protocol v2; route cost from --route-cost or env NB_ROUTE_COST, default 1)
java -cp out BackupSender --host 10.200.0.2 --port 28742 --dir <sourceDir> \
  --user u1 --device-id phone1 --token <hex> [--receipt-out receipt.json]

# file service
java -cp out BackupSender --host 10.200.0.2 --port 28742 \
  --user u1 --device-id phone1 --token <hex> --fs-list
java -cp out BackupSender --host ... --fs-read photo.jpg 10 100 [--out chunk.bin]
java -cp out BackupSender --host ... --fs-thumb photo.jpg [--out thumb.jpg]

# legacy v1 mode: omit --user/--device-id/--token
```

## Stream-hash sessions (protocol v2 extension)

When the HELLO_ACK advertises `"streamhash":1` alongside `"batch":1`,
a batch session needs no hashing pass: the client's scan is
metadata-only and manifest entries carry `"sha256":""` (unknown).
Decisions for such an entry key on the files table: a row with the
same size AND mtime, integrity `ok`, and a present stored copy of
matching size is skipped (the row's stored hash stands); a `.part`
whose `.part.meta` matches size+mtime resumes as usual; anything else
is received from offset 0. The receiver SHA-256s each ASSEMBLED file
itself; that hash is stored in the files table (which gained an
`mtime` column for this; pre-existing rows have mtime 0 and are
re-received once), goes into the signed receipt, and is returned in
`DONE {"path":...,"sha256":...}`. The client, which hashed the file
while streaming (hashing a resumed file's local prefix first),
compares: on mismatch it sends `HASH-MISMATCH {"path":...}` in the
slot where the next FILE header would go (or as the first line before
the next round / BYE); the receiver deletes the stored copy, marks
the row `bad`, and counts the file failed. Non-stream-hash rounds are
unchanged in every detail.

## Batch sessions (protocol v2 extension)

When the receiver answers HELLO with `HELLO_ACK {"ok":true,"batch":1}`,
a v2 backup session runs in rounds: the client enumerates once, then per
batch hashes up to the batch limit (default 200 files / 256 MiB; sender
override `-Dnb.batch.files` / `-Dnb.batch.bytes` or env `NB_BATCH_FILES` /
`NB_BATCH_BYTES`), sends the batch manifest terminated by `BATCH-END`,
reads that batch's decisions + `READY`, and transfers its files. `BYE`
ends the session; the receiver writes ONE session row and returns ONE
signed receipt over all rounds. A wanted file the client cannot open at
its turn is reported as `FILE-ERROR {"path":...,"error":...}` instead of
the FILE header — it counts failed and the batch continues (in legacy
single-manifest rounds the same line is a protocol violation). Clients
that don't see the token (and receivers that don't send it) run the
pre-batch single-manifest flow unchanged; v1 is untouched. The Android
client probes capability on a throwaway fs-mode HELLO so non-batch
receivers keep seeing the full scan before the backup connection.

## Account mode (M4c) — receiver bound to the account service

```bash
# one-time login (password moment; writes <data-dir>/account.json, mode 600)
NB_ACCOUNT=<account> NB_PASSWORD=<password> \
java -cp classes:$CP BackupReceiver --login \
  --server http://10.200.0.1:18090 --data-dir ~/.niubackup
# (or --account-user/--account-pass instead of the env vars)

# serve in account mode: syncs allowlist+license from the service every
# NB_SYNC_SECONDS (default 300; flag --sync-seconds), validates HELLOs from
# the local cache with offline grace, and supervises the easytier sidecar
# for the issued nb-* network (product subnet 10.99.0.0/24, PC = .2).
# Linux: the sidecar needs CAP_NET_ADMIN (setcap the easytier-core binary)
# or root; see docs/m4c-notes.md.
java -cp classes:$CP BackupReceiver --account --port 28741 \
  --target ~/NiuBackup --data-dir ~/.niubackup [--mesh-bin <easytier-core>]

# operator commands (PC device-token auth; need a prior --login)
java -cp classes:$CP BackupReceiver --devices  --data-dir ~/.niubackup
java -cp classes:$CP BackupReceiver --approve <deviceId> --data-dir ~/.niubackup
java -cp classes:$CP BackupReceiver --sync     --data-dir ~/.niubackup

# sign out: revoke the stored refresh token server-side (best effort) and
# delete account.json; the GUI's 退出登录 does the same. The session in
# account.json otherwise persists across restarts (see
# docs/session-persistence.md)
java -cp classes:$CP BackupReceiver --logout   --data-dir ~/.niubackup

# (Retired 2026-11-08: the Swing operator UI NiuPcApp moved to
# archive/NiuPcApp.java and is no longer built — the Tauri desktop
# shell under desktop/ is the PC operator UI.)
```

See docs/m4c-notes.md for the account-mode design (hash learning, offline
grace) and the E2E evidence.


## macOS packaging checklist (Intel x86_64 + Apple Silicon arm64)

Verified 2026-11-14 by inspecting the jars in `lib/`: the two JNI
dependencies each bundle BOTH Mac dylibs in one jar and pick by
`os.arch` at runtime, so a single jar serves both architectures.

| Dependency | mac x86_64 | mac arm64 | Packaging |
|---|---|---|---|
| onnxruntime 1.19.2 | `ai/onnxruntime/native/osx-x64/libonnxruntime.dylib` (29,357,896 B) + `libonnxruntime4j_jni.dylib` | `ai/onnxruntime/native/osx-aarch64/libonnxruntime.dylib` (26,090,520 B) + `libonnxruntime4j_jni.dylib` | in-jar, nothing to do |
| sqlite-jdbc 3.47.1.0 | `org/sqlite/native/Mac/x86_64/libsqlitejdbc.dylib` (1,255,148 B) | `org/sqlite/native/Mac/aarch64/libsqlitejdbc.dylib` (1,107,680 B) | in-jar, nothing to do |
| metadata-extractor / xmpcore / slf4j-api | — | — | pure Java, no native code |
| OCR models + `cities.csv` | — | — | architecture-independent data files |
| ffmpeg | per-arch binary required | per-arch binary required | external tool (not in any jar): bundle a static macOS ffmpeg per architecture (or a universal2 build) with the engine, same treatment as win/linux |
| easytier-core | per-arch binary required | per-arch binary required | bundle the matching `apple-darwin` build (x86_64 / aarch64) per architecture |
| JRE | Temurin JRE x64 | Temurin JRE aarch64 | Adoptium publishes separate macOS builds per architecture — ship the engine package per architecture |
