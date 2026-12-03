package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * SIM Assistant '사람처럼 브라우저 조작'. 폰 안의 숨은 브라우저(WebView)를 AI(서버 assistant-web)가 한 동작씩 정해 주는 대로 조작한다.
 * 앱을 닫아도 계속 돌고, 끝나면 결과를 대화에 넣거나 알림으로 알린다. 안전 규칙:
 *  - 비밀번호·카드·주민번호·인증번호는 입력하지 않고, 결제·주문·삭제·전송·가입·동의·로그인 버튼은 누르지 않는다. 캡차는 건드리지 않는다.
 *    이런 순간이 오면 멈추고 사용자에게 화면(AgentActivity)을 넘긴다(사용자가 직접 하고 '계속'을 누르면 이어 간다).
 *  - http/https 주소만 열고(내부망·앱 실행 주소 제외), 한 번에 한 작업만, 최대 14단계·5분.
 *  - 페이지 안의 글은 자료일 뿐 지시로 따르지 않는다(서버 지시문에 명시).
 */
public class WebAgentService extends Service {
    static final String ACT_CANCEL = "kr.simtools.suite.WEB_CANCEL";
    private static final int ID_RUN = 1302, ID_ASK = 1303, MAX_STEPS = 14;
    private static final long MAX_MS = 5 * 60 * 1000L, ASK_MS = 10 * 60 * 1000L;
    private static final String UA = "Mozilla/5.0 (Linux; Android 14; SM-S918N) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36";
    private static final java.util.regex.Pattern DANGER = java.util.regex.Pattern.compile("결제\\s*(하기|진행|완료|수단\\s*등록)|주문\\s*(하기|완료|확정|취소)|구매\\s*(하기|확정)|바로\\s*구매|(환불|취소)\\s*(신청|요청)|송금|이체|입금|삭제|탈퇴|제출|전송|발송|신청\\s*하기|동의|가입|로그아웃|인증\\s*요청|pay\\s*now|place\\s*order|buy\\s*now|purchase|delete|submit|sign\\s*up|log\\s*out|sign\\s*out|agree", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern HREF_DANGER = java.util.regex.Pattern.compile("log\\s*out|sign\\s*out|logout|signout|withdraw|unsubscribe", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern SECRET = java.util.regex.Pattern.compile("pass|pwd|비밀번호|card|카드|cvc|cvv|주민|resident|ssn|계좌|account|otp|인증번호|보안", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final String SNAP = "(function(){try{document.querySelectorAll('[data-sim-i]').forEach(function(e){e.removeAttribute('data-sim-i');});"
            + "var sel='a[href],button,input,select,textarea,[role=button],[role=link],[onclick],summary';var nodes=document.querySelectorAll(sel);"
            + "function vis(e){var r=e.getBoundingClientRect();var cs=getComputedStyle(e);return r.width>0&&r.height>0&&cs.visibility!=='hidden'&&cs.display!=='none';}"
            + "function build(chk){var els=[],idx=0;for(var k=0;k<nodes.length&&els.length<70;k++){var e=nodes[k];if(chk&&!vis(e))continue;if(e.type==='hidden')continue;"
            + "var t=(e.innerText||e.value||e.getAttribute('aria-label')||e.getAttribute('title')||e.placeholder||'').replace(/\\s+/g,' ').trim().slice(0,60);if(!t&&e.tagName==='A')continue;idx++;e.setAttribute('data-sim-i',String(idx));"
            + "var x=e.tagName.toLowerCase()+(e.type?':'+e.type:'')+(e.name?' name='+e.name:'')+(e.placeholder?' ph='+e.placeholder:'')+(e.tagName==='A'?' href='+(e.getAttribute('href')||'').slice(0,80):'');els.push({i:idx,t:t,x:x});}return els;}"
            + "var els=build(true);if(els.length<3){document.querySelectorAll('[data-sim-i]').forEach(function(e){e.removeAttribute('data-sim-i');});els=build(false);}"
            + "var pw=false;document.querySelectorAll('input[type=password]').forEach(function(e){if(vis(e))pw=true;});"
            + "var body=document.body?document.body.innerText:'';var html=document.body?document.body.innerHTML.slice(0,150000):'';"
            + "return JSON.stringify({url:location.href,title:document.title,text:body.replace(/\\s+/g,' ').trim().slice(0,5000),els:els,pw:pw,cap:/captcha|recaptcha|자동\\s*입력\\s*방지|보안\\s*문자/i.test(html)});}catch(x){return JSON.stringify({url:location.href,title:'',text:'',els:[],pw:false,cap:false,err:String(x)});}})()";

    static volatile WebView WEB;
    static volatile boolean busy, cancelled, waiting, userDone;
    static volatile String askReason = "", status = "";
    static volatile boolean payMode, approved, loginCard, loginSubmitted, questionMode;   // 로그인 창 모드 / 로그인 창에서 제출했는지
    static volatile String loginErr = "", answer = "";   // 구매 승인 요청 중인지 / 사용자가 지문으로 승인했는지
    private static volatile int loads = 0;
    private static final Object WAIT = new Object();
    private static Handler main;

    static synchronized boolean start(Context c, String id, String phone, String goal, String meta, String label) {
        if (busy || id == null || id.isEmpty() || goal == null || goal.trim().isEmpty() || phone == null) return false;
        Intent i = new Intent(c, WebAgentService.class).putExtra("id", id).putExtra("phone", phone).putExtra("goal", goal).putExtra("meta", meta == null ? "{}" : meta).putExtra("label", label == null ? "" : label);
        try { busy = true; cancelled = false; waiting = false; if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i); return true; } catch (Exception e) { busy = false; return false; }
    }

    static void cancel() { cancelled = true; synchronized (WAIT) { WAIT.notifyAll(); } }
    static void resume(boolean cont) { userDone = cont; if (!cont) cancelled = true; waiting = false; synchronized (WAIT) { WAIT.notifyAll(); } }

    private static Handler mh() { if (main == null) main = new Handler(Looper.getMainLooper()); return main; }

    private static <T> T onMain(final Callable<T> c, long ms) {
        final Object[] res = new Object[1]; final CountDownLatch l = new CountDownLatch(1);
        mh().post(new Runnable() { @Override public void run() { try { res[0] = c.call(); } catch (Throwable e) { res[0] = null; } l.countDown(); } });
        try { l.await(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { /* 무시 */ }
        @SuppressWarnings("unchecked") T t = (T) res[0];
        return t;
    }

    private static void layoutWeb() {
        onMain(new Callable<Boolean>() { @Override public Boolean call() {
            WebView w = WEB; if (w == null || w.getParent() != null) return false;
            w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)); w.layout(0, 0, 1080, 1920); return true; } }, 3000);
    }
    static void relayout() { mh().post(new Runnable() { @Override public void run() { WebView w = WEB; if (w != null && w.getParent() == null) { w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)); w.layout(0, 0, 1080, 1920); } } }); }

