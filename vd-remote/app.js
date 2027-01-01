const cfg = window.VD_CONFIG;
const $ = (id) => document.getElementById(id);
// 같은 도메인·같은 Supabase 프로젝트를 쓰는 다른 앱과 로그인 정보를 섞지 않도록 저장 이름을 따로 쓴다.
const sb = window.supabase.createClient(cfg.SUPABASE_URL, cfg.SUPABASE_KEY, { auth: { storageKey: "vd-remote-auth", detectSessionInUrl: false, persistSession: true, autoRefreshToken: true } });

const ERR = {
  device_offline: "폰이 꺼져 있거나 앱에서 요청 받기가 꺼져 있습니다",
  session_already_live: "이미 진행 중이거나 대기 중인 요청이 있습니다",
  too_many_requests: "거절되거나 만료된 요청이 많아 10분 동안 막혔습니다",
  device_not_found: "등록된 기기를 찾을 수 없습니다",
  email_not_allowed: "이 계정은 AI 서버 사용이 허용되지 않았습니다",
  anthropic_api_key_missing: "AI 서버에 ANTHROPIC_API_KEY가 설정되지 않았습니다",
  paused: "폰에서 일시정지했습니다", ai_not_approved: "이 세션은 AI 제어로 승인되지 않았습니다",
  blocked_area: "보호된 영역이라 원격으로 누를 수 없습니다", outside_region: "지금 제어 중인 영역(왼쪽 절반) 밖은 누를 수 없습니다", password_field: "비밀번호는 폰에서 직접 입력해야 합니다",
  no_focused_input: "먼저 폰 화면에서 입력 칸을 눌러 주세요", app_not_found: "그 이름의 앱이 없습니다",
  device_locked: "폰이 잠겨 있습니다", accessibility_off: "폰의 접근성 권한이 꺼져 있습니다",
  not_supported_on_virtual_display: "백그라운드 화면에서는 쓸 수 없는 버튼입니다",
  text_not_found: "지금 화면에서 그 글자를 찾지 못했습니다", paste_rejected: "그 입력 칸에는 붙여넣지 못했습니다", bad_command: "명령 형식이 맞지 않습니다",
  queue_full: "명령이 밀려 있습니다. 잠시 뒤 다시 해 주세요", timeout: "폰 응답이 늦습니다",
  no_frame: "아직 폰 화면이 없습니다", input_unavailable: "폰 입력을 쓸 수 없습니다",
};
const END = {
  denied_on_device: "폰에서 거절했습니다", consent_timeout: "60초 안에 응답이 없어 만료되었습니다",
  ended_by_requester: "연결을 끊었습니다", killed_on_device: "폰에서 연결을 끊었습니다",
  time_limit: "최대 유지 시간이 지나 종료되었습니다", idle_timeout: "오래 조작이 없어 자동으로 종료되었습니다", screen_off: "폰 화면이 꺼져 종료되었습니다",
  app_restarted: "폰 앱이 다시 시작되어 종료되었습니다", device_offline: "폰이 오프라인이 되었습니다",
  projection_stopped: "폰에서 화면 캡처가 중단되었습니다", accessibility_revoked: "폰의 접근성 권한이 꺼졌습니다",
  service_stopped: "폰에서 요청 받기를 껐습니다", network_lost: "폰의 네트워크가 끊겼습니다",
};
const say = (m) => ERR[m] || END[m] || m;
const WEB_VERSION = "v13";                                // 웹 콘솔 버전 (헤더·업데이트 카드에 표시)

let me = null, devices = [], deviceId = null, session = null, channel = null, statusChannel = null;
let run = null, frame = { w: 720, h: 1280 }, pc = null, pendingIce = [], paused = false, joined = false;
let scope = "full", helpText = "";                         // 제어 범위(전체/왼쪽 절반)와 사용자 도움 요청 안내
let idleMin = 10, lastActivityAt = Date.now(), splitWarned = false, maxWarned = false;   // 유휴 자동 종료(분)와 마지막 조작 시각
let latestApp = null, versionError = "", versionChecking = false, lastVersionAt = 0;   // 실시간 업데이트 정보(version.json)
let phoneApp = "", phoneVc = 0, hasFrame = false;            // 폰 앱이 state 로 알려 준 버전과 화면 수신 여부
const MAX_MINUTES = 120;                                    // 서버가 허용하는 최대 유지 시간(control_sessions.max_minutes 상한)
function loadNum(k, d) { try { const v = +localStorage.getItem(k); return v > 0 ? v : d; } catch { return d; } }
function saveNum(k, v) { try { localStorage.setItem(k, String(v)); } catch {} }
idleMin = loadNum("vd-idle-min", 10);
const waiting = new Map();
const viewer = crypto.randomUUID();                          // 이 창의 식별자. WebRTC 는 폰이 한 창에만 보낸다

const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
let toastTimer;
function toast(m) { $("toast").textContent = say(m); $("toast").hidden = false; clearTimeout(toastTimer); toastTimer = setTimeout(() => ($("toast").hidden = true), 3500); }

// ------------------------------------------------------------------ 로그인
try { $("email").value = localStorage.getItem("vd-email") || ""; } catch {}
$("loginForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("loginError").textContent = "";
  try { localStorage.setItem("vd-email", $("email").value.trim()); } catch {}
  const { error } = await sb.auth.signInWithPassword({ email: $("email").value.trim(), password: $("password").value });
  if (error) $("loginError").textContent = error.message === "Invalid login credentials" ? "이메일이나 비밀번호가 맞지 않습니다" : `로그인하지 못했습니다: ${error.message}`;
});
$("logout").addEventListener("click", async () => { if (session) await endSession(); await sb.auth.signOut({ scope: "local" }); });   // local: 이 브라우저만. 기본값(global)은 폰 앱까지 로그아웃시킨다

// 콜백 안에서 supabase 호출을 기다리면 잠길 수 있어 다음 틱으로 넘긴다.
sb.auth.onAuthStateChange((_e, s) => setTimeout(() => {
  if (s?.user?.id === me?.id && document.body.dataset.view !== "loading") return;
  me = s?.user ?? null;
  $("who").textContent = me?.email ?? "";
  document.body.dataset.view = me ? "home" : "login";
  if (me) boot();
}, 0));

async function boot() {
  // 기기·기록·살아 있는 세션을 한꺼번에 읽어 첫 요청까지의 대기를 줄인다.
  const [, , { data }] = await Promise.all([loadDevices(), loadHistory(),
    sb.from("control_sessions").select("*").in("status", ["pending", "approved"]).order("requested_at", { ascending: false }).limit(1)]);
  loadBrief(); subscribeBrief();                            // 화면 공유 없이 로그인만으로 알림 브리핑을 본다
  // 새로고침해도 폰에서 아직 살아 있는 세션이면 이어서 본다. (새 승인을 만들지는 않는다)
  if (data?.[0] && !session) follow(data[0]);
  else if (!session) $("requestBtn").focus();               // 목적·기기가 이미 채워져 있어 Enter 한 번으로 요청
}
setInterval(() => { if (me && !document.hidden) loadDevices(); }, 15000);

