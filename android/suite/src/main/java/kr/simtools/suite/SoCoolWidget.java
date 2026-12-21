package kr.simtools.suite;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/**
 * 쏘쿨(SoCool) 홈 화면 위젯 2×1·2×2 의 공통 도우미.
 * 버튼(영역)마다 MainActivity 를 여는 PendingIntent 를 묶고, 화면(assistant.html)에는 widget_action 으로 알린다.
 * 위젯은 SoCool 단독 앱(assistant flavor 매니페스트)에만 등록된다.
 */
final class SoCoolWidget {
    static final String EXTRA_ACTION = "widget_action";
    static final String ACT_OPEN = "open", ACT_VOICE = "voice", ACT_CHAT = "chat", ACT_CALL = "call", ACT_DRAFT = "draft";

    private SoCoolWidget() {}

    /** 위젯 버튼 → MainActivity(widget_action=<action>). requestCode 는 버튼마다 달리 둔다 */
    static PendingIntent tap(Context c, int requestCode, String action) {
        Intent i = new Intent(c, MainActivity.class);
        i.setAction("kr.simtools.socool.widget." + action);
        i.putExtra(EXTRA_ACTION, action);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, requestCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 2×1: 로봇 머리+쏘쿨(앱 열기) · 음성 · 글 */
    static void bindSmall(Context c, RemoteViews rv) {
        rv.setOnClickPendingIntent(R.id.w_open, tap(c, 2101, ACT_OPEN));
        rv.setOnClickPendingIntent(R.id.w_voice, tap(c, 2102, ACT_VOICE));
        rv.setOnClickPendingIntent(R.id.w_chat, tap(c, 2103, ACT_CHAT));
    }

    /** 2×2: 헤더(앱 열기) · 음성 대화 · 글 대화 · AI 전화 · 문자 초안 */
    static void bindMedium(Context c, RemoteViews rv) {
        rv.setOnClickPendingIntent(R.id.w_open, tap(c, 2201, ACT_OPEN));
        rv.setOnClickPendingIntent(R.id.w_voice, tap(c, 2202, ACT_VOICE));
        rv.setOnClickPendingIntent(R.id.w_chat, tap(c, 2203, ACT_CHAT));
        rv.setOnClickPendingIntent(R.id.w_call, tap(c, 2204, ACT_CALL));
        rv.setOnClickPendingIntent(R.id.w_draft, tap(c, 2205, ACT_DRAFT));
    }
}
