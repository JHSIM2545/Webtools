package kr.simtools.suite;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * 백그라운드 음악: 화면 없는 브라우저(WebView)로 YouTube Music 에서 검색하고, 고른 곡을 그 브라우저에서 튼다.
 *  - 검색: music.youtube.com 페이지 안에서 검색 요청을 보내 곡 목록(제목·가수·곡 ID)을 JSON 으로 받는다
 *  - 재생: music.youtube.com/watch?v=ID 를 열고 재생. 서비스(알림)가 앱을 붙잡아 화면을 꺼도 계속 난다
 * 사용자의 YouTube Music 로그인·결제(Premium)는 건드리지 않는다. 로그인 안 한 상태면 광고가 나올 수 있다.
 */
public class MusicService extends Service {
    private static final String CH = "music_play";
    private static final int ID = 1302;
    static final String ACT_STOP = "kr.simtools.shell.MUSIC_STOP";
    static final String ACT_TOGGLE = "kr.simtools.shell.MUSIC_TOGGLE";

    private static final String DESK_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";
    private static String DEF_UA = "";
    private static WebView WEB;
    private static volatile String lastState = "";
    private static Handler main;
    private static volatile String result = "";       // 검색 결과 JSON / "" = 진행 중 / "ERR:..."
    private static volatile boolean playing = false;
    private static volatile String nowTitle = "", nowSub = "";
    private static volatile String pendingJs = null;   // 페이지가 다 열리면 실행할 스크립트
    private static volatile String pendingUrl = null;
    private static volatile String lastUrl = "";

    private static Handler mh() { if (main == null) main = new Handler(Looper.getMainLooper()); return main; }

