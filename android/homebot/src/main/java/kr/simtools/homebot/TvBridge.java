package kr.simtools.homebot;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.List;

/** 애플 TV·셋톱박스 리모컨의 화면 창구 (window.SimTv). 실제 동작은 {@link TvCore} 에 맡긴다. */
final class TvBridge {
    static final int REQ_BT = 93;

    private final Activity act;
    private final WebView web;
    private final TvCore core;
    private final Runnable push;
    private volatile boolean asked = false;     // 화면에서 요청한 권한의 결과를 알려 줄지

    TvBridge(Activity a, WebView w) {
        act = a; web = w;
        core = TvCore.get(a);
        push = () -> web.post(() -> web.evaluateJavascript("window.__tvUpdate&&window.__tvUpdate()", null));
        core.attach(push);
        core.begin();                           // 켜자마자 자동으로 등록·광고
    }

    void onPermission() {
        if (asked) {
            asked = false;
            final boolean ok = TvCore.granted(act);
            web.post(() -> web.evaluateJavascript("window.__tvPerm&&window.__tvPerm(" + ok + ")", null));
        }
        core.begin();
        push.run();
    }

    /** 화면만 닫힘: 서비스가 살아 있으면 연결 유지 */
    void destroy() {
        core.detach(push);
        try { core.onActivityGone(); } catch (Exception e) { /* 무시 */ }
    }

    /** "⏻ 앱 종료": 서비스까지 멈춤 */
    void quit() {
        core.detach(push);
        core.halt();
    }

    @JavascriptInterface
    public void start() {
        act.runOnUiThread(() -> {
            if (!TvCore.granted(act)) {
                asked = true;
                List<String> need = TvCore.missingPerms(act);
                core.userStart();
                act.requestPermissions(need.toArray(new String[0]), REQ_BT);
                return;
            }
            core.userStart();
        });
    }

    @JavascriptInterface
    public void stop() { core.userStop(); }

    @JavascriptInterface
    public String state() {
        String s = core.state();
        try {
            JSONObject o = new JSONObject(s);
            PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
            o.put("batt", pm != null && pm.isIgnoringBatteryOptimizations(act.getPackageName()));
            return o.toString();
        } catch (Exception e) { return s; }
    }

    /** 배터리 최적화 제외 요청 창 */
    @JavascriptInterface
    public void battery() {
        act.runOnUiThread(() -> {
            try {
                act.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + act.getPackageName())));
            } catch (Exception e) {
                try { act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception x) { /* 무시 */ }
            }
        });
    }

    @JavascriptInterface
    public void key(String name) { core.key(name); }

    @JavascriptInterface
    public void seq(String names) { core.seq(names); }
}
