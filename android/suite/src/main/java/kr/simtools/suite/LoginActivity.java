package kr.simtools.suite;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 표준 로그인 창. 어떤 사이트든 같은 모양의 입력창(아이디·비밀번호)을 앱이 직접 보여 주고, 입력값은 앱이 사이트의 로그인 칸에 채워 제출한다.
 * AI·서버는 이 값을 받지도 보지도 않는다(화면 캡처도 막는다). 비밀번호 관리자(OS 자동완성)는 이 입력창에서 쓸 수 있다.
 * 2차 인증·보안문자가 나오면 ‘웹 화면에서 직접 로그인’으로 넘어간다.
 */
public class LoginActivity extends Activity {
    private EditText id, pw; private TextView err; private CheckBox save; private boolean sent;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + .5f); }
    private GradientDrawable bg(int color, int r) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(r)); return g; }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        final WebView w = WebAgentService.WEB;
        if (w == null || !WebAgentService.busy) { finish(); return; }
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.parseColor("#66000000")));
        String url = w.getUrl(), site = WebAgentService.siteOf(url == null ? "" : url);
        String t = w.getTitle(); if (t == null || t.trim().isEmpty() || t.length() > 24) t = site;

        LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL); card.setBackground(bg(Color.WHITE, 24)); card.setPadding(dp(20), dp(20), dp(20), dp(16));
        TextView title = new TextView(this); title.setText(t.trim() + " 로그인"); title.setTextColor(Color.parseColor("#111111")); title.setTextSize(20); title.setTypeface(null, android.graphics.Typeface.BOLD); card.addView(title);
        TextView sub = new TextView(this); sub.setText("🔒 " + site + " · SoCool 로그인"); sub.setTextColor(Color.parseColor("#777777")); sub.setTextSize(12); sub.setPadding(0, dp(2), 0, dp(10)); card.addView(sub);
        err = new TextView(this); err.setTextColor(Color.parseColor("#D32F2F")); err.setTextSize(13); err.setPadding(0, 0, 0, dp(8)); err.setVisibility(View.GONE);
        if (!WebAgentService.loginErr.isEmpty()) { err.setText(WebAgentService.loginErr); err.setVisibility(View.VISIBLE); }
        card.addView(err);

        id = field("아이디, 이메일 또는 전화번호", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        pw = field("비밀번호", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (Build.VERSION.SDK_INT >= 26) { id.setAutofillHints(View.AUTOFILL_HINT_USERNAME); pw.setAutofillHints(View.AUTOFILL_HINT_PASSWORD); id.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES); pw.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES); }
        card.addView(id, lp(0));
        LinearLayout pr = new LinearLayout(this); pr.setOrientation(LinearLayout.HORIZONTAL); pr.setGravity(Gravity.CENTER_VERTICAL); pr.setBackground(bg(Color.parseColor("#F3F3F3"), 14));
        pw.setBackground(null); pr.addView(pw, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView eye = new TextView(this); eye.setText("보기"); eye.setTextColor(Color.parseColor("#666666")); eye.setTextSize(13); eye.setPadding(dp(8), dp(8), dp(14), dp(8));
        eye.setOnClickListener(v -> { boolean show = (pw.getInputType() & InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) == 0; pw.setInputType(InputType.TYPE_CLASS_TEXT | (show ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD)); pw.setSelection(pw.length()); eye.setText(show ? "숨김" : "보기"); });
        pr.addView(eye); card.addView(pr, lp(8));

        save = new CheckBox(this); save.setText("이 폰의 KeyBox에 저장(다음부터 자동 로그인)"); save.setChecked(true); save.setTextSize(13); save.setTextColor(Color.parseColor("#333333")); card.addView(save, lp(6));

        Button go = new Button(this); go.setText("로그인"); go.setTextColor(Color.WHITE); go.setTextSize(16); go.setAllCaps(false); go.setBackground(bg(Color.parseColor("#111111"), 28));
        go.setOnClickListener(v -> submit(w, site)); card.addView(go, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        if (Vault.match(this, url) != null) {
            Button vb = new Button(this); vb.setText("🔐 저장된 정보로 로그인"); vb.setAllCaps(false); vb.setBackground(bg(Color.parseColor("#E8F0FE"), 28)); vb.setTextColor(Color.parseColor("#1A56DB"));
            vb.setOnClickListener(v -> vaultFill(w)); LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)); vp.topMargin = dp(8); card.addView(vb, vp);
        }
        LinearLayout note = new LinearLayout(this); note.setBackground(bg(Color.parseColor("#F7F7F7"), 14)); note.setPadding(dp(14), dp(10), dp(14), dp(10));
        TextView nt = new TextView(this); nt.setText("🔒 로그인 정보는 이 폰 안에서만 처리돼요.\nAI와 서버는 볼 수 없어요."); nt.setTextSize(12.5f); nt.setTextColor(Color.parseColor("#555555")); note.addView(nt);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); np.topMargin = dp(12); card.addView(note, np);

        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setPadding(0, dp(6), 0, 0);
        Button web = text("보안문자·추가 인증 (웹 화면)"), no = text("취소");
        web.setOnClickListener(v -> { sent = true; WebAgentService.resume(true); finish(); });   // 제출 없이 계속 → 서비스가 웹 화면 넘기기로 진행(2차 인증·보안문자용)
        no.setOnClickListener(v -> { sent = true; WebAgentService.resume(false); finish(); });
        row.addView(web, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); row.addView(no, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row);

        ScrollView sv = new ScrollView(this); FrameLayout_wrap(sv, card);
        setContentView(sv);
    }

    private void FrameLayout_wrap(ScrollView sv, LinearLayout card) {
        LinearLayout holder = new LinearLayout(this); holder.setGravity(Gravity.CENTER); holder.setPadding(dp(16), dp(40), dp(16), dp(40));
        holder.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.setFillViewport(true); sv.addView(holder, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }
    private EditText field(String hint, int type) {
        EditText e = new EditText(this); e.setHint(hint); e.setInputType(type); e.setSingleLine(true); e.setTextSize(16); e.setTextColor(Color.parseColor("#111111")); e.setHintTextColor(Color.parseColor("#888888"));
        e.setBackground(bg(Color.parseColor("#F3F3F3"), 14)); e.setPadding(dp(14), dp(14), dp(14), dp(14)); return e;
    }
    private LinearLayout.LayoutParams lp(int top) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); p.topMargin = dp(top); return p; }
    private Button text(String t) { Button b = new Button(this); b.setText(t); b.setAllCaps(false); b.setTextSize(13); b.setTextColor(Color.parseColor("#555555")); b.setBackground(null); return b; }
    private void toast(String m) { Toast.makeText(this, m, Toast.LENGTH_SHORT).show(); }

    /** 입력한 값을 사이트의 로그인 칸에 채워 제출한다(도메인 확인 포함). 값은 이 화면과 사이트 페이지 밖으로 나가지 않는다. */
    private void submit(final WebView w, final String site) {
        final String u = id.getText().toString().trim(), p = pw.getText().toString();
        if (u.isEmpty() || p.isEmpty()) { toast("아이디와 비밀번호를 입력해 주세요"); return; }
        w.evaluateJavascript(Vault.fillScript(site, u, p), v -> {
            String r = v == null ? "" : v;
            if (r.contains("ok")) {
                if (save.isChecked()) { String sr = Vault.save(this, site, u, p); if (sr.equals("locked")) Vault.unlock(this, () -> { Vault.save(this, site, u, p); }, null); }
                pw.setText(""); id.setText(""); sent = true; WebAgentService.loginSubmitted = true; WebAgentService.resume(true); finish();
            } else {
                err.setText(r.contains("domain") ? "이 화면은 등록된 사이트와 달라서 입력하지 않았어요" : "이 화면에서 로그인 칸을 찾지 못했어요. ‘웹 화면에서 직접 로그인’을 눌러 주세요"); err.setVisibility(View.VISIBLE);
            }
        });
    }
    private void vaultFill(final WebView w) {
        try {
            org.json.JSONObject c = Vault.cred(this, w.getUrl()); if (c == null) { toast("저장된 정보가 없어요"); return; }
            w.evaluateJavascript(Vault.fillScript(c.optString("site"), c.optString("u"), c.optString("p")), v -> { if (v != null && v.contains("ok")) { sent = true; WebAgentService.loginSubmitted = true; WebAgentService.resume(true); finish(); } else toast("저장된 정보로 채우지 못했어요"); });
        } catch (Vault.Locked e) { Vault.unlock(this, () -> vaultFill(w), null);
        } catch (Throwable e) { toast("KeyBox를 열지 못했어요"); }
    }

    @Override public void onBackPressed() { sent = true; WebAgentService.resume(false); finish(); }
    @Override protected void onDestroy() { super.onDestroy(); if (!sent && WebAgentService.waiting && WebAgentService.loginCard) { /* 화면이 닫혀도 서비스는 알림으로 다시 열 수 있다 */ } }
}
