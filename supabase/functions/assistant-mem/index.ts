// Supabase Edge Function: assistant-mem — 쏘쿨(SoCool) 개인 기억 정리
//   앱(assistant.html → pmExtract)이 대화 조각(turns)과 지금 기억(mem)을 보내면, 앞으로의 대화에 기억해 둘 만큼 중요한 사실만 골라
//   { profile, family, situ, summary } 로 돌려준다. 저장은 앱(localStorage simas_pmem → pmMerge)이 한다.
//   엔진: Groq 무료 모델 체인 — openai/gpt-oss-120b → qwen/qwen3.8-27b → openai/gpt-oss-20b
//         (429·빈 응답·JSON 아님 → 다음 모델. 429 는 retry-after 가 짧으면 한 번 더, 길면 그 모델을 잠깐 건너뛴다)
//   응답에는 항상 none:true 가 들어간다 → 안드로이드 백그라운드 서비스(ProdJobService)가 '기억 정리' 완료/실패 알림을 띄우지 않는다(조용한 정리 작업).
//   인증: 등록된 전화번호(app_users.phone) — assistant-voice 와 같은 방식. 키는 서버 시크릿 GROQ_API_KEY.
// Secrets: GROQ_API_KEY(필수) / GROQ_MEM_MODEL(선택, 첫 후보 모델)
import { createClient } from "npm:@supabase/supabase-js@2";

const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "*", "Access-Control-Allow-Methods": "POST,OPTIONS", "Access-Control-Max-Age": "86400" };
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...cors, "Content-Type": "application/json" } });
// deno-lint-ignore no-explicit-any
type Any = Record<string, any>;
const db = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!);
const uniq = (a: (string | undefined | null)[]) => a.filter((m, i, x) => !!m && x.indexOf(m) === i) as string[];
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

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

// ───────── 기억 정리 지시문 ─────────
// 토큰 절약: Groq 무료 TPM(8,000)에서 대화·기억 정리와 겹쳐 429 가 나지 않도록 지시문을 짧게 유지한다.
const SYS = `너는 한국어 개인 비서 '쏘쿨'의 기억 정리 담당이다. 사용자와 비서가 나눈 대화에서 앞으로의 대화에 기억해 둘 사실만 골라 JSON 하나로 정리한다.
규칙:
1. 사용자가 직접 말한 사실과 사용자가 물어본 주제·조사한 것을 적는다. 사용자가 조사한 것은 'OO를 조사함·물어봄'처럼 한 줄(event)로 남긴다. 비서의 추측·질문·인사·잡담·검색 결과의 일반 상식은 적지 않는다.
2. [지금 기억]에 이미 있는 내용은 다시 적지 않는다. 바뀐 내용이면 새 항목으로 적는다.
3. 숫자·날짜·이름은 바꾸지 않는다. '오늘·내일·어제·다음 주' 같은 상대 날짜는 [오늘] 기준으로 계산해 date 에 YYYY-MM-DD 로 적는다. 대화에 시점 단서가 없으면 date 를 생략한다(오늘 날짜로 단정하지 않는다).
4. 사용자가 어떤 일을 하지 않기로·취소·보류·완료한 결정이나 경험은 kind 를 pref 또는 event 로 하고 state 를 적는다. state: 진행(예정·계속), 완료(끝남), 안 함(하지 않기로 함), 취소(하던 일을 접음), 보류(나중에). 상태가 바뀐 사안은 변경 전 상태로 드러나지 않게 최신 상태만 적는다.
5. 사용자의 확고한 취향·습성·성격·불편해하는 것은 state 없이 pref 로 적는다(예: 가격을 따짐, 반말 불편, 과한 제안 싫어함, 선택을 맡김).
6. 설명·코드·주석 없이 아래 형식의 JSON 객체 하나만 출력한다.
{"profile":{},"family":[],"situ":[{"kind":"...","text":"...","date":"YYYY-MM-DD","state":"..."}],"summary":""}
형식:
- profile: 새로 알았거나 바뀐 항목만. 키는 name(이름)·age(나이)·birth(생일)·gender(성별)·job(직업)·title(직위)·company(회사)·home(사는 동네)·homeAddr(집 주소)·workAddr(사무실 주소)·hobby(취미) 중에서만, 값은 짧게.
- family: {"rel":"관계","name":"이름","age":"나이","birth":"생일","note":"한 줄 메모"} — 모르는 칸은 빼도 된다. rel 은 사용자가 말한 관계 그대로.
- situ: {"kind":"...","text":"..."}. kind: schedule(약속·일정), answer(사용자가 알려 준 답·비번·장소), self(본인 건강·상태·계획), family(가족 일정·소식), friend(지인·거래처), worry(걱정), event(일어난 일), pref(취향·선호·불편·결정). text 는 나중에 물으면 바로 쓸 수 있게 주어와 날짜를 갖춘 45자 안팎의 한 문장으로, 상태 표현 없이 사실만 적는다(state 로 따로 넘긴다). date·state 는 해당할 때만 넣는다.
- summary: 이번 대화의 새 사실과 사용자의 취향·습성·결정 방식(좋아하고 싫어하는 것 포함)을 2~3문장으로. 없으면 빈 문자열.
- 기억에 남길 것이 없으면 {"profile":{},"family":[],"situ":[],"summary":""} 를 그대로 돌려준다.`;

