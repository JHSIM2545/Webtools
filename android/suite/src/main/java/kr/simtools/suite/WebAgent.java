package kr.simtools.suite;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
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
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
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
 *  - 시트의 [로그인 저장] 과 자동 저장 확인창은 사용자가 입력한 아이디·비밀번호를 evaluateJavascript 로
 *    네이티브 콜백에만 받아 확인 창을 띄운 뒤 암호화 저장한다(웹 페이지에 저장용 JS 브리지를 노출하지 않는다).
 *  - 시트를 열어 둔 동안에는 네이티브가 주기적으로 evaluateJavascript 로 입력칸 값을 "읽어" 임시 메모리에만
 *    보관한다(평문은 로그·이벤트·토스트·JS 어디에도 내보내지 않는다). 시트를 닫거나 취소하면 즉시 지운다.
 *  - http/https 주소만 열고, 내부망·로컬 주소는 막는다. 시트 창은 FLAG_SECURE(화면 캡처 방지).
 *
 * 간편 로그인 대체 화면:
 *  - show() 기본은 사이트의 날것 로그인 페이지 대신 쏘쿨 전용 디자인 Dialog(간편 로그인)를 먼저 띄운다.
 *    입력한 아이디·비밀번호는 네이티브 EditText 에만 머물며, [로그인]을 누르면 https + 도메인 일치를 확인한 뒤
 *    evaluateJavascript 로 입력·제출하고 결과를 판정한다(성공 → 저장 후 done 이벤트 / 추가 인증 → 웹 시트 전환 /
 *    실패 → 인라인 안내 후 재시도).
 *  - 웹 시트와 간편 화면은 서로 [웹 화면으로 직접 로그인] · [간편 로그인] 버튼으로 오간다.
 */
final class WebAgent {

    private final Context appCtx;
    private Handler ui;
    private volatile Activity act;
    private volatile WebView wv;
    private FrameLayout hidden;      // Activity content 맨 뒤의 숨김 컨테이너(INVISIBLE 이지만 layout 은 계산된다)
    private FrameLayout sheetHost;   // 시트(Dialog) 안 WebView 자리
    private volatile Dialog sheet;
    private AlertDialog saveDlg;      // 저장 확인창(시트가 취소되면 함께 닫고 평문을 비운다)
    private TextView titleTv, hostTv, guideTv;
    private Button cancelBtn, doneBtn, backBtn, fwdBtn, reloadBtn, fillBtn, saveBtn;
    private ProgressBar prog;
    private volatile boolean visible;
    private volatile boolean loading;
    private volatile String pageTitle = "";
    private volatile boolean destroyed;

    /* 쏘쿨 전용 간편 로그인 대체 화면(Dialog) 상태 — UI 스레드에서만 다룬다 */
    private volatile Dialog nativeDlg;
    private volatile boolean nativeVisible;
    private TextView nTitleTv, nHostTv, nBannerTv, nMsgTv;
    private EditText nIdEt, nPwEt;
    private CheckBox nSaveCb;
    private Button nLoginBtn, nCancelBtn, nWebBtn, nTogglePwBtn;
    private ProgressBar nSpin;
    private volatile String nativeOutcome = null;     // "done" | "cancelled" | "switch"
    private volatile boolean nativeSwitchToWeb = false;   // 간편 화면 → 웹 시트 전환 중
    private volatile boolean webSwitchToNative = false;   // 웹 시트 → 간편 화면 전환 중
    private volatile String webNotice = "";          // 웹 시트 상단 안내 덮어쓰기(추가 인증 등)
    private volatile String lastOpenedUrl = "";      // jOpen 으로 요청한 주소(로딩 직후 wv.getUrl() 이 빌 때 대신 씀)
    private volatile boolean nativeBusy = false;
    private volatile int nativeJob = 0;
    private volatile boolean nPwShown = false;

    /* 시트 상태 (UI 스레드에서만 다룬다) */
    private volatile String sheetReqTitle = "";
    private String closingReason = null;      // "done" | "cancelled"
    private String closeUrl = "", closeTitle = "";
    private String lastPromptKey = null;      // 같은 값으로 저장 확인창을 반복하지 않기 위한 키

    /* 자동 저장용 임시 캡처 — 평문 비밀번호는 이 필드에만 잠깐 머문다(로그·JS 브리지·이벤트로 절대 내보내지 않는다) */
    private volatile String capHost = null, capUser = null, capPass = null, capHref = null;
    private volatile boolean capBusy = false;

    private static final String GUIDE_BASE = "로그인·본인인증을 마치면 [완료]를 눌러 주세요. 비밀번호는 이 폰 암호화 금고에만 저장됩니다.";
    private static final Pattern HOST_LIKE = Pattern.compile("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$");
    private static final Pattern LOGIN_URL = Pattern.compile(
            "(nidlogin|/login(?:[/?#.]|$)|login\\.|signin|sign-in|/sign_in|/auth(?:[/?#.]|$)|oauth|/sso(?:[/?#.]|$)|/member/login)",
            Pattern.CASE_INSENSITIVE);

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
        /* show() 는 쏘쿨 전용 '간편 로그인' 대체 화면을 먼저 띄운다. 웹 화면이 필요하면 showWeb(), 명시적으로 간편 화면은 showNative() */
        @JavascriptInterface public String show(String title) { return a.jShow(title, "native"); }
        @JavascriptInterface public String showNative(String title) { return a.jShow(title, "native"); }
        @JavascriptInterface public String showWeb(String title) { return a.jShow(title, "web"); }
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

    private static String nullToEmpty(String s) { return s == null ? "" : s; }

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

    /* ───── 금고 호스트 찾기: 지금 주소의 호스트 → 없으면 상위 도메인(예: mail.naver.com → naver.com) ───── */
    private static boolean isPublicSuffix2(String t) {
        return "co.kr".equals(t) || "go.kr".equals(t) || "or.kr".equals(t) || "ac.kr".equals(t) || "ne.kr".equals(t)
                || "re.kr".equals(t) || "pe.kr".equals(t) || "com.cn".equals(t) || "co.jp".equals(t);
    }

    /** 저장할 때 쓰는 대표 호스트: 서브도메인은 상위 도메인으로 묶는다(nid.naver.com → naver.com). */
    private static String vaultHostFor(String urlOrHost) {
        String h = VaultStore.normalizeHost(urlOrHost);
        if (h.isEmpty() || h.indexOf('.') < 0) return h;
        String[] p = h.split("\\.");
        if (p.length <= 2) return h;
        String tld2 = p[p.length - 2] + "." + p[p.length - 1];
        int keep = isPublicSuffix2(tld2) ? 3 : 2;
        if (p.length <= keep) return h;
        StringBuilder b = new StringBuilder();
        for (int i = p.length - keep; i < p.length; i++) { if (b.length() > 0) b.append('.'); b.append(p[i]); }
        return b.toString();
    }

    /** 이 호스트에 쓸 수 있는 저장 로그인 호스트(정확히 일치 + 상위 도메인 중 가장 최신). 없으면 "". */
    private String findVaultHost(String hostOrUrl) {
        String h = VaultStore.normalizeHost(hostOrUrl);
        if (h.isEmpty()) return "";
        Activity a = act;
        if (a == null) return "";
        String best = "";
        long bt = -1L;
        if (VaultStore.has(a, h)) { best = h; bt = VaultStore.updatedAt(a, h); }
        String[] p = h.split("\\.");
        for (int i = 1; i < p.length - 1; i++) {
            StringBuilder b = new StringBuilder();
            for (int j = i; j < p.length; j++) { if (b.length() > 0) b.append('.'); b.append(p[j]); }
            String cand = b.toString();
            if (cand.indexOf('.') < 0 || isPublicSuffix2(cand)) break;
            if (VaultStore.has(a, cand)) { long t = VaultStore.updatedAt(a, cand); if (t > bt) { bt = t; best = cand; } }
        }
        return best;
    }

    private static boolean looksLoginUrl(String u) { return u != null && LOGIN_URL.matcher(u).find(); }

    private static String siteLabel(String host) {
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return null;
        if (h.equals("mail.naver.com")) return "네이버 메일";
        if (h.equals("naver.com") || h.endsWith(".naver.com")) return "네이버";
        if (h.equals("mail.daum.net") || h.endsWith(".daum.net")) return "다음 메일";
        if (h.equals("coupang.com") || h.endsWith(".coupang.com")) return "쿠팡";
        if (h.endsWith("tworld.co.kr")) return "T월드";
        if (h.endsWith("skcarrental.com")) return "SK렌터카";
        if (h.endsWith("samsungcard.com")) return "삼성카드";
        if (h.endsWith("hometax.go.kr")) return "홈택스";
        if (h.equals("gov.kr") || h.endsWith(".gov.kr")) return "정부24";
        if (h.equals("github.com") || h.endsWith(".github.com")) return "깃허브";
        return null;
    }

    /** 시트 상단 제목: 요청 제목(있으면) → 사이트 이름 → 호스트 */
    private String headerTitle(String host, String pageT) {
        String t = sheetReqTitle == null ? "" : sheetReqTitle.trim();
        boolean hostLike = t.isEmpty() || HOST_LIKE.matcher(t).matches()
                || (!host.isEmpty() && (t.equalsIgnoreCase(host) || host.endsWith("." + t.toLowerCase(Locale.ROOT))));
        if (!hostLike) return t.endsWith("로그인") ? t : t + " 로그인";
        String mapped = siteLabel(host);
        if (mapped != null) return mapped + " 로그인";
        String pt = pageT == null ? "" : pageT.trim();
        if (!pt.isEmpty() && pt.length() <= 28 && pt.indexOf('.') < 0 && !HOST_LIKE.matcher(pt).matches()) return pt;
        return host.isEmpty() ? "로그인" : host + " 로그인";
    }

