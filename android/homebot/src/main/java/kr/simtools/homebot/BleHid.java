package kr.simtools.homebot;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 폰을 "저전력(BLE) 블루투스 키보드·리모컨"(HID over GATT)으로 보이게 한다.
 * 애플 TV 같은 셋톱박스는 클래식 블루투스의 기기 종류로 폰을 걸러내지만,
 * BLE HID 는 광고 신호에 HID 서비스(0x1812)가 들어 있어 액세서리로 인식될 수 있다.
 * 리포트 구성은 HidController 와 같다 (1 = 키보드 8바이트, 2 = 마우스 5바이트, 3 = 미디어 2바이트).
 */
class BleHid {
    private final Context ctx;
    private final HidController.Listener listener;
    private final Runnable onDisconnected;
    private final Peer peer;

    /** 연결된 상대를 알려 준다. hidHost = 리포트 알림을 켠 기기(리모컨으로 쓰는 쪽) */
    interface Peer { void seen(BluetoothDevice d, boolean hidHost); }

    private BluetoothAdapter adapter;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private volatile BluetoothDevice host;
    private volatile boolean advertising = false, wanted = false, svcReady = false;
    private volatile String err = "", step = "";
    private boolean triedNoName = false;

    private final BluetoothGattCharacteristic[] in = new BluetoothGattCharacteristic[4];   // 1~3 입력 리포트
    private final Set<String> subs = java.util.Collections.synchronizedSet(new HashSet<String>());                                     // 알림을 켠 "기기|리포트"
    private final Map<BluetoothGattCharacteristic, byte[]> vals = new java.util.concurrent.ConcurrentHashMap<>();
    private final ArrayDeque<BluetoothGattService> pending = new ArrayDeque<>();
    private final Semaphore notifySlot = new Semaphore(1);

    BleHid(Context c, HidController.Listener l, Runnable onDisconnected, Peer peer) {
        ctx = c; listener = l; this.onDisconnected = onDisconnected; this.peer = peer;
    }

