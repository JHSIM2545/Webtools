package kr.simtools.homebot;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * TV 리모컨의 프로세스 싱글턴: BleHid 를 소유하고 전송·재광고·마지막 연결 기록을 맡는다.
 * 화면(Activity)이 죽어도 {@link TvKeepAliveService} 가 살아 있는 한 그대로 유지된다.
 *
 * 제약: BLE HID 에서 폰은 peripheral 이라 TV 로 connect 를 걸 수 없다. "자동 연결"은 광고를 계속 유지하고
 * 끊기면 곧바로 다시 광고해, 이미 페어링한 TV 가 다시 찾아오게 하는 것이다.
 */
final class TvCore {
    private static TvCore inst;

    static synchronized TvCore get(Context c) {
        if (inst == null) inst = new TvCore(c.getApplicationContext());
        return inst;
    }

    /** 끊긴 뒤 다시 광고하는 간격(ms). 마지막 값이 최대 간격, 연결되면 처음으로 */
    private static final long[] BACKOFF = {500, 1000, 2000, 4000, 8000, 15000, 30000};

    private static final Map<String, Integer> CONS = new HashMap<>();
    static {   // HID Consumer 사용 코드 (SIM Control 과 동일)
        CONS.put("up", 0x42); CONS.put("down", 0x43); CONS.put("left", 0x44); CONS.put("right", 0x45); CONS.put("ok", 0x41);
        CONS.put("volUp", 0xE9); CONS.put("volDown", 0xEA); CONS.put("mute", 0xE2); CONS.put("play", 0xCD);
        CONS.put("acHome", 0x223); CONS.put("acBack", 0x224); CONS.put("power", 0x30); CONS.put("menu", 0x40);
        CONS.put("ff", 0xB3); CONS.put("rew", 0xB4); CONS.put("search", 0x221);
    }

    private final Context ctx;
    private final BleHid ble;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService out = Executors.newSingleThreadExecutor();   // 전송 순서 보장
    private volatile Runnable ui;          // 화면 갱신 (화면이 없으면 null)
    private long lastTapEnd = 0;
    private int tries = 0;
    private int stuck = 0;

    private TvCore(Context c) {
        ctx = c;
        ble = new BleHid(c, this::changed, this::onDisconnected, this::remember);
    }

    private SharedPreferences prefs() { return ctx.getSharedPreferences("tv", Context.MODE_PRIVATE); }

    /** 사용자가 "끄기"를 누른 적이 없으면 켜진 것으로 본다 */
    boolean want() { return prefs().getBoolean("want", true); }

    static boolean granted(Context c) {
        return Build.VERSION.SDK_INT < 31
                || (c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED);
    }

