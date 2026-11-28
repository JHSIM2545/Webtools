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
        final long at = in.getLongExtra("at", 0);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (ACTION.equals(act)) {
                        if (!fg && (at == 0 || System.currentTimeMillis() - at < 10 * 60000L)) ring(ctx, title == null ? "알람" : title, sub == null ? "" : sub);
                    }
                    scheduleAll(ctx);      // 지난 것은 빼고 남은 것을 다시 맞춘다 (재부팅·앱 업데이트 후에도 이 경로)
                } catch (Throwable ignore) {
                } finally { pr.finish(); }
            }
        }).start();
    }

    private static PendingIntent pi(Context c, int idx, String title, String sub, long at) {
        Intent i = new Intent(c, AlarmReceiver.class).setAction(ACTION).putExtra("title", title).putExtra("sub", sub).putExtra("at", at);
        return PendingIntent.getBroadcast(c, RC_BASE + idx, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static JSONObject cfg(Context c) {
        try { return new JSONObject(prefs(c).getString("cfg", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    /** 저장된 목록 {sound, items:[{at(ms), title, sub}]} 의 지나지 않은 항목을 시스템 알람으로 맞춘다 */
    static void scheduleAll(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        for (int i = 0; i < MAX; i++) am.cancel(pi(c, i, "", "", 0));
        JSONArray items = cfg(c).optJSONArray("items");
        if (items == null) return;
        PendingIntent show = PendingIntent.getActivity(c, 8100, new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        long now = System.currentTimeMillis(); int n = 0;
        for (int i = 0; i < items.length() && n < MAX; i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null || o.optLong("at") <= now + 500) continue;
            PendingIntent p = pi(c, n++, o.optString("title", "알람"), o.optString("sub", ""), o.optLong("at"));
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

    static void ring(Context c, String title, String sub) {
        channel(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Intent open = new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 8101, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent off = PendingIntent.getBroadcast(c, 8102, new Intent(c, AlarmReceiver.class).setAction(ACT_STOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, CH) : new android.app.Notification.Builder(c);
        nb.setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle(title).setContentText(sub.isEmpty() ? "SIM Assistant" : sub)
                .setCategory(android.app.Notification.CATEGORY_ALARM).setContentIntent(tap).setDeleteIntent(off).setAutoCancel(true).setOngoing(false)
                .addAction(new android.app.Notification.Action.Builder(null, "끄기", off).build());
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(android.app.Notification.PRIORITY_HIGH);
        try { nm.notify(NID, nb.build()); } catch (Exception ignore) {}
        stop = false;
        String sid = cfg(c).optString("sound", "");
        Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        int times = Math.max(1, Math.min(20, cfg(c).optInt("repeat", 6))); boolean vib = cfg(c).optBoolean("vib", true);
        for (int k = 0; k < times && !stop; k++) {       // 알림음을 설정한 횟수만큼 반복(끄기·알림 지우기로 멈춤)
            try { if (v != null && vib) { if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 400, 200, 400}, -1)); else v.vibrate(new long[]{0, 400, 200, 400}, -1); } } catch (Exception ignore) {}
            BriefReceiver.play(c, sid, false);
            for (int w = 0; w < 12 && !stop; w++) { try { Thread.sleep(100); } catch (InterruptedException e) { return; } }
        }
    }
}
