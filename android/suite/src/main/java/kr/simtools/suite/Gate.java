package kr.simtools.suite;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 구매·예약 확인 게이트. 브라우저 에이전트가 ‘결제하기·주문하기·예약 확정’ 같은 마지막 버튼 앞에 오면:
 *  1) 사용자가 미리 허용한 사이트인지, 2) 화면에서 읽은 결제 금액이 한도 이하인지, 3) 하루 횟수를 넘지 않았는지 확인하고,
 *  4) 상품·금액을 사용자에게 보여 준 뒤 지문·화면잠금으로 승인해야만 앱이 그 버튼을 한 번 누른다. 하나라도 안 되면 사용자에게 화면을 넘긴다.
 * 금액을 읽지 못하면 승인 요청 없이 넘긴다(모르는 금액으로 결제하지 않는다).
 */
final class Gate {
    private Gate() {}
    static final Pattern PAY = Pattern.compile("결제\\s*하기|주문\\s*하기|바로\\s*구매|구매\\s*하기|예약\\s*하기|예약\\s*확정|예약\\s*완료|pay\\s*now|place\\s*order|buy\\s*now", Pattern.CASE_INSENSITIVE);
    private static final Pattern NEG = Pattern.compile("취소|환불|삭제|반품|교환|변경", Pattern.CASE_INSENSITIVE);
    private static final String PREFS = "simgate";

    static boolean isPay(String label) { return label != null && PAY.matcher(label).find() && !NEG.matcher(label).find(); }
    private static SharedPreferences sp(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static Set<String> sites(Context c) { return new TreeSet<String>(sp(c).getStringSet("sites", new HashSet<String>())); }
    static void add(Context c, String site) { String s = Vault.site(site); if (s.isEmpty()) return; Set<String> st = sites(c); st.add(s); sp(c).edit().putStringSet("sites", st).apply(); }
    static void remove(Context c, String site) { String s = Vault.site(site); Set<String> st = sites(c); st.remove(s.isEmpty() ? site : s); sp(c).edit().putStringSet("sites", st).apply(); }
    static int limit(Context c) { return sp(c).getInt("limit", 50000); }
    static int daily(Context c) { return sp(c).getInt("daily", 2); }
    static void setLimit(Context c, int won) { sp(c).edit().putInt("limit", Math.max(0, won)).apply(); }
    static void setDaily(Context c, int n) { sp(c).edit().putInt("daily", Math.max(0, n)).apply(); }
    /** 허용 목록에 있는 사이트의 https 화면인가 */
    static boolean allowed(Context c, String url) {
        try {
            if (url == null || !url.startsWith("https://")) return false;
            String s = WebAgentService.siteOf(url), h = android.net.Uri.parse(url).getHost(); if (s.isEmpty() || h == null) return false;
            h = h.toLowerCase(); return (h.equals(s) || h.endsWith("." + s)) && sites(c).contains(s);
        } catch (Exception e) { return false; }
    }
    private static String today() { return new SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(new Date()); }
    static JSONArray log(Context c) { try { return new JSONArray(sp(c).getString("log", "[]")); } catch (Exception e) { return new JSONArray(); } }
    static int todayCount(Context c) {
        int n = 0; JSONArray a = log(c); String t = today();
        for (int i = 0; i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && t.equals(o.optString("d")) && o.optBoolean("paid")) n++; }
        return n;
    }
    static void record(Context c, String url, JSONObject sum, String label, String result, boolean paid) {
        try {
            JSONArray a = log(c), b = new JSONArray();
            JSONObject o = new JSONObject().put("d", today()).put("t", new SimpleDateFormat("HH:mm", Locale.KOREA).format(new Date())).put("site", WebAgentService.siteOf(url))
                    .put("amount", sum == null || sum.isNull("amount") ? -1 : sum.optLong("amount", -1)).put("label", label).put("result", result).put("paid", paid);
            a.put(o); int from = Math.max(0, a.length() - 50); for (int i = from; i < a.length(); i++) b.put(a.get(i));
            sp(c).edit().putString("log", b.toString()).apply();
        } catch (Exception ignore) {}
    }
    static JSONObject info(Context c) {
        try { return new JSONObject().put("sites", new JSONArray(sites(c))).put("limit", limit(c)).put("daily", daily(c)).put("today", todayCount(c)).put("log", log(c)); } catch (Exception e) { return new JSONObject(); }
    }

