package kr.simtools.homebot;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

/** 화면이 뒤로 가거나 닫혀도 TV 리모컨 광고·연결을 유지하는 포그라운드 서비스 */
public class TvKeepAliveService extends Service {
    static final String ACTION_OFF = "kr.simtools.homebot.TV_OFF";
    private static final String CHANNEL = "tv_keep";
    private static final int NOTE_ID = 71;
    private static final long WATCH_MS = 25000;

    static volatile boolean alive = false;
    static volatile boolean stopping = false;     // 끄기·앱 종료 중에는 재시작을 예약하지 않는다

    private final Handler h = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock lock;
    private boolean receiving = false;

    private final Runnable watch = new Runnable() {
        @Override public void run() {
            TvCore.get(TvKeepAliveService.this).watchdog();
            h.postDelayed(this, WATCH_MS);
        }
    };

    private final BroadcastReceiver bt = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            TvCore.get(c).onAdapter(i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR));
        }
    };

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        TvCore core = TvCore.get(this);
        boolean fg = goForeground();                  // 5초 안에 가장 먼저
        if (intent != null && ACTION_OFF.equals(intent.getAction())) {
            core.userStop();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!fg || !core.want() || !TvCore.granted(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!alive) {
            alive = true;
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homebot:tv");
                lock.setReferenceCounted(false);
                lock.acquire();                       // 서비스가 사는 동안
            } catch (Exception e) { /* 무시 */ }
            IntentFilter f = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(bt, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(bt, f);
            receiving = true;
            h.postDelayed(watch, WATCH_MS);
        }
        h.post(() -> { if (alive && core.want()) core.watchStart(); });
        return START_STICKY;
    }

    private boolean goForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "TV 리모컨 연결", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            PendingIntent off = PendingIntent.getService(this, 1, new Intent(this, TvKeepAliveService.class).setAction(ACTION_OFF),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentTitle("홈봇 TV 리모컨 연결 유지 중")
                    .setContentIntent(tap)
                    .setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "끄기", off).build())
                    .build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTE_ID, n);
            return true;
        } catch (Exception e) {
            return false;       // 권한이 없거나 백그라운드 시작이 막힌 경우
        }
    }

    @Override
    public void onTaskRemoved(Intent root) {
        if (!stopping && TvCore.get(this).want()) scheduleRestart(this);     // 시스템이 정리해도 다시 띄운다
        super.onTaskRemoved(root);
    }

    private static PendingIntent restartIntent(Context c) {
        return PendingIntent.getForegroundService(c, 2, new Intent(c, TvKeepAliveService.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 배터리 최적화 제외가 아니면 시스템이 백그라운드 시작을 막을 수 있다 */
    private static void scheduleRestart(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 2000, restartIntent(c));
        } catch (Exception e) { /* 무시 */ }
    }

    static void cancelRestart(Context c) {
        try { ((AlarmManager) c.getSystemService(Context.ALARM_SERVICE)).cancel(restartIntent(c)); } catch (Exception e) { /* 무시 */ }
    }

    @Override
    public void onDestroy() {
        alive = false;
        h.removeCallbacksAndMessages(null);
        if (receiving) { try { unregisterReceiver(bt); } catch (Exception e) { /* 무시 */ } receiving = false; }
        try { if (lock != null && lock.isHeld()) lock.release(); } catch (Exception e) { /* 무시 */ }
        super.onDestroy();
    }
}
