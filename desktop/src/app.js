// 牛备 NiuBackup desktop frontend.
// All engine control-API traffic rides the Tauri command channel
// (invoke api_request → the Rust shell performs the loopback HTTP call):
// the WebView's own network stack cannot reach 127.0.0.1 on this
// platform ("Connection refused" from libsoup while the port is fine).
// Media bytes come back base64-wrapped and are shown via blob URLs.
"use strict";
const { invoke } = window.__TAURI__.core;

const $ = (id) => document.getElementById(id);
const DEFAULT_SERVER = "http://36.133.114.164:18090";

let cfg = null;          // shell config
let ep = null;           // {base, token, port}
let status = null;       // last /status payload
let page = "overview";
let blobUrls = [];
let recPage = 0;         // 0-based; design v1.3: 50/page + page jump
let recTotal = 0;
const REC_PAGE = 50;
let timers = [];
let bannerDismissed = false;
let syncSeenAtMs = null;   // 本页首次见到已登录账号的时刻（同步从未成功时的宽限起算点）
// Live backup-progress polling (2026-10-31): the overview banner on the
// 概览 page refreshes from the control API /progress every PROGRESS_MS.
// speed is a sliding average over the last three poll windows of
// roundBytesDone deltas (single-window deltas jitter too much to show).
const PROGRESS_MS = 1500;
let progressTimer = null;
let progressSamples = [];      // [{tsMs, roundBytesDone}] of the in-flight file; last 4 = 3 windows
let progressFileKey = null;    // currentPath#roundFileIndex the samples belong to
function startProgressPolling() {
  if (progressTimer) clearInterval(progressTimer);
  progressTimer = setInterval(pollProgress, PROGRESS_MS);
}
function stopProgressPolling() {
  if (progressTimer) { clearInterval(progressTimer); progressTimer = null; }
}
async function pollProgress() {
  if ($("appView").hidden) return;
  let data;
  try { data = await api("/progress"); } catch (e) { renderBprogIdle(); return; }
  const devices = data.devices || [];
  const running = devices.filter((d) => d.state === "running");
  if (!running.length) {
    progressSamples = [];
    progressFileKey = null;
    renderBprogIdle();
    return;
  }
  // Show the most recently updated running device (usually the only one).
  const d = running.reduce((a, b) => (b.updated_at_ms > a.updated_at_ms ? b : a));
  renderBprog(d);
  // Derive per-file speed as a sliding average over the last three poll
  // windows. round_bytes_done/total are already the in-flight file's
  // bytes, so this is the current file's speed, never a batch speed.
  // When the file changes, reset the samples instead of carrying the
  // previous file's rate over.
  const fSpeedEl = $("bprogFSpeed");
  const key = (d.current_path || "") + "#" + d.round_file_index;
  if (key !== progressFileKey) {
    progressFileKey = key;
    progressSamples = [];
  }
  progressSamples.push({ tsMs: Date.now(), roundBytesDone: d.round_bytes_done });
  while (progressSamples.length > 4) progressSamples.shift();
  if (fSpeedEl) {
    let text = "—";
    if (progressSamples.length >= 2) {
      const first = progressSamples[0];
      const last = progressSamples[progressSamples.length - 1];
      const dt = (last.tsMs - first.tsMs) / 1000;
      const db = last.roundBytesDone - first.roundBytesDone;
      if (dt > 0 && db >= 0) {
        const speed = db / dt;
        text = speed > 0 ? humanBytes(speed) + "/s" : "—";
      }
    }
    fSpeedEl.textContent = text;
  }
}
function renderBprogIdle() {
  const root = $("bprog");
  if (!root) return;
  root.classList.add("idle");
  $("bprogIc").textContent = "⏸";
  $("bprogTitle").textContent = "当前无备份会话";
  $("bprogSub").textContent = "等待手机发起备份";
  $("bprogFile").hidden = true;
  const fBar = $("bprogFBar");
  if (fBar) fBar.style.width = "0%";
}
function renderBprog(d) {
  const root = $("bprog");
  if (!root) return;
  root.classList.remove("idle");
  $("bprogIc").textContent = "✓";
  // Single-file progress only (prototype-approved): no round label,
  // no overall/batch bar, no live session counts. The counts live
  // in the post-session summary, not in the live banner.
  $("bprogTitle").textContent = "正在备份";
  $("bprogSub").textContent = d.device_name || d.device_id;
  // Current-file card.
  const fc = $("bprogFile");
  if (d.current_path && d.state === "running" && d.round_file_index > 0) {
    fc.hidden = false;
    $("bprogFIcon").textContent =
      /\.(mp4|mov|3gp|webm|mkv)$/i.test(d.current_path) ? "🎬"
      : /\.(jpe?g|png|webp|heic|gif|bmp)$/i.test(d.current_path) ? "🖼"
      : "📄";
    $("bprogFName").textContent = d.current_path;
    $("bprogFName").title = d.current_path;
    const fPct = d.round_bytes_total > 0
      ? Math.min(100, Math.round((d.round_bytes_done / d.round_bytes_total) * 100)) : 0;
    $("bprogFBytes").textContent =
      `${humanBytes(d.round_bytes_done)} / ${humanBytes(d.round_bytes_total)} · ${fPct}%`;
    const fBar = $("bprogFBar");
    if (fBar) fBar.style.width = fPct + "%";
  } else {
    fc.hidden = true;
  }
}

// ------------------------------------------------------------------ utils

function humanBytes(n) {
  if (n == null) return "—";
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + " MB";
  return (n / 1024 / 1024 / 1024).toFixed(2) + " GB";
}
function fmtTime(ms) {
  if (!ms) return "—";
  return new Date(ms).toLocaleString("zh-CN", { hour12: false });
}
function fmtDay(ms) {
  if (!ms) return "—";
  return new Date(ms).toLocaleString("zh-CN", {
    hour12: false, month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit",
  });
}
function esc(s) {
  return String(s == null ? "" : s)
    .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}
function toast(msg) {
  const t = $("toast");
  t.textContent = msg;
  t.hidden = false;
  clearTimeout(toast._h);
  toast._h = setTimeout(() => { t.hidden = true; }, 3400);
}
function trackBlob(url) { blobUrls.push(url); return url; }
function revokeBlobs() { blobUrls.forEach((u) => URL.revokeObjectURL(u)); blobUrls = []; }

// ------------------------------------------------------------------ API

function b64Bytes(b64) {
  const bin = atob(b64 || "");
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return bytes;
}
function b64Text(b64) {
  return new TextDecoder("utf-8").decode(b64Bytes(b64));
}

async function api(path, opts = {}) {
  const r = await invoke("api_request", {
    method: opts.method || "GET",
    path,
    body: opts.body ? opts.body : null,
  });
  const text = b64Text(r.bodyBase64);
  let json = null;
  try { json = JSON.parse(text); } catch (e) { /* byte endpoints handled elsewhere */ }
  if (r.status < 200 || r.status >= 300) {
    const err = new Error((json && (json.error || json.detail)) || ("HTTP " + r.status));
    err.status = r.status;
    err.body = json;
    throw err;
  }
  return json;
}

