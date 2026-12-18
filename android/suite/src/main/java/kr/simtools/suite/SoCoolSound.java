package kr.simtools.suite;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;

/**
 * 쏘쿨 알림음("쏘~ 쿨~!", res/raw/socool_notify.mp3).
 * SIM Brief 알림음(brief_chime)과 구분되는 SoCool(SIM Assistant) 전용 소리. 알림 채널은 한 번 만든 뒤 소리를 바꿀 수 없으므로
 * 쏘쿨 알림음을 쓰는 채널은 새 ID(…_sc2: 2026-12 "쏘쿨 쏘쿨" 두 번 버전)로 만들고, 예전 채널(…_v1, …_sc)은 지운다.
 */
final class SoCoolSound {
    private SoCoolSound() {}

    static final String SOUND_ID = "socool";   // 알람 소리 설정 값(웹 화면 AL_SND / BriefReceiver.play) — 기본 "쏘쿨 쏘쿨"(socool_notify)
    static final String BABY_ID = "socool_baby";   // 고를 수 있는 다른 쏘쿨 알림음: "쏘~쿨!" 아기 목소리(socool_baby)

    static Uri uri(Context c) { return Uri.parse("android.resource://" + c.getPackageName() + "/raw/socool_notify"); }

    static AudioAttributes attrs(int usage) {
        return new AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
    }

    /** 쏘쿨 알림음 채널을 (없으면) 만든다. oldIds 는 소리를 바꿀 수 없어 대체되는 예전 채널 → 지운다 */
    static void channel(Context c, String id, String name, int importance, String desc, String... oldIds) {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            // 소리 파일을 바꿀 때마다 채널 ID 끝 번호를 올린다(…_sc → …_sc2 → …). 그보다 앞선 쏘쿨 채널은 자동으로 지운다
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*_sc)(\\d*)$").matcher(id);
            if (m.matches()) {
                int v = m.group(2).isEmpty() ? 1 : Integer.parseInt(m.group(2));
                for (int k = 1; k < v; k++) { String o = m.group(1) + (k == 1 ? "" : String.valueOf(k)); try { if (nm.getNotificationChannel(o) != null) nm.deleteNotificationChannel(o); } catch (Exception ignore) {} }
            }
            for (String o : oldIds) { try { if (nm.getNotificationChannel(o) != null) nm.deleteNotificationChannel(o); } catch (Exception ignore) {} }
            if (nm.getNotificationChannel(id) != null) return;
            NotificationChannel ch = new NotificationChannel(id, name + " (쏘쿨 알림음)", importance);
            ch.setDescription((desc == null || desc.isEmpty() ? "" : desc + " · ") + "쏘쿨 알림음 \"쏘~ 쿨~!\"으로 알려 줘요");
            ch.setSound(uri(c), attrs(AudioAttributes.USAGE_NOTIFICATION));
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignore) {}
    }
}
