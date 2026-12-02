/* SIM Tools 기기 간 동기화 (런처 전용)
   같은 주소(origin)의 모든 도구 데이터 — IndexedDB(simmemo·simphone·simaitel·simcalendar·simassistant·simmap)와 설정(localStorage)을 모바일↔PC로 맞춘다.
   한쪽이 QR을 보여주고 다른 쪽이 찍으면, QR 안의 일회용 키로 데이터를 압축·암호화해 임시 우편함(assistant-sync, 10분 뒤 삭제)으로 주고받는다. 서버는 키를 몰라 내용을 읽을 수 없다.
   합치기: 마지막 동기화 이후의 변화를 기준(base)으로 3-way 병합 — 한쪽만 지운 항목은 지우고, 양쪽이 고친 항목은 더 최근 수정본을 남기며, 지운 쪽과 고친 쪽이 갈리면 고친 쪽을 남긴다. */
(() => {
  const URL_ = 'https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/assistant-sync';
  const DBS = ['simmemo', 'simphone', 'simaitel', 'simcalendar', 'simassistant', 'simorch-img', 'simmap'];
  const BG = /[?&]bg=1/.test((document.currentScript && document.currentScript.src) || '');   // 도구 화면에서 불러오면 화면 없이 계정 동기화만 한다
  const LS_JSON = ['onlineTv.v1', 'simcal_types', 'simmsg_opts', 'simmsg_sender', 'simorch.v1', 'simorch.q.v1', 'simorch.set.v1', 'simkbo.team', 'simbrief.v1', 'simkbo.asked', 'simradio.v1', 'simcalc.v1', 'SIMPH_CARDOPT', 'SIMAS_AUTOSEND', 'SIMAS_TTS', 'SIMAS_WAKE', 'simtools_order', 'simpad.v1', 'simteams.v1', 'simprice.v1', 'simmirror.v1', 'simrecipe.v1'], LS_FILL = ['SIMAS_AI_PHONE', 'S1_KAKAO_MAP_KEY'], LS_KB = 'simas_memory', LS_PM = 'simas_pmem', LS_CALL = 'simas_lastcall', BASE_KEY = 'SIM_SYNC_BASE', CHUNK = 380000;
  const $ = id => document.getElementById(id);
  const esc = s => String(s == null ? '' : s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  const lget = k => { try { return localStorage.getItem(k); } catch (e) { return null; } };
  const lset = (k, v) => { try { localStorage.setItem(k, v); } catch (e) {} };
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const hash = v => { const s = v == null ? '' : typeof v === 'string' ? v : JSON.stringify(v); let a = 0x811c9dc5, b = 5381; for (let i = 0; i < s.length; i++) { const c = s.charCodeAt(i); a = Math.imul(a ^ c, 16777619) >>> 0; b = (Math.imul(b, 33) + c) >>> 0; } return a.toString(16) + b.toString(16) + s.length.toString(16); };
  const TSF = ['updated', 'updated_at', 'updatedAt', 'modified', 'at', 'created', 'created_at'];
  const ts = r => { for (const f of TSF) { const v = r && r[f]; if (v == null) continue; const n = typeof v === 'number' ? v : Date.parse(v); if (n > 0) return n; } return 0; };

  /* ── 암호·압축·전송 ── */
  const b64 = u => { let s = ''; for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000)); return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); };
  const unb64 = t => { const s = atob(String(t).replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - String(t).length % 4) % 4)), u = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) u[i] = s.charCodeAt(i); return u; };
  const aes = raw => crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['encrypt', 'decrypt']);
  const pipe = async (u, S) => { const s = new S('gzip'), w = s.writable.getWriter(); w.write(u); w.close(); return new Uint8Array(await new Response(s.readable).arrayBuffer()); };
  async function pack(raw, obj) {
    let u = new TextEncoder().encode(JSON.stringify(obj)), flag = 0;
    if (typeof CompressionStream !== 'undefined') { try { u = await pipe(u, CompressionStream); flag = 1; } catch (e) {} }
    const p = new Uint8Array(u.length + 1); p[0] = flag; p.set(u, 1);
    const iv = crypto.getRandomValues(new Uint8Array(12)), ct = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, await aes(raw), p)), o = new Uint8Array(12 + ct.length); o.set(iv); o.set(ct, 12);
    return b64(o);
  }
  async function unpack(raw, s) {
    const u = unb64(s), pt = new Uint8Array(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: u.slice(0, 12) }, await aes(raw), u.slice(12)));
    let body = pt.slice(1); if (pt[0] === 1) body = await pipe(body, DecompressionStream);
    return JSON.parse(new TextDecoder().decode(body));
  }
  async function call(b) {
    const ctl = new AbortController(), to = setTimeout(() => ctl.abort(), 30000);
    try { const r = await fetch(URL_, { method: 'POST', signal: ctl.signal, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(b) }); const j = await r.json().catch(() => ({})); if (!r.ok) throw new Error(j.error || 'http ' + r.status); return j; }
    catch (e) { throw e && e.name === 'AbortError' ? new Error('응답이 늦어요') : e; } finally { clearTimeout(to); }
  }
  async function upload(sid, who, raw, obj, onP) {
    const s = await pack(raw, obj), n = Math.max(1, Math.ceil(s.length / CHUNK));
    if (n > 40) throw new Error('데이터가 너무 커요 (노트 이미지가 많아요)');
    for (let i = 0; i < n; i++) { await call({ op: 'put', sid, who, seq: i, total: n, blob: s.slice(i * CHUNK, (i + 1) * CHUNK) }); if (onP) onP(i + 1, n); }
  }
  async function download(sid, who, raw, onP) {   // 모든 조각이 올라오기 전이면 null
    const j = await call({ op: 'get', sid, who, seq: 0 }); if (!j.blob) return null;
    let s = j.blob; for (let i = 1; i < j.total; i++) { const k = await call({ op: 'get', sid, who, seq: i }); if (!k.blob) return null; s += k.blob; if (onP) onP(i + 1, j.total); }
    return unpack(raw, s);
  }

  /* ── 저장소 읽기·쓰기 ── */
  const openRO = name => new Promise(res => { let r; try { r = indexedDB.open(name); } catch (e) { return res(null); } r.onupgradeneeded = () => { try { r.transaction.abort(); } catch (e) {} }; r.onerror = () => res(null); r.onblocked = () => res(null); r.onsuccess = () => res(r.result); });
  async function collect() {
    const snap = { idb: {}, ls: {} };
    for (const name of DBS) {
      const db = await openRO(name); if (!db) continue;
      const d = {};
      for (const sn of [...db.objectStoreNames]) {
        try {
          const st = db.transaction(sn, 'readonly').objectStore(sn), kp = st.keyPath; if (typeof kp !== 'string') continue;
          const rows = await new Promise((ok, no) => { const q = st.getAll(); q.onsuccess = () => ok(q.result); q.onerror = () => no(q.error); });
          d[sn] = { kp, rows: rows.filter(r => r && r[kp] != null).map(r => JSON.parse(JSON.stringify(r))) };
        } catch (e) {}
      }
      db.close(); if (Object.keys(d).length) snap.idb[name] = d;
    }
    [...LS_JSON, ...LS_FILL, LS_KB, LS_PM, LS_CALL].forEach(k => { const v = lget(k); if (v != null) snap.ls[k] = v; });
    return snap;
  }
  const hashes = snap => { const m = {}; for (const d in snap.idb) for (const s in snap.idb[d]) { const { kp, rows } = snap.idb[d][s]; rows.forEach(r => { m[d + '/' + s + '/' + r[kp]] = hash(r); }); } for (const k in snap.ls) m['ls/' + k] = hash(snap.ls[k]); return m; };
  const getBase = () => { try { return JSON.parse(lget(BASE_KEY) || '{}') || {}; } catch (e) { return {}; } };
  const openRW = (name, spec) => new Promise(res => {   // 없으면 버전 1로 만든다(다른 도구도 버전 1로 연다). 이미 있는 DB의 버전은 올리지 않는다.
    let r; try { r = indexedDB.open(name, 1); } catch (e) { return res(null); }
    r.onupgradeneeded = () => { for (const s in spec) if (!r.result.objectStoreNames.contains(s)) r.result.createObjectStore(s, { keyPath: spec[s].kp }); };
    r.onsuccess = () => { r.result.onversionchange = () => r.result.close(); res(r.result); }; r.onerror = () => res(null); r.onblocked = () => res(null);
  });
  async function apply(F, local) {   // F: 최종 상태. local: 적용 전 이 기기 상태. 바뀐 건수를 돌려준다
    const st = { put: 0, del: 0 };
    for (const name in F.idb) {
      const db = await openRW(name, F.idb[name]); if (!db) continue;
      for (const sn in F.idb[name]) {
        if (!db.objectStoreNames.contains(sn)) continue;
        const { kp, rows } = F.idb[name][sn], cur = new Map(((local.idb[name] || {})[sn] || { rows: [] }).rows.map(r => [r[kp], hash(r)])), keep = new Set(rows.map(r => r[kp]));
        await new Promise(ok => {
          const tx = db.transaction(sn, 'readwrite'), os = tx.objectStore(sn);
          rows.forEach(r => { if (cur.get(r[kp]) !== hash(r)) { os.put(r); st.put++; } });
          [...cur.keys()].forEach(k => { if (!keep.has(k)) { os.delete(k); st.del++; } });
          tx.oncomplete = ok; tx.onerror = ok; tx.onabort = ok;
        });
      }
      db.close();
    }
    for (const k in F.ls) if (F.ls[k] !== lget(k)) { lset(k, F.ls[k]); st.put++; }
    return st;
  }

  /* ── 병합 (3-way) ── */
  const GROUPS = [['집', '우리집', '본가', '내집'], ['사무실', '회사', '직장', '일터'], ['어머니댁', '어머님댁', '엄마집', '어머니집', '엄마네', '친정', '친정집'], ['아버지댁', '아버님댁', '아빠집', '아버지집'], ['부모님댁', '부모님집'], ['처갓집', '장인댁', '시댁']];
  const canon = s => { const k = String(s || '').replace(/\s+/g, '').replace(/^(우리|내)(?=.)/, '').replace(/(의)?(주소|위치)$/, '').replace(/(으로|에서|은|는|이|가|을|를)$/, ''); for (const g of GROUPS) if (g.includes(k) || g.includes('우리' + k)) return g[0]; return k; };
  function mergeKB(ls, ps) {   // 어시스턴트 기억 공간: 항목별 최신 + 삭제 표시
    let l = {}, p = {}; try { l = JSON.parse(ls || '{}') || {}; } catch (e) {} try { p = JSON.parse(ps || '{}') || {}; } catch (e) {}
    const cut = new Date(Date.now() - 90 * 864e5).toISOString(), del = {};
    for (const src of [l.del || {}, p.del || {}]) for (const k in src) if (String(src[k]) > cut && (!del[k] || src[k] > del[k])) del[k] = src[k];
    const out = { del, counts: {} };
    for (const t of ['places', 'facts']) {
      const byId = new Map(); for (const it of [...(l[t] || []), ...(p[t] || [])]) { if (!it || !it.id) continue; const o = byId.get(it.id); if (!o || String(it.at) > String(o.at)) byId.set(it.id, it); }
      const byKey = new Map();
      for (const it of byId.values()) { if (del[it.id] && del[it.id] > String(it.at)) continue; const k = (t === 'places' ? canon(it.name) : (it.key ? canon(it.key) : '')) || 'id:' + it.id, o = byKey.get(k); if (!o || String(it.at) > String(o.at) || (it.at === o.at && it.id > o.id)) byKey.set(k, it); }
      out[t] = [...byKey.values()].sort((a, b) => String(a.at).localeCompare(String(b.at)) || String(a.id).localeCompare(String(b.id)));
    }
    for (const src of [l.counts || {}, p.counts || {}]) for (const k in src) { const c = src[k] || {}, o = out.counts[k] || { n: 0, no: 0 }; out.counts[k] = { n: Math.max(o.n || 0, c.n || 0), no: Math.max(o.no || 0, c.no || 0) }; }
    return JSON.stringify(out);
  }
  function pick(l, p, bl, bp) {   // 한 항목의 3-way 결정. undefined = 삭제
    const hl = l === undefined ? null : hash(l), hp = p === undefined ? null : hash(p);
    if (l !== undefined && p !== undefined) {
      if (hl === hp) return l;
      const tl = ts(l), tp = ts(p); if (tl && tp && tl !== tp) return tl > tp ? l : p;
      const cl = hl !== bl, cp = hp !== bp; return cp && !cl ? p : l;
    }
    if (l !== undefined) return bp !== undefined && hl === bl ? undefined : l;   // 상대가 지움(내가 안 고쳤으면 삭제)
    if (p !== undefined) return bl !== undefined && hp === bp ? undefined : p;   // 내가 지움
    return undefined;
  }
  /* 어시스턴트 개인 기억(프로필·가족·상황·대화 요약): 양쪽 내용을 합친다. 같은 칸은 이 기기 값을 우선한다. */
  function mergePM(l, p) {
    let a, b; try { a = JSON.parse(l) || {}; b = JSON.parse(p) || {}; } catch (e) { return l || p; }
    const uni = (x, y, key, n) => { const seen = new Set(), o = []; [].concat(x || [], y || []).forEach(v => { const k = key(v); if (k && !seen.has(k)) { seen.add(k); o.push(v); } }); return n ? o.slice(-n) : o; };
    return JSON.stringify({ prof: Object.assign({}, b.prof || {}, a.prof || {}), fam: uni(a.fam, b.fam, f => (f.rel || '') + '|' + (f.name || '')), situ: uni(b.situ, a.situ, s => (s.date || '') + '|' + (s.text || ''), 40), summ: uni(b.summ, a.summ, s => s.text, 12), onb: Object.assign({}, b.onb || {}, a.onb || {}) });
  }
  function merge(L, P, bl, bp) {
    const F = { idb: {}, ls: {} };
    const names = new Set([...Object.keys(L.idb), ...Object.keys(P.idb)]);
    for (const d of names) for (const s of new Set([...Object.keys(L.idb[d] || {}), ...Object.keys(P.idb[d] || {})])) {
      const ls_ = (L.idb[d] || {})[s], ps_ = (P.idb[d] || {})[s], kp = (ls_ || ps_).kp;
      const lm = new Map(((ls_ && ls_.rows) || []).map(r => [String(r[kp]), r])), pm = new Map(((ps_ && ps_.rows) || []).map(r => [String(r[kp]), r])), rows = [];
      for (const k of new Set([...lm.keys(), ...pm.keys()])) { const fk = d + '/' + s + '/' + k, r = pick(lm.get(k), pm.get(k), bl[fk], bp[fk]); if (r !== undefined) rows.push(r); }
      (F.idb[d] = F.idb[d] || {})[s] = { kp, rows };
    }
    for (const k of new Set([...Object.keys(L.ls), ...Object.keys(P.ls)])) {
      const l = L.ls[k], p = P.ls[k];
      if (k === LS_KB) F.ls[k] = l != null && p != null ? mergeKB(l, p) : (l != null ? l : p);
      else if (k === LS_PM) F.ls[k] = l != null && p != null ? mergePM(l, p) : (l != null ? l : p);
      else if (LS_FILL.includes(k)) F.ls[k] = l || p;
      else { const r = pick(l, p, bl['ls/' + k], bp['ls/' + k]); if (r !== undefined) F.ls[k] = r; }
    }
    return F;
  }

  /* ── 화면 ── */
  let ov = null, abort = null;
  const close = () => { if (abort) { abort(); abort = null; } if (ov) { ov.remove(); ov = null; } };
  function modal(title, html) {
    if (abort) { abort(); abort = null; }
    if (!ov) { ov = document.createElement('div'); ov.id = 'syov'; ov.style.cssText = 'position:fixed;inset:0;z-index:99;background:#000a;display:flex;justify-content:center;padding:16px;overflow-y:auto;overscroll-behavior:contain'; document.body.appendChild(ov); }
    ov.innerHTML = '<div style="background:var(--panel);border:1px solid var(--line);border-radius:16px;padding:18px;max-width:400px;width:100%;margin:auto"><b style="font-size:16px">' + esc(title) + '</b><div id="syBody" style="margin-top:10px;font-size:14px;line-height:1.6">' + html + '</div></div>';
    return ov.querySelector('#syBody');
  }
  const sub = 'color:var(--sub);font-size:12.5px';
  const okBtn = 'margin-top:12px;text-align:right';
  function done(st, back) {
    const b = modal('동기화 완료', '<p>' + (st.put || st.del ? '받은 항목 ' + st.put + '건 반영' + (st.del ? ', 삭제 ' + st.del + '건' : '') + '했어요.' : '두 기기의 데이터가 이미 같아요.') + '</p><p style="' + sub + ';margin-top:6px">메모·연락처·일정·알람·AI-Tel·어시스턴트 기억·TV 설정이 맞춰졌어요. 다른 도구가 열려 있으면 새로고침해 주세요.</p><div style="' + okBtn + '"><button id="syOk">확인</button></div>');
    b.querySelector('#syOk').onclick = close;
  }
  function fail(msg) { const b = modal('동기화 실패', '<p>' + esc(msg) + '</p><div style="' + okBtn + '"><button id="syOk">닫기</button></div>'); b.querySelector('#syOk').onclick = close; }
  const loadQR = () => window.qrcode ? Promise.resolve() : new Promise((ok, no) => { const s = document.createElement('script'); s.src = 'qr.min.js'; s.onload = ok; s.onerror = () => no(new Error('QR 모듈을 불러오지 못했어요')); document.head.appendChild(s); });
  const parse = s => { const m = String(s || '').match(/([0-9a-f]{32})\.([A-Za-z0-9_-]{43})/); return m ? { sid: m[1], key: unb64(m[2]) } : null; };
  const prog = t => { const e = document.getElementById('syMsg'); if (e) e.textContent = t; };

  async function show() {   // 이 기기가 QR을 보여주고 상대가 찍기를 기다린다
    try {
      await loadQR();
      const a = crypto.getRandomValues(new Uint8Array(16)), key = crypto.getRandomValues(new Uint8Array(32)), sid = [...a].map(x => x.toString(16).padStart(2, '0')).join('');
      modal('동기화 준비 중…', '<p id="syMsg">이 기기의 데이터를 모으는 중…</p>');
      const local = await collect(), mine = { v: 2, idb: local.idb, ls: local.ls, base: getBase() };
      await upload(sid, 'a', key, mine, (i, n) => prog('올리는 중 ' + i + '/' + n));
      const url = location.origin + location.pathname.replace(/[^/]*$/, 'index.html') + '#sync=' + sid + '.' + b64(key), q = qrcode(0, 'M'); q.addData(url); q.make();
      const b = modal('다른 기기로 QR 찍기', '<p>동기화할 다른 기기의 <b>카메라</b>(또는 런처의 QR 스캔)로 아래 QR을 찍어 주세요. 10분 안에 찍어야 해요.</p><div style="background:#fff;padding:10px;border-radius:10px;margin:10px auto;width:max-content;max-width:100%">' + q.createSvgTag({ cellSize: 5, margin: 0, scalable: true }) + '</div><p id="syMsg" style="' + sub + ';text-align:center">상대 기기를 기다리는 중…</p><div style="margin-top:10px;text-align:right"><button id="syX">취소</button></div>');
      const svg = b.querySelector('svg'); if (svg) { svg.style.width = '240px'; svg.style.height = '240px'; }
      /* 같은 폰의 옛 앱 → 새 앱처럼 QR을 찍을 수 없을 때: 코드를 복사해 상대 기기의 '기기 동기화' 칸에 붙여넣는다 */
      try {
        const box = document.createElement('div'); box.style.cssText = 'margin-top:10px';
        box.innerHTML = '<div style="' + sub + '">QR을 찍을 수 없다면 이 코드를 복사해서 다른 앱의 <b>기기 동기화 → 코드 붙여넣기</b> 칸에 넣어 주세요.</div><input id="syCode" readonly style="width:100%;margin-top:6px;font-size:12px" value="' + esc(url) + '"><div style="margin-top:6px"><button id="syCp">📋 코드 복사</button></div>';
        b.appendChild(box);
        b.querySelector('#syCp').onclick = async () => { const i = b.querySelector('#syCode'); try { await navigator.clipboard.writeText(i.value); } catch (e) { i.select(); try { document.execCommand('copy'); } catch (e2) {} } b.querySelector('#syCp').textContent = '✓ 복사했어요'; };
      } catch (e) {}
      b.querySelector('#syX').onclick = () => { call({ op: 'done', sid }).catch(() => {}); close(); };
      let stop = false; abort = () => { stop = true; call({ op: 'done', sid }).catch(() => {}); };
      const end = Date.now() + 10 * 60e3;
      while (!stop && Date.now() < end) {
        await sleep(2000); if (stop) return;
        let F; try { F = await download(sid, 'b', key, (i, n) => prog('받는 중 ' + i + '/' + n)); } catch (e) { if (e.message === 'gone') break; if (/Operation|decrypt/i.test(e.message || '') || e.name === 'OperationError') return fail('데이터를 풀지 못했어요. 처음부터 다시 해 주세요.'); continue; }
        if (F) { abort = null; prog('적용하는 중…'); const st = await apply(F, local); lset(BASE_KEY, JSON.stringify(hashes(F))); call({ op: 'done', sid }).catch(() => {}); return done(st); }
      }
      if (!stop) fail('시간이 지나 연결이 끊겼어요. 다시 시도해 주세요.');
    } catch (e) { fail('동기화를 시작하지 못했어요 (' + (e.message || e) + ')'); }
  }
  async function join(code) {   // QR을 찍은 기기: 상대 데이터를 받아 합친 뒤 결과를 돌려보낸다
    const c = parse(code); if (!c) return fail('QR 코드를 읽지 못했어요. 다시 찍어 주세요.');
    modal('동기화 중…', '<p id="syMsg">상대 기기의 데이터를 받는 중…</p>');
    try {
      let P; try { P = await download(c.sid, 'a', c.key, (i, n) => prog('받는 중 ' + i + '/' + n)); } catch (e) { if (e.message === 'gone') throw e; throw new Error('QR 키가 맞지 않거나 데이터가 손상됐어요'); }
      if (!P || P.v !== 2) throw new Error('gone');
      prog('합치는 중…'); const L = await collect(), F = merge(L, P, getBase(), P.base || {});
      const st = await apply(F, L); lset(BASE_KEY, JSON.stringify(hashes(F)));
      await upload(c.sid, 'b', c.key, { v: 2, idb: F.idb, ls: F.ls }, (i, n) => prog('돌려보내는 중 ' + i + '/' + n));
      done(st);
    } catch (e) { fail(e.message === 'gone' ? 'QR 유효시간(10분)이 지났거나 이미 사용됐어요. 상대 기기에서 QR을 다시 만들어 주세요.' : '동기화하지 못했어요 (' + (e.message || e) + ')'); }
  }
  async function scan() {
    if (!('BarcodeDetector' in window) || !navigator.mediaDevices) return fail('이 브라우저는 앱 안 스캔을 지원하지 않아요. 기기의 기본 카메라 앱으로 QR을 찍으면 이 앱이 열려요.');
    let st = null, stop = false;
    try {
      st = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' } });
      const b = modal('QR 스캔', '<video id="syV" playsinline muted style="width:100%;border-radius:10px;background:#000"></video><p style="' + sub + ';margin-top:6px">상대 기기 화면의 QR을 비춰 주세요.</p><div style="margin-top:10px;text-align:right"><button id="syX">취소</button></div>');
      const v = b.querySelector('#syV'); v.srcObject = st; await v.play();
      const stopAll = () => { stop = true; st.getTracks().forEach(t => t.stop()); }; abort = stopAll; b.querySelector('#syX').onclick = close;
      const det = new BarcodeDetector({ formats: ['qr_code'] });
      while (!stop) { await sleep(300); if (stop) return; let r = []; try { r = await det.detect(v); } catch (e) {} const hit = r.find(x => parse(x.rawValue)); if (hit) { stopAll(); abort = null; return join(hit.rawValue); } }
    } catch (e) { if (st) st.getTracks().forEach(t => t.stop()); fail('카메라를 사용할 수 없어요 (' + (e.name === 'NotAllowedError' ? '권한 거부' : e.message || e) + ')'); }
  }
  function menu() {
    const b = modal('기기 동기화', '<p>모바일과 PC의 <b>모든 데이터</b>(메모·연락처·일정·알람·AI-Tel·어시스턴트 기억·TV 설정)를 서로 맞춰요. 한쪽에서 QR을 보여주고 다른 쪽에서 찍으면 같은 사용자의 기기로 확인돼요. 내용은 QR 안의 키로 암호화돼서 서버도 읽을 수 없어요.</p><div style="display:flex;flex-direction:column;gap:8px;margin-top:12px"><button id="syA" style="background:var(--accent2);border-color:var(--accent2);font-weight:700">QR 보여주기 (이 기기에서 시작)</button><button id="syB">QR 스캔하기 (다른 기기 QR 찍기)</button></div><div style="margin-top:12px"><input id="syC" placeholder="또는 QR 주소/코드를 붙여넣기" style="width:100%;font:inherit;font-size:13px;color:var(--text);background:var(--bg);border:1px solid var(--line);border-radius:8px;padding:9px 10px"><button id="syD" style="margin-top:6px;width:100%">붙여넣은 코드로 연결</button></div><p style="' + sub + ';margin-top:10px">동기화 전에 다른 도구 창은 닫아 주세요. 열려 있으면 나중에 예전 내용으로 덮어쓸 수 있어요.</p><div style="margin-top:6px;text-align:right"><button id="syX">닫기</button></div>');
    b.querySelector('#syA').onclick = show; b.querySelector('#syB').onclick = scan; b.querySelector('#syX').onclick = close; b.querySelector('#syD').onclick = () => join(b.querySelector('#syC').value);
  }
  window.__simAuthReturn = async () => {   // 브라우저 구글 로그인 후 앱으로 돌아옴: 런처가 받은 세션을 이 화면에도 적용
    try { close(); const c = await client(); const r = await nativeInit(c); if (r === 'in' && document.getElementById('simGate')) location.reload(); } catch (e) {}
  };
  function boot() {
    if (window.__simHandoff) return;   // 브라우저에서 앱으로 로그인 정보를 넘기는 중
    if (BG) return bgBoot();
    const hd = document.querySelector('header'), ins = $('btnInstall');
    if (!$('simHdStyle')) { const st = document.createElement('style'); st.id = 'simHdStyle'; st.textContent = 'header button{white-space:nowrap}#btnAcct{flex:none;max-width:140px;display:inline-flex;align-items:center;gap:6px;overflow:hidden;text-overflow:ellipsis}@media(max-width:480px){#btnInstall{display:none!important}#btnAcct{max-width:104px}}'; document.head.appendChild(st); }
    if (!hasTok()) loginWall(true);   // 로그인 흔적이 없으면 확인 전에 먼저 막는다
    if (hd && !$('btnAcct')) { const a = document.createElement('button'); a.id = 'btnAcct'; a.title = '계정 로그인·자동 백업'; a.textContent = '👤 로그인'; a.onclick = acctMenu; hd.insertBefore(a, ins || null); cloudBoot(); }
    if (hd && !$('btnMore')) {   // ⋯ 더보기 메뉴 (기기 동기화)
      const w = document.createElement('div'); w.style.cssText = 'position:relative;flex:none';
      const mb = document.createElement('button'); mb.id = 'btnMore'; mb.title = '더보기'; mb.setAttribute('aria-label', '더보기'); mb.textContent = '⋯'; mb.style.cssText = 'font-size:18px;line-height:1;padding:6px 11px';
      const pop = document.createElement('div'); pop.id = 'morePop'; pop.style.cssText = 'display:none;position:absolute;right:0;top:calc(100% + 6px);min-width:170px;background:var(--panel);border:1px solid var(--line);border-radius:12px;padding:6px;box-shadow:0 10px 28px rgba(0,0,0,.55);z-index:60';
      const row = 'display:flex;align-items:center;justify-content:space-between;gap:14px;width:100%;text-align:left;border:0;background:transparent;padding:10px 12px;border-radius:8px;white-space:nowrap;font:inherit;color:inherit;cursor:pointer';
      const mk = (id, html, fn) => { const x = document.createElement('button'); x.id = id; x.style.cssText = row; x.innerHTML = html; x.onclick = fn; pop.appendChild(x); return x; };
      const L = () => window.simLauncher || {};
      mk('btnAiSet', '<span>🤖 AI 연결 설정</span>', () => { pop.style.display = 'none'; if (L().openAi) L().openAi(); });
      mk('btnOrderReset', '<span>↺ 카드 순서 초기화</span>', () => { pop.style.display = 'none'; if (L().resetOrder) L().resetOrder(); });
      const inst = mk('btnInstallMenu', '<span>📲 앱 설치</span>', () => { pop.style.display = 'none'; const bi = $('btnInstall'); if (bi) bi.click(); });
      const paintInst = () => { const bi = $('btnInstall'); inst.style.display = bi && bi.style.display !== 'none' ? 'flex' : 'none'; };
      mb.addEventListener('click', paintInst); paintInst();
      if (!window.SimLauncher) mk('btnApk', '<span>📥 SIM Tools 안드로이드 앱 받기 (APK)</span>', () => { pop.style.display = 'none'; const l = document.createElement('a'); l.href = 'https://github.com/JHSIM2545/Webtools/releases/download/suite-latest/SIM-Tools.apk'; l.download = 'SIM-Tools.apk'; l.rel = 'noopener'; document.body.appendChild(l); l.click(); l.remove(); });
      mk('btnShareApp', '<span>🔗 SIM Tools 앱 공유하기</span>', () => {
        pop.style.display = 'none';
        const url = 'https://jhsim2545.github.io/Webtools/get-app.html', title = 'SIM Tools', text = 'SIM Tools 안드로이드 앱 내려받기\n' + url;
        try { if (window.SimApp && window.SimApp.shareText) { window.SimApp.shareText(title, text); return; } } catch (e) {}
        try { if (navigator.share) { navigator.share({ title, text, url }).catch(() => {}); return; } } catch (e) {}
        try { navigator.clipboard.writeText(url).then(() => alert('링크를 복사했어요\n' + url)); } catch (e) { prompt('아래 링크를 복사해 보내세요', url); }
      });
      mk('btnVer', '<span>ⓘ 버전 정보</span>', () => { pop.style.display = 'none'; if (window.simAppMenu) window.simAppMenu.open('ver'); });
      mk('btnPerm', '<span>🔐 권한 정보</span>', () => { pop.style.display = 'none'; if (window.simAppMenu) window.simAppMenu.open('perm'); });
      const hr = document.createElement('div'); hr.style.cssText = 'height:1px;background:var(--line);margin:4px 6px'; pop.appendChild(hr);
      const it = mk('btnSync', '<span>🔄 기기 동기화</span>', () => { pop.style.display = 'none'; menu(); });
      mb.onclick = e => {
        e.stopPropagation();
        if (pop.style.display === 'block') { pop.style.display = 'none'; return; }
        pop.style.display = 'block';
        /* 세로가 짧은 화면(차량 디스플레이 등)에서 메뉴 아래쪽이 잘리지 않게: 버튼 아래에 고정 위치로 띄우고, 남는 높이만큼만 보이게 하고 넘치면 스크롤 */
        const r = mb.getBoundingClientRect(), vh = (window.visualViewport && window.visualViewport.height) || window.innerHeight;
        pop.style.position = 'fixed'; pop.style.top = Math.round(r.bottom + 6) + 'px'; pop.style.right = Math.max(8, Math.round(window.innerWidth - r.right)) + 'px'; pop.style.left = 'auto';
        pop.style.maxHeight = Math.max(120, Math.round(vh - r.bottom - 14)) + 'px'; pop.style.overflowY = 'auto'; pop.style.webkitOverflowScrolling = 'touch'; pop.style.overscrollBehavior = 'contain';
      };
      document.addEventListener('click', e => { if (!w.contains(e.target)) pop.style.display = 'none'; });
      // 메뉴가 열린 채 뒤 화면을 밀거나(터치·휠·스크롤) 화면 크기가 바뀌면 닫는다(메뉴 안쪽은 제외)
      ['touchmove', 'wheel', 'scroll'].forEach(t => document.addEventListener(t, e => { if (pop.style.display === 'block' && !(e.target && e.target.nodeType === 1 && pop.contains(e.target))) pop.style.display = 'none'; }, { capture: true, passive: true }));
      window.addEventListener('resize', () => { pop.style.display = 'none'; });
      w.appendChild(mb); w.appendChild(pop);
      hd.appendChild(w);
    }
    const m = /#sync=([0-9a-f]{32}\.[A-Za-z0-9_-]{43})/.exec(location.hash || '');
    if (m) { history.replaceState(null, '', location.pathname + location.search); join(m[1]); }
    else if (/[?&]sync=1/.test(location.search)) { history.replaceState(null, '', location.pathname); menu(); }
  }
  /* ══ 계정 로그인 + 서버 자동 백업/복원 (Supabase Auth: 휴대폰 OTP · 구글) ══
     데이터는 계정별 비공개 저장소(sim-sync/<user_id>/snapshot.gz, RLS로 본인만 접근)에 압축해 보관한다.
     앱을 지우고 다시 설치해도 같은 계정으로 로그인하면 3-way 병합으로 되살아난다. */
  const C_URL = 'https://rgamgjdnhunzzwzsbnbs.supabase.co', C_KEY = 'sb_publishable_hnBcVEuMXFRdFRqJhOM0OQ_rp72JywU', C_BUCKET = 'sim-sync', C_BASE = 'SIM_CLOUD_BASE', C_LAST = 'SIM_CLOUD_LAST';
  let sb = null, cUser = null, cBusy = false, cTimer = null;
  const loadSB = () => window.supabase ? Promise.resolve() : new Promise((ok, no) => { const s = document.createElement('script'); s.src = 'https://cdn.jsdelivr.net/npm/@supabase/supabase-js@2'; s.onload = ok; s.onerror = () => no(new Error('로그인 모듈을 불러오지 못했어요 (인터넷 확인)')); document.head.appendChild(s); });
  /* 안드로이드 앱: 앱(런처·도구)마다 저장소가 따로라서 로그인 세션을 런처가 한 곳에 보관하고(SimSession) 모든 앱이 그걸 받아 쓴다.
     refresh 토큰이 둘로 갈라져 서로를 로그아웃시키지 않도록, 앱에서는 자동 갱신 타이머를 끄고 동기화 직전에 런처의 최신 세션을 먼저 받는다. */
  const NS = window.SimSession || null, IS_L = !!window.SimLauncher, SOLO = !!(NS && NS.openBrowser && !IS_L && window.SimApp && (() => { try { return JSON.parse(window.SimApp.info()).pkg === 'kr.simtools.assistant'; } catch (e) { return false; } })());   // SOLO: 단독 앱(SoCool)
  async function nativeInit(c) {   // 반환: 'in'(새로 로그인됨) · 'sw'(세션 교체) · 'out'(로그아웃됨) · ''(변화 없음)
    if (!NS) return '';
    let raw; try { raw = NS.get(); } catch (e) { return ''; }
    if (raw == null || raw === 'NA') return '';   // 런처가 없거나 조회 실패 → 이 앱 자신의 세션을 그대로 쓴다
    let cur = null; try { cur = (await c.auth.getSession()).data.session; } catch (e) {}
    if (raw === '' || raw === 'OUT') {
      if (!cur) return '';
      if (IS_L) { nativePut(cur); return ''; }   // 런처: 이미 로그인돼 있는데 보관본이 없으면(업데이트 직후) 채워 넣는다
      if (raw === 'OUT') { lset('SIM_LOGGED_OUT', '1'); try { await c.auth.signOut({ scope: 'local' }); } catch (e) {} return 'out'; }   // 런처에서 로그아웃함 → 이 앱 데이터도 지우도록 표시
      return '';
    }
    let t; try { t = JSON.parse(raw); } catch (e) { return ''; }
    if (!t || !t.refresh_token || (cur && cur.refresh_token === t.refresh_token)) return '';
    try { const r = await c.auth.setSession({ access_token: t.access_token, refresh_token: t.refresh_token }); if (r.error || !r.data.session) return ''; } catch (e) { return ''; }
    try { localStorage.removeItem('SIM_LOGGED_OUT'); } catch (e) {}
    return cur ? 'sw' : 'in';
  }
  function nativePut(s) { if (NS && s && s.refresh_token) { try { NS.put(JSON.stringify({ access_token: s.access_token, refresh_token: s.refresh_token })); } catch (e) {} } }
  let sbP = null;
  function client() {
    return sbP || (sbP = (async () => {
      await loadSB();
      const c = supabase.createClient(C_URL, C_KEY, { auth: { persistSession: true, autoRefreshToken: !NS, detectSessionInUrl: !NS } });
      if (NS) {
        c.auth.onAuthStateChange((ev, s) => { if (s && (ev === 'SIGNED_IN' || ev === 'TOKEN_REFRESHED')) nativePut(s); else if (ev === 'SIGNED_OUT' && (IS_L || SOLO)) { try { NS.clear(); } catch (e) {} } });   // 갱신된 토큰은 즉시 런처 보관본에 되돌려 둔다
        await nativeInit(c);
        document.addEventListener('visibilitychange', async () => {   // 앱으로 돌아올 때 런처의 최신 세션으로 맞춘다
          if (document.hidden) return; const r = await nativeInit(c);
          if (!IS_L && (r === 'out' || r === 'in')) { if (window.simHold) return; try { localStorage.setItem('SIM_RELOAD_WHY', 'vis:' + r + '@' + Date.now()); } catch (e) {} location.reload(); }   // 도구 화면: 로그인/로그아웃 상태가 바뀌었으니 다시 불러온다
        });
      }
      sb = c; return c;
    })().catch(e => { sbP = null; throw e; }));
  }
  const normPhone = v => { let d = String(v || '').replace(/[^\d+]/g, ''); if (d.startsWith('+')) return d; if (d.startsWith('00')) return '+' + d.slice(2); if (d.startsWith('0')) return '+82' + d.slice(1); return d ? '+82' + d : ''; };
  const who = u => { if (!u) return ''; const m = u.user_metadata || {}; return String(m.display_name || m.full_name || m.name || (u.email ? u.email.split('@')[0] : '') || '로그인됨').trim().slice(0, 12); };
  const gz = async o => { let u = new TextEncoder().encode(JSON.stringify(o)); if (typeof CompressionStream !== 'undefined') u = await pipe(u, CompressionStream); return u; };
  const ungz = async blob => { let u = new Uint8Array(await blob.arrayBuffer()); if (u[0] === 0x1f && u[1] === 0x8b) u = await pipe(u, DecompressionStream); return JSON.parse(new TextDecoder().decode(u)); };
  async function cloudSync(opt) {   // 서버 스냅샷 받기 → 병합 → 이 기기에 반영 → 변화가 있으면 다시 올리기
    if (cBusy || !cUser) return null; cBusy = true;
    try {
      const c = await client(); await nativeInit(c); const path = cUser.id + '/snapshot.gz', L = await collect();
      let P = null; const dl = await c.storage.from(C_BUCKET).download(path);
      if (dl.data) P = await ungz(dl.data); else if (dl.error && !/not.?found|404|Object/i.test(dl.error.message || '') && dl.error.statusCode !== '404') throw dl.error;
      let F = L, st = { put: 0, del: 0 };
      if (P && P.v === 2) { F = merge(L, P, getBase_(), getBase_()); st = await apply(F, L); }
      const hF = hashes(F), cloudSame = P && JSON.stringify(hashes({ idb: P.idb || {}, ls: P.ls || {} })) === JSON.stringify(hF);
      if (!cloudSame) { const body = await gz({ v: 2, t: Date.now(), idb: F.idb, ls: F.ls }); const up = await c.storage.from(C_BUCKET).upload(path, new Blob([body], { type: 'application/octet-stream' }), { upsert: true, contentType: 'application/octet-stream' }); if (up.error) throw up.error; }
      lset(C_BASE, JSON.stringify(hF)); lset(C_LAST, String(Date.now())); try { localStorage.removeItem('SIM_CLOUD_ERR'); } catch (e) {}
      return st;
    } catch (e) { lset('SIM_CLOUD_ERR', Date.now() + '|' + ((e && (e.message || e.error_description)) || String(e))); throw e;   // 실패 이유를 남겨 둔다(화면의 ☁ 동기화 상태에서 보임)
    } finally { cBusy = false; }
  }
  const getBase_ = () => { try { return JSON.parse(lget(C_BASE) || '{}') || {}; } catch (e) { return {}; } };
  const photo = u => {
    const m = (u && u.user_metadata) || {}; let p = m.avatar_url || m.picture || '';
    if (!p && u && Array.isArray(u.identities)) for (const i of u.identities) { const d = i.identity_data || {}; p = d.avatar_url || d.picture || ''; if (p) break; }
    if (/^http:\/\//.test(p)) p = p.replace(/^http:/, 'https:');
    if (/googleusercontent\.com/.test(p)) p = p.replace(/=s\d+(-c)?$/, '') + '=s128-c';
    if (!p && u) p = lget('SIM_PHOTO_' + u.id) || '';
    return /^https:\/\//.test(p) ? p : '';
  };
  async function grabPhoto(s) {   // 구글 로그인 직후에만 받을 수 있는 토큰으로 프로필 사진 주소를 직접 받아 둔다
    try {
      if (!s || !s.provider_token || !s.user) return;
      const r = await fetch('https://www.googleapis.com/oauth2/v3/userinfo', { headers: { Authorization: 'Bearer ' + s.provider_token } }); if (!r.ok) return;
      const j = await r.json(); if (j.picture) { lset('SIM_PHOTO_' + s.user.id, j.picture); acctBtn(); try { const c = await client(); await c.auth.updateUser({ data: { avatar_url: j.picture, picture: j.picture } }); } catch (e) {} }
    } catch (e) {}
  }
  const initial = (u, px) => '<span style="display:inline-flex;align-items:center;justify-content:center;width:' + px + 'px;height:' + px + 'px;border-radius:50%;background:var(--accent,#4f8cff);color:#fff;font-weight:700;font-size:' + Math.round(px * .5) + 'px;vertical-align:middle;flex:none">' + esc((who(u) || '?').charAt(0).toUpperCase()) + '</span>';
  const ring = (inner, px) => '<span style="display:inline-flex;align-items:center;justify-content:center;width:' + (px + 8) + 'px;height:' + (px + 8) + 'px;border-radius:50%;padding:2px;background:linear-gradient(135deg,#3b82f6,#60a5fa 55%,#a5b4fc);vertical-align:middle;flex:none;box-sizing:border-box"><span style="display:inline-flex;width:100%;height:100%;border-radius:50%;background:#111;padding:2px;box-sizing:border-box">' + inner + '</span></span>';
  const avatar = (u, px) => !u ? '👤' : ring(photo(u) ? '<span style="position:relative;display:inline-flex;width:100%;height:100%">' + initial(u, px).replace(/width:\d+px;height:\d+px/, 'width:100%;height:100%') + '<img src="' + esc(photo(u)) + '" alt="" referrerpolicy="no-referrer" style="position:absolute;inset:0;width:100%;height:100%;border-radius:50%;object-fit:cover;opacity:0" onload="this.style.opacity=1" onerror="if(!this.dataset.r){this.dataset.r=1;this.removeAttribute(\'referrerpolicy\');this.src=this.src;return}this.remove()"></span>' : initial(u, px).replace(/width:\d+px;height:\d+px/, 'width:100%;height:100%'), px);
  window.__simInitial = px => cUser ? initial(cUser, px) : '';
  let photoTried = false;
  function autoPhoto() {   // 구글 계정인데 사진이 없으면, 한 번만 구글 확인 화면을 열어 사진 주소를 받아 온다(이후엔 계정에 저장돼 다시 묻지 않음)
    try {
      const u = cUser; if (!u || photo(u) || lget('SIM_PHOTO_TRY_' + u.id)) return;
      const pv = (u.app_metadata && u.app_metadata.providers) || []; if (pv.indexOf('google') < 0) return;
      lset('SIM_PHOTO_TRY_' + u.id, '1');
      setTimeout(async () => {
        if (NS && NS.openBrowser) NS.openBrowser(new URL('app-login.html', location.href).href);
        else { const c = await client(); await c.auth.signInWithOAuth({ provider: 'google', options: { redirectTo: location.origin + location.pathname.replace(/[^/]*$/, 'index.html') } }); }
      }, 2500);
    } catch (e) {}
  }
  function acctBtn() { const b = $('btnAcct'); if (!b) return; if (cUser && !photo(cUser) && !photoTried) { photoTried = true; client().then(c => c.auth.getUser()).then(r => { if (r && r.data && r.data.user) { cUser = r.data.user; if (photo(cUser)) acctBtn(); else autoPhoto(); } }).catch(() => {}); } if (cUser) { b.innerHTML = avatar(cUser, 28) + ' <span style="vertical-align:middle">' + esc(who(cUser)) + '</span>'; } else b.textContent = '👤 로그인'; }
  function schedule() { clearInterval(cTimer); if (cUser) cTimer = setInterval(() => { if (!document.hidden) cloudSync().catch(() => {}); }, 5 * 60e3); }
  async function setUser(u, first) {
    cUser = u || null; acctBtn(); schedule(); loginWall(!cUser);
    if (cUser && first) { try { const st = await cloudSync(); if (st && (st.put || st.del)) { const b = modal('내 데이터 복원 완료', '<p>서버에 저장된 데이터 ' + st.put + '건을 이 기기에 복원했어요.</p><p style="' + sub + ';margin-top:6px">열려 있는 다른 도구는 새로고침해야 보여요.</p><div style="' + okBtn + '"><button id="syOk">확인</button></div>'); b.querySelector('#syOk').onclick = close; } } catch (e) {} }
  }
  /* 로그인은 구글 계정만 쓴다 (앱: 기본 브라우저로 구글 로그인 → 앱으로 복귀 / 웹: 바로 구글로 이동) */
  async function googleLogin(say) {
    if (NS && NS.openBrowser) { say('브라우저가 열려요. 구글 로그인을 마치면 이 앱으로 돌아와요.'); try { NS.openBrowser(new URL('app-login.html', location.href).href); } catch (e) { say('브라우저를 열지 못했어요: ' + (e.message || e), 1); } return; }
    say('구글 로그인으로 이동해요…');
    try { const c = await client(), r = await c.auth.signInWithOAuth({ provider: 'google', options: { redirectTo: location.origin + location.pathname.replace(/[^/]*$/, 'index.html') } }); if (r.error) throw r.error; } catch (e) { say('구글 로그인을 시작하지 못했어요: ' + (e.message || e), 1); }
  }
  function authView(msg) {
    const b = modal('로그인', '<p style="' + sub + '">구글 계정으로 로그인하면 내 데이터가 계정에 자동 백업돼요. 앱을 지우고 다시 깔아도 같은 계정으로 로그인하면 그대로 돌아와요.</p>' +
      '<p id="acMsg" style="margin-top:8px;font-size:13px;color:' + (msg ? '#ff8a8a' : 'var(--sub)') + '">' + esc(msg || '') + '</p>' +
      '<button id="acGoogle" class="primary" style="width:100%;margin-top:8px">Google로 계속하기</button>' +
      '<div style="' + okBtn + '"><button id="acX">닫기</button></div>');
    const say = (t, bad) => { const e = b.querySelector('#acMsg'); e.textContent = t; e.style.color = bad ? '#ff8a8a' : 'var(--sub)'; };
    b.querySelector('#acX').onclick = close;
    b.querySelector('#acGoogle').onclick = () => googleLogin(say);
  }
  /* 로그인 전에는 런처의 모든 기능을 막고 구글 로그인만 보여 준다 */
  function loginWall(on) {
    let g = document.getElementById('simWall');
    if (!on) { if (g) g.remove(); return; }
    if (g) return;
    g = document.createElement('div'); g.id = 'simWall';
    g.style.cssText = 'position:fixed;inset:0;z-index:2147483000;background:var(--bg,#0f1115);color:var(--text,#fff);display:flex;align-items:center;justify-content:center;padding:24px;text-align:center;touch-action:none';
    g.innerHTML = '<div style="max-width:320px;width:100%"><div style="font-size:46px">🔒</div><h2 style="margin:10px 0 6px;font-size:19px">SIM Tools</h2><p style="margin:0 0 18px;color:var(--sub,#9aa);font-size:14px;line-height:1.5">구글 계정으로 로그인해야 모든 앱과 기능을 쓸 수 있어요.<br>내 정보는 계정별로 따로 보관돼요.</p><button id="wallGo" style="width:100%;padding:14px;border-radius:12px;border:0;background:#4a8cff;color:#fff;font:inherit;font-weight:800;font-size:16px">Google로 계속하기</button><p id="wallMsg" style="margin:12px 0 0;font-size:13px;color:var(--sub,#9aa);min-height:18px"></p></div>';
    (document.body || document.documentElement).appendChild(g);
    g.querySelector('#wallGo').onclick = () => googleLogin((t, bad) => { const m = g.querySelector('#wallMsg'); m.textContent = t; m.style.color = bad ? '#ff8a8a' : 'var(--sub,#9aa)'; });
  }
  /* ── 로그아웃: 서버에 마지막 백업 → 이 기기의 모든 데이터 삭제 → 로그아웃 ── */
  async function wipeLocal() {
    let names = [...DBS];
    try { if (indexedDB.databases) { const l = await indexedDB.databases(); l.forEach(d => { if (d && d.name && !names.includes(d.name)) names.push(d.name); }); } } catch (e) {}
    for (const name of names) {
      await new Promise(res => {
        let r; try { r = indexedDB.open(name); } catch (e) { return res(); }
        r.onupgradeneeded = () => { try { r.transaction.abort(); } catch (e) {} };   // 없던 DB를 새로 만들지 않는다
        r.onerror = () => res(); r.onblocked = () => res();
        r.onsuccess = () => {
          const db = r.result, st = [...db.objectStoreNames];
          if (!st.length) { db.close(); return res(); }
          try { const tx = db.transaction(st, 'readwrite'); st.forEach(n => tx.objectStore(n).clear()); tx.oncomplete = tx.onerror = tx.onabort = () => { db.close(); res(); }; } catch (e) { db.close(); res(); }
        };
      });
    }
    try { localStorage.clear(); } catch (e) {}
    try { sessionStorage.clear(); } catch (e) {}
    try { const ks = await caches.keys(); await Promise.all(ks.filter(k => k.indexOf('simwebtools-shell') !== 0).map(k => caches.delete(k))); } catch (e) {}
  }
  async function finishLogout() {
    const b = modal('로그아웃 중…', '<p>이 기기의 데이터를 지우는 중…</p>');
    cUser = null; clearInterval(cTimer);
    if (NS && (IS_L || SOLO)) { try { NS.clear(); } catch (e) {} }
    try { const c = await client(); await c.auth.signOut(); } catch (e) {}
    await wipeLocal();
    try { localStorage.setItem('SIM_LOGGED_OUT', '1'); } catch (e) {}
    if (SOLO) { location.replace(location.pathname + '?out=' + Date.now()); return; }   // 단독 앱은 돌아갈 런처가 없으니 같은 화면을 다시 열어 로그인 인트로를 보인다
    location.replace(location.pathname.replace(/[^/]*$/, 'index.html'));
  }
  async function logoutFlow() {
    const b = modal('로그아웃', '<p>로그아웃하면 <b>이 기기의 모든 데이터</b>(메모·연락처·일정·알람·AI-Tel·기억·설정·이미지)가 <b>삭제</b>돼요.</p><p style="' + sub + ';margin-top:6px">먼저 내 계정 서버에 마지막으로 백업한 뒤 지워요. 다시 로그인하면 서버에서 복원돼요.</p><p id="acMsg" style="margin-top:8px;font-size:13px"></p><div style="margin-top:12px;display:flex;gap:8px;justify-content:flex-end"><button id="loC">취소</button><button id="loOk" class="primary" style="background:#c0392b;border-color:#c0392b">백업 후 로그아웃</button></div>');
    b.querySelector('#loC').onclick = close;
    const run = async () => {
      const msg = b.querySelector('#acMsg'), ok = b.querySelector('#loOk'); ok.disabled = true; b.querySelector('#loC').disabled = true; msg.style.color = 'var(--sub)'; msg.textContent = '서버에 백업하는 중…';
      let done_ = false, err = '';
      for (let i = 0; i < 3 && !done_; i++) { try { const r = await cloudSync(); if (r) done_ = true; else await sleep(1500); } catch (e) { err = e && e.message || String(e); await sleep(800); } }
      if (done_) return finishLogout();
      msg.style.color = '#ff8a8a'; msg.textContent = '백업하지 못했어요' + (err ? ' (' + err + ')' : '') + '. 이대로 로그아웃하면 아직 올라가지 않은 데이터는 영구히 사라져요.';
      ok.disabled = false; ok.textContent = '다시 시도'; ok.onclick = run; b.querySelector('#loC').disabled = false; const old = b.querySelector('#loForce'); if (old) old.remove();
      const force = document.createElement('button'); force.id = 'loForce'; force.textContent = '백업 없이 삭제하고 로그아웃'; force.style.cssText = 'color:#ff8a8a'; force.onclick = () => { if (confirm('백업되지 않은 데이터는 복구할 수 없어요. 정말 삭제할까요?')) finishLogout(); };
      b.querySelector('#loC').disabled = false; b.querySelector('#loC').parentNode.insertBefore(force, b.querySelector('#loC'));
    };
    b.querySelector('#loOk').onclick = run;
  }
  function acctMenu() {
    if (!cUser) return authView();
    const last = +lget(C_LAST) || 0;
    const b = modal('내 계정', '<div style="display:flex;align-items:center;gap:12px">' + avatar(cUser, 52) + '<div><b>' + esc(who(cUser)) + '</b><br><span style="' + sub + '">' + esc(cUser.email || '') + '</span></div></div><label style="' + sub + ';display:block;margin-top:8px">표시 이름</label><div style="display:flex;gap:6px;margin-top:4px"><input id="acNm" maxlength="12" value="' + esc(who(cUser)) + '" style="flex:1;padding:8px;border-radius:8px;border:1px solid var(--line);background:var(--bg);color:var(--text);font:inherit"><button id="acNmSave">변경</button></div><p id="acMsg" style="' + sub + ';margin-top:6px">' + (last ? '마지막 백업: ' + new Date(last).toLocaleString('ko-KR') : '아직 백업 전이에요.') + '<br>데이터는 이 계정으로 자동 백업·복원돼요.' + '</p>' +
      '<div style="margin-top:12px;display:flex;gap:8px;flex-wrap:wrap"><button id="acNow" class="primary" style="flex:1">지금 동기화</button><button id="acOut">로그아웃</button></div><div style="' + okBtn + '"><button id="acX">닫기</button></div>');
    b.querySelector('#acX').onclick = close;
    b.querySelector('#acNmSave').onclick = async () => { const v = b.querySelector('#acNm').value.trim().slice(0, 12), e = b.querySelector('#acMsg'); if (!v) { e.textContent = '이름을 입력해 주세요.'; return; } try { const c = await client(), r = await c.auth.updateUser({ data: { display_name: v } }); if (r.error) throw r.error; cUser = r.data.user; acctBtn(); e.textContent = '이름을 "' + v + '"(으)로 바꿨어요.'; } catch (x) { e.textContent = '변경하지 못했어요: ' + (x.message || x); } };
    b.querySelector('#acNow').onclick = async () => { const e = b.querySelector('#acMsg'); e.textContent = '동기화 중…'; try { const st = await cloudSync(); e.textContent = '완료 — ' + (st && (st.put || st.del) ? '서버에서 ' + st.put + '건 반영' : '변경 없음/서버에 저장') + '. (' + new Date().toLocaleTimeString('ko-KR') + ')'; } catch (x) { e.textContent = '실패: ' + (x.message || x); } };
    b.querySelector('#acOut').onclick = () => logoutFlow();
  }
  const toast_ = t => { const e = $('toast'); if (e) { e.textContent = t; e.classList.add('show'); setTimeout(() => e.classList.remove('show'), 2200); } };
  async function cloudBoot() {
    try { const c = await client(), { data } = await c.auth.getSession(); if (data.session) { grabPhoto(data.session); await setUser(data.session.user, false), cloudSync().catch(() => {}); } else loginWall(true);
      c.auth.onAuthStateChange((ev, s) => { if (ev === 'SIGNED_IN' && s) grabPhoto(s); if (ev === 'SIGNED_IN' && s && !cUser) setUser(s.user, true); else if (ev === 'SIGNED_OUT') setUser(null); });
      document.addEventListener('visibilitychange', () => { if (document.hidden && cUser) cloudSync().catch(() => {}); });
      window.addEventListener('pagehide', () => { if (cUser) cloudSync().catch(() => {}); });
    } catch (e) {}
  }
  /* 도구 화면(bg=1): 로그인돼 있으면 열 때 서버 데이터를 받아 오고, 닫거나 숨길 때·1분마다 서버에 올린다. 받은 내용이 있으면 한 번만 새로고침한다. */
  const notify = st => { if (st && (st.put || st.del)) { try { window.dispatchEvent(new CustomEvent('simsync', { detail: st })); } catch (e) {} } return st; };   // 도구 화면이 듣고 새로 그림
  let bgOn = false;
  const OWNER = 'simyou0928@gmail.com';   // 영업일보 조회 허용 계정(심정환)
  const GATED = BG;   // 도구 화면은 전부 로그인해야 쓴다
  const hasTok = () => { try { for (let i = 0; i < localStorage.length; i++) { const k = localStorage.key(i); if (/^sb-.*-auth-token$/.test(k) && localStorage.getItem(k)) return true; } } catch (e) {} return false; };

  /* ───── 단독 앱(SoCool) 인트로: 이메일(아이디)+비밀번호 로그인 · 구글 로그인 · 회원가입 · 아이디 찾기 · 비밀번호 찾기 ───── */
  function soloIntro(g) {
    g.style.cssText = 'position:fixed;inset:0;z-index:2147483000;background:#0f1117;color:#e8eaf0;overflow:auto;-webkit-overflow-scrolling:touch;font-family:-apple-system,BlinkMacSystemFont,"Apple SD Gothic Neo","Noto Sans KR",sans-serif';
    const css = '#siBox{max-width:360px;margin:0 auto;padding:36px 22px 40px;text-align:center}#siBox h1{margin:10px 0 2px;font-size:26px;letter-spacing:.3px}#siBox .sub{color:#8b92a8;font-size:13px;line-height:1.5;margin:0 0 18px}'
      + '#siTabs{display:flex;gap:4px;margin:0 0 16px;background:#171a23;border-radius:12px;padding:4px}#siTabs button{flex:1;border:0;background:transparent;color:#8b92a8;font:inherit;font-size:13px;padding:9px 2px;border-radius:9px}#siTabs button.on{background:#2a3350;color:#fff;font-weight:600}'
      + '#siBox input{width:100%;box-sizing:border-box;margin:0 0 10px;padding:13px 14px;border-radius:11px;border:1px solid #2a2f3d;background:#171a23;color:#fff;font:inherit;font-size:15px;outline:none}#siBox input:focus{border-color:#4cc9f0}'
      + '#siBox .pri{width:100%;padding:13px;border:0;border-radius:11px;background:#4cc9f0;color:#031a2b;font:inherit;font-size:15px;font-weight:700;margin-top:2px}#siBox .gg{width:100%;padding:12px;border:1px solid #2a2f3d;border-radius:11px;background:#fff;color:#222;font:inherit;font-size:15px;font-weight:600;margin-top:10px}'
      + '#siBox .lnk{display:flex;justify-content:center;gap:16px;margin-top:16px;font-size:13px;color:#8b92a8}#siBox .lnk a{color:#8b92a8;text-decoration:underline;cursor:pointer}#siMsg{min-height:20px;margin:10px 0 0;font-size:13px;line-height:1.5}#siMsg.err{color:#ff7b7b}#siMsg.ok{color:#7be0a0}#siBox .or{display:flex;align-items:center;gap:10px;color:#5d6580;font-size:12px;margin:16px 0 0}#siBox .or:before,#siBox .or:after{content:"";flex:1;height:1px;background:#242a3a}';
    g.innerHTML = '<style>' + css + '</style><div id="siBox"><img src="assistant-icon-192.png" width="76" height="76" style="border-radius:20px" alt=""><h1 style="margin:10px 0 0"><img src="socool-logo.png" alt="SoCool" style="height:44px;width:auto"></h1><p class="sub" id="siSub"></p><div id="siTabs"></div><div id="siForm"></div><p id="siMsg"></p><div class="lnk" id="siLnk"></div></div>';
    const $s = id => g.querySelector('#' + id), msg = (t, k) => { const m = $s('siMsg'); m.textContent = t || ''; m.className = k || ''; };
    const SUB = { login: '이메일(아이디)과 비밀번호로 로그인하세요', join: '이메일로 간단히 가입하세요', id: '가입한 이메일(아이디)을 확인해 보세요', pw: '비밀번호를 다시 정하는 메일을 보내 드려요' };
    const kor = e => { const m = String((e && e.message) || e || ''); return /invalid login/i.test(m) ? '이메일 또는 비밀번호가 맞지 않아요' : /already registered|already been registered/i.test(m) ? '이미 가입된 이메일이에요. 로그인하거나 비밀번호 찾기를 이용하세요' : /email not confirmed/i.test(m) ? '이메일 확인이 아직이에요. 받은 메일의 확인 링크를 눌러 주세요' : /password.*(at least|short)/i.test(m) ? '비밀번호는 6자 이상이어야 해요' : /rate limit|too many|seconds/i.test(m) ? '요청이 너무 잦아요. 잠시 뒤에 다시 해 주세요' : /invalid.*email|valid email/i.test(m) ? '이메일 형식이 맞지 않아요' : /network|fetch/i.test(m) ? '인터넷 연결을 확인해 주세요' : '문제가 생겼어요: ' + m.slice(0, 80); };
    const okEmail = v => /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/.test(v);
    const F = (type, id, ph, ac) => '<input id="' + id + '" type="' + type + '" placeholder="' + ph + '" autocomplete="' + (ac || 'off') + '" autocapitalize="none" spellcheck="false">';
    const submit = fn => async ev => { const b = ev.currentTarget; if (b.disabled) return; b.disabled = true; const t = b.textContent; b.textContent = '처리 중…'; try { await fn(); } catch (e) { msg(kor(e), 'err'); } b.disabled = false; b.textContent = t; };
    const done = async c => { msg('로그인되었어요. 시작합니다…', 'ok'); try { const { data } = await c.auth.getSession(); if (data.session) nativePut(data.session); } catch (e) {} setTimeout(() => location.reload(), 300); };
    const tabs = [['login', '로그인'], ['join', '회원가입'], ['id', '아이디 찾기'], ['pw', '비밀번호 찾기']];
    function show(k) {
      msg(''); $s('siSub').textContent = SUB[k];
      $s('siTabs').innerHTML = tabs.map(t => '<button data-k="' + t[0] + '"' + (t[0] === k ? ' class="on"' : '') + '>' + t[1] + '</button>').join('');
      $s('siTabs').querySelectorAll('button').forEach(b => b.onclick = () => show(b.dataset.k));
      const f = $s('siForm'), lnk = $s('siLnk');
      if (k === 'login') {
        f.innerHTML = F('email', 'siE', '이메일 (아이디)', 'username') + F('password', 'siP', '비밀번호', 'current-password') + '<button class="pri" id="siGo">로그인</button><div class="or">또는</div><button class="gg" id="siGg">구글 계정으로 로그인</button>';
        lnk.innerHTML = '<a data-k="join">회원가입</a><a data-k="id">아이디 찾기</a><a data-k="pw">비밀번호 찾기</a>';
        $s('siGo').onclick = submit(async () => { const e = $s('siE').value.trim(), p = $s('siP').value; if (!okEmail(e)) return msg('이메일을 정확히 입력해 주세요', 'err'); if (!p) return msg('비밀번호를 입력해 주세요', 'err'); const c = await client(), r = await c.auth.signInWithPassword({ email: e, password: p }); if (r.error) throw r.error; await done(c); });
        $s('siGg').onclick = () => { try { window.SimSession.openBrowser(new URL('app-login.html', location.href).href); msg('브라우저가 열려요. 구글 로그인을 마치면 이 앱으로 돌아와요.', 'ok'); } catch (e) { msg('브라우저를 열지 못했어요', 'err'); } };
      } else if (k === 'join') {
        f.innerHTML = F('text', 'siN', '이름 (선택)', 'name') + F('email', 'siE', '이메일 (아이디)', 'username') + F('password', 'siP', '비밀번호 (6자 이상)', 'new-password') + F('password', 'siP2', '비밀번호 확인', 'new-password') + '<button class="pri" id="siGo">가입하기</button>';
        lnk.innerHTML = '<a data-k="login">이미 계정이 있어요 · 로그인</a>';
        $s('siGo').onclick = submit(async () => {
          const n = $s('siN').value.trim(), e = $s('siE').value.trim(), p = $s('siP').value, p2 = $s('siP2').value;
          if (!okEmail(e)) return msg('이메일을 정확히 입력해 주세요', 'err'); if (p.length < 6) return msg('비밀번호는 6자 이상이어야 해요', 'err'); if (p !== p2) return msg('비밀번호 확인이 달라요', 'err');
          const c = await client(), r = await c.auth.signUp({ email: e, password: p, options: { data: n ? { name: n, full_name: n } : {}, emailRedirectTo: new URL('index.html', location.href).href } });
          if (r.error) throw r.error;
          if (r.data && r.data.session) return done(c);
          if (r.data && r.data.user && r.data.user.identities && r.data.user.identities.length === 0) return msg('이미 가입된 이메일이에요. 로그인하거나 비밀번호 찾기를 이용하세요', 'err');
          msg('확인 메일을 보냈어요. 메일의 확인 링크를 누른 뒤 로그인해 주세요.', 'ok');
        });
      } else if (k === 'id') {
        f.innerHTML = '<p class="sub" style="text-align:left;margin-bottom:12px">이 앱의 아이디는 <b>가입한 이메일 주소</b>예요. 구글로 로그인했다면 그 구글 이메일이 아이디예요.<br>기억나는 이메일을 넣으면, 가입된 주소일 때 메일이 도착해요(보안상 화면에는 가입 여부를 알려 주지 않아요).</p>' + F('email', 'siE', '기억나는 이메일', 'email') + '<button class="pri" id="siGo">확인 메일 받기</button>';
        lnk.innerHTML = '<a data-k="login">로그인</a><a data-k="pw">비밀번호 찾기</a>';
        $s('siGo').onclick = submit(async () => { const e = $s('siE').value.trim(); if (!okEmail(e)) return msg('이메일을 정확히 입력해 주세요', 'err'); const c = await client(); const r = await c.auth.resetPasswordForEmail(e, { redirectTo: new URL('reset.html', location.href).href }); if (r.error) throw r.error; msg('가입된 이메일이면 메일이 도착해요. 메일이 오지 않으면 다른 이메일로 다시 해 보세요.', 'ok'); });
      } else {
        f.innerHTML = F('email', 'siE', '가입한 이메일 (아이디)', 'email') + '<button class="pri" id="siGo">재설정 메일 보내기</button>';
        lnk.innerHTML = '<a data-k="login">로그인</a><a data-k="id">아이디 찾기</a>';
        $s('siGo').onclick = submit(async () => { const e = $s('siE').value.trim(); if (!okEmail(e)) return msg('이메일을 정확히 입력해 주세요', 'err'); const c = await client(); const r = await c.auth.resetPasswordForEmail(e, { redirectTo: new URL('reset.html', location.href).href }); if (r.error) throw r.error; msg('가입된 이메일이면 비밀번호 재설정 메일이 도착해요. 메일의 링크에서 새 비밀번호를 정한 뒤 이 앱에서 로그인하세요.', 'ok'); });
      }
      lnk.querySelectorAll('a').forEach(a => a.onclick = () => show(a.dataset.k));
    }
    show('login');
  }
  function gate(on) {
    let g = document.getElementById('simGate');
    if (!on) { if (g) g.remove(); return; }
    if (g) return;
    g = document.createElement('div'); g.id = 'simGate';
    g.style.cssText = 'position:fixed;inset:0;z-index:2147483000;background:var(--bg,#0f1115);color:var(--text,#fff);display:flex;align-items:center;justify-content:center;padding:24px;text-align:center;touch-action:none';
    g.innerHTML = '<div style="max-width:320px"><div style="font-size:42px">🔒</div><h2 style="margin:10px 0 6px;font-size:18px">로그인 후 사용할 수 있어요</h2><p style="margin:0 0 16px;color:var(--sub,#9aa);font-size:14px;line-height:1.5">SIM Tools 첫 화면에서 구글 계정으로 로그인하면 쓸 수 있어요.</p><a id="simGateGo" href="index.html" style="display:inline-block;padding:11px 20px;border-radius:10px;background:var(--accent,#4c8dff);color:#fff;text-decoration:none;font-weight:600">로그인하러 가기</a></div>';
    (document.body || document.documentElement).appendChild(g);
    /* 단독 앱(예: SoCool): 런처가 없으니 이 앱에서 바로 구글 로그인(기본 브라우저)을 시작한다. 마치면 이 앱으로 돌아온다 */
    if (window.SimSession && window.SimSession.openBrowser && !window.SimLauncher) { soloIntro(g); return; }   // 단독 앱(SoCool): 자체 로그인 인트로 화면
    ['keydown', 'keyup', 'keypress'].forEach(e => document.addEventListener(e, ev => { if (document.getElementById('simGate')) { ev.stopImmediatePropagation(); ev.preventDefault(); } }, true));
  }
  window.simAuth = { logout: () => logoutFlow(), account: () => acctMenu(), user: () => cUser, email: () => (cUser && cUser.email) || '', isOwner: () => !!(cUser && String(cUser.email || '').toLowerCase() === OWNER), token: async () => { try { const c = await client(), { data } = await c.auth.getSession(); return (data && data.session && data.session.access_token) || ''; } catch (e) { return ''; } } };

  /* 단독 앱(SoCool): 상단 오른쪽에 로그인한 계정(사진+이름)을 보이고, 누르면 내 계정(동기화·로그아웃) */
  function soloChip() {
    if (!SOLO || !cUser) return;
    const bar = document.querySelector('.bar'); if (!bar) { setTimeout(soloChip, 400); return; }
    let c = document.getElementById('soloChip');
    if (!c) {
      c = document.createElement('button'); c.id = 'soloChip'; c.type = 'button';
      c.style.cssText = 'margin-left:auto;display:inline-flex;align-items:center;gap:6px;max-width:118px;height:34px;box-sizing:border-box;line-height:1;padding:0 10px 0 5px;border-radius:999px;border:1px solid var(--line,#2a2f3d);background:var(--panel2,#1b2030);color:inherit;font:inherit;font-size:12.5px;cursor:pointer;flex:none;overflow:hidden';
      c.onclick = () => acctMenu();
      const more = bar.querySelector(':scope > .simvm-btn'); bar.insertBefore(c, more || null);
      const h1 = bar.querySelector('h1'); if (h1) h1.style.flex = '1';
    }
    c.innerHTML = '<span style="display:inline-flex;width:24px;height:24px;flex:none;align-items:center;justify-content:center">' + avatar(cUser, 22) + '</span><span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">' + esc(who(cUser)) + '</span>';
    if (c.nextSibling === null && bar.querySelector(':scope > .simvm-btn') && bar.lastElementChild !== bar.querySelector(':scope > .simvm-btn')) { /* 순서 유지 */ }
  }
  async function bgBoot() {
    if (bgOn) return; bgOn = true;
    if (GATED && !hasTok()) gate(true);   // 로그인 흔적이 없으면 확인 전에 먼저 막는다
    try {
      const c = await client(), { data } = await c.auth.getSession();
      if (!data.session) {
        if (GATED) gate(true);
        else if (lget('SIM_LOGGED_OUT') === '1' && !sessionStorage.getItem('SIM_BG_WIPE')) { await wipeLocal(); try { localStorage.setItem('SIM_LOGGED_OUT', '1'); sessionStorage.setItem('SIM_BG_WIPE', '1'); } catch (e) {} location.reload(); }   // 로그아웃 상태인데 남은 데이터가 있으면 지운다
        return;
      }
      cUser = data.session.user; gate(false); try { localStorage.removeItem('SIM_LOGGED_OUT'); } catch (e) {} soloChip(); setTimeout(soloChip, 1500);
      /* 앱 사용 기록(관리자 대시보드용): 로그인한 사람이 앱을 열거나 화면을 열 때 한 번씩 알린다(서버가 1분에 한 번만 받는다) */
      const ping = (ev) => { try {
        const page = (location.pathname.split('/').pop() || 'index').replace(/\.html$/, '') || 'index', m = /Android[^;]*;\s*([^)]+)\)/.exec(navigator.userAgent || '');
        fetch('https://rgamgjdnhunzzwzsbnbs.supabase.co/functions/v1/socool-admin', { method: 'POST', headers: { 'Content-Type': 'application/json' }, keepalive: true,
          body: JSON.stringify({ token: data.session.access_token, op: 'ping', system: SOLO ? 'SoCool' : 'SIM Tools', page, event: ev || 'open', device: m ? m[1].slice(0, 40) : (navigator.platform || '') }) }).catch(() => {});
      } catch (e) {} };
      try { ping('open'); let lp = Date.now(); document.addEventListener('visibilitychange', () => { if (!document.hidden && Date.now() - lp > 10 * 60e3) { lp = Date.now(); c.auth.getSession().then(r => { if (r.data.session) { data.session = r.data.session; ping('resume'); } }).catch(() => {}); } }); } catch (e) {}
      const st = await cloudSync();
      if (st && (st.put || st.del) && !sessionStorage.getItem('SIM_BG_RELOAD')) { sessionStorage.setItem('SIM_BG_RELOAD', '1'); location.reload(); return; }
      sessionStorage.removeItem('SIM_BG_RELOAD');
      const up = () => { if (cUser) cloudSync().then(notify).catch(() => {}); };   // 올리기 + 다른 기기에서 바뀐 것 받기(받은 게 있으면 화면에 알림)
      document.addEventListener('visibilitychange', () => up());   // 숨길 때는 올리고, 다시 볼 때는 최신을 받는다
      window.addEventListener('pagehide', up);
      setInterval(() => { if (!document.hidden) up(); }, 60e3);
    } catch (e) { if (GATED && !hasTok()) gate(true); else gate(false); }
  }
  window.simSync = { menu, collect, merge, hash, pick, sync: () => (cUser ? cloudSync().then(notify) : Promise.resolve(null)),
    status: async () => {   // 도구 화면의 ☁ 동기화 상태용: 로그인 여부·서버 저장본의 일정 수/시각·마지막 오류
      const o = { login: false, email: '', last: +lget(C_LAST) || 0, err: lget('SIM_CLOUD_ERR') || '', server: null };
      try {
        const c = await client(), { data } = await c.auth.getSession(); if (!data.session) return o;
        o.login = true; o.email = data.session.user.email || '';
        const dl = await c.storage.from(C_BUCKET).download(data.session.user.id + '/snapshot.gz');
        if (dl.data) { const P = await ungz(dl.data), n = d => (((P.idb || {})[d] || {}).events || {}).rows ? P.idb[d].events.rows.length : 0; o.server = { t: P.t || 0, cal: n('simcalendar'), asst: n('simassistant'), notes: (((((P.idb || {}).simmemo || {}).notes || {}).rows) || []).filter(r => r && r.kind !== 'folder').length }; } else o.server = { none: true };
      } catch (e) { o.err = o.err || (e && e.message) || String(e); }
      return o;
    } };   // sync(): 지금 바로 서버와 맞추기(도구 화면에서 저장 직후 호출)
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot); else boot();
  window.addEventListener('hashchange', boot);
})();
