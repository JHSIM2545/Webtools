package kr.simtools.suite;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.graphics.Path;
import android.graphics.Rect;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * 카카오T 대리 호출 도우미(접근성): 도착지를 고르고 요금(착한요금/빠른배정)을 선택하는 데까지만 한다.
 * '대리 호출하기'(결제·확정) 버튼은 어떤 경우에도 누르지 않는다 — 요금·위치를 보고 사용자가 직접 누른다.
 * 카카오T 앱(com.kakao.taxi) 화면만 보도록 접근성 설정으로 제한되어 있다.
 */
public class TaxiAccess extends AccessibilityService {
    static volatile String PKG = "com.kakao.wheel";   // 카카오 T 대리 전용 앱(설치된 앱에서 찾아 덮어씀)
    private static volatile TaxiAccess inst;
    private static volatile String dest = null, fee = null;     // 작업 내용(없으면 대기)
    private static volatile long until = 0;
    private static volatile boolean feeDone = false, call = false, called = false;
    private static int tries = 0, typed = 0, stuck = 0, chev = 0;
    private static String lastAmt = "";
    private final Handler h = new Handler(Looper.getMainLooper());
    private boolean ticking = false;

    static boolean enabled(Context c) {
        try {
            String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return s != null && s.contains(c.getPackageName() + "/" + TaxiAccess.class.getName());
        } catch (Throwable e) { return false; }
    }

    /** 작업 시작: 도착지(비어 있으면 건너뜀), 요금("착한"/"빠른"/null) */
    static void start(String d, String f) { start(d, f, false); }
    /** call=true: 사용자가 SoCool 에서 확정한 경우에만 마지막에 '대리 호출하기'를 누른다 */
    static void start(String d, String f, boolean c) {
        call = c; called = false;
        dest = d == null || d.trim().isEmpty() ? null : d.trim(); fee = f; feeDone = false; tries = 0; typed = 0; stuck = 0; chev = 0; lastAmt = "";
        until = System.currentTimeMillis() + ((f != null && f.startsWith("최저")) ? 150_000L : 90_000L);
        TaxiAccess t = inst; if (t != null) t.kick();
    }

    @Override protected void onServiceConnected() { inst = this; }
    @Override public boolean onUnbind(android.content.Intent i) { inst = null; return super.onUnbind(i); }
    @Override public void onInterrupt() { }
    @Override public void onAccessibilityEvent(AccessibilityEvent e) { if (active()) kick(); }

    private boolean active() { return (dest != null || fee != null) && System.currentTimeMillis() < until; }

    private void kick() {
        if (ticking) return; ticking = true;
        h.postDelayed(new Runnable() { @Override public void run() { ticking = false; step(); if (active()) kick(); else if (dest != null || fee != null) finish(false); } }, 900);
    }

