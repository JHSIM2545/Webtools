package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.RemoteInput;
import android.content.pm.ShortcutInfo;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/** 카카오톡·문자 등 메신저 알림만 읽는다(다른 앱 알림은 바로 버린다). 사용자가 '알림 접근'을 허용해야 동작한다. */
public class KakaoListener extends NotificationListenerService {
    private static final String KAKAO = "com.kakao.talk";
    /** 읽는 메신저 앱: 패키지 → {구분 키, 표시 이름}. 카카오톡 외에는 키를 방 번호 앞에 붙여 서로 섞이지 않게 한다 */
    static KakaoListener INSTANCE;
    static String[] appOf(String pkg) {
        if (pkg == null) return null;
        switch (pkg) {
            case "com.kakao.talk": return new String[]{"kakao", "카카오톡"};
            case "com.samsung.android.messaging": case "com.google.android.apps.messaging": case "com.android.mms":
            case "com.samsung.android.app.messaging": case "com.sec.android.app.messaging": return new String[]{"sms", "문자(SMS)"};
            case "jp.naver.line.android": return new String[]{"line", "라인"};
            case "org.telegram.messenger": case "org.telegram.messenger.web": return new String[]{"telegram", "텔레그램"};
            case "com.whatsapp": case "com.whatsapp.w4b": return new String[]{"whatsapp", "왓츠앱"};
            case "com.facebook.orca": return new String[]{"messenger", "페이스북 메신저"};
            case "com.tencent.mm": return new String[]{"wechat", "위챗"};
            case "com.discord": return new String[]{"discord", "디스코드"};
            case "com.Slack": return new String[]{"slack", "슬랙"};
            default: return null;
        }
    }
    private static final String[] ROOM_KEYS = {"android.conversationTitle", "android.subText", "android.summaryText", "android.hiddenConversationTitle"};

    @Override
    public void onListenerConnected() {
        INSTANCE = this;
        try { for (StatusBarNotification n : getActiveNotifications()) handle(n); } catch (Exception e) { /* 새 알림부터 받는다 */ }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification n) {
        AlarmRelay.onNotification(this, n);   // 폰 시계 알람이 울리면 워치로 갈 일반 알림으로 다시 보낸다
        handle(n);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn, RankingMap rankingMap, int reason) {
        // 쏘쿨 '⏰ 알람' 알림을 워치/폰에서 지우면 원본 시계 알람 해제 · 원본 알람이 꺼지면 쏘쿨 알림도 지움
        AlarmRelay.onNotificationRemoved(this, sbn, reason);
    }

