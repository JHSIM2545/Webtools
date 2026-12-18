package kr.simtools.suite;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 문자 서버 저장(SmsSync): 문자가 오면 바로 올린다(SMS_RECEIVED — 앱이 꺼져 있어도 안드로이드가 깨워 준다).
 * 부팅·앱 업데이트 뒤에는 작업을 다시 걸고 그동안 놓친 문자를 문자함에서 확인한다.
 * 기능이 꺼져 있거나(활성화 코드 없음) 권한이 없으면 아무것도 하지 않는다.
 */
public class SmsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context ctx, final Intent in) {
        final String act = in == null ? null : in.getAction();
        if (act == null || !SmsSync.active(ctx)) return;
        final Context ac = ctx.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                if (Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(act)) {
                    SmsSync.onRealtime(ac, rows(ac, in));
                    SmsSync.ensureJobs(ac);
                } else {   // BOOT_COMPLETED / MY_PACKAGE_REPLACED
                    SmsSync.ensureJobs(ac);
                    if (!SmsSync.syncNow(ac)) SmsSync.scheduleFlush(ac);
                }
            } catch (Throwable ignore) {
            } finally { pr.finish(); }
        }, "sms-recv").start();
    }

    /** 한 번에 온 PDU 들을 보낸 사람별로 이어 붙여(긴 문자) 한 건씩 */
    private static JSONArray rows(Context c, Intent in) {
        JSONArray out = new JSONArray();
        SmsMessage[] msgs;
        try { msgs = Telephony.Sms.Intents.getMessagesFromIntent(in); } catch (Exception e) { return out; }
        if (msgs == null) return out;
        int subId = in.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", in.getIntExtra("subscription", -1));
        int slot = in.getIntExtra("android.telephony.extra.SLOT_INDEX", in.getIntExtra("slot", in.getIntExtra("simSlot", in.getIntExtra("phone", -1))));
        Map<String, StringBuilder> bodies = new LinkedHashMap<>();
        Map<String, Long> sent = new LinkedHashMap<>();
        for (SmsMessage m : msgs) {
            if (m == null) continue;
            String from = m.getDisplayOriginatingAddress();
            if (from == null) from = m.getOriginatingAddress();
            if (from == null) continue;
            StringBuilder sb = bodies.get(from);
            if (sb == null) { sb = new StringBuilder(); bodies.put(from, sb); sent.put(from, m.getTimestampMillis()); }
            String b = m.getDisplayMessageBody();
            if (b != null) sb.append(b);
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, StringBuilder> e : bodies.entrySet()) {
            try {
                JSONObject r = new JSONObject();
                r.put("kind", "sms"); r.put("source", "realtime");
                r.put("sender", e.getKey());
                r.put("body", e.getValue().toString());
                r.put("received_at", now);
                Long ts = sent.get(e.getKey());
                if (ts != null && ts > 0) r.put("sent_at", ts);
                SmsSync.putLine(c, r, subId, slot);
                out.put(r);
            } catch (Exception ignore) {}
        }
        return out;
    }
}
