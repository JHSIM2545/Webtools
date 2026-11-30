package kr.simtools.suite;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 앱이 꺼져 있거나 화면이 잠겨 있어도 알람 시각에 전체 화면으로 뜨는 알람 화면(끄기·5분 뒤 다시 알림). */
public class AlarmRingActivity extends Activity {
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + .5f); }
    private GradientDrawable bg(int c, int r) { GradientDrawable g = new GradientDrawable(); g.setColor(c); g.setCornerRadius(dp(r)); return g; }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        else getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final String title = nz(getIntent().getStringExtra("title"), "알람"), sub = nz(getIntent().getStringExtra("sub"), "");
        final long at = getIntent().getLongExtra("at", System.currentTimeMillis());
        AlarmReceiver.ack(this, at);   // 이미 알람 화면을 보여 줬으니 앱을 나중에 열 때 ‘놓친 알람’으로 또 띄우지 않는다

        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setGravity(Gravity.CENTER); root.setBackgroundColor(Color.parseColor("#0A0D14")); root.setPadding(dp(24), dp(24), dp(24), dp(24));
        TextView ic = new TextView(this); ic.setText("⏰"); ic.setTextSize(88); ic.setGravity(Gravity.CENTER); root.addView(ic);
        TextView t = new TextView(this); t.setText(title); t.setTextColor(Color.WHITE); t.setTextSize(30); t.setTypeface(null, android.graphics.Typeface.BOLD); t.setGravity(Gravity.CENTER); t.setPadding(0, dp(16), 0, dp(6)); root.addView(t);
        if (!sub.isEmpty()) { TextView s = new TextView(this); s.setText(sub); s.setTextColor(Color.parseColor("#9AA3B5")); s.setTextSize(17); s.setGravity(Gravity.CENTER); root.addView(s); }
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER); row.setPadding(0, dp(36), 0, 0);
        Button snooze = new Button(this); snooze.setText("5분 뒤 다시 알림"); snooze.setAllCaps(false); snooze.setTextColor(Color.WHITE); snooze.setBackground(bg(Color.parseColor("#1E2433"), 20));
        Button off = new Button(this); off.setText("끄기"); off.setAllCaps(false); off.setTextColor(Color.BLACK); off.setTextSize(18); off.setBackground(bg(Color.parseColor("#0EA5E9"), 20));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(60), 1f); lp.setMargins(dp(6), 0, dp(6), 0);
        row.addView(snooze, lp); row.addView(off, lp); root.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        off.setOnClickListener(v -> { stopRing(); finish(); });
        snooze.setOnClickListener(v -> { AlarmReceiver.snooze(this, title, sub, 5); stopRing(); finish(); });
        setContentView(root);
    }
    private void stopRing() {
        try { sendBroadcast(new Intent(this, AlarmReceiver.class).setAction(AlarmReceiver.ACT_STOP)); } catch (Exception ignore) {}
        try { ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(8001); } catch (Exception ignore) {}
    }
    private static String nz(String s, String d) { return s == null || s.isEmpty() ? d : s; }
    @Override public void onBackPressed() { /* 실수로 닫지 않도록 끄기·다시 알림 버튼으로만 */ }
}
