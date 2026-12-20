// Supabase Edge Function: assistant-voice (v1) — 쏘쿨(SoCool) 음성 대화 파이프라인(Gemini 크레딧 없이 동작)
//   op:'stt'   Groq Whisper(whisper-large-v3, 한도·지연이면 turbo) 음성인식
//   op:'chat'  Groq gpt-oss-20b(실패 시 120b → llama) 스트리밍 답변 + 앱 도구 호출 + 내장 웹검색(web_search)
//   op:'tts'   ElevenLabs(제시카 기본) → 한도·오류면 즉시 Edge TTS(선희, 무료) 로 폴백. 응답에 쓴 엔진·목소리를 알려 준다
//   op:'draft' / 'draft_edit'  문자·카톡 초안 문안 3개 / 다듬기(Groq 모델 체인, 보내지는 않는다)
//   op:'status' 지금 쓸 수 있는 엔진
// 인증: 등록된 전화번호(app_users.phone) — assistant-ai·assistant-live 와 같은 방식. 키는 전부 서버 시크릿.
// Secrets: GROQ_API_KEY(필수) / ELEVENLABS_API_KEY(선택) / GROQ_VOICE_MODEL·GROQ_SEARCH_MODEL(선택)
import { createClient } from "npm:@supabase/supabase-js@2";
import { edgeTts } from "./edge.ts";
import { instruction, TOOLS, TOOLS_TEXT } from "./tools.ts";
import { compose as draftCompose, edit as draftEdit } from "./draft.ts";

const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "*", "Access-Control-Allow-Methods": "POST,OPTIONS", "Access-Control-Max-Age": "86400" };
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...cors, "Content-Type": "application/json" } });
const db = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!);
// deno-lint-ignore no-explicit-any
type Any = Record<string, any>;
const uniq = (a: (string | undefined | null)[]) => a.filter((m, i, x) => !!m && x.indexOf(m) === i) as string[];
const b64 = (u: Uint8Array) => { let s = ""; for (let i = 0; i < u.length; i += 0x4000) s += String.fromCharCode(...u.subarray(i, i + 0x4000)); return btoa(s); };

const okPhone = new Map<string, number>();
async function phoneOk(d: string): Promise<boolean> {
  if (d.length < 9) return false;
  const t = okPhone.get(d); if (t && Date.now() - t < 600_000) return true;
  const hy = d.length === 11 ? `${d.slice(0, 3)}-${d.slice(3, 7)}-${d.slice(7)}` : d;
  const { data } = await db.from("app_users").select("name").in("phone", [d, hy]).limit(1);
  if (data && data.length) { okPhone.set(d, Date.now()); return true; }
  return false;
}
const usedCache: Record<string, { day: string; n: number }> = {};
async function overLimit(who: string, fn: string, action: string, weight: number, limit: number): Promise<boolean> {
  const k = new Date(Date.now() + 9 * 3600 * 1000), day = k.toISOString().slice(0, 10), ck = fn + "|" + who;
  let c = usedCache[ck];
  if (!c || c.day !== day) {
    const since = new Date(Date.UTC(k.getUTCFullYear(), k.getUTCMonth(), k.getUTCDate()) - 9 * 3600 * 1000).toISOString();
    const { data: rows } = await db.from("ai_usage").select("weight").eq("who", who).eq("fn", fn).gte("at", since).limit(3000);
    c = { day, n: (rows || []).reduce((a: number, r: { weight: number }) => a + (r.weight || 0), 0) }; usedCache[ck] = c;
  }
  if (c.n + weight > limit) return true;
  c.n += weight; db.from("ai_usage").insert({ fn, action, who, weight }).then(() => {}, () => {});
  return false;
}