    /** 아직 받지 못한 권한 (블루투스 12+, 알림 13+) */
    static List<String> missingPerms(Context c) {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            for (String p : new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE})
                if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        return need;
    }

    void attach(Runnable r) { ui = r; }

    void detach(Runnable r) { if (ui == r) ui = null; }

    private void changed() {
        if (ble.ready()) tries = 0;
        Runnable r = ui;
        if (r != null) r.run();
    }

    // ───────────────── 시작·중지 ─────────────────
    /** 켜져 있어야 하고 권한이 있으면 서비스를 띄운다. 서비스를 못 띄워도 광고는 시작한다. */
    void begin() {
        if (!want() || !granted(ctx)) { changed(); return; }
        TvKeepAliveService.stopping = false;
        try {
            ctx.startForegroundService(new Intent(ctx, TvKeepAliveService.class));
        } catch (Exception e) {
            ble.start();
        }
    }

    void userStart() {
        prefs().edit().putBoolean("want", true).apply();
        h.post(() -> {
            tries = 0;
            if (!ble.ready() && !ble.advertising()) ble.reset();     // 멈춰 있던 상태는 처음부터 다시
            begin();
        });
    }

    void userStop() {
        prefs().edit().putBoolean("want", false).apply();
        h.post(this::halt);
    }

    /** 광고·연결·서비스를 모두 멈춘다 (want 값은 건드리지 않음 — "앱 종료"는 다음 실행에서 다시 자동 시작) */
    void halt() {
        h.removeCallbacks(retry);
        TvKeepAliveService.stopping = true;
        TvKeepAliveService.cancelRestart(ctx);
        try { ctx.stopService(new Intent(ctx, TvKeepAliveService.class)); } catch (Exception e) { /* 무시 */ }
        ble.stop();
    }

    /** 화면이 닫힐 때: 서비스가 살아 있으면 연결을 그대로 둔다 */
    void onActivityGone() {
        if (!TvKeepAliveService.alive) ble.stop();
    }

    // ───────────────── 끊김 복구 ─────────────────
    private void onDisconnected() {
        h.post(() -> { tries = 0; schedule(); });
    }

    private void schedule() {
        h.removeCallbacks(retry);
        h.postDelayed(retry, BACKOFF[Math.min(tries, BACKOFF.length - 1)]);
    }

    private final Runnable retry = new Runnable() {
        @Override public void run() {
            if (!want() || !granted(ctx) || ble.ready() || ble.advertising()) return;
            ble.start();
            tries++;
            schedule();          // 광고가 시작됐는지 다음 차례에 확인
        }
    };

    /** 서비스가 시작 명령을 받을 때: 연결 전이면 광고 시작 */
    void watchStart() {
        if (granted(ctx) && !ble.ready() && !ble.advertising()) ble.start();
    }

    /** 서비스가 25초마다 부른다: 켜져 있어야 하는데 연결도 광고도 없으면 다시 광고 */
    void watchdog() {
        if (!want() || !granted(ctx) || ble.ready() || ble.advertising()) { stuck = 0; return; }
        if (++stuck >= 2 || !ble.lastError().isEmpty()) { ble.reset(); stuck = 0; }    // 서비스 등록이 걸렸거나 오류면 처음부터
        ble.start();
    }

    void onAdapter(int state) {
        if (state == BluetoothAdapter.STATE_ON) {
            h.removeCallbacks(retry);
            tries = 0;
            ble.reset();
            if (want() && granted(ctx)) { ble.start(); schedule(); }
        } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
            h.removeCallbacks(retry);
            ble.reset("폰 블루투스가 꺼져 있음");
        }
    }

    // ───────────────── 마지막 연결 기록 ─────────────────
    private void remember(BluetoothDevice d, boolean hidHost) {
        try {
            SharedPreferences p = prefs();
            String addr = d.getAddress(), saved = p.getString("lastAddr", "");
            // 알림을 켠 기기(리모컨 호스트)이거나, 기록해 둔 기기 / 첫 기록인 페어링 기기만 남긴다
            if (!hidHost && !addr.equals(saved) && !(saved.isEmpty() && d.getBondState() == BluetoothDevice.BOND_BONDED)) return;
            String name = null;
            try { name = d.getName(); } catch (SecurityException e) { /* 이름 생략 */ }
            if (name == null && addr.equals(saved)) name = p.getString("lastName", "");
            p.edit().putString("lastAddr", addr).putString("lastName", name == null ? "" : name)
                    .putLong("lastAt", System.currentTimeMillis()).apply();
        } catch (Exception e) { /* 무시 */ }
    }

    // ───────────────── 화면에 주는 상태 ─────────────────
    String state() {
        JSONObject o = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            ble.fill(inner);
            o = inner.getJSONObject("ble");
            o.put("want", want());
            o.put("perm", granted(ctx));
            SharedPreferences p = prefs();
            long at = p.getLong("lastAt", 0);
            if (at > 0) {
                JSONObject last = new JSONObject();
                last.put("name", p.getString("lastName", ""));
                last.put("addr", p.getString("lastAddr", ""));
                last.put("at", at);
                o.put("last", last);
            }
            BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            o.put("name", a == null || a.getName() == null ? "" : a.getName());
        } catch (Exception e) { /* 권한이 없으면 이름은 생략 */ }
        return o.toString();
    }

    // ───────────────── 키 전송 ─────────────────
    void key(String name) {
        final Integer usage = CONS.get(name);
        if (usage == null) return;
        final long queued = System.currentTimeMillis();
        out.execute(() -> {
            if (System.currentTimeMillis() - queued > 2500) return;      // 밀린 낡은 입력은 버린다
            try { tap(usage); } catch (InterruptedException e) { /* 종료 중 */ }
        });
    }

    /** 여러 키를 순서대로 누른다 ("acHome,wait,right,ok"). wait = 화면 전환 대기. */
    void seq(String names) {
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
