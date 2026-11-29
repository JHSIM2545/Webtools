package kr.simtools.suite;

import android.app.Activity;
import android.content.Context;
import android.content.MutableContextWrapper;
import android.graphics.Color;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** AI 가 브라우저 작업 중 사용자의 도움(로그인·본인인증·확인 등)이 필요할 때, 그 브라우저 화면을 그대로 보여 준다. 사용자가 직접 한 뒤 '계속'을 누르면 AI 가 이어 간다. */
public class AgentActivity extends Activity {
    private LinearLayout root;
    private WebView w;

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + .5f); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        w = WebAgentService.WEB;
        if (w == null || !WebAgentService.busy) { finish(); return; }
        root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(Color.parseColor("#111111"));
        LinearLayout bar = new LinearLayout(this); bar.setOrientation(LinearLayout.VERTICAL); bar.setBackgroundColor(Color.parseColor("#22262e")); bar.setPadding(dp(14), dp(12), dp(14), dp(10));
        TextView tv = new TextView(this); tv.setTextColor(Color.WHITE); tv.setTextSize(14.5f);
        tv.setText("AI가 도움을 기다리고 있어요\n" + WebAgentService.askReason + "\n(비밀번호·인증번호는 직접 입력하세요. AI는 입력하지 않아요)");
        bar.addView(tv);
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setPadding(0, dp(8), 0, 0);
        Button ok = new Button(this); ok.setText("완료했어요 · 계속"); Button no = new Button(this); no.setText("중단");
        row.addView(ok, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); row.addView(no, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(row);
        ok.setOnClickListener(v -> { WebAgentService.resume(true); finish(); });
        no.setOnClickListener(v -> { WebAgentService.resume(false); finish(); });
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (w.getParent() instanceof ViewGroup) ((ViewGroup) w.getParent()).removeView(w);
        try { ((MutableContextWrapper) w.getContext()).setBaseContext(this); } catch (Throwable ignore) { /* 그대로 */ }
        root.addView(w, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    public void onBackPressed() { if (w != null && w.canGoBack()) w.goBack(); else super.onBackPressed(); }

    @Override
    protected void onDestroy() {
        try { if (root != null && w != null) root.removeView(w); if (w != null) ((MutableContextWrapper) w.getContext()).setBaseContext(getApplicationContext()); } catch (Throwable ignore) { /* 그대로 */ }
        WebAgentService.relayout();
        super.onDestroy();
    }
}
