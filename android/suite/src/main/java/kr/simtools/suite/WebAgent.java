package kr.simtools.suite;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 쏘쿨 백그라운드 브라우저(WebAgent) — 폰 안의 WebView 1개로 사이트를 열어 두고, 사용자가 로그인할 때만
 * 같은 WebView 를 로그인 시트(Dialog)에 옮겨 붙여 화면으로 보여 준다. 닫으면 숨김 컨테이너로 되돌려
 * 쿠키·세션·현재 DOM 을 그대로 유지한다(같은 인스턴스라서 로그인 상태가 살아 있다).
 *
 * 보안:
 *  - 저장된 비밀번호는 VaultStore(Keystore AES-GCM)에서 네이티브 안에서만 복호화하고,
 *    현재 페이지 호스트가 금고 호스트와 일치하고 https 일 때만 evaluateJavascript 로 로그인 칸에 직접 넣는다.
 *    비밀번호는 JS 브리지·AI·서버로 절대 반환하지 않는다.
 *  - 시트의 [현재 입력 저장] 은 사용자가 입력한 아이디·비밀번호를 evaluateJavascript 로 네이티브 콜백에만 받아
 *    확인 창을 띄운 뒤 암호화 저장한다(웹 페이지에 저장용 JS 브리지를 노출하지 않는다).
 *  - http/https 주소만 열고, 내부망·로컬 주소는 막는다.
 */
final class WebAgent {

    private final Context appCtx;
    private Handler ui;
    private volatile Activity act;
    private volatile WebView wv;
    private FrameLayout hidden;      // Activity content 맨 뒤의 숨김 컨테이너(INVISIBLE 이지만 layout 은 계산된다)
    private FrameLayout sheetHost;   // 시트(Dialog) 안 WebView 자리
    private Dialog sheet;
    private TextView hostTv;
    private Button fillBtn, saveBtn;
    private volatile boolean visible;
    private volatile boolean loading;
    private volatile String pageTitle = "";
    private volatile boolean destroyed;

    WebAgent(Activity a) {
        this.act = a;
        this.appCtx = a.getApplicationContext();
        this.ui = new Handler(Looper.getMainLooper());
    }

    Object bridge() { return new Bridge(this); }

    /* ───── JS 브리지(SimWebAgent) — 비밀번호를 돌려주는 메서드는 절대 두지 않는다 ───── */
    static final class Bridge {
        private final WebAgent a;
        Bridge(WebAgent a) { this.a = a; }

        @JavascriptInterface public String open(String url) { return a.jOpen(url); }
        @JavascriptInterface public String show(String title) { return a.jShow(title); }
        @JavascriptInterface public String hide() { return a.jHide(); }
        @JavascriptInterface public String state() { return a.jState(); }
        @JavascriptInterface public String readText(String maxLen) { return a.jReadText(maxLen); }
        @JavascriptInterface public String fillSaved() { return a.jFillSaved(); }
        @JavascriptInterface public String clickText(String label) { return a.jClickText(label); }
        @JavascriptInterface public String evalRead(String js) { return a.jEvalRead(js); }
        @JavascriptInterface public String listLogins() { return a.jListLogins(); }
        @JavascriptInterface public String list() { return a.jListLogins(); }
        @JavascriptInterface public String hasLogin(String host) { return a.jHasLogin(host); }
        @JavascriptInterface public String removeLogin(String host) { return a.jRemoveLogin(host); }
        @JavascriptInterface public String clearSession(String hostOrAll) { return a.jClearSession(hostOrAll); }
    }

    /* ───── 공통 도우미 ───── */
    private static String err(String msg) {
        try { return new JSONObject().put("ok", false).put("error", msg == null || msg.isEmpty() ? "오류" : msg).toString(); }
        catch (Exception e) { return "{\"ok\":false,\"error\":\"오류\"}"; }
    }

