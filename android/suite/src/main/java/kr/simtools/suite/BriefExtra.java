package kr.simtools.suite;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

/** SIM Brief 앱 전용(다른 앱에는 들어가지 않음): 화면(웹)이 브리핑 시각·알림을 맞추고 기기 달력을 읽는 창구 "SimBrief". */
final class BriefExtra {
    private BriefExtra() {}

    static void attach(final Activity a, final WebView w) {
        w.addJavascriptInterface(new Bridge(a, w), "SimBrief");
        ProdJobService.L.put(a, new Runnable() { @Override public void run() { w.post(new Runnable() { @Override public void run() { try { w.evaluateJavascript("window.__simJobDone&&window.__simJobDone()", null); } catch (Throwable ignore) {} } }); } });
    }
    static void onResume(Activity a, WebView w) {}
    static void destroy(Activity a) { ProdJobService.L.remove(a); }

    private static final class Bridge {
        private final Activity a;
        private final WebView w;
        Bridge(Activity a, WebView w) { this.a = a; this.w = w; }

        /** 브리핑 설정 저장 + 알람 맞추기. json: {times:[{t:"07:30",on:true}], sound, cats:[], endpoint, calDevice, calSim} */
        @JavascriptInterface public boolean schedule(String json) {
            try {
                new JSONObject(json);
                BriefReceiver.prefs(a).edit().putString("cfg", json).apply();
                BriefReceiver.scheduleAll(a);
                return true;
            } catch (Exception e) { return false; }
        }

        /** 모닝톡 설정 저장 + 알람 맞추기. json: {on, t:"07:30", name, auto, lat, lon, place, sched:[{d:"YYYY-MM-DD",t:"HH:MM",title}]} */
        @JavascriptInterface public boolean setMorning(String json) {
            try { new JSONObject(json); BriefReceiver.prefs(a).edit().putString("morning", json).apply(); BriefReceiver.scheduleAll(a); return true; } catch (Exception e) { return false; }
        }
        /** 모닝톡이 알림으로 보낸 내용 목록(JSON 배열: [{at, title, first, body}]) — 화면이 채팅창·대화 기록에 남긴다 */
        @JavascriptInterface public String morningOut() { return BriefReceiver.morningOutList(a); }
        /** 화면이 기록에 남긴 모닝톡을 목록에서 지운다(at 으로 구분) */
        @JavascriptInterface public void morningOutAck(double at) { BriefReceiver.morningOutAck(a, (long) at); }
        /** 모닝톡을 지금 바로 한 번 띄워 본다(설정 화면의 '지금 테스트') */
        @JavascriptInterface public void testMorning() {
            new Thread(new Runnable() { @Override public void run() { try { JSONObject m = BriefReceiver.morningCfg(a); m.put("test", true); BriefReceiver.prefs(a).edit().putString("morning", m.toString()).apply(); BriefReceiver.postMorning(a); m.remove("test"); BriefReceiver.prefs(a).edit().putString("morning", m.toString()).apply(); } catch (Exception ignore) {} } }).start();
        }

