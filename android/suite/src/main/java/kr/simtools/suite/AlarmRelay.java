package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * 폰 시계 알람이 울리는 순간 그 알림을 잡아, 샤오미 Mi Fitness(레드미워치6)가 거르지 않는 일반 알림(CATEGORY_MESSAGE)으로
 * 쏘쿨이 대신 다시 보낸다. 폰 시계 알람 소리와 겹치지 않도록 이 알림은 무음·진동만 한다.
 */
final class AlarmRelay {
    private AlarmRelay() {}

    private static final String CH = "alarm_relay";
    private static final int NID = 44210;            // 매번 같은 번호로 갱신해 알림창에 쌓이지 않게
    private static final long MAX_AGE = 30_000L;     // 30초 이상 지난 알림(재연결 시점 등)은 무시
    private static final long DEDUPE_MS = 60_000L;   // 같은 알림 60초 중복 방지
    private static final String[] CLOCK_PKGS = {
            "com.sec.android.app.clockpackage",   // 삼성 시계
            "com.google.android.deskclock",       // 구글 시계
            "com.android.deskclock"               // 기본 시계
    };
    // 알람이 아니라 예정·다시 알림·타이머·스톱워치 같은 부수 알림은 거른다
    private static final String[] SKIP_WORDS = {
            "예정", "곧 울", "곧 알람", "다시 알림", "미룬 알람", "알람이 꺼", "놓친 알람", "부재중",
            "upcoming", "snoozed", "missed", "dismissed", "timer", "타이머", "스톱워치", "stopwatch"
    };
    private static final Map<String, Long> RECENT = new HashMap<>();

    /** KakaoListener.onNotificationPosted 에서 호출. 무슨 일이 있어도 예외를 밖으로 내보내지 않는다 */
    static void onNotification(Context ctx, StatusBarNotification sbn) {
        try {
            if (ctx == null || sbn == null) return;
            String pkg = sbn.getPackageName();
            if (pkg == null) return;
            if (ctx.getPackageName().equals(pkg)) return;   // 내가 보낸 알림은 무시(무한 반복 차단)
            Notification n = sbn.getNotification();
            if (n == null) return;

            boolean clock = false;
            for (String p : CLOCK_PKGS) if (p.equals(pkg)) { clock = true; break; }
            if (!clock && !Notification.CATEGORY_ALARM.equals(n.category)) return;   // 시계 알람만

            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;   // 요약 알림 무시

            Bundle x = n.extras;
            String title = str(x, Notification.EXTRA_TITLE);
            String text = str(x, Notification.EXTRA_TEXT);
            String big = str(x, Notification.EXTRA_BIG_TEXT);
            String all = (title + " " + text + " " + big).toLowerCase(Locale.KOREA);
            for (String w : SKIP_WORDS) if (all.contains(w)) return;

            long now = System.currentTimeMillis();
            long posted = sbn.getPostTime();
            if (posted <= 0 || now - posted > MAX_AGE) return;   // 오래된 알림 무시

            // 60초 중복 방지(같은 pkg|제목|내용)
            String key = pkg + "|" + title + "|" + text;
            synchronized (RECENT) {
                Long last = RECENT.get(key);
                if (last != null && now - last < DEDUPE_MS) return;
                RECENT.put(key, now);
                if (RECENT.size() > 50) {
                    for (Iterator<Map.Entry<String, Long>> it = RECENT.entrySet().iterator(); it.hasNext(); ) {
                        if (now - it.next().getValue() >= DEDUPE_MS) it.remove();
                    }
                    while (RECENT.size() > 50) {
                        Iterator<String> it = RECENT.keySet().iterator();
                        if (!it.hasNext()) break;
                        it.next();
                        it.remove();
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.areNotificationsEnabled()) return;

            if (nm.getNotificationChannel(CH) == null) {
                NotificationChannel ch = new NotificationChannel(CH, "워치 알람 전달", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("폰 시계 알람이 울리면 레드미워치로 전달합니다");
                ch.setSound(null, null);      // 폰 시계 알람 소리와 겹치지 않게 무음
                ch.enableVibration(true);     // 진동으로 알린다
                nm.createNotificationChannel(ch);
            }

            String outTitle = (title.isEmpty() || "알람".equals(title)) ? "⏰ 알람" : "⏰ " + title;
            String outText = !text.isEmpty() ? text : (!big.isEmpty() ? big : "폰 알람이 울리고 있습니다");
            PendingIntent tap = tapIntent(ctx, pkg);
            Notification.Builder b = new Notification.Builder(ctx, CH)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(outTitle)
                    .setContentText(outText)
                    .setStyle(new Notification.BigTextStyle().bigText(outText))
                    .setCategory(Notification.CATEGORY_MESSAGE)   // Mi Fitness가 거르지 않는 일반 메시지 분류
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(false)
                    .setShowWhen(true)
                    .setWhen(now)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(tap);
            nm.notify(NID, b.build());
        } catch (Throwable ignore) { /* 알림을 다시 보내지 못해도 앱 동작에는 영향 없음 */ }
    }

    /** 탭하면 해당 시계 앱을 연다. 찾지 못하면 쏘쿨을 연다 */
    private static PendingIntent tapIntent(Context ctx, String pkg) {
        try {
            Intent open = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (open != null) {
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                return PendingIntent.getActivity(ctx, 9421, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
        } catch (Exception ignore) { /* 아래 쏘쿨 열기로 */ }
        Intent open = new Intent(ctx, MainActivity.class).setData(Uri.parse("simtools://tool/assistant"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, 9421, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static String str(Bundle x, String k) {
        CharSequence s = x == null ? null : x.getCharSequence(k);
        return s == null ? "" : s.toString().trim();
    }
}
