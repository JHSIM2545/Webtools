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
import android.graphics.drawable.GradientDrawable;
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
import android.widget.ProgressBar;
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

    private void showSheet(String title) {   // UI 스레드에서만
        if (destroyed || act == null || act.isFinishing()) return;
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

            /* 3) 컴팩트 안내 배너 */
            guideTv = new TextView(a);
            guideTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            guideTv.setTextColor(Color.parseColor("#334155"));
            guideTv.setBackgroundColor(Color.parseColor("#EEF6FF"));
            guideTv.setPadding((int) (12 * dp), (int) (7 * dp), (int) (12 * dp), (int) (7 * dp));
            guideTv.setText(GUIDE_BASE);
            root.addView(guideTv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
            emitShow(false);
            ui.removeCallbacks(capPoll);
            ui.postDelayed(capPoll, 600);
        } catch (Throwable ignore) {}
    }

    /** 시트가 닫혔을 때(완료/취소/뒤로가기 공통): WebView 를 숨김 컨테이너로 되돌리고 상태를 알린다(UI 스레드) */
    private void onSheetDismissed() {
        String reason = closingReason == null ? "cancelled" : closingReason;
        closingReason = null;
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

    private void emitShow(boolean updated) {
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
             .put("hasLogin", has).put("savedUser", su).put("https", https);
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
            onUi(new Runnable() { @Override public void run() { if (ensure() && wv != null) wv.loadUrl(fu); } }, 5000);
            if (wv == null) return err("브라우저를 준비하지 못했어요");
            return new JSONObject().put("ok", true).put("url", fu).put("host", VaultStore.normalizeHost(fu)).toString();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jShow(final String title) {
        try {
            if (destroyed || act == null) return err("브라우저를 쓸 수 없어요");
            onUi(new Runnable() { @Override public void run() { showSheet(title); } }, 6000);
            if (!visible) emitShow(false);   // Dialog 를 못 띄운 경우에도 화면은 상태 카드([다시 열기])를 볼 수 있게
            return jState();
        } catch (Throwable t) { return err(msg(t)); }
    }

    private String jHide() {
        try {
            onUi(new Runnable() { @Override public void run() {
                if (sheet != null) { if (closingReason == null) closingReason = "cancelled"; hideSheet(); }
            } }, 4000);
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
                String vh = findVaultHost(host);
                has = !vh.isEmpty();
                if (has) su = VaultStore.getUser(a, vh);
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
                ui.removeCallbacks(capPoll);
                clearCaptured();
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
