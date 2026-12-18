package kr.simtools.suite;

import android.app.Activity;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 쏘쿨 음성 대화용 Edge TTS(무료) 창구 "SimEdge". 마이크로소프트 서버가 데이터센터 IP 의 서버 중계를 막아도
 *  폰 자신의 인터넷으로는 받을 수 있어, 화면이 문장별로 요청하면 mp3 를 받아 base64 로 돌려준다(재생은 화면이 한다). */
final class EdgeExtra {
    private EdgeExtra() {}

    static void attach(Activity a, WebView w) { w.addJavascriptInterface(new Bridge(w), "SimEdge"); }

    private static final class Bridge {
        private final WebView w;
        private final ExecutorService net = Executors.newFixedThreadPool(2);   // 다음 문장 미리 받기용으로 2개
        Bridge(WebView w) { this.w = w; }

        /** 결과는 window.__edgeMp3(id, base64 또는 null, 오류문) 로 돌려준다. voice 예: ko-KR-SunHiNeural, ratePct: -50~+50 */
        @JavascriptInterface
        public void fetch(final String id, final String text, final String voice, final int ratePct) {
            net.submit(new Runnable() {
                @Override public void run() {
                    String b64 = null, err = "";
                    try {
                        byte[] mp3 = EdgeTts.synthesize(text, voice, ratePct);
                        b64 = Base64.encodeToString(mp3, Base64.NO_WRAP);
                    } catch (Throwable e) { err = String.valueOf(e.getMessage()); }
                    final String js = "window.__edgeMp3&&window.__edgeMp3(" + JSONObject.quote(id) + "," + (b64 == null ? "null" : JSONObject.quote(b64)) + "," + JSONObject.quote(err) + ")";
                    w.post(new Runnable() { @Override public void run() { try { w.evaluateJavascript(js, null); } catch (Throwable ignore) { } } });
                }
            });
        }
    }
}
