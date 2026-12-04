package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.RemoteViews;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 만보기 알림("6,152 걸음" + [포인트 받기] 버튼)을 지켜보다가 8,000보를 넘으면
 *  - 자동 모드가 꺼져 있으면: "8,000보 달성! 포인트 받기를 눌러 주세요" 알림을 띄우고(누르면 그 버튼과 같은 동작)
 *  - 자동 모드가 켜져 있으면: 하루 한 번 그 알림의 [포인트 받기] 버튼을 사람 대신 누른다
 * 걸음 수와 버튼은 앱이 이미 띄운 알림에서만 읽는다(다른 앱 화면은 건드리지 않는다).
 */
final class PointStep {
    private PointStep() {}
    private static final String PREF = "pointstep", CH = "point_step";
    private static final int GOAL = 8000, NID = 1303;
    private static final Pattern STEPS = Pattern.compile("([0-9][0-9,]{2,6})\\s*걸음");

    static SharedPreferences sp(Context c) { return c.getSharedPreferences(PREF, Context.MODE_PRIVATE); }
    static String today() { return new SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(new Date()); }

    static boolean auto(Context c) { return sp(c).getBoolean("auto", false); }
    static void setAuto(Context c, boolean on) { sp(c).edit().putBoolean("auto", on).apply(); }

    /** 상태(웹에서 보여 주기) */
    static String info(Context c) {
        SharedPreferences p = sp(c);
        try {
            return new org.json.JSONObject().put("auto", p.getBoolean("auto", false)).put("steps", p.getInt("steps", -1))
                .put("at", p.getLong("at", 0)).put("pkg", p.getString("pkg", "")).put("claim", p.getString("claim", ""))
                .put("res", p.getString("res", "")).put("dbg", p.getString("dbg", "")).toString();
        } catch (Exception e) { return "{}"; }
    }

    private static String str(Bundle x, String k) { try { CharSequence s = x.getCharSequence(k); return s == null ? "" : s.toString(); } catch (Throwable e) { return ""; } }

    private static void walk(View v, StringBuilder sb) {
        if (v instanceof TextView) { CharSequence t = ((TextView) v).getText(); if (t != null && t.length() > 0) sb.append(t).append(' '); }
        if (v instanceof ViewGroup) { ViewGroup g = (ViewGroup) v; for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), sb); }
    }
    @SuppressWarnings("deprecation")
    private static String viewText(Context c, Notification n) {
        StringBuilder sb = new StringBuilder();
        RemoteViews[] rv = { n.contentView, n.bigContentView };
        for (RemoteViews r : rv) {
            if (r == null) continue;
            try { View v = r.apply(c, new FrameLayout(c)); walk(v, sb); } catch (Throwable e) { /* 못 읽는 알림 모양이면 건너뜀 */ }
        }
        return sb.toString();
    }

    private static String labelOf(Context c, String pkg) {
        try { android.content.pm.PackageManager pm = c.getPackageManager(); return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0))); } catch (Throwable e) { return ""; }
    }

    /** 손목닥터9988 의 걸음 수 알림이면 처리하고 true */
    static boolean handle(Context c, StatusBarNotification sbn) {
        try {
            String pkg = sbn.getPackageName();
            if (c.getPackageName().equals(pkg)) return false;
            String known = sp(c).getString("pkg", "");
            if (!pkg.equals(known) && !labelOf(c, pkg).replace(" ", "").contains("손목닥터")) return false;
            Notification n = sbn.getNotification(); if (n == null) return false;
            Bundle x = n.extras;
            StringBuilder all = new StringBuilder();
            all.append(str(x, Notification.EXTRA_TITLE)).append(' ').append(str(x, Notification.EXTRA_TEXT)).append(' ').append(str(x, Notification.EXTRA_BIG_TEXT)).append(' ').append(str(x, Notification.EXTRA_SUB_TEXT)).append(' ');
            String vt = viewText(c, n); all.append(vt);
            Matcher m = STEPS.matcher(all.toString());
            int steps = -1; if (m.find()) { try { steps = Integer.parseInt(m.group(1).replace(",", "")); } catch (Exception e) { steps = -1; } }
            String dbg = ("제목=" + str(x, Notification.EXTRA_TITLE) + " / 글=" + str(x, Notification.EXTRA_TEXT) + " / 뷰=" + (vt.length() > 80 ? vt.substring(0, 80) : vt));
            SharedPreferences p = sp(c);
            SharedPreferences.Editor ed = p.edit().putString("pkg", pkg).putLong("at", System.currentTimeMillis()).putString("dbg", dbg.length() > 300 ? dbg.substring(0, 300) : dbg);
            if (steps >= 0) ed.putInt("steps", steps);
            ed.apply();
            if (steps < GOAL) return true;
            String day = today();
            if (day.equals(p.getString("claim", ""))) return true;   // 오늘은 '받았어요'로 끝냄
            if (!day.equals(p.getString("alertDay", ""))) p.edit().putString("alertDay", day).putInt("alertN", 0).putLong("alert", 0).apply();
            long now = System.currentTimeMillis();
            // 8,000보를 넘은 순간 알리고, '받았어요'를 누르기 전까지 30분마다 다시 알린다(하루 최대 6번)
            if (p.getInt("alertN", 0) < 6 && now - p.getLong("alert", 0) >= 30 * 60 * 1000L) {
                p.edit().putLong("alert", now).putInt("alertN", p.getInt("alertN", 0) + 1).putString("res", "notified").apply();
                Intent li = c.getPackageManager().getLaunchIntentForPackage(pkg);
                PendingIntent open = li == null ? null : PendingIntent.getActivity(c, 7, li, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                notify(c, steps + "걸음! 8,000보를 넘었어요", "손목닥터9988에서 포인트 확인을 눌러 주세요", open, true);
            }
            return true;
        } catch (Throwable e) { return false; }
    }

    /** 오늘 포인트를 받았다고 표시(재알림 중지) */
    static void done(Context c) {
        sp(c).edit().putString("claim", today()).putString("res", "done").apply();
        try { ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NID); } catch (Throwable e) { /* 무시 */ }
    }

    private static void notify(Context c, String title, String text, PendingIntent pi, boolean full) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(new NotificationChannel(CH, "만보기 포인트", NotificationManager.IMPORTANCE_HIGH));
            Notification.Builder b = new Notification.Builder(c, CH).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title).setContentText(text).setAutoCancel(true);
            if (pi != null) { b.setContentIntent(pi); if (full) b.setFullScreenIntent(pi, true); }   // 화면이 꺼져 있거나 잠겨 있으면 앱이 바로 뜬다(전체 화면 알림 허용 필요)
            b.setCategory(Notification.CATEGORY_REMINDER);
            if (full) b.addAction(new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(c, android.R.drawable.ic_menu_agenda), "받았어요 (알림 끄기)",
                PendingIntent.getBroadcast(c, 8, new Intent(c, PointAck.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
            nm.notify(NID, b.build());
        } catch (Throwable e) { /* 알림을 못 띄워도 동작은 계속 */ }
    }
}
