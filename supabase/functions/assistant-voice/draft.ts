// 문자·카톡 초안(도구함 ①) — assistant-voice 의 op:'draft'(문안 3개) / op:'draft_edit'(다듬기).
// 기존 message-ai·message-edit 은 Gemini 한도 때문에 지금 502 로 실패해서, 같은 프롬프트 규칙을 Groq 모델 체인으로 옮겼다.
// 보내기는 하지 않는다 — 문안만 만들고, 보내는 일은 앱의 카드에서 사용자가 직접 한다.
// deno-lint-ignore no-explicit-any
type Any = Record<string, any>;

const MODELS = ["openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b"];
const coolUntil = new Map<string, number>();
let rr = 0;

const KIND_GUIDE: Record<string, string> = {
  "안부": "오랜만에 또는 평소 안부를 묻는 문자. 상대의 건강과 일상을 살피고, 부담 없이 짧게 마무리한다.",
  "생일축하": "생일을 축하하는 문자. 따뜻한 덕담과 건강·행복 기원을 담는다.",
  "새해인사": "새해 복 많이 받으라는 신년 인사. 올해의 건강·성과·행복을 기원한다.",
  "연말연시": "한 해를 마무리하며 감사를 전하고 새해를 기원하는 연말연시 인사.",
  "추석": "추석(한가위) 명절 인사. 풍성하고 따뜻한 명절을 보내시길 기원한다.",
  "상품소개": "제공된 상품 안내 자료를 읽고 핵심만 요약해 소개하는 문자. 자료에 없는 가격·효과·수치는 절대 지어내지 않는다. 자료에 없는 내용은 빼고, 문의·상담 안내로 마무리한다.",
  "일정안내": "제공된 일정 정보(제목·날짜·시간·장소·메모)를 정확히 안내하는 문자. 날짜와 시간, 장소를 한눈에 보이게 쓰고 없는 정보는 만들지 않는다.",
};

function composeSys(b: Any): string {
  const k = new Date(Date.now() + 9 * 3600 * 1000), wd = ["일", "월", "화", "수", "목", "금", "토"][k.getUTCDay()];
  const ch = b.channel === "kakao" ? "카카오톡(이모지 몇 개 허용, 줄바꿈 자유, 너무 딱딱하지 않게)" : "SMS/LMS 문자(이모지는 최소한, 줄바꿈 활용)";
  const len = b.length === "short" ? "공백 포함 80자 안팎의 아주 짧은 글(SMS 한 건에 들어가게)" : b.length === "long" ? "250~400자 정도의 충분히 정성스러운 글" : "130~200자 정도의 보통 길이";
  const tone = b.tone === "friendly" ? "친근하고 다정한 어투(존댓말 유지)" : b.tone === "brief" ? "간결하고 담백한 어투" : "정중하고 격식 있는 비즈니스 어투";
  return `너는 한국어 문자 메시지 작성 도우미다. 지금은 한국 시간으로 ${k.getUTCMonth() + 1}월 ${k.getUTCDate()}일 ${wd}요일이다.\n` +
    `채널: ${ch}\n길이: ${len}\n어투: ${tone}\n` +
    `규칙:\n` +
    `1) 서로 다른 느낌의 문안 3개를 만든다.\n` +
    `2) 받는 사람 호칭은 반드시 {수신자} 라는 표시 그대로 쓴다(앱이 이름과 직함으로 바꾸어 넣는다). 예: "{수신자}, 안녕하세요."\n` +
    `3) 보내는 사람 서명이 주어지면 마지막 줄에 그대로 넣는다. 없으면 서명은 쓰지 않는다.\n` +
    `4) 사용자가 주지 않은 사실(날짜, 금액, 효과, 연락처, 장소)은 절대 만들지 않는다.\n` +
    `5) 새해 인사·명절·계절 등 시기별 문안에는 구체적인 연도(예: 2026년, 2027년, 올해가 몇 년인지)를 절대 쓰지 않는다. "새해", "올 한 해", "한 해" 같은 표현만 쓴다.\n` +
    `6) 받는 사람 자리표시자는 정확히 {수신자} 다섯 글자(수·신·자)로만 쓴다. {수선자}·{수신인}·{이름} 같은 다른 철자나 변형은 쓰지 않는다.\n` +
    `7) 한국어(한글)와 숫자·기본 문장부호만 쓴다. 한자(一年 등)·일본어·중국어 등 외국 문자는 절대 섞지 않는다.\n` +
    `8) 마크다운, 따옴표 감싸기, 설명 문장 없이 JSON만 출력한다.\n` +
    `출력 형식: {"variants":[{"label":"2~4자 문안 특징","text":"문자 본문"},{"label":"...","text":"..."},{"label":"...","text":"..."}]}`;
}

function composeUser(b: Any): string {
  const kind = String(b.kind || "안부").slice(0, 20), sub = String(b.sub || "").slice(0, 20);
  const key = KIND_GUIDE[sub] ? sub : KIND_GUIDE[kind] ? kind : "안부";
  const L: string[] = [`문자 종류: ${kind}${sub && sub !== kind ? " / " + sub : ""}`, `작성 방향: ${KIND_GUIDE[key]}`];
  if (b.recipient) L.push(`받는 사람 정보(참고용, 본문에는 {수신자}만 쓴다): ${String(b.recipient).slice(0, 80)}`);
  if (b.sender) L.push(`보내는 사람 서명: ${String(b.sender).slice(0, 80)}`);
  if (b.material) L.push(`[상품 안내 자료]\n${String(b.material).slice(0, 3000)}`);
  if (b.schedule) L.push(`[일정 정보]\n${String(b.schedule).slice(0, 800)}`);
  if (b.extra) L.push(`추가 요청: ${String(b.extra).slice(0, 300)}`);
  return L.join("\n");
}

