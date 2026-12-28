package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * 폰 시계 알람이 울리는 순간 그 알림을 잡아, 샤오미 Mi Fitness(레드미워치6)가 거르지 않는 일반 알림(CATEGORY_MESSAGE)으로
 * 쏘쿨이 대신 다시 보낸다. 폰 시계 알람 소리와 겹치지 않도록 이 알림은 무음·진동만 한다.
 *
 * 레드미워치6(Mi Fitness)은 일반 앱 알림에 답장·커스텀 버튼을 띄우지 못하지만, 워치에서 알림을 지우면(Dismiss·왼쪽으로 밀기)
 * 블루투스로 연결된 폰의 알림도 함께 지워진다. 그래서 이 알림의 deleteIntent 와 onNotificationRemoved 를 이용해
 * 워치에서 지운 순간 원본 시계 알람의 '해제' 액션(PendingIntent)을 대신 보내 알람을 끈다.
 */
final class AlarmRelay {
    private AlarmRelay() {}

    static final String GUIDE = "워치에서 이 알림을 지우면 폰 알람도 꺼집니다";
    private static final String CH = "alarm_relay";
    static final int NID = 44210;                    // 매번 같은 번호로 갱신해 알림창에 쌓이지 않게
    private static final long MAX_AGE = 30_000L;     // 30초 이상 지난 알림(재연결 시점 등)은 무시
    private static final long DEDUPE_MS = 60_000L;   // 같은 알림 60초 중복 방지
    private static final long DISMISS_WINDOW_MS = 10 * 60_000L;   // 울린 지 10분 안의 활성 알람만 해제 시도
    private static final int REQ_TAP = 9421, REQ_DISMISS = 9422, REQ_SNOOZE = 9423;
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
    // 원본 알람 알림 버튼 글자로 해제·다시 알림을 구분한다. '다시/미루/연기/스누즈/snooze'가 든 버튼은 해제가 아니다
    private static final String[] DISMISS_WORDS = {
            "해제", "끄기", "종료", "중지", "닫기", "dismiss", "stop", "turn off", "off"
    };
    private static final String[] SNOOZE_WORDS = {"다시", "미루", "연기", "스누즈", "snooze"};

    private static final Map<String, Long> RECENT = new HashMap<>();

    // 현재 중계한 알람 한 건의 원본 알람 해제·다시 알림 수단(한 번에 울리는 알람 기준)
    private static final Object LOCK = new Object();
    private static PendingIntent dismissIntent;        // 원본 알람의 '해제' 액션
    private static PendingIntent snoozeIntent;         // 원본 알람의 '다시 알림' 액션
    private static PendingIntent fallbackDeleteIntent; // 명시적 해제 액션이 없을 때 보조로 쓸 원본 n.deleteIntent
    private static String origKey;                     // 원본 시계 알람 알림의 키
    private static long relayedAt;                     // 중계한 시각
    private static boolean dismissed;                  // 이번 알람은 이미 해제·다시 알림 처리함
    // AlarmRelay 가 스스로 NID 알림을 지울 때 세운다 — onNotificationRemoved 가 사용자 해제로 오인하지 않게
    private static volatile boolean selfCanceling;
    private static volatile long selfCancelAt;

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

            // 원본 알람의 해제·다시 알림 액션을 찾아 둔다(워치에서 알림을 지우면 이 액션을 대신 보낸다)
            PendingIntent[] acts = findActions(n);   // {해제, 다시 알림}
            synchronized (LOCK) {
                origKey = sbn.getKey();
                relayedAt = now;
                dismissed = false;
                dismissIntent = acts[0];
                snoozeIntent = acts[1];
                fallbackDeleteIntent = n.deleteIntent;
            }

            String outTitle = (title.isEmpty() || "알람".equals(title)) ? "⏰ 알람" : "⏰ " + title;
            String outText = !text.isEmpty() ? text : (!big.isEmpty() ? big : "폰 알람이 울리고 있습니다");
            String body = outText + "\n" + GUIDE;
            PendingIntent tap = tapIntent(ctx, pkg);
            PendingIntent delPi = receiverPi(ctx, REQ_DISMISS, AlarmRelayReceiver.ACTION_DISMISS);
            Notification.Builder b = new Notification.Builder(ctx, CH)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setContentTitle(outTitle)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setCategory(Notification.CATEGORY_MESSAGE)   // Mi Fitness가 거르지 않는 일반 메시지 분류
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(false)
                    .setShowWhen(true)
                    .setWhen(now)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(tap)
                    .setDeleteIntent(delPi);   // 폰·워치에서 알림을 지우면 원본 알람 해제

