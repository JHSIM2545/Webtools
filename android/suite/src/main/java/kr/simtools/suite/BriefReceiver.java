package kr.simtools.suite;

import android.Manifest;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.net.Uri;
import android.os.Build;
import android.provider.CalendarContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * SIM Brief 앱 전용: 정해진 시각마다 브리핑 알림을 띄운다.
 * 설정(시각·소리·분야)은 화면(웹)이 SimBrief.schedule() 로 넘겨 SharedPreferences 에 저장하고, 여기서 알람을 맞춘다.
 * 알림을 누르면 앱이 열려 브리핑 화면(카드 뉴스)으로 들어간다.
 */
public final class BriefReceiver extends BroadcastReceiver {
    static final String ACTION = "kr.simtools.brief.ALARM";
    static final String ACTION_MORNING = "kr.simtools.brief.MORNING";
    private static final int RC_MORNING = 7100;
    static final String PREFS = "simbrief";
    private static final int RC_BASE = 7000, RC_MAX = 24;
    private static final String CH_SND = "brief_snd_v1", CH_QUIET = "brief_quiet_v1";
    static final String[][] CATS = {{"politics", "정치"}, {"economy", "경제"}, {"society", "사회"}, {"culture", "문화"}, {"sports", "스포츠"}};

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static JSONObject cfg(Context c) {
        try { return new JSONObject(prefs(c).getString("cfg", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    @Override
    public void onReceive(final Context ctx, final Intent in) {
        final String act = in == null ? null : in.getAction();
        if (act == null) return;
        final PendingResult pr = goAsync();
        final String label = in.getStringExtra("label");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    scheduleAll(ctx);                         // 다음 알람을 먼저 다시 맞춘다 (재부팅·앱 업데이트 후에도 이 경로)
                    if (ACTION.equals(act)) post(ctx, label == null ? "" : label);
                    else if (ACTION_MORNING.equals(act)) postMorning(ctx);
                } catch (Throwable ignore) {
                } finally { pr.finish(); }
            }
        }).start();
    }