const editSys = (channel: string) =>
  `너는 한국어 문자 메시지 편집 도우미다. 사용자가 준 ${channel === "kakao" ? "카카오톡 메시지" : "SMS/LMS 문자"} 원문을 요청한 대로만 고쳐 쓴다.\n` +
  `규칙:\n1) {수신자} 같은 중괄호 표시는 앱이 이름으로 바꿔 넣는 자리이므로 반드시 그대로 유지한다.\n` +
  `2) 원문에 있는 사실(날짜, 시간, 장소, 금액, 연락처, 상품 정보)은 바꾸거나 새로 만들지 않는다. 맞춤법 교정 요청이면 내용과 어투를 바꾸지 않는다.\n` +
  `3) 맨 끝의 서명 줄이 있으면 그대로 둔다.\n4) 구체적인 연도(예: 2026년, 2027년)는 새로 쓰지 않는다(원문에 있던 것은 유지).\n5) {수신자} 철자를 바꾸지 않고, 한자·일본어 등 외국 문자는 쓰지 않는다.\n6) 설명, 마크다운, 따옴표 없이 JSON만 출력한다: {"text":"고친 문자 전문"}`;

function parseObj(raw: string): Any | null {
  let s = String(raw || "").trim().replace(/^```(?:json)?/i, "").replace(/```$/, "").trim();
  const a = s.indexOf("{"), z = s.lastIndexOf("}");
  if (a >= 0 && z > a) s = s.slice(a, z + 1);
  try { const j = JSON.parse(s); return j && typeof j === "object" ? j : null; } catch { return null; }
}

// Groq 모델 체인으로 JSON 한 덩어리를 받는다(스트리밍 아님). 모델당 14초, 전체 34초 안에서 다음 모델로 넘어간다.
async function groqJson(sys: string, usr: string, accept: (o: Any) => boolean, why: string[]): Promise<{ obj: Any; model: string } | null> {
  const key = Deno.env.get("GROQ_API_KEY"); if (!key) { why.push("groq:nokey"); return null; }
  const all0 = MODELS.slice(), k0 = rr++ % all0.length, all = all0.slice(k0).concat(all0.slice(0, k0));
  const live = all.filter((m) => (coolUntil.get(m) || 0) < Date.now()), t0 = Date.now();
  for (const model of live.length ? live : all) {
    if (Date.now() - t0 > 34000) break;
    const oss = /gpt-oss/.test(model);
    for (const withReason of [true, false]) {   // reasoning_effort 를 못 받는 모델이면 빼고 한 번 더
      const ac = new AbortController(), timer = setTimeout(() => ac.abort(), 14000);
      let r: Response;
      try {
        r = await fetch("https://api.groq.com/openai/v1/chat/completions", {
          method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${key}` }, signal: ac.signal,
          body: JSON.stringify({ model, temperature: 0.8, max_completion_tokens: 1600, ...(withReason ? (oss ? { reasoning_effort: "low", include_reasoning: false } : { reasoning_effort: "none" }) : {}), messages: [{ role: "system", content: sys }, { role: "user", content: usr }] }),
        });
      } catch { clearTimeout(timer); why.push("net[" + model + "]"); break; }
      clearTimeout(timer);
      if (!r.ok) {
        await r.text().catch(() => ""); const ra = Number(r.headers.get("retry-after")) || 0;
        why.push(r.status + "[" + model + "]");
        if (r.status === 401 || r.status === 403) return null;
        if (r.status === 400 && withReason) continue;   // 파라미터 문제일 수 있어 한 번 더
        coolUntil.set(model, Date.now() + (r.status === 429 ? Math.min(Math.max(ra, 20), 60) * 1000 : 10 * 60_000));
        break;
      }
      let txt = ""; try { txt = String((await r.json())?.choices?.[0]?.message?.content || ""); } catch { /* 다음 */ }
      const obj = parseObj(txt);
      if (obj && accept(obj)) return { obj, model };
      why.push("parse[" + model + "]"); break;
    }
  }
  return null;
}

// 가벼운 후처리: {수선자}·{수신인} 같은 자리표시자 유사 오타를 {수신자}로 바로잡고, 한자·가나가 섞이면 그 글자만 뺀다.
const fix = (t: string) => t.replace(/\{\s*수[선신][자인]\s*\}/g, "{수신자}").replace(/\{\s*수신\s*자\s*\}/g, "{수신자}").replace(/[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff]/g, "");

export async function compose(b: Any): Promise<{ status: number; body: Any }> {
  const why: string[] = [];
  const r = await groqJson(composeSys(b), composeUser(b), (o) => Array.isArray(o.variants) && o.variants.some((v: Any) => typeof v?.text === "string" && v.text.trim()), why);
  if (!r) return { status: 502, body: { error: "ai", why } };
  const variants = (r.obj.variants as Any[]).map((x) => ({ label: String(x.label || "").slice(0, 12), text: fix(String(x.text || "")).trim().slice(0, 1200) })).filter((x) => x.text).slice(0, 3);
  return { status: 200, body: { variants, model: r.model } };
}

export async function edit(b: Any): Promise<{ status: number; body: Any }> {
  const text = String(b.text || "").trim().slice(0, 2000), instruction = String(b.instruction || "").trim().slice(0, 200);
  if (!text || !instruction) return { status: 400, body: { error: "empty" } };
  const why: string[] = [];
  const r = await groqJson(editSys(String(b.channel || "")), `[원문]\n${text}\n\n[요청]\n${instruction}`, (o) => typeof o.text === "string" && !!o.text.trim(), why);
  if (!r) return { status: 502, body: { error: "ai", why } };
  return { status: 200, body: { text: fix(String(r.obj.text)).trim().slice(0, 2000), model: r.model } };
}
