package kr.simtools.suite;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 쏘쿨 로컬 로그인 금고(VaultStore).
 *  - 사이트 호스트별 아이디·비밀번호를 Android Keystore 키(alias socool_vault_v1, AES/GCM/NoPadding)로 암호화해
 *    앱 전용 SharedPreferences(vault_prefs)에만 저장한다. 외부 라이브러리 없이 Android 내장 API 만 쓴다.
 *  - 비밀번호는 네이티브(Java) 안에서만 다룬다. getPassword() 는 절대 JS·AI·서버로 반환하지 않는다.
 *  - listMeta() 는 host·user·updatedAt 만 돌려준다(비밀번호 제외).
 */
final class VaultStore {
    private VaultStore() {}

    private static final String ALIAS = "socool_vault_v1";
    private static final String PREFS = "vault_prefs";
    private static final String KEY_ENTRIES = "entries";
    private static final int IV_LEN = 12;

    /* ───── 키(AES-256 GCM, Android Keystore) ───── */
    private static SecretKey key(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            try { SecretKey k = (SecretKey) ks.getKey(ALIAS, null); if (k != null) return k; } catch (Exception ignore) {}
            if (!create) return null;
            try { ks.deleteEntry(ALIAS); } catch (Exception ignore) {}   // 망가진 키는 지우고 새로 만든다
        }
        if (!create) return null;
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(spec);
        return kg.generateKey();
    }

    /** IV(12바이트) + 암호문을 합친 뒤 Base64 로 저장 */
    private static String enc(String s) throws Exception {
        SecretKey k = key(true);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, k);
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(s.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String dec(String v) throws Exception {
        SecretKey k = key(false);
        if (k == null) throw new IllegalStateException("nokey");
        byte[] all = Base64.decode(v, Base64.NO_WRAP);
        if (all.length <= IV_LEN) throw new IllegalArgumentException("bad");
        byte[] iv = new byte[IV_LEN];
        byte[] ct = new byte[all.length - IV_LEN];
        System.arraycopy(all, 0, iv, 0, IV_LEN);
        System.arraycopy(all, IV_LEN, ct, 0, ct.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }

    /* ───── 저장소 ───── */
    private static JSONObject entries(Context ctx) {
        try {
            String s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ENTRIES, "{}");
            return new JSONObject(s);
        } catch (Exception e) { return new JSONObject(); }
    }

    private static void putEntries(Context ctx, JSONObject o) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ENTRIES, o.toString()).apply();
    }

    /** 입력한 주소나 호스트를 소문자·www 제거·포트/경로 제거한 호스트로 정리 */
    static String normalizeHost(String urlOrHost) {
        if (urlOrHost == null) return "";
        String s = urlOrHost.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        String host = null;
        if (s.contains("://")) {
            try { host = Uri.parse(s).getHost(); } catch (Exception e) { host = null; }
        } else {
            String t = s;
            int at = t.indexOf('@'); if (at >= 0) t = t.substring(at + 1);
            int sl = t.indexOf('/'); if (sl >= 0) t = t.substring(0, sl);
            int q = t.indexOf('?'); if (q >= 0) t = t.substring(0, q);
            int h = t.indexOf('#'); if (h >= 0) t = t.substring(0, h);
            if (t.startsWith("[")) { int e = t.indexOf(']'); host = e > 0 ? t.substring(0, e + 1) : t; }
            else { int c = t.indexOf(':'); host = c >= 0 ? t.substring(0, c) : t; }
        }
        if (host == null) return "";
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.startsWith("www.")) host = host.substring(4);
        if (host.isEmpty() || host.contains(" ") || host.contains("/") || host.contains(":")) return "";
        return host;
    }

    /** 저장(실패는 예외 없이 false). save() 의 결과를 알 수 있는 변형 */
    static synchronized boolean saveChecked(Context ctx, String host, String user, String pass) {
        try {
            String h = normalizeHost(host);
            if (h.isEmpty() || user == null || pass == null || pass.isEmpty()) return false;
            String eu = enc(user), ep = enc(pass);
            JSONObject o = entries(ctx);
            JSONObject e = new JSONObject();
            e.put("u", eu);
            e.put("p", ep);
            e.put("updatedAt", System.currentTimeMillis());
            o.put(h, e);
            putEntries(ctx, o);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** 사이트 로그인 저장(암호화). 실패하면 아무것도 저장하지 않는다 */
    static synchronized void save(Context ctx, String host, String user, String pass) {
        saveChecked(ctx, host, user, pass);
    }

    static synchronized String getUser(Context ctx, String host) {
        try {
            String h = normalizeHost(host);
            if (h.isEmpty()) return "";
            JSONObject e = entries(ctx).optJSONObject(h);
            if (e == null) return "";
            return dec(e.optString("u"));
        } catch (Throwable t) { return ""; }
    }

    /** 비밀번호 복호화 — 네이티브 전용. JS·AI·서버로 절대 노출하지 않는다 */
    static synchronized String getPassword(Context ctx, String host) {
        try {
            String h = normalizeHost(host);
            if (h.isEmpty()) return null;
            JSONObject e = entries(ctx).optJSONObject(h);
            if (e == null) return null;
            return dec(e.optString("p"));
        } catch (Throwable t) { return null; }
    }

    static synchronized boolean has(Context ctx, String host) {
        String h = normalizeHost(host);
        return !h.isEmpty() && entries(ctx).has(h);
    }

    static synchronized long updatedAt(Context ctx, String host) {
        String h = normalizeHost(host);
        if (h.isEmpty()) return 0L;
        JSONObject e = entries(ctx).optJSONObject(h);
        return e == null ? 0L : e.optLong("updatedAt", 0L);
    }

    static synchronized void remove(Context ctx, String host) {
        try {
            String h = normalizeHost(host);
            if (h.isEmpty()) return;
            JSONObject o = entries(ctx);
            if (o.has(h)) { o.remove(h); putEntries(ctx, o); }
        } catch (Throwable ignore) {}
    }

    /** [{host, user, updatedAt}] — 비밀번호는 절대 넣지 않는다 */
    static synchronized JSONArray listMeta(Context ctx) {
        JSONArray out = new JSONArray();
        try {
            JSONObject o = entries(ctx);
            List<String> ks = new ArrayList<String>();
            Iterator<String> it = o.keys();
            while (it.hasNext()) ks.add(it.next());
            Collections.sort(ks);
            for (String k : ks) {
                JSONObject e = o.optJSONObject(k);
                if (e == null) continue;
                String u = "";
                try { u = dec(e.optString("u")); } catch (Throwable ignore) {}
                JSONObject m = new JSONObject();
                m.put("host", k);
                m.put("user", u);
                m.put("updatedAt", e.optLong("updatedAt", 0L));
                out.put(m);
            }
        } catch (Throwable ignore) {}
        return out;
    }
}
