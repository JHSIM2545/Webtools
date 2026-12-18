/* SIM Tools 공통 ⋯ 메뉴 (모든 도구 화면에서 불러옴)
   · 상단 바 오른쪽 끝에 ⋯ 버튼 → [버전 정보] [권한 정보]
   · 버전 정보: 앱 버전·빌드 번호·빌드 날짜·화면(웹) 버전, 업데이트 확인과 수동 업데이트
   · 권한 정보: 앱이 쓰는 권한을 켜고 끄기
   안드로이드 앱(APK)에서는 앱이 제공하는 SimApp 창구를 쓰고, 일반 브라우저에서는 웹 정보만 보여 준다.
   런처(index.html)는 자체 ⋯ 메뉴에서 window.simAppMenu.open('ver' | 'perm') 으로 같은 창을 연다. */
(() => {
  if (window.simAppMenu) return;
  const LAUNCHER = /\/(index\.html)?$/.test(location.pathname);   // 버전·권한 정보는 런처에서만 (각 도구에는 넣지 않는다)
  const NA = window.SimApp && typeof window.SimApp.info === 'function' ? window.SimApp : null;
  const SOLO = !!(NA && (() => { try { return JSON.parse(NA.info()).pkg === 'kr.simtools.assistant'; } catch (e) { return false; } })());   // 단독 앱(SoCool): 런처가 없으니 버전·권한 정보를 이 앱의 ⋯ 메뉴에 둔다
  const esc = s => String(s == null ? '' : s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
  const fmt = ms => { try { return ms ? new Date(Number(ms)).toLocaleString('ko-KR', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false }) + ' (KST)' : '—'; } catch (e) { return '—'; } };

  /* ── 스타일 ── */
  function css() {
    if (document.getElementById('simvmCss')) return;
    const st = document.createElement('style'); st.id = 'simvmCss';
    st.textContent =
      '.simvm-btn{flex:none;display:inline-flex;align-items:center;justify-content:center;width:34px;height:34px;padding:0;margin-left:2px;border:0;border-radius:10px;background:transparent;color:var(--text,#fff);cursor:pointer;-webkit-tap-highlight-color:transparent}' +
      '.simvm-btn:active{background:rgba(127,127,127,.25)}.simvm-btn svg{width:20px;height:20px;fill:currentColor;pointer-events:none}' +
      '.simvm-pop{position:fixed;z-index:2147482000;min-width:176px;background:var(--panel,#1c1f2a);color:var(--text,#fff);border:1px solid var(--line,#333a4d);border-radius:12px;padding:6px;box-shadow:0 10px 28px rgba(0,0,0,.55)}' +
      '.simvm-pop button{display:flex;align-items:center;gap:10px;width:100%;text-align:left;border:0;background:transparent;color:inherit;font:inherit;font-size:15px;padding:11px 12px;border-radius:8px;cursor:pointer;white-space:nowrap}' +
      '.simvm-pop button:active{background:rgba(127,127,127,.22)}' +
      '.simvm-ov{position:fixed;inset:0;z-index:2147482500;background:rgba(0,0,0,.6);display:flex;align-items:center;justify-content:center;padding:16px}' +
      '.simvm-card{width:min(420px,100%);max-height:calc(100dvh - 32px);display:flex;flex-direction:column;background:var(--panel,#1c1f2a);color:var(--text,#fff);border:1px solid var(--line,#333a4d);border-radius:16px;box-shadow:0 18px 50px rgba(0,0,0,.6);overflow:hidden}' +
      '.simvm-hd{display:flex;align-items:center;gap:8px;padding:14px 16px;border-bottom:1px solid var(--line,#333a4d)}.simvm-hd b{flex:1;font-size:17px}' +
      '.simvm-x{border:0;background:transparent;color:var(--sub,#9aa3b5);font-size:20px;line-height:1;padding:4px 8px;cursor:pointer}' +
      '.simvm-bd{padding:6px 16px 14px;overflow:auto;-webkit-overflow-scrolling:touch}' +
      '.simvm-row{display:flex;justify-content:space-between;gap:14px;padding:10px 0;border-bottom:1px solid var(--line,#333a4d);font-size:14.5px}.simvm-row:last-child{border-bottom:0}' +
      '.simvm-row span:first-child{color:var(--sub,#9aa3b5);flex:none}.simvm-row span:last-child{text-align:right;word-break:break-all;font-variant-numeric:tabular-nums}' +
      '.simvm-st{margin:12px 0 4px;padding:10px 12px;border-radius:10px;background:rgba(127,127,127,.14);font-size:14px;line-height:1.55;white-space:pre-line}' +
      '.simvm-st.ok{background:rgba(48,190,110,.16)}.simvm-st.up{background:rgba(255,170,40,.18)}.simvm-st.err{background:rgba(255,91,91,.16)}' +
      '.simvm-act{display:flex;flex-wrap:wrap;gap:8px;margin-top:10px}' +
      '.simvm-act button{flex:1 1 140px;border:1px solid var(--line,#333a4d);background:rgba(127,127,127,.16);color:inherit;font:inherit;font-size:14.5px;font-weight:600;padding:11px 12px;border-radius:10px;cursor:pointer}' +
      '.simvm-act button.pri{background:var(--accent,#4a8cff);border-color:transparent;color:#fff}.simvm-act button:disabled{opacity:.55}' +
      '.simvm-pr{display:flex;align-items:center;gap:12px;padding:12px 0;border-bottom:1px solid var(--line,#333a4d)}.simvm-pr:last-of-type{border-bottom:0}' +
      '.simvm-pr .tx{flex:1;min-width:0}.simvm-pr .tx b{display:block;font-size:15px}.simvm-pr .tx small{display:block;color:var(--sub,#9aa3b5);font-size:12.5px;margin-top:2px}' +
      '.simvm-sw{position:relative;flex:none;width:46px;height:26px;border-radius:99px;border:0;padding:0;background:#3a4056;cursor:pointer;transition:background .15s}.simvm-sw::after{content:"";position:absolute;top:3px;left:3px;width:20px;height:20px;border-radius:50%;background:#fff;transition:left .15s}' +
      '.simvm-sw.on{background:var(--ok,#30be6e)}.simvm-sw.on::after{left:23px}.simvm-sw[disabled]{opacity:.5;cursor:default}' +
      'i.simvm-sw{display:inline-block;flex:none;pointer-events:none}' +
      '.simvm-note{margin-top:10px;color:var(--sub,#9aa3b5);font-size:12.5px;line-height:1.55}' +
      '.simvm-toast{position:fixed;left:50%;bottom:calc(28px + env(safe-area-inset-bottom));transform:translateX(-50%);z-index:2147483200;max-width:86vw;background:rgba(20,22,30,.95);color:#fff;border:1px solid #3b4258;border-radius:12px;padding:11px 16px;font-size:14px;text-align:center}';
    document.head.appendChild(st);
  }
  function toast(t) {
    css(); const e = document.createElement('div'); e.className = 'simvm-toast'; e.textContent = t; document.body.appendChild(e);
    setTimeout(() => e.remove(), 3200);
  }

  /* ── 팝업 창 ── */
  let cur = null;
  function closeModal() { if (cur) { cur.remove(); cur = null; } window.__simAppPerm = null; window.__simAppUpd = null; window.__simAppUpdSt = null; }
  function modal(title) {
    css(); closeModal();
    const ov = document.createElement('div'); ov.className = 'simvm-ov'; ov.setAttribute('role', 'dialog'); ov.setAttribute('aria-modal', 'true');
    ov.innerHTML = '<div class="simvm-card"><div class="simvm-hd"><b>' + esc(title) + '</b><button class="simvm-x" aria-label="닫기">✕</button></div><div class="simvm-bd"></div></div>';
    ov.addEventListener('click', e => { if (e.target === ov) closeModal(); });
    ov.querySelector('.simvm-x').onclick = closeModal;
    document.body.appendChild(ov); cur = ov;
    return ov.querySelector('.simvm-bd');
  }

  /* ── 화면(웹) 버전: 서비스 워커 캐시 이름의 번호 ── */
  const WEBOK = location.protocol !== 'file:';   // 앱 안에 넣어 둔 오프라인 화면(file://)에는 화면(웹) 버전이 없다
  async function webVer() {
    if (!WEBOK) return 0;
    try { const ks = await caches.keys(); return ks.map(k => /^simwebtools-shell-v(\d+)$/.exec(k)).filter(Boolean).map(m => +m[1]).sort((a, b) => b - a)[0] || 0; } catch (e) { return 0; }
  }
  async function webLatest() {
    if (!WEBOK) return -1;
    try {
      const r = await fetch(new URL('sw.js', location.href).href + '?t=' + Date.now(), { cache: 'no-store' });
      const m = /simwebtools-shell-v(\d+)/.exec(await r.text()); return m ? +m[1] : 0;
    } catch (e) { return 0; }
  }
  async function webApply() {   // 저장된 데이터는 건드리지 않고, 화면 파일 캐시만 지우고 새로 받는다
    try { const rs = await navigator.serviceWorker.getRegistrations(); await Promise.all(rs.map(r => r.unregister())); } catch (e) {}
    try { const ks = await caches.keys(); await Promise.all(ks.filter(k => /^simwebtools-shell/.test(k)).map(k => caches.delete(k))); } catch (e) {}
    location.reload();
  }
  /* 자동 업데이트: 화면(웹) 버전이 새로 올라오면 사람이 Ctrl+F5 를 누르지 않아도 스스로 캐시를 비우고 새로 받는다 (저장된 데이터는 그대로). 앱 APK 는 건드리지 않는다 */
  (function autoWeb() {
    if (!WEBOK || !('caches' in window)) return;
    let t0 = 0, busy = false;
    async function check() {
      if (busy || Date.now() - t0 < 3 * 60000) return; busy = true; t0 = Date.now();
      try {
        const cur = await webVer(), lat = await webLatest();
        if (cur > 0 && lat > cur) {
          const k = 'SIM_AUTOREF', n = +(sessionStorage.getItem(k) || 0);
          if (n < 2) { sessionStorage.setItem(k, String(n + 1)); await webApply(); return; }   // 새로 받았는데도 그대로면 무한 새로고침 방지
        } else sessionStorage.removeItem('SIM_AUTOREF');
      } catch (e) {} busy = false;
    }
    setTimeout(check, 2500);
    document.addEventListener('visibilitychange', () => { if (!document.hidden) setTimeout(check, 800); });
  })();
  const OLDAPK = !NA && !!(window.SimSession || window.SimShare);   // 안드로이드 앱인데 ⋯ 메뉴 창구(SimApp)가 아직 없는 옛 APK
  const browserDl = () => { try { const u = new URL(SOLO ? 'get-socool.html' : 'get-app.html', location.href).href; if (window.SimSession && window.SimSession.openBrowser) window.SimSession.openBrowser(u); else window.open(u, '_blank'); } catch (e) {} };   // 앱 안 내려받기가 막힐 때: 브라우저로 받기
  const nativeInfo = () => { try { return NA ? JSON.parse(NA.info()) : null; } catch (e) { return null; } };
  const appName = () => { const h = document.querySelector('header h1, .bar h1'); return h ? h.textContent.replace(/\s+/g, ' ').trim() : document.title; };

  /* ── 버전 정보 ── */
  async function openVer() {
    const bd = modal('버전 정보');
    bd.innerHTML = '<div class="simvm-st">불러오는 중…</div>';
    const info = nativeInfo(), wv = await webVer();
    /* 옛 개별 앱·옛 런처에서 열었다면: 통합 SIM Tools 앱으로 옮기도록 안내하고 받기 버튼을 준다 */
    if (OLDAPK || (info && !info.suite && info.pkg !== 'kr.simtools.app')) {
      const NEW = new URL('get-app.html', location.href).href;   // 옛 앱의 브라우저 열기는 이 사이트 주소만 허용하므로, 받기 페이지를 거친다
      bd.innerHTML = (info ? [['앱', info.name], ['버전', info.versionName || '—'], ['빌드 날짜', fmt(info.buildTime)]].map(r => '<div class="simvm-row"><span>' + esc(r[0]) + '</span><span>' + esc(r[1]) + '</span></div>').join('') : '') +
        '<div class="simvm-st up"><b>통합된 새로운 앱이 있습니다</b>\n런처와 모든 도구가 하나의 SIM Tools 앱으로 합쳐졌어요. 새 앱을 받아 설치한 뒤, 이 앱의 ⋯ → 기기 동기화로 기존 데이터를 옮기고(또는 같은 계정으로 로그인) 이 앱은 지워 주세요.</div>' +
        '<div class="simvm-act"><button id="svNew" class="pri">⬇ 새 SIM Tools 앱 받기</button></div>';
      bd.querySelector('#svNew').onclick = () => {
        try { if (window.SimSession && typeof window.SimSession.openBrowser === 'function') { window.SimSession.openBrowser(NEW); return; } } catch (e) {}
        try { window.open(NEW, '_blank'); } catch (e) { location.href = NEW; }
      };
      return;
    }
    const rows = info && info.suite ? [   // 통합 앱: 버전은 하나(앱·화면 공통)
      ['앱', info.name], ['버전', (info.versionName || '—')], ['빌드 날짜', fmt(info.buildTime)], ['패키지', info.pkg], ['안드로이드', 'API ' + info.sdk]
    ] : info ? [
      ['앱', info.name], ['버전', info.versionName || '—'], ['빌드 번호', '#' + info.build], ['빌드 날짜', fmt(info.buildTime)],
      ['화면(웹) 버전', WEBOK ? (wv ? 'v' + wv : '—') : '오프라인 화면'], ['패키지', info.pkg], ['안드로이드', 'API ' + info.sdk]
    ] : [
      ['앱', appName()], ['실행 방식', OLDAPK ? '안드로이드 앱(구버전)' : '웹(브라우저·설치형 웹앱)'], ['화면(웹) 버전', wv ? 'v' + wv : '—']
    ];
    bd.innerHTML = rows.map(r => '<div class="simvm-row"><span>' + esc(r[0]) + '</span><span>' + esc(r[1]) + '</span></div>').join('') +
      '<div class="simvm-st' + (OLDAPK ? ' up' : '') + '" id="svSt">' + (OLDAPK ? '이 앱은 구버전이라 빌드 번호·앱 업데이트를 여기서 볼 수 없어요.\nSIM Tools 런처 → 앱 추가에서 이 앱을 업데이트(재설치)하면 모든 기능이 열려요.' : '"업데이트 확인"을 눌러 새 버전이 있는지 확인하세요.') + '</div>' +
      '<div class="simvm-act"><button id="svChk" class="pri">🔄 업데이트 확인</button><button id="svApp" class="pri" hidden>⬇ 앱 업데이트</button><button id="svBr" class="pri" hidden>🌐 브라우저로 받기</button><button id="svWeb" class="pri" hidden>♻ 화면 새로 받기</button></div>';
    const $ = id => bd.querySelector('#' + id), st = (t, k) => { const e = $('svSt'); if (e) { e.className = 'simvm-st' + (k ? ' ' + k : ''); e.textContent = t; } };
    $('svWeb').onclick = () => { st('화면을 새로 받는 중…'); webApply(); };
    $('svApp').onclick = () => { if (NA) NA.installUpdate(); };
    $('svBr').onclick = browserDl;
    window.__simAppUpdSt = s => s.indexOf('prog:') === 0 ? (p => st('내려받는 중 ' + p[1] + '%' + (p[2] ? ' — ' + p[2] : ''), 'up'))(s.split(':')) : s === 'wait' ? st('내려받았어요. 이 화면으로 돌아오면 설치 화면이 열려요.', 'up') : s.indexOf('failc') === 0 ? (st('내려받기 실패 (코드 ' + s.slice(5) + '). 인터넷·저장공간을 확인하고 다시 시도하거나, 아래 "브라우저로 받기"로 받아 설치해 주세요.', 'err'), $('svBr').hidden = false) : st(s === 'start' ? '새 버전을 내려받는 중… (알림창에서 진행 상황을 볼 수 있어요)' : s === 'browser' ? '브라우저에서 내려받은 뒤, 받은 파일을 열어 설치해 주세요.' : s === 'done' ? '내려받았어요. 설치 화면에서 "설치"를 눌러 주세요.' : s === 'perm' ? '설정에서 "이 출처 허용"을 켠 뒤 돌아와 다시 눌러 주세요.' : '내려받기·설치에 실패했어요. 인터넷을 확인하고 다시 시도해 주세요.', s === 'fail' || s === 'perm' ? 'err' : 'up');
    $('svChk').onclick = async () => {
      const b = $('svChk'); b.disabled = true; st('확인하는 중…');
      const nat = NA ? new Promise(res => { const t = setTimeout(() => res({ ok: false, err: '응답 없음' }), 15000); window.__simAppUpd = r => { clearTimeout(t); res(r || { ok: false }); }; NA.checkUpdate(); }) : Promise.resolve(null);
      const [wl, nr] = await Promise.all([webLatest(), nat]);
      b.disabled = false; const lines = []; let need = false, bad = false;
      if (nr) {
        if (nr.ok) { if (nr.need) { need = true; lines.push('앱: 새 빌드 #' + nr.latest + ' 있음 (현재 #' + nr.current + ')'); } else lines.push('앱: 최신 빌드예요 (#' + nr.current + ')'); }
        else { bad = true; lines.push('앱: 확인하지 못했어요 (인터넷 확인)'); }
      }
      const SU = !!(info && info.suite);
      if (SU) {   // 통합 앱: 화면(웹)은 알아서 최신으로 맞추고, 사용자에게는 버전 하나만 보여준다
        const wn = wl > 0 && (!wv || wl > wv);
        if (!bad && !need) { st('최신 버전이에요 (' + (info.versionName || '') + ')\n화면(웹) 변경은 내려받지 않고 앱을 열 때 자동으로 반영돼요.', 'ok'); if (wn && !SOLO) setTimeout(webApply, 600); }
        else if (need) { $('svApp').hidden = false; st('새 버전이 있어요 (빌드 #' + nr.latest + ', 현재 #' + nr.current + ')\n"앱 업데이트"를 누르면 설치 파일을 받아요.', 'up'); }
        else st('확인하지 못했어요. 인터넷을 확인해 주세요.', 'err');
        return;
      }
      let webNeed = false;
      if (wl < 0) lines.push('화면: 앱 안의 오프라인 화면이라 확인하지 않아요');
      else if (wl) { if (wv && wl > wv) { webNeed = true; lines.push('화면: 새 버전 v' + wl + ' 있음 (현재 v' + wv + ')'); } else lines.push('화면: 최신이에요 (v' + (wv || wl) + ')'); }
      else { bad = true; lines.push('화면: 확인하지 못했어요 (인터넷 확인)'); }
      $('svApp').hidden = !need; $('svWeb').hidden = !webNeed && !need && !(wl > 0 && !wv);
      if (!$('svWeb').hidden && !webNeed) $('svWeb').textContent = '♻ 화면 새로 받기';
      st(lines.join('\n') + (need ? '\n\n⬇ "앱 업데이트"를 눌러 설치하세요.' : webNeed ? '\n\n♻ "화면 새로 받기"를 눌러 주세요.' : ''), bad ? 'err' : (need || webNeed) ? 'up' : 'ok');
    };
  }


  /* ── 단독 앱(SoCool): 실행할 때 새 앱 버전(APK)이 있는지 확인해 알려 준다. 화면(웹)만 바뀐 것은 내려받지 않고 자동 반영 ── */
  if (SOLO && NA && typeof NA.checkUpdate === 'function') setTimeout(() => {
    try {
      const ASK = 'SIM_UPD_ASK', t = setTimeout(() => { window.__simAppUpd = null; }, 20000);
      window.__simAppUpd = r => {
        clearTimeout(t); window.__simAppUpd = null;
        if (!r || !r.ok || !r.need) return;
        let last = ''; try { last = localStorage.getItem(ASK) || ''; } catch (e) {}
        const [lb, lt] = last.split('|'); if (lb === String(r.latest) && Date.now() - (+lt || 0) < 12 * 3600e3) return;   // 같은 새 버전은 12시간에 한 번만 알린다
        try { localStorage.setItem(ASK, r.latest + '|' + Date.now()); } catch (e) {}
        const bd = modal('새 버전이 있어요');
        bd.innerHTML = '<div class="simvm-st up">SoCool 새 버전(빌드 #' + esc(r.latest) + ', 현재 #' + esc(r.current) + ')이 나왔어요.\n"지금 업데이트"를 누르면 설치 파일을 받아요.</div><div class="simvm-act"><button id="nvGo" class="pri">⬇ 지금 업데이트</button><button id="nvBr" class="pri">🌐 브라우저로 받기</button><button id="nvLater">나중에</button></div>';
        const st = x => { const e = bd.querySelector('.simvm-st'); if (e) e.textContent = x; };
        bd.querySelector('#nvLater').onclick = closeModal; bd.querySelector('#nvBr').onclick = browserDl;
        bd.querySelector('#nvGo').onclick = () => { bd.querySelector('#nvGo').disabled = true; st('내려받는 중…'); window.__simAppUpdSt = x => st(String(x).indexOf('prog:') === 0 ? '내려받는 중 ' + String(x).split(':')[1] + '%' : x === 'wait' ? '내려받았어요. 설치 화면이 열려요.' : String(x).indexOf('fail') === 0 ? '내려받기에 실패했어요. "브라우저로 받기"를 눌러 주세요.' : '설치 화면을 여는 중…'); try { NA.installUpdate(); } catch (e) { st('업데이트를 시작하지 못했어요. ⋯ → 버전·업데이트에서 다시 해 주세요.'); } };
      };
      NA.checkUpdate();
    } catch (e) {}
  }, 5000);

  /* ── 권한 정보 ── */
  async function webPerms() {
    const list = [['camera', '카메라', '명함·문서 스캔, 사진 촬영', 'camera'], ['mic', '마이크', '음성 입력·받아쓰기', 'microphone'], ['location', '위치', '현재 위치 등록·길안내', 'geolocation'], ['notif', '알림', '새 소식 알림', 'notifications']];
    const out = [];
    for (const [id, label, desc, name] of list) {
      let state = 'unknown'; try { state = (await navigator.permissions.query({ name })).state; } catch (e) {}
      out.push({ id, label, desc, granted: state === 'granted', state });
    }
    return out;
  }
  async function openPerm() {
    const bd = modal('권한 정보');
    if (OLDAPK) { bd.innerHTML = '<div class="simvm-st up">이 앱은 구버전이라 권한을 여기서 바꿀 수 없어요.\nSIM Tools 런처 → 앱 추가에서 이 앱을 업데이트(재설치)해 주세요.</div>'; return; }
    let list = [], busy = false, ask = '';
    const load = async () => {
      if (NA) { try { list = JSON.parse(NA.perms() || '[]'); } catch (e) { list = []; } }
      else list = await webPerms();
      paint();
    };
    const cur13 = NA && (nativeInfo() || {}).sdk >= 33;
    const paint = () => {
      bd.innerHTML = (list.length ? list.map(p =>
        '<div class="simvm-pr"><div class="tx"><b>' + esc(p.label) + '</b><small>' + (ask === p.id ? '끌까요? ' + (cur13 ? '(앱이 잠시 종료돼요)' : '(폰 설정 화면이 열려요)') + ' <a href="#" data-y="' + esc(p.id) + '" style="color:var(--accent,#4a8cff);font-weight:700">끄기</a> · <a href="#" data-n="1" style="color:inherit">취소</a>' : esc(p.desc) + ' · ' + (p.granted ? '허용됨' : p.state === 'denied' ? '거절됨' : '꺼짐')) + '</small></div>' +
        '<button class="simvm-sw' + (p.granted ? ' on' : '') + '" role="switch" aria-checked="' + !!p.granted + '" aria-label="' + esc(p.label) + '" data-id="' + esc(p.id) + '"' + (NA ? '' : ' disabled') + '></button></div>').join('')
        : '<div class="simvm-st">이 앱이 사용하는 권한이 없어요.</div>') +
        (NA ? '<div class="simvm-act"><button id="pvSet">⚙ 폰 앱 설정 열기</button></div>'
          : '<div class="simvm-note">웹 브라우저에서는 여기서 바꿀 수 없어요. 주소창 왼쪽 자물쇠 → 사이트 설정에서 바꾸세요. 안드로이드 앱에서는 이 화면에서 켜고 끌 수 있어요.</div>');
      const set = bd.querySelector('#pvSet'); if (set) set.onclick = () => NA.openSettings();
    };
    bd.addEventListener('click', e => {
      const y = e.target.closest && e.target.closest('a[data-y]'), n = e.target.closest && e.target.closest('a[data-n]');
      if (y) { e.preventDefault(); ask = ''; NA.revokePerm(y.dataset.y); return; }
      if (n) { e.preventDefault(); ask = ''; paint(); return; }
      const b = e.target.closest && e.target.closest('.simvm-sw'); if (!b || !NA || busy) return;
      const p = list.find(x => x.id === b.dataset.id); if (!p) return;
      if (!p.granted) NA.requestPerm(p.id);
      else if (p.special) { if (p.id !== 'sms') toast('폰 설정에서 끌 수 있어요'); NA.requestPerm(p.id); }
      else { ask = p.id; paint(); }
    });
    window.__simAppPerm = (id, ok, perma) => { load(); if (perma) { toast('"다시 묻지 않음" 상태예요. 폰 설정에서 켜 주세요'); setTimeout(() => NA && NA.openSettings(), 900); } else if (!ok) toast('허용하지 않았어요'); };
    const back = () => { if (document.visibilityState === 'visible' && cur) load(); };
    document.addEventListener('visibilitychange', back); window.addEventListener('focus', back);
    await load();
  }

  /* ── ⋯ 버튼과 작은 메뉴 ── */
  let pop = null;
  /* 관리자 대시보드: 소유자(심정환) 계정으로 로그인했을 때만 ⋯ 메뉴에 보인다 */
  (window.simAppMenuExtra = window.simAppMenuExtra || []).push({ icon: '📊', label: '대시보드', show: () => !!(window.simAuth && window.simAuth.isOwner && window.simAuth.isOwner()), run: () => { location.href = 'dashboard.html'; } });
  const closePop = () => { if (pop) { pop.remove(); pop = null; } };
  function openPop(btn) {
    closePop(); css();
    const r = btn.getBoundingClientRect();
    pop = document.createElement('div'); pop.className = 'simvm-pop'; pop.setAttribute('role', 'menu');
    pop.style.top = Math.round(r.bottom + 6) + 'px'; pop.style.right = Math.max(8, Math.round(innerWidth - r.right)) + 'px';
    // 화면(페이지)이 자기 항목을 더하려면(불러오는 순서와 무관):
    //   누르면 실행:  (window.simAppMenuExtra = window.simAppMenuExtra || []).push({ icon:'📡', label:'이름', run(){...} })
    //   스위치형:     (window.simAppMenuExtra = window.simAppMenuExtra || []).push({ icon:'🔊', label:'이름', get(){return true}, set(v){...} })
    const all = Array.isArray(window.simAppMenuExtra) ? window.simAppMenuExtra.filter(x => x && x.label && !(typeof x.show === 'function' && !x.show())) : [];
    const sws = all.filter(x => typeof x.get === 'function' && typeof x.set === 'function'), ex = all.filter(x => typeof x.run === 'function').sort((a, b) => (a.label === '로그아웃') - (b.label === '로그아웃'));
    pop.innerHTML = sws.map((x, i) => '<button role="menuitemcheckbox" data-s="' + i + '" aria-checked="' + !!x.get() + '"><span>' + esc(x.icon || '•') + '</span><span style="flex:1">' + esc(x.label) + '</span><i class="simvm-sw' + (x.get() ? ' on' : '') + '"></i></button>').join('') +
      (sws.length ? '<div style="height:1px;background:var(--line,#333a4d);margin:4px 6px"></div>' : '') +
      ((LAUNCHER || SOLO) ? '<button role="menuitem" data-k="ver"><span>ⓘ</span><span>' + (SOLO ? '버전·업데이트' : '버전 정보') + '</span></button><button role="menuitem" data-k="perm"><span>🔐</span><span>권한 정보</span></button>' : '') +
      ex.map((x, i) => '<button role="menuitem" data-x="' + i + '"><span>' + esc(x.icon || '•') + '</span><span>' + esc(x.label) + '</span></button>').join('');
    pop.addEventListener('click', e => {
      const sx = e.target.closest('button[data-s]');
      if (sx) { const x = sws[+sx.dataset.s]; try { x.set(!x.get()); } catch (err) {} const on = !!x.get(); sx.setAttribute('aria-checked', on); sx.querySelector('.simvm-sw').classList.toggle('on', on); return; }   // 메뉴는 닫지 않고 그 자리에서 바뀐다
      const x = e.target.closest('button[data-x]'); if (x) { closePop(); try { ex[+x.dataset.x].run(); } catch (err) {} return; }
      const b = e.target.closest('button[data-k]'); if (!b) return; closePop(); open(b.dataset.k);
    });
    document.body.appendChild(pop);
    /* 세로가 짧은 화면(차량 디스플레이 등)에서 메뉴 아래쪽이 잘리지 않게: 남는 높이만큼만 보이게 하고 넘치면 스크롤 */
    const vh = (window.visualViewport && window.visualViewport.height) || window.innerHeight;
    pop.style.maxHeight = Math.max(120, Math.round(vh - r.bottom - 14)) + 'px'; pop.style.overflowY = 'auto'; pop.style.overscrollBehavior = 'contain';
  }
  function open(kind) { closePop(); return kind === 'perm' ? openPerm() : openVer(); }
  document.addEventListener('click', e => { if (pop && !pop.contains(e.target) && !(e.target.closest && e.target.closest('.simvm-btn'))) closePop(); }, true);
  // 메뉴가 열린 채 뒤 화면을 밀거나(터치·휠·스크롤) 화면 크기가 바뀌면 메뉴를 닫는다(메뉴 안쪽 스크롤은 제외)
  const outside = e => !(pop && e.target && e.target.nodeType === 1 && pop.contains(e.target));
  ['touchmove', 'wheel', 'scroll'].forEach(t => document.addEventListener(t, e => { if (pop && outside(e)) closePop(); }, { capture: true, passive: true }));
  window.addEventListener('resize', () => closePop());
  document.addEventListener('keydown', e => { if (e.key === 'Escape') { closePop(); closeModal(); } });

  function mountBar(back) {
    const bar = back.closest('header, .bar'); if (!bar || bar.querySelector(':scope > .simvm-btn')) return;
    if (!LAUNCHER && !(Array.isArray(window.simAppMenuExtra) && window.simAppMenuExtra.some(x => x && x.label && typeof x.show !== 'function'))) return;   // 도구 화면은 자기 항목(방송찾기 등)이 있을 때만 ⋯ 버튼을 둔다
    if (bar.querySelector('[aria-label="더보기"], [data-h="more"]')) return;   // 이미 ⋯ 더보기 메뉴가 있는 화면(SIM Phone·SIM Folder)은 그 메뉴 안에 항목을 넣는다
    css();
    const b = document.createElement('button'); b.type = 'button'; b.className = 'simvm-btn'; b.title = '더보기'; b.setAttribute('aria-label', '더보기'); b.setAttribute('aria-haspopup', 'menu');
    b.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="5" r="1.9"/><circle cx="12" cy="12" r="1.9"/><circle cx="12" cy="19" r="1.9"/></svg>';
    b.onclick = e => { e.stopPropagation(); pop ? closePop() : openPop(b); };
    bar.appendChild(b);
    // 좁은 화면에서 상단 바가 넘치면 간격·제목 글자를 조금 줄인다(보일 때만 측정할 수 있다)
    if (bar.clientWidth && bar.scrollWidth > bar.clientWidth + 1) {
      bar.style.gap = '4px';
      const h = bar.querySelector('h1');
      if (bar.scrollWidth > bar.clientWidth + 1 && h) h.style.fontSize = '15px';
    }
  }
  function mount() {   // 런처(index.html)는 상단 바에 '‹ 뒤로'가 없고 자체 ⋯ 메뉴에서 연다. 폴더처럼 상단 바를 나중에 그리는 화면도 따라간다.
    document.querySelectorAll('header a.back[href="index.html"], .bar a.back[href="index.html"]').forEach(mountBar);
  }
  let mo = 0;
  const watch = () => { if (mo) return; mo = requestAnimationFrame(() => { mo = 0; mount(); }); };
  window.simAppMenu = { open, mount };
  const start = () => { mount(); [400, 1500, 4000].forEach(t => setTimeout(mount, t)); try { new MutationObserver(watch).observe(document.body, { childList: true, subtree: true }); } catch (e) {} };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start); else start();
})();