// ------------------------------------------------------------------ 기기
async function loadDevices() {
  const { data, error } = await sb.from("devices").select("*").order("created_at", { ascending: true });
  if (error) return;
  devices = data.map((d) => ({ ...d, online: d.online_status && Date.now() - new Date(d.last_seen_at) < 60000 }));
  if (!devices.some((d) => d.id === deviceId)) {
    let saved = null; try { saved = localStorage.getItem("vd-device-id"); } catch {}
    deviceId = (devices.find((d) => d.id === saved && d.online) ?? devices.find((d) => d.online) ?? devices[0])?.id ?? null;
  }
  const sig = devices.map((d) => `${d.id}:${d.online ? 1 : 0}:${d.device_name}`).join("|") + "#" + deviceId;
  if (sig === loadDevices.sig) { $("requestBtn").disabled = !devices.length; return; }   // 15초마다 같은 목록을 다시 그리지 않는다
  loadDevices.sig = sig;
  $("devices").replaceChildren(...devices.map((d) => {
    const b = el("button", "device"); b.type = "button"; b.setAttribute("role", "radio"); b.setAttribute("aria-checked", d.id === deviceId);
    b.append(el("i", d.online ? "on" : ""), el("b", "", d.device_name), el("small", "", d.online ? "요청 받을 수 있음" : `오프라인 · 마지막 ${ago(d.last_seen_at)}`));
    b.onclick = () => { deviceId = d.id; try { localStorage.setItem("vd-device-id", d.id); } catch {}
      document.querySelectorAll("#devices .device").forEach((x, i) => x.setAttribute("aria-checked", devices[i].id === deviceId)); loadDevices.sig = ""; loadBrief(); };
    return b;
  }));
  if (!devices.length) $("devices").append(el("p", "muted", "등록된 폰이 없습니다. 폰에 앱을 설치하고 같은 계정으로 로그인하면 여기에 나타납니다."));
  $("requestBtn").disabled = !devices.length;
}
function ago(t) { if (!t) return "없음"; const m = Math.round((Date.now() - new Date(t)) / 60000); return m < 1 ? "방금" : m < 60 ? `${m}분 전` : m < 1440 ? `${Math.round(m / 60)}시간 전` : `${Math.round(m / 1440)}일 전`; }

// ------------------------------------------------------------------ 요청
const kind = () => document.querySelector("[name=kind]:checked").value;
function syncKind() {
  const ai = kind() === "ai_agent";
  $("purposeLabel").textContent = ai ? "AI에게 시킬 일" : "요청 목적";
  $("purpose").placeholder = ai ? "예: 지도 앱에서 서울역까지 가는 길 찾기" : "예: 앱 설정 도와주기";
  $("requestError").textContent = ai && !cfg.AGENT_URL ? "config.js에 AGENT_URL을 넣으면 쓸 수 있습니다" : "";
}
try { const k = localStorage.getItem("vd-kind"); if (k && (k === "user" || cfg.AGENT_URL)) document.querySelectorAll("[name=kind]").forEach((r) => (r.checked = r.value === k)); } catch {}
document.querySelectorAll("[name=kind]").forEach((r) => r.addEventListener("change", () => { syncKind(); try { localStorage.setItem("vd-kind", kind()); } catch {} })); syncKind();
try { $("purpose").value = localStorage.getItem("vd-purpose") || "앱 조작 도와주기"; } catch { $("purpose").value = "앱 조작 도와주기"; }
$("purpose").addEventListener("input", () => { try { localStorage.setItem("vd-purpose", $("purpose").value); } catch {} });
// 유휴 자동 종료 선택값은 이 브라우저에 기억해 둔다.
if ([...$("minutes").options].some((o) => +o.value === idleMin)) $("minutes").value = String(idleMin);

$("requestForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  $("requestError").textContent = ""; $("requestBtn").disabled = true;
  try {
    const purpose = $("purpose").value.trim(), idle = +$("minutes").value;
    idleMin = idle; saveNum("vd-idle-min", idle);           // 고른 값은 폰으로 보내 유휴 감시 타이머에 쓴다
    if (kind() === "ai_agent") {
      if (!cfg.AGENT_URL) throw new Error("config.js에 AGENT_URL을 넣으면 쓸 수 있습니다");
      await sb.auth.refreshSession();                       // 작업 도중 토큰이 만료되지 않도록 새로 받는다
      run = await agent("/runs", { device_id: deviceId, goal: purpose, max_minutes: MAX_MINUTES });   // 서버 상한까지 요청하고 종료는 유휴 타이머로
      const { data } = await sb.from("control_sessions").select("*").eq("id", run.session_id).single();
      follow(data); pollRun();
    } else {
      const { data, error } = await sb.rpc("request_session", { p_device_id: deviceId, p_purpose: purpose, p_requester_type: "user", p_requester_label: requesterLabel(), p_max_minutes: MAX_MINUTES });
      if (error) throw error;
      run = null; follow(data);
    }
  } catch (err) { $("requestError").textContent = say(err.message); }
  $("requestBtn").disabled = false;
});
function browserName() { const u = navigator.userAgent; return `웹 (${/Edg/.test(u) ? "Edge" : /Whale/.test(u) ? "Whale" : /Chrome/.test(u) ? "Chrome" : /Safari/.test(u) ? "Safari" : /Firefox/.test(u) ? "Firefox" : "브라우저"}, ${/Android|iPhone|iPad/.test(u) ? "모바일" : "PC"})`; }
// 요청자 이름: 주소에 ?who=쿠피 처럼 넘기면(예: AI 비서가 원격 조작을 맡을 때) 그 이름을 기억해 폰 서랍에 "접속 · 쿠피"로 보인다.
let whoName = "";
try { whoName = localStorage.getItem("vd-who") || ""; } catch {}
try {
  const q = new URLSearchParams(location.search).get("who");
  if (q && q.trim()) { whoName = q.trim().slice(0, 30); localStorage.setItem("vd-who", whoName); }
} catch {}
const requesterLabel = () => (whoName ? whoName : browserName());

async function agent(path, body) {
  const { data } = await sb.auth.getSession();
  let r;
  try {
    r = await fetch(cfg.AGENT_URL.replace(/\/$/, "") + path, { method: body ? "POST" : "GET", headers: { authorization: `Bearer ${data.session.access_token}`, ...(body && { "content-type": "application/json" }) }, body: body && JSON.stringify(body) });
  } catch { throw new Error("AI 서버에 연결할 수 없습니다"); }
  const j = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(typeof j.detail === "string" ? j.detail : `AI 서버 오류 (${r.status})`);
  return j;
}

// ------------------------------------------------------------------ 세션 상태 따라가기
function follow(row) {
  session = row; joined = false; paused = false; lastActivityAt = Date.now(); splitWarned = false; maxWarned = false;
  briefHidden = false; if (brief) renderBrief();             // 서버 브리핑을 그대로 두고 세션 브리핑이 오면 갱신한다
  $("feed").replaceChildren(el("li", "muted", "아직 실행한 동작이 없습니다"));
  // 상태는 Postgres Changes 로 받고, 유실에 대비해 폴링도 한다.
  statusChannel = sb.channel(`status-${row.id}`)
    .on("postgres_changes", { event: "UPDATE", schema: "public", table: "control_sessions", filter: `id=eq.${row.id}` }, (p) => apply(p.new))
    .subscribe();
  apply(row);
}
setInterval(async () => {
  if (!session) return;
  tickTime();
  if (session.status === "pending" || Date.now() % 10000 < 1000) {   // 허용 대기는 1초마다 확인(실시간 알림 유실 대비)
    const { data } = await sb.from("control_sessions").select("*").eq("id", session?.id).maybeSingle();
    if (data && data.id === session?.id) apply(data);
  }
}, 1000);