async function apiBlob(path) {
  const r = await invoke("api_request", { method: "GET", path, body: null });
  if (r.status < 200 || r.status >= 300) throw new Error("HTTP " + r.status);
  const blob = new Blob([b64Bytes(r.bodyBase64)], {
    type: r.contentType || "application/octet-stream",
  });
  return trackBlob(URL.createObjectURL(blob));
}

// ------------------------------------------------------------------ views

function show(view) {
  $("bootView").hidden = view !== "boot";
  $("loginView").hidden = view !== "login";
  $("appView").hidden = view !== "app";
}

function stopTimers() { timers.forEach(clearInterval); timers = []; stopProgressPolling(); }

// ------------------------------------------------------------------ boot

async function boot() {
  show("boot");
  try {
    cfg = await invoke("get_config");
  } catch (e) {
    cfg = { server: DEFAULT_SERVER };
  }
  let lastErr = "";
  for (let i = 0; i < 40; i++) {
    try {
      ep = await invoke("engine_endpoint");
      break;
    } catch (e) {
      lastErr = String(e);
      $("bootMsg").textContent = "正在等待接收引擎启动…";
      await new Promise((r) => setTimeout(r, 1500));
    }
  }
  if (!ep) {
    $("bootMsg").textContent = "接收引擎没有响应";
    $("bootErr").textContent = lastErr;
    $("bootRetry").hidden = false;
    return;
  }
  await enterByStatus();
}

async function enterByStatus() {
  try {
    status = await api("/status");
  } catch (e) {
    $("bootMsg").textContent = "控制接口无响应";
    $("bootErr").textContent = String(e.message || e);
    $("bootRetry").hidden = false;
    show("boot");
    return;
  }
  if (!status.account) {
    $("loginServer").value = (cfg && cfg.server) || DEFAULT_SERVER;
    $("loginErr").textContent = "";
    show("login");
    switchLoginTab("qr");
  } else {
    show("app");
    afterLogin();
  }
}

function afterLogin() {
  stopQr();
  $("sideAccount").textContent = status.account.account || "";
  goto("overview");
  stopTimers();
  timers.push(setInterval(async () => {
    if ($("appView").hidden) return;
    try {
      status = await api("/status");
      if (page === "overview") renderOverview();
      if (page === "storage") renderStorage();
    } catch (e) { /* transient */ }
  }, 5000));
  startProgressPolling();
}

// ------------------------------------------------------------------ login: QR tab (design v1.4, default)

let qrTicket = null;     // {id, secret, expiresAtMs}
let qrPollTimer = null;
let qrCountTimer = null;

function stopQr() {
  if (qrPollTimer) clearInterval(qrPollTimer);
  if (qrCountTimer) clearInterval(qrCountTimer);
  qrPollTimer = null;
  qrCountTimer = null;
  qrTicket = null;
}

function switchLoginTab(which) {
  const qr = which === "qr";
  $("tabQr").classList.toggle("active", qr);
  $("tabPwd").classList.toggle("active", !qr);
  $("qrPane").hidden = !qr;
  $("loginCard").hidden = qr;
  if (qr) {
    startQrLogin();
  } else {
    stopQr();
    $("loginAccount").focus();
  }
}

$("tabQr").addEventListener("click", () => switchLoginTab("qr"));
$("tabPwd").addEventListener("click", () => switchLoginTab("pwd"));
$("qrRefresh").addEventListener("click", () => startQrLogin());

async function startQrLogin() {
  stopQr();
  $("qrBox").innerHTML = '<span class="qr-hint">二维码生成中…</span>';
  $("qrStatus").textContent = "正在向账号服务申请二维码…";
  $("qrCount").textContent = "";
  $("qrRefresh").hidden = true;
  try {
    const r = await api("/account/qr-ticket", {
      method: "POST",
      body: { server: (cfg && cfg.server) || DEFAULT_SERVER },
    });
    qrTicket = { id: r.ticket_id, secret: r.secret, expiresAtMs: r.expires_at_ms };
    renderQr(r.qr_payload);
    $("qrStatus").textContent = "用手机牛备 App 扫码，在手机上确认";
    tickQrCountdown();
    qrCountTimer = setInterval(tickQrCountdown, 500);
    qrPollTimer = setInterval(pollQrTicket, 2000);
  } catch (e) {
    $("qrStatus").textContent = "二维码申请失败：" + (e.message || e);
    $("qrRefresh").hidden = false;
  }
}

function renderQr(payload) {
  try {
    // qrcode-generator (vendored qrcode.js, MIT): type 0 = auto version.
    const q = qrcode(0, "M");
    q.addData(payload);
    q.make();
    $("qrBox").innerHTML = q.createSvgTag(5, 4);
    const svg = $("qrBox").querySelector("svg");
    if (svg) { svg.style.width = "196px"; svg.style.height = "196px"; }
  } catch (e) {
    $("qrBox").innerHTML = '<span class="qr-hint">二维码渲染失败</span>';
  }
}

function tickQrCountdown() {
  if (!qrTicket) return;
  const left = Math.max(0, Math.round((qrTicket.expiresAtMs - Date.now()) / 1000));
  const mm = Math.floor(left / 60);
  const ss = String(left % 60).padStart(2, "0");
  $("qrCount").textContent = left > 0 ? `有效期还剩 ${mm}:${ss}` : "";
  if (left <= 0) {
    stopQr();
    $("qrStatus").textContent = "二维码已过期，正在刷新…";
    setTimeout(() => { if (!$("loginView").hidden) startQrLogin(); }, 600);
  }
}

async function pollQrTicket() {
  if (!qrTicket) return;
  const t = qrTicket;
  let r;
  try {
    r = await api(`/account/qr-ticket/${encodeURIComponent(t.id)}?secret=${encodeURIComponent(t.secret)}`);
  } catch (e) {
    return; // transient — the next 2 s tick retries
  }
  if (!qrTicket || qrTicket.id !== t.id) return; // refreshed meanwhile
  if (r.status === "approved") {
    stopQr();
    $("qrStatus").textContent = "手机已确认，正在登录…";
    toast("扫码登录成功，正在以新身份重启引擎…");
    try {
      ep = await invoke("restart_engine");
    } catch (e) { /* waitForAccount surfaces the failure */ }
    await waitForAccount(true);
  } else if (r.status === "scanned") {
    $("qrStatus").textContent = "已扫码，请在手机上确认";
  } else if (r.status === "expired" || r.status === "consumed" || r.status === "cancelled") {
    stopQr();
    $("qrStatus").textContent = "二维码已失效，正在刷新…";
    setTimeout(() => { if (!$("loginView").hidden) startQrLogin(); }, 600);
  }
}

// ------------------------------------------------------------------ login: password tab / logout