// ───────── 음성인식 (Groq Whisper) ─────────
const LARGE = "whisper-large-v3", TURBO = "whisper-large-v3-turbo";
const WORDS = "쏘쿨, 알람, 메모, 일정, 연락처, 전화, 길안내, 카톡, 영업일보, 날씨, 뉴스";
async function whisper(key: string, audio: Uint8Array, ext: string, model: string, ms: number): Promise<{ ok: boolean; status: number; json?: Any; retry?: number; model: string }> {
  const form = new FormData();
  form.append("file", new Blob([audio as BlobPart], { type: ext === "mp3" ? "audio/mpeg" : ext === "webm" ? "audio/webm" : "audio/wav" }), "speech." + ext);
  form.append("model", model); form.append("language", "ko"); form.append("temperature", "0");
  form.append("response_format", "verbose_json"); form.append("timestamp_granularities[]", "segment"); form.append("prompt", WORDS);
  try {
    const r = await fetch("https://api.groq.com/openai/v1/audio/transcriptions", { method: "POST", headers: { Authorization: `Bearer ${key}` }, body: form, signal: AbortSignal.timeout(ms) });
    if (!r.ok) { await r.body?.cancel(); return { ok: false, status: r.status, retry: Number(r.headers.get("retry-after")) || 60, model }; }
    return { ok: true, status: 200, json: await r.json(), model };
  } catch { return { ok: false, status: 0, model }; }
}
async function stt(d: string, body: Any): Promise<Response> {
  const audio = String(body.audio || ""), ext = ["wav", "mp3", "webm"].includes(body.ext) ? body.ext : "wav";
  if (audio.length < 1000 || audio.length > 1_600_000) return json({ error: "bad" }, 400);
  const [ok, lim] = await Promise.all([phoneOk(d), overLimit(d, "assistant-stt", "stt", 1, 2200)]);
  if (!ok) return json({ error: "forbidden" }, 403);
  if (lim) return json({ error: "limit" }, 429);
  const key = Deno.env.get("GROQ_API_KEY"); if (!key) return json({ error: "ai", detail: "groq:nokey" }, 502);
  const t0 = Date.now(), wav = Uint8Array.from(atob(audio), (c) => c.charCodeAt(0));
  let r = await whisper(key, wav, ext, body.model === "speed" ? TURBO : LARGE, body.model === "speed" ? 9000 : 5000), fell = "";
  if (!r.ok && r.model === LARGE && (r.status === 429 || r.status === 0 || r.status >= 500)) { fell = r.status === 429 ? "quota" : "error"; r = await whisper(key, wav, ext, TURBO, 6000); }
  if (!r.ok) return r.status === 429 ? json({ error: "rate", retry: r.retry }, 429) : json({ error: "ai", detail: "groq:" + r.status }, 502);
  const j = r.json!, segs: Any[] = Array.isArray(j.segments) ? j.segments : [];
  let text = segs.length ? segs.filter((s) => !(s.no_speech_prob > 0.6 && s.avg_logprob < -0.6) && !(s.compression_ratio > 2.4)).map((s) => String(s.text || "")).join("").trim() : String(j.text || "").trim();
  const doubt = segs.some((s) => s.no_speech_prob > 0.3 || s.avg_logprob < -0.6);
  if (/시청해 ?주셔서|구독과 좋아요|MBC 뉴스|다음 영상에서|자막 제공/.test(text)) text = "";
  if (doubt && /^(감사합니다|고맙습니다|thank you|you)[.!\s]*$/i.test(text)) text = "";
  if (text.split(",").map((w) => w.trim().replace(/\.$/, "")).filter((w) => w && WORDS.includes(w)).length >= 4) text = "";   // 프롬프트가 그대로 되돌아온 경우
  return json({ text, ms: Date.now() - t0, model: r.model, ...(fell ? { fellBack: true, reason: fell } : {}) });
}

