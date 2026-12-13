package kr.simtools.homebot;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Edge TTS 로 만든 MP3 를 받아 재생한다 (화면의 window.SimEdge). 한 번에 한 문장씩, 순서는 화면 쪽에서 맞춘다. */
final class EdgeTtsBridge {
    private final WebView web;
    private final File dir;
    private final ExecutorService net = Executors.newFixedThreadPool(2);   // 다음 문장 미리 받기용으로 2개
    private final Map<String, Future<File>> cache = new LinkedHashMap<>();
    private volatile int gen = 0;          // stop() 이 올리면 진행 중이던 재생 요청은 무효
    private MediaPlayer player;            // UI 스레드에서만 다룬다
    private String playingId;
    private int seq = 0;
    private volatile int lastRate = 0;     // 미리 받기(prefetch)도 마지막으로 말한 속도로

    EdgeTtsBridge(Context c, WebView w) {
        web = w;
        dir = new File(c.getCacheDir(), "edgetts");
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
    }

    private void emit(String id, String ev, String msg) {
        final String js = "window.__edge&&window.__edge(" + JSONObject.quote(id) + "," + JSONObject.quote(ev) + "," + JSONObject.quote(msg == null ? "" : msg) + ")";
        web.post(() -> web.evaluateJavascript(js, null));
    }

    private Future<File> fetch(final String text, final String voice, final int rate) {
        final String key = voice + "|" + rate + "|" + text;
        synchronized (cache) {
            Future<File> f = cache.get(key);
            if (f != null) return f;
            final File out = new File(dir, "t" + (++seq) + ".mp3");
            f = net.submit(() -> {
                try {
                    byte[] mp3 = EdgeTts.synthesize(text, voice, rate);
                    try (FileOutputStream os = new FileOutputStream(out)) { os.write(mp3); }
                    return out;
                } catch (Exception e) {
                    synchronized (cache) { cache.remove(key); }     // 실패한 것은 다음에 다시 시도
                    throw e;
                }
            });
            cache.put(key, f);
            while (cache.size() > 40) {
                String first = cache.keySet().iterator().next();
                Future<File> gone = cache.remove(first);
                try { if (gone.isDone()) gone.get().delete(); } catch (Exception ignore) { }
            }
            return f;
        }
    }

    @JavascriptInterface
    public void prefetch(String text, String voice) {
        try { fetch(text, voice, lastRate); } catch (Exception ignore) { }
    }

    @JavascriptInterface
    public void speak(final String text, final String voice, final String id) {
        speakAt(text, voice, id, 0);
    }

    @JavascriptInterface
    public void speak(final String text, final String voice, final String id, final int ratePct) {
        speakAt(text, voice, id, ratePct);
    }

    private void speakAt(final String text, final String voice, final String id, final int ratePct) {
        lastRate = ratePct;
        final int my = gen;
        final Future<File> f;
        try { f = fetch(text, voice, ratePct); } catch (Exception e) { emit(id, "error", "종료 중"); return; }
        new Thread(() -> {
            try {
                File mp3 = f.get();
                web.post(() -> { if (my == gen) play(mp3, id); });
            } catch (Exception e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                if (my == gen) emit(id, "error", c.getMessage());
            }
        }).start();
    }

    private void play(File mp3, final String id) {
        release();
        try {
            final MediaPlayer p = new MediaPlayer();
            player = p;
            playingId = id;
            p.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            p.setDataSource(mp3.getAbsolutePath());
            p.setOnCompletionListener(x -> { if (p == player) { release(); emit(id, "done", ""); } });
            p.setOnErrorListener((x, what, extra) -> { if (p == player) { release(); emit(id, "error", "재생 오류 " + what); } return true; });
            p.setOnPreparedListener(x -> { if (p == player) { p.start(); emit(id, "start", ""); } });
            p.prepareAsync();
        } catch (Exception e) {
            release();
            emit(id, "error", e.getMessage());
        }
    }

    private void release() {
        if (player != null) {
            try { player.release(); } catch (Exception ignore) { }
            player = null;
            playingId = null;
        }
    }

    @JavascriptInterface
    public void stop() {
        gen++;
        web.post(this::release);
    }

    void destroy() {
        gen++;
        release();
        net.shutdownNow();
    }
}