function apply(row) {
  if (!session || row.id !== session.id) return;
  session = row;
  const pending = row.status === "pending", live = row.status === "approved";
  if (!pending && !live) return closeSession(row.end_reason || row.status);
  document.body.dataset.view = live ? "live" : "home";
  $("requestBox").hidden = true; $("waitBox").hidden = !pending; $("liveBox").hidden = !live; $("aiBox").hidden = row.requester_type !== "ai_agent";
  $("waitPurpose").textContent = row.purpose;
  if (live) {
    $("liveTitle").textContent = paused ? "사용자 조작 중" : row.requester_type === "ai_agent" ? "AI가 제어하는 중" : "제어 중";
    $("fDevice").textContent = devices.find((d) => d.id === row.device_id)?.device_name ?? "폰";
    $("fMode").textContent = row.display_mode === "background" ? "백그라운드 화면" : "실제 화면";
    $("fScope").textContent = scope === "left_half" ? "왼쪽 절반만 제어" : "전체 화면";
    if (!channel) join();
  } else stage("폰에서 [허용]을 눌러 주세요");
  tickTime();
}
const mmss = (s) => `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
function tickTime() {
  if (!session) return;
  const left = (t) => Math.max(0, Math.ceil((new Date(t) - Date.now()) / 1000));
  if (session.status === "pending") {
    const s = Math.min(60, left(session.expires_at)); $("countdown").textContent = s;
    if (s === 0 && Date.now() - new Date(session.expires_at) > 5000) closeSession("consent_timeout");
  } else if (session.approved_until) {
    // 활동 기반 세션: 계속 조작하면 유지되고, 마지막 조작에서 유휴 시간이 지나면 폰이 자동 종료한다.
    const max = left(session.approved_until);
    $("fLeftMax").textContent = max > 0 ? `${Math.floor(max / 60)}분 ${String(max % 60).padStart(2, "0")}초` : "0분";
    if (paused) $("fLeft").textContent = "일시정지 중 — 유휴 종료 정지";
    else {
      const idle = idleMin * 60 - Math.floor((Date.now() - lastActivityAt) / 1000);
      $("fLeft").textContent = idle > 60 ? `활동 중 (유휴 종료까지 ${mmss(idle)})` : `유휴 종료 대기: ${mmss(Math.max(0, idle))}`;
    }
    if (max > 0 && max <= 300 && !maxWarned) { maxWarned = true; toast("서버 최대 유지 시간이 5분 남았습니다. 계속하려면 새로 요청해 주세요"); }
  }
}

async function endSession() {
  if (!session) return;
  const id = session.id;
  if (joined) send("cmd", { id: crypto.randomUUID(), source: "user", action: "stop" });   // 폰이 즉시 끊게 한다
  const { error } = await sb.rpc("end_session", { p_session_id: id });                    // 폰이 못 받아도 서버 상태로 끊긴다
  if (error) return toast(error.message);
  if (session?.id === id) closeSession("ended_by_requester");
}
$("cancelBtn").onclick = endSession; $("endBtn").onclick = endSession;

function closeSession(reason) {
  const wasAi = session?.requester_type === "ai_agent";
  closePeer();
  if (channel) sb.removeChannel(channel); if (statusChannel) sb.removeChannel(statusChannel);
  channel = statusChannel = session = null; joined = false; waiting.clear();
  scope = "full"; helpText = ""; paused = false; splitWarned = false; maxWarned = false;
  document.body.dataset.view = me ? "home" : "login";
  $("requestBox").hidden = false;
  $("waitBox").hidden = $("liveBox").hidden = $("controls").hidden = $("quickBox").hidden = true;
  clearTree();
  $("aiBox").hidden = !wasAi;
  $("badge").hidden = true; $("helpPanel").hidden = false; $("resumeBtn").hidden = true;
  $("screen").classList.remove("live", "paused");
  $("canvas").getContext("2d").clearRect(0, 0, $("canvas").width, $("canvas").height);      // 끝난 뒤 화면을 남기지 않는다
  hasFrame = false;
  stage("세션이 끝났습니다"); toast(reason);
  loadHistory(); loadDevices(); loadBrief();
  if (me) $("requestBtn").focus();                          // 목적·기기가 남아 있어 바로 다시 요청할 수 있다
}
function stage(m) { $("stageMsg").hidden = !m; if (m) $("stageMsg").textContent = m; }

// ------------------------------------------------------------------ 실시간 채널
function join() {
  stage("폰 화면을 불러오는 중");
  channel = sb.channel(`session:${session.id}`, { config: { private: true, broadcast: { self: false, ack: false } } });
  channel.on("broadcast", { event: "*" }, ({ event, payload }) => ({ frame: onFrame, state: onState, ack: onAck, action: onAction, signal: onSignal, notification_brief: onNotificationBrief })[event]?.(payload))
    .subscribe((status, err) => {
      if (status === "SUBSCRIBED") {
        joined = true;
        hello();
        if (session.requester_type === "user") { $("controls").hidden = false; $("quickBox").hidden = false; }
      } else if (status === "CHANNEL_ERROR") { console.warn(err); stage("채널에 들어가지 못했습니다. 다시 시도하는 중"); }
    });
}
// Broadcast 는 이전 메시지를 보관하지 않는다. 폰이 채널에 들어와 응답할 때까지 인사를 반복한다.
let greeted = false;
async function hello() {
  greeted = false;
  for (let i = 0; i < 60 && joined && !greeted; i++) { send("cmd", { id: crypto.randomUUID(), source: "user", action: "refresh" }); await new Promise((r) => setTimeout(r, 250)); }
  if (joined && !greeted) stage("폰이 응답하지 않습니다");
}
const send = (event, payload) => channel?.send({ type: "broadcast", event, payload });

function command(action, args = {}, quiet = false) {
  if (!joined) return Promise.resolve(null);
  const id = crypto.randomUUID();
  lastActivityAt = Date.now();                              // 조작을 보낼 때마다 유휴 타이머를 처음부터 다시
  send("cmd", { id, source: "user", action, ...args });
  const limit = action === "batch" ? 15000 + (args.steps?.length ?? 0) * 4000 : 14000;
  return new Promise((res) => {
    const t = setTimeout(() => { waiting.delete(id); if (!quiet) toast("폰이 응답하지 않습니다"); res(null); }, limit);
    waiting.set(id, (a) => { clearTimeout(t); if (!a.ok && !quiet) toast(a.error);
      if (a.ok && !["ui_tree", "batch", "list_apps", "refresh", "idle_timeout", "get_notifications", "clear_notifications", "screenshot"].includes(action)) scheduleTree();
      res(a); });
  });
}
// 여러 동작을 한 번에 보낸다(왕복 1회). steps: [{action:"tap_text",target:"검색"},...]
function commandBatch(steps, observe = true) { return command("batch", { steps, observe }); }   // 기본으로 바뀐 화면 목록까지 한 번에 받는다
function onAck(a) { if (a.ok) lastActivityAt = Date.now(); waiting.get(a.id)?.(a); waiting.delete(a.id); }

function setSize(w, h) {
  if (!w || !h) return;
  frame = { w, h };
  $("screen").style.aspectRatio = `${w} / ${h}`; $("screen").style.setProperty("--ratio", w / h);
}
function onState(s) {
  if (s.state === "ended") return closeSession(s.reason);
  setSize(s.w, s.h);
  if (s.app && (s.app !== phoneApp || Number(s.vc || 0) !== phoneVc)) { phoneApp = s.app; phoneVc = Number(s.vc) || 0; renderVersion(); }
  const wasPaused = paused; paused = s.state === "paused";
  if (wasPaused && !paused) lastActivityAt = Date.now();     // 폰에서 '다 했어'로 재개하면 유휴 타이머도 새로 시작된다
  scope = s.scope === "left_half" ? "left_half" : "full";
  helpText = (s.help || "").trim();
  const userSession = session?.requester_type === "user";
  $("screen").classList.toggle("live", !paused); $("screen").classList.toggle("paused", paused);
  $("fTransport").textContent = s.transport === "webrtc" ? "WebRTC" : "이미지 전송";
  $("fScope").textContent = scope === "left_half" ? "왼쪽 절반만 제어" : "전체 화면";
  // 제어 중 / 사용자 조작 중 상태 표시와 도움 요청·재개 버튼
  $("turn").classList.toggle("paused", paused); $("turn").classList.toggle("running", !paused);
  $("turnState").textContent = paused ? "사용자 조작 중" : "제어 중";
  $("helpPanel").hidden = paused || !userSession;
  $("resumeBtn").hidden = !paused || !userSession;
  const badge = $("badge");
  badge.hidden = false; badge.classList.toggle("paused", paused);
  badge.textContent = paused ? (helpText ? `사용자 조작 중 — ${helpText}` : "사용자 조작 중 — 완료되면 다시 이어서 진행") : "제어 중";
  // 세션 시작 시 자동 화면 분할 결과(폰이 state.split 으로 알려 준다)
  $("fSplit").textContent = ({ on: "분할 화면", entering: "분할 화면으로 전환 중…", checking: "확인 중…", failed: "자동 분할 실패 — 폰에서 직접 분할", off: "분할 안 함" }[s.split] ?? "—");
  if (s.split === "failed" && !splitWarned) { splitWarned = true; toast("폰에서 자동 화면 분할을 하지 못했습니다. 최근 앱 → 앱 아이콘 → 분할 화면으로 직접 나눠 주세요"); }
  const elsewhere = s.transport === "webrtc" && s.viewer !== viewer;
  $("video").hidden = s.transport !== "webrtc" || elsewhere;
  if (session) apply(session);
  if (paused) stage(helpText ? `사용자 조작 중 — ${helpText}` : "사용자 조작 중 — 완료되면 다시 이어서 진행");
  else if (elsewhere) stage("다른 창에서 이 세션을 보고 있습니다. 여기서 보려면 새로고침하세요");
  else if (/일시정지|사용자 조작 중|다른 창/.test($("stageMsg").textContent)) stage("");
  if (!greeted) {
    greeted = true; startPeer();
    command("idle_timeout", { minutes: idleMin }, true);    // 폰의 유휴 자동 종료 시간을 선택값에 맞춘다
    if (session?.requester_type === "user") {
      command("list_apps", {}, true).then((a) => a?.ok && $("apps").replaceChildren(...a.result.map((x) => { const o = el("option"); o.value = x.label; return o; })));
      refreshTree(true);                                    // 영상보다 먼저 번호 목록으로 조작할 수 있게
      if (matchMedia("(pointer: fine)").matches) $("tapText").focus();
    }
  } else if (wasPaused && !paused && session?.requester_type === "user") refreshTree(true);
}
let lastSeq = 0;
function onFrame(f) {
  const img = new Image();
  img.onload = () => {
    if (!session || paused || f.seq < lastSeq && lastSeq - f.seq < 50) return;     // 순서가 뒤바뀐 프레임은 버린다
    lastSeq = f.seq;
    const c = $("canvas");
    if (c.width !== f.w || c.height !== f.h) { c.width = f.w; c.height = f.h; setSize(f.w, f.h); }
    // 폰은 저해상도(기본 360px 폭 WebP, 변경 시 1장)로 보내고 w/h 는 좌표 기준(720 등)이다 → 화면 크기에 맞춰 늘려 그린다.
    c.getContext("2d").drawImage(img, 0, 0, c.width, c.height);
    stage(""); hasFrame = true;
  };
  img.src = `data:image/${f.fmt === "webp" ? "webp" : "jpeg"};base64,${f.jpeg}`;
}
// 고화질 1장(원본 폭·품질 70)을 받아 캔버스에 그린다. 좌표 기준(frame.w/h)은 그대로 두어 클릭 좌표가 어긋나지 않는다.
function drawHiRes(r) {
  return new Promise((res) => {
    const img = new Image();
    img.onload = () => {
      const c = $("canvas");
      if (c.width !== r.w || c.height !== r.h) { c.width = r.w; c.height = r.h; setSize(r.w, r.h); }
      c.getContext("2d").drawImage(img, 0, 0, c.width, c.height);
      hasFrame = true; res(true);
    };
    img.onerror = () => res(false);
    img.src = `data:image/${r.fmt === "webp" ? "webp" : "jpeg"};base64,${r.jpeg}`;
  });
}
async function hqFrame(showToast = true) {
  if (!joined || paused || !session || session.status !== "approved") { if (showToast) toast("연결된 동안에만 고화질 화면을 볼 수 있습니다"); return false; }
  const btn = $("hqBtn"); if (btn) btn.disabled = true;
  const a = await command("screenshot", {}, true);
  if (btn) btn.disabled = false;
  if (!a?.ok || !a.result?.jpeg) { if (showToast) toast(a?.error ? say(a.error) : "고화질 화면을 받지 못했습니다"); return false; }
  const ok = await drawHiRes(a.result);
  if (ok && showToast) toast("고화질 1장을 표시했습니다 · 다음 화면 변화 때 저용량 화면으로 돌아갑니다");
  return ok;
}
// ------------------------------------------------------------------ 폰 알림 브리핑 (로그인만으로, 화면 공유 없이)
// 폰이 브리핑을 서버(device_notifications)에 올려 두고, 웹은 본인 계정 것만 읽는다.
// 세션 중에는 폰이 세션 채널로도 notification_brief 를 보내 같은 패널을 갱신한다.
let brief = null, briefHidden = false, briefChannel = null;
async function loadBrief() {
  if (!me || !deviceId) return;
  const { data, error } = await sb.from("device_notifications").select("brief,updated_at").eq("device_id", deviceId).maybeSingle();
  if (error || !data?.brief) return;                        // 아직 동기화 전이면 패널을 띄우지 않는다
  brief = { ...data.brief, syncedAt: data.updated_at }; briefHidden = false; renderBrief();
}
function subscribeBrief() {
  if (briefChannel) return;
  briefChannel = sb.channel("device-notifications")
    .on("postgres_changes", { event: "*", schema: "public", table: "device_notifications" },
      (p) => { if (p.new?.device_id === deviceId && p.new.brief) { brief = { ...p.new.brief, syncedAt: p.new.updated_at }; briefHidden = false; renderBrief(); } })
    .subscribe();
}
function hideBrief() { brief = null; briefHidden = false; $("briefPanel").hidden = true; $("briefPanel").classList.remove("has-high"); }
function onNotificationBrief(b) {
  if (!b || typeof b !== "object" || !Array.isArray(b.items)) return;
  brief = b; briefHidden = false;
  renderBrief();
}
function fmtBriefTime(ms) {
  const d = new Date(ms), now = new Date();
  const hm = d.toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit" });
  if (d.toDateString() === now.toDateString()) return hm;
  const day = d.getFullYear() === now.getFullYear() ? `${d.getMonth() + 1}월 ${d.getDate()}일` : `${d.getFullYear()}. ${d.getMonth() + 1}. ${d.getDate()}.`;
  return `${day} ${hm}`;
}
function briefItem(n, high) {
  const li = el("li", "brief-item" + (high ? " high" : ""));
  const top = el("div", "brief-top");
  if (n.reason) top.append(el("span", "tag", n.reason));
  top.append(el("span", "brief-app", n.app || n.pkg || ""));
  top.append(el("time", "brief-time", fmtBriefTime(n.at)));
  li.append(top);
  if (n.title) li.append(el("strong", "brief-title", n.title));
  if (n.text) li.append(el("p", "brief-text", n.text));
  return li;
}
function renderBrief() {
  if (!brief) return;
  const p = $("briefPanel"), items = brief.items;
  const high = items.filter((n) => n.importance === "high"), normal = items.filter((n) => n.importance !== "high");
  const total = Number.isFinite(brief.total) ? brief.total : items.length, highTotal = Number.isFinite(brief.high) ? brief.high : high.length;
  $("briefCounts").textContent = `미읽음 ${total}건 · 중요 ${highTotal}건`;
  p.classList.toggle("has-high", highTotal > 0);
  $("briefHigh").hidden = !high.length;
  $("briefHighCount").textContent = `${high.length}건`;
  $("briefHighList").replaceChildren(...high.map((n) => briefItem(n, true)));
  $("briefNormal").hidden = !normal.length;
  $("briefNormalSummary").textContent = `그 밖의 미읽은 알림 ${normal.length}건`;
  $("briefNormalList").replaceChildren(...normal.map((n) => briefItem(n, false)));
  $("briefEmpty").hidden = items.length > 0;
  const notes = [];
  if (brief.permission === false) notes.push("폰의 알림 접근 권한이 꺼져 있습니다");
  if (brief.monitoring === false) notes.push("폰에서 알림 모니터링이 일시정지되어 있습니다");
  if (items.length < total) notes.push(`최근 ${items.length}건만 표시`);
  notes.push(`기준 ${new Date(brief.at || Date.now()).toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit", second: "2-digit" })}`);
  if (brief.syncedAt && !joined) notes.push("화면 공유 없이 서버 동기화본");
  $("briefState").textContent = notes.join(" · ");
  p.hidden = briefHidden;
}
$("briefClose").onclick = () => { briefHidden = true; $("briefPanel").hidden = true; };
$("briefRefresh").onclick = async () => {
  if (!joined) { $("briefRefresh").disabled = true; await loadBrief(); $("briefRefresh").disabled = false; return; }
  $("briefRefresh").disabled = true;
  const a = await command("get_notifications", {}, true);
  $("briefRefresh").disabled = false;
  if (a?.ok && a.result) onNotificationBrief(a.result);
  else if (!a) toast("폰이 응답하지 않습니다");
};
$("briefClear").onclick = async () => {
  if (!joined) return toast("비우기는 화면 공유 세션에서만 됩니다. 보기는 로그인만으로 됩니다");
  $("briefClear").disabled = true;
  const a = await command("clear_notifications", {}, true);
  $("briefClear").disabled = false;
  if (a?.ok) { onNotificationBrief({ ...(brief || {}), total: 0, high: 0, normal: 0, items: [], at: Date.now() }); toast("폰의 알림 기록을 비웠습니다"); }
  else if (a && !a.ok) toast(a.error || "비우지 못했습니다");
};

