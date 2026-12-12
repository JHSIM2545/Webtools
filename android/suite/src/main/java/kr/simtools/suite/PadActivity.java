package kr.simtools.suite;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** SIM Control 화면(pad.html)을 WebView 로 띄우고, 입력을 블루투스 HID(마우스·키보드)로 내보낸다. */
public class PadActivity extends Activity {
    static final String URL = "https://jhsim2545.github.io/Webtools/pad.html?app=bt";
    static final String FALLBACK = "file:///android_asset/pad.html?app=bt";

    private WebView web;
    private HidController hid;
    private AppBridge appBridge;   // ⋯ 메뉴: 버전 정보·업데이트·권한
    private boolean fellBack = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.parseColor("#171a23"));
        getWindow().setNavigationBarColor(Color.parseColor("#0f1117"));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0f1117"));
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setBuiltInZoomControls(false);

        hid = new HidController(this, this::pushState);
        web.addJavascriptInterface(new Bridge(), "SimPadBT");
        appBridge = new AppBridge(this, web);
        web.addJavascriptInterface(appBridge, "SimApp");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String u = r.getUrl().toString();
                return !(u.startsWith("https://jhsim2545.github.io/") || u.startsWith("file:///android_asset/"));
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) fallback(v);
            }

            @Override
            public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse e) {
                if (r.isForMainFrame() && e.getStatusCode() >= 400) fallback(v);
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                pushState();
            }
        });

        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN}, 1);
            } else hid.start();
        } else hid.start();

        web.loadUrl(URL);
    }

    private void fallback(WebView v) {
        if (fellBack) return;
        fellBack = true;
        v.post(() -> v.loadUrl(FALLBACK));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 2) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) voiceStart();
            else jsCall("__voiceErr", "마이크 권한이 필요해요");
            return;
        }
        hid.start();
        pushState();
        if (code == AppBridge.REQ_APP && appBridge != null) appBridge.onPermResult(perms, res);
    }

    @Override
    public void onBackPressed() {
        // 팝업이 떠 있으면 팝업만 닫는다(ui-guard.js)
        try {
            web.evaluateJavascript("(function(){try{return window.__simPopupBack&&window.__simPopupBack()?1:0}catch(e){return 0}})()", v -> { if (!"1".equals(v)) leavePad(); });
        } catch (Exception e) { leavePad(); }
    }

    private void leavePad() {
        // 뒤로가기로 닫히지 않게 (차량 연결 유지) — 런처를 앞으로 가져오고 이 창은 아래에 살려 둔다
        Intent i = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT); startActivity(i); }
        else moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        voiceStop();
        hid.stop();
        if (appBridge != null) appBridge.destroy();
        web.destroy();
        super.onDestroy();
    }

    private static final int REQ_DISC = 7001;

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_DISC) {
            // 결과값 > 0 이면 허용된 시간(초), RESULT_CANCELED 이면 거부
            jsDisc(res == RESULT_CANCELED ? "denied" : "ok");
            pushState();
        }
    }

    private void jsDisc(String r) {
        if (web == null) return;
        web.post(() -> web.evaluateJavascript("window.__btDisc&&window.__btDisc('" + r.replace("'", "") + "')", null));
    }

    /** 상태가 바뀌면 화면(JS)에 알린다 */
    void pushState() {
        if (web == null) return;
        web.post(() -> web.evaluateJavascript("window.__btUpdate&&window.__btUpdate()", null));
    }

    // ───────────────── 음성 명령 ─────────────────
    private SpeechRecognizer sr;
    private boolean voiceReady = false, voiceReleased = false;

    /** 마이크 버튼에서 손을 뗐다: 말을 끝내고 결과를 받는다 */
    private void voiceEnd() {
        voiceReleased = true;
        if (sr != null && voiceReady) { try { sr.stopListening(); } catch (Exception e) { /* 무시 */ } }
    }

    private void jsCall(String fn, String arg) {
        final String q = org.json.JSONObject.quote(arg == null ? "" : arg);
        web.post(() -> web.evaluateJavascript("window." + fn + "&&window." + fn + "(" + q + ")", null));
    }

    private void voiceStart() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { jsCall("__voiceErr", "이 폰에는 음성 인식 서비스가 없어요 (Google 앱 설치/업데이트 필요)"); return; }
        voiceStop();
        voiceReady = false; voiceReleased = false;
        sr = SpeechRecognizer.createSpeechRecognizer(this);
        sr.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle b) {
                voiceReady = true; jsCall("__voiceState", "listening");
                if (voiceReleased) web.postDelayed(() -> { if (sr != null) try { sr.stopListening(); } catch (Exception e) { /* 무시 */ } }, 700);   // 준비되기 전에 뗀 경우
            }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float v) { }
            @Override public void onBufferReceived(byte[] b) { }
            @Override public void onEndOfSpeech() { jsCall("__voiceState", "processing"); }
            @Override public void onError(int e) { jsCall("__voiceErr", e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ? "못 알아들었어요" : "음성 인식 오류 (" + e + ")"); }
            @Override public void onPartialResults(Bundle b) { }
            @Override public void onEvent(int t, Bundle b) { }
            @Override public void onResults(Bundle b) {
                java.util.ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                org.json.JSONArray a = new org.json.JSONArray();
                if (r != null) for (String x : r) a.put(x);
                jsCall("__voice", a.toString());
            }
        });
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
        i.putExtra("android.speech.extra.SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS", 4000);
        i.putExtra("android.speech.extra.SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS", 4000);
        sr.startListening(i);
    }

    private void voiceStop() {
        if (sr != null) { try { sr.cancel(); sr.destroy(); } catch (Exception e) { /* 무시 */ } sr = null; }
    }

    /** JS → 네이티브 (pad.html 의 window.SimPadBT) */
    class Bridge {
        @JavascriptInterface public void voice() { runOnUiThread(PadActivity.this::voiceStart); }
        @JavascriptInterface public void voiceEnd() { runOnUiThread(PadActivity.this::voiceEnd); }
        @JavascriptInterface public void voiceCancel() { runOnUiThread(PadActivity.this::voiceStop); }
        /** 화면의 ‹ 버튼: 뒤로가기와 같게 런처로(연결은 유지) */
        @JavascriptInterface public void back() { runOnUiThread(new Runnable() { @Override public void run() { onBackPressed(); } }); }
        @JavascriptInterface public String state() { return hid.stateJson(); }
        @JavascriptInterface public void send(String ev, String json) { hid.handle(ev, json); }
        @JavascriptInterface public void connect(String addr) { hid.connect(addr); }
        @JavascriptInterface public void disconnect(String addr) { hid.disconnect(addr); }
        @JavascriptInterface public void scan() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN}, 1);
                    return;
                }
                if (Build.VERSION.SDK_INT < 31 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
                    return;
                }
                hid.scan();
            });
        }
        @JavascriptInterface public void stopScan() { hid.stopScan(); }
        /** 애플 TV·셋톱박스용: 폰을 BLE 키보드·리모컨으로 광고 */
        @JavascriptInterface public void bleStart() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 31 && (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED
                        || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)) {
                    requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN}, 1);
                    return;
                }
                hid.ble.start();
            });
        }
        @JavascriptInterface public void bleStop() { hid.ble.stop(); }
        @JavascriptInterface public void reregister() { hid.reRegister(); }
        @JavascriptInterface public void pair(String addr) { hid.pair(addr); }
        @JavascriptInterface public boolean unpair(String addr) { return hid.unpair(addr); }
        @JavascriptInterface public void discoverable() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN}, 1);
                    jsDisc("perm");
                    return;
                }
                try {
                    Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
                    i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
                    startActivityForResult(i, REQ_DISC);
                } catch (Exception e) {
                    jsDisc("fail:" + e.getClass().getSimpleName());
                }
            });
        }
        @JavascriptInterface public void btSettings() {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); } catch (Exception e) { /* 무시 */ }
            });
        }
    }
}
