package kr.simtools.suite;

import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * SIM Assistant 카톡 도우미의 보관함. 모두 이 폰 안에만 둔다(계정 동기화 대상이 아님).
 * 대화 내용은 사용자가 켠 방만 저장하고(방마다 200개, 3일), 켜지 않은 방은 이름만 목록에 남긴다.
 * 방은 알림의 방 번호(tag)로 구분해, 이름이 같은 방에 잘못 보내지 않게 한다.
 */
final class KakaoStore {
    private KakaoStore() {}

    private static final int MAX_MSG = 200, MAX_ROOM = 100;
    private static volatile long KEEP_MS = 3L * 24 * 3600 * 1000;

    /** 방별 답장 창구(알림의 '답장' 버튼). 앱 프로세스가 살아 있는 동안만 유효 */
    private static final Map<String, Reply> REPLIES = new HashMap<>();

    static final class Reply {
        final PendingIntent intent; final RemoteInput[] inputs;
        Reply(PendingIntent i, RemoteInput[] r) { intent = i; inputs = r; }
    }

    private static SharedPreferences sp(Context c) { return c.getSharedPreferences("simkakao", Context.MODE_PRIVATE); }

    private static JSONObject rooms(Context c) {
        try { return new JSONObject(sp(c).getString("rooms", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    private static JSONArray msgs(Context c, String id) {
        try { return new JSONArray(sp(c).getString("m:" + id, "[]")); } catch (Exception e) { return new JSONArray(); }
    }

    private static JSONArray fresh(JSONArray a) {
        JSONArray out = new JSONArray();
        long min = System.currentTimeMillis() - KEEP_MS;
        for (int i = Math.max(0, a.length() - MAX_MSG); i < a.length(); i++) {
            JSONObject m = a.optJSONObject(i);
            if (m != null && m.optLong("at") >= min) out.put(m);
        }
        return out;
    }

    static synchronized void reply(String id, Reply r) { REPLIES.put(id, r); }

    /** 메신저별 감시 켜기/끄기(기본은 모두 켬) · 대화 보관 기간(일) */
    static synchronized boolean appOn(Context c, String key) {
        try { return new JSONObject(sp(c).getString("apps", "{}")).optBoolean(key, true); } catch (Exception e) { return true; }
    }
    static synchronized void setApp(Context c, String key, boolean on) {
        try { JSONObject o = new JSONObject(sp(c).getString("apps", "{}")); o.put(key, on); sp(c).edit().putString("apps", o.toString()).apply(); } catch (Exception e) { /* 그대로 */ }
    }
    /** 사용자가 직접 추가한 메신저 {패키지: 이름} · 알림을 보낸 적 있는 앱 {패키지: 이름} */
    static synchronized JSONObject customs(Context c) { try { return new JSONObject(sp(c).getString("customs", "{}")); } catch (Exception e) { return new JSONObject(); } }
    static synchronized void addCustom(Context c, String pkg, String label) {
        try { JSONObject o = customs(c); o.put(pkg, label == null || label.isEmpty() ? pkg : label); sp(c).edit().putString("customs", o.toString()).apply(); setApp(c, "c:" + pkg, true); } catch (Exception e) { /* 그대로 */ }
    }
    static synchronized JSONObject seenPkgs(Context c) { try { return new JSONObject(sp(c).getString("seenpk", "{}")); } catch (Exception e) { return new JSONObject(); } }
    static synchronized void seenPkg(Context c, String pkg, String label) {
        try {
            JSONObject o = seenPkgs(c); if (o.has(pkg) && !(label != null && !label.isEmpty() && o.optString(pkg).equals(pkg))) return;
            o.put(pkg, label == null || label.isEmpty() ? pkg : label);
            while (o.length() > 120) { java.util.Iterator<String> it = o.keys(); if (it.hasNext()) o.remove(it.next()); else break; }
            sp(c).edit().putString("seenpk", o.toString()).apply();
        } catch (Exception e) { /* 그대로 */ }
    }
    /** 메신저를 목록에서 없앤다: 그 메신저의 방·대화를 지우고 감시를 끈다(직접 추가한 앱이면 추가 목록에서도 뺀다) */
    static synchronized void removeApp(Context c, String key) {
        try {
            JSONObject all = rooms(c); SharedPreferences.Editor ed = sp(c).edit(); java.util.ArrayList<String> del = new java.util.ArrayList<>();
            for (Iterator<String> it = all.keys(); it.hasNext(); ) { String id = it.next(); String k = all.getJSONObject(id).optString("ak", "kakao"); if (k.equals(key)) del.add(id); }
            for (String id : del) { all.remove(id); ed.remove("m:" + id); REPLIES.remove(id); }
            ed.putString("rooms", all.toString());
            if (key.startsWith("c:")) { JSONObject cu = customs(c); cu.remove(key.substring(2)); ed.putString("customs", cu.toString()); }
            ed.apply(); setApp(c, key, false);
        } catch (Exception e) { /* 그대로 */ }
    }
    /** 메신저별 '새 방은 자동으로 대화 저장' (기본 꺼짐) */
    static synchronized boolean auto(Context c, String key) { try { return new JSONObject(sp(c).getString("auto", "{}")).optBoolean(key, false); } catch (Exception e) { return false; } }
    static synchronized void setAuto(Context c, String key, boolean on) { try { JSONObject o = new JSONObject(sp(c).getString("auto", "{}")); o.put(key, on); sp(c).edit().putString("auto", o.toString()).apply(); } catch (Exception e) { /* 그대로 */ } }
    static synchronized String autos(Context c) { return sp(c).getString("auto", "{}"); }
    static synchronized String apps(Context c) { return sp(c).getString("apps", "{}"); }
    static synchronized void setKeep(Context c, int days) { int d = Math.max(1, Math.min(30, days)); sp(c).edit().putInt("keepDays", d).apply(); KEEP_MS = d * 24L * 3600 * 1000; }
    static synchronized int keep(Context c) { int d = sp(c).getInt("keepDays", 3); KEEP_MS = d * 24L * 3600 * 1000; return d; }


    /** 메일 앱 표시: 메신저가 아니라 메일을 읽는 앱(예: Knox Portal). 값이 없으면(null) 아직 정하지 않은 것 */
    static synchronized Boolean mailOf(Context c, String key) {
        try { JSONObject o = new JSONObject(sp(c).getString("mail", "{}")); return o.has(key) ? Boolean.valueOf(o.optBoolean(key)) : null; } catch (Exception e) { return null; }
    }
    static synchronized String mails(Context c) { return sp(c).getString("mail", "{}"); }
    static synchronized void setMail(Context c, String key, boolean on) {
        try {
            JSONObject o = new JSONObject(sp(c).getString("mail", "{}")); o.put(key, on); sp(c).edit().putString("mail", o.toString()).apply();
            if (on) {   // 메일 앱으로 바꾸면, 전에 대화방처럼 쌓인 것(예: '미개봉 3건')은 지운다
                JSONObject all = rooms(c); SharedPreferences.Editor ed = sp(c).edit(); java.util.ArrayList<String> del = new java.util.ArrayList<>();
                for (Iterator<String> it = all.keys(); it.hasNext(); ) { String id = it.next(); JSONObject r = all.getJSONObject(id); if (key.equals(r.optString("ak")) && !r.optBoolean("mail")) del.add(id); }
                for (String id : del) { all.remove(id); ed.remove("m:" + id); REPLIES.remove(id); }
                ed.putString("rooms", all.toString()).apply();
            }
        } catch (Exception e) { /* 그대로 */ }
    }

    /** 개수만 알리는 메일 알림: 제목은 없지만 방(카드)은 만들어 둔다(알림 내용을 확인할 수 있게 dbg 기록) */
    static synchronized void addMailSeen(Context c, String id, String appLabel, String appKey, String pkg, String roomName, String dbg) {
        try {
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) r = new JSONObject().put("on", true).put("read", 0).put("last", System.currentTimeMillis());
            if (!r.optBoolean("alias")) r.put("name", roomName);
            r.put("group", false).put("named", true).put("mail", true).put("app", appLabel).put("ak", appKey).put("pk", pkg).put("dbg", dbg);
            sp(c).edit().putString("rooms", all.put(id, r).toString()).apply();
        } catch (Exception e) { /* 그대로 */ }
    }

    /** 메일 한 통(제목)을 그 메일 앱의 방에 메시지처럼 넣는다. 같은 보낸이·제목은 한 번만 */
    static synchronized void addMail(Context c, String id, String appLabel, String appKey, String pkg, String roomName, String sender, String subject, long at, String dbg) {
        try {
            keep(c);
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) r = new JSONObject().put("on", true).put("read", 0);   // 메일은 처음부터 저장(끄면 개수만 센다)
            if (!r.optBoolean("alias")) r.put("name", roomName);
            r.put("group", false).put("named", true).put("mail", true).put("app", appLabel).put("ak", appKey).put("pk", pkg).put("dbg", dbg);
            String key = sender + "|" + subject; int h = key.hashCode();
            SharedPreferences.Editor ed = sp(c).edit();
            if (r.optBoolean("on")) {
                JSONArray a = fresh(msgs(c, id));
                for (int i = a.length() - 1; i >= 0 && i >= a.length() - 80; i--) { JSONObject m = a.getJSONObject(i); if (m.optString("s").equals(sender) && m.optString("t").equals(subject)) { ed.putString("rooms", all.put(id, r).toString()).apply(); return; } }
                a.put(new JSONObject().put("at", at).put("s", sender).put("t", subject.length() > 300 ? subject.substring(0, 300) : subject));
                ed.putString("m:" + id, fresh(a).toString());
            } else {
                JSONArray sk = r.optJSONArray("sk"); if (sk == null) sk = new JSONArray();
                for (int i = 0; i < sk.length(); i++) if (sk.optInt(i) == h) { ed.putString("rooms", all.put(id, r).toString()).apply(); return; }
                sk.put(h); JSONArray cut = new JSONArray(); for (int i = Math.max(0, sk.length() - 60); i < sk.length(); i++) cut.put(sk.get(i));
                r.put("sk", cut).put("offn", r.optInt("offn") + 1);
            }
            r.put("last", Math.max(at, r.optLong("last"))).put("ls", sender);
            ed.putString("rooms", all.put(id, r).toString()).apply();
        } catch (Exception e) { /* 한 건 저장 실패는 건너뜀 */ }
    }

    static synchronized void add(Context c, String id, String appLabel, String appKey, String pkg, String name, boolean named, boolean group, String sender, String text, long at, String dbg) {
        try {
            keep(c);
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) r = new JSONObject().put("on", auto(c, appKey)).put("read", 0);   // 새 방: 그 메신저가 자동 저장이면 처음부터 켬
            // 방 이름이 담긴 알림으로 한 번 알아낸 이름은, 이름 칸이 없는 알림(보낸 사람 이름만 있는 것)으로 덮어쓰지 않는다
            if (!r.optBoolean("alias") && (named || !r.optBoolean("named"))) r.put("name", name).put("group", group).put("named", named);
            r.put("app", appLabel).put("ak", appKey).put("pk", pkg).put("dbg", dbg).put("last", Math.max(at, r.optLong("last"))).put("ls", sender);
            if (!r.optBoolean("on")) {   // 저장하지 않는 방도 새 카톡이 몇 개 왔는지는 센다(내용은 저장하지 않는다). 같은 알림이 다시 올라온 것은 세지 않는다
                String k = at + "|" + sender + "|" + text.hashCode();
                if (!k.equals(r.optString("offk"))) r.put("offk", k).put("offn", r.optInt("offn") + 1);
            }
            all.put(id, r);
            if (all.length() > MAX_ROOM) {   // 오래된 '꺼진 방'부터 정리
                String old = null; long t = Long.MAX_VALUE;
                for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                    String k = it.next(); JSONObject o = all.getJSONObject(k);
                    if (!o.optBoolean("on") && o.optLong("last") < t) { t = o.optLong("last"); old = k; }
                }
                if (old != null) { all.remove(old); sp(c).edit().remove("m:" + old).apply(); }
            }
            SharedPreferences.Editor ed = sp(c).edit().putString("rooms", all.toString());
            {   // 도착한 메시지는 방을 켜 뒀는지와 상관없이 일단 저장한다(나중에 방을 켜면 이어서 보이고, 지우기는 '대화 지우기'·방 끄기)
                JSONArray a = fresh(msgs(c, id));
                for (int i = a.length() - 1; i >= 0 && i >= a.length() - 20; i--) {   // 같은 알림이 다시 올라온 것은 건너뜀
                    JSONObject m = a.getJSONObject(i);
                    if (m.optLong("at") == at && m.optString("s").equals(sender) && m.optString("t").equals(text)) { ed.apply(); return; }
                }
                a.put(new JSONObject().put("at", at).put("s", sender).put("t", text.length() > 1000 ? text.substring(0, 1000) : text));
                ed.putString("m:" + id, fresh(a).toString());
            }
            ed.apply();
        } catch (Exception e) { /* 한 건 저장 실패는 건너뜀 */ }
    }