$("loginCard").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  const server = $("loginServer").value.trim() || DEFAULT_SERVER;
  const account = $("loginAccount").value.trim();
  const password = $("loginPassword").value;
  if (!account || !password) {
    $("loginErr").textContent = "账号和密码都要填";
    return;
  }
  const btn = $("loginBtn");
  btn.disabled = true;
  btn.textContent = "登录中…";
  $("loginErr").textContent = "";
  try {
    const r = await api("/account/login", {
      method: "POST",
      body: { server, account, password },
    });
    // A saved, explicitly entered address wins over the default from now on.
    cfg.server = server;
    try { await invoke("save_shell_config", { config: cfg }); } catch (e) { /* non-fatal */ }
    toast("登录成功，正在以新身份重启引擎…");
    ep = await invoke("restart_engine");
    $("loginPassword").value = "";
    await waitForAccount(false);
  } catch (e) {
    $("loginErr").textContent = loginErrorText(e);
  } finally {
    btn.disabled = false;
    btn.textContent = "登录";
  }
});

function loginErrorText(e) {
  const b = e && e.body;
  if (b && b.error) {
    if (String(b.error).includes("bad_credentials")) return "账号或密码不正确";
    if (String(b.error).includes("user_disabled")) return "该账号已被停用";
    return "登录失败：" + b.error;
  }
  return "登录失败：" + (e.message || e);
}

async function waitForAccount(fromQr) {
  for (let i = 0; i < 40; i++) {
    try {
      status = await api("/status");
      if (status.account) {
        show("app");
        afterLogin();
        return;
      }
    } catch (e) { /* engine still restarting */ }
    await new Promise((r) => setTimeout(r, 1200));
  }
  show("login");
  if (fromQr) {
    switchLoginTab("qr");
    $("qrStatus").textContent = "引擎已重启，但仍未读到登录状态，请刷新二维码重试";
  } else {
    // Back to the password tab so the error below is actually visible.
    switchLoginTab("pwd");
    $("loginErr").textContent = "引擎已重启，但仍未读到登录状态，请再试一次";
  }
}

async function doLogout() {
  try {
    await api("/account/logout", { method: "POST", body: {} });
  } catch (e) { /* wipe happens regardless on restart */ }
  stopTimers();
  stopQr();
  toast("已退出登录，正在重启引擎…");
  try { ep = await invoke("restart_engine"); } catch (e) { /* boot loop will recover */ }
  status = null;
  show("login");
  $("loginServer").value = (cfg && cfg.server) || DEFAULT_SERVER;
  $("loginErr").textContent = "";
  switchLoginTab("qr");
}

$("logoutBtn").addEventListener("click", doLogout);
$("bootRetry").addEventListener("click", async () => {
  $("bootErr").textContent = "";
  $("bootRetry").hidden = true;
  $("bootMsg").textContent = "正在重启接收引擎…";
  try {
    ep = await invoke("restart_engine");
    await enterByStatus();
  } catch (e) {
    $("bootErr").textContent = String(e);
    $("bootRetry").hidden = false;
  }
});

// ------------------------------------------------------------------ nav

$("nav").addEventListener("click", (ev) => {
  const b = ev.target.closest("[data-page]");
  if (b) goto(b.dataset.page);
});
$("bannerClose").addEventListener("click", () => {
  bannerDismissed = true;
  $("autoJoinBanner").hidden = true;
});

function goto(p) {
  page = p;
  document.querySelectorAll(".nav-item").forEach((n) =>
    n.classList.toggle("active", n.dataset.page === p));
  ["overview", "devices", "storage", "records", "gallery", "logs", "settings"].forEach((x) => {
    $("page-" + x).hidden = x !== p;
  });
  if (p === "overview") renderOverview();
  if (p === "devices") renderDevices();
  if (p === "storage") renderStorage();
  if (p === "records") loadRecords(true);
  if (p === "gallery") loadGallery(false);
  if (p === "logs") renderLogs();
  if (p === "settings") { renderSettings(); renderIntelSettings(); }
}

// ------------------------------------------------------------------ 概览

async function renderOverview() {
  if (!status) return;
  const r = status.receiver || {};
  $("ovService").innerHTML =
    (r.serving ? '<span class="dot green"></span>运行中' : '<span class="dot red"></span>未运行');
  $("ovServiceSub").textContent =
    `备份端口 ${r.backup_port} · 绑定 ${r.bind || "全部网卡"}\n存储目录 ${r.target_dir || ""}`;
  const m = status.mesh || { state: "off" };
  if (m.state === "up") {
    const peers = m.peers || [];
    const p2p = peers.filter((x) => x.route === "p2p").length;
    $("ovMesh").innerHTML = '<span class="dot green"></span>已连接';
    $("ovMeshSub").textContent =
      `安全模式 ${m.secure_mode ? "开" : "关"} · 对端 ${peers.length} 个（直连 ${p2p}）` +
      (status.account ? `\n网络 ${status.account.network} · 本机 ${status.account.pc_ip}` : "");
  } else if (m.state === "down") {
    $("ovMesh").innerHTML = '<span class="dot red"></span>组网未运行';
    $("ovMeshSub").textContent = "easytier sidecar 未在运行，请看日志页";
  } else {
    $("ovMesh").innerHTML = '<span class="dot slate"></span>未启用';
    $("ovMeshSub").textContent = "本机未启动组网 sidecar";
  }
  if (status.account) {
    $("ovAccount").textContent = status.account.account;
    // v1.5: no license/expiry copy anywhere — one flat statement.
    let sub = "开源免费 · 永久可用";
    if (status.last_sync_ok_ms) sub += `\n上次同步 ${fmtDay(status.last_sync_ok_ms)}`;
    // 同步异常必须在界面上可见（走查 #19）：引擎同步失败时靠本地缓存
    // 照常服务，用户不该只能从日志里发现问题（例：令牌失效的 401）。
    // 判据：上次成功距今超过 2 个同步周期（600 秒）；从来没成功过时，
    // 以本页首次见到该账号起算、给 10 分钟宽限（约当于引擎启动宽限）。
    if (syncSeenAtMs == null) syncSeenAtMs = Date.now();
    const syncStale = status.last_sync_ok_ms
      ? (Date.now() - status.last_sync_ok_ms > 600_000)
      : (Date.now() - syncSeenAtMs > 600_000);
    if (syncStale) sub += "\n⚠ 账号同步异常，正在用本地缓存运行";
    $("ovAccountSub").textContent = sub;
  } else {
    syncSeenAtMs = null;
  }
  const st = status.storage || {};
  // Disk-based bar (quota abolished with the license): full = the
  // volume's total capacity, fill = the volume's used fraction.
  const hasDisk = typeof st.disk_total_bytes === "number" && st.disk_total_bytes > 0;
  const diskUsed = hasDisk ? st.disk_total_bytes - (st.disk_free_bytes || 0) : 0;
  const pct = hasDisk ? Math.min(100, (diskUsed / st.disk_total_bytes) * 100) : 0;
  $("ovBarFill").style.width = pct.toFixed(1) + "%";
  $("ovBarFill").classList.toggle("hot", pct >= 90);
  $("ovStorageSub").textContent = hasDisk
    ? `备份占用 ${humanBytes(st.used_bytes)} · 磁盘可用 ${humanBytes(st.disk_free_bytes)} / 总容量 ${humanBytes(st.disk_total_bytes)} · 共 ${st.files || 0} 个文件`
    : `备份占用 ${humanBytes(st.used_bytes)} · 共 ${st.files || 0} 个文件`;
  // Auto-join notice (design v1.4): informational only, dismissible for
  // the session — there is no approval queue anymore.
  $("autoJoinBanner").hidden = bannerDismissed;
  try {
    const ss = await api("/sessions?limit=6");
    const box = $("ovSessions");
    if (!ss.sessions.length) {
      box.innerHTML = '<div class="empty">暂无备份会话</div>';
    } else {
      box.innerHTML = ss.sessions.map((s) => `
        <div class="sess-row">
          <span class="t">${fmtDay(s.ts)}</span>
          <span>设备 ${esc(s.device_id)} · ${s.files_ok} 个文件 · ${humanBytes(s.bytes)}</span>
          <span class="r">${resultChip(s.result)}</span>
        </div>`).join("");
    }
  } catch (e) { /* keep old */ }
}

