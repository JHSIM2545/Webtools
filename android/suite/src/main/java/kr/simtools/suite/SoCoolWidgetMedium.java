package kr.simtools.suite;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.widget.RemoteViews;

/** 쏘쿨 2×2 홈 화면 위젯: 헤더(로봇 머리+쏘쿨) + 음성 대화·글 대화·AI 전화·문자 초안 버튼 */
public class SoCoolWidgetMedium extends AppWidgetProvider {
    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        if (ids == null) return;
        for (int id : ids) {
            RemoteViews rv = new RemoteViews(c.getPackageName(), R.layout.widget_socool_medium);
            SoCoolWidget.bindMedium(c, rv);
            m.updateAppWidget(id, rv);
        }
    }
}
