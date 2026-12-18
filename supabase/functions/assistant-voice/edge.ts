// Microsoft Edge 읽어주기(무료) 음성합성 — 서버(Deno)에서 WebSocket 으로 받아 mp3 로 돌려준다.
// 브라우저는 Origin/Sec-MS-GEC 헤더를 못 붙이고 앱 WebView 에도 네이티브 브리지가 없어 서버가 중계한다.
const TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
const WIN_EPOCH = 11644473600;
export const EDGE_VOICES: Record<string, string> = {
  sunhi: "Microsoft Server Speech Text to Speech Voice (ko-KR, SunHiNeural)",
  injoon: "Microsoft Server Speech Text to Speech Voice (ko-KR, InJoonNeural)",
};
// 버전 번호는 가끔 거절될 수 있어 몇 개를 차례로 시도한다
const VERSIONS = ["143.0.3650.75", "140.0.3485.14", "130.0.2849.68"];
const hex = (b: ArrayBuffer) => [...new Uint8Array(b)].map((x) => x.toString(16).padStart(2, "0")).join("").toUpperCase();
async function gec(skewSec: number): Promise<string> {
  let t = Math.floor(Date.now() / 1000 + skewSec) + WIN_EPOCH;
  t -= t % 300;
  const ticks = BigInt(t) * 10000000n;   // 1.3e17 은 Number 정밀도(2^53)를 넘으므로 BigInt
  return hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(`${ticks}${TOKEN}`)));
}
const esc = (s: string) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;").replace(/'/g, "&apos;");
const stamp = () => new Date().toUTCString().replace(/^(\w+), (\d+) (\w+) (\d+) ([\d:]+) GMT$/, "$1 $3 $2 $4 $5 GMT+0000 (Coordinated Universal Time)");
const uid = () => crypto.randomUUID().replace(/-/g, "");