            // 폰이나 액션 버튼을 지원하는 기기용 버튼. 레드미워치6(Mi Fitness)은 일반 알림의 버튼을 띄우지 못한다
            Notification.Action btnOff = null, btnSnooze = null;
            if (acts[0] != null) {
                btnOff = new Notification.Action.Builder(
                        Icon.createWithResource(ctx, android.R.drawable.ic_lock_idle_alarm),
                        "알람 끄기", delPi).build();
            }
            if (acts[1] != null) {
                btnSnooze = new Notification.Action.Builder(
                        Icon.createWithResource(ctx, android.R.drawable.ic_popup_reminder),
                        "다시 알림", receiverPi(ctx, REQ_SNOOZE, AlarmRelayReceiver.ACTION_SNOOZE)).build();
            }
            if (btnOff != null || btnSnooze != null) {
                Notification.WearableExtender wear = new Notification.WearableExtender();
                if (btnOff != null) { b.addAction(btnOff); wear.addAction(btnOff); }
                if (btnSnooze != null) { b.addAction(btnSnooze); wear.addAction(btnSnooze); }
                b.extend(wear);   // 웨어러블 기기의 알림 화면에도 같은 버튼
            }
            nm.notify(NID, b.build());
        } catch (Throwable ignore) { /* 알림을 다시 보내지 못해도 앱 동작에는 영향 없음 */ }
    }

    /** 원본 알람 알림의 버튼(Notification.actions·WearableExtender.getActions())에서 {해제, 다시 알림} PendingIntent 를 찾는다 */
    private static PendingIntent[] findActions(Notification n) {
        PendingIntent[] found = {null, null};
        try {
            if (n.actions != null) for (Notification.Action a : n.actions) scanAction(a, found);
        } catch (Throwable ignore) {}
        try {
            for (Notification.Action a : new Notification.WearableExtender(n).getActions()) scanAction(a, found);
        } catch (Throwable ignore) {}
        return found;
    }

    private static void scanAction(Notification.Action a, PendingIntent[] found) {
        if (a == null || a.actionIntent == null) return;
        CharSequence cs = a.title;
        String label = cs == null ? "" : cs.toString().trim().toLowerCase(Locale.KOREA);
        if (label.isEmpty()) return;
        if (isSnoozeLabel(label)) { if (found[1] == null) found[1] = a.actionIntent; return; }
        if (found[0] == null && isDismissLabel(label)) found[0] = a.actionIntent;
    }

    private static boolean isSnoozeLabel(String s) {
        for (String w : SNOOZE_WORDS) if (s.contains(w)) return true;
        return false;
    }

    private static boolean isDismissLabel(String s) {
        if (isSnoozeLabel(s)) return false;   // '다시 알림'은 해제가 아니다
        for (String w : DISMISS_WORDS) if (s.contains(w)) return true;
        return false;
    }

    /**
     * 워치·폰에서 쏘쿨의 '⏰ 알람' 알림이 지워졌을 때 원본 시계 알람을 끈다.
     * 울린 지 10분 안의 활성 알람에만 1회 실행한다(중복·오작동 방지).
     */
    static void dismissAlarm(Context ctx, String reason) {
        PendingIntent pi, fallback;
        String key;
        synchronized (LOCK) {
            if (dismissed) return;
            long now = System.currentTimeMillis();
            if (relayedAt <= 0 || now - relayedAt > DISMISS_WINDOW_MS) return;
            dismissed = true;
            pi = dismissIntent;
            fallback = fallbackDeleteIntent;
            key = origKey;
        }
        boolean sent = send(pi);
        if (!sent) sent = send(fallback);
        // 보조: 알림 접근 권한으로 원본 시계 알림 자체를 지워 본다(시계 앱이 알림 삭제를 함께 처리하는 경우 대비)
        if (key != null) {
            try {
                KakaoListener l = KakaoListener.INSTANCE;
                if (l != null) l.cancelNotification(key);
            } catch (Throwable ignore) { /* 리스너가 끊겨 있으면 건너뜀 */ }
        }
    }

    /** '다시 알림' 버튼: 원본 시계 알람의 스누즈 액션을 대신 보내고 쏘쿨 알림을 지운다 */
    static void snoozeAlarm(Context ctx) {
        PendingIntent pi;
        synchronized (LOCK) {
            if (dismissed) return;
            long now = System.currentTimeMillis();
            if (relayedAt <= 0 || now - relayedAt > DISMISS_WINDOW_MS) return;
            pi = snoozeIntent;
            if (pi == null) return;
            dismissed = true;
        }
        send(pi);
        cancelOwn(ctx);
    }

    /** 쏘쿨이 스스로 NID 알림을 지울 때 selfCanceling 을 세워 onNotificationRemoved 가 해제로 오인하지 않게 한다 */
    static void cancelOwn(Context ctx) {
        selfCanceling = true;
        selfCancelAt = System.currentTimeMillis();
        try {
            if (ctx == null) return;
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NID);
        } catch (Throwable ignore) {}
    }

    /** KakaoListener.onNotificationRemoved 에서 호출. 예외를 밖으로 내보내지 않는다 */
    static void onNotificationRemoved(Context ctx, StatusBarNotification sbn, int reason) {
        try {
            if (ctx == null || sbn == null) return;

            // (a) 쏘쿨의 '⏰ 알람' 알림이 지워짐 → 폰에서 밀어 지웠거나(REASON_CANCEL) 워치·동반 앱이 지운 것(REASON_LISTENER_CANCEL)
            if (sbn.getId() == NID && ctx.getPackageName().equals(sbn.getPackageName())) {
                if (consumeSelfCancel()) return;   // 우리가 스스로 지운 것은 무시
                if (reason == NotificationListenerService.REASON_APP_CANCEL
                        || reason == NotificationListenerService.REASON_CLICK
                        || reason == NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED
                        || reason == NotificationListenerService.REASON_ERROR
                        || reason == NotificationListenerService.REASON_TIMEOUT) {
                    return;   // 앱이 직접 지움·탭·그룹 요약·오류·시간 초과는 사용자가 알람을 끈 것이 아니다
                }
                // REASON_LISTENER_CANCEL_ALL(모두 지우기)도 포함하지만, 울리는 지 10분 창 안의 활성 알람에만 1회 동작하므로 오작동 위험이 작다
                dismissAlarm(ctx, "removed:" + reason);
                return;
            }

            // (b) 원본 시계 알람이 사라짐(폰에서 직접 알람을 껐을 때) → 워치에 남지 않게 쏘쿨 알림도 지운다
            String key; long at;
            synchronized (LOCK) { key = origKey; at = relayedAt; }
            if (key != null && key.equals(sbn.getKey()) && at > 0 && System.currentTimeMillis() - at <= DISMISS_WINDOW_MS) {
                synchronized (LOCK) { dismissed = true; }   // 이 알람은 이미 끝났다
                cancelOwn(ctx);
            }
        } catch (Throwable ignore) {}
    }

    /** 우리가 스스로 지운 직후(3초 안)의 제거 콜백인지. 한 번 읽으면 지운다 */
    private static boolean consumeSelfCancel() {
        if (!selfCanceling) return false;
        boolean fresh = System.currentTimeMillis() - selfCancelAt < 3000L;
        selfCanceling = false;
        return fresh;
    }

    private static boolean send(PendingIntent pi) {
        if (pi == null) return false;
        try { pi.send(); return true; } catch (Throwable ignore) { return false; }
    }

    private static PendingIntent receiverPi(Context ctx, int req, String action) {
        Intent i = new Intent(ctx, AlarmRelayReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(ctx, req, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 탭하면 해당 시계 앱을 연다. 찾지 못하면 쏘쿨을 연다 */
    private static PendingIntent tapIntent(Context ctx, String pkg) {
        try {
            Intent open = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (open != null) {
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                return PendingIntent.getActivity(ctx, REQ_TAP, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
        } catch (Exception ignore) { /* 아래 쏘쿨 열기로 */ }
        Intent open = new Intent(ctx, MainActivity.class).setData(Uri.parse("simtools://tool/assistant"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, REQ_TAP, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static String str(Bundle x, String k) {
        CharSequence s = x == null ? null : x.getCharSequence(k);
        return s == null ? "" : s.toString().trim();
    }
}
