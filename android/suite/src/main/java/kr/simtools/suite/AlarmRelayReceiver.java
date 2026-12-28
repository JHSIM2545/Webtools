package kr.simtools.suite;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 쏘쿨의 '⏰ 알람' 알림이 지워지거나(deleteIntent — 워치에서 지우기·폰에서 스와이프),
 * 알림의 [알람 끄기]·[다시 알림] 버튼을 누를 때 실행된다.
 * 원본 시계 알람의 해제·다시 알림 액션을 대신 보내고, 쏘쿨 알람 알림을 지운다.
 */
public class AlarmRelayReceiver extends BroadcastReceiver {
    static final String ACTION_DISMISS = "kr.simtools.alarmrelay.DISMISS";
    static final String ACTION_SNOOZE = "kr.simtools.alarmrelay.SNOOZE";

    @Override
    public void onReceive(Context ctx, Intent in) {
        try {
            String act = in == null ? null : in.getAction();
            if (ctx == null || act == null) return;
            if (ACTION_DISMISS.equals(act)) {
                AlarmRelay.dismissAlarm(ctx, "receiver_dismiss");
            } else if (ACTION_SNOOZE.equals(act)) {
                AlarmRelay.snoozeAlarm(ctx);
            } else {
                return;
            }
            AlarmRelay.cancelOwn(ctx);   // 쏘쿨 알람 알림도 지운다(selfCanceling 플래그로 오인 방지)
        } catch (Throwable ignore) { /* 알람 해제 실패가 앱 동작에 영향을 주지 않게 */ }
    }
}
