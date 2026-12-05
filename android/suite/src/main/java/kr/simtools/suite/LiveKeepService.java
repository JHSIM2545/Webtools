package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * 쏘쿨 음성 대화(Live) 유지: 화면이 꺼지거나 다른 앱을 써도 마이크·연결이 끊기지 않게 앱을 붙잡는다.
 * 알림에 "음성 대화 중"이 계속 표시되고, 알림을 누르면 쏘쿨로 돌아온다. 대화를 끝내면 사라진다.
 */
public class LiveKeepService extends Service {
    private static final String CH = "live_keep";
    private static final int ID = 1305;
    private PowerManager.WakeLock wl;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH, "음성 대화", NotificationManager.IMPORTANCE_LOW));
            Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(this, CH).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("쏘쿨 음성 대화 중").setContentText("누르면 쏘쿨로 돌아가요").setOngoing(true).setContentIntent(pi).build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            else startForeground(ID, n);
            if (wl == null) { PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE); wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "socool:live"); wl.setReferenceCounted(false); }
            if (!wl.isHeld()) wl.acquire(3 * 60 * 60 * 1000L);   // 안전장치: 최대 3시간
        } catch (Throwable e) { stopSelf(); }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable e) { /* 무시 */ }
        super.onDestroy();
    }
}