function resultChip(result) {
  if (result === "ok") return '<span class="chip green">完成</span>';
  if (result === "failed") return '<span class="chip red">失败</span>';
  return '<span class="chip amber">' + esc(result) + "</span>";
}

// ------------------------------------------------------------------ 设备（只读同网清单，账号即网络）

async function renderDevices() {
  let dv;
  try {
    dv = await api("/devices");
  } catch (e) {
    toast("设备列表加载失败：" + e.message);
    return;
  }
  // Same-account devices auto-join the per-user network at login; there
  // is no approval queue. Any legacy "pending" rows are shown as 新设备
  // (they join on their next sync) — still read-only.
  const rows = [...(dv.bound || []),
    ...(dv.pending || []).map((d) => ({ ...d, legacyPending: true }))];
  const tb = $("devTable").querySelector("tbody");
  tb.innerHTML = rows.length ? rows.map((d) => `
    <tr>
      <td><span class="dev-name">${esc(d.name || d.id)}</span>${d.is_this_pc ? ' <span class="chip slate">本机</span>' : ""}</td>
      <td>${esc(d.kind)}</td>
      <td>${esc(d.id)}</td>
      <td>${d.revoked
        ? '<span class="chip red">已吊销</span>'
        : d.legacyPending
          ? '<span class="chip amber">新设备 · 同步中</span>'
          : '<span class="chip green">已同网 · 同账号</span>'}</td>
    </tr>`).join("")
    : '<tr><td colspan="4"><div class="empty">暂无设备</div></td></tr>';
}

$("devRefresh").addEventListener("click", renderDevices);

// ------------------------------------------------------------------ 存储

function renderStorage() {
  if (!status) return;
  const st = status.storage || {};
  // Disk-based (quota abolished with the license): the bar's full
  // scale is the volume's total capacity. 备份记录占用 (what the
  // record store accounts for) and 磁盘已用 (the whole volume,
  // including anything outside the backup records) are different
  // numbers — keep them as separate, labelled rows.
  const hasDisk = typeof st.disk_total_bytes === "number" && st.disk_total_bytes > 0;
  const diskUsed = hasDisk ? st.disk_total_bytes - (st.disk_free_bytes || 0) : null;
  const pct = hasDisk ? Math.min(100, (diskUsed / st.disk_total_bytes) * 100) : 0;
  $("stBarFill").style.width = pct.toFixed(1) + "%";
  $("stBarFill").classList.toggle("hot", pct >= 90);
  $("stKv").innerHTML = `
    <dt>备份记录占用</dt><dd>${humanBytes(st.used_bytes)}</dd>
    <dt>已备份文件</dt><dd>${st.files || 0} 个</dd>
    <dt>磁盘总容量</dt><dd>${hasDisk ? humanBytes(st.disk_total_bytes) : "未知"}</dd>
    <dt>磁盘已用</dt><dd>${hasDisk ? humanBytes(diskUsed) : "未知"}</dd>
    <dt>磁盘可用</dt><dd>${hasDisk ? humanBytes(st.disk_free_bytes) : "未知"}</dd>
    <dt>存储目录</dt><dd>${esc(status.receiver.target_dir || "")}</dd>
    <dt>数据目录</dt><dd>${esc(status.receiver.data_dir || "")}</dd>`;
}
$("stOpenTarget").addEventListener("click", () =>
  status && invoke("open_path", { path: status.receiver.target_dir }).catch((e) => toast(String(e))));
$("stOpenData").addEventListener("click", () =>
  status && invoke("open_path", { path: status.receiver.data_dir }).catch((e) => toast(String(e))));

// ------------------------------------------------------------------ 备份记录

async function loadRecords(reset) {
  if (reset) {
    recPage = 0;
    revokeBlobs();
    $("previewPane").innerHTML = '<div class="empty">从左侧选择一条记录查看预览</div>';
  }
  await loadRecordPage();
}

/** One page of records (design v1.3: 50/page, explicit pager + jump).
 *  Turning a page re-renders ONLY the list; the preview pane keeps its
 *  current selection until a row on the new page is clicked. */
async function loadRecordPage() {
  let data;
  try {
    data = await api(`/records?limit=${REC_PAGE}&offset=${recPage * REC_PAGE}`);
  } catch (e) {
    toast("记录加载失败：" + e.message);
    return;
  }
  recTotal = data.total;
  const pages = Math.max(1, Math.ceil(recTotal / REC_PAGE));
  if (recPage >= pages) { // records shrank under us — step back a page
    recPage = pages - 1;
    return loadRecordPage();
  }
  $("recTotal").textContent = `共 ${recTotal} 条`;
  const list = $("recList");
  list.innerHTML = "";
  for (const rec of data.records) {
    const row = document.createElement("div");
    row.className = "rec-row";
    const icon = rec.kind === "video" ? "🎬" : rec.kind === "image" ? "🖼" : "📄";
    row.innerHTML = `
      ${rec.thumb ? '<img class="rec-thumb" alt="">' : `<div class="rec-thumb-ph">${icon}</div>`}
      <div class="rec-meta">
        <div class="rec-name" title="${esc(rec.path)}">${esc(baseName(rec.path))}</div>
        <div class="rec-sub"><span>${humanBytes(rec.size)}</span><span>${fmtDay(rec.backed_at)}</span>${integrityChip(rec.integrity)}</div>
      </div>`;
    if (rec.thumb) {
      const img = row.querySelector("img");
      apiBlob(`/records/${rec.id}/thumb`).then((u) => { img.src = u; }).catch(() => {});
    }
    row.addEventListener("click", () => selectRecord(rec, row));
    list.appendChild(row);
  }
  $("recPageLabel").textContent = `第 ${recPage + 1} / ${pages} 页`;
  $("recPrev").disabled = recPage <= 0;
  $("recNext").disabled = recPage >= pages - 1;
  $("recJump").max = pages;
  if (document.activeElement !== $("recJump")) $("recJump").value = recPage + 1;
}