function onAction(a) {
  rippleAction(a.text);
  $("feed").querySelector(".muted")?.remove();
  const li = el("li"); li.append(el("b", "", a.source === "ai" ? "AI" : "웹"), document.createTextNode(a.text));
  $("feed").prepend(li); while ($("feed").children.length > 100) $("feed").lastChild.remove();
}

// ------------------------------------------------------------------ WebRTC (붙으면 영상으로 전환, 안 되면 이미지 전송 유지)
function startPeer() { if ("RTCPeerConnection" in window) send("signal", { from: "web", viewer, kind: "want" }); }
function closePeer() { pc?.close(); pc = null; pendingIce = []; $("video").srcObject = null; $("video").hidden = true; }
async function onSignal(s) {
  if (s.from !== "phone" || s.to !== viewer) return;
  try {
    if (s.kind === "offer") {
      closePeer();
      const p = (pc = new RTCPeerConnection({ iceServers: cfg.ICE_SERVERS }));
      p.ontrack = (e) => { $("video").srcObject = new MediaStream([e.track]); $("video").onplaying = () => stage(""); };
      p.onicecandidate = (e) => e.candidate && send("signal", { from: "web", viewer, kind: "ice", mid: e.candidate.sdpMid, line: e.candidate.sdpMLineIndex, candidate: e.candidate.candidate });
      await p.setRemoteDescription({ type: "offer", sdp: s.sdp });
      for (const c of pendingIce.splice(0)) await p.addIceCandidate(c);
      await p.setLocalDescription(await p.createAnswer());
      send("signal", { from: "web", viewer, kind: "answer", sdp: p.localDescription.sdp });
    } else if (s.kind === "ice") {
      const c = { candidate: s.candidate, sdpMid: s.mid, sdpMLineIndex: s.line };
      if (pc?.remoteDescription) await pc.addIceCandidate(c); else pendingIce.push(c);
    }
  } catch (e) { console.warn("WebRTC", e); closePeer(); }
}