    /** [{id,name,group,on,last,count,unread,canReply}] */
    static synchronized String list(Context c) {
        JSONArray out = new JSONArray();
        try {
            JSONObject all = rooms(c);
            for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                String id = it.next(); JSONObject r = all.getJSONObject(id);
                JSONArray a = r.optBoolean("on") ? fresh(msgs(c, id)) : new JSONArray();
                int unread = 0;
                for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).optLong("at") > r.optLong("read")) unread++;
                out.put(new JSONObject(r.toString()).put("id", id).put("count", a.length()).put("unread", unread).put("canReply", REPLIES.containsKey(id)));
            }
        } catch (Exception e) { /* 읽은 만큼만 */ }
        return out.toString();
    }

    static synchronized void setOn(Context c, String id, boolean on) {
        try {
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) return;
            r.put("on", on).put("offn", 0);
            SharedPreferences.Editor ed = sp(c).edit().putString("rooms", all.toString());
            if (!on) ed.remove("m:" + id);   // 끄면 저장해 둔 대화도 지운다
            ed.apply();
        } catch (Exception e) { /* 그대로 둠 */ }
    }

    static synchronized String messages(Context c, String id) {
        JSONObject r = rooms(c).optJSONObject(id);
        if (r == null) return "[]";   // 꺼 둔 방도 도착한 메시지는 저장돼 있다
        JSONArray a = fresh(msgs(c, id));
        try { for (int i = 0; i < a.length(); i++) a.getJSONObject(i).put("new", a.getJSONObject(i).optLong("at") > r.optLong("read")); } catch (Exception e) { /* 표시만 생략 */ }
        return a.toString();
    }

    /** 저장하지 않는 방의 '새 카톡 N개' 표시를 지운다 */
    static synchronized void seen(Context c, String id) {
        try {
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) return;
            r.put("offn", 0);
            sp(c).edit().putString("rooms", all.toString()).apply();
        } catch (Exception e) { /* 그대로 둠 */ }
    }

    /** 방 이름을 사용자가 직접 정한다(자동으로 찾은 이름보다 우선) */
    static synchronized void rename(Context c, String id, String name) {
        try {
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null || name == null || name.trim().isEmpty()) return;
            r.put("name", name.trim().length() > 40 ? name.trim().substring(0, 40) : name.trim()).put("named", true).put("alias", true);
            sp(c).edit().putString("rooms", all.toString()).apply();
        } catch (Exception e) { /* 그대로 둠 */ }
    }

    static synchronized void markRead(Context c, String id, long upTo) {
        try {
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) return;
            r.put("read", Math.max(upTo, r.optLong("read")));
            sp(c).edit().putString("rooms", all.toString()).apply();
        } catch (Exception e) { /* 그대로 둠 */ }
    }

    /** 이 방의 저장된 대화만 지운다. 방 자체와 답장 기능(보내기)은 그대로 남긴다 */
    static synchronized void clearHist(Context c, String id) {
        try {
            JSONObject all = rooms(c), r = all.optJSONObject(id);
            if (r == null) return;
            r.put("read", System.currentTimeMillis()).put("offn", 0);
            sp(c).edit().putString("rooms", all.toString()).remove("m:" + id).apply();
        } catch (Exception e) { /* 그대로 둠 */ }
    }

    static synchronized void clear(Context c) { sp(c).edit().clear().apply(); REPLIES.clear(); }

    /** "ok" | "off"(켜지 않은 방) | "empty" | "nosession"(답장할 알림이 없음) | "fail" */
    static synchronized String send(Context c, String id, String text) {
        JSONObject r = rooms(c).optJSONObject(id);
        if (r == null || !r.optBoolean("on")) return "off";
        if (text == null || text.trim().isEmpty()) return "empty";
        Reply p = REPLIES.get(id);
        if (p == null) return "nosession";
        try {
            Intent i = new Intent();
            Bundle b = new Bundle();
            for (RemoteInput in : p.inputs) b.putCharSequence(in.getResultKey(), text.trim());
            RemoteInput.addResultsToIntent(p.inputs, i, b);
            p.intent.send(c, 0, i);
            return "ok";
        } catch (PendingIntent.CanceledException e) { REPLIES.remove(id); return "nosession"; }
        catch (Exception e) { return "fail"; }
    }
}