    private static String msg(Throwable t) {
        if (t == null) return "오류";
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    /** UI 스레드에서 실행하고 끝날 때까지 최대 ms 기다린다(이미 UI 스레드면 바로 실행) */
    private boolean onUi(Runnable r, long ms) {
        if (Looper.myLooper() == Looper.getMainLooper()) { try { r.run(); } catch (Throwable ignore) {} return true; }
        final CountDownLatch l = new CountDownLatch(1);
        boolean posted = ui.post(new Runnable() { @Override public void run() { try { r.run(); } catch (Throwable ignore) {} finally { l.countDown(); } } });
        if (!posted) return false;
        try { return l.await(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { return false; }
    }

    private void toast(final String m) {
        try {
            ui.post(new Runnable() { @Override public void run() { try { Toast.makeText(appCtx, m, Toast.LENGTH_SHORT).show(); } catch (Throwable ignore) {} } });
        } catch (Throwable ignore) {}
    }

    private static boolean isSafeUrl(String u) {
        try {
            Uri x = Uri.parse(u);
            String sch = x.getScheme(), h = x.getHost() == null ? "" : x.getHost().toLowerCase(Locale.ROOT);
            if (!("http".equals(sch) || "https".equals(sch)) || h.isEmpty() || !h.contains(".")) return false;
            if (h.endsWith(".local") || h.endsWith(".internal")) return false;
            if (h.matches("^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|0\\.).*") || h.matches("^172\\.(1[6-9]|2\\d|3[01])\\..*")) return false;
            return true;
        } catch (Exception e) { return false; }
    }

    /** 백그라운드 WebView 준비(UI 스레드에서만) */
    private boolean ensure() {
        if (destroyed || act == null) return false;
        if (wv != null) return true;
        try {
            ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
            if (content == null) return false;
            hidden = new FrameLayout(act);
            hidden.setVisibility(View.INVISIBLE);   // 그리지도 터치받지도 않지만 measure/layout 은 계산돼 DOM 이 살아 있다
            content.addView(hidden, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            WebView w = new WebView(act);
            w.setBackgroundColor(Color.WHITE);
            WebSettings s = w.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setDatabaseEnabled(true);
            s.setJavaScriptCanOpenWindowsAutomatically(false);
            s.setSupportMultipleWindows(false);
            s.setMediaPlaybackRequiresUserGesture(true);
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);
            // 기기 WebView 기본 UA(모바일) 그대로 쓴다
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            try { cm.setAcceptThirdPartyCookies(w, true); } catch (Throwable ignore) {}

            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView v, String url, Bitmap favicon) {
                    loading = true; refreshBar();
                }
                @Override public void onPageFinished(WebView v, String url) {
                    loading = false;
                    try { pageTitle = v.getTitle() == null ? "" : v.getTitle(); } catch (Throwable ignore) {}
                    refreshBar();
                }
                @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                    try {
                        Uri u = r.getUrl();
                        String sch = u == null ? "" : String.valueOf(u.getScheme());
                        return !("http".equals(sch) || "https".equals(sch));   // intent:·market:·file: 같은 주소는 막는다
                    } catch (Throwable t) { return true; }
                }
            });
            w.setWebChromeClient(new WebChromeClient());
            hidden.addView(w, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            wv = w;
            return true;
        } catch (Throwable t) { return false; }
    }