    /** 켜져 있는 모든 시각의 다음 알람을 맞춘다 (이전 알람은 모두 취소) */
    static void scheduleAll(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        for (int i = 0; i < RC_MAX; i++) am.cancel(pi(c, i, ""));
        scheduleMorning(c, am);
        JSONArray times = cfg(c).optJSONArray("times");
        if (times == null) return;
        boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
        for (int i = 0; i < times.length() && i < RC_MAX; i++) {
            JSONObject t = times.optJSONObject(i);
            if (t == null || !t.optBoolean("on", true)) continue;
            String[] hm = t.optString("t", "").split(":");
            if (hm.length != 2) continue;
            int h, m;
            try { h = Integer.parseInt(hm[0].trim()); m = Integer.parseInt(hm[1].trim()); } catch (Exception e) { continue; }
            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, m); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0);
            if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1000) cal.add(Calendar.DAY_OF_YEAR, 1);
            PendingIntent p = pi(c, i, String.format(Locale.KOREA, "%02d:%02d", h, m));
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), p);
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), p);
            } catch (SecurityException e) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), p);
            }
        }
    }

    private static PendingIntent pi(Context c, int idx, String label) {
        Intent i = new Intent(c, BriefReceiver.class).setAction(ACTION).putExtra("label", label);
        return PendingIntent.getBroadcast(c, RC_BASE + idx, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /* ── 기기 달력(오늘 이후 from~to, 밀리초) ── */
    static boolean hasCalendar(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED;
    }

    static JSONArray calendar(Context c, long from, long to) {
        JSONArray out = new JSONArray();
        if (!hasCalendar(c)) return out;
        Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(b, from);
        ContentUris.appendId(b, to);
        Cursor cu = null;
        try {
            cu = c.getContentResolver().query(b.build(),
                    new String[]{CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
                            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION},
                    null, null, CalendarContract.Instances.BEGIN + " ASC");
            while (cu != null && cu.moveToNext() && out.length() < 60) {
                JSONObject o = new JSONObject();
                o.put("title", cu.getString(0) == null ? "" : cu.getString(0));
                o.put("start", cu.getLong(1));
                o.put("end", cu.getLong(2));
                o.put("allDay", cu.getInt(3) == 1);
                o.put("loc", cu.getString(4) == null ? "" : cu.getString(4));
                out.put(o);
            }
        } catch (Exception ignore) {
        } finally { if (cu != null) cu.close(); }
        return out;
    }

    /* ── 뉴스 가져오기 (실패하면 화면이 마지막으로 저장해 둔 헤드라인) ── */
    private static JSONObject fetchNews(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) return null;
        HttpURLConnection h = null;
        try {
            h = (HttpURLConnection) new URL(endpoint + (endpoint.contains("?") ? "&" : "?") + "cat=all&n=2").openConnection();
            h.setConnectTimeout(4000); h.setReadTimeout(6000);
            if (h.getResponseCode() != 200) return null;
            InputStream is = h.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            return j.optJSONObject("news");
        } catch (Exception e) { return null; }
        finally { if (h != null) h.disconnect(); }
    }

    /** 폰이 마지막으로 알고 있는 위치(12시간 이내). 위치 권한이 없으면 null */
    private static Location lastLocation(Context c) {
        try {
            if (c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
                    && c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null;
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            return best != null && System.currentTimeMillis() - best.getTime() < 12L * 3600000L ? best : null;
        } catch (Exception e) { return null; }
    }

    private static String[] wxInfo(int c) {
        if (c == 0) return new String[]{"☀️", "맑음"};
        if (c == 1) return new String[]{"🌤️", "대체로 맑음"};
        if (c == 2) return new String[]{"⛅", "구름 조금"};
        if (c == 3) return new String[]{"☁️", "흐림"};
        if (c == 45 || c == 48) return new String[]{"🌫️", "안개"};
        if (c >= 51 && c <= 57) return new String[]{"🌦️", "이슬비"};
        if (c >= 61 && c <= 67) return new String[]{"🌧️", "비"};
        if (c >= 71 && c <= 77) return new String[]{"❄️", "눈"};
        if (c >= 80 && c <= 82) return new String[]{"🌧️", "소나기"};
        if (c == 85 || c == 86) return new String[]{"❄️", "눈 소나기"};
        if (c >= 95) return new String[]{"⛈️", "뇌우"};
        return new String[]{"🌡️", "날씨"};
    }

    /** 오늘 예보 한 줄 (기상청 동네예보, brief-weather 경유). 실패하면 null → 화면이 저장해 둔 문구를 쓴다 */
    private static String fetchWeather(JSONObject w) {
        HttpURLConnection h = null;
        try {
            String u = "https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/brief-weather?lat=" + w.optDouble("lat") + "&lon=" + w.optDouble("lon")
                    + "&name=" + java.net.URLEncoder.encode(w.optString("name", ""), "UTF-8");
            h = (HttpURLConnection) new URL(u).openConnection();
            h.setConnectTimeout(5000); h.setReadTimeout(8000);
            if (h.getResponseCode() != 200) return null;
            InputStream is = h.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            if (!j.optBoolean("ok")) return null;
            JSONObject d = j.getJSONArray("daily").getJSONObject(0);
            String t = d.optBoolean("partial") || d.isNull("min") || d.isNull("max")
                    ? "지금 " + Math.round(j.getJSONObject("now").getDouble("temp")) + "°"
                    : Math.round(d.getDouble("min")) + "°/" + Math.round(d.getDouble("max")) + "°";
            return d.optString("emoji") + " " + w.optString("name", "") + " " + d.optString("wf") + " · " + t + " · 강수 " + (d.isNull("pop") ? "-" : String.valueOf(d.getInt("pop"))) + "%";
        } catch (Exception e) { return null; }
        finally { if (h != null) h.disconnect(); }
    }

    private static String today() { return new SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(new Date()); }

    private static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH_SND) == null) {
            NotificationChannel ch = new NotificationChannel(CH_SND, "SIM Brief (심툴즈 알림음)", NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(Uri.parse("android.resource://" + c.getPackageName() + "/raw/brief_chime"),
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_QUIET) == null) {
            NotificationChannel ch = new NotificationChannel(CH_QUIET, "SIM Brief", NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
    }

    /** 브리핑 알림을 띄운다 (설정 화면의 '지금 테스트'도 이 함수를 쓴다) */
    static void post(Context c, String label) {
        JSONObject cfg = cfg(c);
        boolean sound = cfg.optBoolean("sound", true);
        JSONArray want = cfg.optJSONArray("cats");
        JSONObject cache = null;
        try { cache = new JSONObject(prefs(c).getString("cache", "{}")); } catch (Exception ignore) {}
        // 일기예보는 뉴스와 동시에 받아 알림이 늦어지지 않게 한다
        final String[] wx = {null};
        final JSONObject wc = cfg.optJSONObject("weather");
        // '현재 위치(자동)'이면 폰이 알고 있는 가장 최근 위치로 예보 위치를 갱신 (권한·위치가 없으면 화면이 마지막으로 저장한 위치)
        if (wc != null && wc.optBoolean("auto")) {
            try {
                Location l = lastLocation(c);
                if (l != null) {
                    float[] d = new float[1];
                    Location.distanceBetween(wc.optDouble("lat"), wc.optDouble("lon"), l.getLatitude(), l.getLongitude(), d);
                    if (d[0] > 5000) wc.put("name", "현재 위치");
                    wc.put("lat", l.getLatitude()); wc.put("lon", l.getLongitude());
                }
            } catch (Exception ignore) {}
        }
        Thread wt = null;
        if (wc != null) { wt = new Thread(new Runnable() { @Override public void run() { wx[0] = fetchWeather(wc); } }); wt.start(); }
        JSONObject news = fetchNews(cfg.optString("endpoint", ""));
        if (wt != null) { try { wt.join(4000); } catch (InterruptedException ignore) {} }
        if (news == null && cache != null) news = cache.optJSONObject("news");

        StringBuilder big = new StringBuilder();
        String first = "";
        String wline = wx[0];
        if ((wline == null || wline.isEmpty()) && wc != null && cache != null && today().equals(cache.optString("date"))) wline = cache.optString("weather", "");
        if (wline != null && !wline.isEmpty()) { big.append(wline).append('\n'); first = wline; }
        // 일정: 기기 달력(오늘) + 화면이 오늘 저장해 둔 심스케줄
        StringBuilder sc = new StringBuilder();
        int cnt = 0;
        if (cfg.optBoolean("calDevice", true) && hasCalendar(c)) {
            Calendar s = Calendar.getInstance(); s.set(Calendar.HOUR_OF_DAY, 0); s.set(Calendar.MINUTE, 0); s.set(Calendar.SECOND, 0); s.set(Calendar.MILLISECOND, 0);
            JSONArray ev = calendar(c, s.getTimeInMillis(), s.getTimeInMillis() + 86400000L);
            SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.KOREA);
            for (int i = 0; i < ev.length(); i++) {
                JSONObject o = ev.optJSONObject(i); if (o == null) continue;
                cnt++;
                if (cnt <= 3) sc.append("· ").append(o.optBoolean("allDay") ? "종일" : f.format(new Date(o.optLong("start")))).append(' ').append(o.optString("title")).append('\n');
            }
        }
        if (cfg.optBoolean("calSim", true) && cache != null && today().equals(cache.optString("date"))) {
            JSONArray a = cache.optJSONArray("sched");
            for (int i = 0; a != null && i < a.length(); i++) { cnt++; if (cnt <= 5) sc.append("· ").append(a.optString(i)).append('\n'); }
        }
        if (cnt > 0) {
            if (big.length() > 0) big.append('\n');
            big.append("📅 오늘 일정 ").append(cnt).append("건\n").append(sc);
            if (first.isEmpty()) first = "오늘 일정 " + cnt + "건";
        }
        for (String[] cat : CATS) {
            if (want != null) { boolean on = false; for (int i = 0; i < want.length(); i++) if (cat[0].equals(want.optString(i))) on = true; if (!on) continue; }
            JSONArray a = news == null ? null : news.optJSONArray(cat[0]);
            if (a == null || a.length() == 0) continue;
            JSONObject o = a.optJSONObject(0);
            if (o == null) continue;
            if (big.length() > 0) big.append('\n');
            big.append('[').append(cat[1]).append("] ").append(o.optString("title"));
            if (first.isEmpty()) first = "[" + cat[1] + "] " + o.optString("title");
        }
        if (big.length() == 0) { big.append("누르면 오늘의 브리핑을 볼 수 있어요."); first = "오늘의 브리핑이 준비됐어요"; }

        channels(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Intent open = new Intent(c, MainActivity.class).setData(android.net.Uri.parse("simtools://tool/brief"));
        if (open != null) open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 1, open == null ? new Intent() : open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(c, CH_QUIET) : new android.app.Notification.Builder(c);
        nb.setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("SIM Brief" + (label.isEmpty() ? "" : " · " + label + " 브리핑"))
                .setContentText(first)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(big.toString().trim()))
                .setContentIntent(tap).setAutoCancel(true);
        if (Build.VERSION.SDK_INT < 26) {
            nb.setPriority(android.app.Notification.PRIORITY_HIGH);
        }
        try { nm.notify(7001, nb.build()); } catch (Exception ignore) {}
        if (sound) play(c, cfg.optString("soundId", ""), false);
    }

    /** "심툴즈" 알림음: 폰의 한국어 음성(TTS)을 높은 음정으로 읽어 아이 목소리 느낌을 낸다. 음성을 못 쓰면 3음 차임으로 대신한다. */
    static java.io.File voiceFile(Context c) { return new java.io.File(c.getFilesDir(), "brief_voice.wav"); }

    /** 마지막 재생 결과 (화면의 알림음 점검 표시용): ok / 실패 사유 */
    static volatile String LAST = "";

    /** 설정에서 고른 알림음을 재생: voice(저장해 둔 아이 목소리) · tts(폰 음성) · 그 밖에는 내장 멜로디(brief_s_<id>).
     *  preview=true 는 설정 화면 미리듣기(미디어 볼륨), false 는 실제 알림(알람 볼륨 — 무음·진동 모드에서도 들리도록) */
    static void play(Context c, String id, boolean preview) {
        if (id == null || id.isEmpty()) id = voiceFile(c).exists() ? "voice" : "tts";
        int usage = preview ? AudioAttributes.USAGE_MEDIA : AudioAttributes.USAGE_ALARM;
        String err;
        if ("sys".equals(id)) { AlarmReceiver.sysTone(c, true, 0); return; }
        if ("tts".equals(id)) { sayName(c, usage); return; }
        if (SoCoolSound.SOUND_ID.equals(id)) err = playMp(c, null, R.raw.socool_notify, usage);   // 쏘쿨 알림음(기본)
        else if (SoCoolSound.BABY_ID.equals(id)) err = playMp(c, null, R.raw.socool_baby, usage);   // 쏘쿨 알림음(아기 목소리)
        else if ("voice".equals(id) && voiceFile(c).exists() && voiceFile(c).length() > 1000) err = playMp(c, voiceFile(c), 0, usage);
        else {
            int res = c.getResources().getIdentifier("brief_s_" + id, "raw", c.getPackageName());
            err = res == 0 ? "소리 파일 없음(" + id + ")" : playMp(c, null, res, usage);
        }
        LAST = err == null ? "ok" : "실패: " + err;
        if (err != null) sayName(c, usage);
    }

    /** 성공하면 null, 실패하면 사유 */
    private static String playMp(Context c, java.io.File f, int resId, int usage) {
        MediaPlayer mp = null;
        final String[] err = {null};
        try {
            final CountDownLatch end = new CountDownLatch(1);
            mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            if (f != null) mp.setDataSource(f.getAbsolutePath());
            else {
                android.content.res.AssetFileDescriptor afd = c.getResources().openRawResourceFd(resId);
                mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
                afd.close();
            }
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) { err[0] = "재생 오류 " + what + "/" + extra; end.countDown(); return true; }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() { @Override public void onCompletion(MediaPlayer m) { end.countDown(); } });
            mp.prepare();
            mp.setVolume(1f, 1f);
            mp.start();
            end.await(6, TimeUnit.SECONDS);
            return err[0];
        } catch (Exception e) { return String.valueOf(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); }
        finally { try { if (mp != null) mp.release(); } catch (Exception ignore) {} }
    }

    private static void sayName(final Context c, final int usage) {
        final CountDownLatch ready = new CountDownLatch(1), done = new CountDownLatch(1);
        final boolean[] ok = {false};
        final TextToSpeech[] tts = new TextToSpeech[1];
        try {
            tts[0] = new TextToSpeech(c.getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override public void onInit(int st) { ok[0] = st == TextToSpeech.SUCCESS; ready.countDown(); }
            });
            if (!ready.await(4, TimeUnit.SECONDS) || !ok[0]) throw new Exception("tts");
            TextToSpeech t = tts[0];
            int lang = t.setLanguage(Locale.KOREAN);
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) throw new Exception("lang");
            t.setAudioAttributes(new AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            t.setPitch(2.0f);            // 높은 음정 = 아이 목소리 느낌
            t.setSpeechRate(1.0f);
            t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onDone(String id) { done.countDown(); }
                @Override public void onError(String id) { done.countDown(); }
            });
            if (t.speak("심툴즈", TextToSpeech.QUEUE_FLUSH, null, "simbrief") != TextToSpeech.SUCCESS) throw new Exception("speak");
            done.await(4, TimeUnit.SECONDS);
            LAST = (LAST == null || LAST.isEmpty() || LAST.startsWith("ok") ? "" : LAST + " → ") + "ok(폰 음성)";
        } catch (Exception e) {
            LAST = LAST + " / 폰 음성도 실패: " + e.getMessage();
            chime(c, usage);
        } finally {
            try { if (tts[0] != null) tts[0].shutdown(); } catch (Exception ignore) {}
        }
    }

    private static void chime(Context c, int usage) {
        int res = c.getResources().getIdentifier("brief_chime", "raw", c.getPackageName());
        if (res != 0) playMp(c, null, res, usage);
    }

    /* ───────── 모닝톡: 매일 아침 정해진 시각에 날씨·유의사항·오늘 일정을 구어체로 알려 주는 알림 ───────── */
    /* ── 모닝톡으로 나간 내용을 화면(대화 기록)이 가져갈 수 있게 보관한다: [{at, title, first, body}] ── */
    static synchronized void morningOutPush(Context c, String title, String first, String body, long at) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("mout", "[]"));
            JSONObject o = new JSONObject();
            o.put("at", at); o.put("title", title == null ? "" : title); o.put("first", first == null ? "" : first); o.put("body", body == null ? "" : body);
            a.put(o);
            while (a.length() > 30) a.remove(0);
            prefs(c).edit().putString("mout", a.toString()).apply();
        } catch (Exception ignore) {}
    }

    static synchronized String morningOutList(Context c) { return prefs(c).getString("mout", "[]"); }

    static synchronized void morningOutAck(Context c, long at) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("mout", "[]")), b = new JSONArray();
            for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && o.optLong("at", 0) != at) b.put(o); }
            prefs(c).edit().putString("mout", b.toString()).apply();
        } catch (Exception ignore) {}
    }

    static JSONObject morningCfg(Context c) {
        try { return new JSONObject(prefs(c).getString("morning", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    private static PendingIntent piMorning(Context c) {
        Intent i = new Intent(c, BriefReceiver.class).setAction(ACTION_MORNING);
        return PendingIntent.getBroadcast(c, RC_MORNING, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void scheduleMorning(Context c, AlarmManager am) {
        try {
            am.cancel(piMorning(c));
            JSONObject m = morningCfg(c);
            if (!m.optBoolean("on", false)) return;
            String[] hm = m.optString("t", "07:30").split(":");
            int h = Integer.parseInt(hm[0].trim()), mi = Integer.parseInt(hm[1].trim());
            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, mi); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0);
            if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1000) cal.add(Calendar.DAY_OF_YEAR, 1);
            boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), piMorning(c));
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), piMorning(c));
            } catch (SecurityException e) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), piMorning(c)); }
        } catch (Exception ignore) {}
    }

    private static String pick(String... a) { return a[(int) (Math.random() * a.length)]; }

    private static JSONObject fetchWeatherJson(double lat, double lon, String name) {
        HttpURLConnection h = null;
        try {
            String u = "https://gpqlximhoqdybcewdfde.supabase.co/functions/v1/brief-weather?lat=" + lat + "&lon=" + lon + "&name=" + java.net.URLEncoder.encode(name, "UTF-8");
            h = (HttpURLConnection) new URL(u).openConnection();
            h.setConnectTimeout(5000); h.setReadTimeout(8000);
            if (h.getResponseCode() != 200) return null;
            InputStream is = h.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            return j.optBoolean("ok") ? j : null;
        } catch (Exception e) { return null; }
        finally { if (h != null) h.disconnect(); }
    }

    private static String eunNeun(String w) {
        if (w == null || w.isEmpty()) return "는";
        char ch = w.charAt(w.length() - 1);
        if (ch >= 0xAC00 && ch <= 0xD7A3) return ((ch - 0xAC00) % 28) != 0 ? "은" : "는";
        return "는";
    }

    /** 좌표 → 동네 이름(예: 방학동). 실패하면 빈 문자열 */
    private static String dongName(double lat, double lon) {
        HttpURLConnection h = null;
        try {
            h = (HttpURLConnection) new URL("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=16&accept-language=ko&lat=" + lat + "&lon=" + lon).openConnection();
            h.setRequestProperty("User-Agent", "SoCool/1.0 (morning-talk)");
            h.setConnectTimeout(4000); h.setReadTimeout(5000);
            if (h.getResponseCode() != 200) return "";
            InputStream is = h.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject a = new JSONObject(bo.toString("UTF-8")).optJSONObject("address");
            if (a == null) return "";
            String[] keys = {"suburb", "quarter", "neighbourhood", "village", "town", "city_district", "borough", "city"};
            for (String k : keys) { String v = a.optString(k, "").trim(); if (!v.isEmpty()) return v; }
            return "";
        } catch (Exception e) { return ""; }
        finally { if (h != null) h.disconnect(); }
    }

    /** 모닝톡 문구 만들기 → {title, first, body} */
    static String[] morningText(Context c, JSONObject m) {
        String nm = m.optString("name", "").trim();
        String place = m.optString("place", "").trim();
        double lat = m.optDouble("lat", 37.5665), lon = m.optDouble("lon", 126.978);
        boolean auto = m.optBoolean("auto", true);
        String dong = "";
        if (auto) {
            Location l = lastLocation(c);
            if (l != null) {
                lat = l.getLatitude(); lon = l.getLongitude(); place = "";
                String dn = dongName(lat, lon);
                if (!dn.isEmpty()) { dong = dn; prefs(c).edit().putString("lastDong", dn).apply(); }
                else dong = prefs(c).getString("lastDong", "");
            }
        }
        JSONObject w = fetchWeatherJson(lat, lon, place);
        String greet = pick("좋은 아침이에요!", "굿모닝! 잘 주무셨어요?", "일어나셨어요? 좋은 아침이에요!", "상쾌한 아침이네요!", "아침이 밝았어요!");
        if (!nm.isEmpty()) greet = nm + "님, " + greet;
        StringBuilder b = new StringBuilder(greet).append(' ').append(pick("오늘도 힘차게 시작해 봐요 ☀️", "오늘 하루도 파이팅이에요 💪", "기분 좋게 하루 열어 볼까요? 😊", "오늘도 좋은 일만 가득하길요 🍀")).append("\n\n");
        String first = greet;
        // 날씨 + 유의사항
        if (w != null) {
            try {
                JSONObject d = w.getJSONArray("daily").getJSONObject(0);
                String wf = d.optString("wf", ""), emoji = d.optString("emoji", "🌤️");
                String where;
                if (!dong.isEmpty()) where = "지금 계신 " + dong + eunNeun(dong);
                else if (!place.isEmpty()) where = place + eunNeun(place);
                else where = "지금 계신 곳은";
                boolean hasR = !(d.isNull("min") || d.isNull("max"));
                int mn = hasR ? (int) Math.round(d.getDouble("min")) : 0, mx = hasR ? (int) Math.round(d.getDouble("max")) : 0;
                int pop = d.isNull("pop") ? -1 : d.optInt("pop", -1);
                StringBuilder wl = new StringBuilder(emoji).append(' ').append(where).append(" 오늘 ").append(wf);
                if (hasR) wl.append(", ").append(mn).append("도에서 ").append(mx).append("도 사이예요.");
                else wl.append("이고 지금 ").append(Math.round(w.getJSONObject("now").getDouble("temp"))).append("도예요.");
                b.append(wl).append('\n'); first = wl.toString();
                StringBuilder tips = new StringBuilder();
                if (wf.contains("눈")) tips.append("눈 소식이 있어요, 길 미끄러우니 조심하세요 ⛄\n");
                else if (pop >= 60 || wf.contains("비") || wf.contains("소나기")) tips.append(pick("비 소식 있어요! 우산 꼭 챙기세요 ☔\n", "오늘 비가 와요~ 우산 잊지 마세요 ☔\n"));
                else if (pop >= 30) tips.append("혹시 모르니 우산 하나 챙겨 가시면 좋아요 🌂\n");
                if (hasR && mn <= 0) tips.append(pick("꽤 춥네요, 따뜻하게 입고 나가세요 🧣\n", "영하권이에요! 목도리랑 장갑 챙기세요 🧤\n"));
                else if (hasR && mn <= 8) tips.append("아침저녁 쌀쌀해요, 겉옷 챙기세요 🧥\n");
                if (hasR && mx >= 30) tips.append(pick("많이 더워요, 물 자주 드세요 💧\n", "더위 조심하세요! 시원하게 입고 나가세요 😎\n"));
                if (hasR && mx - mn >= 10) tips.append("일교차가 커요, 감기 조심하세요 🤧\n");
                double p10 = w.optDouble("pm10", -1), p25 = w.optDouble("pm25", -1);
                if ((p10 > 80) || (p25 > 35)) tips.append("미세먼지가 나빠요, 마스크 챙기세요 😷\n");
                if (tips.length() == 0) tips.append(pick("오늘은 날씨가 무난해요, 나들이하기 좋겠어요 😊\n", "특별한 날씨 걱정은 없어요, 편하게 다녀오세요 👍\n"));
                b.append(tips);
            } catch (Exception e) { b.append("날씨는 지금 확인하지 못했어요. 창밖 한번 봐 주세요 😅\n"); }
        } else b.append("날씨는 지금 확인하지 못했어요. 창밖 한번 봐 주세요 😅\n");
        // 오늘 일정
        StringBuilder sc = new StringBuilder(); int cnt = 0;
        String td = today();
        JSONArray ss = m.optJSONArray("sched");
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.KOREA);
        for (int i = 0; ss != null && i < ss.length(); i++) {
            JSONObject o = ss.optJSONObject(i); if (o == null || !td.equals(o.optString("d"))) continue;
            cnt++; if (cnt <= 4) sc.append("· ").append(o.optString("t").isEmpty() ? "종일" : o.optString("t")).append(' ').append(o.optString("title")).append('\n');
        }
        if (m.optBoolean("calDevice", true) && hasCalendar(c)) {
            Calendar s0 = Calendar.getInstance(); s0.set(Calendar.HOUR_OF_DAY, 0); s0.set(Calendar.MINUTE, 0); s0.set(Calendar.SECOND, 0); s0.set(Calendar.MILLISECOND, 0);
            JSONArray ev = calendar(c, s0.getTimeInMillis(), s0.getTimeInMillis() + 86400000L);
            for (int i = 0; i < ev.length(); i++) {
                JSONObject o = ev.optJSONObject(i); if (o == null) continue;
                cnt++; if (cnt <= 4) sc.append("· ").append(o.optBoolean("allDay") ? "종일" : f.format(new Date(o.optLong("start")))).append(' ').append(o.optString("title")).append('\n');
            }
        }
        b.append('\n');
        if (cnt > 0) { b.append("📅 오늘 일정은 ").append(cnt).append("건이에요.\n").append(sc); if (cnt > 4) b.append("…외 ").append(cnt - 4).append("건\n"); }
        else b.append(pick("📅 오늘은 잡힌 일정이 없어요. 여유로운 하루 보내세요 😊\n", "📅 오늘은 일정이 비어 있어요. 하고 싶은 걸 해 보세요 🙌\n"));
        b.append('\n').append(pick("그럼 오늘도 쏘쿨하게! 😎", "오늘도 응원할게요, 화이팅! 💙", "좋은 하루 보내세요~ 🌈"));
        return new String[]{pick("☀️ 쏘쿨 모닝톡", "☀️ 굿모닝 모닝톡", "🌤️ 오늘의 모닝톡"), first, b.toString().trim()};
    }

    static void postMorning(Context c) {
        JSONObject m = morningCfg(c);
        if (!m.optBoolean("on", false) && !m.optBoolean("test", false)) return;
        String[] t = morningText(c, m);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        SoCoolSound.channel(c, "morning_sc2", "쏘쿨 모닝톡", NotificationManager.IMPORTANCE_HIGH, "아침 인사·날씨·일정", "morning_v1");
        Intent open = new Intent(c, MainActivity.class).setData(android.net.Uri.parse("simtools://tool/assistant"));
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 2, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, "morning_sc2") : new android.app.Notification.Builder(c);
        nb.setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(t[0]).setContentText(t[1])
                .setStyle(new android.app.Notification.BigTextStyle().bigText(t[2])).setContentIntent(tap).setAutoCancel(true);
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(android.app.Notification.PRIORITY_HIGH);
        try { nm.notify(7002, nb.build()); morningOutPush(c, t[0], t[1], t[2], System.currentTimeMillis()); } catch (Exception ignore) {}
    }
}