// ------------------------------------------------------------------ 조작
let down = null;
const point = (e) => { const r = $("screen").getBoundingClientRect(); return { x: Math.round(((e.clientX - r.left) / r.width) * frame.w), y: Math.round(((e.clientY - r.top) / r.height) * frame.h), px: e.clientX - r.left, py: e.clientY - r.top }; };
const canTouch = () => joined && !paused && session?.requester_type === "user";
$("screen").addEventListener("pointerdown", (e) => { if (!canTouch() || e.button) return; $("screen").setPointerCapture(e.pointerId); down = { ...point(e), t: performance.now() }; });
$("screen").addEventListener("pointercancel", () => (down = null));
$("screen").addEventListener("pointerup", (e) => {
  if (!down) return;
  const a = down, b = point(e), ms = performance.now() - a.t; down = null;
  mark(b.px, b.py);
  if (Math.hypot(b.px - a.px, b.py - a.py) > 10) {
    // 가로로 끌었을 때는 느린 드래그(뷰페이저·가로 스크롤이 안 넘어감)를 피하도록 상한을 600ms 로 둔다.
    const cap = Math.abs(b.px - a.px) > Math.abs(b.py - a.py) ? 600 : 1500;
    command("swipe", { x: a.x, y: a.y, x2: b.x, y2: b.y, duration: Math.round(Math.min(Math.max(ms, 80), cap)) });
  }
  else command(ms > 500 ? "long_press" : "tap", { x: a.x, y: a.y });
});
function mark(x, y) { const t = $("touch"); t.style.left = `${x}px`; t.style.top = `${y}px`; t.classList.remove("go"); void t.offsetWidth; t.classList.add("go"); }
// 폰에서 실제로 실행된 좌표 동작(화면 탭·스와이프 버튼·AI 포함)을 캔버스 위에 얇은 청록색 리플로 잠깐 보여 준다.
function markFrame(fx, fy) {
  const r = $("screen").getBoundingClientRect();
  if (!r.width || !r.height || !frame.w || !frame.h) return;
  mark((fx / frame.w) * r.width, (fy / frame.h) * r.height);
}
function rippleAction(text) {
  const swipe = /^swipe\((\d+),\s*(\d+)\s*→\s*(\d+),\s*(\d+)\)/.exec(text || "");
  if (swipe) { markFrame(+swipe[1], +swipe[2]); setTimeout(() => markFrame(+swipe[3], +swipe[4]), 120); return; }
  const tap = /^(?:tap|long_press)\((\d+),\s*(\d+)\)/.exec(text || "");
  if (tap) markFrame(+tap[1], +tap[2]);
}
document.querySelectorAll("[data-key]").forEach((b) => (b.onclick = () => command(b.dataset.key)));
// 스와이프 버튼: 화면 크기 대비 비율 좌표 [시작x, 시작y, 끝x, 끝y].
// 세로: 아래 내용 보기는 손가락을 아래→위로, 위 내용 보기는 위→아래로 쓴다.
// 가로: 선택한 높이(상단·중앙·하단)에서 화면 폭 84%를 280ms 로 크게 빨리 쓸어 뷰페이저·가로 스크롤이 확실히 넘어가게 한다.
const SWIPE_V = {
  up: [0.5, 0.30, 0.5, 0.72],      // ▲ 위: 위 내용 보기 (위→아래)
  down: [0.5, 0.72, 0.5, 0.30],    // ▼ 아래: 아래 내용 보기 (아래→위)
};
const BAND_Y = { top: 0.26, mid: 0.50, low: 0.74 };            // 가로 스와이프 높이: 상단(탭·이름줄) / 중앙 / 하단
const H_SWIPE = { x: 0.92, x2: 0.08, duration: 280 };
let swipeBand = "mid";
try { if (BAND_Y[localStorage.getItem("vd-swipe-band")]) swipeBand = localStorage.getItem("vd-swipe-band"); } catch {}
document.querySelectorAll("[name=swipeBand]").forEach((r) => {
  r.checked = r.value === swipeBand;
  r.addEventListener("change", () => { if (r.checked) { swipeBand = r.value; try { localStorage.setItem("vd-swipe-band", swipeBand); } catch {} } });
});
function swipeSpec(key) {
  const v = SWIPE_V[key];
  if (v) return { x: v[0], y: v[1], x2: v[2], y2: v[3], duration: 300 };
  const y = BAND_Y[swipeBand] ?? 0.50;
  return key === "left"
    ? { x: H_SWIPE.x2, y, x2: H_SWIPE.x, y2: y, duration: H_SWIPE.duration }   // ◀ 좌: 왼쪽 항목 보기 (왼→오)
    : { x: H_SWIPE.x, y, x2: H_SWIPE.x2, y2: y, duration: H_SWIPE.duration };  // ▶ 우: 오른쪽 항목 보기 (오→왼)
}
document.querySelectorAll("[data-swipe]").forEach((b) => (b.onclick = () => {
  if (!canTouch()) return;
  const p = swipeSpec(b.dataset.swipe);
  command("swipe", { x: Math.round(p.x * frame.w), y: Math.round(p.y * frame.h), x2: Math.round(p.x2 * frame.w), y2: Math.round(p.y2 * frame.h), duration: p.duration });
}));
$("textForm").addEventListener("submit", async (e) => { e.preventDefault(); const text = $("text").value; if (text && (await command("paste_text", { text, append: true }))?.ok) $("text").value = ""; });
$("appForm").addEventListener("submit", async (e) => { e.preventDefault(); const target = $("app").value.trim(); if (target && (await command("launch_app", { target }))?.ok) $("app").value = ""; });