    private static String txt(AccessibilityNodeInfo n) {
        CharSequence t = n.getText(); if (t == null) t = n.getContentDescription();
        return t == null ? "" : t.toString();
    }
    private static void all(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int d) {
        if (n == null || d > 40) return; out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) all(n.getChild(i), out, d + 1);
    }
    private static boolean click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n; int up = 0;
        while (c != null && !c.isClickable() && up++ < 6) c = c.getParent();
        return c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }
    private static boolean unsafe(String s) { return s.contains("호출") || s.contains("결제") || s.contains("카드") || s.contains("쿠폰"); }

    private void step() {
        if (!active()) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || root.getPackageName() == null || !PKG.contentEquals(root.getPackageName())) return;
        List<AccessibilityNodeInfo> ns = new ArrayList<>(); all(root, ns, 0);
        if (fee != null && fee.startsWith("최저") && !feeDone) {   // 최저요금: '요금 직접 입력' 창에서 − 를 끝까지 눌러 최저가로 맞춘 뒤 확인(호출 아님)
            AccessibilityNodeInfo minus = null, ok = null, cancel = null; StringBuilder amt = new StringBuilder(), openers = new StringBuilder();
            for (AccessibilityNodeInfo n : ns) {
                String t = txt(n).trim(); String c = n.getContentDescription() == null ? "" : n.getContentDescription().toString().trim();
                if (t.equals("확인")) ok = n; else if (t.equals("취소")) cancel = n;
                if (minus == null && (t.equals("-") || t.equals("−") || t.equals("–") || c.equals("-") || c.equals("−") || c.contains("빼기") || c.contains("감소") || c.contains("내리") || c.toLowerCase().contains("minus") || t.contains("빼기"))) minus = n;
                if (t.matches("\\d{1,3}(,\\d{3})+\\s*원?")) amt.append(t).append('|');
            }
            if (ok != null && cancel != null && minus != null) {   // 직접 입력 창이 열려 있음
                String cur = amt.toString();
                if (cur.equals(lastAmt)) stuck++; else stuck = 0;
                lastAmt = cur;
                if (stuck >= 2 || !minus.isEnabled()) { if (click(ok)) { feeDone = true; } return; }   // 더 안 내려가면 최저가
                for (int i = 0; i < 12; i++) if (!minus.performAction(AccessibilityNodeInfo.ACTION_CLICK)) break;
                return;
            }
            for (AccessibilityNodeInfo n : ns) { String t = txt(n); if ((t.contains("직접 입력") || t.contains("직접입력") || t.contains("요금 직접")) && !unsafe(t) && click(n)) return; }   // 창 열기
            if (chev < 4) {   // '추천요금' 오른쪽 ⌄ 아이콘을 눌러 요금 직접 입력을 연다
                for (AccessibilityNodeInfo n : ns) {
                    if (!txt(n).trim().equals("추천요금")) continue;
                    if (chev < 2) {   // ⌄ 아이콘이 접근성에 노출되지 않아, '추천요금' 줄의 오른쪽 끝을 화면 좌표로 직접 터치한다
                        Rect r = new Rect(), rr = new Rect(); n.getBoundsInScreen(r); root.getBoundsInScreen(rr);
                        if (rr.width() > 0 && r.height() > 0) {
                            float x = rr.left + rr.width() * 0.937f, y = r.centerY();
                            Path pa = new Path(); pa.moveTo(x, y);
                            try { dispatchGesture(new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(pa, 0, 60)).build(), null, null); } catch (Throwable e) { /* 무시 */ }
                            chev++; return;
                        }
                    }
                    AccessibilityNodeInfo p = n.getParent();
                    for (int up = 0; up < 3 && p != null; up++, p = p.getParent()) {
                        List<AccessibilityNodeInfo> sub = new ArrayList<>(); all(p, sub, 0);
                        for (AccessibilityNodeInfo c : sub) {
                            if (c == n || !c.isClickable() || unsafe(txt(c))) continue;
                            String ct = txt(c).trim();
                            if (ct.isEmpty() || ct.contains("펼") || ct.contains("더보기") || ct.contains("열기")) { if (c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { chev++; return; } }
                        }
                    }
                    if (click(n)) { chev++; return; }
                    break;
                }
            }
        }
        boolean feeScreen = false;
        for (AccessibilityNodeInfo n : ns) { String t = txt(n); if (t.contains("추천요금") || t.contains("착한요금") || t.contains("빠른배정")) { feeScreen = true; break; } }
        if (feeScreen) {   // 요금 화면
            if (fee != null && !feeDone && !fee.startsWith("최저")) {
                String key = fee.startsWith("빠른") ? "빠른배정" : "착한요금";
                for (AccessibilityNodeInfo n : ns) { String t = txt(n); if (t.contains(key) && !unsafe(t) && click(n)) { feeDone = true; break; } }
                if (!feeDone) return;
            }
            if (fee != null && fee.startsWith("최저") && !feeDone) return;
            if (call) {   // 사용자가 SoCool 에서 확정한 호출 — 단 한 번만 누른다
                for (AccessibilityNodeInfo n : ns) { String t = txt(n).trim(); if (t.contains("호출하기") && !t.contains("취소") && click(n)) { call = false; called = true; break; } }
                if (!called) return;
            }
            finish(true); return;
        }
        if (dest == null) { if (fee != null) return; finish(true); return; }
        // 도착지 단계
        String key = dest; String[] tk = dest.split("\\s+"); String best = ""; for (String s : tk) if (s.length() > best.length()) best = s;
        if (best.length() >= 3) key = best;
        for (AccessibilityNodeInfo n : ns) {   // 화면에 보이는 도착지 후보(제안 카드·검색 결과) 선택
            String t = txt(n); if (t.isEmpty() || unsafe(t) || t.contains("도착지 검색") || "android.widget.EditText".contentEquals(n.getClassName() == null ? "" : n.getClassName())) continue;
            if (t.contains(key)) {
                // 같은 줄에 있는 [도착] 버튼을 눌러야 도착지로 확정된다(줄 자체를 누르면 지도 미리보기만 열렸다 닫힘)
                AccessibilityNodeInfo p = n.getParent();
                for (int up = 0; up < 4 && p != null; up++, p = p.getParent()) {
                    List<AccessibilityNodeInfo> sub = new ArrayList<>(); all(p, sub, 0);
                    for (AccessibilityNodeInfo b : sub) { if (txt(b).trim().equals("도착") && b.isClickable() && b.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { tries++; return; } }
                }
                if (tries < 2 && click(n)) { tries++; return; }   // [도착] 버튼이 없는 카드만 한두 번 눌러 본다
                continue;
            }
        }
        for (AccessibilityNodeInfo n : ns) {   // 검색창이 열려 있으면 도착지를 입력
            if (n.isEditable() || "android.widget.EditText".contentEquals(n.getClassName() == null ? "" : n.getClassName())) {
                if (typed < 2) { typed++; Bundle b = new Bundle(); b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, dest); n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b); }
                return;
            }
        }
        for (AccessibilityNodeInfo n : ns) { if (txt(n).contains("도착지 검색") && click(n)) return; }   // 검색창 열기
    }

    private void finish(boolean ok) {
        String d = dest, f = fee; dest = null; fee = null; call = false;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel("taxi_assist") == null) nm.createNotificationChannel(new NotificationChannel("taxi_assist", "대리 호출 도우미", NotificationManager.IMPORTANCE_HIGH));
            nm.notify(1304, new Notification.Builder(this, "taxi_assist").setSmallIcon(android.R.drawable.ic_dialog_info).setAutoCancel(true)
                .setContentTitle(ok ? (called ? "대리 호출을 눌렀어요" : "도착지·요금을 설정했어요") : "대리 설정을 끝까지 못 했어요")
                .setContentText(ok ? (called ? "카카오T에서 배정 상태를 확인해 주세요" : "요금과 위치를 확인하고 [대리 호출하기]는 직접 눌러 주세요") : "카카오T에서 남은 부분을 직접 선택해 주세요").build());
        } catch (Throwable e) { /* 무시 */ }
    }
}
