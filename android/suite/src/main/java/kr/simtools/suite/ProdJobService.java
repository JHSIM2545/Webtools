package kr.simtools.suite;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SIM Assistant 의 AI 조사(상품 후보·상세): 앱을 닫거나 다른 화면으로 가도 계속 돌고, 끝나면 알림으로 알려 준다.
 * 화면(웹)이 SimBrief.jobStart() 로 요청을 맡기면 여기서 서버(assistant-prod)를 호출하고, 결과는 저장해 두었다가
 * 화면이 떠 있으면 바로 넘기고(SimBrief.jobTake), 아니면 알림을 띄운다. 알림을 누르면 SIM Assistant 가 열리며 결과가 대화에 나온다.
 * 조사 중에는 알림창에 '조사 중' 표시가 뜬다(안드로이드가 백그라운드 작업을 지키는 방법).
 */
public class ProdJobService extends Service {
    static final String BASE = "https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/";
    private static final String PREFS = "simjobs", CH_RUN = "job_run", CH_DONE = "job_done_sc2";
    private static final int ID_RUN = 1301;
    static volatile boolean vis = false;                                     // SIM Assistant 화면이 보이는 동안 true
    static final Map<Activity, Runnable> L = new ConcurrentHashMap<>();      // 떠 있는 화면에 '결과 왔다' 알리는 콜백
    private int running = 0;
    private final Object lock = new Object();

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static boolean start(Context c, String id, String url, String body, String meta, String label) {
        if (id == null || id.isEmpty() || url == null || !url.startsWith(BASE) || body == null) return false;
        String path;
        try {
            java.io.File f = new java.io.File(c.getCacheDir(), "job_" + id.replaceAll("[^A-Za-z0-9_]", "") + ".json");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f); fo.write(body.getBytes("UTF-8")); fo.close(); path = f.getAbsolutePath();
        } catch (Exception e) { return false; }
        Intent i = new Intent(c, ProdJobService.class).putExtra("id", id).putExtra("url", url).putExtra("bodyPath", path)
                .putExtra("meta", meta == null ? "{}" : meta).putExtra("label", label == null ? "" : label);
        try { if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i); return true; } catch (Exception e) { return false; }
    }

    /** 끝난 결과들(JSON 배열 문자열)을 돌려주고 비운다. 같은 결과의 완료 알림도 지운다 */
    static synchronized String take(Context c) {
        SharedPreferences p = prefs(c);
        String s = p.getString("list", "[]");
        p.edit().putString("list", "[]").apply();
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            JSONArray a = new JSONArray(s);
            for (int k = 0; k < a.length(); k++) nm.cancel(a.getJSONObject(k).optString("id").hashCode());
        } catch (Exception ignore) {}
        return s;
    }

    private static synchronized void save(Context c, JSONObject o) {
        try {
            JSONArray old = new JSONArray(prefs(c).getString("list", "[]")), out = new JSONArray();
            long now = System.currentTimeMillis();
            for (int k = Math.max(0, old.length() - 9); k < old.length(); k++) { JSONObject x = old.getJSONObject(k); if (now - x.optLong("at") < 2 * 86400000L) out.put(x); }
            out.put(o);
            prefs(c).edit().putString("list", out.toString()).apply();
        } catch (Exception ignore) {}
    }

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH_RUN) == null) { NotificationChannel r = new NotificationChannel(CH_RUN, "AI 조사 진행 중", NotificationManager.IMPORTANCE_LOW); r.setDescription("AI가 조사하는 동안 표시돼요"); nm.createNotificationChannel(r); }
        SoCoolSound.channel(c, CH_DONE, "AI 조사 완료", NotificationManager.IMPORTANCE_HIGH, "AI 조사가 끝나면 알려 줘요", "job_done");
    }

    static PendingIntent open(Context c) {
        Intent i = new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, 8201, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static Notification.Builder nb(Context c, String ch) { return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, ch) : new Notification.Builder(c); }
    static final String RUN = CH_RUN, DONE = CH_DONE;

    @Override
    public int onStartCommand(Intent in, int flags, int startId) {
        if (in == null || in.getStringExtra("id") == null) { stopSelf(); return START_NOT_STICKY; }
        channels(this);
        final String id = in.getStringExtra("id"), url = in.getStringExtra("url"), bodyPath = in.getStringExtra("bodyPath"), meta = in.getStringExtra("meta"), label = in.getStringExtra("label");
        synchronized (lock) { running++; }
        final String title = label == null || label.isEmpty() ? "AI 작업" : label;
        Notification n = nb(this, CH_RUN).setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(running > 1 ? "AI가 " + running + "건을 처리하고 있어요" : title)
                .setContentText(running > 1 ? "앱을 닫아도 계속돼요" : "처리하는 중… 앱을 닫아도 계속돼요")
                .setOngoing(true).setOnlyAlertOnce(true).setWhen(System.currentTimeMillis()).setUsesChronometer(true).setProgress(0, 0, true).setContentIntent(open(this)).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC); else startForeground(ID_RUN, n);
        new Thread(new Runnable() {
            @Override public void run() {
                int code = 0; String resp = "";
                try {
                    HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
                    h.setRequestMethod("POST"); h.setDoOutput(true); h.setConnectTimeout(15000); h.setReadTimeout(75000);
                    h.setRequestProperty("Content-Type", "application/json");
                    java.io.File bf = new java.io.File(bodyPath); byte[] bb = new byte[(int) bf.length()]; java.io.FileInputStream fi = new java.io.FileInputStream(bf); int off = 0, rd; while (off < bb.length && (rd = fi.read(bb, off, bb.length - off)) > 0) off += rd; fi.close(); bf.delete();
                    OutputStream os = h.getOutputStream(); os.write(bb); os.close();
                    code = h.getResponseCode();
                    InputStream is = code >= 400 ? h.getErrorStream() : h.getInputStream();
                    if (is != null) { ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int r; while ((r = is.read(b)) > 0 && bo.size() < 400000) bo.write(b, 0, r); resp = bo.toString("UTF-8"); is.close(); }
                } catch (Throwable e) { code = 0; resp = ""; }
                deliver(ProdJobService.this, id, meta, label, code, resp);
                synchronized (lock) { running--; if (running <= 0) { running = 0; stopForeground(true); stopSelf(); } }
            }
        }).start();
        return START_NOT_STICKY;
    }

    /** 끝난 작업 결과를 저장하고, 떠 있는 화면에 알리고, 화면이 안 보이면 완료 알림을 띄운다 */
    static void deliver(Context c, String id, String meta, String label, int code, String resp) {
        try {
            JSONObject o = new JSONObject().put("id", id).put("meta", meta).put("code", code).put("resp", resp).put("at", System.currentTimeMillis());
            save(c, o);
            for (Runnable r : L.values()) { try { r.run(); } catch (Throwable ignore) {} }   // 떠 있는 화면이 있으면 바로 가져가게
            // 기억 정리(assistant-mem)는 조용한 뒷정리다 — 결과가 와도 알림을 띄우지 않는다(실패해도 앱이 다시 시도한다)
            boolean quiet = false; try { quiet = "assistant-mem".equals(new JSONObject(meta).optString("fn")); } catch (Throwable ignore) {}
            if (!vis && !quiet) done(c, id, label, code, resp);
        } catch (Throwable ignore) {}
    }

    static void done(Context c, String id, String label, int code, String resp) {
        String text; boolean okk = false;
        try {
            JSONObject j = new JSONObject(resp);
            if (j.optBoolean("none")) return;   // 상품 요청이 아니면 알림 없이 화면이 일반 대화로 이어 간다
            okk = code == 200 && (!j.has("ok") || j.optBoolean("ok")) && !j.has("error");
            if (okk) {
                text = j.optString("title", ""); if (text.isEmpty()) text = j.optString("summary", ""); if (text.isEmpty()) text = j.optString("text", ""); if (text.isEmpty()) text = j.optString("answer", "");
                text = text.replaceFirst("^(?i)SAY\\s*:\\s*", "");
                if (text.matches("(?is)^CMD\\s*:.*")) text = "요청을 이해했어요. 눌러서 확인해 보세요";
                if (text.isEmpty()) text = "결과를 확인해 보세요";
            } else { text = j.optString("text", ""); if (text.isEmpty()) text = "눌러서 다시 시도해 보세요"; }
        } catch (Throwable e) { text = "눌러서 다시 시도해 보세요"; }
        if (text.length() > 160) text = text.substring(0, 160) + "…";
        text = (okk ? "완료됨 · " : "끝내지 못했어요 · ") + text;
        Notification n = nb(c, CH_DONE).setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(label == null || label.isEmpty() ? "AI 작업" : label)
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(open(c)).setDefaults(Notification.DEFAULT_ALL).build();
        try { ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(id.hashCode(), n); } catch (Throwable ignore) {}
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