// ───────── 음성합성: ElevenLabs(1순위) → Edge TTS(무료 폴백) ─────────
const ELEVEN: Record<string, { id: string; label: string }> = {
  jessica: { id: "cgSgspJ2msm6clMCkdW9", label: "제시카" },
  bella: { id: "hpp4J3VqNfWAUOO0d1Us", label: "벨라" },
};
const EDGE_LABEL: Record<string, string> = { sunhi: "선희", injoon: "인준" };
let elevenDownUntil = 0, elevenWhy = "", edgeDownUntil = 0;   // Edge 는 마이크로소프트가 서버(데이터센터) IP 를 막으면 10분간 건너뛴다. 폰 앱은 SimEdge 로 직접 받는다
async function eleven(text: string, who: string, speed: number): Promise<{ mp3: Uint8Array } | { error: string }> {
  const key = Deno.env.get("ELEVENLABS_API_KEY"); if (!key) return { error: "no_key" };
  const v = ELEVEN[who] || ELEVEN.jessica;
  try {
    const r = await fetch(`https://api.elevenlabs.io/v1/text-to-speech/${v.id}?output_format=mp3_44100_64`, {
      method: "POST", headers: { "Content-Type": "application/json", "xi-api-key": key }, signal: AbortSignal.timeout(6500),
      body: JSON.stringify({ text, model_id: "eleven_flash_v2_5", language_code: "ko", voice_settings: { stability: 0.45, similarity_boost: 0.8, speed: Math.min(1.2, Math.max(0.7, speed || 1)), style: 0 } }),
    });
    if (!r.ok) {
      const t = await r.text(); let why = ""; try { why = String(JSON.parse(t)?.detail?.status || ""); } catch { /* */ }
      const err = why === "quota_exceeded" || r.status === 429 ? "quota" : r.status === 401 ? "auth" : r.status === 402 ? "paid_plan" : "tts_fail";
      console.log(`eleven fail ${r.status} ${why.slice(0, 40)}`);
      return { error: err };
    }
    return { mp3: new Uint8Array(await r.arrayBuffer()) };
  } catch (e) { console.log("eleven error " + String(e).slice(0, 60)); return { error: "tts_fail" }; }
}
async function tts(d: string, body: Any): Promise<Response> {
  const text = String(body.text || "").trim().slice(0, 400); if (!text) return json({ error: "bad" }, 400);
  const who = String(body.voice || "jessica"), male = who === "injoon";
  const ok = await phoneOk(d); if (!ok) return json({ error: "forbidden" }, 403);
  const chars = [...text].length;
  let fell = "";
  const wantEleven = !!ELEVEN[who] && !body.noEleven;
  if (wantEleven) {
    if (Date.now() < elevenDownUntil) fell = elevenWhy || "quota";
    else if (await overLimit(d, "assistant-say", "say", chars, 5000)) fell = "limit";
    else {
      const r = await eleven(text, who, Number(body.speed) || 1);
      if ("mp3" in r) return json({ audio: b64(r.mp3), mime: "audio/mpeg", engine: "eleven", voice: who, label: ELEVEN[who].label });
      fell = r.error;
      // 한도·인증·요금제 문제면 한동안 건너뛰고(서버 기준), 일시 오류는 잠깐만 건너뛴다
      elevenWhy = r.error; elevenDownUntil = Date.now() + (r.error === "tts_fail" ? 60_000 : r.error === "no_key" ? 3_600_000 : 1_800_000);
    }
  }
  if (body.noEdge || Date.now() < edgeDownUntil) return json({ error: "no_audio", fell }, 502);   // 앱이 폰에서 직접 Edge TTS 를 받는다
  if (await overLimit(d, "assistant-edge", "edge", 1, 6000)) return json({ error: "limit" }, 429);
  try {
    const e = await edgeTts(text, male ? "injoon" : "sunhi", String(body.rate || "+0%"));
    return json({ audio: b64(e.mp3), mime: "audio/mpeg", engine: "edge", voice: e.voice, label: EDGE_LABEL[e.voice], ...(fell ? { fell } : {}) });
  } catch (e) { edgeDownUntil = Date.now() + 600_000; console.log("edge fail " + String(e).slice(0, 80)); return json({ error: "no_audio", fell, detail: String(e).slice(0, 60) }, 502); }
}