function baseName(p) {
  const parts = String(p).split(/[\\/]/);
  return parts[parts.length - 1] || p;
}
function integrityChip(v) {
  if (v === "ok") return '<span class="chip green">已备份</span>';
  if (v === "suspect") return '<span class="chip red">完整性异常</span>';
  return `<span class="chip slate">${esc(v)}</span>`;
}

/** 记录预览（记录页与图库页共用）：paneEl 缺省是记录页的预览栏，
 *  图库页传自己的栏位。rec 允许字段不全（图库文字搜索命中只有
 *  id/path/taken_at），缺失项显示「—」、无 device_id 时不给
 *  打开文件按钮（拼不出本机绝对路径）。 */
async function selectRecord(rec, row, paneEl) {
  document.querySelectorAll(".rec-row.selected, .gal-tile.selected")
    .forEach((x) => x.classList.remove("selected"));
  if (row) row.classList.add("selected");
  const pane = paneEl || $("previewPane");
  pane.dataset.rid = String(rec.id);
  pane.innerHTML = '<div class="empty">加载预览…</div>';
  let imgUrl = null;
  try {
    imgUrl = await apiBlob(`/records/${rec.id}/preview`);
  } catch (e) { /* no preview available */ }
  const abs = recordAbsPath(rec);
  pane.innerHTML = `
    ${imgUrl ? `<div class="pv-stage"><img class="pv-img" src="${imgUrl}" alt="">
      ${rec.kind === "video" ? '<div class="pv-play">▶</div>' : ""}</div>`
      : '<div class="empty">该文件没有可用的预览图</div>'}
    <div class="pv-name">${esc(rec.path)}</div>
    <dl class="kv">
      <dt>大小</dt><dd>${humanBytes(rec.size)}</dd>
      <dt>备份时间</dt><dd>${fmtTime(rec.backed_at)}</dd>
      <dt>完整性</dt><dd>${rec.integrity === "ok" ? "校验 OK · SHA-256 一致" : rec.integrity ? esc(rec.integrity) : "—"}</dd>
      <dt>SHA-256</dt><dd>${rec.sha256 ? esc(String(rec.sha256).slice(0, 24)) + "…" : "—"}</dd>
      <dt>来源设备</dt><dd>${rec.device_id ? esc(rec.device_id) : "—"}</dd>
    </dl>
    <div id="pvIntel"></div>
    ${rec.device_id ? `<div class="row-gap">
      <button class="btn btn-primary btn-sm" id="pvOpen">${rec.kind === "video" ? "打开文件播放" : "打开文件"}</button>
      <button class="btn btn-ghost btn-sm" id="pvFolder">打开所在文件夹</button>
    </div>` : ""}
    ${rec.kind === "video" ? '<p class="hint">视频在电脑上用系统播放器打开播放；这里显示的是封面帧。</p>' : ""}`;
  // 按钮在栏位内查（记录页与图库页各有一份同名 id，全局查会串栏）。
  const pvOpen = pane.querySelector("#pvOpen");
  if (pvOpen) pvOpen.addEventListener("click", () =>
    invoke("open_path", { path: abs }).catch((e) => toast(String(e))));
  const pvFolder = pane.querySelector("#pvFolder");
  if (pvFolder) pvFolder.addEventListener("click", () =>
    invoke("open_path", { path: abs.replace(/[\\/][^\\/]*$/, "") }).catch((e) => toast(String(e))));
  // 照片智能一期：拍摄信息（EXIF）按需拉取；无数据/失败静默不显示。
  api(`/records/${rec.id}/intel`).then((d) => {
    if (!d || !d.meta) return;
    const el = pane.querySelector("#pvIntel");
    if (!el || pane.dataset.rid !== String(rec.id)) return;
    const m = d.meta;
    const rows = [];
    if (m.taken_at) rows.push(`<dt>拍摄时间</dt><dd>${fmtTime(m.taken_at)}</dd>`);
    if (m.lat != null && m.lon != null) {
      const coord = `${Number(m.lat).toFixed(4)}, ${Number(m.lon).toFixed(4)}`;
      rows.push(`<dt>拍摄地点</dt><dd>${m.city ? `${esc(m.city)} · ${coord}` : coord}</dd>`);
    }
    if (m.camera) rows.push(`<dt>拍摄设备</dt><dd>${esc(m.camera)}</dd>`);
    if (!rows.length) return;
    el.innerHTML = `<div class="pv-intel-title">拍摄信息</div><dl class="kv">${rows.join("")}</dl>`;
  }).catch(() => {});
}

function recordAbsPath(rec) {
  const t = (status && status.receiver && status.receiver.target_dir) || "";
  const uid = (status && status.account && status.account.user_id) || "";
  return `${t}/users/${uid}/devices/${rec.device_id}/${rec.path}`;
}

$("recPrev").addEventListener("click", () => {
  if (recPage > 0) { recPage--; loadRecordPage(); }
});
$("recNext").addEventListener("click", () => {
  recPage++;
  loadRecordPage();
});
$("recGo").addEventListener("click", () => {
  const pages = Math.max(1, Math.ceil(recTotal / REC_PAGE));
  const n = parseInt($("recJump").value, 10);
  if (!Number.isFinite(n)) return;
  recPage = Math.min(pages, Math.max(1, n)) - 1;
  loadRecordPage();
});
$("recRefresh").addEventListener("click", () => loadRecords(true));

// ------------------------------------------------------------------ 日志

async function renderLogs() {
  try {
    const lg = await api("/logs?tail=200");
    const box = $("logBox");
    box.textContent = lg.lines.join("\n");
    box.scrollTop = box.scrollHeight;
  } catch (e) {
    $("logBox").textContent = "日志加载失败：" + e.message;
  }
}
$("logRefresh").addEventListener("click", renderLogs);

// ------------------------------------------------------------------ 设置

async function renderSettings() {
  if (!cfg) cfg = await invoke("get_config");
  $("setServer").value = cfg.server || DEFAULT_SERVER;
  $("setTarget").value = cfg.target_dir || "";
  $("setPort").value = cfg.backup_port || 28741;
  $("setAutostart").checked = !!cfg.autostart;
  try {
    const info = await invoke("shell_info");
    $("aboutKv").innerHTML = `
      <dt>版本</dt><dd>牛备桌面端 0.1.0（Tauri 壳 + Java 接收引擎）</dd>
      <dt>引擎目录</dt><dd>${esc(info.engine_dir || "未找到")}</dd>
      <dt>Java</dt><dd>${esc(info.java || "—")}</dd>
      <dt>外壳配置</dt><dd>${esc(info.config_path || "—")}</dd>
      <dt>控制接口</dt><dd>${ep ? esc(ep.base) : "—"}（仅本机回环，令牌鉴权）</dd>`;
  } catch (e) { /* ignore */ }
}