const PKEYS = ["name", "age", "birth", "gender", "job", "title", "company", "home", "homeAddr", "workAddr", "hobby"];
const KINDS = ["schedule", "answer", "self", "family", "friend", "worry", "event", "pref"];
const STATES = ["진행", "완료", "안 함", "취소", "보류"];   // text 앞에 [안 함] 처럼 붙여 저장된다(앱 pmMerge 가 text 를 그대로 보관)
const txt = (v: unknown, n: number) => typeof v === "string" ? v.replace(/\s+/g, " ").trim().slice(0, n) : "";
const dateOk = (v: unknown) => typeof v === "string" && /^\d{4}-\d{2}-\d{2}$/.test(v.trim()) ? v.trim() : "";

function parseObj(raw: string): Any | null {
  const s = raw.trim().replace(/^```(?:json)?\s*/i, "").replace(/```$/, "").trim();
  const a = s.indexOf("{"), b = s.lastIndexOf("}");
  if (a < 0 || b <= a) return null;
  try { const o = JSON.parse(s.slice(a, b + 1)); return o && typeof o === "object" ? o : null; } catch { return null; }
}

function shape(o: Any, mem: Any) {
  const cur = mem?.profile && typeof mem.profile === "object" ? mem.profile : {};
  const profile: Any = {};
  for (const k of PKEYS) { const v = txt(o?.profile?.[k], 80); if (v && v !== txt(cur[k], 80)) profile[k] = v; }
  const famSeen = new Set<string>();
  const family = (Array.isArray(o?.family) ? o.family : []).map((f: Any) => ({
    rel: txt(f?.rel, 12), name: txt(f?.name, 30), age: txt(f?.age, 6), birth: txt(f?.birth, 20), note: txt(f?.note, 160),
  })).filter((f: Any) => {
    if (!f.rel && !f.name) return false;
    const key = f.rel + "|" + f.name; if (famSeen.has(key)) return false; famSeen.add(key); return true;
  }).slice(0, 8);
  const old = new Set((Array.isArray(mem?.situ) ? mem.situ : []).map((s: unknown) => String(s).replace(/\s+/g, " ").trim()));
  const seen = new Set<string>(); const situ: Any[] = [];
  for (const s of (Array.isArray(o?.situ) ? o.situ : []).slice(0, 40)) {
    const body = txt(typeof s === "string" ? s : s?.text, 140); if (!body) continue;
    const st = STATES.includes(s?.state) ? s.state : "";
    const text = st && !body.startsWith("[") ? `[${st}] ${body}` : body;
    if (old.has(text) || seen.has(text)) continue;
    const kind = KINDS.includes(s?.kind) ? s.kind : (/약속|일정|미팅|예약|방문|출근|오전|오후|\d+시/.test(body) ? "schedule" : "event");
    const it: Any = { kind, text }; const d = dateOk(s?.date); if (d) it.date = d;
    seen.add(text); situ.push(it); if (situ.length >= 12) break;
  }
  return { profile, family, situ, summary: txt(o?.summary, 400) };
}