// Supabase Edge 런타임의 WebSocket 은 헤더(Origin 등)를 못 붙이므로, TLS 소켓 위에 WebSocket 핸드셰이크·프레임을 직접 구현한다.
const enc = new TextEncoder(), dec = new TextDecoder();
const cat = (a: Uint8Array, b: Uint8Array) => { const o = new Uint8Array(a.length + b.length); o.set(a); o.set(b, a.length); return o; };
function indexOfCrlf2(b: Uint8Array): number { for (let i = 0; i + 3 < b.length; i++) if (b[i] === 13 && b[i + 1] === 10 && b[i + 2] === 13 && b[i + 3] === 10) return i; return -1; }
function frame(op: number, payload: Uint8Array): Uint8Array {
  const n = payload.length, hl = n < 126 ? 2 : n < 65536 ? 4 : 10, out = new Uint8Array(hl + 4 + n), mask = crypto.getRandomValues(new Uint8Array(4));
  out[0] = 0x80 | op;
  if (n < 126) out[1] = 0x80 | n; else if (n < 65536) { out[1] = 0x80 | 126; out[2] = n >> 8; out[3] = n & 255; } else { out[1] = 0x80 | 127; new DataView(out.buffer).setBigUint64(2, BigInt(n)); }
  out.set(mask, hl); for (let i = 0; i < n; i++) out[hl + 4 + i] = payload[i] ^ mask[i & 3];
  return out;
}
async function once(text: string, voice: string, rate: string, ver: string, skew: number, timeoutMs: number): Promise<Uint8Array> {
  const major = ver.split(".")[0], g = await gec(skew);
  const path = `/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=${TOKEN}&ConnectionId=${uid()}&Sec-MS-GEC=${g}&Sec-MS-GEC-Version=1-${ver}`;
  const key = btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(16))));
  const conn = await Deno.connectTls({ hostname: "speech.platform.bing.com", port: 443 });
  const tm = setTimeout(() => { try { conn.close(); } catch { /* */ } }, timeoutMs);
  try {
    await conn.write(enc.encode([
      `GET ${path} HTTP/1.1`, "Host: speech.platform.bing.com", "Upgrade: websocket", "Connection: Upgrade", `Sec-WebSocket-Key: ${key}`, "Sec-WebSocket-Version: 13",
      "Pragma: no-cache", "Cache-Control: no-cache", "Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold",
      `User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${major}.0.0.0 Safari/537.36 Edg/${major}.0.0.0`,
      "Accept-Language: en-US,en;q=0.9", `Cookie: muid=${uid().toUpperCase()};`, "", "",
    ].join("\r\n")));
    let buf = new Uint8Array(0);
    const rd = async () => { const t = new Uint8Array(32768); const n = await conn.read(t); if (n === null) throw new Error("closed"); buf = cat(buf, t.subarray(0, n)); };
    for (;;) { if (indexOfCrlf2(buf) >= 0) break; await rd(); }
    const hi = indexOfCrlf2(buf), head = dec.decode(buf.subarray(0, hi)); buf = buf.subarray(hi + 4);
    if (!/^HTTP\/1\.1 101/.test(head)) throw new Error("handshake " + head.split("\r\n")[0].slice(0, 40));
    const need = async (n: number) => { while (buf.length < n) await rd(); };
    await conn.write(frame(1, enc.encode(`X-Timestamp:${stamp()}\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}\r\n`)));
    await conn.write(frame(1, enc.encode(`X-RequestId:${uid()}\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:${stamp()}Z\r\nPath:ssml\r\n\r\n<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='ko-KR'><voice name='${voice}'><prosody pitch='+0Hz' rate='${rate}' volume='+0%'>${esc(text)}</prosody></voice></speak>`)));
    const parts: Uint8Array[] = []; let msgOp = 0, msg = new Uint8Array(0);
    for (;;) {
      await need(2);
      const fin = (buf[0] & 0x80) !== 0, op = buf[0] & 15; let len = buf[1] & 127, off = 2;
      if (len === 126) { await need(4); len = (buf[2] << 8) | buf[3]; off = 4; } else if (len === 127) { await need(10); len = Number(new DataView(buf.buffer, buf.byteOffset).getBigUint64(2)); off = 10; }
      await need(off + len);
      const payload = buf.slice(off, off + len); buf = buf.subarray(off + len);
      if (op === 8) break;
      if (op === 9) { await conn.write(frame(10, payload)); continue; }
      if (op === 10) continue;
      if (op !== 0) { msgOp = op; msg = payload; } else msg = cat(msg, payload);
      if (!fin) continue;
      if (msgOp === 1) { if (dec.decode(msg).includes("Path:turn.end")) break; }
      else if (msgOp === 2 && msg.length > 2) {
        const hl = (msg[0] << 8) | msg[1], h = dec.decode(msg.subarray(2, 2 + hl));
        if (h.includes("Path:audio")) { const body = msg.subarray(2 + hl); if (body.length) parts.push(body.slice()); }
      }
    }
    const n = parts.reduce((a, p) => a + p.length, 0); if (!n) throw new Error("empty");
    const o = new Uint8Array(n); let i = 0; for (const p of parts) { o.set(p, i); i += p.length; }
    return o;
  } finally { clearTimeout(tm); try { conn.close(); } catch { /* */ } }
}

let skew = 0, goodVer = "";
export async function edgeTts(text: string, who: string, rate = "+0%", timeoutMs = 8000): Promise<{ mp3: Uint8Array; voice: string }> {
  const name = who === "injoon" ? "injoon" : "sunhi";
  const rt = /^[+-]\d{1,2}%$/.test(rate) ? rate : "+0%";
  let last: unknown = null; const t0 = Date.now();
  for (const ver of goodVer ? [goodVer] : VERSIONS) {
    const left = timeoutMs - (Date.now() - t0); if (left < 1500) break;
    try { const mp3 = await once(text, EDGE_VOICES[name], rt, ver, skew, left); goodVer = ver; return { mp3, voice: name }; } catch (e) { last = e; goodVer = ""; }
  }
  throw last || new Error("edge");
}