// ───────── 웹 검색: Groq gpt-oss 내장 browser_search ─────────
const clean = (s: string) => s.replace(/【[^】]*】/g, "").replace(/\[([^\]]*)\]\(https?:[^)]*\)/g, "$1").replace(/https?:\/\/\S+/g, "").replace(/[*#`|]+/g, "").replace(/\s+/g, " ").replace(/ +([.,!?])/g, "$1").trim();
const searchCache = new Map<string, { at: number; text: string }>();
async function webSearch(q: string): Promise<string> {
  const key = Deno.env.get("GROQ_API_KEY"); if (!key) return "검색을 쓸 수 없어요.";
  q = q.trim().slice(0, 300); const hit = searchCache.get(q); if (hit && Date.now() - hit.at < 300_000) return hit.text;
  const kst = new Date(Date.now() + 9 * 3600 * 1000).toISOString().replace("T", " ").slice(0, 16);
  const sys = `현재 한국 시각 ${kst}. 반드시 웹검색으로 최신 정보를 확인한 뒤 한국어로 핵심만 2문장 이내로, 숫자·날짜를 포함해 말하듯이 답한다. 검색은 짧게 한두 번만 한다. 목록·표·마크다운·이모지·출처 표기는 쓰지 않는다. 검색에서 확인되지 않은 내용은 모른다고 말한다.`;
  const t0 = Date.now();
  // 검색은 gpt-oss-20b 를 먼저 쓴다 — 본 답을 만드는 120b 의 분당 토큰 한도를 검색이 먹지 않게(20b 는 따로 8,000 TPM)
  for (const model of uniq([Deno.env.get("GROQ_SEARCH_MODEL"), "openai/gpt-oss-20b", "openai/gpt-oss-120b"])) {
    const left = 26000 - (Date.now() - t0); if (left < 4000) break;
    try {
      const r = await fetch("https://api.groq.com/openai/v1/chat/completions", {
        method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${key}` }, signal: AbortSignal.timeout(Math.min(18000, left)),
        body: JSON.stringify({ model, messages: [{ role: "system", content: sys }, { role: "user", content: q }], tools: [{ type: "browser_search" }], tool_choice: "required", reasoning_effort: "low", temperature: 0.3, max_completion_tokens: 1400 }),
      });
      if (!r.ok) { await r.body?.cancel(); if (r.status === 401 || r.status === 403) break; continue; }
      const text = clean(String((await r.json())?.choices?.[0]?.message?.content || ""));
      if (text) { searchCache.set(q, { at: Date.now(), text }); if (searchCache.size > 60) searchCache.delete(searchCache.keys().next().value as string); return text; }
    } catch { /* 다음 모델 */ }
  }
  return "검색 결과를 가져오지 못했어요.";
}

// ───────── 대화 (스트리밍 + 도구) ─────────
async function* sseData(r: Response): AsyncGenerator<string> {
  const reader = r.body!.getReader(), dec = new TextDecoder(); let buf = "";
  try {
    while (true) {
      const { done, value } = await reader.read(); if (done) break;
      buf += dec.decode(value, { stream: true }); let i: number;
      while ((i = buf.indexOf("\n")) >= 0) { const line = buf.slice(0, i).trim(); buf = buf.slice(i + 1); if (line.startsWith("data:")) yield line.slice(5).trim(); }
    }
  } finally { try { await reader.cancel(); } catch { /* */ } }
}
type Ev = { d?: string; calls?: { id: string; name: string; args: string }[]; model?: string };
const MODELS = ["openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b"];
const coolUntil = new Map<string, number>();   // 429·400 이 난 모델은 잠깐 건너뛴다
const cool = (m: string, ms: number) => coolUntil.set(m, Date.now() + ms);
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
async function* llm(sys: string, msgs: Any[], why: string[], tools: Any[] = TOOLS, rl: { sec: number; model?: string; p?: number; c?: number } = { sec: 0 }): AsyncGenerator<Ev> {   // rl.sec: 429 재시도 대기(초), rl.p·rl.c: 마지막 응답의 전체·캐시 프롬프트 토큰
  const key = Deno.env.get("GROQ_API_KEY"); if (!key) { why.push("groq:nokey"); return; }
  // 1순위 gpt-oss-120b 고정 — Groq 프롬프트 캐시는 gpt-oss 에만 붙고, 캐시된 토큰은 TPM 한도에서 빠진다.
  // (시스템 앞머리·도구 정의가 같고 시각·기억이 뒤에만 바뀌게 둔 것이 그 캐시를 살리는 조건)
  // 120b 가 429·오류로 쉬는 동안에만 qwen3.8-27b → gpt-oss-20b 로 내려간다. 요청마다 시작 모델을 돌리지 않는다.
  const all0 = uniq([Deno.env.get("GROQ_VOICE_MODEL"), ...MODELS]);
  const live = all0.filter((m) => (coolUntil.get(m) || 0) < Date.now());
  for (const model of (live.length ? live : all0).slice(0, 4)) {
    const oss = /gpt-oss/.test(model), big = /120b/.test(model);
    let retried = false;
    for (;;) {
      const ac = new AbortController(); let first = false; const timer = setTimeout(() => ac.abort(), 9000);
      let r: Response;
      try {
        r = await fetch("https://api.groq.com/openai/v1/chat/completions", {
          method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${key}` }, signal: ac.signal,
          body: JSON.stringify({ model, stream: true, stream_options: { include_usage: true }, temperature: 0.6, max_completion_tokens: big ? 1800 : 1000, tools, tool_choice: "auto", ...(oss ? { reasoning_effort: "low", include_reasoning: false } : { reasoning_effort: "none" }), messages: [{ role: "system", content: sys }, ...msgs] }),
        });
      } catch { clearTimeout(timer); why.push("net[" + model + "]"); break; }
      if (!r.ok) {
        clearTimeout(timer); const t = await r.text(); const ra = Number(r.headers.get("retry-after")) || 0;
        why.push(r.status + "[" + model + "]" + (r.status === 400 || r.status === 404 ? t.slice(0, 80) : ""));
        if (r.status === 401 || r.status === 403) return;
        if (r.status === 429) rl.sec = Math.max(rl.sec, ra || 8);
        if (r.status === 429 && ra > 0 && ra <= 2 && !retried) { retried = true; await sleep(ra * 1000 + 100); continue; }
        cool(model, r.status === 429 ? Math.min(Math.max(ra, 20), 60) * 1000 : 10 * 60_000);
        break;
      }
      const acc: Record<number, { id: string; name: string; args: string }> = {};
      let fin = "";
      try {
        for await (const data of sseData(r)) {
          if (data === "[DONE]") break;
          let j: Any; try { j = JSON.parse(data); } catch { continue; }
          if (j?.usage) { rl.p = Number(j.usage.prompt_tokens) || 0; rl.c = Number(j.usage.prompt_tokens_details?.cached_tokens) || 0; rl.model = model; continue; }   // include_usage 마지막 조각(선택키 없음)
          const ch = j?.choices?.[0]; if (ch?.finish_reason) fin = ch.finish_reason;
          const dl = ch?.delta; if (!dl) continue;
          if (!first && (dl.content || dl.tool_calls)) { first = true; clearTimeout(timer); }
          if (typeof dl.content === "string" && dl.content) yield { d: dl.content, model };
          for (const tc of dl.tool_calls || []) {
            const i = tc.index ?? 0, a = acc[i] || (acc[i] = { id: "", name: "", args: "" });
            if (tc.id) a.id = tc.id; if (tc.function?.name) a.name += tc.function.name; if (tc.function?.arguments) a.args += tc.function.arguments;
          }
        }
      } catch { /* 중간 끊김 */ }
      clearTimeout(timer);
      const calls = Object.values(acc).filter((c) => c.name);
      if (!rl.model) rl.model = model;
      if (calls.length) { yield { calls: calls.map((c, n) => ({ id: c.id || "call_" + Date.now().toString(36) + n, name: c.name, args: c.args || "{}" })), model }; return; }
      if (first) return;
      why.push((fin === "length" ? "length" : "empty") + "[" + model + "]"); break;
    }
  }
}