    /** evaluateJavascript 결과를 기다려 돌려준다(문자열이면 따옴표·이스케이프를 풀어서). 블로킹 — UI 스레드에서 부르면 안 된다 */
    private String jsEval(final String script, long ms) {
        final WebView w = wv;
        if (w == null) return null;
        final String[] out = new String[1];
        final CountDownLatch l = new CountDownLatch(1);
        boolean posted = ui.post(new Runnable() { @Override public void run() {
            try {
                w.evaluateJavascript(script, new ValueCallback<String>() {
                    @Override public void onReceiveValue(String v) { out[0] = v; l.countDown(); }
                });
            } catch (Throwable t) { l.countDown(); }
        } });
        if (!posted) return null;
        try { l.await(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { /* 무시 */ }
        String v = out[0];
        if (v == null || "null".equals(v)) return null;
        try { Object o = new JSONTokener(v).nextValue(); return o instanceof String ? (String) o : String.valueOf(o); }
        catch (Exception e) { return null; }
    }

    /* ───── 시트(Dialog) ───── */
    private void refreshBar() {
        if (hostTv == null) return;
        try {
            Activity a = act; WebView w = wv;
            if (a == null || w == null) return;
            String url = w.getUrl();
            String host = VaultStore.normalizeHost(url == null ? "" : url);
            String t = pageTitle == null ? "" : pageTitle;
            if (t.length() > 22) t = t.substring(0, 22) + "…";
            final String line = host.isEmpty() ? (loading ? "불러오는 중…" : "페이지 없음") : (host + (t.isEmpty() ? "" : " · " + t) + (loading ? " (불러오는 중…)" : ""));
            if (Looper.myLooper() == Looper.getMainLooper()) {
                hostTv.setText(line);
                if (fillBtn != null) fillBtn.setVisibility(!host.isEmpty() && VaultStore.has(a, host) ? View.VISIBLE : View.GONE);
            } else {
                ui.post(new Runnable() { @Override public void run() {
                    try { if (hostTv != null) hostTv.setText(line); } catch (Throwable ignore) {}
                } });
            }
        } catch (Throwable ignore) {}
    }

    private Button mkBtn(String text, String bg, int fg) {
        float dp = act.getResources().getDisplayMetrics().density;
        Button b = new Button(act);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTextColor(fg);
        b.setAllCaps(false);
        try { b.setBackgroundColor(Color.parseColor(bg)); } catch (Throwable ignore) {}
        b.setPadding((int) (8 * dp), 0, (int) (8 * dp), 0);
        b.setMinHeight(0);
        b.setMinimumHeight((int) (38 * dp));
        b.setSingleLine(true);
        return b;
    }

    private void showSheet(String title) {   // UI 스레드에서만
        if (destroyed || act == null || act.isFinishing()) return;
        if (!ensure()) return;
        if (sheet != null && sheet.isShowing()) { refreshBar(); return; }
        try {
            final Activity a = act;
            float dp = a.getResources().getDisplayMetrics().density;
            int pad = (int) (6 * dp);

            Dialog d = new Dialog(a, android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen);
            LinearLayout root = new LinearLayout(a);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.WHITE);

            // 1행: 현재 도메인 + 닫기(백그라운드 유지)
            LinearLayout bar = new LinearLayout(a);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setBackgroundColor(Color.parseColor("#171a23"));
            bar.setPadding((int) (10 * dp), pad, pad, pad);
            hostTv = new TextView(a);
            hostTv.setTextColor(Color.WHITE);
            hostTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            hostTv.setSingleLine(true);
            hostTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            bar.addView(hostTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button close = mkBtn("닫기(백그라운드 유지)", "#2a2f3f", Color.WHITE);
            close.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { hideSheet(); } });
            bar.addView(close, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 2행: 저장된 계정 입력 · 현재 입력 저장
            LinearLayout bar2 = new LinearLayout(a);
            bar2.setOrientation(LinearLayout.HORIZONTAL);
            bar2.setBackgroundColor(Color.parseColor("#222736"));
            bar2.setPadding((int) (8 * dp), pad, (int) (8 * dp), pad);
            fillBtn = mkBtn("🔐 저장된 계정 입력", "#2563eb", Color.WHITE);
            fillBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doFillSavedFromUi(); } });
            saveBtn = mkBtn("현재 입력 저장", "#374151", Color.WHITE);
            saveBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSaveCurrentInputs(); } });
            bar2.addView(fillBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp2.leftMargin = (int) (6 * dp);
            bar2.addView(saveBtn, lp2);
            root.addView(bar2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // WebView 자리(같은 백그라운드 WebView 를 옮겨 붙인다)
            sheetHost = new FrameLayout(a);
            root.addView(sheetHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            // 안내 한 줄
            TextView guide = new TextView(a);
            guide.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            guide.setTextColor(Color.parseColor("#374151"));
            guide.setBackgroundColor(Color.parseColor("#eef2f7"));
            guide.setPadding((int) (10 * dp), pad, (int) (10 * dp), pad);
            guide.setText("캡차·2차인증·비밀번호는 이 화면에서 직접 완료한 뒤 [닫기]를 누르세요. 닫아도 로그인 상태는 백그라운드에 유지됩니다. 비밀번호는 이 폰 안 암호화 금고에만 저장되고 AI·서버로 보내지 않습니다.");
            root.addView(guide, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            d.setContentView(root);
            d.setCancelable(true);
            d.setCanceledOnTouchOutside(false);
            Window dw = d.getWindow();
            if (dw != null) {
                dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                dw.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);   // 비밀번호 화면 캡처 방지
            }
            d.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override public void onDismiss(DialogInterface di) { detachToHidden(); visible = false; sheet = null; sheetHost = null; hostTv = null; fillBtn = null; saveBtn = null; }
            });
            sheet = d;
            visible = true;
            // 같은 WebView 인스턴스를 시트로 옮겨 붙인다 → 쿠키·로그인 상태·현재 DOM 유지
            try { if (hidden != null && wv != null) hidden.removeView(wv); } catch (Throwable ignore) {}
            if (wv != null && sheetHost != null) sheetHost.addView(wv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            refreshBar();
            d.show();
            if (dw != null) dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            try { if (wv != null) wv.requestFocus(); } catch (Throwable ignore) {}
        } catch (Throwable ignore) {}
    }

    /** 시트를 닫고 같은 WebView 를 숨김 컨테이너로 되돌린다(세션 유지) */
    private void detachToHidden() {
        try {
            WebView w = wv;
            if (w == null) return;
            ViewGroup p = (ViewGroup) w.getParent();
            if (p != null) p.removeView(w);
            if (hidden != null) hidden.addView(w, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable ignore) {}
    }

    private void hideSheet() {   // UI 스레드에서만
        if (sheet != null) { try { sheet.dismiss(); } catch (Throwable ignore) {} }
        visible = false;
    }

    /* ───── 브리지 구현 ───── */
    private String jOpen(String url) {
        try {
            if (destroyed || act == null) return err("브라우저를 쓸 수 없어요");
            String u = url == null ? "" : url.trim();
            if (u.isEmpty()) return err("주소가 비었어요");
            if (!u.contains("://")) u = "https://" + u;
            if (!isSafeUrl(u)) return err("http/https 주소만 열 수 있어요");
            final String fu = u;
            onUi(new Runnable() { @Override public void run() { if (ensure() && wv != null) wv.loadUrl(fu); } }, 5000);
            if (wv == null) return err("브라우저를 준비하지 못했어요");
            return new JSONObject().put("ok", true).put("url", fu).put("host", VaultStore.normalizeHost(fu)).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jShow(final String title) {
        try {
            if (destroyed || act == null) return err("브라우저를 쓸 수 없어요");
            onUi(new Runnable() { @Override public void run() { showSheet(title); } }, 6000);
            return jState();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jHide() {
        try {
            onUi(new Runnable() { @Override public void run() { hideSheet(); } }, 4000);
            return new JSONObject().put("ok", true).put("visible", false).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jState() {
        try {
            final String[] b = new String[4];   // url, title, loading, visible
            onUi(new Runnable() { @Override public void run() {
                try {
                    if (wv != null) { b[0] = wv.getUrl(); b[1] = wv.getTitle(); }
                    b[2] = loading ? "1" : "";
                    b[3] = visible ? "1" : "";
                } catch (Throwable ignore) {}
            } }, 4000);
            String url = b[0] == null ? "" : b[0];
            String host = VaultStore.normalizeHost(url);
            Activity a = act;
            boolean has = false;
            String su = "";
            if (a != null && !host.isEmpty()) {
                has = VaultStore.has(a, host);
                if (has) su = VaultStore.getUser(a, host);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true).put("url", url).put("title", b[1] == null ? (pageTitle == null ? "" : pageTitle) : b[1])
             .put("loading", "1".equals(b[2])).put("visible", "1".equals(b[3])).put("host", host)
             .put("hasLogin", has).put("savedUser", su == null ? "" : su);
            return o.toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private static final String READ_JS =
            "(function(){try{"
          + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none';}"
          + "var body=document.body?document.body.innerText:'';"
          + "var ns=document.querySelectorAll('a[href],button,input[type=submit],input[type=button],[role=button]');var it=[];"
          + "for(var i=0;i<ns.length&&it.length<40;i++){var e=ns[i];if(!vis(e))continue;"
          + "var t=String(e.innerText||e.value||e.getAttribute('aria-label')||e.getAttribute('title')||'').replace(/\\s+/g,' ').trim().slice(0,60);if(!t)continue;"
          + "var h=e.tagName.toLowerCase()+(e.tagName==='A'?' href='+String(e.getAttribute('href')||'').slice(0,80):'');it.push(h+': '+t);}"
          + "return JSON.stringify({url:location.href,title:document.title,text:body.replace(/\\s+/g,' ').trim().slice(0,12000),items:it.join('\\n')});"
          + "}catch(x){return JSON.stringify({url:location.href,title:'',text:'',items:'',error:String(x)});}})()";

    private String jReadText(String maxLen) {
        try {
            if (wv == null) return err("먼저 웹 페이지를 열어 주세요");
            int max = 6000;
            try { if (maxLen != null && !maxLen.trim().isEmpty()) max = Integer.parseInt(maxLen.trim()); } catch (Exception ignore) {}
            if (max < 200) max = 200;
            if (max > 20000) max = 20000;
            String raw = jsEval(READ_JS, 12000);
            if (raw == null) return err("페이지를 읽지 못했어요");
            JSONObject page = new JSONObject(raw);
            if (page.has("error")) return err("페이지를 읽지 못했어요: " + page.optString("error"));
            String url = page.optString("url", ""), title = page.optString("title", "");
            String text = page.optString("text", "").replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
            String items = page.optString("items", "").trim();
            String all = text + (items.isEmpty() ? "" : "\n\n[버튼·링크]\n" + items);
            boolean truncated = false;
            if (all.length() > max) { all = all.substring(0, max); truncated = true; }
            JSONObject o = new JSONObject();
            o.put("ok", true).put("url", url).put("title", title).put("host", VaultStore.normalizeHost(url))
             .put("text", all).put("truncated", truncated);
            return o.toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    /** 네이티브 전용: 현재 https 페이지의 로그인 칸에 저장된 아이디·비밀번호를 직접 채운다(전송은 하지 않음) */
    private static String fillScript(String host, String user, String pass) {
        return "(function(h,u,p){try{"
             + "var lh=location.hostname.toLowerCase();if(location.protocol!=='https:'||!(lh===h||lh.endsWith('.'+h)||h.endsWith('.'+lh)))return JSON.stringify({ok:false,err:'domain'});"
             + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none'&&!e.disabled&&!e.readOnly;}"
             + "var pw=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis)[0];if(!pw)return JSON.stringify({ok:false,err:'nopw'});"
             + "var scope=pw.form||document;var ins=[].slice.call(scope.querySelectorAll('input')).filter(function(e){var t=(e.type||'').toLowerCase();return vis(e)&&(t==='text'||t==='email'||t==='tel'||t==='');});"
             + "var us=null;for(var i=0;i<ins.length;i++){if(ins[i].compareDocumentPosition(pw)&4)us=ins[i];}"
             + "var d=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;"
             + "function set(e,v){e.focus();d.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));}"
             + "var uf=false;if(us&&u){set(us,u);uf=true;}set(pw,p);"
             + "return JSON.stringify({ok:true,u:uf,p:true});"
             + "}catch(x){return JSON.stringify({ok:false,err:String(x)});}})("
             + JSONObject.quote(host) + "," + JSONObject.quote(user) + "," + JSONObject.quote(pass) + ")";
    }

    private String jFillSaved() {
        String pass = null, user = null;
        try {
            if (destroyed || act == null) return err("브라우저를 쓸 수 없어요");
            final String[] b = new String[1];
            onUi(new Runnable() { @Override public void run() { try { b[0] = wv == null ? null : wv.getUrl(); } catch (Throwable ignore) {} } }, 4000);
            String url = b[0];
            if (url == null || url.isEmpty()) return err("먼저 웹 페이지를 열어 주세요");
            if (!url.startsWith("https://")) return err("https 주소에서만 자동 입력할 수 있어요");
            String host = VaultStore.normalizeHost(url);
            String liveHost = "";
            try { liveHost = Uri.parse(url).getHost(); } catch (Exception ignore) {}
            if (host.isEmpty() || liveHost == null || liveHost.isEmpty() || !liveHost.toLowerCase(Locale.ROOT).endsWith(host)) return err("주소를 확인할 수 없어요");
            // 금고 호스트 == 실제 WebView 주소의 호스트 일 때만
            if (!VaultStore.has(act, host)) return new JSONObject().put("ok", false).put("host", host).put("error", "저장된 로그인이 없어요. 로그인 화면에서 직접 입력한 뒤 [현재 입력 저장]을 눌러 주세요").toString();
            user = VaultStore.getUser(act, host);
            pass = VaultStore.getPassword(act, host);
            if (pass == null || pass.isEmpty()) { user = null; return err("저장된 비밀번호를 읽지 못했어요"); }
            String raw = jsEval(fillScript(host, user == null ? "" : user, pass), 10000);
            pass = null; user = null;   // 참조 해제
            if (raw == null) return err("로그인 칸을 찾지 못했어요");
            JSONObject r = new JSONObject(raw);
            if (!r.optBoolean("ok", false)) {
                String e = r.optString("err", "");
                if ("nopw".equals(e)) return new JSONObject().put("ok", false).put("host", host).put("error", "이 화면에는 비밀번호 입력칸이 없어요").toString();
                if ("domain".equals(e)) return new JSONObject().put("ok", false).put("host", host).put("error", "페이지 도메인이 달라 채우지 않았어요").toString();
                return new JSONObject().put("ok", false).put("host", host).put("error", "입력칸에 넣지 못했어요").toString();
            }
            return new JSONObject().put("ok", true).put("host", host).put("userFilled", r.optBoolean("u", false)).put("passFilled", r.optBoolean("p", false)).toString();
        } catch (Throwable t) { return err(msg(t)); }
        finally { pass = null; user = null; }
    }

    private static final String CLICK_JS_HEAD =
            "(function(lb){try{var want=String(lb).replace(/\\s+/g,' ').trim().toLowerCase();if(!want)return JSON.stringify({ok:false,err:'empty'});"
          + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none'&&!e.disabled;}"
          + "var ns=document.querySelectorAll('a,button,input[type=submit],input[type=button],[role=button],summary,label');var exact=null,part=null;"
          + "for(var i=0;i<ns.length;i++){var e=ns[i];if(!vis(e))continue;"
          + "var t=String(e.innerText||e.value||e.getAttribute('aria-label')||e.getAttribute('title')||'').replace(/\\s+/g,' ').trim();if(!t)continue;"
          + "var tl=t.toLowerCase();if(tl===want){exact=e;break;}if(!part&&tl.indexOf(want)>=0)part=e;}"
          + "var el=exact||part;if(!el)return JSON.stringify({ok:false,err:'notfound'});"
          + "var txt=String(el.innerText||el.value||el.getAttribute('aria-label')||'').replace(/\\s+/g,' ').trim().slice(0,60);"
          + "try{el.scrollIntoView({block:'center'});}catch(x){}if(el.tagName==='A'&&el.target==='_blank')el.target='_self';el.click();"
          + "return JSON.stringify({ok:true,clicked:txt,exact:!!exact});"
          + "}catch(x){return JSON.stringify({ok:false,err:String(x)});}})(";

    private String jClickText(String label) {
        try {
            if (wv == null) return err("먼저 웹 페이지를 열어 주세요");
            if (label == null || label.trim().isEmpty()) return err("누를 버튼·링크 이름이 비었어요");
            String raw = jsEval(CLICK_JS_HEAD + JSONObject.quote(label.trim()) + ")", 8000);
            if (raw == null) return err("누르지 못했어요");
            JSONObject r = new JSONObject(raw);
            if (!r.optBoolean("ok", false)) {
                if ("notfound".equals(r.optString("err", ""))) return new JSONObject().put("ok", false).put("error", "'" + label.trim() + "' 버튼·링크를 찾지 못했어요").toString();
                return new JSONObject().put("ok", false).put("error", "누르지 못했어요").toString();
            }
            return new JSONObject().put("ok", true).put("clicked", r.optString("clicked", "")).put("exact", r.optBoolean("exact", false)).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    /** 읽기 전용 JS 만 허용(네트워크·클릭·저장·이동·쿠키·저장소·코드실행 금지) */
    private static final Pattern UNSAFE_JS = Pattern.compile(
            "(^|[^A-Za-z0-9_$])(fetch|XMLHttpRequest|WebSocket|EventSource|sendBeacon|open|close|print|postMessage)\\s*\\("
          + "|\\.click\\s*\\(|\\.submit\\s*\\(|\\.focus\\s*\\(|\\.remove\\s*\\(|\\.appendChild\\s*\\(|\\.insertBefore\\s*\\(|\\.replaceWith\\s*\\("
          + "|location\\s*=|\\.href\\s*=|\\.src\\s*=|document\\.cookie|localStorage|sessionStorage|indexedDB"
          + "|\\.value\\s*=|\\.innerHTML\\s*=|\\.outerHTML\\s*=|\\.insertAdjacentHTML|\\.write\\s*\\(|eval\\s*\\(|new\\s+Function|import\\s*\\("
          + "|history\\.|\\.setAttribute\\s*\\(|\\.removeAttribute\\s*\\(|\\.dispatchEvent\\s*\\(", Pattern.CASE_INSENSITIVE);

    private String jEvalRead(String js) {
        try {
            if (wv == null) return err("먼저 웹 페이지를 열어 주세요");
            String code = js == null ? "" : js.trim();
            if (code.isEmpty()) return err("실행할 JS 가 비었어요");
            if (code.length() > 4000) code = code.substring(0, 4000);
            if (UNSAFE_JS.matcher(code).find()) return err("읽기 전용 JS 만 실행할 수 있어요(누르기·이동·저장·통신 금지)");
            String script = "(function(){try{var v=eval(" + JSONObject.quote(code) + ");if(v===undefined||v===null)return '';if(typeof v==='string')return v;try{return JSON.stringify(v);}catch(e){return String(v);}}catch(x){return 'ERR: '+String(x);}})()";
            String res = jsEval(script, 8000);
            if (res == null) return err("결과가 없어요(한 식으로 써 주세요)");
            if (res.length() > 4000) res = res.substring(0, 4000) + "…";
            return new JSONObject().put("ok", true).put("result", res).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jListLogins() {
        try {
            JSONArray a = act == null ? new JSONArray() : VaultStore.listMeta(act);
            return new JSONObject().put("ok", true).put("logins", a).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jHasLogin(String host) {
        try {
            String h = VaultStore.normalizeHost(host);
            Activity a = act;
            if (h.isEmpty() || a == null) return new JSONObject().put("ok", false).put("error", "주소를 확인할 수 없어요").toString();
            boolean has = VaultStore.has(a, h);
            JSONObject o = new JSONObject().put("ok", true).put("host", h).put("hasLogin", has).put("user", has ? VaultStore.getUser(a, h) : "").put("updatedAt", has ? VaultStore.updatedAt(a, h) : 0L);
            return o.toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jRemoveLogin(String host) {
        try {
            String h = VaultStore.normalizeHost(host);
            Activity a = act;
            if (h.isEmpty() || a == null) return err("주소를 확인할 수 없어요");
            VaultStore.remove(a, h);
            return new JSONObject().put("ok", true).put("host", h).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jClearSession(String hostOrAll) {
        try {
            String raw = hostOrAll == null ? "" : hostOrAll.trim();
            String h = VaultStore.normalizeHost(raw);
            boolean all = h.isEmpty() || "all".equalsIgnoreCase(raw) || "*".equals(raw);
            CookieManager cm = CookieManager.getInstance();
            if (all) {
                cm.removeAllCookies(null);
                try { WebStorage.getInstance().deleteAllData(); } catch (Throwable ignore) {}
                cm.flush();
                return new JSONObject().put("ok", true).put("scope", "all").toString();
            }
            for (String scheme : new String[]{"https://", "http://"}) {
                String base = scheme + h;
                String ck = null;
                try { ck = cm.getCookie(base); } catch (Throwable ignore) {}
                if (ck != null) {
                    for (String kv : ck.split(";")) {
                        kv = kv.trim();
                        int eq = kv.indexOf('=');
                        if (eq <= 0) continue;
                        String name = kv.substring(0, eq).trim();
                        try {
                            cm.setCookie(base, name + "=; Path=/; Max-Age=0");
                            cm.setCookie(base, name + "=; Path=/; Domain=." + h + "; Max-Age=0");
                        } catch (Throwable ignore) {}
                    }
                }
                try { cm.setCookie(base, "sc_clear=; Path=/; Max-Age=0"); } catch (Throwable ignore) {}
            }
            cm.flush();
            return new JSONObject().put("ok", true).put("scope", h).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    /* ───── 시트 버튼(사용자 직접 조작) ───── */
    private void doFillSavedFromUi() {   // UI 스레드 → 블로킹 작업은 백그라운드 스레드에서
        new Thread(new Runnable() { @Override public void run() {
            String s = jFillSaved();
            String m = "아이디·비밀번호를 채웠어요";
            try {
                JSONObject r = new JSONObject(s);
                if (!r.optBoolean("ok", false)) m = r.optString("error", "채우지 못했어요");
                else if (!r.optBoolean("passFilled", false)) m = "비밀번호 칸에 넣지 못했어요";
            } catch (Exception ignore) {}
            toast(m);
            refreshBar();
        } }).start();
    }

    private static final String CAPTURE_JS =
            "(function(){try{"
          + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none';}"
          + "var pw=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis)[0];if(!pw)return JSON.stringify({e:'nopw'});"
          + "var scope=pw.form||document;var ins=[].slice.call(scope.querySelectorAll('input')).filter(function(e){var t=(e.type||'').toLowerCase();return vis(e)&&(t==='text'||t==='email'||t==='tel'||t==='');});"
          + "var u='';for(var i=0;i<ins.length;i++){if(ins[i].compareDocumentPosition(pw)&4)u=ins[i].value||'';}"
          + "return JSON.stringify({u:u,p:pw.value||''});"
          + "}catch(x){return JSON.stringify({e:String(x)});}})()";

    /** 시트의 [현재 입력 저장]: 사용자가 방금 입력한 아이디·비밀번호를 네이티브 콜백으로만 받아 확인 후 암호화 저장 */
    private void doSaveCurrentInputs() {
        new Thread(new Runnable() { @Override public void run() {
            try {
                Activity a = act;
                if (a == null || destroyed) return;
                final String[] b = new String[1];
                onUi(new Runnable() { @Override public void run() { try { b[0] = wv == null ? null : wv.getUrl(); } catch (Throwable ignore) {} } }, 3000);
                String url = b[0];
                if (url == null || !url.startsWith("https://")) { toast("https 주소의 로그인 화면에서만 저장할 수 있어요"); return; }
                String host = VaultStore.normalizeHost(url);
                if (host.isEmpty()) { toast("주소를 확인할 수 없어요"); return; }
                String raw = jsEval(CAPTURE_JS, 8000);
                if (raw == null) { toast("입력칸을 읽지 못했어요"); return; }
                JSONObject c = new JSONObject(raw);
                if (c.has("e")) { toast("nopw".equals(c.optString("e")) ? "화면에 비밀번호 입력칸이 없어요" : "입력칸을 읽지 못했어요"); return; }
                final String[] uu = { c.optString("u", "").trim() };
                final String[] pp = { c.optString("p", "") };
                c = null;
                if (pp[0] == null || pp[0].isEmpty()) { uu[0] = null; pp[0] = null; toast("비밀번호 칸이 비어 있어요. 먼저 비밀번호를 입력해 주세요"); return; }
                final String fh = host;
                onUi(new Runnable() { @Override public void run() {
                    if (act == null || act.isFinishing()) { uu[0] = null; pp[0] = null; return; }
                    final AlertDialog dlg = new AlertDialog.Builder(act).setTitle("🔐 로그인 정보 저장")
                        .setMessage(fh + " 사이트에 입력한 아이디 '" + (uu[0].isEmpty() ? "(없음)" : uu[0]) + "'와 비밀번호를 이 폰에 암호화해 저장할까요?\n\n비밀번호는 AI·서버로 보내지 않고 이 사이트 로그인 칸에 채울 때만 씁니다.")
                        .setNegativeButton("취소", null)
                        .setPositiveButton("저장", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                String pv = pp[0], us = uu[0];
                                pp[0] = null; uu[0] = null;
                                boolean ok = VaultStore.saveChecked(appCtx, fh, us == null ? "" : us, pv == null ? "" : pv);
                                pv = null; us = null;
                                toast(ok ? "🔐 " + fh + " 로그인 정보를 저장했어요" : "저장하지 못했어요");
                                refreshBar();
                            }
                        }).create();
                    dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
                        @Override public void onDismiss(DialogInterface di) { pp[0] = null; uu[0] = null; }
                    });
                    dlg.show();
                } }, 3000);
            } catch (Throwable t) { toast("저장 준비 중 오류가 났어요"); }
        } }).start();
    }

    /** MainActivity.onDestroy() 에서 호출 — 시트·WebView·숨김 컨테이너 정리 */
    void destroy() {
        try {
            onUi(new Runnable() { @Override public void run() {
                destroyed = true;
                try { if (sheet != null) { sheet.setOnDismissListener(null); sheet.dismiss(); } } catch (Throwable ignore) {}
                sheet = null; visible = false;
                try {
                    WebView w = wv;
                    if (w != null) {
                        ViewGroup p = (ViewGroup) w.getParent();
                        if (p != null) p.removeView(w);
                        w.destroy();
                    }
                } catch (Throwable ignore) {}
                wv = null;
                try {
                    if (hidden != null && hidden.getParent() instanceof ViewGroup) ((ViewGroup) hidden.getParent()).removeView(hidden);
                } catch (Throwable ignore) {}
                hidden = null; sheetHost = null; hostTv = null; fillBtn = null; saveBtn = null; act = null;
            } }, 3000);
        } catch (Throwable ignore) {}
    }
}