    private static void ensure(final Context app) {
        if (WEB != null) return;
        WebView w = new WebView(new MutableContextWrapper(app));
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false); s.setUseWideViewPort(true); s.setLoadWithOverviewMode(true);
        DEF_UA = s.getUserAgentString();
        CookieManager cm = CookieManager.getInstance(); cm.setAcceptCookie(true); cm.setAcceptThirdPartyCookies(w, true);
        w.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String u) {
                lastUrl = u == null ? "" : u;
                final String js = pendingJs;   // 검색이 끝날 때까지 남겨 두고, 페이지가 바뀔 때마다(동의 화면 → 본 화면) 다시 넣는다
                if (js != null) v.evaluateJavascript("if(!window.__simRun){window.__simRun=1;" + js + "}", null);
            }
        });
        w.setWebChromeClient(new WebChromeClient());
        w.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY));
        w.layout(0, 0, 1080, 1920);
        WEB = w;
    }

    /** 검색 시작(결과는 result() 로 받는다) */
    static void search(final Context c, final String q) {
        final Context app = c.getApplicationContext();
        result = "";
        mh().post(new Runnable() { @Override public void run() {
            try {
                ensure(app);
                final String enc = android.net.Uri.encode(q);
                // 페이지가 열리면 그 안에서 YouTube Music 의 검색 요청을 직접 보내 결과를 받는다(화면 구조에 덜 의존)
                pendingJs = "(function(){window.__simRes='';var Q=" + org.json.JSONObject.quote(q) + ";"
                    + "var t0=Date.now();function go(){try{var c=(window.ytcfg&&(ytcfg.data_||{}))||{};var key=c.INNERTUBE_API_KEY,ctx=c.INNERTUBE_CONTEXT;"
                    + "if(!key||!ctx){if(Date.now()-t0<6000)return setTimeout(go,500);key='AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30';ctx={client:{clientName:'WEB_REMIX',clientVersion:'1.20241127.01.00',hl:'ko',gl:'KR'}};}"
                    + "fetch('/youtubei/v1/search?prettyPrint=false&key='+key,{method:'POST',credentials:'include',headers:{'content-type':'application/json'},body:JSON.stringify({context:ctx,query:Q})})"
                    + ".then(function(r){return r.json();}).then(function(j){var out=[],seen={};(function w(o){if(!o||typeof o!=='object')return;"
                    + "var r=o.musicResponsiveListItemRenderer;if(r){try{var id=(r.playlistItemData&&r.playlistItemData.videoId)||(JSON.stringify(r).match(/\"videoId\":\"([\\w-]{11})\"/)||[])[1];"
                    + "var cols=r.flexColumns||[];function tx(i){var x=cols[i]&&cols[i].musicResponsiveListItemFlexColumnRenderer.text;return x&&x.runs?x.runs.map(function(a){return a.text}).join(''):'';}"
                    + "if(id&&!seen[id]){seen[id]=1;out.push({id:id,title:tx(0),sub:tx(1)});}}catch(e){}}"
                    + "for(var k in o)w(o[k]);})(j);var cnt=JSON.stringify(j).split('musicResponsiveListItemRenderer').length-1;if(!out.length){window.__simRes='ERR:empty n='+cnt+' keys='+Object.keys(j||{}).join(',')+' len='+JSON.stringify(j).length+' '+JSON.stringify(j).slice(0,120);return;}var sg=out.filter(function(x){return /^\\s*(노래|Song)/.test(x.sub);});var rest=out.filter(function(x){return !/^\\s*(에피소드|Episode|팟캐스트|Podcast|앨범|Album|아티스트|Artist|플레이리스트|Playlist)/.test(x.sub);});window.__simRes=JSON.stringify((sg.length?sg:(rest.length?rest:out)).slice(0,12));}).catch(function(e){window.__simRes='ERR:'+e;});}catch(e){window.__simRes='ERR:'+e;}}go();})();";
                WEB.getSettings().setUserAgentString(DEF_UA);   // 검색은 기기 기본 UA (이 방식으로 결과가 나왔다)
                WEB.loadUrl("https://music.youtube.com/search?q=" + enc);
            } catch (Throwable e) { result = "ERR:" + e.getMessage(); return; }
            poll(0);
        } });
    }

    private static void poll(final int n) {
        mh().postDelayed(new Runnable() { @Override public void run() {
            final WebView w = WEB; if (w == null) { result = "ERR:web"; return; }
            w.evaluateJavascript("(function(){return window.__simRes||''})()", new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String v) {
                    String s = v == null ? "" : v;
                    if (s.length() >= 2 && s.startsWith("\"")) { try { s = (String) new org.json.JSONTokener(s).nextValue(); } catch (Exception e) { s = ""; } }
                    if (s.length() > 0) { result = s; return; }
                    if (n > 40) {
                        w.evaluateJavascript("(function(){return location.href+' | '+document.title+' | '+(document.body?document.body.innerText.slice(0,60).replace(/\\s+/g,' '):'')})()", new android.webkit.ValueCallback<String>() {
                            @Override public void onReceiveValue(String d) { result = "ERR:timeout " + (d == null ? "" : d) + " [" + lastUrl + "]"; }
                        });
                        return;
                    }
                    poll(n + 1);
                }
            });
        } }, 500);
    }

    static String result() { return result; }
    static boolean isPlaying() { return playing; }

    /** 고른 곡 재생 */
    static void play(final Context c, final String id, final String title, final String sub) {
        final Context app = c.getApplicationContext();
        nowTitle = title; nowSub = sub; playing = true;
        try {
            Intent i = new Intent(app, MusicService.class).putExtra("title", title).putExtra("sub", sub);
            app.startForegroundService(i);
        } catch (Throwable e) { /* 알림을 못 띄워도 재생은 시도 */ }
        mh().post(new Runnable() { @Override public void run() {
            try {
                ensure(app);
                pendingJs = "(function(){var n=0;function p(){var v=document.querySelector('video');if(v){try{v.muted=false;v.volume=1;if(v.paused){var r=v.play();if(r&&r.catch)r.catch(function(){});}}catch(e){}}"
                    + "if(n==3||n==8){var pb=document.querySelector('#play-pause-button,.play-pause-button,ytmusic-player-bar tp-yt-paper-icon-button.play-pause-button');if(pb&&v&&v.paused)pb.click();}"
                    + "var b=document.querySelector('.ytp-ad-skip-button,.ytp-skip-ad-button,.ytp-ad-skip-button-modern');if(b)b.click();if(++n<90)setTimeout(p,1000);}p();})();";
                WEB.getSettings().setUserAgentString(DESK_UA);   // 재생은 '데스크톱 사이트'로 (모바일 웹은 재생을 앱으로 넘기는 경우가 있다)
                WEB.loadUrl("https://music.youtube.com/watch?v=" + android.net.Uri.encode(id));
            } catch (Throwable e) { /* 무시 */ }
        } });
    }

    /** 재생 상태 점검(결과는 다음 호출에서 받는다) */
    static String state() {
        mh().post(new Runnable() { @Override public void run() {
            WebView w = WEB; if (w == null) { lastState = "{\"err\":\"web\"}"; return; }
            w.evaluateJavascript("(function(){var v=document.querySelector('video');return JSON.stringify({u:location.href.slice(0,70),t:(document.title||'').slice(0,40),v:!!v,p:v?v.paused:null,rs:v?v.readyState:null,ct:v?Math.round(v.currentTime):null,m:v?v.muted:null,ad:!!document.querySelector('.ad-showing,.ytp-ad-player-overlay'),b:((document.body&&document.body.innerText)||'').slice(0,60).replace(/\\s+/g,' ')});})()", new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String d) { try { lastState = (String) new org.json.JSONTokener(d).nextValue(); } catch (Exception e) { lastState = d == null ? "" : d; } }
            });
        } });
        return lastState;
    }

    static void toggle() {
        mh().post(new Runnable() { @Override public void run() {
            WebView w = WEB; if (w == null) return;
            w.evaluateJavascript("(function(){var v=document.querySelector('video');if(!v)return 'x';if(v.paused){v.play();return 'play';}v.pause();return 'pause';})()", new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String s) { playing = s != null && s.contains("play"); }
            });
        } });
    }

    static void stopAll(final Context c) {
        playing = false;
        mh().post(new Runnable() { @Override public void run() {
            WebView w = WEB;
            if (w != null) { try { w.loadUrl("about:blank"); } catch (Throwable e) { /* 무시 */ } }
        } });
        try { c.getApplicationContext().stopService(new Intent(c.getApplicationContext(), MusicService.class)); } catch (Throwable e) { /* 무시 */ }
    }

    /* ───── 서비스(알림) ───── */
    private PendingIntent act(String action, int code) {
        return PendingIntent.getService(this, code, new Intent(this, MusicService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void show() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CH) == null) { NotificationChannel c = new NotificationChannel(CH, "음악 재생", NotificationManager.IMPORTANCE_LOW); nm.createNotificationChannel(c); }
            Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
            PendingIntent oi = PendingIntent.getActivity(this, 0, open == null ? new Intent() : open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(nowTitle.isEmpty() ? "음악" : nowTitle).setContentText(nowSub)
                .setContentIntent(oi).setOnlyAlertOnce(true).setShowWhen(false).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setDeleteIntent(act(ACT_STOP, 3))
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "재생/일시정지", act(ACT_TOGGLE, 1)).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "정지", act(ACT_STOP, 3)).build())
                .setStyle(new Notification.MediaStyle().setShowActionsInCompactView(0, 1)).build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK); else startForeground(ID, n);
        } catch (Exception e) { /* 알림을 못 띄워도 재생은 계속 */ }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACT_STOP.equals(a)) { stopAll(this); stopForeground(true); stopSelf(); return START_NOT_STICKY; }
        if (ACT_TOGGLE.equals(a)) { toggle(); show(); return START_NOT_STICKY; }
        if (intent != null) { if (intent.hasExtra("title")) nowTitle = intent.getStringExtra("title"); if (intent.hasExtra("sub")) nowSub = intent.getStringExtra("sub"); }
        show();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