// ───────── Groq 모델 체인 (assistant-voice 와 같은 무료 모델·같은 한도) ─────────
const MODELS = ["openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b"];
const coolUntil = new Map<string, number>();   // 429·400 이 난 모델은 잠깐 건너뛴다
async function complete(sys: string, user: string, why: string[]): Promise<{ obj: Any | null; model: string }> {
  const key = Deno.env.get("GROQ_API_KEY"); if (!key) { why.push("groq:nokey"); return { obj: null, model: "" }; }
  const all = uniq([Deno.env.get("GROQ_MEM_MODEL"), ...MODELS]);   // 120b 고정 우선(JSON 품질) → qwen → 20b
  const live = all.filter((m) => (coolUntil.get(m) || 0) < Date.now());
  const t0 = Date.now();
  for (const model of (live.length ? live : all).slice(0, 4)) {
    const left = 32000 - (Date.now() - t0); if (left < 5000) break;
    const oss = /gpt-oss/.test(model), big = /120b/.test(model);
    for (let attempt = 0; attempt < 2; attempt++) {
      let r: Response;
      try {
        r = await fetch("https://api.groq.com/openai/v1/chat/completions", {
          method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${key}` }, signal: AbortSignal.timeout(Math.min(14000, left)),
          body: JSON.stringify({
            model, temperature: 0.2, max_completion_tokens: big ? 1600 : 1100,
            ...(oss ? { reasoning_effort: "low", include_reasoning: false } : { reasoning_effort: "none" }),
            messages: [{ role: "system", content: sys }, { role: "user", content: user }],
          }),
        });
      } catch { why.push("net[" + model + "]"); break; }
      if (!r.ok) {
        const t = await r.text(); const ra = Number(r.headers.get("retry-after")) || 0;
        why.push(r.status + "[" + model + "]" + (r.status === 400 || r.status === 404 ? t.slice(0, 60) : ""));
        if (r.status === 401 || r.status === 403) return { obj: null, model: "" };
        if (r.status === 429 && ra > 0 && ra <= 2 && attempt === 0) { await sleep(ra * 1000 + 150); continue; }
        coolUntil.set(model, Date.now() + (r.status === 429 ? Math.min(Math.max(ra, 20), 60) * 1000 : 10 * 60_000));
        break;
      }
      const j = await r.json().catch(() => null);
      const text = String(j?.choices?.[0]?.message?.content || "").trim();
      if (!text) { why.push("empty[" + model + "]"); break; }
      const obj = parseObj(text);
      if (obj) return { obj, model };
      why.push("badjson[" + model + "]"); break;
    }
  }
  return { obj: null, model: "" };
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return json({ error: "method" }, 405);
  let body: Any; try { body = JSON.parse(await req.text()); } catch { return json({ error: "bad json" }, 400); }
  const d = String(body.phone || "").replace(/\D/g, "");
  if (d.length < 9) return json({ error: "forbidden", none: true }, 403);
  const turns = (Array.isArray(body.turns) ? body.turns : []).slice(-16).map((x: Any) => ({ r: x?.r === "me" ? "me" : "bot", t: txt(x?.t, 240) })).filter((x: Any) => x.t);   // 최근 16개·240자만 — Groq 분당 토큰(TPM) 절약
  if (!turns.some((x: Any) => x.r === "me")) return json({ ok: true, none: true, profile: {}, family: [], situ: [], summary: "" });
  const [ok, lim] = await Promise.all([phoneOk(d), overLimit(d, "assistant-mem", "mem", 1, 600)]);
  if (!ok) return json({ error: "forbidden", none: true }, 403);
  if (lim) return json({ error: "limit", none: true }, 429);
  if (!Deno.env.get("GROQ_API_KEY")) return json({ error: "ai", detail: "groq:nokey", none: true }, 502);

  const k = new Date(Date.now() + 9 * 3600 * 1000), today = k.toISOString().slice(0, 10), wd = "일월화수목금토"[k.getUTCDay()];
  const hh = String(k.getUTCHours()).padStart(2, "0"), mm = String(k.getUTCMinutes()).padStart(2, "0");
  const mem = {
    profile: body.mem?.profile && typeof body.mem.profile === "object" ? body.mem.profile : {},
    family: Array.isArray(body.mem?.family) ? body.mem.family.slice(0, 8) : [],
    situ: Array.isArray(body.mem?.situ) ? body.mem.situ.slice(0, 14) : [],
  };
  const user = [
    `[오늘] ${today} (${wd}) ${hh}:${mm} KST`,
    "[지금 기억] " + JSON.stringify(mem).slice(0, 1200),
    "[대화]",
    ...turns.map((x: Any) => (x.r === "me" ? "사용자: " : "비서: ") + x.t),
  ].join("\n");

  const why: string[] = [];
  const r = await complete(SYS, user, why);
  if (!r.obj) { console.error("mem fail", why.slice(0, 8).join(",")); return json({ error: "ai", detail: why.slice(0, 6).join(","), none: true }, 502); }
  const out = shape(r.obj, mem);
  return json({ ok: true, none: true, ...out, model: r.model });
});