// ------------------------------------------------------------------ 사용자·비서 협조 (도움 요청 → 사용자 조작 → 재개)
$("helpBtn").onclick = async () => {
  if (!joined || paused) return;
  const note = $("helpNote").value.trim();
  $("helpBtn").disabled = true;
  const a = await command("help", { note: note || "폰에서 직접 도와주세요" });
  $("helpBtn").disabled = false;
  if (a?.ok) { $("helpNote").value = ""; toast("폰 사용자에게 도움을 요청했습니다. 끝나면 폰에서 '다 했어'를 누르거나 여기서 이어서 제어하세요"); }
};
$("resumeBtn").onclick = async () => {
  if (!joined) return;
  $("resumeBtn").disabled = true;
  const a = await command("resume", {});
  $("resumeBtn").disabled = false;
  if (a?.ok) toast("이어서 제어를 시작했습니다");
};

// ------------------------------------------------------------------ AI 작업 진행
let runTimer;
async function pollRun() {
  clearTimeout(runTimer);
  if (!run) return;
  const id = run.id;
  try { const r = await agent(`/runs/${id}`); if (run?.id !== id) return; run = r; } catch (e) { console.warn(e); }
  $("aiGoal").textContent = run.goal;
  $("aiSteps").replaceChildren(...run.steps.map((s) => el("li", s.kind, s.text)));
  $("aiSteps").scrollTop = 1e6;
  const over = ["done", "failed", "stopped"].includes(run.state);
  $("aiStop").hidden = over; $("aiSummary").hidden = !over;
  $("aiSummary").textContent = ({ done: "완료: ", failed: "마치지 못함: ", stopped: "중지됨: " }[run.state] ?? "") + run.summary;
  if (!over) runTimer = setTimeout(pollRun, 1500);
}
$("aiStop").onclick = async () => { if (!run) return; $("aiStop").disabled = true; try { run = await agent(`/runs/${run.id}/stop`, {}); await pollRun(); } catch (e) { toast(e.message); } $("aiStop").disabled = false; };

// ------------------------------------------------------------------ 지난 세션
const STATUS = { denied: "거절됨", expired: "만료됨", cancelled: "취소함", ended: "종료됨" };
async function loadHistory() {
  const { data } = await sb.from("control_sessions").select("*").in("status", Object.keys(STATUS)).order("requested_at", { ascending: false }).limit(10);
  $("history").replaceChildren(...(data ?? []).map((s) => {
    const d = el("details"), sum = el("summary", "", s.purpose);
    sum.append(el("small", "", `${new Date(s.requested_at).toLocaleString("ko-KR", { month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit" })} · ${s.requester_type === "ai_agent" ? "AI" : "직접"} · ${END[s.end_reason] ?? STATUS[s.status]}`));
    d.append(sum);
    d.addEventListener("toggle", async () => {
      if (!d.open || d.querySelector("ol")) return;
      const { data: logs } = await sb.from("control_logs").select("*").eq("session_id", s.id).order("id", { ascending: true }).limit(200);
      const ol = el("ol"); ol.append(...(logs ?? []).map((l) => el("li", "", `${l.source === "ai" ? "AI " : ""}${l.detail ?? l.action}${l.ok ? "" : ` → 실패(${say(l.error)})`}`)));
      if (!logs?.length) ol.append(el("li", "", "실행한 동작 없음"));
      d.append(ol);
    });
    return d;
  }));
  if (!data?.length) $("history").append(el("p", "muted", "아직 없습니다"));
}