function cleanMsgs(raw: unknown): Any[] {
  const out: Any[] = [];
  for (const m of (Array.isArray(raw) ? raw : []).slice(-10) as Any[]) {   // 최근 10개만 — 프롬프트 토큰 절약
    if (m?.role === "user" || m?.role === "assistant") {
      const o: Any = { role: m.role, content: String(m.content ?? "").slice(0, 600) };
      if (m.role === "assistant" && Array.isArray(m.tool_calls) && m.tool_calls.length) {
        o.tool_calls = m.tool_calls.slice(0, 6).map((c: Any) => ({ id: String(c.id || "").slice(0, 60), type: "function", function: { name: String(c.function?.name || "").slice(0, 60), arguments: String(c.function?.arguments || "{}").slice(0, 3000) } }));
        if (!o.content) o.content = null;
      } else if (!o.content) continue;
      out.push(o);
    } else if (m?.role === "tool") out.push({ role: "tool", tool_call_id: String(m.tool_call_id || "").slice(0, 60), content: String(m.content ?? "").slice(0, 1800) });
  }
  while (out.length && out[0].role !== "user") out.shift();   // 도구 짝이 끊긴 앞부분은 버린다
  return out;
}

// ───────── 기억 주입 정리(서버): 날짜에 상대 표시(어제·N일 전), 상태가 바뀐 같은 항목 정리, 긴 머리말 축약 ─────────
// 앱(assistant.html)은 바꾸지 않고, 받은 기억 문자열을 보낼 때 다시 다듬는다. 이미 저장된 기억에도 소급 적용된다.
function relDay(ds: string, now: number): string {
  const k = new Date(now + 9 * 3600 * 1000), today = Date.UTC(k.getUTCFullYear(), k.getUTCMonth(), k.getUTCDate());
  const t = Date.parse(ds + "T00:00:00Z"); if (isNaN(t)) return "";
  const diff = Math.round((today - t) / 86400000);
  if (diff === 0) return "오늘"; if (diff === 1) return "어제"; if (diff === 2) return "그제";
  if (diff === -1) return "내일"; if (diff === -2) return "모레";
  return diff > 2 && diff <= 7 ? `${diff}일 전` : "";
}
const STATE_RE = /\[(안 함|취소|완료|보류|예정|진행)\]/;
function fixMemory(raw: string, now: number): string {
  let s = raw.replace(/^\[사용자 기억 정보[^\]]*\]/, "[사용자 기억]");
  s = s.replace(/(최근 상황·기억:[^\n]*)/, (line) => {
    const i = line.indexOf(":"), head = line.slice(0, i + 1), parts = line.slice(i + 1).trim().split(" / ");
    const core = (t: string) => t.replace(/^\d{4}-\d{2}-\d{2}(\([^)]*\))?\s*/, "").replace(/\[[^\]]+\]\s*/g, "").replace(/\s+/g, " ").trim();
    const last: Record<string, number> = {}, hasState: Record<string, boolean> = {};
    parts.forEach((t, n) => { const k = core(t); if (!k) return; last[k] = n; if (STATE_RE.test(t)) hasState[k] = true; });
    return head + " " + parts.filter((t, n) => { const k = core(t); return !k || !hasState[k] || last[k] === n; }).join(" / ");
  });
  return s.replace(/(\d{4}-\d{2}-\d{2})(?!\()/g, (d) => { const r = relDay(d, now); return r ? d + "(" + r + ")" : d; });
}
async function chat(d: string, body: Any): Promise<Response> {
  const msgs = cleanMsgs(body.messages);
  if (!msgs.length || msgs[msgs.length - 1].role === "assistant" && !msgs[msgs.length - 1].tool_calls) return json({ error: "bad" }, 400);
  const [ok, lim] = await Promise.all([phoneOk(d), overLimit(d, "assistant-voice", "chat", 1, 1500)]);
  if (!ok) return json({ error: "forbidden" }, 403);
  if (lim) return json({ error: "limit" }, 429);
  const textMode = body.mode === "text";   // 글(타이핑) 대화: 글용 지시문 + 글 전용 도구(수정·삭제·타이머 등) 사용
  // 기억 정보([사용자 기억 …])를 먼저 넣고, 합계 1500자 안으로 추린다 — Groq 무료 분당 토큰(TPM)을 아끼려고(429 방지)
  const nowMs = Date.now(), exAll = (Array.isArray(body.extra) ? body.extra : []).map((x: unknown) => String(x)).sort((a, b) => Number(b.includes("사용자 기억")) - Number(a.includes("사용자 기억")));
  const exFit: string[] = []; let exLen = 0;
  for (const raw of exAll) {
    if (exLen >= 1500) break;
    const fixed = raw.includes("사용자 기억") ? fixMemory(raw, nowMs) : raw;
    const x = fixed.slice(0, Math.min(2000, 1500 - exLen)); if (!x) continue; exFit.push(x); exLen += x.length;
  }   // 남은 만큼 잘라서라도 기억을 먼저 채운다
  const sys = instruction(exFit, textMode);
  const tools = textMode ? TOOLS_TEXT : TOOLS;
  const enc = new TextEncoder(), t0 = Date.now(), why: string[] = [];
  const stream = new ReadableStream({
    async start(ctrl) {
      const send = (o: unknown) => { try { ctrl.enqueue(enc.encode("data: " + JSON.stringify(o) + "\n\n")); } catch { /* 끊김 */ } };
      const hist: Any[] = []; let gotAny = false, gotText = false; const rl: { sec: number; model?: string; p?: number; c?: number } = { sec: 0 };   // 429 retry-after(초)·마지막 모델·프롬프트/캐시 토큰
      try {
        for (let round = 0; round < 3; round++) {
          let text = ""; let calls: { id: string; name: string; args: string }[] = [];
          for (let attempt = 0; attempt < 3; attempt++) {   // 답도 도구 호출도 없으면(전 모델 429·빈 응답) 기다렸다 다시 — 429 면 Groq 이 알려 준 retry-after 만큼 쉰다
            rl.sec = 0;
            for await (const ev of llm(sys, [...msgs, ...hist], why, tools, rl)) {
              if (ev.d) { gotAny = true; gotText = true; text += ev.d; send({ d: ev.d, ...(round === 0 && text === ev.d ? { m: ev.model, t: Date.now() - t0 } : {}) }); }
              if (ev.calls) calls = ev.calls;
            }
            if (text.trim() || calls.length || attempt === 2) break;
            const el = Date.now() - t0;
            const waitMs = Math.min(20000, Math.max(1200, rl.sec > 0 ? rl.sec * 1000 + 400 : 1500 * (attempt + 1)));
            if (el + waitMs > 55000) break;   // 너무 오래 걸리면 여기서 멈추고 클라이언트가 다시 시도하게 한다
            send({ status: "wait", ms: waitMs });   // 앱: "잠시 뒤 다시 시도하고 있어요"
            await sleep(waitMs);
          }
          if (!calls.length) { if (text.trim()) hist.push({ role: "assistant", content: text }); break; }
          gotAny = true;
          hist.push({ role: "assistant", content: text || null, tool_calls: calls.map((c) => ({ id: c.id, type: "function", function: { name: c.name, arguments: c.args } })) });
          const local = calls.filter((c) => c.name !== "web_search");
          for (const c of calls.filter((c) => c.name === "web_search")) {
            let q = ""; try { q = String(JSON.parse(c.args).query || ""); } catch { /* */ }
            send({ status: "search", q }); hist.push({ role: "tool", tool_call_id: c.id, content: await webSearch(q || text) });
          }
          if (local.length) {   // 앱 도구는 폰에서 실행하고, 결과와 함께 다시 요청한다
            send({ tools: local.map((c) => { let a: Any = {}; try { a = JSON.parse(c.args || "{}"); } catch { /* */ } return { id: c.id, name: c.name, args: a }; }), hist, ms: Date.now() - t0 });
            ctrl.close(); return;
          }
        }
        if (!gotText) { console.error("chat fail", why.slice(0, 8).join(",")); send({ error: "ai", detail: why.slice(0, 6).join(","), retry: rl.sec || 0 }); }
        send({ done: 1, hist, ms: Date.now() - t0, ...(rl.model ? { model: rl.model, p: rl.p || 0, c: rl.c || 0 } : {}) });
      } catch (e) { send({ error: "ai", detail: String(e).slice(0, 80) }); }
      try { ctrl.close(); } catch { /* */ }
    },
  });
  return new Response(stream, { headers: { ...cors, "Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-cache, no-transform", "X-Accel-Buffering": "no" } });
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return json({ error: "method" }, 405);
  let body: Any; try { body = JSON.parse(await req.text()); } catch { return json({ error: "bad json" }, 400); }
  const d = String(body.phone || "").replace(/\D/g, "");
  if (d.length < 9) return json({ error: "forbidden" }, 403);
  switch (body.op) {
    case "stt": return await stt(d, body);
    case "tts": return await tts(d, body);
    case "chat": return await chat(d, body);
    case "draft": case "draft_edit": {
      const [ok, lim] = await Promise.all([phoneOk(d), overLimit(d, "assistant-voice", "draft", 1, 300)]);
      if (!ok) return json({ error: "forbidden" }, 403);
      if (lim) return json({ error: "limit" }, 429);
      const r = body.op === "draft" ? await draftCompose(body) : await draftEdit(body);
      return json(r.body, r.status);
    }
    case "status":
      if (!(await phoneOk(d))) return json({ error: "forbidden" }, 403);
      return json({ groq: !!Deno.env.get("GROQ_API_KEY"), eleven: !!Deno.env.get("ELEVENLABS_API_KEY") && Date.now() >= elevenDownUntil, elevenWhy: Date.now() < elevenDownUntil ? elevenWhy : "", edge: Date.now() >= edgeDownUntil });
    default: return json({ error: "op" }, 400);
  }
});
