// sms-ingest — SoCool / SIM Tools 앱이 휴대폰 수신 문자(SMS/MMS)를 올리는 쓰기 전용 창구.
// 인증: 헤더 x-sms-ingest-key == 시크릿 SMS_INGEST_KEY (Edge Function 시크릿, 없으면 Supabase Vault 의 같은 이름) (앱에는 들어 있지 않고, 폰에서 '활성화 코드'로 한 번 입력)
// 요청: POST { device?: string, rows: Row[] }   (rows 비우면 키 확인만)
// 응답: { ok, received, inserted }  — 저장된 문자는 절대 돌려주지 않는다(이 키로는 읽을 수 없음).
import { createClient } from "npm:@supabase/supabase-js@2";

const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "*", "Access-Control-Allow-Methods": "POST,OPTIONS" };
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...cors, "Content-Type": "application/json" } });
const db = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
// deno-lint-ignore no-explicit-any
type Any = Record<string, any>;

const enc = new TextEncoder();
async function sha256(s: string) {
  const d = new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(s)));
  return [...d].map((b) => b.toString(16).padStart(2, "0")).join("");
}
async function keyOk(given: string, want: string | undefined) {
  if (!want || want.length < 16 || !given) return false;
  const [a, b] = await Promise.all([sha256(given), sha256(want)]);
  let x = 0; for (let i = 0; i < a.length; i++) x |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return x === 0;
}
// 키 확인: Edge Function 시크릿(Deno.env)이 있으면 그것으로, 없으면 Supabase Vault(public.sms_key_ok, service role 전용 RPC)로.
async function auth(given: string, name: string): Promise<"ok" | "bad" | "none"> {
  const env = Deno.env.get(name);
  if (env) return (await keyOk(given, env)) ? "ok" : "bad";
  if (!given || given.length < 16) return "bad";
  const { data, error } = await db.rpc("sms_key_ok", { p_name: name, p_given: given });
  if (error) return "none";
  return data === true ? "ok" : "bad";
}
const str = (v: unknown, max: number) => (v == null ? null : String(v).slice(0, max));
const int = (v: unknown) => { const n = Number(v); return Number.isFinite(n) && v !== null && v !== "" ? Math.trunc(n) : null; };
const ms = (v: unknown) => { const n = Number(v); return Number.isFinite(n) && n > 946684800000 && n < 4102444800000 ? n : null; };   // 2000~2100년

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return json({ error: "method" }, 405);
  const st = await auth(req.headers.get("x-sms-ingest-key") || "", "SMS_INGEST_KEY");
  if (st === "none") return json({ error: "not configured" }, 503);
  if (st !== "ok") return json({ error: "forbidden" }, 403);

  let b: Any; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
  const list = Array.isArray(b?.rows) ? b.rows : [];
  if (list.length > 500) return json({ error: "too many rows (max 500)" }, 413);
  const device = str(b?.device, 64);

  const rows: Any[] = [];
  for (const r of list) {
    const kind = r?.kind === "mms" ? "mms" : "sms";
    const sender = String(r?.sender ?? "").trim().slice(0, 64);
    const body = String(r?.body ?? "").replace(/\r\n/g, "\n").trim().slice(0, 20000);
    const recv = ms(r?.received_at), sent = ms(r?.sent_at);
    if (!sender || !recv) continue;
    // SMS: 실시간 수신(문자센터 시각)과 문자함 동기화(date_sent)가 같은 값이 되도록 '발신 시각(초)'을 기준으로 삼는다
    const basis = Math.floor((kind === "sms" && sent ? sent : recv) / 1000);
    // +82 10-1234-5678 과 010-1234-5678 을 같은 번호로 본다(실시간 수신과 문자함 표기가 다를 수 있음)
    let digits = sender.replace(/[^0-9A-Za-z]/g, "");
    if (/^82\d{8,10}$/.test(digits)) digits = "0" + digits.slice(2);
    const extra = kind === "mms" ? "|" + String(r?.mms_id ?? "").slice(0, 200) : "";
    rows.push({
      msg_hash: await sha256(`${kind}|${digits}|${basis}|${body}${extra}`),
      kind, sender, body,
      subject: str(r?.subject, 500),
      has_attachment: !!r?.has_attachment,
      received_at: new Date(recv).toISOString(),
      sent_at: sent ? new Date(sent).toISOString() : null,
      sim_slot: int(r?.sim_slot),
      subscription_id: int(r?.subscription_id),
      recipient: str(r?.recipient, 32),
      is_esim: typeof r?.is_esim === "boolean" ? r.is_esim : null,
      carrier: str(r?.carrier, 64),
      source: r?.source === "realtime" ? "realtime" : "sync",
      device,
    });
  }
  // 한 요청 안의 중복도 정리
  const uniq = [...new Map(rows.map((r) => [r.msg_hash, r])).values()];
  if (!uniq.length) return json({ ok: true, received: list.length, inserted: 0 });

  const { data, error } = await db.from("sms_messages").upsert(uniq, { onConflict: "msg_hash", ignoreDuplicates: true }).select("id");
  if (error) return json({ error: "db", detail: error.message }, 500);
  return json({ ok: true, received: list.length, inserted: data?.length ?? 0 });
});