        /** SIM Assistant 알람·일정 알림 목록 저장 + 시스템 알람 맞추기. json: {sound, items:[{at(ms),title,sub}]} — 앱이 꺼져 있어도 울린다 */
        @JavascriptInterface public boolean setAlarms(String json) {
            try { new JSONObject(json); AlarmReceiver.prefs(a).edit().putString("cfg", json).apply(); AlarmReceiver.scheduleAll(a); return true; } catch (Exception e) { return false; }
        }
        /** AI 조사를 백그라운드 서비스에 맡긴다(앱을 닫거나 화면을 바꿔도 계속, 끝나면 알림). 허용된 서버 주소만 */
        @JavascriptInterface public boolean jobStart(String id, String url, String body, String meta, String label) { return ProdJobService.start(a, id, url, body, meta, label); }
        /** 사람처럼 브라우저 조작: 폰 안의 숨은 브라우저를 AI 가 조작한다(앱을 닫아도 계속). 한 번에 한 작업 */
        /** 카카오톡 "공유" 화면을 내용이 채워진 채로 연다. 받을 친구는 사용자가 그 화면에서 직접 고르고 [전송]도 직접 누른다. */
        @JavascriptInterface public String kakaoShare(String text) {
            try {
                Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text == null ? "" : text).setPackage("com.kakao.talk").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                a.startActivity(i); return "ok";
            } catch (android.content.ActivityNotFoundException e) { return "nokakao"; } catch (Exception e) { return "fail"; }
        }
        /** KeyBox(Vault): 목록은 사이트·가린 아이디만, 저장은 네이티브 입력창에서 직접 받는다 */
        @JavascriptInterface public String vaultList() { return Vault.list(a).toString(); }
        @JavascriptInterface public void vaultAdd(String site) { Vault.addDialog(a, site, null); }
        @JavascriptInterface public void vaultDelete(String site) { Vault.delete(a, site); }
        @JavascriptInterface public void vaultClear() { Vault.clear(a); }
        /** 구매·예약 게이트 설정: 허용 사이트·1회 한도·하루 횟수·기록 */
        @JavascriptInterface public String gateInfo() { return Gate.info(a).toString(); }
        @JavascriptInterface public void gateAdd(String site) { Gate.add(a, site); }
        @JavascriptInterface public void gateRemove(String site) { Gate.remove(a, site); }
        @JavascriptInterface public void gateLimit(int won) { Gate.setLimit(a, won); }
        @JavascriptInterface public void gateDaily(int n) { Gate.setDaily(a, n); }
        /** 알람 화면을 이미 네이티브가 보여 줬는지 / 전체 화면 알림 권한 / 그 설정 화면 */
        @JavascriptInterface public String ringInfo() { return AlarmReceiver.prefs(a).getString("diag", "아직 기록 없음"); }
        @JavascriptInterface public void toneOn() { AlarmReceiver.toneOn(a); }
        @JavascriptInterface public void toneOff() { AlarmReceiver.toneOff(); }
        @JavascriptInterface public void alarmDismiss(double at) { AlarmReceiver.dismiss(a, (long) at); }
        @JavascriptInterface public boolean alarmAcked(double at) { return AlarmReceiver.acked(a, (long) at); }
        @JavascriptInterface public boolean fsOk() { return AlarmReceiver.fsOk(a); }
        @JavascriptInterface public void fsSettings() {
            try { Intent i = Build.VERSION.SDK_INT >= 34 ? new Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + a.getPackageName())) : new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, a.getPackageName()); a.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignore) {}
        }
        @JavascriptInterface public boolean webStart(String id, String phone, String goal, String meta, String label) { return WebAgentService.start(a, id, phone, goal, meta, label); }
        @JavascriptInterface public void webCancel() { WebAgentService.cancel(); }
        @JavascriptInterface public String webSites() { return new org.json.JSONArray(WebAgentService.sites(a)).toString(); }
        @JavascriptInterface public void webForget() { WebAgentService.forgetAll(a); }
        /** 중요한 카톡·메일 알림 설정 {on, words:[], people:[]} */
        @JavascriptInterface public String impGet() { return Important.get(a); }
        @JavascriptInterface public boolean impSet(String json) { return Important.set(a, json); }
        @JavascriptInterface public boolean webBusy() { return WebAgentService.busy; }
        @JavascriptInterface public String webStatus() { return WebAgentService.busy ? (WebAgentService.waiting ? "사용자 확인을 기다리는 중 · " : "") + WebAgentService.status : ""; }
        /** 끝난 조사 결과들(JSON 배열)을 가져가고 비운다 */
        @JavascriptInterface public String jobTake() { return ProdJobService.take(a); }
        /** 설정 화면의 '알람 테스트': 지금 바로 같은 방식으로 울려 본다 */
        @JavascriptInterface public void testAlarm() { new Thread(new Runnable() { @Override public void run() { AlarmReceiver.ring(a, "⏰ 알람 테스트", "이렇게 울려요", System.currentTimeMillis()); } }).start(); }
        @JavascriptInterface public void stopAlarm() { try { a.sendBroadcast(new Intent(a, AlarmReceiver.class).setAction(AlarmReceiver.ACT_STOP)); } catch (Exception ignore) {} }
        /** 정확한 알람 권한(안드로이드 12+) 여부 — setAlarmClock 은 필요 없지만 설정 안내용 */
        @JavascriptInterface public boolean alarmOk() {
            try { return android.os.Build.VERSION.SDK_INT < 31 || ((AlarmManager) a.getSystemService(Context.ALARM_SERVICE)).canScheduleExactAlarms(); } catch (Exception e) { return true; }
        }

        /** 화면이 마지막으로 받은 헤드라인·오늘 심스케줄을 저장 (알림에서 네트워크가 안 될 때 쓴다) */
        @JavascriptInterface public void cache(String json) {
            try { new JSONObject(json); BriefReceiver.prefs(a).edit().putString("cache", json).apply(); } catch (Exception ignore) {}
        }

        /** 마지막 재생 결과와 현재 볼륨 상태 (JSON) — 소리가 안 들릴 때 원인 확인용 */
        @JavascriptInterface public String diag() {
            try {
                android.media.AudioManager am = (android.media.AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
                JSONObject o = new JSONObject();
                o.put("last", BriefReceiver.LAST);
                o.put("music", am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC));
                o.put("alarm", am.getStreamVolume(android.media.AudioManager.STREAM_ALARM));
                o.put("notif", am.getStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION));
                o.put("voiceSize", BriefReceiver.voiceFile(a).exists() ? BriefReceiver.voiceFile(a).length() : 0);
                return o.toString();
            } catch (Exception e) { return "{}"; }
        }
        /** 현재 위치 찾기(웹뷰 위치 대신 기기에서 직접). 결과는 window.__briefLoc({lat,lon} 또는 {err:'perm'|'off'|'none'}) 로 돌려준다 */
        @JavascriptInterface public void locate() {
            final boolean fine = a.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            final boolean coarse = a.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!fine && !coarse) {
                a.runOnUiThread(new Runnable() { @Override public void run() { a.requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 93); } });
                reply("{\"err\":\"perm\"}"); return;
            }
            try {
                final android.location.LocationManager lm = (android.location.LocationManager) a.getSystemService(Context.LOCATION_SERVICE);
                android.location.Location best = null;
                for (String p : lm.getProviders(true)) {
                    android.location.Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                }
                if (best != null && System.currentTimeMillis() - best.getTime() < 30L * 60000L) { reply(fix(best)); return; }
                final String prov = lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) ? android.location.LocationManager.NETWORK_PROVIDER
                        : lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ? android.location.LocationManager.GPS_PROVIDER : null;
                if (prov == null) { reply(best != null ? fix(best) : "{\"err\":\"off\"}"); return; }
                final android.location.Location fb = best;
                final boolean[] done = {false};
                final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                final android.location.LocationListener ll = new android.location.LocationListener() {
                    @Override public void onLocationChanged(android.location.Location l) { if (done[0]) return; done[0] = true; try { lm.removeUpdates(this); } catch (Exception ignore) {} reply(fix(l)); }
                    @Override public void onStatusChanged(String s, int i, android.os.Bundle b) {}
                    @Override public void onProviderEnabled(String s) {}
                    @Override public void onProviderDisabled(String s) {}
                };
                h.post(new Runnable() { @Override public void run() {
                    try { lm.requestSingleUpdate(prov, ll, android.os.Looper.getMainLooper()); } catch (Exception e) { if (!done[0]) { done[0] = true; reply(fb != null ? fix(fb) : "{\"err\":\"none\"}"); } }
                } });
                h.postDelayed(new Runnable() { @Override public void run() {
                    if (done[0]) return; done[0] = true; try { lm.removeUpdates(ll); } catch (Exception ignore) {}
                    reply(fb != null ? fix(fb) : "{\"err\":\"none\"}");
                } }, 12000);
            } catch (Exception e) { reply("{\"err\":\"none\"}"); }
        }
        private static String fix(android.location.Location l) { return "{\"lat\":" + l.getLatitude() + ",\"lon\":" + l.getLongitude() + "}"; }
        private void reply(final String json) {
            a.runOnUiThread(new Runnable() { @Override public void run() { try { w.evaluateJavascript("window.__briefLoc&&window.__briefLoc(" + json + ")", null); } catch (Exception ignore) {} } });
        }

        @JavascriptInterface public boolean hasSound() { return BriefReceiver.voiceFile(a).exists(); }
        /** 알림음 미리듣기 (알림 때와 같은 방식으로 재생) */
        @JavascriptInterface public void preview(final String id) { new Thread(new Runnable() { @Override public void run() { BriefReceiver.play(a, id, true); } }).start(); }

        @JavascriptInterface public void test() {
            new Thread(new Runnable() { @Override public void run() { BriefReceiver.post(a, "테스트"); } }).start();
        }

        /** 알림 권한(13+) */
        @JavascriptInterface public boolean hasNotif() {
            return Build.VERSION.SDK_INT < 33 || a.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        @JavascriptInterface public void requestNotif() {
            if (Build.VERSION.SDK_INT >= 33) a.runOnUiThread(new Runnable() { @Override public void run() { a.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 92); } });
        }

        /** 정확한 시각 알람 허용 여부 (12+ 에서 '알람 및 리마인더' 허용이 필요) */
        @JavascriptInterface public boolean canExact() {
            if (Build.VERSION.SDK_INT < 31) return true;
            AlarmManager am = (AlarmManager) a.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        }
        @JavascriptInterface public void openExact() {
            try {
                Intent i = Build.VERSION.SDK_INT >= 31 ? new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + a.getPackageName()))
                        : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName()));
                a.startActivity(i);
            } catch (Exception ignore) {}
        }

        /** 기기 달력 */
        @JavascriptInterface public boolean hasCalendar() { return BriefReceiver.hasCalendar(a); }
        @JavascriptInterface public void requestCalendar() {
            a.runOnUiThread(new Runnable() { @Override public void run() { a.requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, 91); } });
        }
        /** [from, to) 밀리초 구간의 기기 달력 일정 (JSON 배열) */
        @JavascriptInterface public String calendar(double from, double to) { return BriefReceiver.calendar(a, (long) from, (long) to).toString(); }
    }
}