    static UUID u(int s16) { return UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", s16)); }
    private static final UUID CCCD = u(0x2902), REPREF = u(0x2908);

    // ───────────────── 시작·중지 ─────────────────
    synchronized void start() {
        wanted = true; err = ""; step = "시작";
        try {
            BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = m == null ? null : m.getAdapter();
            if (adapter == null || !adapter.isEnabled()) { err = "폰 블루투스가 꺼져 있음"; changed(); return; }
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) { err = "이 폰은 BLE 광고를 지원하지 않음"; changed(); return; }
            if (server == null) {
                server = m.openGattServer(ctx, cb);
                if (server == null) { err = "GATT 서버를 열지 못함"; changed(); return; }
                svcReady = false;
                buildServices();
                addNext();
            } else if (svcReady) {
                startAdv();
            }
        } catch (SecurityException e) {
            err = "권한 없음 (근처 기기)";
        } catch (Exception e) {
            err = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        changed();
    }

    synchronized void stop() {
        wanted = false;
        close();
        changed();
    }

    /** GATT 서버·광고를 닫는다. 다음 start() 가 처음부터 다시 만든다. */
    synchronized void reset() { reset(""); }

    synchronized void reset(String why) {
        close();
        err = why; step = "연결 끊김";
        changed();
    }

    private void close() {
        try { if (advertiser != null && advertising) advertiser.stopAdvertising(advCb); } catch (Exception e) { /* 무시 */ }
        advertising = false;
        try { if (server != null) { server.close(); } } catch (Exception e) { /* 무시 */ }
        server = null; host = null; svcReady = false; subs.clear(); pending.clear();
    }

    boolean ready() { return host != null && server != null; }

    boolean advertising() { return advertising; }

    String lastError() { return err; }

    private static boolean bonded(BluetoothDevice d) {
        try { return d.getBondState() == BluetoothDevice.BOND_BONDED; } catch (SecurityException e) { return false; }
    }

    String hostName() {
        BluetoothDevice h = host;
        if (h == null) return "";
        try { String n = h.getName(); return n == null ? h.getAddress() : n; } catch (SecurityException e) { return h.getAddress(); }
    }

    void fill(JSONObject o) {
        try {
            JSONObject b = new JSONObject();
            b.put("adv", advertising);
            b.put("want", wanted);
            b.put("conn", host != null);
            b.put("host", hostName());
            b.put("svc", svcReady);
            b.put("err", err);
            b.put("step", step);
            o.put("ble", b);
        } catch (Exception e) { /* 무시 */ }
    }

    private void changed() { try { listener.onChange(); } catch (Exception e) { /* 무시 */ } }

    // ───────────────── GATT 서비스 구성 ─────────────────
    private static BluetoothGattCharacteristic ch(int uuid, int props, int perms) {
        return new BluetoothGattCharacteristic(u(uuid), props, perms);
    }

    private void buildServices() {
        pending.clear();

        // Device Information (0x180A)
        BluetoothGattService dis = new BluetoothGattService(u(0x180A), BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic man = ch(0x2A29, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
        vals.put(man, "SIM Tools".getBytes());
        BluetoothGattCharacteristic pnp = ch(0x2A50, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
        vals.put(pnp, new byte[]{0x02, (byte) 0x09, (byte) 0x12, 0x01, 0x00, 0x00, 0x01});   // USB-IF 출처, 시험용 벤더, 제품 1, 버전 0x0100(리틀엔디언 순서)
        dis.addCharacteristic(man); dis.addCharacteristic(pnp);
        pending.add(dis);

        // Battery (0x180F) — 일부 호스트가 요구
        BluetoothGattService bat = new BluetoothGattService(u(0x180F), BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic lvl = ch(0x2A19, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
        vals.put(lvl, new byte[]{100});
        bat.addCharacteristic(lvl);
        pending.add(bat);

        // HID (0x1812)
        BluetoothGattService hid = new BluetoothGattService(u(0x1812), BluetoothGattService.SERVICE_TYPE_PRIMARY);
        int R = BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED, W = BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED;

        BluetoothGattCharacteristic info = ch(0x2A4A, BluetoothGattCharacteristic.PROPERTY_READ, R);
        vals.put(info, new byte[]{0x11, 0x01, 0x00, 0x02});                  // HID 1.11, 국가 없음, 일반 연결 가능
        hid.addCharacteristic(info);

        BluetoothGattCharacteristic map = ch(0x2A4B, BluetoothGattCharacteristic.PROPERTY_READ, R);
        byte[] d = new byte[HidController.DESC.length];
        for (int i = 0; i < d.length; i++) d[i] = (byte) HidController.DESC[i];
        vals.put(map, d);
        hid.addCharacteristic(map);

        BluetoothGattCharacteristic ctl = ch(0x2A4C, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, W);
        hid.addCharacteristic(ctl);

        BluetoothGattCharacteristic mode = ch(0x2A4E, BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, R | W);
        vals.put(mode, new byte[]{1});                                       // 리포트 모드
        hid.addCharacteristic(mode);

        for (int id = 1; id <= 3; id++) {
            BluetoothGattCharacteristic r = ch(0x2A4D, BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_NOTIFY, R);
            BluetoothGattDescriptor ref = new BluetoothGattDescriptor(REPREF, BluetoothGattDescriptor.PERMISSION_READ);
            ref.setValue(new byte[]{(byte) id, 1});                          // 입력 리포트
            r.addDescriptor(ref);
            r.addDescriptor(new BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED | BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED));
            vals.put(r, new byte[id == 1 ? 8 : id == 2 ? 5 : 2]);
            in[id] = r;
            hid.addCharacteristic(r);
        }
        // 키보드 LED 출력 리포트
        BluetoothGattCharacteristic out = ch(0x2A4D, BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, R | W);
        BluetoothGattDescriptor oref = new BluetoothGattDescriptor(REPREF, BluetoothGattDescriptor.PERMISSION_READ);
        oref.setValue(new byte[]{1, 2});
        out.addDescriptor(oref);
        vals.put(out, new byte[]{0});
        hid.addCharacteristic(out);

        pending.add(hid);
    }

    private synchronized void addNext() {
        BluetoothGattService s = pending.poll();
        if (s == null) { svcReady = true; step = "서비스 준비됨"; startAdv(); changed(); return; }
        step = "서비스 추가 " + Integer.toHexString((int) ((s.getUuid().getMostSignificantBits() >>> 32) & 0xFFFF));
        try {
            if (!server.addService(s)) { err = "서비스 추가가 거부됨 (" + step + ")"; changed(); }
        } catch (Exception e) { err = e.getClass().getSimpleName() + " (" + step + ")"; changed(); }
    }

    // ───────────────── 광고 ─────────────────
    private void startAdv() {
        if (!wanted || advertiser == null || advertising || host != null) return;
        try {
            AdvertiseSettings s = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(true).setTimeout(0).build();
            AdvertiseData data = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addServiceUuid(new ParcelUuid(u(0x1812))).build();
            AdvertiseData scanRsp = new AdvertiseData.Builder()
                    .setIncludeDeviceName(!triedNoName).setIncludeTxPowerLevel(false).build();
            advertiser.startAdvertising(s, data, scanRsp, advCb);
            step = "광고 시작 요청";
        } catch (SecurityException e) {
            err = "권한 없음 (근처 기기)";
        } catch (Exception e) {
            err = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    private final AdvertiseCallback advCb = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings s) { advertising = true; err = ""; step = "광고 중"; changed(); }
        @Override public void onStartFailure(int code) {
            advertising = false;
            if (code == ADVERTISE_FAILED_DATA_TOO_LARGE && !triedNoName) { triedNoName = true; startAdv(); return; }
            err = code == ADVERTISE_FAILED_ALREADY_STARTED ? "" : "광고 시작 실패 (코드 " + code + ")";
            if (code == ADVERTISE_FAILED_ALREADY_STARTED) advertising = true;
            changed();
        }
    };

    // ───────────────── GATT 서버 콜백 ─────────────────
    private final BluetoothGattServerCallback cb = new BluetoothGattServerCallback() {
        @Override public void onServiceAdded(int status, BluetoothGattService service) {
            if (status != BluetoothGatt.GATT_SUCCESS) { err = "서비스 추가 실패 (상태 " + status + ")"; changed(); return; }
            addNext();
        }

        @Override public void onConnectionStateChange(BluetoothDevice d, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                host = d; step = "연결됨";
                try { if (advertiser != null && advertising) advertiser.stopAdvertising(advCb); } catch (Exception e) { /* 무시 */ }
                advertising = false;
                peer.seen(d, false);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (host != null && d != null && host.getAddress().equals(d.getAddress())) {
                    peer.seen(d, false);                  // 마지막 연결 시각
                    host = null;
                }
                if (host == null) {
                    subs.clear(); step = "연결 끊김";
                    try { onDisconnected.run(); } catch (Exception e) { /* 무시 */ }     // TvCore 가 백오프로 다시 광고
                }
            }
            changed();
        }

        @Override public void onCharacteristicReadRequest(BluetoothDevice d, int req, int off, BluetoothGattCharacteristic c) {
            byte[] v = vals.get(c);
            if (v == null) v = new byte[0];
            byte[] part = off >= v.length ? new byte[0] : java.util.Arrays.copyOfRange(v, off, v.length);
            try { server.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, part); } catch (Exception e) { /* 무시 */ }
        }

        @Override public void onDescriptorReadRequest(BluetoothDevice d, int req, int off, BluetoothGattDescriptor desc) {
            byte[] v;
            if (CCCD.equals(desc.getUuid())) v = subs.contains(key(d, desc.getCharacteristic())) ? new byte[]{1, 0} : new byte[]{0, 0};
            else v = desc.getValue() == null ? new byte[0] : desc.getValue();
            byte[] part = off >= v.length ? new byte[0] : java.util.Arrays.copyOfRange(v, off, v.length);
            try { server.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, part); } catch (Exception e) { /* 무시 */ }
        }

        @Override public void onDescriptorWriteRequest(BluetoothDevice d, int req, BluetoothGattDescriptor desc, boolean prep, boolean resp, int off, byte[] value) {
            if (CCCD.equals(desc.getUuid()) && value != null && value.length >= 1) {
                String k = key(d, desc.getCharacteristic());
                if ((value[0] & 1) != 0) { subs.add(k); peer.seen(d, true); } else subs.remove(k);
                changed();
            }
            if (resp) { try { server.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, value); } catch (Exception e) { /* 무시 */ } }
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int req, BluetoothGattCharacteristic c, boolean prep, boolean resp, int off, byte[] value) {
            if (value != null) vals.put(c, value);          // 컨트롤 포인트·프로토콜 모드·LED 값은 저장만
            if (resp) { try { server.sendResponse(d, req, BluetoothGatt.GATT_SUCCESS, off, value); } catch (Exception e) { /* 무시 */ } }
        }

        @Override public void onNotificationSent(BluetoothDevice d, int status) { notifySlot.release(); }
    };

    private static String key(BluetoothDevice d, BluetoothGattCharacteristic c) {
        return d.getAddress() + "|" + System.identityHashCode(c);
    }

    // ───────────────── 리포트 전송 ─────────────────
    /**
     * 리포트 한 개를 알림으로 보낸다. "키를 뗐다"는 리포트가 유실되면 호스트가 키가 계속 눌린 것으로 보고
     * 자동 반복(주르륵)하므로, 이전 알림이 끝날 때까지 기다리고 실패하면 여러 번 다시 보낸다.
     * @return 보냈으면 true
     */
    boolean send(int id, byte[] data) {
        if (id < 1 || id > 3) return false;
        for (int attempt = 0; attempt < 10; attempt++) {
            BluetoothDevice h = host; BluetoothGattServer s = server;
            if (h == null || s == null || in[id] == null) return false;
            BluetoothGattCharacteristic c = in[id];
            // 페어링된 호스트는 알림 설정을 기억하므로, 앱을 다시 켠 뒤에는 다시 켜라고 보내지 않는다
            if (!subs.contains(key(h, c)) && !bonded(h)) return false;
            try {
                if (!notifySlot.tryAcquire(400, TimeUnit.MILLISECONDS)) { notifySlot.drainPermits(); notifySlot.release(); notifySlot.tryAcquire(); }
                boolean ok;
                if (Build.VERSION.SDK_INT >= 33) {
                    ok = s.notifyCharacteristicChanged(h, c, false, data) == BluetoothGatt.GATT_SUCCESS;
                } else {
                    c.setValue(data);
                    ok = s.notifyCharacteristicChanged(h, c, false);
                }
                if (ok) return true;                            // 허가는 onNotificationSent 에서 반납
                notifySlot.release();
                Thread.sleep(15);
            } catch (Exception e) {
                notifySlot.release();
                try { Thread.sleep(15); } catch (InterruptedException ie) { return false; }
            }
        }
        return false;
    }
}
