package kr.simtools.suite;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

/** SIM Assistant 화면에만 붙는 카톡 창구 "SimKakao". 보내기는 화면에서 사용자가 확인한 뒤에만 부른다. */
final class KakaoExtra {
    private KakaoExtra() {}

    static void attach(Activity a, WebView w, String key) {
        if ("assistant".equals(key)) w.addJavascriptInterface(new Bridge(a), "SimKakao");
    }

    static class Bridge {
        private final Activity a;
        Bridge(Activity a) { this.a = a; }

        /** 알림 접근이 허용되어 있는지 */
        @JavascriptInterface public boolean allowed() {
            String s = Settings.Secure.getString(a.getContentResolver(), "enabled_notification_listeners");
            if (s == null) return false;
            ComponentName me = new ComponentName(a, KakaoListener.class);
            for (String p : s.split(":")) if (me.equals(ComponentName.unflattenFromString(p))) {
                try { NotificationListenerService.requestRebind(me); } catch (Exception e) { /* 이미 연결됨 */ }
                return true;
            }
            return false;
        }

        @JavascriptInterface public void openAccess() { open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }

        /** 직접 설치한 앱은 Android 13 이상에서 '제한된 설정 허용'이 먼저 필요하다 → 앱 정보 화면 */
        @JavascriptInterface public void openAppInfo() { open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName()))); }

        private void open(final Intent i) { a.runOnUiThread(() -> { try { a.startActivity(i); } catch (Exception e) { /* 설정 화면이 없는 기기 */ } }); }

        @JavascriptInterface public String rooms() { return KakaoStore.list(a); }
        @JavascriptInterface public void setRoom(String id, boolean on) { KakaoStore.setOn(a, id, on); }
        @JavascriptInterface public String messages(String id) { return KakaoStore.messages(a, id); }
        @JavascriptInterface public void seen(String id) { KakaoStore.seen(a, id); }
        @JavascriptInterface public void clearHist(String id) { KakaoStore.clearHist(a, id); }
        @JavascriptInterface public void rename(String id, String name) { KakaoStore.rename(a, id, name); }
        @JavascriptInterface public void markRead(String id, String upTo) { try { KakaoStore.markRead(a, id, Long.parseLong(upTo)); } catch (Exception e) { /* 무시 */ } }
        @JavascriptInterface public String send(String id, String text) { return KakaoStore.send(a, id, text); }
        /** 직접 추가한 메신저 [{pkg,label}] */
        @JavascriptInterface public String customs() {
            org.json.JSONArray out = new org.json.JSONArray();
            try { org.json.JSONObject o = KakaoStore.customs(a); for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) { String k = it.next(); out.put(new org.json.JSONObject().put("pkg", k).put("label", o.optString(k))); } } catch (Exception ex) { /* 빈 목록 */ }
            return out.toString();
        }
        /** 알림을 보낸 적 있는(또는 지금 알림이 떠 있는) 앱 [{pkg,label,key}] — 이미 추가한 앱·시스템 앱은 뺀다. key 는 기본 메신저면 그 이름 */
        @JavascriptInterface public String candidates() {
            org.json.JSONArray out = new org.json.JSONArray();
            try {
                org.json.JSONObject seen = new org.json.JSONObject(KakaoStore.seenPkgs(a).toString()), cu = KakaoStore.customs(a);
                try { KakaoListener l = KakaoListener.INSTANCE; if (l != null) for (android.service.notification.StatusBarNotification n : l.getActiveNotifications()) { String p = n.getPackageName(); if (!seen.has(p)) seen.put(p, p); } } catch (Exception ex) { /* 현재 알림은 건너뜀 */ }
                java.util.ArrayList<String> ks = new java.util.ArrayList<>(); for (java.util.Iterator<String> it = seen.keys(); it.hasNext(); ) ks.add(it.next());
                java.util.Collections.sort(ks);
                android.content.pm.PackageManager pm = a.getPackageManager();
                for (String p : ks) {
                    if (p.equals(a.getPackageName()) || p.equals("android") || p.startsWith("com.android.systemui") || cu.has(p)) continue;
                    String lb = seen.optString(p, p);
                    try { lb = pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString(); } catch (Exception ex) { /* 저장된 이름 사용 */ }
                    String[] b = KakaoListener.appOf(p);
                    out.put(new org.json.JSONObject().put("pkg", p).put("label", lb).put("key", b == null ? "" : b[0]));
                }
            } catch (Exception ex) { /* 빈 목록 */ }
            return out.toString();
        }
        @JavascriptInterface public void addCustom(String pkg, String label) { KakaoStore.addCustom(a, pkg, label); }
        @JavascriptInterface public void removeApp(String key) { KakaoStore.removeApp(a, key); }
        /** 앱 아이콘(48px PNG) 을 data URL 로. 못 찾으면 빈 문자열 */
        @JavascriptInterface public String icon(String pkg) {
            try {
                android.graphics.drawable.Drawable d = a.getPackageManager().getApplicationIcon(pkg);
                int n = 72; android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas cv = new android.graphics.Canvas(bm); d.setBounds(0, 0, n, n); d.draw(cv);
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(); bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bo);
                return "data:image/png;base64," + android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Throwable t) { return ""; }
        }
        @JavascriptInterface public String autos() { return KakaoStore.autos(a); }
        @JavascriptInterface public void setAuto(String key, boolean on) { KakaoStore.setAuto(a, key, on); }
        @JavascriptInterface public String mails() { return KakaoStore.mails(a); }
        @JavascriptInterface public void setMail(String key, boolean on) { KakaoStore.setMail(a, key, on); }
        @JavascriptInterface public String apps() { return KakaoStore.apps(a); }
        @JavascriptInterface public void setApp(String key, boolean on) { KakaoStore.setApp(a, key, on); }
        @JavascriptInterface public int keepDays() { return KakaoStore.keep(a); }
        @JavascriptInterface public void setKeepDays(int d) { KakaoStore.setKeep(a, d); }
        @JavascriptInterface public void clear() { KakaoStore.clear(a); }
    }
}
