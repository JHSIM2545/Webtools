package kr.simtools.suite;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.widget.RemoteViews;

/** 쏘쿨 2×1 홈 화면 위젯: 로봇 머리+쏘쿨(앱 열기) · 음성 버튼 · 글 버튼 */
public class SoCoolWidgetSmall extends AppWidgetProvider {
    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        if (ids == null) return;
        for (int id : ids) {
            RemoteViews rv = new RemoteViews(c.getPackageName(), R.layout.widget_socool_small);
            SoCoolWidget.bindSmall(c, rv);
            m.updateAppWidget(id, rv);
        }
    }
}
