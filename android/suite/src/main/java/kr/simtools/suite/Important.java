package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashSet;

/**
 * 중요한 카톡·메일만 골라 한 번 더 또렷하게 알린다(SIM Assistant). 사용자가 정한 키워드·사람과 맞는 메시지만, 앱이 꺼져 있어도.
 * 설정은 SimBrief.impGet()/impSet() — {on, words:[], people:[]}. 처음에는 보수적인 기본 키워드로 시작하고 말로 고칠 수 있다.
 */
final class Important {
    private static final String PREFS = "simimp", CH = "assist_important_v1";
    private static final String[] DEF = {"긴급", "급합니다", "급해요", "오늘까지", "내일까지", "마감", "회신 부탁", "회신 요청", "답변 부탁", "연락 주세요", "연락주세요", "전화 주세요", "전화주세요", "입금", "결재 요청", "승인 요청", "장애", "사고", "화재", "응급", "독촉"};
    private static final LinkedHashSet<String> SEEN = new LinkedHashSet<>();

    static SharedPreferences p(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static String get(Context c) {
        try {
            String s = p(c).getString("cfg", "");
            if (!s.isEmpty()) return new JSONObject(s).toString();
        } catch (Exception ignore) { /* 기본값 */ }
        try {
            JSONObject o = new JSONObject().put("on", true).put("words", new JSONArray(java.util.Arrays.asList(DEF))).put("people", new JSONArray());
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }

    static boolean set(Context c, String json) {
        try { JSONObject o = new JSONObject(json); o.optBoolean("on", true); p(c).edit().putString("cfg", o.toString()).apply(); return true; } catch (Exception e) { return false; }
    }

    private static final java.util.regex.Pattern S_DATE = java.util.regex.Pattern.compile("(\\d{1,2}\\s?월\\s?\\d{1,2}\\s?일|(?<![\\d:])\\d{1,2}/\\d{1,2}(?![\\d/])|내일|모레|다음\\s?주|이번\\s?주|[월화수목금토일]요일|오늘)");
    private static final java.util.regex.Pattern S_TIME = java.util.regex.Pattern.compile("(\\d{1,2}\\s?시|\\d{1,2}:\\d{2}|오전|오후)");
    private static final java.util.regex.Pattern S_WORD = java.util.regex.Pattern.compile("(회의|미팅|약속|모임|방문|행사|세미나|교육|점심|저녁|식사|만나|뵙|출장|예약|면담|상담|발표|워크숍|워크샵|회식|일정|참석|설명회|점검|공사|입주|이사)");

    /** 날짜·시각·일정 낱말이 모두 들어 있는 메시지면 "일정으로 등록할까요?" 알림(눌러서 앱을 열면 앱이 물어본다). 설정 sched=false 로 끈다 */
    static void sched(Context c, String room, String sender, String text, long at) {
        try {
            JSONObject o = new JSONObject(get(c));
            if (!o.optBoolean("sched", true) || text == null || text.length() < 8) return;
            if (!S_DATE.matcher(text).find() || !S_TIME.matcher(text).find() || !S_WORD.matcher(text).find()) return;
            String key = "s|" + room + "|" + text.hashCode() + "|" + at;
            synchronized (SEEN) { if (!SEEN.add(key)) return; while (SEEN.size() > 120) { SEEN.remove(SEEN.iterator().next()); } }
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("assist_sched_v1") == null) nm.createNotificationChannel(new NotificationChannel("assist_sched_v1", "일정이 있는 메시지", NotificationManager.IMPORTANCE_DEFAULT));
            Intent open = new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent tap = PendingIntent.getActivity(c, 8402, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            String body = text.length() > 160 ? text.substring(0, 160) + "…" : text;
            Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, "assist_sched_v1") : new Notification.Builder(c);
            nb.setSmallIcon(android.R.drawable.ic_menu_my_calendar).setContentTitle("📅 일정이 있는 메시지 · " + (room == null || room.isEmpty() ? "메시지" : room)).setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body + "\n눌러서 열면 일정으로 등록할지 물어봐요")).setAutoCancel(true).setContentIntent(tap);
            nm.notify(40000 + (Math.abs((room + text).hashCode()) % 20000), nb.build());
        } catch (Throwable ignore) { /* 무시 */ }
    }

    private static String norm(String s) { return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(); }

    /** kind: "kakao" | "mail". sender 는 보낸 사람(없으면 빈 문자열), text 는 메시지 내용 또는 메일 제목 */
    static void check(Context c, String room, String sender, String text, long at, String kind) {
        try {
            JSONObject o = new JSONObject(get(c));
            if (!o.optBoolean("on", true) || text == null || text.isEmpty()) return;
            String t = norm(text), why = "";
            JSONArray w = o.optJSONArray("words");
            // 메일(예: Knox Portal 공지)은 키워드로는 알리지 않고, 중요한 사람으로 지정했을 때만 알린다
            if (w != null && !"mail".equals(kind)) for (int i = 0; i < w.length() && why.isEmpty(); i++) { String k = norm(w.optString(i)); if (!k.isEmpty() && t.contains(k)) why = w.optString(i); }
            JSONArray pe = o.optJSONArray("people");
            if (why.isEmpty() && pe != null) for (int i = 0; i < pe.length() && why.isEmpty(); i++) { String k = norm(pe.optString(i)); if (!k.isEmpty() && (norm(sender).contains(k) || norm(room).contains(k))) why = pe.optString(i); }
            if (why.isEmpty()) return;
            String key = kind + "|" + room + "|" + sender + "|" + text.hashCode() + "|" + at;
            synchronized (SEEN) { if (!SEEN.add(key)) return; while (SEEN.size() > 120) { SEEN.remove(SEEN.iterator().next()); } }
            post(c, room, sender, text, why, kind);
        } catch (Throwable ignore) { /* 알림 실패는 조용히 */ }
    }

    private static void post(Context c, String room, String sender, String text, String why, String kind) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(new NotificationChannel(CH, "중요한 카톡·메일", NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(c, MainActivity.class).setData(Uri.parse("simtools://tool/assistant")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 8401, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String who = sender == null || sender.isEmpty() || sender.equals(room) ? "" : sender + ": ";
        String body = who + (text.length() > 220 ? text.substring(0, 220) + "…" : text);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH) : new Notification.Builder(c);
        nb.setSmallIcon(android.R.drawable.stat_sys_warning).setContentTitle("🔔 중요 · " + (room == null || room.isEmpty() ? ("mail".equals(kind) ? "메일" : "메시지") : room)).setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body + "\n(감지: " + why + ")")).setAutoCancel(true).setContentIntent(tap).setCategory(Notification.CATEGORY_MESSAGE);
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
        try { nm.notify(20000 + (Math.abs((room + text).hashCode()) % 20000), nb.build()); } catch (Exception ignore) { /* 무시 */ }
    }
}
