package kr.simtools.suite;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 문자 서버 저장: 이 폰으로 받은 문자(SMS/MMS)를 Supabase(sms_messages)에 올린다. 카톡 알림 저장(KakaoListener/KakaoStore)과는 별개.
 *  - 기본은 꺼져 있다. ⋯ → 권한 정보 → '문자 서버 저장' 에서 활성화 코드(서버 시크릿 SMS_INGEST_KEY)를 넣어야 켜진다.
 *    → 코드가 APK 안에 없으므로, 앱을 뜯어봐도 쓰기 키가 나오지 않고, 다른 사람 폰에 설치돼도 문자를 올리지 않는다.
 *  - 쓰기 창구(sms-ingest)는 저장만 하고 아무것도 돌려주지 않는다. 읽기는 별도 창구(sms-read)·별도 키(SMS_READ_KEY)로만.
 *  - 실시간: SmsReceiver(SMS_RECEIVED) → 바로 큐에 넣고 업로드.
 *  - 누락 대비: 앱 시작·문자함 변경(JobScheduler 콘텐츠 트리거)·15분 주기 작업·부팅 후에 문자함(content://sms, content://mms)을
 *    마지막으로 본 _id 이후부터 다시 읽어 큐에 넣는다. 중복은 서버의 msg_hash 유니크 제약이 걸러 낸다.
 *  - 업로드 실패분은 앱 내부 파일 큐(sms_queue.json)에 남고, 인터넷이 되면 재시도 작업이 다시 보낸다.
 */
final class SmsSync {
    private SmsSync() {}

    static final String URL_INGEST = ProdJobService.BASE + "sms-ingest";
    static final int REQ_SMS = 91;
    static final int JOB_PERIODIC = 4101, JOB_CONTENT = 4102, JOB_FLUSH = 4103;
    private static final String PREFS = "simsms";
    private static final long BACKFILL_MS = 30L * 86400000L;   // 처음 켤 때 지난 30일 수신 문자까지 올린다
    private static final int BATCH = 200, QUEUE_MAX = 20000;
    private static final Object QLOCK = new Object();
    private static final ReentrantLock RUN = new ReentrantLock();
    static volatile Runnable refresh;   // 권한 화면(웹) 다시 그리기

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static String key(Context c) { return prefs(c).getString("key", ""); }
    static boolean enabled(Context c) { return prefs(c).getBoolean("on", false) && key(c).length() >= 16; }

    static String[] wantedPerms() {
        return Build.VERSION.SDK_INT >= 26
                ? new String[]{Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_MMS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS}
                : new String[]{Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_MMS, Manifest.permission.READ_PHONE_STATE};
    }
    private static boolean can(Context c, String p) { return c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    static boolean permsOk(Context c) { return can(c, Manifest.permission.RECEIVE_SMS) && can(c, Manifest.permission.READ_SMS); }
    static boolean active(Context c) { return enabled(c) && permsOk(c); }

    static String device(Context c) {
        SharedPreferences p = prefs(c);
        String d = p.getString("device", "");
        if (d.isEmpty()) { d = Build.MODEL.replaceAll("[^A-Za-z0-9-]", "") + "-" + UUID.randomUUID().toString().substring(0, 8); p.edit().putString("device", d).apply(); }
        return d;
    }

    // ───────────────────────── 작업 예약 ─────────────────────────

    /** 주기 작업(15분, 재부팅 후에도 유지) + 문자함 변경 감지 작업 + (큐가 남았으면) 재전송 작업 */
    static void ensureJobs(Context c) {
        if (!active(c)) { cancelJobs(c); return; }
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            ComponentName cn = new ComponentName(c, SmsJobService.class);
            if (js.getPendingJob(JOB_PERIODIC) == null)
                js.schedule(new JobInfo.Builder(JOB_PERIODIC, cn).setPeriodic(15 * 60000L).setPersisted(true)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
            scheduleContent(c);
            if (queueSize(c) > 0) scheduleFlush(c);
        } catch (Throwable ignore) {}
    }

    /** 문자함(content://sms, content://mms)이 바뀌면 깨어나는 작업. 한 번 돌면 다시 걸어야 한다 */
    static void scheduleContent(Context c) { scheduleContent(c, false); }

    static void scheduleContent(Context c, boolean force) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null || !active(c)) return;
            if (!force && js.getPendingJob(JOB_CONTENT) != null) return;
            js.schedule(new JobInfo.Builder(JOB_CONTENT, new ComponentName(c, SmsJobService.class))
                    .addTriggerContentUri(new JobInfo.TriggerContentUri(Uri.parse("content://sms"), JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                    .addTriggerContentUri(new JobInfo.TriggerContentUri(Uri.parse("content://mms"), JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                    .setTriggerContentUpdateDelay(3000).setTriggerContentMaxDelay(20000).build());
        } catch (Throwable ignore) {}
    }

    /** 인터넷이 되면 큐를 다시 보내는 작업(실패하면 점점 간격을 늘려 재시도) */
    static void scheduleFlush(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null || js.getPendingJob(JOB_FLUSH) != null) return;
            js.schedule(new JobInfo.Builder(JOB_FLUSH, new ComponentName(c, SmsJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                    .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
        } catch (Throwable ignore) {}
    }

    static void cancelJobs(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            js.cancel(JOB_PERIODIC); js.cancel(JOB_CONTENT); js.cancel(JOB_FLUSH);
        } catch (Throwable ignore) {}
    }

    /** 앱을 열 때: 작업을 다시 걸고 누락분을 확인 */
    static void onAppStart(final Context c) {
        if (!active(c)) return;
        final Context ac = c.getApplicationContext();
        new Thread(() -> { ensureJobs(ac); syncNow(ac); }, "sms-sync").start();
    }

    /** 문자함 확인 + 큐 전송. 큐가 남으면 true 가 아닌 false 를 돌려준다(재시도 필요) */
    static boolean syncNow(Context c) {
        if (!active(c)) return true;
        if (!RUN.tryLock()) return true;   // 다른 곳에서 이미 도는 중
        try {
            scan(c);
            return flush(c);
        } catch (Throwable t) {
            return false;
        } finally { RUN.unlock(); }
    }

    // ───────────────────────── 실시간 수신 ─────────────────────────

    static void onRealtime(Context c, JSONArray rows) {
        if (!active(c) || rows.length() == 0) return;
        enqueue(c, rows);
        if (!flushSafe(c)) scheduleFlush(c);
    }

    private static boolean flushSafe(Context c) {
        if (!RUN.tryLock()) return true;
        try { return flush(c); } catch (Throwable t) { return false; } finally { RUN.unlock(); }
    }

    // ───────────────────────── 수신 회선(듀얼심) ─────────────────────────

    private static final Map<Integer, JSONObject> SUBS = new HashMap<>();

    /** subscription id → {sim_slot, recipient, is_esim, carrier} */
    static void putLine(Context c, JSONObject row, int subId, int slotHint) {
        try {
            if (subId >= 0) row.put("subscription_id", subId);
            JSONObject s = subInfo(c, subId);
            int slot = s != null ? s.optInt("slot", -1) : -1;
            if (slot < 0) slot = slotHint;
            if (slot >= 0) row.put("sim_slot", slot);
            if (s != null) {
                if (s.has("esim")) row.put("is_esim", s.getBoolean("esim"));
                if (s.optString("num").length() > 0) row.put("recipient", s.getString("num"));
                if (s.optString("carrier").length() > 0) row.put("carrier", s.getString("carrier"));
            }
        } catch (Exception ignore) {}
    }

    private static JSONObject subInfo(Context c, int subId) {
        if (subId < 0) return null;
        synchronized (SUBS) { if (SUBS.containsKey(subId)) return SUBS.get(subId); }
        JSONObject o = null;
        try {
            if (can(c, Manifest.permission.READ_PHONE_STATE)) {
                SubscriptionManager sm = (SubscriptionManager) c.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                SubscriptionInfo si = sm == null ? null : sm.getActiveSubscriptionInfo(subId);
                if (si != null) {
                    o = new JSONObject();
                    o.put("slot", si.getSimSlotIndex());
                    o.put("esim", si.isEmbedded());
                    CharSequence dn = si.getDisplayName(), cn = si.getCarrierName();
                    o.put("carrier", dn != null && dn.length() > 0 ? dn.toString() : cn == null ? "" : cn.toString());
                    String num = "";
                    try {
                        if (Build.VERSION.SDK_INT >= 33) num = sm.getPhoneNumber(subId);
                        else num = si.getNumber();
                    } catch (SecurityException se) { /* 번호 권한 없음 */ }
                    o.put("num", num == null ? "" : num);
                }
            }
        } catch (Throwable ignore) {}
        synchronized (SUBS) { SUBS.put(subId, o); }
        return o;
    }

    // ───────────────────────── 문자함 읽기 ─────────────────────────

    private static int colInt(Cursor cu, String name, int def) { int i = cu.getColumnIndex(name); return i < 0 || cu.isNull(i) ? def : cu.getInt(i); }
    private static long colLong(Cursor cu, String name, long def) { int i = cu.getColumnIndex(name); return i < 0 || cu.isNull(i) ? def : cu.getLong(i); }
    private static String colStr(Cursor cu, String name) { int i = cu.getColumnIndex(name); return i < 0 || cu.isNull(i) ? "" : cu.getString(i); }

    /** 기기마다 다른 '심 슬롯' 칼럼 이름(삼성 sim_slot 등) */
    private static int slotCol(Cursor cu) {
        for (String n : new String[]{"sim_slot", "sim_id", "phone_id", "slot"}) { int v = colInt(cu, n, -1); if (v >= 0 && v < 4) return v; }
        return -1;
    }

    static void scan(Context c) {
        if (!can(c, Manifest.permission.READ_SMS)) return;
        scanSms(c);
        try { scanMms(c); } catch (Throwable ignore) {}
        prefs(c).edit().putLong("lastScan", System.currentTimeMillis()).apply();
    }

    private static void scanSms(Context c) {
        SharedPreferences p = prefs(c);
        long last = p.getLong("smsId", -1);
        String sel; String[] args;
        if (last < 0) { sel = "date >= ?"; args = new String[]{String.valueOf(System.currentTimeMillis() - BACKFILL_MS)}; }
        else { sel = "_id > ?"; args = new String[]{String.valueOf(last)}; }
        long max = Math.max(last, 0);
        JSONArray buf = new JSONArray();
        try (Cursor cu = c.getContentResolver().query(Uri.parse("content://sms/inbox"), null, sel, args, "_id ASC")) {
            if (cu == null) return;
            while (cu.moveToNext()) {
                long id = colLong(cu, "_id", -1);
                if (id > max) max = id;
                String addr = colStr(cu, "address");
                if (addr.isEmpty()) continue;
                JSONObject r = new JSONObject();
                r.put("kind", "sms"); r.put("source", "sync");
                r.put("sender", addr);
                r.put("body", colStr(cu, "body"));
                r.put("received_at", colLong(cu, "date", 0));
                long ds = colLong(cu, "date_sent", 0);
                if (ds > 0) r.put("sent_at", ds);
                putLine(c, r, colInt(cu, "sub_id", -1), slotCol(cu));
                buf.put(r);
                if (buf.length() >= 500) { enqueue(c, buf); buf = new JSONArray(); }
            }
        } catch (Exception ignore) { /* 권한 없음 등 */ }
        if (buf.length() > 0) enqueue(c, buf);
        // 처음 켰는데 30일 안에 문자가 하나도 없으면, 지금까지의 최대 _id 부터 시작
        if (last < 0 && max == 0) max = maxId(c, "content://sms");
        p.edit().putLong("smsId", max).apply();
    }

    private static long maxId(Context c, String uri) {
        try (Cursor cu = c.getContentResolver().query(Uri.parse(uri), new String[]{"_id"}, null, null, "_id DESC")) {
            if (cu != null && cu.moveToFirst()) return cu.getLong(0);
        } catch (Exception ignore) {}
        return 0;
    }

    private static void scanMms(Context c) {
        SharedPreferences p = prefs(c);
        long last = p.getLong("mmsId", -1);
        String sel; String[] args;
        if (last < 0) { sel = "date >= ?"; args = new String[]{String.valueOf((System.currentTimeMillis() - BACKFILL_MS) / 1000)}; }
        else { sel = "_id > ?"; args = new String[]{String.valueOf(last)}; }
        Set<String> done = new HashSet<>(p.getStringSet("mmsDone", new HashSet<>()));
        long max = Math.max(last, 0), pendingMin = Long.MAX_VALUE, now = System.currentTimeMillis();
        JSONArray buf = new JSONArray();
        ContentResolver cr = c.getContentResolver();
        try (Cursor cu = cr.query(Uri.parse("content://mms/inbox"), null, sel, args, "_id ASC")) {
            if (cu == null) return;
            while (cu.moveToNext()) {
                long id = colLong(cu, "_id", -1);
                if (id < 0) continue;
                if (id > max) max = id;
                long dateMs = colLong(cu, "date", 0) * 1000L;
                int mType = colInt(cu, "m_type", 132);
                if (mType == 130) {   // 아직 내려받지 않은 MMS(알림만 온 상태) → 다음에 다시 본다(2일까지)
                    if (now - dateMs < 2 * 86400000L) pendingMin = Math.min(pendingMin, id);
                    continue;
                }
                if (mType != 132 || done.contains(String.valueOf(id))) continue;
                String from = mmsFrom(cr, id);
                if (from.isEmpty()) continue;
                boolean[] att = {false};
                String body = mmsText(cr, id, att);
                JSONObject r = new JSONObject();
                r.put("kind", "mms"); r.put("source", "sync");
                r.put("sender", from);
                r.put("body", body);
                String sub = colStr(cu, "sub");
                if (!sub.isEmpty()) r.put("subject", sub);
                r.put("has_attachment", att[0]);
                r.put("received_at", dateMs);
                long ds = colLong(cu, "date_sent", 0);
                if (ds > 0) r.put("sent_at", ds * 1000L);
                String mid = colStr(cu, "m_id");
                r.put("mms_id", mid.isEmpty() ? "local-" + id : mid);
                putLine(c, r, colInt(cu, "sub_id", -1), slotCol(cu));
                buf.put(r);
                done.add(String.valueOf(id));
            }
        } catch (Exception ignore) {}
        if (buf.length() > 0) enqueue(c, buf);
        if (last < 0 && max == 0) max = maxId(c, "content://mms");
        long next = pendingMin != Long.MAX_VALUE ? Math.min(max, pendingMin - 1) : max;
        // 최근 올린 MMS id 만 기억(다시 훑을 때 중복 전송 방지)
        if (done.size() > 300) {
            java.util.ArrayList<Long> ids = new java.util.ArrayList<>();
            for (String s : done) try { ids.add(Long.parseLong(s)); } catch (Exception ignore) {}
            java.util.Collections.sort(ids);
            done.clear();
            for (int k = Math.max(0, ids.size() - 300); k < ids.size(); k++) done.add(String.valueOf(ids.get(k)));
        }
        p.edit().putLong("mmsId", next).putStringSet("mmsDone", done).apply();
    }

    /** MMS 보낸 사람 (addr type 137 = FROM) */
    private static String mmsFrom(ContentResolver cr, long id) {
        try (Cursor cu = cr.query(Uri.parse("content://mms/" + id + "/addr"), new String[]{"address", "type"}, "type=137", null, null)) {
            if (cu != null && cu.moveToFirst()) { String a = cu.getString(0); if (a != null && !a.contains("insert-address-token")) return a; }
        } catch (Exception ignore) {}
        return "";
    }

    /** MMS 텍스트 파트를 이어 붙인다. 텍스트 외(그림 등) 파트가 있으면 att[0]=true */
    private static String mmsText(ContentResolver cr, long id, boolean[] att) {
        StringBuilder sb = new StringBuilder();
        try (Cursor cu = cr.query(Uri.parse("content://mms/part"), null, "mid=?", new String[]{String.valueOf(id)}, "_id ASC")) {
            if (cu == null) return "";
            while (cu.moveToNext()) {
                String ct = colStr(cu, "ct");
                if ("text/plain".equals(ct)) {
                    String t;
                    if (!colStr(cu, "_data").isEmpty()) t = readPart(cr, colLong(cu, "_id", -1));
                    else t = colStr(cu, "text");
                    if (t != null && !t.isEmpty()) { if (sb.length() > 0) sb.append('\n'); sb.append(t); }
                } else if (!"application/smil".equals(ct) && !ct.isEmpty()) att[0] = true;
            }
        } catch (Exception ignore) {}
        return sb.toString();
    }

    private static String readPart(ContentResolver cr, long partId) {
        if (partId < 0) return "";
        try (InputStream in = cr.openInputStream(Uri.parse("content://mms/part/" + partId))) {
            if (in == null) return "";
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0 && bo.size() < 200000) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (Exception e) { return ""; }
    }

    // ───────────────────────── 로컬 큐 ─────────────────────────

    private static File qFile(Context c) { return new File(c.getFilesDir(), "sms_queue.json"); }

    private static JSONArray readQ(Context c) {
        File f = qFile(c);
        if (!f.exists()) return new JSONArray();
        try (InputStream in = new java.io.FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new JSONArray(bo.toString("UTF-8"));
        } catch (Exception e) { return new JSONArray(); }
    }

    private static void writeQ(Context c, JSONArray q) {
        File f = qFile(c), tmp = new File(c.getFilesDir(), "sms_queue.tmp");
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
            fo.write(q.toString().getBytes("UTF-8"));
            fo.getFD().sync();
        } catch (Exception e) { return; }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }

    static void enqueue(Context c, JSONArray rows) {
        synchronized (QLOCK) {
            JSONArray q = readQ(c);
            long seq = prefs(c).getLong("seq", 0);
            for (int i = 0; i < rows.length(); i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r == null) continue;
                try { r.put("q", ++seq); } catch (Exception ignore) {}
                q.put(r);
            }
            if (q.length() > QUEUE_MAX) {   // 너무 쌓이면 오래된 것부터 버림(서버가 오래 막혀 있는 경우)
                JSONArray t = new JSONArray();
                for (int i = q.length() - QUEUE_MAX; i < q.length(); i++) t.put(q.opt(i));
                q = t;
            }
            prefs(c).edit().putLong("seq", seq).apply();
            writeQ(c, q);
        }
    }

    static int queueSize(Context c) { synchronized (QLOCK) { return readQ(c).length(); } }

    /** 큐를 BATCH 개씩 서버로. 다 보냈으면 true */
    static boolean flush(Context c) {
        String k = key(c);
        if (k.length() < 16) return true;
        String dev = device(c);
        for (int round = 0; round < 200; round++) {
            JSONArray batch = new JSONArray();
            synchronized (QLOCK) {
                JSONArray q = readQ(c);
                if (q.length() == 0) return true;
                for (int i = 0; i < Math.min(BATCH, q.length()); i++) batch.put(q.opt(i));
            }
            int code = post(k, dev, batch);
            if (code == 200) {
                Set<Long> sent = new HashSet<>();
                for (int i = 0; i < batch.length(); i++) sent.add(batch.optJSONObject(i).optLong("q", -1));
                synchronized (QLOCK) {
                    JSONArray q = readQ(c), rest = new JSONArray();
                    for (int i = 0; i < q.length(); i++) { JSONObject r = q.optJSONObject(i); if (r != null && !sent.contains(r.optLong("q", -2))) rest.put(r); }
                    writeQ(c, rest);
                }
                SharedPreferences p = prefs(c);
                p.edit().putLong("lastOk", System.currentTimeMillis()).putString("lastErr", "")
                        .putLong("sentTotal", p.getLong("sentTotal", 0) + batch.length()).apply();
            } else {
                prefs(c).edit().putString("lastErr", code == 403 ? "코드가 맞지 않음(403)" : code == 503 ? "서버 설정 안 됨(503)" : code <= 0 ? "인터넷 연결 없음" : "서버 오류(" + code + ")")
                        .putLong("lastErrAt", System.currentTimeMillis()).apply();
                if (code == 400 || code == 413) {   // 내용이 잘못된 묶음은 버린다(계속 막히지 않게)
                    synchronized (QLOCK) {
                        JSONArray q = readQ(c), rest = new JSONArray();
                        for (int i = batch.length(); i < q.length(); i++) rest.put(q.opt(i));
                        writeQ(c, rest);
                    }
                    continue;
                }
                return false;
            }
        }
        return queueSize(c) == 0;
    }

    /** sms-ingest 로 보내고 HTTP 코드(연결 실패는 -1) */
    static int post(String key, String dev, JSONArray rows) {
        HttpURLConnection h = null;
        try {
            JSONObject body = new JSONObject().put("device", dev).put("rows", rows);
            h = (HttpURLConnection) new URL(URL_INGEST).openConnection();
            h.setConnectTimeout(15000); h.setReadTimeout(30000);
            h.setRequestMethod("POST"); h.setDoOutput(true);
            h.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            h.setRequestProperty("x-sms-ingest-key", key);
            try (OutputStream o = h.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
            int code = h.getResponseCode();
            try (InputStream in = code < 400 ? h.getInputStream() : h.getErrorStream()) { if (in != null) while (in.read(new byte[1024]) > 0) { /* 비움 */ } } catch (Exception ignore) {}
            return code;
        } catch (Exception e) {
            return -1;
        } finally { if (h != null) h.disconnect(); }
    }

    // ───────────────────────── 화면(권한 정보 → 문자 서버 저장) ─────────────────────────

    static String statusDesc(Context c) {
        if (!enabled(c)) return "꺼짐 · 활성화 코드가 있어야 켤 수 있어요";
        if (!permsOk(c)) return "문자 권한이 필요해요";
        long ok = prefs(c).getLong("lastOk", 0);
        int q = queueSize(c);
        return "받은 문자를 서버에 저장" + (ok > 0 ? " · 마지막 업로드 " + fmt(ok) : "") + (q > 0 ? " · 대기 " + q + "건" : "");
    }

    private static String fmt(long t) { return new SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(new Date(t)); }

    private static void doRefresh() { Runnable r = refresh; if (r != null) try { r.run(); } catch (Exception ignore) {} }

    static void openPanel(final Activity a, Runnable onChange) {
        refresh = onChange;
        if (!enabled(a)) askCode(a);
        else if (!permsOk(a)) askPerms(a);
        else showStatus(a);
    }

    private static void askCode(final Activity a) {
        final EditText et = new EditText(a);
        et.setHint("활성화 코드");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        et.setSingleLine(true);
        LinearLayout box = new LinearLayout(a);
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(et, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(a)
                .setTitle("문자 서버 저장")
                .setMessage("이 폰으로 받는 문자(SMS·MMS)를 개인 서버에 자동 저장합니다.\n관리자에게 받은 활성화 코드를 넣어야 켜집니다. 코드가 없으면 아무것도 올라가지 않아요.")
                .setView(box)
                .setPositiveButton("활성화", (d, w) -> {
                    final String k = et.getText().toString().trim();
                    if (k.length() < 16) { Toast.makeText(a, "코드가 너무 짧아요", Toast.LENGTH_SHORT).show(); return; }
                    Toast.makeText(a, "코드 확인 중…", Toast.LENGTH_SHORT).show();
                    new Thread(() -> {
                        final int code = post(k, device(a), new JSONArray());
                        a.runOnUiThread(() -> {
                            if (code == 200) {
                                prefs(a).edit().putString("key", k).putBoolean("on", true).apply();
                                Toast.makeText(a, "활성화됐어요. 문자 권한을 허용해 주세요", Toast.LENGTH_SHORT).show();
                                askPerms(a);
                                doRefresh();
                            } else Toast.makeText(a, code == 403 ? "코드가 맞지 않아요" : code == 503 ? "서버에 코드가 아직 설정되지 않았어요" : code <= 0 ? "인터넷 연결을 확인해 주세요" : "서버 오류(" + code + ")", Toast.LENGTH_LONG).show();
                        });
                    }, "sms-check").start();
                })
                .setNegativeButton("취소", null)
                .show();
    }

    static void askPerms(Activity a) {
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        for (String p : wantedPerms()) if (!can(a, p)) need.add(p);
        if (need.isEmpty()) { onGranted(a); return; }
        a.requestPermissions(need.toArray(new String[0]), REQ_SMS);
    }

    /** MainActivity.onRequestPermissionsResult 에서 부른다 */
    static void onPermResult(final Activity a) {
        if (permsOk(a)) { onGranted(a); doRefresh(); return; }
        doRefresh();
        boolean perma = !a.shouldShowRequestPermissionRationale(Manifest.permission.READ_SMS);
        new AlertDialog.Builder(a)
                .setTitle("문자 권한이 꺼져 있어요")
                .setMessage(perma
                        ? "직접 설치한 앱은 안드로이드 13 이상에서 문자 권한이 '제한된 설정'으로 막혀 있을 수 있어요.\n\n앱 정보 → 오른쪽 위 ⋮ → '제한된 설정 허용' → 권한 → SMS '허용' 순서로 켜 주세요."
                        : "문자(SMS) 권한을 허용해야 받은 문자를 저장할 수 있어요.")
                .setPositiveButton(perma ? "앱 정보 열기" : "다시 요청", (d, w) -> {
                    if (perma) { try { a.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName()))); } catch (Exception ignore) {} }
                    else askPerms(a);
                })
                .setNegativeButton("닫기", null)
                .show();
    }

    private static void onGranted(final Activity a) {
        final Context ac = a.getApplicationContext();
        synchronized (SUBS) { SUBS.clear(); }
        new Thread(() -> { ensureJobs(ac); syncNow(ac); doRefresh(); }, "sms-sync").start();
        askBattery(a);
    }

    /** 삼성 절전에 잠들지 않게: 배터리 최적화 예외 요청 */
    private static void askBattery(Activity a) {
        try {
            PowerManager pm = (PowerManager) a.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(a.getPackageName()))
                a.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.getPackageName())));
        } catch (Exception ignore) {}
    }

    private static void showStatus(final Activity a) {
        SharedPreferences p = prefs(a);
        PowerManager pm = (PowerManager) a.getSystemService(Context.POWER_SERVICE);
        boolean batt = pm != null && pm.isIgnoringBatteryOptimizations(a.getPackageName());
        long ok = p.getLong("lastOk", 0), scan = p.getLong("lastScan", 0);
        String err = p.getString("lastErr", "");
        String msg = "상태: 켜짐\n"
                + "마지막 업로드: " + (ok > 0 ? fmt(ok) : "아직 없음") + "\n"
                + "마지막 문자함 확인: " + (scan > 0 ? fmt(scan) : "아직 없음") + "\n"
                + "업로드 대기: " + queueSize(a) + "건 · 지금까지 보낸 건수: " + p.getLong("sentTotal", 0) + "\n"
                + (err.isEmpty() ? "" : "최근 오류: " + err + "\n")
                + "배터리 최적화 예외: " + (batt ? "예" : "아니요 (삼성 절전에서 늦어질 수 있어요)") + "\n\n"
                + "삼성폰은 설정 → 배터리 → 백그라운드 사용 한도에서 이 앱을 '절전 예외 앱'에 넣어 두면 누락이 줄어요.";
        AlertDialog.Builder b = new AlertDialog.Builder(a).setTitle("문자 서버 저장").setMessage(msg)
                .setPositiveButton("지금 동기화", (d, w) -> {
                    Toast.makeText(a, "동기화 중…", Toast.LENGTH_SHORT).show();
                    final Context ac = a.getApplicationContext();
                    new Thread(() -> {
                        ensureJobs(ac);
                        final boolean done = syncNow(ac);
                        final int q = queueSize(ac);
                        a.runOnUiThread(() -> { Toast.makeText(a, done && q == 0 ? "모두 저장됐어요" : "일부를 보내지 못했어요(대기 " + q + "건, 자동 재시도)", Toast.LENGTH_LONG).show(); doRefresh(); });
                    }, "sms-sync").start();
                })
                .setNeutralButton("끄기", (d, w) -> new AlertDialog.Builder(a).setTitle("문자 서버 저장 끄기")
                        .setMessage("더 이상 문자를 올리지 않아요. 이미 서버에 저장된 문자는 그대로 남아요.\n다시 켜려면 활성화 코드를 다시 넣어야 해요.")
                        .setPositiveButton("끄기", (d2, w2) -> { disable(a); Toast.makeText(a, "껐어요", Toast.LENGTH_SHORT).show(); doRefresh(); })
                        .setNegativeButton("취소", null).show())
                .setNegativeButton("닫기", null);
        if (!batt) b.setNegativeButton("절전 예외 요청", (d, w) -> askBattery(a));
        b.show();
    }

    static void disable(Context c) {
        cancelJobs(c);
        synchronized (QLOCK) { writeQ(c, new JSONArray()); }
        prefs(c).edit().putBoolean("on", false).remove("key").remove("smsId").remove("mmsId").remove("mmsDone").apply();
    }
}
