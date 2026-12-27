package kr.simtools.koreanseries;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

/**
 * 야구게임(Korean Series 2026) 전용 앱.
 * 화면은 GitHub Pages 의 korean_series_2026.html 을 온라인으로 열고,
 * 인터넷이 없거나 페이지를 못 받으면 앱 안에 넣어 둔 사본으로 넘어간다.
 */
public class MainActivity extends Activity {
    private static final String HOST = "https://jhsim2545.github.io/";
    private static final String ONLINE = HOST + "Webtools/korean_series_2026.html?app=apk";
    private static final String LOCAL = "file:///android_asset/korean_series_2026.html?app=apk";

    private WebView web;
    private FrameLayout root;
    private static final int PICK = 71;
    private ValueCallback<Uri[]> picking;            // 사진·음악 파일 고르기 결과를 돌려줄 곳
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCb;
    private boolean usedLocal = false;
    private SharedPreferences pref;
    private boolean safe = false;                    // 지난번에 게임 중 꺼졌으면 그래픽을 한 단계 낮춰 시작
    private static long lastGone = 0;
    private Vibrator vibrator;

    /** 게임 페이지에서 부르는 진동. pattern 은 "진동,쉼,진동…"(ms), strength 는 1~255. */
    public class Haptic {
        @JavascriptInterface
        public void vibrate(String pattern, int strength) {
            try {
                if (vibrator == null || !vibrator.hasVibrator()) return;
                String[] p = pattern.split(",");
                if (p.length > 9) return;
                long[] t = new long[p.length + 1];          // 안드로이드 파형은 [쉼, 진동, 쉼, 진동…]
                int[] a = new int[p.length + 1];
                for (int i = 0; i < p.length; i++) {
                    t[i + 1] = Math.max(0, Math.min(600, Long.parseLong(p[i].trim())));
                    a[i + 1] = i % 2 == 0 ? Math.max(1, Math.min(255, strength)) : 0;
                }
                VibrationEffect fx = VibrationEffect.createWaveform(t, a, -1);
                vibrator.vibrate(fx, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build());
            } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);   // 관전 중 화면이 꺼지지 않게
        catchCrash();

