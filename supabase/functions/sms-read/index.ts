// sms-read — 외부(피클 등)가 저장된 수신 문자를 주기적으로 가져가는 읽기 전용 창구.
// 인증: 헤더 x-sms-read-key == 시크릿 SMS_READ_KEY (Edge Function 시크릿, 없으면 Supabase Vault 의 같은 이름) (앱에는 절대 넣지 않는다)
// 요청: GET  ?after_id=<마지막으로 받은 id>&limit=<1~500, 기본 100>&since=<ISO 시각>&sender=<발신번호 일부>&slot=<0|1>&esim=<true|false>
//       또는 POST 같은 이름의 JSON 본문
// 응답: { ok, count, rows:[...](id 오름차순), next_after_id }  → 다음 조회 때 after_id=next_after_id 로 부르면 새 문자만 온다.
import { createClient } from "npm:@supabase/supabase-js@2";

const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "*", "Access-Control-Allow-Methods": "GET,POST,OPTIONS" };
const json = (o: unknown, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { ...cors, "Content-Type": "application/json", "Cache-Control": "no-store" } });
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
const COLS = "id,kind,sender,body,subject,has_attachment,received_at,sent_at,sim_slot,subscription_id,recipient,is_esim,carrier,source,created_at";

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "GET" && req.method !== "POST") return json({ error: "method" }, 405);
  const st = await auth(req.headers.get("x-sms-read-key") || "", "SMS_READ_KEY");
  if (st === "none") return json({ error: "not configured" }, 503);
  if (st !== "ok") return json({ error: "forbidden" }, 403);

  let p: Any = Object.fromEntries(new URL(req.url).searchParams);
  if (req.method === "POST") { try { p = { ...p, ...(await req.json()) }; } catch { /* 쿼리만 사용 */ } }

  const after = Math.max(0, Math.trunc(Number(p.after_id) || 0));
  const limit = Math.min(500, Math.max(1, Math.trunc(Number(p.limit) || 100)));
  let q = db.from("sms_messages").select(COLS).gt("id", after).order("id", { ascending: true }).limit(limit);
  if (p.since) { const t = new Date(String(p.since)); if (!isNaN(t.getTime())) q = q.gte("received_at", t.toISOString()); }
  if (p.sender) q = q.ilike("sender", `%${String(p.sender).replace(/[%_,()]/g, "").slice(0, 32)}%`);
  if (p.slot !== undefined && p.slot !== "") { const s = Math.trunc(Number(p.slot)); if (Number.isFinite(s)) q = q.eq("sim_slot", s); }
  if (p.esim === "true" || p.esim === true) q = q.eq("is_esim", true);
  if (p.esim === "false" || p.esim === false) q = q.eq("is_esim", false);

  const { data, error } = await q;
  if (error) return json({ error: "db", detail: error.message }, 500);
  const rows = data ?? [];
  return json({ ok: true, count: rows.length, rows, next_after_id: rows.length ? rows[rows.length - 1].id : after });
});