$("settingsForm").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  const next = {
    ...cfg,
    server: $("setServer").value.trim() || DEFAULT_SERVER,
    target_dir: $("setTarget").value.trim(),
    backup_port: parseInt($("setPort").value, 10) || 28741,
    autostart: $("setAutostart").checked,
  };
  const engineAffecting =
    next.target_dir !== cfg.target_dir || next.backup_port !== cfg.backup_port;
  try {
    if (next.autostart !== cfg.autostart) {
      await invoke("set_autostart", { enabled: next.autostart });
    }
    cfg = next;
    await invoke("save_shell_config", { config: cfg });
    if (engineAffecting) {
      toast("设置已保存，正在重启引擎…");
      ep = await invoke("restart_engine");
      status = await api("/status");
    } else {
      toast("设置已保存");
    }
    renderSettings();
  } catch (e) {
    toast("保存失败：" + (e.message || e));
  }
});
$("setRestart").addEventListener("click", async () => {
  try {
    toast("正在重启接收引擎…");
    ep = await invoke("restart_engine");
    status = await api("/status");
    toast("引擎已重启");
    if (page === "overview") renderOverview();
  } catch (e) {
    toast("重启失败：" + (e.message || e));
  }
});
$("setLogout").addEventListener("click", doLogout);

// ------------------------------------------------------------------ 图库（照片智能）
// 记录页回答「备没备上」，图库页回答「拍了什么、去哪找」。数据口径：
// 浏览/人物两种模式都把 /records 式行全量拉到本地（接口页长上限
// 200，约 2000 条 = 10 次请求），分组/筛选纯前端做；网格按块追加
// 渲染（哨兵 + IntersectionObserver），缩略图只随块取 blob。
// 文字搜索走 /gallery/search（OCR 全文），另并入本地缓存里的
// 文件名命中（原型 §05：搜索框一次查两处），按 id 去重。

const GAL_PAGE = 200;
const GAL_CHUNK = 120;
let galAll = null;          // 全部记录缓存（浏览数据集 + 城市汇聚 + 文件名搜索源）
let galPersons = null;      // /gallery/persons 缓存（null = 未拉/已失效）
let galPersonId = null;     // 当前人物过滤
let galPersonPhotos = null; // 人物过滤数据集
let galQuery = "";          // 非空 = 搜索模式
let galKind = "";           // 类型筛选："" 全部 / "image" 照片 / "video" 视频（与人物/城市/搜索叠加，只过滤渲染）
let galSearchEntries = null; // 最近一次搜索的命中集（类型切换只重渲染这份数据，不重发请求）
let galSeq = 0;             // 异步世代号：迟到的搜索/人物结果丢弃
let galQueue = [];          // 待渲染序列 {h:月份} | {rec}
let galRendered = 0;
let galCurGrid = null;
let galObserver = null;
let galTileUrls = [];       // 网格缩略图的 blob URL（与记录页的全局表分开管）
let galFaceUrls = [];       // 人物封面的 blob URL

async function galBlob(path, bag) {
  const r = await invoke("api_request", { method: "GET", path, body: null });
  if (r.status < 200 || r.status >= 300) throw new Error("HTTP " + r.status);
  const blob = new Blob([b64Bytes(r.bodyBase64)], {
    type: r.contentType || "application/octet-stream",
  });
  const u = URL.createObjectURL(blob);
  bag.push(u);
  return u;
}
function galClearUrls(bag) { bag.forEach((u) => URL.revokeObjectURL(u)); bag.length = 0; }
function galDisconnectObserver() {
  if (galObserver) { galObserver.disconnect(); galObserver = null; }
}

async function galFetchAll(pathBase) {
  const out = [];
  let offset = 0;
  for (;;) {
    const d = await api(`${pathBase}?limit=${GAL_PAGE}&offset=${offset}`);
    out.push(...d.records);
    offset += d.records.length;
    if (!d.records.length || offset >= d.total) break;
  }
  return out;
}

async function loadGallery(force) {
  if (galAll && !force) {
    if (galPersons == null) await galLoadPersons(); else galRenderPersons();
    if (galQuery) galDoSearch(galQuery); else galRenderGrid();
    return;
  }
  $("galMain").innerHTML = '<div class="empty">加载中…</div>';
  try {
    galAll = await galFetchAll("/records");
  } catch (e) {
    $("galMain").innerHTML = `<div class="empty">图库加载失败：${esc(e.message)}</div>`;
    return;
  }
  galFillCities();
  await galLoadPersons();
  if (galQuery) galDoSearch(galQuery); else galRenderGrid();
}

function galFillCities() {
  const sel = $("galCity");
  const cur = sel.value;
  const counts = new Map();
  for (const r of galAll) if (r.city) counts.set(r.city, (counts.get(r.city) || 0) + 1);
  const cities = [...counts.entries()].sort((a, b) => b[1] - a[1]);
  sel.innerHTML = '<option value="all">全部地点</option>' +
    '<option value="loc">有定位</option><option value="noloc">无定位</option>' +
    cities.map(([c, n]) =>
      `<option value="city:${esc(c)}">${esc(c)} · ${n}</option>`).join("");
  sel.value = [...sel.options].some((o) => o.value === cur) ? cur : "all";
}

// ---------------------------------------------------------- 人物条

async function galLoadPersons() {
  try {
    const d = await api("/gallery/persons");
    galPersons = d.persons || [];
  } catch (e) {
    galPersons = [];
  }
  galRenderPersons();
}

function galRenderPersons() {
  const wrap = $("galPersons");
  const row = $("galPersonRow");
  galClearUrls(galFaceUrls);
  if (!galPersons || !galPersons.length) {
    wrap.hidden = true;
    row.innerHTML = "";
    return;
  }
  wrap.hidden = false;
  row.innerHTML = "";
  const all = document.createElement("div");
  all.className = "gal-person" + (galPersonId == null ? " active" : "");
  all.innerHTML = `<div class="gal-face gal-face-all">全部</div>
    <div class="gal-pname">全部</div>
    <div class="gal-pcount">${galAll ? galAll.length + " 张" : ""}</div>`;
  all.addEventListener("click", () => galSelectPerson(null));
  row.appendChild(all);
  for (const p of galPersons) {
    const el = document.createElement("div");
    el.className = "gal-person" + (galPersonId === p.id ? " active" : "");
    const label = p.name || "未命名";
    el.innerHTML = `<div class="gal-face"></div>
      <div class="gal-pname" title="${esc(label)}">${esc(label)}</div>
      <div class="gal-pcount">${p.count} 张</div>`;
    el.addEventListener("click", () =>
      galSelectPerson(galPersonId === p.id ? null : p.id));
    row.appendChild(el);
    galFillFace(el.querySelector(".gal-face"), p);
  }
}

/** 人物封面：封面照片缩略图按 cover_bbox（原图坐标）裁出人脸圆图。
 *  需要原图宽（/records/{id}/intel 的 meta.width）把 bbox 换算到
 *  320px 缩略图坐标；任一环失败就退化为整张缩略图/色块占位。 */