        pref = getSharedPreferences("run", MODE_PRIVATE);
        safe = pref.getBoolean("playing", false) || getIntent().getBooleanExtra("safe", false);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        goImmersive();   // 반드시 setContentView 뒤에: 화면이 만들어지기 전에 부르면 안드로이드 11 이상에서 앱이 꺼짐

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setLongClickable(false);
        web.setHapticFeedbackEnabled(false);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        web.addJavascriptInterface(new Haptic(), "KSHaptic");   // 게임의 햅틱: 진동 모터를 직접 울림
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);   // 들어가자마자 소리·영상이 나오게
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(true);         // 앱 내장 사본(localStorage 포함)이 동작하도록
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setSaveFormData(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String url = u.toString();
                if (url.startsWith(HOST) || url.startsWith("file:///android_asset/")) return false;
                openOutside(url);
                return true;
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame() && !usedLocal) {      // 인터넷이 안 되면 앱에 들어 있는 게임으로
                    usedLocal = true;
                    Toast.makeText(MainActivity.this, "오프라인 · 앱에 들어 있는 게임으로 시작합니다", Toast.LENGTH_SHORT).show();
                    v.loadUrl(url(LOCAL));
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                // 게임이 무거워 렌더러가 죽으면 앱이 같이 죽지 않게 화면만 다시 만든다.
                final long now = System.currentTimeMillis();
                final boolean again = now - lastGone < 60000;       // 1분 안에 또 죽으면 되풀이하지 않고 알림
                lastGone = now;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        getIntent().putExtra("safe", true);
                        if (!again) { recreate(); return; }
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("Korean Series")
                                .setMessage("그래픽 메모리가 부족해 게임이 멈췄습니다.\n다른 앱을 닫고 다시 열어 주세요.")
                                .setCancelable(false)
                                .setPositiveButton("다시 열기", new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface dd, int w) { recreate(); }
                                })
                                .setNegativeButton("끝내기", new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface dd, int w) { finish(); }
                                })
                                .show();
                    }
                });
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (picking != null) picking.onReceiveValue(null);
                picking = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    String t = "*/*";
                    String[] a = p.getAcceptTypes();
                    if (a != null && a.length > 0 && a[0] != null && a[0].contains("/")) t = a[0];   // image/* 또는 audio/*
                    i.setType(t);
                    startActivityForResult(Intent.createChooser(i, "파일 고르기"), PICK);
                    return true;
                } catch (Exception e) {
                    picking = null;
                    Toast.makeText(MainActivity.this, "파일을 고를 수 있는 앱이 없습니다", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback cb) {
                if (fullscreenView != null) { cb.onCustomViewHidden(); return; }
                fullscreenView = view;
                fullscreenCb = cb;
                root.addView(view, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                web.setVisibility(View.GONE);
                goImmersive();
            }

            @Override
            public void onHideCustomView() {
                if (fullscreenView == null) return;
                root.removeView(fullscreenView);
                fullscreenView = null;
                web.setVisibility(View.VISIBLE);
                if (fullscreenCb != null) { fullscreenCb.onCustomViewHidden(); fullscreenCb = null; }
            }
        });

        if (isOnline()) {
            web.loadUrl(url(ONLINE));
        } else {
            usedLocal = true;
            Toast.makeText(this, "오프라인 · 앱에 들어 있는 게임으로 시작합니다", Toast.LENGTH_SHORT).show();
            web.loadUrl(url(LOCAL));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || picking == null) return;
        picking.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));   // 취소하면 null
        picking = null;
    }

    private String url(String base) { return safe ? base + "&safe=1" : base; }

    /** 앱이 비정상 종료되면 오류 내용을 남겨 두었다가 다음에 켤 때 보여 준다. */
    private void catchCrash() {
        final SharedPreferences p = getSharedPreferences("crash", MODE_PRIVATE);
        final String last = p.getString("log", null);
        if (last != null) {
            p.edit().remove("log").apply();
            getWindow().getDecorView().post(new Runnable() {
                @Override public void run() {
                    if (isFinishing()) return;
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("지난번 오류 내용")
                            .setMessage(last)
                            .setPositiveButton("닫기", null)
                            .show();
                }
            });
        }
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    String m = android.util.Log.getStackTraceString(e);
                    p.edit().putString("log", m.substring(0, Math.min(1200, m.length()))).commit();
                } catch (Throwable ignored) { }
                if (old != null) old.uncaughtException(t, e);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
        pref.edit().putBoolean("playing", true).apply();
    }

    @Override
    protected void onPause() {
        pref.edit().putBoolean("playing", false).commit();   // 정상적으로 나감
        if (web != null) web.onPause();
        if (vibrator != null) vibrator.cancel();
        super.onPause();
    }

    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
                return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            }
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return true;   // 판단이 안 되면 온라인을 먼저 시도한다
        }
    }

    private void openOutside(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "열 수 있는 앱이 없습니다", Toast.LENGTH_SHORT).show();
        }
    }

    private void goImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController c = getWindow().getDecorView().getWindowInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) goImmersive();
    }

    /** 뒤로가기: 게임 안에서 돌아갈 화면이 있으면 그쪽으로, 첫 화면이면 두 번 눌러 끝내기. */
    @Override
    public void onBackPressed() {
        if (fullscreenView != null) {           // 영상 전체화면이면 먼저 닫는다
            if (fullscreenCb != null) { fullscreenCb.onCustomViewHidden(); fullscreenCb = null; }
            root.removeView(fullscreenView);
            fullscreenView = null;
            web.setVisibility(View.VISIBLE);
            return;
        }
        if (web.canGoBack()) {
            web.goBack();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Korean Series")
                .setMessage("게임을 끝낼까요?")
                .setPositiveButton("끝내기", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { finish(); }
                })
                .setNegativeButton("계속", null)
                .show();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