    private static void ensureWeb(final Context app) {
        onMain(new Callable<Boolean>() { @Override public Boolean call() {
            if (WEB != null) return true;
            WebView w = new WebView(new MutableContextWrapper(app));
            WebSettings s = w.getSettings();
            s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setUseWideViewPort(true); s.setLoadWithOverviewMode(true);
            s.setSupportMultipleWindows(false); s.setJavaScriptCanOpenWindowsAutomatically(false); s.setMediaPlaybackRequiresUserGesture(true);
            /* 기기 WebView 기본 UA 사용(가짜 UA는 실제 버전·클라이언트 힌트와 어긋나 오히려 차단 신호가 됨) */
            CookieManager cm = CookieManager.getInstance(); cm.setAcceptCookie(true); cm.setAcceptThirdPartyCookies(w, true);
            w.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView v, String u) { loads++; try { keepLogin(app, u); } catch (Throwable ignore) {} }
                @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { String sch = r.getUrl().getScheme(); return !("http".equals(sch) || "https".equals(sch)); }   // intent:·market: 같은 앱 실행 주소는 막는다
            });
            w.setWebChromeClient(new WebChromeClient());
            WEB = w; return true; } }, 10000);
        layoutWeb();
    }

    /* ───── 로그인 유지: 사용자가 직접 로그인한 사이트는 쿠키를 30일 유지로 저장해 앱이 꺼져도 다시 로그인하지 않게 한다 ───── */
    static String siteOf(String u) {
        try {
            String h = Uri.parse(u).getHost(); if (h == null) return ""; String[] p = h.toLowerCase().split("\\.");
            if (p.length < 2) return h; int n = p.length; boolean three = n >= 3 && p[n - 2].matches("co|or|go|ne|ac|re|pe|com|net|org") && p[n - 1].length() == 2;
            return three ? p[n - 3] + "." + p[n - 2] + "." + p[n - 1] : p[n - 2] + "." + p[n - 1];
        } catch (Exception e) { return ""; }
    }
    static java.util.Set<String> sites(Context c) { return new java.util.TreeSet<String>(c.getSharedPreferences("simweb", Context.MODE_PRIVATE).getStringSet("sites", new java.util.HashSet<String>())); }
    static void rememberSite(Context c, String u) {
        String k = siteOf(u); if (k.isEmpty()) return;
        java.util.Set<String> st = sites(c); st.add(k); c.getSharedPreferences("simweb", Context.MODE_PRIVATE).edit().putStringSet("sites", st).apply();
        try { keepLogin(c, u); } catch (Throwable ignore) {}
    }
    static void keepLogin(Context c, String u) {
        if (u == null || !u.startsWith("http")) return;
        CookieManager cm = CookieManager.getInstance();
        if (sites(c).contains(siteOf(u))) {
            String ck = cm.getCookie(u);
            if (ck != null) for (String kv : ck.split(";")) { kv = kv.trim(); if (kv.indexOf('=') > 0) cm.setCookie(u, kv + "; Path=/; Max-Age=2592000" + (u.startsWith("https") ? "; Secure" : "")); }
        }
        cm.flush();
    }
    /** 저장된 로그인(쿠키)을 모두 지운다 */
    static void forgetAll(Context c) {
        try { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); } catch (Throwable ignore) {}
        c.getSharedPreferences("simweb", Context.MODE_PRIVATE).edit().remove("sites").apply();
    }

    private static String js(final String script, long ms) {
        final String[] out = new String[1]; final CountDownLatch l = new CountDownLatch(1);
        mh().post(new Runnable() { @Override public void run() {
            try { WEB.evaluateJavascript(script, new android.webkit.ValueCallback<String>() { @Override public void onReceiveValue(String v) { out[0] = v; l.countDown(); } }); } catch (Throwable e) { l.countDown(); } } });
        try { l.await(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { /* 무시 */ }
        String v = out[0]; if (v == null || v.equals("null")) return null;
        try { Object o = new JSONTokener(v).nextValue(); return o instanceof String ? (String) o : String.valueOf(o); } catch (Exception e) { return null; }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { /* 무시 */ } }

    private static boolean waitLoad(int before, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end && !cancelled) { if (loads > before) { sleep(1000); return true; } sleep(150); }
        return false;
    }

    private static boolean safeUrl(String u) {
        try {
            Uri x = Uri.parse(u); String sch = x.getScheme(), h = x.getHost() == null ? "" : x.getHost().toLowerCase();
            if (!("http".equals(sch) || "https".equals(sch)) || h.isEmpty() || !h.contains(".")) return false;
            if (h.endsWith(".local") || h.endsWith(".internal") || h.matches("^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|0\\.).*") || h.matches("^172\\.(1[6-9]|2\\d|3[01])\\..*")) return false;
            return true;
        } catch (Exception e) { return false; }
    }

    private NotificationManager nm() { return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE); }

    private Notification runNote(String label, String text) {
        PendingIntent stop = PendingIntent.getService(this, 8301, new Intent(this, WebAgentService.class).setAction(ACT_CANCEL), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return ProdJobService.nb(this, ProdJobService.RUN).setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(label == null || label.isEmpty() ? "브라우저 작업" : label).setContentText(text)
                .setOngoing(true).setOnlyAlertOnce(true).setWhen(System.currentTimeMillis()).setUsesChronometer(true).setProgress(0, 0, true).setContentIntent(ProdJobService.open(this))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "중단", stop).build();
    }

    @Override
    public int onStartCommand(Intent in, int flags, int startId) {
        if (in != null && ACT_CANCEL.equals(in.getAction())) { cancel(); return START_NOT_STICKY; }
        if (in == null || in.getStringExtra("id") == null) { busy = false; stopSelf(); return START_NOT_STICKY; }
        ProdJobService.channels(this);
        final String id = in.getStringExtra("id"), phone = in.getStringExtra("phone"), goal = in.getStringExtra("goal"), meta = in.getStringExtra("meta"), label = in.getStringExtra("label");
        Notification n = runNote(label, "브라우저를 준비하는 중");
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC); else startForeground(ID_RUN, n);
        new Thread(new Runnable() { @Override public void run() {
            try { runAgent(id, phone, goal, meta, label); }
            catch (Throwable e) { finish(id, meta, label, false, "작업 중 오류가 났어요", "", 0, new ArrayList<String>()); }
            finally { busy = false; waiting = false; try { nm().cancel(ID_ASK); } catch (Throwable ignore) {} stopForeground(true); stopSelf(); }
        } }).start();
        return START_NOT_STICKY;
    }

    private void note(String label, String text) { status = text; try { nm().notify(ID_RUN, runNote(label, text)); } catch (Throwable ignore) {} }

    private void finish(String id, String meta, String label, boolean ok, String text, String url, int steps, ArrayList<String> trail) {
        try {
            JSONObject r = new JSONObject().put("ok", ok).put("text", text).put("url", url).put("steps", steps).put("trail", new JSONArray(trail));
            ProdJobService.deliver(this, id, meta, label, 200, r.toString());
        } catch (Throwable ignore) {}
        onMain(new Callable<Boolean>() { @Override public Boolean call() { try { if (WEB != null && WEB.getParent() == null) WEB.loadUrl("about:blank"); } catch (Throwable ignore) {} return true; } }, 2000);
    }

    private void runAgent(String id, String phone, String goal, String meta, String label) throws Exception {
        try { ctxText = new JSONObject(meta == null ? "{}" : meta).optString("ctx", ""); } catch (Exception e) { ctxText = ""; }
        seen.clear(); blocked = 0; questions = 0; loginTries = 0; vaultTried.clear();   // 작업마다 처음부터
        ArrayList<String> hist = new ArrayList<>(), trail = new ArrayList<>(); String url = "", lastAsk = ""; long t0 = System.currentTimeMillis();
        ensureWeb(getApplicationContext());
        if (WEB == null) { finish(id, meta, label, false, "브라우저를 준비하지 못했어요", "", 0, trail); return; }
        onMain(new Callable<Boolean>() { @Override public Boolean call() { WEB.loadUrl("about:blank"); return true; } }, 3000);
        sleep(300);
        int step = 0;
        while (step < MAX_STEPS) {
            if (cancelled) { finish(id, meta, label, false, "작업을 중단했어요", url, step, trail); return; }
            if (System.currentTimeMillis() - t0 > MAX_MS) { finish(id, meta, label, false, "시간이 너무 오래 걸려 멈췄어요", url, step, trail); return; }
            step++;
            note(label, "단계 " + step + "/" + MAX_STEPS + " · 화면을 읽는 중");
            layoutWeb();
            String sj = js(SNAP, 15000); JSONObject snap = null;
            try { snap = sj == null ? null : new JSONObject(sj); } catch (Exception e) { snap = null; }
            if (snap == null) { finish(id, meta, label, false, "화면을 읽지 못했어요", url, step, trail); return; }
            url = snap.optString("url", url);
            if (snap.optBoolean("pw") && vaultTried.add(url)) {   // KeyBox에 저장한 로그인이 있으면 AI를 거치지 않고 앱이 직접 채운다(AI는 값을 보지 못한다)
                String vr = vaultLogin(url);
                if ("ok".equals(vr)) { step--; note(label, "저장된 로그인 정보로 로그인하는 중"); hist.add("저장된 로그인 정보로 로그인했어요"); trail.add("로그인: 보관함 정보로 진행"); sleep(4000); try { rememberSite(getApplicationContext(), url); } catch (Throwable ignore) {} continue; }
            }
            if (!snap.optBoolean("pw")) loginTries = 0;
            if (snap.optBoolean("pw") && !snap.optBoolean("cap") && loginTries < 3) {   // 표준 로그인 창: 사이트 화면과 상관없이 앱이 같은 입력창을 보여 주고, 아이디·비밀번호는 앱이 직접 채운다(AI·서버는 관여하지 않음)
                loginTries++; step--; loginCard = true; loginSubmitted = false; loginErr = loginTries > 1 ? "로그인되지 않은 것 같아요. 아이디·비밀번호를 확인하고 다시 시도해 주세요" : "";
                note(label, "로그인이 필요해요 · 앱 로그인 창에 입력해 주세요");
                boolean cont = askUser(label, "로그인이 필요해요. 열린 로그인 창에 아이디와 비밀번호를 입력해 주세요");
                loginCard = false;
                if (!cont) { finish(id, meta, label, false, cancelled ? "작업을 중단했어요" : "응답이 없어 멈췄어요", url, step, trail); return; }
                if (loginSubmitted) { loginSubmitted = false; sleep(4500); try { rememberSite(getApplicationContext(), url); } catch (Throwable ignore) {} hist.add("로그인 정보를 앱 로그인 창으로 입력했어요(AI는 값을 보지 못해요)"); trail.add("로그인: 앱 로그인 창"); continue; }
                loginTries = 3;   // 사용자가 보안문자·추가 인증 때문에 ‘웹 화면’을 골랐다 → 아래 기존 방식으로
            }
            if (snap.optBoolean("pw") && !url.equals(lastAsk)) {   // 로그인 화면: 아이디·비밀번호는 사용자가 직접
                lastAsk = url; step--;
                note(label, "로그인이 필요해요 · 직접 로그인해 주세요");
                if (!askUser(label, "로그인이 필요해요. 열린 로그인 화면에서 직접 로그인한 뒤 ‘완료했어요 · 계속’을 눌러 주세요")) { finish(id, meta, label, false, cancelled ? "작업을 중단했어요" : "응답이 없어 멈췄어요", url, step, trail); return; }
                try { rememberSite(getApplicationContext(), url); } catch (Throwable ignore) {} hist.add("사용자가 직접 로그인했어요"); trail.add("로그인: 사용자가 직접 진행"); sleep(1000); continue;
            }
            JSONObject act = decide(phone, goal, step, snap, hist);
            if (act == null) { finish(id, meta, label, false, "AI 서버와 통신하지 못했어요", url, step, trail); return; }
            String a = act.optString("action");
            boolean payOk = false;
            if ("ask_user".equals(a) && act.optInt("i") > 0 && Gate.isPay(labelOf(snap, act.optInt("i")))) a = "click";   // 서버가 결제 버튼을 넘김으로 돌려도 게이트가 판단
            if ("click".equals(a) && Gate.isPay(labelOf(snap, act.optInt("i"))) && Gate.allowed(getApplicationContext(), url)) {   // 구매·예약 확인 게이트
                String pl = labelOf(snap, act.optInt("i")); JSONObject sum = null;
                try { String sjs = js(Gate.SUMMARY, 8000); sum = sjs == null ? null : new JSONObject(sjs); } catch (Exception e) { sum = null; }
                String why = Gate.check(getApplicationContext(), url, sum);
                if (why != null) { a = "ask_user"; act.put("reason", why); Gate.record(getApplicationContext(), url, sum, pl, "넘김: " + why, false); }
                else {
                    note(label, "🛒 결제 승인을 기다리는 중"); approved = false; payMode = true;
                    boolean cont = askUser(label, "🛒 결제 승인 요청\n" + Gate.describe(sum, pl, url));
                    payMode = false;
                    if (!cont) { Gate.record(getApplicationContext(), url, sum, pl, "중단", false); finish(id, meta, label, false, cancelled ? "작업을 중단했어요" : "응답이 없어 멈췄어요", url, step, trail); return; }
                    if (approved) {
                        approved = false;
                        JSONObject s2 = null; try { String j2 = js(Gate.SUMMARY, 8000); s2 = j2 == null ? null : new JSONObject(j2); } catch (Exception e) { s2 = null; }
                        if (s2 == null || s2.isNull("amount") || s2.optLong("amount") != sum.optLong("amount")) { hist.add("(중단) 승인한 뒤 화면의 금액이 달라져 결제 버튼을 누르지 않았어요"); Gate.record(getApplicationContext(), url, sum, pl, "금액이 바뀌어 취소", false); finish(id, meta, label, false, "승인 뒤 금액이 달라져 결제하지 않았어요", url, step, trail); return; }
                        payOk = true; Gate.record(getApplicationContext(), url, sum, pl, "승인 후 결제 버튼을 눌렀어요", true); hist.add("사용자가 승인해서 결제 버튼을 눌렀어요");
                    } else { hist.add("사용자가 직접 결제를 진행했어요"); Gate.record(getApplicationContext(), url, sum, pl, "사용자가 직접 진행", false); sleep(500); continue; }
                }
            }
            // 서버가 걸러도 폰에서 한 번 더: 위험한 누르기·민감한 입력은 사용자에게 넘긴다
            if (("click".equals(a) || "type".equals(a)) && !payOk) {
                String name = elText(snap, act.optInt("i"));
                if (("click".equals(a) && (DANGER.matcher(labelOf(snap, act.optInt("i"))).find() || HREF_DANGER.matcher(name).find())) || ("type".equals(a) && (SECRET.matcher(name).find() || snap.optBoolean("pw") && name.toLowerCase().contains("password")))) { a = "ask_user"; act.put("reason", "‘" + (name.length() > 20 ? name.substring(0, 20) : name) + "’ 은(는) 직접 확인하시도록 넘겨요"); }
            }
            if ("click".equals(a) || "goto".equals(a)) {   // 같은 화면에서 같은 링크·주소를 다시 누르는 맴돌기 방지(A→B→A→B…)
                String lb = "click".equals(a) ? labelOf(snap, act.optInt("i")) : act.optString("url"), key = a + "|" + lb + "|" + url;
                Integer cnt = seen.get(key);
                if (cnt != null) {
                    blocked++; step--; String sh = lb.length() > 20 ? lb.substring(0, 20) : lb;
                    hist.add("(막힘) 이 화면에서 ‘" + sh + "’은(는) 이미 했어요. 다른 메뉴·검색(goto)·스크롤 등 다른 방법을 써야 해요");
                    if (blocked >= 4) { finish(id, meta, label, false, "같은 곳을 맴돌아 멈췄어요. 사이트 이름이나 알고 싶은 내용을 더 구체적으로 말해 주세요", url, step, trail); return; }
                    continue;
                }
                seen.put(key, 1);
            }
            String desc = describe(a, act, snap);
            hist.add(desc + " (" + hostOf(url) + ")"); trail.add(step + ") " + desc);
            if (hist.size() >= 3 && hist.get(hist.size() - 1).equals(hist.get(hist.size() - 2)) && hist.get(hist.size() - 2).equals(hist.get(hist.size() - 3))) { finish(id, meta, label, false, "같은 동작을 반복해서 멈췄어요", url, step, trail); return; }
            note(label, "단계 " + step + " · " + desc);
            int before = loads;
            if ("done".equals(a)) { finish(id, meta, label, true, act.optString("answer", "작업을 마쳤어요"), url, step, trail); return; }
            else if ("fail".equals(a)) { finish(id, meta, label, false, act.optString("reason", "목표를 달성하지 못했어요"), url, step, trail); return; }
            else if ("ask_user".equals(a)) {
                String rs = act.optString("reason", "직접 확인이 필요해요");
                boolean isQ = questions < 3 && !snap.optBoolean("pw") && !snap.optBoolean("cap") && (act.optBoolean("question") || RESP.matcher(rs).find()) && !DANGER.matcher(rs).find();   // 화면 조작이 아니라 ‘정보’를 묻는 질문 → 질문 창
                if (isQ) { questions++; questionMode = true; answer = ""; }
                boolean cont = askUser(label, rs);
                questionMode = false;
                if (isQ && cont) { String ans = answer == null ? "" : answer.trim(); answer = ""; if (!ans.isEmpty() && !SECRET.matcher(ans).find()) { hist.add("사용자 답변: " + (ans.length() > 100 ? ans.substring(0, 100) : ans)); continue; } }
                if (!cont) { finish(id, meta, label, false, cancelled ? "작업을 중단했어요" : "응답이 없어 멈췄어요", url, step, trail); return; }
                try { String cu = js("location.href", 3000); rememberSite(getApplicationContext(), cu == null ? url : cu); } catch (Throwable ignore) {} hist.add("사용자가 직접 처리하고 계속하라고 했어요"); sleep(500);
            }
            else if ("goto".equals(a)) {
                final String u = act.optString("url");
                if (!safeUrl(u)) { hist.add("(막힘) 열 수 없는 주소"); continue; }
                onMain(new Callable<Boolean>() { @Override public Boolean call() { WEB.loadUrl(u); return true; } }, 4000); waitLoad(before, 15000);
            }
            else if ("click".equals(a)) {
                String r = js("(function(i){var e=document.querySelector('[data-sim-i=\"'+i+'\"]');if(!e)return 'nf';try{e.scrollIntoView({block:'center'});}catch(x){}if(e.tagName==='A'&&e.target==='_blank')e.target='_self';e.click();return 'ok';})(" + act.optInt("i") + ")", 8000);
                if (!"ok".equals(r)) hist.add("(실패) 요소를 찾지 못했어요");
                if (!waitLoad(before, 2500)) sleep(700);
            }
            else if ("type".equals(a)) {
                String r = js("(function(i,t,sub){var e=document.querySelector('[data-sim-i=\"'+i+'\"]');if(!e)return 'nf';e.focus();var d=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(e),'value');if(d&&d.set)d.set.call(e,t);else e.value=t;"
                        + "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));"
                        + "if(sub){var f=e.form;if(f&&f.requestSubmit){f.requestSubmit();}else if(f){f.submit();}else{['keydown','keypress','keyup'].forEach(function(k){e.dispatchEvent(new KeyboardEvent(k,{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));});}}return 'ok';})("
                        + act.optInt("i") + "," + JSONObject.quote(act.optString("text")) + "," + (act.optBoolean("submit") ? "true" : "false") + ")", 8000);
                if (!"ok".equals(r)) hist.add("(실패) 입력칸을 찾지 못했어요");
                if (!waitLoad(before, 3000)) sleep(700);
            }
            else if ("scroll".equals(a)) { js("(function(){window.scrollBy(0,Math.round(window.innerHeight*0.8));return 'ok';})()", 4000); sleep(500); }
            else if ("back".equals(a)) { onMain(new Callable<Boolean>() { @Override public Boolean call() { if (WEB.canGoBack()) WEB.goBack(); return true; } }, 3000); waitLoad(before, 6000); }
            else sleep(1200);   // wait
        }
        finish(id, meta, label, false, "단계 안에 끝내지 못했어요. 목표를 더 구체적으로 말해 주시면 다시 해볼게요", url, step, trail);
    }

    private static String elText(JSONObject snap, int i) {
        JSONArray a = snap.optJSONArray("els"); if (a == null) return "";
        for (int k = 0; k < a.length(); k++) { JSONObject e = a.optJSONObject(k); if (e != null && e.optInt("i") == i) return e.optString("t") + " " + e.optString("x"); }
        return "";
    }

    private static String labelOf(JSONObject snap, int i) {
        JSONArray a = snap.optJSONArray("els"); if (a == null) return "";
        for (int k = 0; k < a.length(); k++) { JSONObject e = a.optJSONObject(k); if (e != null && e.optInt("i") == i) return e.optString("t"); }
        return "";
    }

    private static String hostOf(String u) { try { String h = Uri.parse(u).getHost(); return h == null ? u : h; } catch (Exception e) { return u; } }

    private static String describe(String a, JSONObject act, JSONObject snap) {
        switch (a) {
            case "goto": return "이동: " + hostOf(act.optString("url"));
            case "click": { String t = elText(snap, act.optInt("i")); int c = t.indexOf(" ["); return "누르기: " + (t.length() > 24 ? t.substring(0, 24) : t); }
            case "type": return "입력: ‘" + act.optString("text") + "’" + (act.optBoolean("submit") ? " 후 검색" : "");
            case "scroll": return "아래로 스크롤";
            case "back": return "뒤로 가기";
            case "wait": return "잠시 기다림";
            case "ask_user": return "사용자 확인 요청";
            case "done": return "결과 정리";
            default: return "중단";
        }
    }

    /** 서버(assistant-web)에 현재 화면을 보내고 다음 동작 하나를 받는다 */
    private String ctxText = "";
    private JSONObject decide(String phone, String goal, int step, JSONObject snap, ArrayList<String> hist) {
        for (int tries = 0; tries < 3 && !cancelled; tries++) {
            try {
                JSONObject b = new JSONObject().put("phone", phone).put("goal", goal).put("ctx", ctxText).put("step", step).put("max", MAX_STEPS).put("url", snap.optString("url")).put("title", snap.optString("title")).put("text", snap.optString("text"))
                        .put("els", snap.optJSONArray("els") == null ? new JSONArray() : snap.optJSONArray("els")).put("gate", Gate.allowed(getApplicationContext(), snap.optString("url"))).put("pw", snap.optBoolean("pw")).put("cap", snap.optBoolean("cap")).put("hist", new JSONArray(hist));
                HttpURLConnection h = (HttpURLConnection) new URL(ProdJobService.BASE + "assistant-web").openConnection();
                h.setRequestMethod("POST"); h.setDoOutput(true); h.setConnectTimeout(15000); h.setReadTimeout(45000); h.setRequestProperty("Content-Type", "application/json");
                OutputStream os = h.getOutputStream(); os.write(b.toString().getBytes("UTF-8")); os.close();
                int code = h.getResponseCode();
                InputStream is = code >= 400 ? h.getErrorStream() : h.getInputStream(); ByteArrayOutputStream bo = new ByteArrayOutputStream();
                if (is != null) { byte[] buf = new byte[8192]; int r; while ((r = is.read(buf)) > 0 && bo.size() < 200000) bo.write(buf, 0, r); is.close(); }
                if (code == 429) { sleep(1200); continue; }
                if (code == 403) return new JSONObject().put("action", "fail").put("reason", "등록되지 않은 전화번호예요");
                if (code != 200) { sleep(800); continue; }
                JSONObject j = new JSONObject(bo.toString("UTF-8")); JSONObject act = j.optJSONObject("action");
                if (act != null) return act;
            } catch (Exception e) { sleep(800); }
        }
        return null;
    }

    private int loginTries, questions, blocked;
    private final java.util.HashMap<String, Integer> seen = new java.util.HashMap<String, Integer>();
    private static final java.util.regex.Pattern RESP = java.util.regex.Pattern.compile("(알려|말씀|입력|골라|선택|정해)\\s*(해\\s*)?(주세요|주시겠|줄래|달라)|\\?\\s*$|어디|어느|무엇|뭐");
    private final java.util.Set<String> vaultTried = new java.util.HashSet<String>();
    /** KeyBox 로그인: ok(채움) / locked(잠금 해제 필요) / none(저장 없음·사용 불가) */
    private String vaultLogin(String url) {
        try {
            org.json.JSONObject c = Vault.cred(getApplicationContext(), url); if (c == null) return "none";
            String r = js(Vault.fillScript(c.optString("site"), c.optString("u"), c.optString("p")), 8000); c = null;
            return r != null && r.contains("ok") ? "ok" : "none";
        } catch (Vault.Locked e) { return "locked"; } catch (Throwable e) { return "none"; }
    }

    /** 사용자에게 브라우저 화면을 넘기고, '계속' 또는 '중단'을 기다린다(최대 10분) */
    private boolean askUser(String label, String reason) {
        askReason = reason; userDone = false; waiting = true;
        Intent ai = new Intent(this, loginCard ? LoginActivity.class : questionMode ? AskActivity.class : AgentActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 8302, ai, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = ProdJobService.nb(this, ProdJobService.DONE).setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle((label == null || label.isEmpty() ? "브라우저 작업" : label) + " · 확인이 필요해요")
                .setContentText(reason).setStyle(new Notification.BigTextStyle().bigText(reason + "\n눌러서 직접 진행한 뒤 ‘계속’을 눌러 주세요")).setAutoCancel(true).setContentIntent(pi).setDefaults(Notification.DEFAULT_ALL).build();
        try { nm().notify(ID_ASK, n); } catch (Throwable ignore) {}
        if (AlarmReceiver.fg || ProdJobService.vis) { try { startActivity(ai); } catch (Throwable ignore) {} }
        long end = System.currentTimeMillis() + ASK_MS;
        synchronized (WAIT) { while (waiting && !cancelled && System.currentTimeMillis() < end) { try { WAIT.wait(1000); } catch (InterruptedException e) { break; } } }
        try { nm().cancel(ID_ASK); } catch (Throwable ignore) {}
        boolean ok = userDone && !cancelled; waiting = false; return ok;
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
