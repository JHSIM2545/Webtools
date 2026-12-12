package kr.simtools.homebot;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 애플 TV·셋톱박스 리모컨: 폰을 BLE 리모컨으로 광고하고 버튼 신호를 보낸다 (화면의 window.SimTv). */
final class TvBridge {
    static final int REQ_BT = 93;

    private final Activity act;
    private final WebView web;
    private final BleHid ble;
    private final ExecutorService out = Executors.newSingleThreadExecutor();   // 전송 순서 보장
    private long lastTapEnd = 0;

    private static final Map<String, Integer> CONS = new HashMap<>();
    static {   // HID Consumer 사용 코드 (SIM Control 과 동일)
        CONS.put("up", 0x42); CONS.put("down", 0x43); CONS.put("left", 0x44); CONS.put("right", 0x45); CONS.put("ok", 0x41);
        CONS.put("volUp", 0xE9); CONS.put("volDown", 0xEA); CONS.put("mute", 0xE2); CONS.put("play", 0xCD);
        CONS.put("acHome", 0x223); CONS.put("acBack", 0x224); CONS.put("power", 0x30); CONS.put("menu", 0x40);
        CONS.put("ff", 0xB3); CONS.put("rew", 0xB4); CONS.put("search", 0x221);
    }

    TvBridge(Activity a, WebView w) {
        act = a; web = w;
        ble = new BleHid(a.getApplicationContext(), this::push, () -> { });
        if (prefs().getBoolean("want", false) && granted()) ble.start();     // 이전에 켜 두었으면 자동으로 다시 대기
    }

    private SharedPreferences prefs() { return act.getSharedPreferences("tv", Context.MODE_PRIVATE); }

    private boolean granted() {
        return Build.VERSION.SDK_INT < 31
                || (act.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && act.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED);
    }

    private void push() {
        web.post(() -> web.evaluateJavascript("window.__tvUpdate&&window.__tvUpdate()", null));
    }

    void onPermission() {
        if (granted() && prefs().getBoolean("want", false)) ble.start();
        push();
    }

    void destroy() {
        out.shutdownNow();
        try { ble.stop(); } catch (Exception e) { /* 무시 */ }
    }

    @JavascriptInterface
    public void start() {
        prefs().edit().putBoolean("want", true).apply();
        act.runOnUiThread(() -> {
            if (!granted()) {
                act.requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}, REQ_BT);
                return;
            }
            ble.start();
        });
    }

    @JavascriptInterface
    public void stop() {
        prefs().edit().putBoolean("want", false).apply();
        act.runOnUiThread(ble::stop);
    }

    @JavascriptInterface
    public String state() {
        JSONObject o = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            ble.fill(inner);
            o = inner.getJSONObject("ble");
            BluetoothManager m = (BluetoothManager) act.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            o.put("name", a == null || a.getName() == null ? "" : a.getName());
        } catch (Exception e) { /* 권한이 없으면 이름은 생략 */ }
        return o.toString();
    }

    @JavascriptInterface
    public void key(String name) {
        final Integer usage = CONS.get(name);
        if (usage == null) return;
        final long queued = System.currentTimeMillis();
        out.execute(() -> {
            if (System.currentTimeMillis() - queued > 2500) return;      // 밀린 낡은 입력은 버린다
            try { tap(usage); } catch (InterruptedException e) { /* 종료 중 */ }
        });
    }

    /** 여러 키를 순서대로 누른다 ("acHome,wait,right,ok"). wait = 화면 전환 대기. */
    @JavascriptInterface
    public void seq(String names) {
        if (names == null) return;
        final String[] list = names.split(",");
        if (list.length > 30) return;
        final long queued = System.currentTimeMillis();
        out.execute(() -> {
            if (System.currentTimeMillis() - queued > 8000) return;
            try {
                for (String n : list) {
                    if (!ble.ready()) return;                            // 중간에 끊기면 그만둔다
                    Integer usage = CONS.get(n);
                    if ("wait".equals(n)) Thread.sleep(700);
                    else if (usage != null) tap(usage);
                }
            } catch (InterruptedException e) { /* 종료 중 */ }
        });
    }

    private void tap(int usage) throws InterruptedException {
        long gap = 420 - (System.currentTimeMillis() - lastTapEnd);   // 애플 TV 가 연속 입력을 무시하는 것을 방지
        if (gap > 0) Thread.sleep(gap);
        ble.send(3, new byte[]{(byte) (usage & 0xFF), (byte) (usage >> 8)});
        Thread.sleep(90);
        ble.send(3, new byte[]{0, 0});
        Thread.sleep(40);
        ble.send(3, new byte[]{0, 0});                                // 뗌 신호 한 번 더 (유실 대비)
        lastTapEnd = System.currentTimeMillis();
    }
}