function galFillFace(faceEl, p) {
  const initial = (p.name || "?").slice(0, 1);
  if (p.cover_file_id == null) {
    faceEl.classList.add("gal-face-ph");
    faceEl.textContent = initial;
    return;
  }
  const img = document.createElement("img");
  img.alt = "";
  faceEl.appendChild(img);
  let origW = 0;
  let imgReady = false;
  const apply = () => {
    if (imgReady && origW && p.cover_bbox) galCropFace(img, p.cover_bbox, origW);
  };
  img.addEventListener("load", () => { imgReady = true; apply(); });
  galBlob(`/records/${p.cover_file_id}/thumb`, galFaceUrls)
    .then((u) => { img.src = u; })
    .catch(() => {
      faceEl.classList.add("gal-face-ph");
      faceEl.textContent = initial;
      img.remove();
    });
  api(`/records/${p.cover_file_id}/intel`).then((d) => {
    if (d && d.meta && d.meta.width) { origW = d.meta.width; apply(); }
  }).catch(() => {});
}

function galCropFace(img, bbox, origW) {
  const D = 54; // .gal-face 的直径
  const tw = img.naturalWidth;
  if (!tw || !origW || !bbox || !bbox.w) return;
  const s = tw / origW;
  const bw = bbox.w * s;
  const bh = (bbox.h || bbox.w) * s;
  const cx = (bbox.x + bbox.w / 2) * s;
  const cy = (bbox.y + (bbox.h || bbox.w) / 2) * s;
  const k = D / (Math.max(bw, bh) * 1.3);
  img.style.width = (img.naturalWidth * k) + "px";
  img.style.height = (img.naturalHeight * k) + "px";
  img.style.left = (D / 2 - cx * k) + "px";
  img.style.top = (D / 2 - cy * k) + "px";
}

async function galSelectPerson(pid) {
  if (galQuery) { galQuery = ""; $("galSearch").value = ""; }
  galPersonId = pid;
  galPersonPhotos = null;
  galRenderPersons();
  if (pid == null) { galRenderGrid(); return; }
  const seq = ++galSeq;
  $("galMain").innerHTML = '<div class="empty">加载中…</div>';
  try {
    const rows = await galFetchAll(`/gallery/persons/${pid}/photos`);
    if (seq !== galSeq) return;
    galPersonPhotos = rows;
  } catch (e) {
    if (seq !== galSeq) return;
    toast("人物照片加载失败：" + e.message);
    galPersonId = null;
    galRenderPersons();
  }
  galRenderGrid();
}

// ---------------------------------------------------------- 网格

function galEffTime(r) { return r.taken_at || r.backed_at || 0; }
function galMonthLabel(ms) {
  const d = new Date(ms);
  return `${d.getFullYear()} 年 ${d.getMonth() + 1} 月`;
}

function galFilteredItems() {
  let items = (galPersonId != null && galPersonPhotos)
    ? galPersonPhotos : (galAll || []);
  const f = $("galCity").value;
  if (f === "loc") items = items.filter((r) => r.has_location);
  else if (f === "noloc") items = items.filter((r) => !r.has_location);
  else if (f.startsWith("city:")) {
    const c = f.slice(5);
    items = items.filter((r) => r.city === c);
  }
  if (galKind) items = items.filter(galKindMatch);
  return items.slice().sort((a, b) =>
    (galEffTime(b) - galEffTime(a)) || (b.id - a.id));
}

function galRenderGrid() {
  galDisconnectObserver();
  galClearUrls(galTileUrls);
  const main = $("galMain");
  main.innerHTML = "";
  $("galPreviewPane").innerHTML = '<div class="empty">从左侧选择一张照片查看预览</div>';
  const items = galFilteredItems();
  $("galTotal").textContent = galPersonId != null
    ? `这个人 · ${items.length} 张`
    : `共 ${items.length} 张 · 按拍摄时间分组`;
  if (!items.length) {
    main.innerHTML = '<div class="empty">没有符合条件的照片</div>';
    return;
  }
  galQueue = [];
  let lastMonth = "";
  for (const r of items) {
    const m = galMonthLabel(galEffTime(r));
    if (m !== lastMonth) { galQueue.push({ h: m }); lastMonth = m; }
    galQueue.push({ rec: r });
  }
  galRendered = 0;
  galCurGrid = null;
  const more = document.createElement("div");
  more.id = "galMore";
  more.className = "gal-more";
  more.textContent = "加载更多…";
  main.appendChild(more);
  galRenderChunk();
  galObserver = new IntersectionObserver((es) => {
    if (es.some((e) => e.isIntersecting)) galRenderChunk();
  }, { rootMargin: "800px" });
  galObserver.observe(more);
}

function galRenderChunk() {
  const main = $("galMain");
  const more = $("galMore");
  if (!more) return;
  const end = Math.min(galQueue.length, galRendered + GAL_CHUNK);
  for (; galRendered < end; galRendered++) {
    const it = galQueue[galRendered];
    if (it.h) {
      const h = document.createElement("div");
      h.className = "gal-month";
      h.textContent = it.h;
      main.insertBefore(h, more);
      galCurGrid = document.createElement("div");
      galCurGrid.className = "gal-grid";
      main.insertBefore(galCurGrid, more);
    } else if (galCurGrid) {
      galCurGrid.appendChild(galTile(it.rec, null));
    }
  }
  if (galRendered >= galQueue.length) {
    more.remove();
    galDisconnectObserver();
  }
}

function galKindOf(p) {
  const ext = String(p).split(".").pop().toLowerCase();
  if (["jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif"].includes(ext)) return "image";
  if (["mp4", "mov", "mkv", "avi", "webm", "3gp", "m4v"].includes(ext)) return "video";
  return "file";
}

function galKindOfRec(r) {
  // /records 行自带 kind（image/video/other）；搜索文字命中行没有 kind，
  // 由 galKindOf 按 path 扩展名推导（other 在那边记作 file）。统一归一三档。
  const k = r.kind || galKindOf(r.path);
  return k === "image" ? "image" : k === "video" ? "video" : "other";
}
function galKindMatch(r) { return !galKind || galKindOfRec(r) === galKind; }

function galSnippetHtml(snip) {
  // 服务端片段用 [方括号] 标命中词；先转义再换 <mark>（转义不动方括号）。
  return esc(snip).replace(/\[([^\]]+)\]/g, "<mark>$1</mark>");
}

