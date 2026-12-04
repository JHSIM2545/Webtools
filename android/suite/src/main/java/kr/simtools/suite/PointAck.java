package kr.simtools.suite;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 만보기 알림의 [받았어요] 버튼: 오늘은 더 알리지 않는다 */
public class PointAck extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { PointStep.done(c); }
}