    /** 시트 상태 이벤트(window.__scWebSheet)를 메인 화면(assistant.html)으로 보낸다 */
    private void emitSheet(JSONObject o) {
        try {
            if (o == null) return;
            o.put("t", System.currentTimeMillis());
            Activity a = act;
            if (a instanceof MainActivity) ((MainActivity) a).scWebSheetEvent(o.toString());
        } catch (Throwable ignore) {}
    }

    /* ───── 백그라운드 WebView 준비(UI 스레드에서만) ───── */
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
                    loading = true;
                    if (prog != null) { try { prog.setVisibility(View.VISIBLE); prog.setProgress(8); } catch (Throwable ignore) {} }
                    // 페이지를 떠나기 직전(로그인 폼 제출 등)에 입력칸 값을 한 번 더 네이티브로 읽어 둔다
                    if (visible && sheet != null) {
                        new Thread(new Runnable() { @Override public void run() { try { pollCaptureOnce(); } catch (Throwable ignore) {} } }).start();
                    }
                    refreshBar();
                }
                @Override public void onPageFinished(WebView v, String url) {
                    loading = false;
                    try { pageTitle = v.getTitle() == null ? "" : v.getTitle(); } catch (Throwable ignore) {}
                    if (prog != null) { try { prog.setProgress(100); prog.setVisibility(View.GONE); } catch (Throwable ignore) {} }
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
            w.setWebChromeClient(new WebChromeClient() {
                @Override public void onProgressChanged(WebView v, int newProgress) {
                    try { if (prog != null && loading) prog.setProgress(Math.max(8, newProgress)); } catch (Throwable ignore) {}
                }
                @Override public void onReceivedTitle(WebView v, String t) {
                    try { if (t != null && !t.isEmpty()) { pageTitle = t; refreshBar(); } } catch (Throwable ignore) {}
                }
            });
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
    private void doRefreshBar() {   // UI 스레드에서만
        try {
            Activity a = act; WebView w = wv;
            if (a == null || w == null) return;
            String url = w.getUrl() == null ? "" : w.getUrl();
            String host = VaultStore.normalizeHost(url);
            boolean https = url.startsWith("https://");
            String dt = headerTitle(host, pageTitle);
            if (titleTv != null) titleTv.setText(dt);
            if (hostTv != null) hostTv.setText(host.isEmpty() ? (loading ? "불러오는 중…" : "페이지 없음")
                    : ((https ? "🔒 " : "⚠ 보안 연결 아님 · ") + host));
            String vh = host.isEmpty() ? "" : findVaultHost(host);
            boolean has = !vh.isEmpty();
            String su = "";
            if (has) { try { su = nullToEmpty(VaultStore.getUser(appCtx, vh)); } catch (Throwable ignore) {} }
            if (fillBtn != null) {
                if (has && https) {
                    String shortU = su.length() > 16 ? su.substring(0, 15) + "…" : su;
                    fillBtn.setText(shortU.isEmpty() ? "저장값 채우기" : "저장된 계정(" + shortU + ") 채우기");
                    fillBtn.setVisibility(View.VISIBLE);
                } else {
                    fillBtn.setVisibility(View.GONE);   // https + 도메인 일치일 때만 보여 준다
                }
            }
            if (backBtn != null) { boolean c = false; try { c = w.canGoBack(); } catch (Throwable ignore) {} backBtn.setEnabled(c); backBtn.setAlpha(c ? 1f : 0.35f); }
            if (fwdBtn != null) { boolean c = false; try { c = w.canGoForward(); } catch (Throwable ignore) {} fwdBtn.setEnabled(c); fwdBtn.setAlpha(c ? 1f : 0.35f); }
        } catch (Throwable ignore) {}
    }

    private void refreshBar() {
        if (Looper.myLooper() == Looper.getMainLooper()) { doRefreshBar(); return; }
        ui.post(new Runnable() { @Override public void run() { doRefreshBar(); } });
    }

    private Button mkBtn(String text, String bg, int fg) { return mkBtn(text, bg, fg, 12f, 38); }

    private Button mkBtn(String text, String bg, int fg, float sp, int hdp) {
        float dp = act.getResources().getDisplayMetrics().density;
        Button b = new Button(act);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        b.setTextColor(fg);
        b.setAllCaps(false);
        b.setPadding((int) (6 * dp), 0, (int) (6 * dp), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight((int) (hdp * dp));
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        try {
            GradientDrawable g = new GradientDrawable();
            g.setColor(Color.parseColor(bg));
            g.setCornerRadius(8 * dp);
            b.setBackground(g);
        } catch (Throwable ignore) {
            try { b.setBackgroundColor(Color.parseColor(bg)); } catch (Throwable ignore2) {}
        }
        return b;
    }

    /** 지금 페이지 주소 (로딩 직후라 비어 있으면 마지막으로 요청한 주소) */
    private String currentUrl() {
        String u = "";
        try { u = wv == null || wv.getUrl() == null ? "" : wv.getUrl(); } catch (Throwable ignore) {}
        if (u == null || u.isEmpty() || "about:blank".equals(u)) u = lastOpenedUrl == null ? "" : lastOpenedUrl;
        return u == null ? "" : u;
    }

    private GradientDrawable roundBg(String fill, int radiusDp) {
        float dp = act.getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(fill));
        g.setCornerRadius(radiusDp * dp);
        return g;
    }

    private GradientDrawable outlineBg(String fill, String stroke, int radiusDp) {
        float dp = act.getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(fill));
        g.setCornerRadius(radiusDp * dp);
        g.setStroke(Math.max(1, (int) dp), Color.parseColor(stroke));
        return g;
    }

    /** 쏘쿨 톤의 둥근 버튼(외부 라이브러리 없이 View 로만) */
    private Button mkRound(String text, String fill, String stroke, int fg, float sp, int hDp, int rDp) {
        float dp = act.getResources().getDisplayMetrics().density;
        Button b = mkBtn(text, fill, fg, sp, hDp);
        b.setBackground(outlineBg(fill, stroke == null ? fill : stroke, rDp));
        b.setPadding((int) (10 * dp), 0, (int) (10 * dp), 0);
        return b;
    }

    private EditText mkInput(String hint, int inputType, float sp) {
        float dp = act.getResources().getDisplayMetrics().density;
        EditText e = new EditText(act);
        e.setHint(hint);
        e.setHintTextColor(Color.parseColor("#64748B"));
        e.setTextColor(Color.parseColor("#F8FAFC"));
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setBackground(outlineBg("#0F172A", "#2A3A55", 14));
        e.setPadding((int) (14 * dp), (int) (12 * dp), (int) (14 * dp), (int) (12 * dp));
        e.setMinHeight((int) (50 * dp));
        return e;
    }

    private void showSheet(String title) {   // UI 스레드에서만
        if (destroyed || act == null || act.isFinishing()) return;
        if (nativeDlg != null && nativeDlg.isShowing()) { switchNativeToWeb(""); return; }   // 간편 화면이 열려 있으면 웹 시트로 전환
        if (sheet != null && sheet.isShowing()) {   // 이미 열려 있으면 제목/안내만 갱신하고 중복 Dialog 를 띄우지 않는다
            if (title != null && !title.trim().isEmpty()) sheetReqTitle = title.trim();
            refreshBar();
            emitShow(true);
            return;
        }
        if (title != null && !title.trim().isEmpty()) sheetReqTitle = title.trim();
        if (!ensure()) return;
        try {
            final Activity a = act;
            float dp = a.getResources().getDisplayMetrics().density;
            closingReason = null;
            closeUrl = ""; closeTitle = "";
            lastPromptKey = null;
            clearCaptured();
            final String notice = nullToEmpty(webNotice);   // 추가 인증 등으로 간편 화면에서 넘어올 때 상단 안내
            webNotice = "";

            Dialog d = new Dialog(a, android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen);
            LinearLayout root = new LinearLayout(a);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.WHITE);

            /* 1) 상단 바: 요청 제목 + 🔒 host  |  [취소] [완료] */
            LinearLayout bar = new LinearLayout(a);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setBackgroundColor(Color.parseColor("#111827"));
            bar.setPadding((int) (14 * dp), (int) (10 * dp), (int) (10 * dp), (int) (10 * dp));

            LinearLayout titles = new LinearLayout(a);
            titles.setOrientation(LinearLayout.VERTICAL);
            titleTv = new TextView(a);
            titleTv.setTextColor(Color.WHITE);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titles.addView(titleTv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            hostTv = new TextView(a);
            hostTv.setTextColor(Color.parseColor("#94A3B8"));
            hostTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            hostTv.setSingleLine(true);
            hostTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = (int) (2 * dp);
            titles.addView(hostTv, hlp);
            bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            cancelBtn = mkBtn("취소", "#1F2937", Color.parseColor("#CBD5E1"), 12.5f, 38);
            cancelBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (sheet != null) { closingReason = "cancelled"; hideSheet(); }   // 헤더 [취소]는 히스토리와 무관하게 즉시 닫기
            } });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = (int) (8 * dp);
            bar.addView(cancelBtn, clp);

            doneBtn = mkBtn("완료", "#0EA5E9", Color.WHITE, 13f, 38);
            doneBtn.setTypeface(Typeface.DEFAULT_BOLD);
            doneBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (sheet != null) {
                    try {
                        closeUrl = wv == null || wv.getUrl() == null ? "" : wv.getUrl();
                        closeTitle = pageTitle == null ? "" : pageTitle;
                    } catch (Throwable ignore) {}
                    closingReason = "done";
                    hideSheet();
                }
            } });
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.leftMargin = (int) (6 * dp);
            bar.addView(doneBtn, dlp);
            root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            /* 2) 로딩 진행바 (2dp, 로딩 중에만 보이고 끝나면 숨김) */
            prog = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
            prog.setMax(100);
            prog.setIndeterminate(false);
            try { prog.setProgressTintList(ColorStateList.valueOf(Color.parseColor("#0EA5E9"))); } catch (Throwable ignore) {}
            prog.setProgress(0);
            prog.setVisibility(loading ? View.VISIBLE : View.GONE);
            root.addView(prog, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, (int) (2 * dp))));

            /* 3) 컴팩트 안내 배너 + [간편 로그인] 복귀 버튼 */
            LinearLayout guideRow = new LinearLayout(a);
            guideRow.setOrientation(LinearLayout.HORIZONTAL);
            guideRow.setGravity(Gravity.CENTER_VERTICAL);
            guideRow.setBackgroundColor(Color.parseColor(notice.isEmpty() ? "#EEF6FF" : "#FEF3C7"));
            guideRow.setPadding((int) (12 * dp), (int) (6 * dp), (int) (8 * dp), (int) (6 * dp));
            guideTv = new TextView(a);
            guideTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            guideTv.setTextColor(Color.parseColor(notice.isEmpty() ? "#334155" : "#78350F"));
            guideTv.setText(notice.isEmpty() ? GUIDE_BASE : notice);
            guideRow.addView(guideTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button simpleBtn = mkBtn("간편 로그인", "#0F1420", Color.parseColor("#7DD3FC"), 11f, 32);
            simpleBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                if (sheet != null) { webSwitchToNative = true; closingReason = null; hideSheet(); }   // 웹 시트 → 쏘쿨 간편 로그인 화면
            } });
            LinearLayout.LayoutParams sbp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sbp.leftMargin = (int) (8 * dp);
            guideRow.addView(simpleBtn, sbp);
            root.addView(guideRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            /* 4) WebView 자리(같은 백그라운드 WebView 를 옮겨 붙인다) */
            sheetHost = new FrameLayout(a);
            root.addView(sheetHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            /* 5) 하단 툴바: [←][→][↻]   [저장된 계정(id) 채우기] [로그인 저장] */
            LinearLayout bottom = new LinearLayout(a);
            bottom.setOrientation(LinearLayout.HORIZONTAL);
            bottom.setGravity(Gravity.CENTER_VERTICAL);
            bottom.setBackgroundColor(Color.parseColor("#111827"));
            bottom.setPadding((int) (8 * dp), (int) (6 * dp), (int) (8 * dp), (int) (6 * dp));

            backBtn = mkBtn("←", "#1F2937", Color.WHITE, 16f, 38);
            fwdBtn = mkBtn("→", "#1F2937", Color.WHITE, 16f, 38);
            reloadBtn = mkBtn("↻", "#1F2937", Color.WHITE, 16f, 38);
            backBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { try { if (wv != null && wv.canGoBack()) wv.goBack(); } catch (Throwable ignore) {} } });
            fwdBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { try { if (wv != null && wv.canGoForward()) wv.goForward(); } catch (Throwable ignore) {} } });
            reloadBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { try { if (wv != null) wv.reload(); } catch (Throwable ignore) {} } });
            int navW = (int) (38 * dp);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(navW, (int) (38 * dp)); blp.rightMargin = (int) (4 * dp);
            bottom.addView(backBtn, blp);
            LinearLayout.LayoutParams flp2 = new LinearLayout.LayoutParams(navW, (int) (38 * dp)); flp2.rightMargin = (int) (4 * dp);
            bottom.addView(fwdBtn, flp2);
            bottom.addView(reloadBtn, new LinearLayout.LayoutParams(navW, (int) (38 * dp)));
            View spacer = new View(a);
            bottom.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

            fillBtn = mkBtn("저장값 채우기", "#0369A1", Color.WHITE, 11f, 38);
            fillBtn.setVisibility(View.GONE);
            fillBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doFillSavedFromUi(); } });
            LinearLayout.LayoutParams fblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            fblp.leftMargin = (int) (4 * dp);
            fblp.rightMargin = (int) (6 * dp);
            bottom.addView(fillBtn, fblp);

            saveBtn = mkBtn("로그인 저장", "#334155", Color.WHITE, 11.5f, 38);
            saveBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSaveCurrentInputs(); } });
            bottom.addView(saveBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            d.setContentView(root);
            d.setCancelable(true);
            d.setCanceledOnTouchOutside(false);
            Window dw = d.getWindow();
            if (dw != null) {
                dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                dw.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);   // 비밀번호 화면 캡처 방지
            }
            d.setOnCancelListener(new DialogInterface.OnCancelListener() {
                @Override public void onCancel(DialogInterface di) {   // 하드웨어 뒤로가기 → 취소
                    if (closingReason == null) closingReason = "cancelled";
                }
            });
            d.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override public void onDismiss(DialogInterface di) { onSheetDismissed(); }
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
            emitShow(false, !notice.isEmpty());
            ui.removeCallbacks(capPoll);
            ui.postDelayed(capPoll, 600);
        } catch (Throwable ignore) {}
    }

    /* ───── 쏘쿨 전용 간편 로그인 대체 화면: 디자인된 네이티브 Dialog ───── */
    private void showNativeMsg(String text, boolean unused) {
        try { if (nMsgTv != null) { nMsgTv.setText(text); nMsgTv.setVisibility(View.VISIBLE); } } catch (Throwable ignore) {}
    }

    private void doRefreshNativeBar() {
        try {
            String url = currentUrl();
            String host = VaultStore.normalizeHost(url);
            if (nTitleTv != null) nTitleTv.setText(headerTitle(host, pageTitle));
            if (nHostTv != null) nHostTv.setText(host.isEmpty() ? "사이트 주소를 확인하는 중…" : "🔒 " + host);
        } catch (Throwable ignore) {}
    }

    private void refreshNativeBar() {
        if (Looper.myLooper() == Looper.getMainLooper()) { doRefreshNativeBar(); return; }
        ui.post(new Runnable() { @Override public void run() { doRefreshNativeBar(); } });
    }

    private void emitNativeShow(boolean updated) {
        try {
            String url = currentUrl();
            String host = VaultStore.normalizeHost(url);
            boolean https = url.startsWith("https://");
            String dt = headerTitle(host, pageTitle);
            String vh = host.isEmpty() ? "" : findVaultHost(host);
            boolean has = !vh.isEmpty();
            String su = "";
            if (has) { try { su = nullToEmpty(VaultStore.getUser(appCtx, vh)); } catch (Throwable ignore) {} }
            JSONObject o = new JSONObject();
            o.put("event", "show").put("host", host).put("url", url).put("title", dt).put("updated", updated)
             .put("hasLogin", has).put("savedUser", su).put("https", https).put("mode", "native").put("auth", false);
            emitSheet(o);
        } catch (Throwable ignore) {}
    }

    private void emitDone(String host, String url, String title, boolean loggedHint, String savedUser) {
        try {
            JSONObject o = new JSONObject();
            o.put("event", "done").put("host", nullToEmpty(host)).put("url", nullToEmpty(url)).put("title", nullToEmpty(title))
             .put("loggedHint", loggedHint).put("https", nullToEmpty(url).startsWith("https://"))
             .put("savedUser", nullToEmpty(savedUser)).put("mode", "native");
            emitSheet(o);
        } catch (Exception ignore) {}
    }

    /** 간편 로그인 화면 → 웹 시트로 전환 (UI 스레드 전용) */
    private void switchNativeToWeb(final String notice) {
        webNotice = notice == null ? "" : notice;
        nativeOutcome = "switch";
        nativeSwitchToWeb = true;
        nativeBusy = false;
        nativeJob++;
        if (nPwEt != null) nPwEt.setText("");
        if (nativeDlg != null) { try { nativeDlg.dismiss(); } catch (Throwable ignore) {} }
        else { nativeVisible = false; showSheet(sheetReqTitle); }
    }

    private void onNativeDismissed() {   // UI 스레드
        String outcome = nativeOutcome;
        nativeOutcome = null;
        boolean was = nativeVisible;
        nativeVisible = false;
        nativeBusy = false;
        nativeJob++;
        String url = currentUrl();
        String host = VaultStore.normalizeHost(url);
        String title = headerTitle(host, pageTitle);
        nativeDlg = null;
        try { if (nPwEt != null) nPwEt.setText(""); } catch (Throwable ignore) {}
        nTitleTv = null; nHostTv = null; nBannerTv = null; nMsgTv = null;
        nIdEt = null; nPwEt = null; nSaveCb = null; nLoginBtn = null; nCancelBtn = null; nWebBtn = null; nTogglePwBtn = null; nSpin = null;
        if (!was) return;
        if ("switch".equals(outcome)) {
            boolean toWeb = nativeSwitchToWeb;
            nativeSwitchToWeb = false;
            if (toWeb) showSheet(sheetReqTitle);
            return;
        }
        clearCaptured();
        if ("done".equals(outcome)) return;   // 로그인 성공 — 작업 스레드가 done 이벤트를 보낸다
        try {
            JSONObject o = new JSONObject();
            o.put("event", "cancelled").put("host", host).put("url", url == null ? "" : url)
             .put("title", title == null ? "" : title).put("mode", "native");
            emitSheet(o);
        } catch (Exception ignore) {}
    }

    private void showNativeSheet(final String title) {   // UI 스레드에서만
        if (destroyed || act == null || act.isFinishing()) return;
        if (title != null && !title.trim().isEmpty()) sheetReqTitle = title.trim();
        if (!ensure()) return;
        if (nativeDlg != null && nativeDlg.isShowing()) { refreshNativeBar(); emitNativeShow(true); return; }
        if (sheet != null && sheet.isShowing()) {   // 웹 시트가 열려 있으면 닫고 간편 화면으로 전환
            webSwitchToNative = true; closingReason = null; hideSheet(); return;
        }
        try {
            final Activity a = act;
            final float dp = a.getResources().getDisplayMetrics().density;
            nativeOutcome = null;
            nativeBusy = false;
            nativeJob++;
            nPwShown = false;
            closingReason = null;
            clearCaptured();

            String url = currentUrl();
            String host = VaultStore.normalizeHost(url);
            String vh = host.isEmpty() ? "" : findVaultHost(host);
            String su = "";
            if (!vh.isEmpty()) { try { su = nullToEmpty(VaultStore.getUser(appCtx, vh)); } catch (Throwable ignore) {} }

            Dialog d = new Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar);
            ScrollView sv = new ScrollView(a);
            sv.setFillViewport(true);
            sv.setBackgroundColor(Color.parseColor("#0F1420"));
            LinearLayout root = new LinearLayout(a);
            root.setOrientation(LinearLayout.VERTICAL);
            int padH = (int) (20 * dp);
            root.setPadding(padH, (int) (20 * dp), padH, (int) (20 * dp));
            sv.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            /* 1) 헤더: 쏘쿨 간편 로그인 + 사이트 제목 | ✕ */
            LinearLayout head = new LinearLayout(a);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout titles = new LinearLayout(a);
            titles.setOrientation(LinearLayout.VERTICAL);
            TextView kicker = new TextView(a);
            kicker.setText("쏘쿨 간편 로그인");
            kicker.setTextColor(Color.parseColor("#38BDF8"));
            kicker.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            kicker.setTypeface(Typeface.DEFAULT_BOLD);
            titles.addView(kicker, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            nTitleTv = new TextView(a);
            nTitleTv.setTextColor(Color.parseColor("#F8FAFC"));
            nTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
            nTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
            nTitleTv.setSingleLine(true);
            nTitleTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = (int) (3 * dp);
            titles.addView(nTitleTv, tlp);
            head.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            nCancelBtn = mkRound("✕", "#182033", null, Color.parseColor("#CBD5E1"), 15f, 40, 20);
            nCancelBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                nativeOutcome = "cancelled";
                if (nPwEt != null) nPwEt.setText("");
                if (nativeDlg != null) { try { nativeDlg.dismiss(); } catch (Throwable ignore) {} }
            } });
            head.addView(nCancelBtn, new LinearLayout.LayoutParams((int) (40 * dp), (int) (40 * dp)));
            root.addView(head, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            /* 2) 카드(#182033, 22dp) — 보안 배지·상태 배너·입력칸·버튼 */
            LinearLayout card = new LinearLayout(a);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(roundBg("#182033", 22));
            int cp = (int) (18 * dp);
            card.setPadding(cp, cp, cp, cp);
            LinearLayout.LayoutParams clp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp2.topMargin = (int) (18 * dp);
            root.addView(card, clp2);

            nHostTv = new TextView(a);
            nHostTv.setTextColor(Color.parseColor("#94A3B8"));
            nHostTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            nHostTv.setSingleLine(true);
            nHostTv.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(nHostTv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView badgeSub = new TextView(a);
            badgeSub.setText("비밀번호는 이 폰의 암호화 금고에만 저장돼요.");
            badgeSub.setTextColor(Color.parseColor("#94A3B8"));
            badgeSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            LinearLayout.LayoutParams bslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bslp.topMargin = (int) (4 * dp);
            card.addView(badgeSub, bslp);

            nBannerTv = new TextView(a);
            nBannerTv.setTextColor(Color.parseColor("#7DD3FC"));
            nBannerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            nBannerTv.setBackground(roundBg("#0B2A3A", 12));
            nBannerTv.setPadding((int) (12 * dp), (int) (9 * dp), (int) (12 * dp), (int) (9 * dp));
            nBannerTv.setText("저장된 계정을 불러왔어요");
            nBannerTv.setVisibility(su.isEmpty() ? View.GONE : View.VISIBLE);
            LinearLayout.LayoutParams bnlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bnlp.topMargin = (int) (14 * dp);
            card.addView(nBannerTv, bnlp);

            nMsgTv = new TextView(a);
            nMsgTv.setTextColor(Color.parseColor("#FCA5A5"));
            nMsgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            nMsgTv.setBackground(outlineBg("#3B1D1D", "#7F1D1D", 12));
            nMsgTv.setPadding((int) (12 * dp), (int) (9 * dp), (int) (12 * dp), (int) (9 * dp));
            nMsgTv.setVisibility(View.GONE);
            LinearLayout.LayoutParams mglp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mglp.topMargin = (int) (10 * dp);
            card.addView(nMsgTv, mglp);

            TextView idLbl = new TextView(a);
            idLbl.setText("아이디 / 이메일 / 휴대폰 번호");
            idLbl.setTextColor(Color.parseColor("#94A3B8"));
            idLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            LinearLayout.LayoutParams idlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            idlp.topMargin = (int) (18 * dp);
            card.addView(idLbl, idlp);
            nIdEt = mkInput("아이디를 입력하세요", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 14.5f);
            if (!su.isEmpty()) nIdEt.setText(su);
            LinearLayout.LayoutParams ielp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ielp.topMargin = (int) (6 * dp);
            card.addView(nIdEt, ielp);

            TextView pwLbl = new TextView(a);
            pwLbl.setText("비밀번호");
            pwLbl.setTextColor(Color.parseColor("#94A3B8"));
            pwLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            LinearLayout.LayoutParams pwlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pwlp.topMargin = (int) (14 * dp);
            card.addView(pwLbl, pwlp);
            LinearLayout pwRow = new LinearLayout(a);
            pwRow.setOrientation(LinearLayout.HORIZONTAL);
            pwRow.setGravity(Gravity.CENTER_VERTICAL);
            nPwEt = mkInput("비밀번호를 입력하세요", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 14.5f);
            pwRow.addView(nPwEt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            nTogglePwBtn = mkRound("표시", "#0F172A", "#2A3A55", Color.parseColor("#94A3B8"), 12f, 50, 12);
            LinearLayout.LayoutParams tglp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (50 * dp));
            tglp.leftMargin = (int) (8 * dp);
            pwRow.addView(nTogglePwBtn, tglp);
            nTogglePwBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                nPwShown = !nPwShown;
                if (nPwEt != null) {
                    int pos = nPwEt.getSelectionEnd();
                    nPwEt.setInputType(nPwShown
                            ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                            : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
                    try { nPwEt.setSelection(Math.min(Math.max(pos, 0), nPwEt.getText().length())); } catch (Throwable ignore) {}
                }
                if (nTogglePwBtn != null) nTogglePwBtn.setText(nPwShown ? "숨김" : "표시");
            } });
            LinearLayout.LayoutParams pwrlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pwrlp.topMargin = (int) (6 * dp);
            card.addView(pwRow, pwrlp);

            nSaveCb = new CheckBox(a);
            nSaveCb.setText("이 폰 금고에 로그인 정보 저장");
            nSaveCb.setTextColor(Color.parseColor("#CBD5E1"));
            nSaveCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            nSaveCb.setChecked(true);
            try { nSaveCb.setButtonTintList(ColorStateList.valueOf(Color.parseColor("#38BDF8"))); } catch (Throwable ignore) {}
            nSaveCb.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cblp.topMargin = (int) (12 * dp);
            card.addView(nSaveCb, cblp);

            FrameLayout loginWrap = new FrameLayout(a);
            nLoginBtn = mkRound("로그인", "#38BDF8", null, Color.parseColor("#0B1220"), 15.5f, 54, 16);
            nLoginBtn.setTypeface(Typeface.DEFAULT_BOLD);
            nLoginBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { startNativeLogin(); } });
            loginWrap.addView(nLoginBtn, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (54 * dp)));
            nSpin = new ProgressBar(a);
            nSpin.setIndeterminate(true);
            try { nSpin.setIndeterminateTintList(ColorStateList.valueOf(Color.parseColor("#0B1220"))); } catch (Throwable ignore) {}
            nSpin.setVisibility(View.GONE);
            FrameLayout.LayoutParams slp2 = new FrameLayout.LayoutParams((int) (20 * dp), (int) (20 * dp));
            slp2.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            slp2.rightMargin = (int) (18 * dp);
            loginWrap.addView(nSpin, slp2);
            LinearLayout.LayoutParams lglp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lglp.topMargin = (int) (16 * dp);
            card.addView(loginWrap, lglp);

            /* 구분선 — 또는 */
            LinearLayout orRow = new LinearLayout(a);
            orRow.setOrientation(LinearLayout.HORIZONTAL);
            orRow.setGravity(Gravity.CENTER_VERTICAL);
            int orPad = (int) (16 * dp);
            orRow.setPadding(0, orPad, 0, orPad);
            View l1 = new View(a);
            l1.setBackgroundColor(Color.parseColor("#1E293B"));
            orRow.addView(l1, new LinearLayout.LayoutParams(0, Math.max(1, (int) dp), 1f));
            TextView orTv = new TextView(a);
            orTv.setText("또는");
            orTv.setTextColor(Color.parseColor("#64748B"));
            orTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            orTv.setPadding((int) (12 * dp), 0, (int) (12 * dp), 0);
            orRow.addView(orTv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            View l2 = new View(a);
            l2.setBackgroundColor(Color.parseColor("#1E293B"));
            orRow.addView(l2, new LinearLayout.LayoutParams(0, Math.max(1, (int) dp), 1f));
            card.addView(orRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            nWebBtn = mkRound("웹 화면으로 직접 로그인", "#121A2A", "#334155", Color.parseColor("#CBD5E1"), 13f, 48, 14);
            nWebBtn.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
                switchNativeToWeb("");   // 소셜 로그인·QR·본인인증·패스키 등은 기존 웹 화면에서
            } });
            card.addView(nWebBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView foot = new TextView(a);
            foot.setText("소셜 로그인·QR·본인인증·패스키는 웹 화면에서 진행할 수 있어요.");
            foot.setTextColor(Color.parseColor("#64748B"));
            foot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            foot.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams ftlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ftlp.topMargin = (int) (14 * dp);
            root.addView(foot, ftlp);

            d.setContentView(sv);
            d.setCancelable(true);
            d.setCanceledOnTouchOutside(false);
            Window dw = d.getWindow();
            if (dw != null) {
                dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                dw.setBackgroundDrawable(new ColorDrawable(Color.parseColor("#0F1420")));
                dw.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);   // 비밀번호 화면 캡처 방지
                dw.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            d.setOnCancelListener(new DialogInterface.OnCancelListener() {
                @Override public void onCancel(DialogInterface di) {
                    if (nativeOutcome == null) nativeOutcome = "cancelled";
                }
            });
            d.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override public void onDismiss(DialogInterface di) { onNativeDismissed(); }
            });
            nativeDlg = d;
            nativeVisible = true;
            refreshNativeBar();
            try { d.show(); } catch (Throwable sx) { nativeVisible = false; nativeDlg = null; return; }
            if (dw != null) dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            emitNativeShow(false);
        } catch (Throwable ignore) {}
    }

    private void startNativeLogin() {   // UI 스레드
        if (nativeBusy || nativeDlg == null) return;
        try {
            String user = nIdEt == null ? "" : nIdEt.getText().toString().trim();
            String pw = nPwEt == null ? "" : nPwEt.getText().toString();
            if (user.isEmpty()) { showNativeMsg("아이디를 입력해 주세요.", false); return; }
            if (pw == null || pw.isEmpty()) { showNativeMsg("비밀번호를 입력해 주세요.", false); return; }
            boolean saveWanted = nSaveCb != null && nSaveCb.isChecked();
            nativeBusy = true;
            final int job = ++nativeJob;
            if (nMsgTv != null) nMsgTv.setVisibility(View.GONE);
            if (nLoginBtn != null) { nLoginBtn.setEnabled(false); nLoginBtn.setText("로그인 중..."); nLoginBtn.setAlpha(0.9f); }
            if (nSpin != null) nSpin.setVisibility(View.VISIBLE);
            if (nTogglePwBtn != null) nTogglePwBtn.setEnabled(false);
            final String host = VaultStore.normalizeHost(currentUrl());
            final String[] pp = new String[]{ pw };   // 임시 평문은 이 배열에만 잠깐 머문다(끝나면 비운다)
            pw = null;
            final boolean fSave = saveWanted;
            new Thread(new Runnable() { @Override public void run() { executeNativeLogin(job, host, user, pp, fSave); } }).start();
        } catch (Throwable ignore) {}
    }

    private static void sleepQuiet(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { try { Thread.currentThread().interrupt(); } catch (Throwable ignore) {} } }

    private boolean nativeAborted(int job) { return destroyed || job != nativeJob || !nativeVisible; }

    private JSONObject nativeStatusNow() {
        try {
            String raw = jsEval(NATIVE_STATUS_JS, 4000);
            if (raw == null) return null;
            JSONObject o = new JSONObject(raw);
            return o.has("e") ? null : o;
        } catch (Throwable t) { return null; }
    }

    private String pickLoginTarget(String href) {
        String last = lastOpenedUrl == null ? "" : lastOpenedUrl;
        if (isSafeUrl(last) && looksLoginUrl(last) && !last.equals(href)) return last;
        if (looksLoginUrl(href)) return href;
        if (isSafeUrl(last) && !last.equals(href)) return last;
        return null;
    }

    /** 간편 로그인 화면의 [로그인]: 네이티브에서만 아이디·비밀번호를 다룬다 (백그라운드 스레드) */
    private void executeNativeLogin(final int job, final String host, final String user, final String[] pp, final boolean saveWanted) {
        String pass = pp[0];
        String failMsg = null;
        try {
            if (nativeAborted(job) || pass == null || pass.isEmpty()) return;

            /* 1) 지금 페이지가 로그인 페이지인지 확인 — 아니면 요청한 로그인 주소로 이동해 잠시 기다린다 */
            JSONObject st = nativeStatusNow();
            long t0 = System.currentTimeMillis();
            while ((st == null || !st.optBoolean("hasPw", false)) && System.currentTimeMillis() - t0 < 4500 && !nativeAborted(job)) {
                sleepQuiet(350);
                st = nativeStatusNow();
            }
            String href = st == null ? "" : st.optString("href", "");
            if (href.isEmpty() || !isSafeUrl(href)) {
                failMsg = "로그인 페이지를 불러오지 못했어요. [웹 화면으로 직접 로그인]을 눌러 주세요.";
            }
            boolean hasPw = st != null && st.optBoolean("hasPw", false);
            if (failMsg == null && !hasPw) {
                String target = pickLoginTarget(href);
                if (target != null) {
                    final String ft = target;
                    final boolean reload = target.equals(href);
                    onUi(new Runnable() { @Override public void run() { try { if (wv != null) { if (reload) wv.reload(); else wv.loadUrl(ft); } } catch (Throwable ignore) {} } }, 4000);
                    t0 = System.currentTimeMillis();
                    while (!nativeAborted(job) && System.currentTimeMillis() - t0 < 6000) {
                        sleepQuiet(350);
                        st = nativeStatusNow();
                        if (st != null && st.optBoolean("hasPw", false)) { hasPw = true; href = st.optString("href", href); break; }
                    }
                }
            }
            if (failMsg == null && !hasPw) {
                failMsg = "이 화면에서 로그인 입력칸을 찾지 못했어요. [웹 화면으로 직접 로그인]을 눌러 주세요.";
            }

            /* 2) https + 화면을 열 때의 도메인과 현재 페이지 도메인이 같을 때만 자동 입력 */
            if (failMsg == null) {
                if (!href.startsWith("https://")) {
                    failMsg = "보안 연결(https)이 아니라서 자동 로그인하지 않았어요. [웹 화면으로 직접 로그인]을 눌러 주세요.";
                } else {
                    String nh = VaultStore.normalizeHost(host);
                    String ch = VaultStore.normalizeHost(href);
                    boolean same = !nh.isEmpty() && !ch.isEmpty() && (ch.equals(nh) || ch.endsWith("." + nh) || nh.endsWith("." + ch));
                    if (!same) failMsg = "페이지 주소가 달라 자동 로그인하지 않았어요. [웹 화면으로 직접 로그인]으로 확인해 주세요.";
                }
            }

            /* 3) 아이디·비밀번호를 입력하고 로그인 버튼/폼 제출 */
            if (failMsg == null) {
                String hn = st == null ? "" : st.optString("host", "");
                String dom = vaultHostFor(hn.isEmpty() ? href : hn);
                String raw = jsEval(nativeSubmitScript(dom, user, pass), 10000);
                JSONObject r = null;
                try { r = raw == null ? null : new JSONObject(raw); } catch (Exception ignore) {}
                if (r == null || !r.optBoolean("ok", false)) {
                    String er = r == null ? "" : r.optString("err", "");
                    if ("nopw".equals(er)) failMsg = "이 화면에서 로그인 입력칸을 찾지 못했어요. [웹 화면으로 직접 로그인]을 눌러 주세요.";
                    else if ("domain".equals(er)) failMsg = "페이지 주소가 달라 자동 로그인하지 않았어요. [웹 화면으로 직접 로그인]으로 확인해 주세요.";
                    else failMsg = "로그인 입력칸에 넣지 못했어요. [웹 화면으로 직접 로그인]을 눌러 주세요.";
                } else {
                    /* 4) 결과 판정: 0.5초 간격, 최대 12초 폴링 */
                    long end = System.currentTimeMillis() + 12000;
                    String authNotice = null;
                    boolean ok = false;
                    String okUrl = href, okTitle = "";
                    while (System.currentTimeMillis() < end && !nativeAborted(job)) {
                        sleepQuiet(500);
                        if (nativeAborted(job)) break;
                        JSONObject s = nativeStatusNow();
                        if (s == null) continue;
                        String sh = s.optString("href", ""), stx = s.optString("text", "");
                        boolean spw = s.optBoolean("hasPw", false);
                        boolean sotp = s.optInt("otp", 0) > 0 || s.optBoolean("cap", false);
                        boolean authUrl = AUTH_URL.matcher(sh).find();
                        boolean authKw = AUTH_HINT.matcher(stx).find();
                        boolean failKw = LOGIN_FAIL.matcher(stx).find();
                        if (failKw && !sotp && (spw || stx.length() < 800)) { failMsg = "아이디 또는 비밀번호를 다시 확인해 주세요."; break; }
                        boolean authLike = sotp || (!spw && (authUrl || (authKw && stx.length() < 700)));
                        if (authLike) { authNotice = "추가 인증이 필요해요. 아래 화면에서 마쳐 주세요."; break; }
                        if (!spw && !looksLoginUrl(sh)) {
                            String hh = VaultStore.normalizeHost(sh);
                            String vd = vaultHostFor(hn.isEmpty() ? href : hn);
                            if (!vd.isEmpty() && (hh.equals(vd) || hh.endsWith("." + vd))) {
                                ok = true; okUrl = sh; okTitle = s.optString("title", ""); break;
                            }
                            authNotice = "추가 인증이 필요해요. 아래 화면에서 마쳐 주세요."; break;   // 소셜 로그인 등 다른 도메인으로 이동
                        }
                    }
                    if (authNotice != null) {
                        final String an = authNotice;
                        onUi(new Runnable() { @Override public void run() { switchNativeToWeb(an); } }, 4000);
                        return;
                    }
                    if (failMsg == null && !ok) failMsg = "아이디 또는 비밀번호를 다시 확인해 주세요. 응답이 없으면 [웹 화면으로 직접 로그인]을 눌러 주세요.";
                    if (ok) {
                        String vh = vaultHostFor(hn.isEmpty() ? okUrl : hn);
                        boolean saved = false;
                        if (saveWanted && !user.isEmpty()) {
                            saved = VaultStore.saveChecked(appCtx, vh, user, pass);
                            emitSaved(vh, user, saved);
                        }
                        final String dUrl = okUrl, dTitle = okTitle, dUser = user, dHost = vh;
                        nativeBusy = false;
                        onUi(new Runnable() { @Override public void run() {
                            nativeOutcome = "done";
                            if (nPwEt != null) nPwEt.setText("");
                            if (nIdEt != null) nIdEt.setText("");
                            if (nativeDlg != null) { try { nativeDlg.dismiss(); } catch (Throwable ignore) {} }
                        } }, 4000);
                        emitDone(dHost, dUrl, dTitle, true, dUser);   // 기존 window.__scWebSheet('done') 흐름으로 대기 작업을 자동으로 이어 실행
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            if (failMsg == null) failMsg = "로그인 중 오류가 났어요. [웹 화면으로 직접 로그인]을 눌러 주세요.";
        } finally {
            pp[0] = null;
            pass = null;   // 임시 평문 참조 해제
        }
        if (failMsg != null) {
            final String fm = failMsg;
            onUi(new Runnable() { @Override public void run() {
                nativeBusy = false;
                if (nSpin != null) nSpin.setVisibility(View.GONE);
                if (nLoginBtn != null) { nLoginBtn.setEnabled(true); nLoginBtn.setText("로그인"); nLoginBtn.setAlpha(1f); }
                if (nTogglePwBtn != null) nTogglePwBtn.setEnabled(true);
                if (nPwEt != null) nPwEt.setText("");
                showNativeMsg(fm, false);
            } }, 4000);
        }
    }

    /* 로그인 결과 판정 키워드 */
    private static final Pattern AUTH_HINT = Pattern.compile(
            "(인증\\s*번호|인증\\s*코드|보안\\s*문자|보안\\s*코드|캡차|captcha|2단계\\s*인증|2차\\s*인증|이중\\s*인증|추가\\s*인증|본인\\s*인증|휴대폰\\s*(으로\\s*)?인증|SMS\\s*인증|이메일\\s*인증|일회용\\s*(비밀번호|번호)|OTP|ARS|패스키|passkey|authenticator|verification\\s*code)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_URL = Pattern.compile(
            "(otp|2fa|mfa|captcha|/auth[/?#]|two.?factor|challenge|/cert|step2)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOGIN_FAIL = Pattern.compile(
            "(비밀번호가?\\s*(일치하지|다르|틀|맞지)|일치하지\\s*않|비밀번호를?\\s*(다시|재)?\\s*확인|잘못\\s*(입력|된)|잘못된\\s*(비밀번호|아이디|계정)|없는\\s*(아이디|계정|회원)|로그인\\s*실패|비밀번호\\s*오류|아이디\\s*오류|계정\\s*정보를\\s*확인|incorrect|invalid\\s*(password|credentials|login|id|user)|wrong\\s*(password|id)|failed\\s*to\\s*sign)",
            Pattern.CASE_INSENSITIVE);

    /** 간편 로그인 화면의 상태 읽기(읽기 전용): 주소·비밀번호 칸 유무·인증칸·본문 */
    private static final String NATIVE_STATUS_JS =
            "(function(){try{"
          + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none'&&!e.disabled;}"
          + "var pws=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis);"
          + "var ins=[].slice.call(document.querySelectorAll('input')).filter(vis);var otp=0;"
          + "for(var i=0;i<ins.length;i++){var e=ins[i];var t=(e.type||'').toLowerCase();var n=((e.name||'')+' '+(e.id||'')+' '+(e.placeholder||'')+' '+(e.getAttribute('autocomplete')||'')).toLowerCase();"
          + "if(/otp|auth|cert|인증|verif|captcha|보안/.test(n)&&(t==='tel'||t==='number'||t==='text'))otp++;}"
          + "var cap=false;try{cap=!!document.querySelector('iframe[src*=captcha],img[src*=captcha],.captcha,#captcha,[id*=captcha],[class*=captcha]');}catch(z){}"
          + "var txt=String(document.body?document.body.innerText:'').replace(/\\s+/g,' ').slice(0,3000);"
          + "return JSON.stringify({href:location.href,proto:location.protocol,host:location.hostname,hasPw:pws.length>0,otp:otp,cap:cap,text:txt,title:document.title||''});"
          + "}catch(x){return JSON.stringify({e:String(x)});}})()";

    /** 간편 로그인 화면의 [로그인]: https + 도메인 일치 확인 후 값 입력 + 로그인 버튼 클릭/폼 제출 (네이티브 전용) */
    private static String nativeSubmitScript(String host, String user, String pass) {
        return "(function(h,u,p){try{"
             + "var lh=location.hostname.toLowerCase();"
             + "if(location.protocol!=='https:'||!(lh===h||lh.endsWith('.'+h)||h.endsWith('.'+lh)))return JSON.stringify({ok:false,err:'domain'});"
             + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none'&&!e.disabled&&!e.readOnly;}"
             + "var pw=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis)[0];if(!pw)return JSON.stringify({ok:false,err:'nopw'});"
             + "var scope=pw.form||document;var ins=[].slice.call(scope.querySelectorAll('input')).filter(function(e){var t=(e.type||'').toLowerCase();return vis(e)&&(t==='text'||t==='email'||t==='tel'||t==='number'||t==='');});"
             + "var us=null;for(var i=0;i<ins.length;i++){if(ins[i].compareDocumentPosition(pw)&4)us=ins[i];}"
             + "var d=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;"
             + "function set(e,v){e.focus();d.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));try{e.dispatchEvent(new KeyboardEvent('keyup',{bubbles:true}));}catch(z){}}"
             + "var uf=false;if(us&&u){set(us,u);uf=true;}set(pw,p);"
             + "var btn=null;var rx=/^(로그인|로그인하기|로그인\\s*하기|sign\\s*in|log\\s*in|login)$/i;"
             + "var cands=[];if(pw.form)cands=[].slice.call(pw.form.querySelectorAll('button,input[type=submit],input[type=image],[role=button]'));"
             + "cands=cands.concat([].slice.call(document.querySelectorAll('button,input[type=submit],input[type=image],[role=button],a.btn_login')));"
             + "for(var i=0;i<cands.length&&!btn;i++){var e=cands[i];if(!vis(e))continue;var ty=(e.type||'').toLowerCase();var tx=String(e.innerText||e.value||e.getAttribute('aria-label')||'').replace(/\\s+/g,' ').trim();if(ty==='submit'){btn=e;break;}if(rx.test(tx))btn=e;}"
             + "if(!btn&&pw.form)btn=[].slice.call(pw.form.querySelectorAll('button,input[type=submit]')).filter(vis)[0]||null;"
             + "if(btn){try{btn.click();}catch(x){try{pw.form.submit();}catch(y){}}return JSON.stringify({ok:true,u:uf,p:true,submit:'click'});}"
             + "if(pw.form){try{if(pw.form.requestSubmit)pw.form.requestSubmit();else pw.form.submit();}catch(x){return JSON.stringify({ok:false,err:String(x)});}return JSON.stringify({ok:true,u:uf,p:true,submit:'form'});}"
             + "try{pw.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,key:'Enter',keyCode:13,which:13}));}catch(z){}"
             + "return JSON.stringify({ok:true,u:uf,p:true,submit:'enter'});"
             + "}catch(x){return JSON.stringify({ok:false,err:String(x)});}})("
             + JSONObject.quote(host) + "," + JSONObject.quote(user) + "," + JSONObject.quote(pass) + ")";
    }

    /** 시트가 닫혔을 때(완료/취소/뒤로가기 공통): WebView 를 숨김 컨테이너로 되돌리고 상태를 알린다(UI 스레드) */
    private void onSheetDismissed() {
        boolean toNative = webSwitchToNative;
        webSwitchToNative = false;
        String reason = closingReason == null ? "cancelled" : closingReason;
        closingReason = null;
        if (toNative) {   // 웹 시트 → 쏘쿨 간편 로그인 화면으로 전환 (취소 이벤트를 보내지 않는다)
            visible = false;
            sheet = null;
            ui.removeCallbacks(capPoll);
            clearCaptured();
            try { if (saveDlg != null) saveDlg.dismiss(); } catch (Throwable ignore) {}
            detachToHidden();
            titleTv = null; hostTv = null; guideTv = null;
            cancelBtn = null; doneBtn = null; backBtn = null; fwdBtn = null; reloadBtn = null; fillBtn = null; saveBtn = null; prog = null;
            sheetHost = null;
            closeUrl = ""; closeTitle = "";
            ui.post(new Runnable() { @Override public void run() { showNativeSheet(sheetReqTitle); } });
            return;
        }
        String url = closeUrl, title = closeTitle;
        closeUrl = ""; closeTitle = "";
        if (url == null || url.isEmpty()) {   // 취소·뒤로가기 때는 지금 주소를 잡아 둔다
            try { url = wv == null || wv.getUrl() == null ? "" : wv.getUrl(); title = pageTitle == null ? "" : pageTitle; } catch (Throwable ignore) {}
        }
        boolean wasVisible = visible;
        visible = false;
        sheet = null;
        ui.removeCallbacks(capPoll);
        if (!"done".equals(reason) && saveDlg != null) { try { saveDlg.dismiss(); } catch (Throwable ignore) {} }   // 취소로 끝나면 저장 확인창도 함께 닫는다
        detachToHidden();
        titleTv = null; hostTv = null; guideTv = null;
        cancelBtn = null; doneBtn = null; backBtn = null; fwdBtn = null; reloadBtn = null; fillBtn = null; saveBtn = null; prog = null;
        sheetHost = null;
        if (!wasVisible) return;
        if ("done".equals(reason)) {
            final String u = url, t = title;
            new Thread(new Runnable() { @Override public void run() { finishDoneFlow(u, t); } }).start();
        } else {
            clearCaptured();   // 취소로 끝나면 임시로 들고 있던 평문 비밀번호를 즉시 비운다
            try {
                JSONObject o = new JSONObject();
                o.put("event", "cancelled").put("host", VaultStore.normalizeHost(url))
                 .put("url", url == null ? "" : url).put("title", title == null ? "" : title);
                emitSheet(o);
            } catch (Exception ignore) {}
        }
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
    }

    private void emitShow(boolean updated) { emitShow(updated, false); }

    private void emitShow(boolean updated, boolean auth) {
        try {
            String url = "";
            try { url = wv == null || wv.getUrl() == null ? "" : wv.getUrl(); } catch (Throwable ignore) {}
            String host = VaultStore.normalizeHost(url);
            boolean https = url.startsWith("https://");
            String dt = headerTitle(host, pageTitle);
            String vh = host.isEmpty() ? "" : findVaultHost(host);
            boolean has = !vh.isEmpty();
            String su = "";
            if (has) { try { su = nullToEmpty(VaultStore.getUser(appCtx, vh)); } catch (Throwable ignore) {} }
            JSONObject o = new JSONObject();
            o.put("event", "show").put("host", host).put("url", url).put("title", dt).put("updated", updated)
             .put("hasLogin", has).put("savedUser", su).put("https", https).put("mode", "web").put("auth", auth);
            emitSheet(o);
        } catch (Throwable ignore) {}
    }

    /* ───── 자동 캡처(임시 메모리) + [완료] 후 저장 확인 ───── */
    private static final class Cap {
        boolean https, hasPw;
        String user = "", pass = "", href = "", host = "";
    }

    private Cap readPageCapture() {
        if (wv == null) return null;
        String raw = jsEval(CAPTURE_JS, 5000);
        if (raw == null) return null;
        try {
            JSONObject c = new JSONObject(raw);
            Cap x = new Cap();
            x.href = c.optString("href", "");
            String proto = c.optString("proto", "");
            x.https = x.href.startsWith("https://") || "https:".equals(proto);
            if (c.has("e")) { x.hasPw = false; return x; }
            x.hasPw = true;
            x.user = c.optString("u", "").trim();
            x.pass = c.optString("p", "");
            String h = c.optString("host", "");
            x.host = vaultHostFor(h.isEmpty() ? x.href : h);
            return x;
        } catch (Exception e) { return null; }
    }

    private void clearCaptured() { capHost = null; capUser = null; capPass = null; capHref = null; }

    private final Runnable capPoll = new Runnable() {
        @Override public void run() {
            if (destroyed || !visible || sheet == null) return;
            if (capBusy) { ui.postDelayed(this, 700); return; }
            capBusy = true;
            new Thread(new Runnable() { @Override public void run() {
                try { pollCaptureOnce(); } catch (Throwable ignore) {} finally {
                    capBusy = false;
                    if (!destroyed && visible && sheet != null) ui.postDelayed(capPoll, 700);
                }
            } }).start();
        }
    };

    /** 시트를 열어 둔 동안 주기적으로 입력칸 값을 네이티브로만 읽어 임시 보관하고,
     *  로그인 페이지를 벗어나면(비밀번호 칸이 사라지면) 저장 확인창을 띄운다. */
    private synchronized void pollCaptureOnce() {   // 백그라운드 스레드
        if (destroyed || !visible || sheet == null) return;
        Cap cur = readPageCapture();
        if (cur == null || !cur.https) return;
        if (cur.hasPw && cur.pass != null && !cur.pass.isEmpty()) {
            capHost = cur.host; capUser = cur.user; capPass = cur.pass; capHref = cur.href;
            return;
        }
        if (cur.hasPw) return;   // 아직 비밀번호를 입력하지 않음
        String ch = capHost, cu = capUser, cp = capPass, chref = capHref;
        if (cp == null || cp.isEmpty() || ch == null) return;
        if (cur.href == null || cur.href.isEmpty() || chref == null || cur.href.equals(chref)) return;   // 같은 화면
        if (looksLoginUrl(cur.href)) return;   // 2차인증·인증 페이지 등 로그인 흐름이 더 남아 있음
        clearCaptured();   // 임시값은 여기서 비운다(로컬에만 잠시 복사)
        if (!isDifferentFromVault(ch, cu, cp)) { cp = null; cu = null; return; }
        promptSave(ch, cu, cp, false);
        cp = null; cu = null;
    }

    private boolean isDifferentFromVault(String host, String user, String pass) {
        try {
            if (!VaultStore.has(appCtx, host)) return true;
            String oldU = VaultStore.getUser(appCtx, host);
            String oldP = VaultStore.getPassword(appCtx, host);
            boolean diff = !nullToEmpty(oldU).equals(nullToEmpty(user)) || oldP == null || !oldP.equals(pass);
            oldP = null;
            return diff;
        } catch (Throwable t) { return true; }
    }

    /** [완료] 흐름(백그라운드 스레드): 페이지 상태 확인 → done 이벤트 → 입력값이 새롭거나 바뀌었으면 저장 확인창 */
    private void finishDoneFlow(String url, String title) {
        String cp = null, cu = null;
        try {
            String pageUrl = url == null ? "" : url;
            String hostNorm = VaultStore.normalizeHost(pageUrl);
            Cap cur = readPageCapture();
            if (cur != null && cur.https && cur.hasPw && cur.pass != null && !cur.pass.isEmpty()) {
                capHost = cur.host; capUser = cur.user; capPass = cur.pass; capHref = cur.href;
            }
            boolean https = pageUrl.startsWith("https://");
            boolean stillPw = cur != null && cur.hasPw;
            boolean loggedHint = https && cur != null && !stillPw && !looksLoginUrl(pageUrl);
            String su = "";
            try { String vh = hostNorm.isEmpty() ? "" : findVaultHost(hostNorm); if (!vh.isEmpty()) su = nullToEmpty(VaultStore.getUser(appCtx, vh)); } catch (Throwable ignore) {}
            JSONObject o = new JSONObject();
            o.put("event", "done").put("host", hostNorm).put("url", pageUrl).put("title", title == null ? "" : title)
             .put("loggedHint", loggedHint).put("https", https).put("savedUser", su);
            emitSheet(o);

            String ch = capHost;
            cu = capUser;
            cp = capPass;
            clearCaptured();   // 시트가 닫혔으니 임시 평문은 바로 비운다(아래 확인창 클로저에만 잠시 둠)
            if (cp != null && !cp.isEmpty() && ch != null && !ch.isEmpty() && isDifferentFromVault(ch, cu, cp)) {
                promptSave(ch, cu, cp, false);
            }
        } catch (Throwable ignore) { clearCaptured(); }
        finally { cp = null; cu = null; }
    }

    /** 저장 확인창: "🔐 {host} 로그인 정보를 저장할까요?" — 계정 ID 와 •••••• 만 보여 준다 */
    private void promptSave(final String host, final String user, final String pass, final boolean force) {
        if (host == null || host.isEmpty() || pass == null || pass.isEmpty() || destroyed || act == null) return;
        onUi(new Runnable() { @Override public void run() {
            try {
                final Activity a = act;
                if (a == null || a.isFinishing() || destroyed) return;
                if (saveDlg != null && saveDlg.isShowing()) return;   // 이미 저장 확인창이 떠 있으면 하나만
                if (!force) {
                    String key = host + "\n" + nullToEmpty(user) + "\n" + pass.hashCode();
                    if (key.equals(lastPromptKey)) return;   // 같은 값으로 반복 확인창을 띄우지 않는다
                    lastPromptKey = key;
                }
                final String[] pv = { pass };
                final String us = nullToEmpty(user);
                final AlertDialog dlg = new AlertDialog.Builder(a)
                    .setTitle("🔐 " + host + " 로그인 정보를 저장할까요?")
                    .setMessage("계정: " + (us.isEmpty() ? "(없음)" : us) + "\n비밀번호: ••••••\n\n비밀번호는 이 폰 암호화 금고에만 저장되고 AI·서버로 보내지 않습니다.")
                    .setNegativeButton("저장 안 함", null)
                    .setPositiveButton("저장", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            String p = pv[0]; pv[0] = null;
                            boolean ok = VaultStore.saveChecked(appCtx, host, us, p == null ? "" : p);
                            p = null;
                            if (ok) toast("저장했어요 (다음부터 자동 채움)");
                            else toast("저장하지 못했어요");
                            emitSaved(host, us, ok);
                            refreshBar();
                        }
                    }).create();
                dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface di) { pv[0] = null; if (saveDlg == dlg) saveDlg = null; }
                });
                saveDlg = dlg;
                dlg.show();
                try { if (dlg.getWindow() != null) dlg.getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE); } catch (Throwable ignore) {}
            } catch (Throwable ignore) {}
        } }, 4000);
    }

    private void emitSaved(String host, String user, boolean ok) {
        try {
            JSONObject o = new JSONObject();
            o.put("event", "saved").put("host", nullToEmpty(host)).put("user", nullToEmpty(user)).put("ok", ok);
            emitSheet(o);
        } catch (Exception ignore) {}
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
            lastOpenedUrl = u;
            onUi(new Runnable() { @Override public void run() { if (ensure() && wv != null) wv.loadUrl(fu); } }, 5000);
            if (wv == null) return err("브라우저를 준비하지 못했어요");
            return new JSONObject().put("ok", true).put("url", fu).put("host", VaultStore.normalizeHost(fu)).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jShow(final String title, final String mode) {
        try {
            if (destroyed || act == null) return err("브라우저를 쓸 수 없어요");
            final boolean webMode = "web".equals(mode);
            onUi(new Runnable() { @Override public void run() {
                if (webMode) { webNotice = ""; showSheet(title); }
                else showNativeSheet(title);
            } }, 6000);
            if (!visible && !nativeVisible) {   // Dialog 를 못 띄운 경우에도 화면은 상태 카드([다시 열기])를 볼 수 있게
                if (webMode) emitShow(false); else emitNativeShow(false);
            }
            return jState();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jHide() {
        try {
            onUi(new Runnable() { @Override public void run() {
                if (nativeDlg != null && nativeDlg.isShowing()) {
                    if (nativeOutcome == null) nativeOutcome = "cancelled";
                    if (nPwEt != null) nPwEt.setText("");
                    try { nativeDlg.dismiss(); } catch (Throwable ignore) {}
                }
                if (sheet != null) { if (closingReason == null) closingReason = "cancelled"; hideSheet(); }
            } }, 4000);
            return new JSONObject().put("ok", true).put("visible", false).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jState() {
        try {
            final String[] b = new String[5];   // url, title, loading, visible(web), native
            onUi(new Runnable() { @Override public void run() {
                try {
                    if (wv != null) { b[0] = wv.getUrl(); b[1] = wv.getTitle(); }
                    b[2] = loading ? "1" : "";
                    b[3] = visible ? "1" : "";
                    b[4] = nativeVisible ? "1" : "";
                } catch (Throwable ignore) {}
            } }, 4000);
            String url = b[0] == null ? "" : b[0];
            if (url.isEmpty()) url = lastOpenedUrl == null ? "" : lastOpenedUrl;
            String host = VaultStore.normalizeHost(url);
            Activity a = act;
            boolean has = false;
            String su = "";
            if (a != null && !host.isEmpty()) {
                String vh = findVaultHost(host);
                has = !vh.isEmpty();
                if (has) su = VaultStore.getUser(a, vh);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true).put("url", url).put("title", b[1] == null ? (pageTitle == null ? "" : pageTitle) : b[1])
             .put("loading", "1".equals(b[2])).put("visible", "1".equals(b[3])).put("host", host)
             .put("mode", "1".equals(b[4]) ? "native" : ("1".equals(b[3]) ? "web" : ""))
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
            String pageHost = VaultStore.normalizeHost(url);
            String host = findVaultHost(pageHost);
            String liveHost = "";
            try { liveHost = Uri.parse(url).getHost(); } catch (Exception ignore) {}
            if (host.isEmpty() || liveHost == null || liveHost.isEmpty() || !liveHost.toLowerCase(Locale.ROOT).endsWith(host)) return err("주소를 확인할 수 없어요");
            // 금고 호스트 == 실제 WebView 주소의 호스트(또는 상위 도메인) 일 때만
            if (!VaultStore.has(act, host)) return new JSONObject().put("ok", false).put("host", pageHost).put("error", "저장된 로그인이 없어요. 로그인 화면에서 직접 입력한 뒤 [로그인 저장]을 눌러 주세요").toString();
            user = VaultStore.getUser(act, host);
            pass = VaultStore.getPassword(act, host);
            if (pass == null || pass.isEmpty()) { user = null; return err("저장된 비밀번호를 읽지 못했어요"); }
            String raw = jsEval(fillScript(host, user == null ? "" : user, pass), 10000);
            pass = null; user = null;   // 참조 해제
            if (raw == null) return err("로그인 칸을 찾지 못했어요");
            JSONObject r = new JSONObject(raw);
            if (!r.optBoolean("ok", false)) {
                String e = r.optString("err", "");
                if ("nopw".equals(e)) return new JSONObject().put("ok", false).put("host", pageHost).put("error", "이 화면에는 비밀번호 입력칸이 없어요").toString();
                if ("domain".equals(e)) return new JSONObject().put("ok", false).put("host", pageHost).put("error", "페이지 도메인이 달라 채우지 않았어요").toString();
                return new JSONObject().put("ok", false).put("host", pageHost).put("error", "입력칸에 넣지 못했어요").toString();
            }
            return new JSONObject().put("ok", true).put("host", pageHost).put("userFilled", r.optBoolean("u", false)).put("passFilled", r.optBoolean("p", false)).toString();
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
            String vh = findVaultHost(h);
            boolean has = !vh.isEmpty();
            JSONObject o = new JSONObject().put("ok", true).put("host", h).put("hasLogin", has)
                    .put("vaultHost", vh).put("user", has ? VaultStore.getUser(a, vh) : "").put("updatedAt", has ? VaultStore.updatedAt(a, vh) : 0L);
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
          + "var info={href:location.href,proto:location.protocol,host:location.hostname};"
          + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none';}"
          + "var pw=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis)[0];"
          + "if(!pw)return JSON.stringify({e:'nopw',href:info.href,proto:info.proto,host:info.host});"
          + "var scope=pw.form||document;var ins=[].slice.call(scope.querySelectorAll('input')).filter(function(e){var t=(e.type||'').toLowerCase();return vis(e)&&(t==='text'||t==='email'||t==='tel'||t==='number'||t==='');});"
          + "var u='';for(var i=0;i<ins.length;i++){if(ins[i].compareDocumentPosition(pw)&4)u=ins[i].value||'';}"
          + "return JSON.stringify({u:u,p:pw.value||'',href:info.href,proto:info.proto,host:info.host});"
          + "}catch(x){return JSON.stringify({e:String(x)});}})()";

    /** 시트의 [로그인 저장]: 사용자가 방금 입력한 아이디·비밀번호를 네이티브 콜백으로만 받아 확인 후 암호화 저장 */
    private void doSaveCurrentInputs() {
        new Thread(new Runnable() { @Override public void run() {
            try {
                if (destroyed || act == null) return;
                final String[] b = new String[1];
                onUi(new Runnable() { @Override public void run() { try { b[0] = wv == null ? null : wv.getUrl(); } catch (Throwable ignore) {} } }, 3000);
                String url = b[0];
                if (url == null || !url.startsWith("https://")) { toast("https 주소의 로그인 화면에서만 저장할 수 있어요"); return; }
                Cap cur = readPageCapture();
                if (cur == null || !cur.hasPw) { toast("화면에 비밀번호 입력칸이 없어요"); return; }
                if (cur.pass == null || cur.pass.isEmpty()) { toast("비밀번호 칸이 비어 있어요. 먼저 비밀번호를 입력해 주세요"); return; }
                String host = cur.host == null || cur.host.isEmpty() ? vaultHostFor(url) : cur.host;
                if (host.isEmpty()) { toast("주소를 확인할 수 없어요"); return; }
                String u = cur.user == null ? "" : cur.user;
                String p = cur.pass;
                cur.pass = ""; cur = null;
                promptSave(host, u, p, true);   // 수동 저장은 항상 확인창을 띄운다
                p = null;
            } catch (Throwable t) { toast("저장 준비 중 오류가 났어요"); }
        } }).start();
    }

    /** MainActivity.onDestroy() 에서 호출 — 시트·WebView·숨김 컨테이너 정리 */
    void destroy() {
        try {
            onUi(new Runnable() { @Override public void run() {
                destroyed = true;
                nativeJob++;
                ui.removeCallbacks(capPoll);
                clearCaptured();
                try { if (nativeDlg != null) { nativeDlg.setOnDismissListener(null); nativeDlg.dismiss(); } } catch (Throwable ignore) {}
                try { if (nPwEt != null) nPwEt.setText(""); } catch (Throwable ignore) {}
                nativeDlg = null; nativeVisible = false;
                nTitleTv = null; nHostTv = null; nBannerTv = null; nMsgTv = null;
                nIdEt = null; nPwEt = null; nSaveCb = null; nLoginBtn = null; nCancelBtn = null; nWebBtn = null; nTogglePwBtn = null; nSpin = null;
                try { if (sheet != null) { sheet.setOnDismissListener(null); sheet.dismiss(); } } catch (Throwable ignore) {}
                try { if (saveDlg != null) saveDlg.dismiss(); } catch (Throwable ignore) {}   // onDismiss 가 평문을 비운다
                sheet = null; saveDlg = null; visible = false;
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
                hidden = null; sheetHost = null; titleTv = null; hostTv = null; guideTv = null;
                cancelBtn = null; doneBtn = null; backBtn = null; fwdBtn = null; reloadBtn = null; fillBtn = null; saveBtn = null; prog = null;
                act = null;
            } }, 3000);
        } catch (Throwable ignore) {}
    }
}
