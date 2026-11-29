package kr.simtools.suite;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 브라우저 작업 중 AI가 ‘정보’를 물어볼 때(예: 골프장 이름) 쓰는 질문 창. 사이트 화면이 필요 없으니 입력창만 보여 주고, 답은 작업에 이어서 쓴다. */
public class AskActivity extends Activity {
    private boolean sent;
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + .5f); }
    private GradientDrawable bg(int c, int r) { GradientDrawable g = new GradientDrawable(); g.setColor(c); g.setCornerRadius(dp(r)); return g; }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!WebAgentService.busy) { finish(); return; }
        LinearLayout holder = new LinearLayout(this); holder.setGravity(Gravity.CENTER); holder.setPadding(dp(16), dp(40), dp(16), dp(40)); holder.setBackgroundColor(Color.parseColor("#66000000"));
        LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL); card.setBackground(bg(Color.WHITE, 24)); card.setPadding(dp(20), dp(20), dp(20), dp(14));
        TextView h = new TextView(this); h.setText("AI가 물어봐요"); h.setTextSize(13); h.setTextColor(Color.parseColor("#777777")); card.addView(h);
        TextView q = new TextView(this); q.setText(WebAgentService.askReason); q.setTextSize(17); q.setTextColor(Color.parseColor("#111111")); q.setPadding(0, dp(6), 0, dp(12)); card.addView(q);
        final EditText in = new EditText(this); in.setHint("답변을 입력하세요"); in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE); in.setMinLines(1); in.setMaxLines(4); in.setTextSize(16);
        in.setBackground(bg(Color.parseColor("#F3F3F3"), 14)); in.setPadding(dp(14), dp(14), dp(14), dp(14)); card.addView(in);
        TextView n = new TextView(this); n.setText("비밀번호·카드번호·인증번호는 여기에 쓰지 마세요."); n.setTextSize(12); n.setTextColor(Color.parseColor("#888888")); n.setPadding(0, dp(6), 0, dp(10)); card.addView(n);
        Button ok = new Button(this); ok.setText("답변 보내기"); ok.setAllCaps(false); ok.setTextColor(Color.WHITE); ok.setBackground(bg(Color.parseColor("#111111"), 28));
        ok.setOnClickListener(v -> { String a = in.getText().toString().trim(); if (a.isEmpty()) return; sent = true; WebAgentService.answer = a; WebAgentService.resume(true); finish(); });
        card.addView(ok, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));
        Button no = new Button(this); no.setText("작업 중단"); no.setAllCaps(false); no.setBackground(null); no.setTextColor(Color.parseColor("#555555"));
        no.setOnClickListener(v -> { sent = true; WebAgentService.resume(false); finish(); }); card.addView(no);
        holder.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(holder);
    }
    @Override public void onBackPressed() { sent = true; WebAgentService.resume(false); finish(); }
}