// ------------------------------------------------------------------ 실시간 업데이트 정보 (version.json)
// 웹에 올려 둔 version.json 을 주기적(5분)·수동으로 다시 읽어 최신 앱 버전과 변경 사항을 보여 준다.
// 서비스 워커가 같은 URL 을 캐시하지 않도록 매번 다른 t= 를 붙이고 no-store 로 받는다.
function cmpVer(a, b) {
  const pa = String(a || "").split(".").map(Number), pb = String(b || "").split(".").map(Number);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) { const d = (pa[i] || 0) - (pb[i] || 0); if (d) return d; }
  return 0;
}
function setPill(node, text, cls) { node.textContent = text; node.className = "pill" + (cls ? " " + cls : ""); }
async function loadVersion(manual = false) {
  if (versionChecking) return;
  versionChecking = true;
  if (manual) { $("uRefresh").disabled = true; renderVersion(); }
  try {
    const r = await fetch(`version.json?t=${Date.now()}`, { cache: "no-store" });
    if (!r.ok) throw new Error(`서버 응답 ${r.status}`);
    const v = await r.json();
    if (!v || typeof v !== "object" || !v.versionName) throw new Error("형식이 올바르지 않습니다");
    latestApp = v; versionError = ""; lastVersionAt = Date.now();
  } catch (e) {
    versionError = (e && e.message) || "확인하지 못했습니다";
  }
  versionChecking = false;
  $("uRefresh").disabled = false;
  renderVersion();
}
function renderVersion() {
  const v = latestApp;
  const phoneNewer = !!(v && phoneApp && cmpVer(phoneApp, v.versionName) < 0);
  const pill = $("updPill");
  if (versionChecking && !v) setPill(pill, "업데이트 확인 중…", "");
  else if (v) {
    if (phoneNewer) setPill(pill, `새 버전 v${v.versionName} 있음`, "new");
    else if (phoneApp) setPill(pill, `앱 최신 v${phoneApp}`, "");
    else setPill(pill, `최신 앱 v${v.versionName}`, "");
  } else if (versionError) setPill(pill, "업데이트 확인 실패", "err");
  else setPill(pill, "업데이트 확인 중…", "");

  $("uWeb").textContent = WEB_VERSION;
  $("uPhone").textContent = phoneApp ? `v${phoneApp}` : "연결 시 표시";
  $("uPhone").style.color = phoneNewer ? "var(--warn)" : "";
  $("uLatest").textContent = v ? `v${v.versionName}` : (versionError ? "—" : "확인 중…");
  $("uDate").textContent = v
    ? [v.releasedAt ? `공개일 ${v.releasedAt}` : "", lastVersionAt ? `확인 ${new Date(lastVersionAt).toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit" })}` : ""].filter(Boolean).join(" · ")
    : "";
  const badge = $("updBadge");
  if (versionChecking) setPill(badge, "확인 중…", "");
  else if (versionError && !v) setPill(badge, "확인 실패", "err");
  else if (phoneNewer) setPill(badge, `새 버전 v${v.versionName}`, "new");
  else if (v) setPill(badge, "최신", "");
  else setPill(badge, "—", "");

  const notes = v && Array.isArray(v.notes) ? v.notes : [];
  $("uNotes").replaceChildren(...notes.map((n) => el("li", "", String(n))));
  const apk = $("uApk");
  if (v && v.apkUrl && /^https:\/\//.test(v.apkUrl)) { apk.href = v.apkUrl; apk.hidden = false; } else { apk.hidden = true; }
  $("uError").textContent = versionError ? `업데이트 정보를 불러오지 못했습니다: ${versionError}` : "";
}
$("uRefresh").onclick = () => loadVersion(true);
loadVersion();
setInterval(() => { if (!document.hidden) loadVersion(); }, 5 * 60 * 1000);
document.addEventListener("visibilitychange", () => { if (!document.hidden && Date.now() - lastVersionAt > 5 * 60 * 1000) loadVersion(); });


// ------------------------------------------------------------------ 빠른 조작 (번호 목록 · 글자 탭 · 묶음 명령)
// 화면 영상을 보며 좌표를 찍는 대신, 폰이 보낸 번호 목록(ui_tree flat)을 눌러 바로 조작한다.
// 누른 뒤에는 batch observe 로 바뀐 목록까지 같은 응답에 받아 별도 조회 왕복이 없다.
let treeItems = [], treeBusy = false, treeTimer = null, treeSeq = 0, treePending = false, treeSig = "", shownItems = [], selIdx = 0, lastLabelsSig = "";
const FLAG = { c: "누름", e: "입력", s: "스크롤", k: "체크됨", x: "선택됨", o: "포커스" };
const itemLabel = (it) => (it.t || it.d || "").trim();
const actionable = (it) => /[ces]/.test(it.f || "");
// 메뉴로 자주 찾는 글자는 위로 올린다. 화면 순서대로 250개를 훑는 시간을 줄이기 위해서다.
const HOT = ["전체메뉴","마이쿠팡","구매평","리뷰","검색","홈","메뉴","장바구니","저장","완료","확인","다음","설정","마이","주문","배송","알림","닫기","취소","뒤로"];
let useCount = {}; try { useCount = JSON.parse(localStorage.getItem("vd-use-count") || "{}"); } catch {}
function bumpUse(label) { if (!label) return; useCount[label] = (useCount[label] || 0) + 1;
  const keys = Object.keys(useCount); if (keys.length > 80) delete useCount[keys.sort((a,b)=>useCount[a]-useCount[b])[0]];
  try { localStorage.setItem("vd-use-count", JSON.stringify(useCount)); } catch {} }
function score(it) {
  const label = itemLabel(it); let v = 0;
  if (/c/.test(it.f || "")) v += 100; if (/e/.test(it.f || "")) v += 90; if (/s/.test(it.f || "")) v += 20;
  if (label) v += 30; if (label.length && label.length <= 12) v += 15; if (label.length > 40) v -= 25;
  HOT.forEach((h, i) => { if (label.includes(h)) v += 60 - i; });
  v += Math.min(80, (useCount[label] || 0) * 20);
  return v;
}
function clearTree() { treeItems = []; shownItems = []; treeSig = ""; treeSeq++; clearTimeout(treeTimer); $("treeList").replaceChildren(); $("quickChips").replaceChildren(); $("screenTexts").replaceChildren(); $("quickMsg").textContent = ""; $("quickState").textContent = "화면 목록을 불러오는 중"; }
// 고정 600ms 대기는 체감을 늦춘다. 화면 전환 직후 한 번, 안 바뀌었으면 짧게 한 번 더 본다.
function scheduleTree(ms = 120) { if (!$("treeAuto").checked || !joined || paused) return; clearTimeout(treeTimer); treeTimer = setTimeout(() => refreshTree(true), ms); }
async function refreshTree(quiet = false) {
  if (!joined || paused || session?.requester_type !== "user") return;
  if (treeBusy) { treePending = true; return; }            // 버리지 않고 끝나면 한 번 더 읽는다
  treeBusy = true; const seq = ++treeSeq;
  if (!quiet) $("quickState").textContent = "목록 불러오는 중…";
  const a = await command("ui_tree", { flat: true, dedupe: true }, true);
  treeBusy = false;
  // dedupe: 폰이 "이전과 같다(same)"고 답하면 지금 목록을 그대로 둔다(전송량 절약).
  if (seq === treeSeq && joined && a?.ok && a.result) { if (!a.result.same) renderTree(a.result); }
  else if (!quiet && seq === treeSeq) $("quickState").textContent = "목록을 받지 못했습니다";
  if (treePending) { treePending = false; refreshTree(true); }
}
function renderTree(tree) {
  const raw = Array.isArray(tree?.items) ? tree.items : [];
  // 같은 글자·같은 종류는 한 번만 보여 준다(개수는 배지로). 찾는 눈의 이동을 줄인다.
  const byKey = new Map();
  for (const it of raw) {
    const label = itemLabel(it); if (!label && !actionable(it)) continue;
    const key = label + "|" + (it.f || "");
    const prev = byKey.get(key);
    if (prev) prev._n++; else byKey.set(key, { ...it, _n: 1, _q: label.toLowerCase(), _s: score(it) });
  }
  treeItems = [...byKey.values()].sort((a, b) => b._s - a._s || (a.i ?? 0) - (b.i ?? 0));
  treeSig = treeItems.map((it) => itemLabel(it)).join("|");
  if (tree?.w && tree?.h) setSize(tree.w, tree.h);
  const labels = treeItems.map(itemLabel).filter(Boolean);
  const sig = labels.join("|");
  if (sig !== lastLabelsSig) { lastLabelsSig = sig;
    $("screenTexts").replaceChildren(...labels.slice(0, 80).map((x) => { const o = el("option"); o.value = x; return o; })); }
  const act = treeItems.filter(actionable).length;
  $("quickState").textContent = `누를 수 있는 항목 ${act}개 · 전체 ${treeItems.length}개${tree?.truncated ? " (일부만)" : ""}`;
  drawTree(); drawChips();
}
function drawChips() {
  const top = treeItems.filter((it) => actionable(it) && itemLabel(it)).slice(0, 8);
  $("quickChips").replaceChildren(...top.map((it) => {
    const b = el("button", "", itemLabel(it)); b.type = "button";
    b.onclick = () => tapItem(it); return b;
  }));
}
function drawTree() {
  const q = $("tapText").value.trim().toLowerCase();
  const only = $("treeActionOnly").checked;
  let shown = treeItems.filter((it) => (!only || actionable(it)) && (!q || it._q.includes(q)));
  if (q) shown = [...shown].sort((a, b) => (b._q.startsWith(q) - a._q.startsWith(q)) || b._s - a._s);
  shownItems = shown.slice(0, 60);                          // DOM 은 60개까지만. 나머지는 검색으로 좁힌다
  selIdx = Math.min(selIdx, Math.max(0, shownItems.length - 1));
  const frag = document.createDocumentFragment();
  shownItems.forEach((it, idx) => {
    const label = itemLabel(it) || "(글자 없음)";
    const flags = [...(it.f || "")].map((f) => FLAG[f]).filter(Boolean).join("·");
    const b = el("button", "tree-item" + (idx === selIdx ? " sel" : "")); b.type = "button"; b.setAttribute("role", "listitem");
    b.append(el("span", "tree-no", String(it.i ?? "")), el("span", "tree-label", label + (it._n > 1 ? ` ×${it._n}` : "")));
    if (idx < 9) b.append(el("span", "tree-key", `Alt+${idx + 1}`));
    if (flags) b.append(el("small", "", flags));
    b.title = `${label} 누르기`;
    b.onclick = () => tapItem(it);
    frag.append(b);
  });
  $("treeList").replaceChildren(frag);
  if (!shownItems.length) $("treeList").append(el("p", "muted small", treeItems.length ? "찾는 항목이 없습니다. ‘누를 수 있는 것만’을 끄거나 글자를 줄여 보세요" : "표시할 항목이 없습니다. 목록 새로고침을 눌러 보세요"));
  else if (shown.length > shownItems.length) $("treeList").append(el("p", "muted small", `상위 ${shownItems.length}개만 표시 · 전체 ${shown.length}개는 위 칸에 치면 바로 좁혀집니다`));
}
function tapItem(it) {
  const label = itemLabel(it); bumpUse(label);
  return quickBatch([{ action: "tap", x: it.x, y: it.y }], `${label || it.i + "번"} 누르기`);
}
let drawQueued = false;
$("tapText").addEventListener("input", () => { selIdx = 0;
  if (drawQueued) return; drawQueued = true;
  requestAnimationFrame(() => { drawQueued = false; drawTree(); }); });   // 치는 즉시 목록이 좁혀진다
$("tapText").addEventListener("keydown", (e) => {
  if (e.key === "ArrowDown" || e.key === "ArrowUp") { e.preventDefault();
    selIdx = Math.max(0, Math.min(shownItems.length - 1, selIdx + (e.key === "ArrowDown" ? 1 : -1))); drawTree();
    $("treeList").children[selIdx]?.scrollIntoView({ block: "nearest" }); }
});
$("treeActionOnly").addEventListener("change", drawTree);
$("treeBtn").onclick = () => refreshTree();
$("treeAuto").addEventListener("change", () => { if ($("treeAuto").checked) refreshTree(true); });
async function quickBatch(steps, what) {
  if (!canTouch()) return toast("연결된 동안에만 조작할 수 있습니다");
  const before = treeSig;
  $("quickMsg").textContent = `${what} 실행 중…`;
  const a = await commandBatch(steps, true);
  if (a?.result?.tree) renderTree(a.result.tree); else scheduleTree();
  if (a?.ok && treeSig === before) scheduleTree(180);       // 전환이 늦으면 한 번 더 읽어 낡은 목록을 남기지 않는다
  const done = a?.result?.done, total = steps.length;
  $("quickMsg").textContent = !a ? "폰이 응답하지 않습니다"
    : a.ok ? `${what} 완료${done != null ? ` (${done}/${total}단계)` : ""}`
    : `${what} 실패: ${say(a.error)}${done != null ? ` (${done}/${total}단계까지 완료)` : ""}`;
  return a;
}
$("tapTextForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  const target = $("tapText").value.trim();
  const best = shownItems[selIdx];
  // 목록에 보이는 첫 항목이면 좌표로 바로 누른다. 글자 검색 왕복을 아낀다.
  if (best && (!target || itemLabel(best).toLowerCase().includes(target.toLowerCase()))) {
    const a = await tapItem(best); if (a?.ok) { $("tapText").value = ""; drawTree(); $("tapText").focus(); } return;
  }
  if (!target) return;
  bumpUse(target);
  const a = await quickBatch([{ action: "tap_text", target, exact: $("tapExact").checked, ms: 4000 }], `‘${target}’ 누르기`);
  if (a?.ok) { $("tapText").value = ""; drawTree(); $("tapText").focus(); }
});
const PRESETS = {
  coupang: "앱 쿠팡\n누르기 마이쿠팡",
  kakao: "앱 카카오톡",
};
// 묶음 입력 해석: 한 줄에 하나. 입력·붙여넣기는 클립보드로 한 번에 넣는다(글자마다 치지 않음).
// 누르기는 메뉴가 뜰 때까지 폰이 기다리므로 고정 대기를 적을 필요가 없다.
function parseBatch(text) {
  const steps = [];
  for (const raw of text.split("\n")) {
    const line = raw.trim(); if (!line) continue;
    const sp = line.indexOf(" ");
    const head = sp < 0 ? line : line.slice(0, sp);
    const rest = sp < 0 ? "" : line.slice(sp + 1).trim();
    if (head === "앱" || head === "실행") { if (!rest) return null; steps.push({ action: "launch_app", target: rest }); }
    else if (head === "누르기" || head === "탭") { if (!rest) return null; steps.push({ action: "tap_text", target: rest, ms: 5000 }); }
    else if (head === "입력" || head === "붙여넣기") {
      if (!rest) return null;
      const bar = rest.indexOf(":");
      // "입력 글상자이름: 내용" 이면 그 칸을 찾아 한 번에 붙여넣는다.
      // 내용이 비면 폰이 bad_command 로 거부하므로(빈 text 는 형식 오류) 보내지 않고 형식 안내를 띄운다.
      if (bar > 0 && bar < 30) {
        const target = rest.slice(0, bar).trim(), body = rest.slice(bar + 1).trim();
        if (!target || !body) return null;
        steps.push({ action: "paste_text", target, text: body, append: false, ms: 5000 });
      }
      else steps.push({ action: "paste_text", text: rest, append: true, ms: 5000 });
    }
    else if (head === "엔터") steps.push({ action: "enter" });
    else if (head === "뒤로") steps.push({ action: "back" });
    else if (head === "홈") steps.push({ action: "home" });
    else if (head === "최근") steps.push({ action: "recents" });
    else if (head === "기다리기") {
      if (/^\d+(\.\d+)?$/.test(rest)) { const n = parseFloat(rest); steps.push({ action: "wait", ms: Math.round(n < 20 ? n * 1000 : n) }); }
      else if (rest) steps.push({ action: "wait_text", target: rest, ms: 6000 });
      else return null;
    }
    else if (head === "스크롤") {
      const dir = { 아래: [0.5, 0.72, 0.5, 0.30], 위: [0.5, 0.30, 0.5, 0.72], 왼쪽: [0.85, 0.5, 0.15, 0.5], 오른쪽: [0.15, 0.5, 0.85, 0.5] }[rest];
      if (!dir || !frame.w) return null;
      steps.push({ action: "swipe", x: Math.round(dir[0] * frame.w), y: Math.round(dir[1] * frame.h), x2: Math.round(dir[2] * frame.w), y2: Math.round(dir[3] * frame.h), duration: 300 });
    }
    else if (head === "번호") {
      const it = treeItems.find((x) => x.i === parseInt(rest, 10));
      if (!it) return null;
      steps.push({ action: "tap", x: it.x, y: it.y });
    }
    else return null;
    if (steps.length > 20) return null;
  }
  return steps.length ? steps : null;
}
$("batchBtn").onclick = async () => {
  const text = $("batchText").value;
  const steps = parseBatch(text);
  if (!steps) return toast("묶음 형식을 확인해 주세요. 예: 앱 쿠팡 / 누르기 마이쿠팡 / 입력 후기 내용");
  try { localStorage.setItem("vd-last-batch", text); } catch {}
  await quickBatch(steps, "묶음 실행");
};
document.querySelectorAll("[data-preset]").forEach((b) => (b.onclick = () => {
  const t = b.dataset.preset === "last" ? (() => { try { return localStorage.getItem("vd-last-batch") || ""; } catch { return ""; } })() : PRESETS[b.dataset.preset];
  if (!t) return toast("아직 실행한 묶음이 없습니다");
  $("batchText").value = t; $("batchBtn").click();          // 흔한 흐름은 한 번 눌러 끝까지 실행
}));
document.addEventListener("keydown", (e) => {
  if (e.altKey && /^[1-9]$/.test(e.key) && shownItems[+e.key - 1]) { e.preventDefault(); tapItem(shownItems[+e.key - 1]); return; }
  if (e.key === "/" && joined && !paused && !/INPUT|TEXTAREA|SELECT/.test(document.activeElement?.tagName || "")) { e.preventDefault(); $("tapText").focus(); }
});