    /** 결제 화면에서 금액·상품 줄을 읽는 스크립트(읽지 못하면 amount 가 null) */
    static final String SUMMARY = "(function(){try{"
        + "var L=(document.body.innerText||'').split('\\n').map(function(s){return s.replace(/\\s+/g,' ').trim()}).filter(Boolean);"
        + "function num(s){var m=s.match(/(\\d{1,3}(?:,\\d{3})+|\\d+)\\s*원/);return m?parseInt(m[1].replace(/,/g,''),10):null}"
        + "var T1=/(최종\\s*결제\\s*금액|총\\s*결제\\s*(예정)?\\s*금액|결제\\s*(예정)?\\s*금액|결제할\\s*금액)/,T2=/(총\\s*주문\\s*금액|최종\\s*금액|총\\s*금액|합계)/;"
        + "var amt=null,src='';"
        + "for(var p=0;p<2&&amt==null;p++){var K=p?T2:T1;for(var i=0;i<L.length;i++){if(K.test(L[i])&&L[i].length<60){var n=num(L[i]);if(n==null&&i+1<L.length&&L[i+1].length<30)n=num(L[i+1]);if(n!=null){amt=n;src=L[i].slice(0,40);}}}}"
        + "var items=[];for(var j=0;j<L.length&&!items.length;j++){if(/(주문\\s*상품|상품\\s*정보|주문\\s*내역|예약\\s*정보|예약\\s*내용|예약\\s*일시)/.test(L[j])&&L[j].length<20){for(var k=j+1;k<L.length&&items.length<5;k++){if(L[k].length<=80)items.push(L[k]);}}}"
        + "return JSON.stringify({host:location.hostname,title:(document.title||'').slice(0,60),amount:amt,src:src,items:items});"
        + "}catch(e){return JSON.stringify({err:1})}})()";

    /** 자동 승인 요청을 낼 수 있는지. 안 되면 사용자에게 넘길 이유, 되면 null */
    static String check(Context c, String url, JSONObject sum) {
        if (!allowed(c, url)) return "이 사이트는 구매 허용 목록에 없어요. 직접 진행해 주세요";
        if (sum == null || sum.isNull("amount")) return "결제 금액을 화면에서 읽지 못했어요. 금액을 확인하고 직접 진행해 주세요";
        long amt = sum.optLong("amount");
        if (amt <= 0) return "결제 금액이 0원이라 확인이 필요해요. 직접 확인해 주세요";
        if (amt > limit(c)) return "결제 금액 " + won(amt) + "이 1회 한도 " + won(limit(c)) + "을 넘어요. 직접 확인해 주세요";
        if (todayCount(c) >= daily(c)) return "오늘 자동 결제 횟수(" + daily(c) + "회)를 모두 썼어요. 직접 진행해 주세요";
        return null;
    }
    static String won(long n) { return String.format(Locale.KOREA, "%,d원", n); }
    static String describe(JSONObject sum, String label, String url) {
        StringBuilder b = new StringBuilder("사이트: ").append(WebAgentService.siteOf(url)).append("\n누를 버튼: ‘").append(label).append("’\n금액: ").append(won(sum.optLong("amount")));
        JSONArray it = sum.optJSONArray("items");
        if (it != null && it.length() > 0) { b.append("\n내용:"); for (int i = 0; i < it.length() && i < 4; i++) b.append("\n · ").append(it.optString(i)); }
        else b.append("\n(상품·예약 내용을 화면에서 읽지 못했어요. 화면에서 직접 확인하세요)");
        return b.append("\n※ 금액·내용은 화면 글자에서 읽은 값이에요. 위 화면을 확인한 뒤 승인하세요").toString();
    }
}