function galTile(rec, snip) {
  const t = document.createElement("div");
  t.className = "gal-tile";
  const icon = rec.kind === "video" ? "🎬" : rec.kind === "image" ? "🖼" : "📄";
  t.innerHTML = `
    <div class="gal-thumbwrap">
      ${rec.thumb ? '<img class="gal-img" alt="">' : `<div class="gal-thumb-ph">${icon}</div>`}
      ${rec.kind === "video" ? '<span class="gal-badge gal-badge-l">▶</span>' : ""}
      ${rec.has_location ? `<span class="gal-badge gal-badge-r">📍${rec.city ? esc(rec.city) : ""}</span>` : ""}
    </div>
    <div class="gal-tname" title="${esc(rec.path)}">${esc(baseName(rec.path))}</div>
    ${snip ? `<div class="gal-snip">${galSnippetHtml(snip)}</div>` : ""}`;
  if (rec.thumb) {
    const img = t.querySelector("img");
    galBlob(`/records/${rec.id}/thumb`, galTileUrls)
      .then((u) => { img.src = u; })
      .catch(() => {});
  }
  t.addEventListener("click", () => selectRecord(rec, t, $("galPreviewPane")));
  return t;
}

// ---------------------------------------------------------- 搜索

async function galDoSearch(q) {
  const seq = ++galSeq;
  galDisconnectObserver();
  galClearUrls(galTileUrls);
  const main = $("galMain");
  main.innerHTML = '<div class="empty">搜索中…</div>';
  let hits = [];
  try {
    const d = await api(`/gallery/search?q=${encodeURIComponent(q)}&limit=200`);
    hits = d.hits || [];
  } catch (e) {
    if (seq === galSeq) {
      galSearchEntries = [];
      main.innerHTML = `<div class="empty">搜索失败：${esc(e.message)}</div>`;
    }
    return;
  }
  if (seq !== galSeq) return;
  const seen = new Set();
  const entries = [];
  for (const h of hits) {
    seen.add(h.id);
    entries.push({
      rec: {
        id: h.id, path: h.path, kind: galKindOf(h.path), thumb: true,
        taken_at: h.taken_at, backed_at: null, size: null,
        integrity: null, sha256: null, device_id: null,
      },
      snip: h.snippet,
    });
  }
  // 文件名命中（本地全量缓存）：与文字命中去重，上限 200 条防刷屏。
  const ql = q.toLowerCase();
  let nameHits = 0;
  for (const r of galAll || []) {
    if (nameHits >= 200) break;
    if (!seen.has(r.id) && r.path.toLowerCase().includes(ql)) {
      entries.push({ rec: r, snip: null });
      nameHits++;
    }
  }
  galSearchEntries = entries;
  galRenderSearch();
}

// 搜索结果渲染：类型筛选（galKind）只过滤已取回的命中集，不重发请求；
// 空态沿用既有文案（零命中=「没有找到…」，过滤后为空=「没有符合条件的照片」）。
function galRenderSearch() {
  const entries = galSearchEntries || [];
  galClearUrls(galTileUrls);
  const main = $("galMain");
  const filtered = entries.filter((e) => galKindMatch(e.rec));
  $("galTotal").textContent = `搜索「${galQuery}」· ${filtered.length} 条`;
  $("galPreviewPane").innerHTML = '<div class="empty">从左侧选择一张照片查看预览</div>';
  main.innerHTML = "";
  if (!entries.length) {
    main.innerHTML = `<div class="empty">没有找到含「${esc(galQuery)}」的照片</div>`;
    return;
  }
  if (!filtered.length) {
    main.innerHTML = '<div class="empty">没有符合条件的照片</div>';
    return;
  }
  const h = document.createElement("div");
  h.className = "gal-month";
  h.textContent = "搜索结果";
  main.appendChild(h);
  const grid = document.createElement("div");
  grid.className = "gal-grid";
  main.appendChild(grid);
  for (const e of filtered) grid.appendChild(galTile(e.rec, e.snip));
}

let galSearchTimer = null;
$("galSearch").addEventListener("input", () => {
  clearTimeout(galSearchTimer);
  galSearchTimer = setTimeout(() => {
    galQuery = $("galSearch").value.trim();
    if (galQuery) galDoSearch(galQuery);
    else galRenderGrid();
  }, 250);
});
$("galCity").addEventListener("change", () => { if (!galQuery) galRenderGrid(); });
document.querySelectorAll("#galKindChips .gal-kindchip").forEach((b) => {
  b.addEventListener("click", () => {
    if (galKind === b.dataset.kind) return;
    galKind = b.dataset.kind;
    document.querySelectorAll("#galKindChips .gal-kindchip").forEach((x) =>
      x.classList.toggle("active", x === b));
    // 只重渲染不取数：浏览/人物走 galRenderGrid（其内重置队列、哨兵与网格
    // blob 表）；搜索模式只过滤已取回的命中集，不重发 /gallery/search。
    if (galQuery) galRenderSearch(); else galRenderGrid();
  });
});
$("galRefresh").addEventListener("click", () => {
  galAll = null;
  galPersons = null;
  galPersonId = null;
  galPersonPhotos = null;
  galSearchEntries = null;
  loadGallery(true);
});

// ------------------------------------------------------------------ 设置 · 照片智能

function intelStageRow(label, v) {
  if (!v) return "";
  return `<div class="intel-stage"><span class="intel-stage-name">${label}</span>` +
    `<span>已完成 ${v.done || 0} · 待处理 ${v.pending || 0} · 跳过 ${v.skipped || 0} · 失败 ${v.failed || 0}</span></div>`;
}

function renderIntelStages(st) {
  const s = (st && st.stages) || {};
  $("intelStages").innerHTML =
    intelStageRow("照片信息", s.exif) +
    intelStageRow("文字识别", s.ocr) +
    intelStageRow("人物识别", s.face) ||
    '<div class="empty">暂无分析状态</div>';
  $("setOcrEnabled").checked = !!st.ocr_enabled;
  $("setFaceEnabled").checked = !!st.face_enabled;
}

async function renderIntelSettings() {
  try {
    renderIntelStages(await api("/intel/status"));
  } catch (e) {
    $("intelStages").innerHTML = '<div class="empty">照片智能状态读取失败</div>';
  }
}

async function saveIntelSettings(body) {
  try {
    renderIntelStages(await api("/intel/settings", { method: "POST", body }));
    toast("照片智能设置已保存");
  } catch (e) {
    toast("保存失败：" + e.message);
    renderIntelSettings();
  }
}

$("setOcrEnabled").addEventListener("change", (ev) =>
  saveIntelSettings({ ocr_enabled: ev.target.checked }));
$("setFaceEnabled").addEventListener("change", (ev) =>
  saveIntelSettings({ face_enabled: ev.target.checked }));
$("intelFaceWipe").addEventListener("click", async () => {
  if (!confirm("确定要清除全部人脸数据吗？\n将删除本机保存的人脸特征和人物分组，不可恢复（照片本身不受影响），并自动关闭人物识别。")) return;
  try {
    const r = await api("/intel/face/wipe", { method: "POST", body: {} });
    toast(`已清除 ${r.faces || 0} 条人脸、${r.persons || 0} 个人物`);
    galPersons = null;
    galPersonId = null;
    galPersonPhotos = null;
    renderIntelSettings();
  } catch (e) {
    toast("清除失败：" + e.message);
  }
});

// ------------------------------------------------------------------ go

boot();
