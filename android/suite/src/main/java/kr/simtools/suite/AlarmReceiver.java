package kr.simtools.suite;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * SIM Assistant 알람·일정 알림: 앱이 꺼져 있어도 울린다(SIM Brief 와 같은 방식 — 시스템 알람에 맞춰 두고, 알림음도 SIM Brief 에서 고른 소리).
 * 화면(웹)이 SimBrief.setAlarms() 로 다음 알림 목록을 넘기면 여기서 맞춘다. 앱이 화면에 떠 있을 때는 웹이 직접 울리므로 건너뛴다.
 */
public final class AlarmReceiver extends BroadcastReceiver {
    static final String ACTION = "kr.simtools.assistant.ALARM", ACT_STOP = "kr.simtools.assistant.STOP";
    private static final String PREFS = "simalarm", CH = "assist_alarm_v1";
    private static final int RC_BASE = 8000, MAX = 60, NID = 8001;
    static volatile boolean fg = false;     // 앱 화면이 보이는 동안 true
    private static volatile boolean stop = false;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    @Override
    public void onReceive(final Context ctx, final Intent in) {
        final String act = in == null ? null : in.getAction();
        if (act == null) return;
        if (ACT_STOP.equals(act)) {
            stop = true;
            try { ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NID); } catch (Exception ignore) {}
            return;
        }
        final PendingResult pr = goAsync();
        final String title = in.getStringExtra("title"), sub = in.getStringExtra("sub");
        final long at = in.getLongExtra("at", 0); final boolean quiet = in.getBooleanExtra("q", false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (ACTION.equals(act)) {
                        if (quiet) { if (at == 0 || System.currentTimeMillis() - at < 60 * 60000L) agenda(ctx, title == null ? "일정" : title, sub == null ? "" : sub, at); }   // 아침 일정 요약 같은 조용한 알림(반복음 없음)
                        else if (fg) diag(ctx, "앱 화면이 켜져 있어 폰 알람 생략(앱 안에서 울림)");
                        else if (at == 0 || System.currentTimeMillis() - at < 10 * 60000L) ring(ctx, title == null ? "알람" : title, sub == null ? "" : sub, at);
                    }
                    scheduleAll(ctx);      // 지난 것은 빼고 남은 것을 다시 맞춘다 (재부팅·앱 업데이트 후에도 이 경로)
                } catch (Throwable ignore) {
                } finally { pr.finish(); }
            }
        }).start();
    }

    private static PendingIntent pi(Context c, int idx, String title, String sub, long at, boolean quiet) {
        Intent i = new Intent(c, AlarmReceiver.class).setAction(ACTION).putExtra("title", title).putExtra("sub", sub).putExtra("at", at).putExtra("q", quiet);
        return PendingIntent.getBroadcast(c, RC_BASE + idx, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static JSONObject cfg(Context c) {
        try { return new JSONObject(prefs(c).getString("cfg", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    /** 저장된 목록 {sound, items:[{at(ms), title, sub}]} 의 지나지 않은 항목을 시스템 알람으로 맞춘다 */
    static void scheduleAll(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        for (int i = 0; i < MAX; i++) am.cancel(pi(c, i, "", "", 0, false));
        JSONArray items = cfg(c).optJSONArray("items");
        if (items == null) return;
        PendingIntent show = PendingIntent.getActivity(c, 8100, new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long now = System.currentTimeMillis(); int n = 0;
        for (int i = 0; i < items.length() && n < MAX; i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null || o.optLong("at") <= now + 500) continue;
            PendingIntent p = pi(c, n++, o.optString("title", "알람"), o.optString("sub", ""), o.optLong("at"), o.optBoolean("quiet", false));
            try { am.setAlarmClock(new AlarmManager.AlarmClockInfo(o.optLong("at"), show), p); }   // 절전(Doze) 중에도 정시에 울린다
            catch (Exception e) { try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, o.optLong("at"), p); } catch (Exception ignore) {} }
        }
    }

    private static void channel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "SIM Assistant 알람·일정", NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(null, null);   // 소리는 SIM Brief 알림음을 직접 재생
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
    }

    /** 아침 일정 요약처럼 울리지 않는 일반 알림(소리는 시스템 기본, 반복 없음) */
    static void agenda(Context c, String title, String sub, long at) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("assist_agenda_v1") == null) nm.createNotificationChannel(new NotificationChannel("assist_agenda_v1", "SIM Assistant 일정 요약", NotificationManager.IMPORTANCE_DEFAULT));
        Intent open = new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 8103, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, "assist_agenda_v1") : new android.app.Notification.Builder(c);
        String first = sub.contains("\n") ? sub.substring(0, sub.indexOf('\n')) : sub;
        nb.setSmallIcon(android.R.drawable.ic_menu_my_calendar).setContentTitle(title).setContentText(first).setStyle(new android.app.Notification.BigTextStyle().bigText(sub)).setAutoCancel(true).setContentIntent(tap);
        try { nm.notify(8200 + (int) ((at / 60000L) % 500L), nb.build()); } catch (Exception ignore) { /* 무시 */ }
    }

    /** 알람 화면을 이미 보여 줬다는 표시(최근 시각 몇 개만) */
    static void ack(Context c, long at) {
        try { org.json.JSONArray a = new org.json.JSONArray(prefs(c).getString("ack", "[]")), n = new org.json.JSONArray(); for (int i = Math.max(0, a.length() - 20); i < a.length(); i++) n.put(a.getLong(i)); n.put(at); prefs(c).edit().putString("ack", n.toString()).apply(); } catch (Exception ignore) {}
    }
    static boolean acked(Context c, long at) {
        try { org.json.JSONArray a = new org.json.JSONArray(prefs(c).getString("ack", "[]")); for (int i = 0; i < a.length(); i++) if (Math.abs(a.getLong(i) - at) < 120000L) return true; } catch (Exception ignore) {}
        return false;
    }
    /** N분 뒤 같은 알람을 다시 울린다 */
    static void snooze(Context c, String title, String sub, int min) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE); long at = System.currentTimeMillis() + min * 60000L;
            Intent i = new Intent(c, AlarmReceiver.class).setAction(ACTION).putExtra("title", title).putExtra("sub", sub).putExtra("at", at).putExtra("q", false);
            PendingIntent p = PendingIntent.getBroadcast(c, 8300, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent show = PendingIntent.getActivity(c, 8100, new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, show), p);
        } catch (Throwable ignore) {}
    }
    /** 전체 화면 알림 권한(안드로이드 14+는 사용자가 허용해야 함). 이전 버전은 항상 true */
    static boolean fsOk(Context c) {
        try { if (Build.VERSION.SDK_INT >= 34) return ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).canUseFullScreenIntent(); } catch (Throwable ignore) {}
        return true;
    }


    /** 기기의 시스템 알람음(없으면 벨소리·알림음 순)을 알람 볼륨으로 울린다. preview 면 3초만, 아니면 maxMs 또는 stop 까지 */
    static void sysTone(Context c, boolean preview, long maxMs) {
        android.media.Ringtone r = null;
        try {
            Uri u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM);
            if (u == null) u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE);
            if (u == null) u = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION);
            r = android.media.RingtoneManager.getRingtone(c, u); if (r == null) return;
            r.setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            if (Build.VERSION.SDK_INT >= 28) r.setLooping(true);
            long end = System.currentTimeMillis() + (preview ? 3000L : maxMs);
            r.play();
            while ((preview || !stop) && System.currentTimeMillis() < end) {
                try { Thread.sleep(150); } catch (InterruptedException e) { break; }
                if (Build.VERSION.SDK_INT < 28 && !r.isPlaying()) r.play();
            }
        } catch (Throwable ignore) {
        } finally { try { if (r != null) r.stop(); } catch (Throwable ignore) {} }
    }
    /** 웹 화면의 끄기·다시 알림: 울림·알림을 멈추고, 이 알람은 처리됐다고 표시한다 */
    static void toneOn(final Context c) { stop = false; new Thread(new Runnable() { @Override public void run() { sysTone(c, false, 120000L); } }).start(); }
    static void toneOff() { stop = true; }
    static void dismiss(Context c, long at) {
        stop = true;
        try { ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NID); } catch (Exception ignore) {}
        if (at > 0) ack(c, at);
    }

    static void diag(Context c, String m) { try { prefs(c).edit().putString("diag", new java.text.SimpleDateFormat("M/d HH:mm:ss", java.util.Locale.KOREA).format(new java.util.Date()) + " " + m).apply(); } catch (Throwable ignore) {} }
    static void ring(Context c, String title, String sub, long at) {
        channel(c);
        diag(c, "울림 시작 · 전체화면알림허용=" + fsOk(c) + " · 알림허용=" + (Build.VERSION.SDK_INT < 24 || ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).areNotificationsEnabled()));
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Intent open = new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 8101, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent off = PendingIntent.getBroadcast(c, 8102, new Intent(c, AlarmReceiver.class).setAction(ACT_STOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, CH) : new android.app.Notification.Builder(c);
        nb.setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle(title).setContentText(sub.isEmpty() ? "SIM Assistant" : sub)
                .setCategory(android.app.Notification.CATEGORY_ALARM).setContentIntent(tap).setDeleteIntent(off).setAutoCancel(true).setOngoing(false)
                .addAction(new android.app.Notification.Action.Builder(null, "끄기", off).build());
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(android.app.Notification.PRIORITY_HIGH);
        Intent ringUi = new Intent(c, AlarmRingActivity.class).putExtra("title", title).putExtra("sub", sub).putExtra("at", at == 0 ? System.currentTimeMillis() : at).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent full = PendingIntent.getActivity(c, 8104, ringUi, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        nb.setFullScreenIntent(full, true);   // 화면이 꺼졌거나 잠겼을 때, 앱이 꺼져 있어도 알람 화면을 전체 화면으로 띄운다
        try { nm.notify(NID, nb.build()); } catch (Exception ignore) {}
        try { c.startActivity(ringUi); diag(c, "울림 · 알람 화면 실행 요청함"); } catch (Throwable e) { diag(c, "울림 · 알람 화면 실행 막힘(" + e.getClass().getSimpleName() + ") → 전체화면 알림에 의존"); }
        stop = false;
        String sid = cfg(c).optString("sound", ""); if (cfg(c).optInt("v", 1) < 2) sid = "sys";   // 이전 버전 설정(알림음·심툴즈 음성)이 남아 있어도 알람은 시스템 알람음
        Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        int times = Math.max(1, Math.min(20, cfg(c).optInt("repeat", 6))); boolean vib = cfg(c).optBoolean("vib", true);
        if (sid.isEmpty() || "sys".equals(sid)) {   // 기본: 알림톡 같은 알림음이 아니라 기기의 시스템 알람음
            if (v != null && vib) { try { if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 500, 300, 500, 300, 500}, -1)); else v.vibrate(new long[]{0, 500, 300, 500, 300, 500}, -1); } catch (Exception ignore) {} }
            sysTone(c, false, Math.min(120000L, times * 8000L)); return;
        }
        for (int k = 0; k < times && !stop; k++) {       // 알림음을 설정한 횟수만큼 반복(끄기·알림 지우기로 멈춤)
            try { if (v != null && vib) { if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400}, -1)); else v.vibrate(new long[]{0, 400, 200, 400}, -1); } } catch (Exception ignore) {}
            BriefReceiver.play(c, sid, false);
            for (int w = 0; w < 12 && !stop; w++) { try { Thread.sleep(100); } catch (InterruptedException e) { return; } }
        }
    }
}
