package kr.simtools.suite;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.security.keystore.UserNotAuthenticatedException;
import android.text.InputType;
import android.util.Base64;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * KeyBox. 아이디·비밀번호를 안드로이드 Keystore 키(AES-GCM)로 암호화해 이 폰 안에만 저장한다.
 *  - 키는 화면 잠금·생체 인증을 한 뒤 WIN초 동안만 쓸 수 있다(시간이 지나면 다시 인증).
 *  - 값은 네이티브 입력창에서만 받고, 웹 화면(JS)·AI·서버로는 보내지 않는다. 로그인 칸에 직접 넣을 때만 복호화한다.
 *  - 저장한 사이트(등록 도메인)와 같은 https 사이트에서만 채운다(피싱·주입 방어).
 */
final class Vault {
    private Vault() {}
    private static final String ALIAS = "simvault_key_v1", PREFS = "simvault";
    static final int WIN = 1800;   // 인증 뒤 30분

    static final class Locked extends Exception { Locked() { super("locked"); } }

    /* ───── 키 ───── */
    private static SecretKey key(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
        if (ks.containsAlias(ALIAS)) return (SecretKey) ks.getKey(ALIAS, null);
        if (!create) return null;
        for (int pass = 0; pass < 2; pass++) {
            try {
                KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
                        .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(false);
                if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(WIN, KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
                else b.setUserAuthenticationValidityDurationSeconds(WIN);
                if (pass == 0 && Build.VERSION.SDK_INT >= 28) b.setIsStrongBoxBacked(true);   // 칩이 없으면 다음 바퀴에서 일반 보관
                KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"); g.init(b.build()); return g.generateKey();
            } catch (Exception e) { if (pass == 1) throw e; }
        }
        return null;
    }
    static boolean secure(Context c) {
        android.app.KeyguardManager k = (android.app.KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE); return k != null && k.isDeviceSecure();
    }
    private static String enc(String s) throws Exception {
        SecretKey k = key(true); Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        try { c.init(Cipher.ENCRYPT_MODE, k); } catch (UserNotAuthenticatedException e) { throw new Locked(); }
        byte[] ct = c.doFinal(s.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(c.getIV(), Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }
    private static String dec(String v) throws Exception {
        SecretKey k = key(false); if (k == null) throw new IllegalStateException("nokey");
        String[] p = v.split(":"); Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        try { c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, Base64.decode(p[0], Base64.NO_WRAP))); } catch (UserNotAuthenticatedException e) { throw new Locked(); }
        return new String(c.doFinal(Base64.decode(p[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    /* ───── 저장소 ───── */
    private static JSONObject all(Context c) { try { return new JSONObject(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("e", "{}")); } catch (Exception e) { return new JSONObject(); } }
    private static void put(Context c, JSONObject o) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("e", o.toString()).apply(); }
    /** 입력한 주소를 등록 도메인으로 정리(https://www.login.coupang.com/x → coupang.com) */
    static String site(String in) {
        String s = String.valueOf(in).trim().toLowerCase(); if (s.isEmpty()) return "";
        if (!s.contains("://")) s = "https://" + s;
        return WebAgentService.siteOf(s);
    }
    static JSONArray list(Context c) {
        JSONArray out = new JSONArray(); JSONObject o = all(c);
        java.util.Iterator<String> it = o.keys(); java.util.List<String> ks = new java.util.ArrayList<String>(); while (it.hasNext()) ks.add(it.next()); java.util.Collections.sort(ks);
        for (String k : ks) { JSONObject e = o.optJSONObject(k); if (e != null) try { out.put(new JSONObject().put("site", k).put("user", e.optString("um")).put("at", e.optLong("at"))); } catch (Exception ignore) {} }
        return out;
    }
    static void delete(Context c, String site) { JSONObject o = all(c); o.remove(site(site).isEmpty() ? site : site(site)); put(c, o); }
    static void clear(Context c) {
        put(c, new JSONObject()); try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(ALIAS); } catch (Exception ignore) {}
    }
    /** 지금 주소(https)에 맞는 등록 사이트가 있으면 그 이름, 없으면 null */
    static String match(Context c, String url) {
        try {
            if (url == null || !url.startsWith("https://")) return null;
            String s = WebAgentService.siteOf(url), h = android.net.Uri.parse(url).getHost(); if (s.isEmpty() || h == null) return null;
            h = h.toLowerCase(); if (!(h.equals(s) || h.endsWith("." + s))) return null;
            return all(c).has(s) ? s : null;
        } catch (Exception e) { return null; }
    }
    /** 저장. 반환: ok / locked / nosecure / fail */
    static String save(Context c, String site, String user, String pass) {
        try {
            if (!secure(c)) return "nosecure";
            String s = site(site); if (s.isEmpty() || user.isEmpty() || pass.isEmpty()) return "fail";
            String eu = enc(user), ep = enc(pass);
            JSONObject o = all(c); o.put(s, new JSONObject().put("u", eu).put("p", ep).put("um", mask(user)).put("at", System.currentTimeMillis())); put(c, o); return "ok";
        } catch (Locked e) { return "locked"; } catch (KeyPermanentlyInvalidatedException e) { clear(c); return "reset"; } catch (Exception e) { return "fail"; }
    }
    private static String mask(String u) { return u.length() <= 2 ? u.charAt(0) + "***" : u.substring(0, 2) + "***" + (u.contains("@") ? u.substring(u.indexOf('@')) : ""); }
    /** 복호화(로그인 칸에 넣을 때만). 잠겨 있으면 Locked */
    static JSONObject cred(Context c, String url) throws Exception {
        String s = match(c, url); if (s == null) return null;
        JSONObject e = all(c).optJSONObject(s); if (e == null) return null;
        try { return new JSONObject().put("site", s).put("u", dec(e.optString("u"))).put("p", dec(e.optString("p"))); }
        catch (KeyPermanentlyInvalidatedException x) { clear(c); throw new IllegalStateException("reset"); }
    }

    /* ───── 입력칸에 채우기(도메인 한 번 더 확인) ───── */
    static String fillScript(String site, String u, String p) {
        return "(function(u,p,site){try{var h=location.hostname.toLowerCase();if(location.protocol!=='https:'||!(h===site||h.endsWith('.'+site)))return 'domain';"
            + "function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>0&&r.height>0&&s.visibility!=='hidden'&&s.display!=='none'&&!e.disabled&&!e.readOnly}"
            + "var pw=[].slice.call(document.querySelectorAll('input[type=password]')).filter(vis)[0];if(!pw)return 'nopw';"
            + "var scope=pw.form||document;var ins=[].slice.call(scope.querySelectorAll('input')).filter(function(e){return vis(e)&&/^(text|email|tel|)$/i.test(e.type||'')});"
            + "var us=null;for(var i=0;i<ins.length;i++){if(ins[i].compareDocumentPosition(pw)&4)us=ins[i];}"
            + "var d=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set;"
            + "function set(e,v){e.focus();d.call(e,v);e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));}"
            + "if(us)set(us,u);set(pw,p);"
            + "var b=scope.querySelector&&scope.querySelector('button[type=submit],input[type=submit]');"
            + "setTimeout(function(){try{if(b&&vis(b))b.click();else if(pw.form&&pw.form.requestSubmit)pw.form.requestSubmit();else pw.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,bubbles:true}));}catch(e){}},350);"
            + "return 'ok';}catch(e){return 'err';}})(" + JSONObject.quote(u) + "," + JSONObject.quote(p) + "," + JSONObject.quote(site) + ")";
    }

    /* ───── 잠금 해제(화면 잠금·생체) ───── */
    static void unlock(final Activity a, final Runnable ok, final Runnable fail) {
        try {
            if (Build.VERSION.SDK_INT < 29) { toast(a, "이 안드로이드 버전에서는 KeyBox 잠금 해제를 지원하지 않아요(안드로이드 10 이상)"); if (fail != null) fail.run(); return; }
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(a).setTitle("KeyBox 잠금 해제").setSubtitle("해제하면 " + (WIN / 60) + "분 동안 저장된 로그인을 쓸 수 있어요");
            if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            else b.setDeviceCredentialAllowed(true);
            b.build().authenticate(new CancellationSignal(), a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { if (ok != null) ok.run(); }
                @Override public void onAuthenticationError(int code, CharSequence msg) { if (fail != null) fail.run(); }
            });
        } catch (Throwable e) { toast(a, "잠금 해제 화면을 열지 못했어요"); if (fail != null) fail.run(); }
    }
    private static void toast(final Activity a, final String m) { a.runOnUiThread(new Runnable() { @Override public void run() { Toast.makeText(a, m, Toast.LENGTH_LONG).show(); } }); }

    /** 저장 창: 사이트 주소·아이디·비밀번호를 네이티브 입력창에서 직접 받는다(웹 화면·AI·서버를 거치지 않음, 화면 캡처 방지) */
    static void addDialog(final Activity a, final String preSite, final Runnable done) {
        a.runOnUiThread(new Runnable() { @Override public void run() {
            if (!secure(a)) { toast(a, "먼저 폰에 화면 잠금(PIN·패턴·지문)을 설정해 주세요. KeyBox는 화면 잠금으로 보호돼요"); return; }
            int pad = (int) (18 * a.getResources().getDisplayMetrics().density);
            LinearLayout box = new LinearLayout(a); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(pad, pad / 2, pad, 0);
            final EditText s = new EditText(a), u = new EditText(a), p = new EditText(a);
            s.setHint("사이트 주소 (예: coupang.com)"); s.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI); s.setText(preSite == null ? "" : preSite);
            u.setHint("아이디"); u.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            p.setHint("비밀번호"); p.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            for (EditText e : new EditText[]{s, u, p}) { e.setSingleLine(true); if (Build.VERSION.SDK_INT >= 26) e.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO); box.addView(e); }
            TextView t = new TextView(a); t.setTextSize(12); t.setPadding(0, pad / 2, 0, 0);
            t.setText("이 폰 안에서 암호화되어 저장돼요. AI·서버·화면(웹)으로는 보내지 않고, 같은 사이트의 로그인 칸에 직접 넣을 때만 쓰여요.");
            box.addView(t);
            final AlertDialog d = new AlertDialog.Builder(a).setTitle("🔐 로그인 정보 저장").setView(box).setNegativeButton("취소", null).setPositiveButton("저장", null).create();
            d.getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
            d.setOnShowListener(new DialogInterface.OnShowListener() { @Override public void onShow(DialogInterface di) {
                d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new android.view.View.OnClickListener() { @Override public void onClick(android.view.View v) {
                    final String site = s.getText().toString().trim(), user = u.getText().toString().trim(), pass = p.getText().toString();
                    if (site(site).isEmpty() || user.isEmpty() || pass.isEmpty()) { toast(a, "사이트·아이디·비밀번호를 모두 입력해 주세요"); return; }
                    d.dismiss(); p.setText("");
                    persist(a, site, user, pass, done, false);
                } });
            } });
            d.show();
        } });
    }
    private static void persist(final Activity a, final String site, final String user, final String pass, final Runnable done, boolean retried) {
        String r = save(a, site, user, pass);
        if (r.equals("locked") && !retried) { unlock(a, new Runnable() { @Override public void run() { persist(a, site, user, pass, done, true); } }, null); return; }
        if (r.equals("ok")) { toast(a, "🔐 " + site(site) + " 로그인 정보를 KeyBox에 저장했어요"); if (done != null) done.run(); }
        else if (r.equals("nosecure")) toast(a, "화면 잠금이 설정되어 있지 않아 저장하지 못했어요");
        else if (r.equals("reset")) toast(a, "보안 설정이 바뀌어 KeyBox가 초기화됐어요. 다시 저장해 주세요");
        else toast(a, "저장하지 못했어요. 다시 시도해 주세요");
    }
}