    private void handle(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            if (PointStep.handle(this, sbn)) return;   // 만보기 '포인트 받기' 알림
            SmsSync.onNotification(this, sbn);   // 문자 서버 저장: 문자 앱 알림이면(답장 버튼·요약 알림·메신저 켜기 설정과 무관하게) 발신자·내용·시각을 서버로
            String pkg = sbn.getPackageName();
            String[] app = appOf(pkg);
            boolean custom = false;
            if (app == null) {   // 사용자가 직접 추가한 앱인지, 아니면 '알림을 보낸 적 있는 앱' 목록에만 적어 둔다
                String lb = KakaoStore.customs(this).optString(pkg, "");
                if (!lb.isEmpty()) { app = new String[]{"c:" + pkg, lb}; custom = true; }
                else { if (!getPackageName().equals(pkg)) KakaoStore.seenPkg(this, pkg, labelOf(sbn)); return; }
            }
            if (!KakaoStore.appOn(this, app[0])) return;   // 설정에서 끈 메신저는 읽지 않는다
            Notification n = sbn.getNotification();
            if (n == null) return;
            if (isMail(app, pkg, n, custom)) { handleMail(sbn, n, app, pkg); return; }   // 메일 앱은 대화방이 아니라 '메일 제목'을 메시지로 넣는다
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            KakaoStore.Reply reply = findReply(n);
            if (reply == null && !custom) return;   // 답장 버튼이 없는 알림은 대화가 아니다(광고·안내 등) — 직접 추가한 앱은 답장 없이도 받는다
            Bundle x = n.extras;
            String title = str(x, Notification.EXTRA_TITLE), text = str(x, Notification.EXTRA_TEXT);
            if (title.isEmpty() || text.isEmpty()) return;
            // 단체방 이름이 담기는 칸은 카톡·안드로이드 버전마다 달라 차례로 찾는다. 모두 없으면 1:1 대화(상대 이름 = 방 이름)
            String room = "";
            StringBuilder dbg = new StringBuilder("제목=").append(title);
            for (String k : ROOM_KEYS) {
                String v = str(x, k);
                if (v.isEmpty()) continue;
                dbg.append(" / ").append(k.replace("android.", "")).append('=').append(v);
                if (room.isEmpty() && !v.matches(".*(\\d+\\s*개|새\\s*메시지|안\\s*읽은).*")) room = v;
            }
            if (room.isEmpty()) room = rankName(sbn, dbg);   // 알림 칸에 방 이름이 없으면 대화 바로가기·대화 채널 이름에서 찾는다
            boolean groupFlag = x.getBoolean("android.isGroupConversation", false);
            if (groupFlag) dbg.append(" / 단체방 표시");
            boolean named = !room.isEmpty();
            boolean group = groupFlag || (named && !room.equals(title));
            if (!named) room = group ? "이름 확인 안 된 단체방" : title;   // 단체방인데 방 이름을 못 찾았을 때 보낸 사람 이름을 방 이름으로 쓰지 않는다
            if (!named) { String ks = String.valueOf(x.keySet()); dbg.append(" / 알림칸=").append(ks.length() > 300 ? ks.substring(0, 300) : ks); }
            String id = sbn.getTag() != null ? sbn.getTag() : (group && !named ? "g:" + sbn.getId() : "n:" + room);   // 이름을 못 찾은 단체방끼리 한 방으로 합쳐지지 않게 알림 번호로 구분
            String label = app[1];
            if (sbn.getUser() != null && sbn.getUser().hashCode() != 0) { id = id + "@" + sbn.getUser().hashCode(); label = label + " · 듀얼"; }   // 듀얼 메신저 구분
            if (!"kakao".equals(app[0])) id = app[0] + ":" + id;
            if (reply != null) KakaoStore.reply(id, reply);
            KakaoStore.add(this, id, label, app[0], pkg, room, named, group, title, text, n.when > 0 ? n.when : sbn.getPostTime(), dbg.toString());
            Important.check(this, room, title, text, n.when > 0 ? n.when : sbn.getPostTime(), "kakao"); Important.sched(this, room, title, text, n.when > 0 ? n.when : sbn.getPostTime());
        } catch (Exception e) { /* 알 수 없는 형식의 알림은 건너뜀 */ }
    }


    /** 메일 앱인지: 사용자가 정한 값이 우선, 없으면 직접 추가한 앱 중 알림 분류가 이메일이거나 이름이 메일·Knox·포털이면 메일로 보고 기억해 둔다 */
    private boolean isMail(String[] app, String pkg, Notification n, boolean custom) {
        Boolean set = KakaoStore.mailOf(this, app[0]);
        if (set != null) return set.booleanValue();
        if (!custom) return false;
        boolean auto = Notification.CATEGORY_EMAIL.equals(n.category) || app[1].matches("(?is).*(mail|메일|knox|포털|portal).*") || pkg.matches("(?is).*(mail).*");
        if (auto) KakaoStore.setMail(this, app[0], true);
        return auto;
    }

    /** '미개봉 3건'·'새 메일 5개' 처럼 개수만 알리는 문구인가(메일 제목이 아님) */
    private static boolean isCount(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) return true;
        if (t.length() > 28 || !t.matches("(?s).*\\d.*")) return false;
        return t.matches("(?is).*(미개봉|읽지\\s*않|안\\s*읽|새\\s*메일|새\\s*편지|unread|new\\s*(e-?)?mails?).*") || t.matches("(?s)^\\D{0,10}\\d+\\s*(건|통)\\D{0,14}$");
    }

    private void handleMail(StatusBarNotification sbn, Notification n, String[] app, String pkg) {
        Bundle x = n.extras;
        String label = app[1], title = str(x, Notification.EXTRA_TITLE), text = str(x, Notification.EXTRA_TEXT), big = str(x, Notification.EXTRA_BIG_TEXT), sub = str(x, Notification.EXTRA_SUB_TEXT);
        java.util.ArrayList<String[]> items = new java.util.ArrayList<>();   // {보낸이, 제목}
        CharSequence[] lines = x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null && lines.length > 0) { for (CharSequence l : lines) { String v = l == null ? "" : l.toString().trim(); if (!isCount(v)) items.add(new String[]{"", v}); } }
        else if (big.contains("\n")) { for (String v : big.split("\n")) { v = v.trim(); if (!isCount(v)) items.add(new String[]{"", v}); } }
        else {
            String from = title.equalsIgnoreCase(label) ? "" : title;
            if (!isCount(text)) items.add(new String[]{from, text});
            else if (!big.isEmpty() && !isCount(big) && !big.equals(text)) items.add(new String[]{from, big});
            else if (!title.isEmpty() && !title.equalsIgnoreCase(label) && !isCount(title)) items.add(new String[]{"", title});   // 개수만 있는 알림이면 보낸이 칸의 제목만이라도
        }
        String dbg = "메일 알림: 제목=" + title + " / 내용=" + text + (big.isEmpty() ? "" : " / 큰글=" + big) + (sub.isEmpty() ? "" : " / 부제=" + sub) + " / 줄수=" + (lines == null ? 0 : lines.length) + " / 분류=" + n.category + " / 요약=" + ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0);
        if (items.isEmpty()) { KakaoStore.addMailSeen(this, app[0] + ":mail" + (sub.isEmpty() ? "" : ":" + sub), label, app[0], pkg, sub.isEmpty() ? label : label + " · " + sub, dbg); return; }
        long at = n.when > 0 ? n.when : sbn.getPostTime(); String id = app[0] + ":mail" + (sub.isEmpty() ? "" : ":" + sub), room = sub.isEmpty() ? label : label + " · " + sub;
        for (int i = 0; i < items.size(); i++) { KakaoStore.addMail(this, id, label, app[0], pkg, room, items.get(i)[0], items.get(i)[1], at + i, dbg); Important.check(this, room, items.get(i)[0], items.get(i)[1], at + i, "mail"); Important.sched(this, room, items.get(i)[0], items.get(i)[1], at + i); }
    }

    /** 방 이름을 알림 정보에서 못 찾았을 때: 대화 바로가기(ShortcutInfo)의 이름 → 대화 채널의 이름 순서로 찾는다(안드로이드 11 이상) */
    private String rankName(StatusBarNotification sbn, StringBuilder dbg) {
        try {
            if (Build.VERSION.SDK_INT < 30) return "";
            RankingMap rm = getCurrentRanking();
            if (rm == null) return "";
            Ranking r = new Ranking();
            if (!rm.getRanking(sbn.getKey(), r)) return "";
            ShortcutInfo si = r.getConversationShortcutInfo();
            if (si != null && si.getShortLabel() != null) {
                String v = si.getShortLabel().toString().trim();
                dbg.append(" / 바로가기=").append(v);
                if (!v.isEmpty() && !v.matches(".*(\\d+\\s*개|새\\s*메시지|안\\s*읽은).*")) return v;
            }
            NotificationChannel ch = r.getChannel();
            if (ch != null && ch.getConversationId() != null && ch.getName() != null) {
                String v = ch.getName().toString().trim();
                dbg.append(" / 대화채널=").append(v);
                if (!v.isEmpty()) return v;
            }
        } catch (Exception e) { /* 못 찾으면 비워 둔다 */ }
        return "";
    }

    private String labelOf(StatusBarNotification sbn) {
        try {
            Object ai = sbn.getNotification().extras.getParcelable("android.appInfo");
            if (ai instanceof android.content.pm.ApplicationInfo) { CharSequence cs = getPackageManager().getApplicationLabel((android.content.pm.ApplicationInfo) ai); if (cs != null) return cs.toString(); }
            return getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(sbn.getPackageName(), 0)).toString();
        } catch (Exception e) { return ""; }
    }

    private static String str(Bundle x, String k) {
        CharSequence s = x == null ? null : x.getCharSequence(k);
        return s == null ? "" : s.toString().trim();
    }

    private static KakaoStore.Reply findReply(Notification n) {
        if (n.actions != null) for (Notification.Action a : n.actions) { KakaoStore.Reply r = toReply(a); if (r != null) return r; }
        for (Notification.Action a : new Notification.WearableExtender(n).getActions()) { KakaoStore.Reply r = toReply(a); if (r != null) return r; }
        return null;
    }

    private static KakaoStore.Reply toReply(Notification.Action a) {
        if (a == null || a.actionIntent == null) return null;
        RemoteInput[] in = a.getRemoteInputs();
        return in == null || in.length == 0 ? null : new KakaoStore.Reply(a.actionIntent, in);
    }
}