// ------------------------------------------------------------------ 화면 캡처 (PNG 다운로드)
// 지금 보이는 캔버스(JPEG 전송) 또는 영상(WebRTC) 프레임을 그대로 PNG 로 저장한다.
// Knox Portal 같은 OS 보안 화면은 폰이 프레임을 가려 주므로 검게 저장된다.
const two = (n) => String(n).padStart(2, "0");
function captureName() {
  const d = new Date();
  return `vd-remote-${d.getFullYear()}${two(d.getMonth() + 1)}${two(d.getDate())}-${two(d.getHours())}${two(d.getMinutes())}${two(d.getSeconds())}.png`;
}
function flashScreen() { const f = $("flash"); f.classList.remove("on"); void f.offsetWidth; f.classList.add("on"); }
function logCapture(name) {
  $("feed").querySelector(".muted")?.remove();
  const li = el("li"); li.append(el("b", "", "캡처"), document.createTextNode(`화면 캡처 저장 · ${name}`));
  $("feed").prepend(li); while ($("feed").children.length > 100) $("feed").lastChild.remove();
}
async function captureScreen() {
  if (!session || session.status !== "approved") return toast("세션이 연결된 동안에만 화면을 캡처할 수 있습니다");
  const v = $("video");
  // 영상(WebRTC)이 아니면 고화질 1장을 먼저 받아 선명한 원본으로 저장한다(평소 전송은 저해상도).
  if (v.hidden && joined && !paused) await hqFrame(false);
  const c = $("canvas");
  let src, w, h;
  if (!v.hidden && v.videoWidth > 0) { src = v; w = v.videoWidth; h = v.videoHeight; }
  else if (hasFrame && c.width > 0 && c.height > 0) { src = c; w = c.width; h = c.height; }
  else return toast("아직 폰 화면이 없습니다");
  const out = document.createElement("canvas"); out.width = w; out.height = h;
  try { out.getContext("2d").drawImage(src, 0, 0, w, h); } catch { return toast("화면을 캡처하지 못했습니다"); }
  const name = captureName();
  out.toBlob((blob) => {
    if (!blob) return toast("화면을 캡처하지 못했습니다");
    const url = URL.createObjectURL(blob);
    const a = el("a"); a.href = url; a.download = name; a.style.display = "none";
    document.body.append(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 4000);
    flashScreen(); toast(`화면 캡처 저장됨 · ${name}`); logCapture(name);
  }, "image/png");
}
$("shotBtn").onclick = captureScreen;
if ($("hqBtn")) $("hqBtn").onclick = () => hqFrame(true);
