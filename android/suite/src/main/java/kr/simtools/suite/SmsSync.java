package kr.simtools.suite;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.Person;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.PowerManager;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.provider.Telephony;
import android.service.notification.StatusBarNotification;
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
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 문자 서버 저장: 문자 앱의 '알림'이 뜰 때 그 알림에서 발신자·본문·시각을 잡아 Supabase(sms_messages, sms-ingest)에 올린다.
 *  - 문자함(content://sms·mms)은 읽지 않고, 문자 권한(RECEIVE_SMS·READ_SMS 등)도 쓰지 않는다. 필요한 것은 '알림 접근'(KakaoListener) 하나.
 *  - 기본은 꺼져 있다. ⋯ → 권한 정보 → '문자 서버 저장' 에서 활성화 코드(서버 키 SMS_INGEST_KEY)를 넣어야 켜진다.
 *    코드가 APK 안에 없으므로, 앱을 뜯어봐도 쓰기 키가 나오지 않고 다른 사람 폰에 설치돼도 문자를 올리지 않는다.
 *  - 카톡 대화 저장(KakaoStore)의 메신저별 켜기/끄기와는 무관하게 동작한다.
 *  - 업로드 실패분은 앱 내부 파일 큐(sms_queue.json)에 남고, 인터넷이 되면 재시도 작업(SmsJobService)이 다시 보낸다.
 *  - 중복: 서버 msg_hash 유니크 제약이 1차로 거르고, 앱도 최근 보낸 (발신자, 본문, 시각)을 기억해 같은 알림이 갱신돼도 다시 넣지 않는다.
 */
final class SmsSync {
    private SmsSync() {}

    static final String URL_INGEST = ProdJobService.BASE + "sms-ingest";
    static final int JOB_PERIODIC = 4101, JOB_FLUSH = 4103;
    private static final int JOB_CONTENT_OLD = 4102;   // 예전 버전(문자함 변경 감지) 작업 — 남아 있으면 취소
    private static final String PREFS = "simsms";
    private static final int BATCH = 200, QUEUE_MAX = 20000;
    private static final long SAME_MSG_MS = 60000L;    // 같은 발신자·같은 본문이 이 시간 안에 다시 보이면 같은 문자로 본다(요약·갱신 알림)
    private static final Object QLOCK = new Object();
    private static final ReentrantLock RUN = new ReentrantLock();
    private static final ScheduledExecutorService EX = Executors.newSingleThreadScheduledExecutor();
    static volatile Runnable refresh;   // 권한 화면(웹) 다시 그리기

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static String key(Context c) { return prefs(c).getString("key", ""); }
    static boolean enabled(Context c) { return prefs(c).getBoolean("on", false) && key(c).length() >= 16; }

    /** 알림 접근(KakaoListener)이 허용돼 있는지 */
    static boolean notifAccess(Context c) {
        try {
            String s = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
            if (s == null) return false;
            ComponentName me = new ComponentName(c, KakaoListener.class);
            for (String p : s.split(":")) if (me.equals(ComponentName.unflattenFromString(p))) return true;
        } catch (Exception ignore) {}
        return false;
    }
    static boolean active(Context c) { return enabled(c) && notifAccess(c); }

    static String device(Context c) {
        SharedPreferences p = prefs(c);
        String d = p.getString("device", "");
        if (d.isEmpty()) { d = android.os.Build.MODEL.replaceAll("[^A-Za-z0-9-]", "") + "-" + UUID.randomUUID().toString().substring(0, 8); p.edit().putString("device", d).apply(); }
        return d;
    }

    // ───────────────────────── 문자 앱 알림 → 행 ─────────────────────────

    private static final Set<String> SMS_PKGS = new HashSet<>(java.util.Arrays.asList(
            "com.samsung.android.messaging", "com.google.android.apps.messaging", "com.android.mms",
            "com.samsung.android.app.messaging", "com.sec.android.app.messaging"));
    private static volatile String defSms;
    private static volatile long defSmsAt;

    static boolean isSmsApp(Context c, String pkg) {
        if (pkg == null) return false;
        if (SMS_PKGS.contains(pkg)) return true;
        long now = System.currentTimeMillis();
        if (now - defSmsAt > 600000L) { try { defSms = Telephony.Sms.getDefaultSmsPackage(c); } catch (Exception ignore) {} defSmsAt = now; }
        return pkg.equals(defSms);
    }

    /** KakaoListener.onNotificationPosted 에서 부른다(메인 스레드). 무거운 일(연락처 조회·업로드)은 작업 스레드에서 */
    static void onNotification(final Context c, final StatusBarNotification sbn) {
        try {
            if (sbn == null || !isSmsApp(c, sbn.getPackageName()) || !enabled(c)) return;
            final Notification n = sbn.getNotification();
            if (n == null) return;
            if ((n.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE)) != 0) return;   // 보내는 중·서비스 알림
            String cat = n.category == null ? "" : n.category;
            if (cat.equals(Notification.CATEGORY_PROGRESS) || cat.equals(Notification.CATEGORY_SERVICE) || cat.equals(Notification.CATEGORY_ERROR)
                    || cat.equals(Notification.CATEGORY_STATUS) || cat.equals(Notification.CATEGORY_SYSTEM)) return;
            final Context ac = c.getApplicationContext();
            boolean summary = (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
            // 그룹 요약 알림은 개별 알림이 먼저/곧 오므로 잠시 기다렸다가, 같은 그룹의 개별 알림이 없을 때만 요약 내용을 쓴다
            Runnable job = () -> {
                try {
                    if (summary && hasChild(sbn)) return;
                    JSONArray rows = extract(ac, sbn, n, summary);
                    if (rows.length() == 0) return;
                    enqueue(ac, rows);
                    if (!flushSafe(ac)) scheduleFlush(ac);
                    else ensureJobs(ac);
                } catch (Throwable ignore) {}
            };
            if (summary) EX.schedule(job, 2500, TimeUnit.MILLISECONDS); else EX.execute(job);
        } catch (Throwable ignore) {}
    }

    private static boolean hasChild(StatusBarNotification sum) {
        try {
            KakaoListener l = KakaoListener.INSTANCE;
            if (l == null) return false;
            String g = sum.getGroupKey();
            for (StatusBarNotification o : l.getActiveNotifications()) {
                if (o == null || o.getKey().equals(sum.getKey()) || !sum.getPackageName().equals(o.getPackageName())) continue;
                Notification on = o.getNotification();
                if (on == null || (on.flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                if (g == null || g.equals(o.getGroupKey())) return true;
            }
        } catch (Throwable ignore) {}
        return false;
    }

    private static String cs(Bundle b, String k) { CharSequence v = b == null ? null : b.getCharSequence(k); return v == null ? "" : v.toString().trim(); }

    /** 알림에서 문자 행들을 뽑는다(MessagingStyle 메시지는 각각 한 행) */
    static JSONArray extract(Context c, StatusBarNotification sbn, Notification n, boolean summary) {
        JSONArray out = new JSONArray();
        Bundle x = n.extras == null ? new Bundle() : n.extras;
        long base = n.when > 0 ? n.when : sbn.getPostTime();
        String title = cs(x, Notification.EXTRA_TITLE), convo = cs(x, Notification.EXTRA_CONVERSATION_TITLE);
        int slot = simSlot(x, n);
        // 1) MessagingStyle: android.messages
        List<String[]> msgs = new ArrayList<>();   // {sender, senderUri, text, time}
        boolean anySender = false;
        try {
            Parcelable[] arr = x.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (arr != null) for (Parcelable p : arr) {
                if (!(p instanceof Bundle)) continue;
                Bundle b = (Bundle) p;
                String text = cs(b, "text");
                long t = b.getLong("time", 0);
                String who = "", uri = "";
                Object sp = b.get("sender_person");
                if (sp instanceof Person) {
                    Person pp = (Person) sp;
                    if (pp.getName() != null) who = pp.getName().toString().trim();
                    if (pp.getUri() != null) uri = pp.getUri();
                }
                if (who.isEmpty()) who = cs(b, "sender");
                if (!who.isEmpty() || !uri.isEmpty()) anySender = true;
                if (text.isEmpty()) { String mime = b.getString("type", ""); if (!mime.isEmpty()) text = "(" + (mime.startsWith("image") ? "사진" : "첨부") + " · MMS)"; }
                if (text.isEmpty()) continue;
                msgs.add(new String[]{who, uri, text, String.valueOf(t > 0 ? t : base)});
            }
        } catch (Throwable ignore) {}
        if (!msgs.isEmpty()) {
            for (String[] m : msgs) {
                String who = m[0], uri = m[1];
                if (who.isEmpty() && uri.isEmpty()) {
                    if (anySender) continue;   // 보낸 사람이 없는 메시지 = 내가 보낸 답장(다른 메시지엔 보낸 사람이 있음)
                    who = !convo.isEmpty() ? convo : title;
                }
                addRow(c, out, who, uri, m[2], Long.parseLong(m[3]), slot);
            }
            return out;
        }
        // 2) 일반 알림: 큰 글(전체) > 본문 > 여러 줄
        String big = cs(x, Notification.EXTRA_BIG_TEXT), text = cs(x, Notification.EXTRA_TEXT);
        CharSequence[] lines = x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (summary && lines != null && lines.length > 0 && big.isEmpty()) {   // 요약 알림의 줄들: "이름: 내용" 또는 내용만
            for (CharSequence l : lines) {
                if (l == null) continue;
                String s = l.toString().trim();
                if (s.isEmpty()) continue;
                int i = s.indexOf(": ");
                if (i > 0 && i < 40) addRow(c, out, s.substring(0, i).trim(), "", s.substring(i + 2).trim(), base, slot);
                else addRow(c, out, title, "", s, base, slot);
            }
            return out;
        }
        String body = !big.isEmpty() ? big : text;
        if (body.isEmpty() && lines != null && lines.length > 0) {
            StringBuilder sb = new StringBuilder();
            for (CharSequence l : lines) if (l != null && l.length() > 0) { if (sb.length() > 0) sb.append('\n'); sb.append(l); }
            body = sb.toString();
        }
        if (title.isEmpty()) return out;
        if (summary && (body.isEmpty() || body.matches("(?s).*\\d+\\s*(개|건|통).*(메시지|대화).*"))) return out;   // '새 메시지 3개' 같은 개수 안내
        if (body.isEmpty()) body = "(본문 없는 알림 · 사진/MMS일 수 있어요)";
        addRow(c, out, title, "", body, base, slot);
        return out;
    }

    /** 삼성 등은 듀얼심 알림 부제나 채널 이름에 'SIM 1/2' 를 넣는다. 알 수 있을 때만 */
    private static int simSlot(Bundle x, Notification n) {
        Pattern p = Pattern.compile("(?i)\\bSIM\\s*([12])\\b|심\\s*([12])");
        for (String s : new String[]{cs(x, Notification.EXTRA_SUB_TEXT), cs(x, Notification.EXTRA_SUMMARY_TEXT), n.getChannelId()}) {
            if (s == null || s.isEmpty()) continue;
            Matcher m = p.matcher(s);
            if (m.find()) return Integer.parseInt(m.group(1) != null ? m.group(1) : m.group(2)) - 1;
        }
        return -1;
    }

    private static void addRow(Context c, JSONArray out, String who, String uri, String body, long time, int slot) {
        try {
            String sender = senderOf(c, who, uri);
            if (sender.isEmpty() || body.isEmpty()) return;
            if (seenRecently(c, sender, body, time)) return;
            JSONObject r = new JSONObject();
            r.put("kind", body.contains("MMS)") ? "mms" : "sms");
            r.put("source", "realtime");
            r.put("sender", sender);
            r.put("body", body);
            r.put("received_at", time);
            if (slot >= 0) r.put("sim_slot", slot);
            out.put(r);
        } catch (Exception ignore) {}
    }

    // ───────────────────────── 발신자: 번호 우선 ─────────────────────────

    private static final Map<String, String> NUM_CACHE = new HashMap<>();
    private static final Pattern PHONE = Pattern.compile("^[+0-9][0-9 ()\\-.]{2,}$");

    static String senderOf(Context c, String who, String uri) {
        if (uri != null && uri.startsWith("tel:")) { String t = Uri.decode(uri.substring(4)).trim(); if (!t.isEmpty()) return t; }
        String w = who == null ? "" : who.trim();
        if (w.isEmpty()) return "";
        if (PHONE.matcher(w).matches()) return w;
        String num = lookup(c, w);
        return num.isEmpty() ? w : num;   // 연락처에서 못 찾으면 보이는 이름이라도
    }

    private static String lookup(Context c, String name) {
        synchronized (NUM_CACHE) { if (NUM_CACHE.containsKey(name)) return NUM_CACHE.get(name); }
        String num = "";
        if (c.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            try (Cursor cu = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.IS_PRIMARY},
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + "=?", new String[]{name},
                    ContactsContract.CommonDataKinds.Phone.IS_PRIMARY + " DESC")) {
                if (cu != null && cu.moveToFirst()) num = cu.getString(0) == null ? "" : cu.getString(0).trim();
            } catch (Exception ignore) {}
        }
        synchronized (NUM_CACHE) { if (NUM_CACHE.size() > 200) NUM_CACHE.clear(); NUM_CACHE.put(name, num); }
        return num;
    }

    /** 같은 발신자·본문을 SAME_MSG_MS 안에 이미 넣었으면 true. 아니면 기억하고 false */
    private static synchronized boolean seenRecently(Context c, String sender, String body, long time) {
        String k = sender.replaceAll("[^0-9A-Za-z가-힣]", "") + "|" + body.hashCode() + "|" + body.length();
        try {
            SharedPreferences p = prefs(c);
            JSONObject o = new JSONObject(p.getString("seenNtf", "{}"));
            long prev = o.optLong(k, -1);
            if (prev >= 0 && Math.abs(prev - time) < SAME_MSG_MS) return true;
            o.put(k, time);
            if (o.length() > 400) {   // 오래된 것부터 정리
                long cut = System.currentTimeMillis() - 3 * 86400000L;
                JSONObject t = new JSONObject();
                for (Iterator<String> it = o.keys(); it.hasNext(); ) { String kk = it.next(); if (o.optLong(kk) > cut) t.put(kk, o.optLong(kk)); }
                o = t;
            }
            p.edit().putString("seenNtf", o.toString()).apply();
        } catch (Exception ignore) {}
        return false;
    }

    // ───────────────────────── 작업 예약(재전송) ─────────────────────────

    /** 15분 주기 재전송 작업(재부팅 후에도 유지) + 큐가 남았으면 즉시 재전송 작업 */
    static void ensureJobs(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            js.cancel(JOB_CONTENT_OLD);
            if (!enabled(c)) { cancelJobs(c); return; }
            if (js.getPendingJob(JOB_PERIODIC) == null)
                js.schedule(new JobInfo.Builder(JOB_PERIODIC, new ComponentName(c, SmsJobService.class)).setPeriodic(15 * 60000L).setPersisted(true)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
            if (queueSize(c) > 0) scheduleFlush(c);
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
            js.cancel(JOB_PERIODIC); js.cancel(JOB_CONTENT_OLD); js.cancel(JOB_FLUSH);
        } catch (Throwable ignore) {}
    }

    /** 앱을 열 때: 작업을 다시 걸고 남은 큐를 보낸다 */
    static void onAppStart(final Context c) {
        final Context ac = c.getApplicationContext();
        EX.execute(() -> { ensureJobs(ac); if (enabled(ac)) syncNow(ac); });
    }

    /** 큐 전송. 다 보냈으면 true(false 면 재시도 필요) */
    static boolean syncNow(Context c) {
        if (!enabled(c)) return true;
        if (!RUN.tryLock()) return true;   // 다른 곳에서 이미 도는 중
        try { return flush(c); } catch (Throwable t) { return false; } finally { RUN.unlock(); }
    }

    private static boolean flushSafe(Context c) { return syncNow(c); }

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
        if (!notifAccess(c)) return "알림 접근이 필요해요";
        long ok = prefs(c).getLong("lastOk", 0);
        int q = queueSize(c);
        return "문자 알림을 서버에 저장" + (ok > 0 ? " · 마지막 업로드 " + fmt(ok) : "") + (q > 0 ? " · 대기 " + q + "건" : "");
    }

    private static String fmt(long t) { return new SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(new Date(t)); }

    private static void doRefresh() { Runnable r = refresh; if (r != null) try { r.run(); } catch (Exception ignore) {} }

    static void openPanel(final Activity a, Runnable onChange) {
        refresh = onChange;
        if (!enabled(a)) askCode(a);
        else if (!notifAccess(a)) askAccess(a);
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
                .setMessage("문자 앱 알림이 뜰 때 그 알림의 발신자·내용·시각을 개인 서버에 자동 저장합니다(문자함은 읽지 않아요).\n관리자에게 받은 활성화 코드를 넣어야 켜집니다. 코드가 없으면 아무것도 올라가지 않아요.")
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
                                doRefresh();
                                if (notifAccess(a)) { Toast.makeText(a, "활성화됐어요", Toast.LENGTH_SHORT).show(); onReady(a); }
                                else askAccess(a);
                            } else Toast.makeText(a, code == 403 ? "코드가 맞지 않아요" : code == 503 ? "서버에 코드가 아직 설정되지 않았어요" : code <= 0 ? "인터넷 연결을 확인해 주세요" : "서버 오류(" + code + ")", Toast.LENGTH_LONG).show();
                        });
                    }, "sms-check").start();
                })
                .setNegativeButton("취소", null)
                .show();
    }

    /** 알림 접근 설정으로 보낸다(직접 설치한 앱은 Android 13+ 에서 '제한된 설정 허용'이 먼저 필요할 수 있음) */
    private static void askAccess(final Activity a) {
        new AlertDialog.Builder(a)
                .setTitle("알림 접근이 필요해요")
                .setMessage("문자 앱 알림에서 내용을 잡으려면 이 앱의 '알림 접근'을 켜 주세요.\n\n설정이 회색으로 막혀 있으면: 앱 정보 → 오른쪽 위 ⋮ → '제한된 설정 허용' 후 다시 켜 주세요.")
                .setPositiveButton("알림 접근 설정", (d, w) -> { try { a.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); } catch (Exception ignore) {} })
                .setNeutralButton("앱 정보", (d, w) -> { try { a.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName()))); } catch (Exception ignore) {} })
                .setNegativeButton("닫기", null)
                .show();
    }

    private static void onReady(final Activity a) {
        final Context ac = a.getApplicationContext();
        EX.execute(() -> { ensureJobs(ac); syncNow(ac); doRefresh(); });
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
        long ok = p.getLong("lastOk", 0);
        String err = p.getString("lastErr", "");
        String msg = "상태: 켜짐 (문자 앱 알림에서 저장)\n"
                + "마지막 업로드: " + (ok > 0 ? fmt(ok) : "아직 없음") + "\n"
                + "업로드 대기: " + queueSize(a) + "건 · 지금까지 보낸 건수: " + p.getLong("sentTotal", 0) + "\n"
                + (err.isEmpty() ? "" : "최근 오류: " + err + "\n")
                + "배터리 최적화 예외: " + (batt ? "예" : "아니요 (삼성 절전에서 늦어질 수 있어요)") + "\n\n"
                + "문자 앱 알림을 끄거나 '내용 숨기기'로 두면 저장되지 않아요.\n"
                + "삼성폰은 설정 → 배터리 → 백그라운드 사용 한도에서 이 앱을 '절전 예외 앱'에 넣어 두면 누락이 줄어요.";
        AlertDialog.Builder b = new AlertDialog.Builder(a).setTitle("문자 서버 저장").setMessage(msg)
                .setPositiveButton("지금 보내기", (d, w) -> {
                    Toast.makeText(a, "보내는 중…", Toast.LENGTH_SHORT).show();
                    final Context ac = a.getApplicationContext();
                    EX.execute(() -> {
                        ensureJobs(ac);
                        final boolean done = syncNow(ac);
                        final int q = queueSize(ac);
                        a.runOnUiThread(() -> { Toast.makeText(a, done && q == 0 ? "모두 저장됐어요" : "일부를 보내지 못했어요(대기 " + q + "건, 자동 재시도)", Toast.LENGTH_LONG).show(); doRefresh(); });
                    });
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
