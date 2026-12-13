package kr.simtools.homebot;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Microsoft Edge "소리내어 읽기" 음성합성 (무료·키 없음, 비공식 서비스).
 * 통신 규격과 Sec-MS-GEC 토큰 계산은 파이썬 edge-tts 7.4.2 (https://github.com/rany2/edge-tts, LGPL-3.0) 의
 * communicate.py · drm.py 를 자바로 옮긴 것이다. 마이크로소프트가 규격을 바꾸면 이 파일을 새 버전에 맞춰야 한다.
 * 안드로이드에 의존하지 않아 PC/CI 에서도 그대로 시험할 수 있다.
 */
public final class EdgeTts {
    private static final String HOST = "speech.platform.bing.com";
    private static final String PATH = "/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=";
    private static final String TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    private static final String CHROME = "143.0.3650.75";
    private static final SecureRandom RND = new SecureRandom();
    private static volatile long skewSeconds = 0;      // 폰 시계가 틀렸을 때의 보정값

    private EdgeTts() { }

    // ───────────── 토큰 ─────────────
    private static final int[] SCHEDULE = {0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA, 0xA622EE8C, 0xD1DD9491, 0xC0DD25A0, 0xF9E70AB6, 0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33, 0xD258B060, 0x72766564};
    private static final int[] STATE = {0xFD9FBEA2, 0x91243CE7, 0xBE499094, 0xCD2E1E0A, 0x6C006F49, 0x04BD35AB, 0xFEB0A7E4, 0x03EFFBD2};
    private static final int[] INITIAL = {0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A, 0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19};
    private static final int[] K = {0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5, 0x3956C25B, 0x59F111F1, 0x923F82A4, 0xAB1C5ED5, 0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE, 0x9BDC06A7, 0xC19BF174, 0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA, 0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7, 0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967, 0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85, 0xA2BFE8A1, 0xA81A664B, 0xC24B8B70, 0xC76C51A3, 0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070, 0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3, 0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208, 0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7, 0xC67178F2};
    private static final int[][] CS = {{0xE82E91B1, 0xB32700D0}, {0x44DE24C6, 0x88DFF51D}, {0x3BEB65BC, 0x29514038}, {0xC89C5933, 0xB328CBDF}, {0x8D1EC211, 0xD405B4D5}, {0x314EF5D5, 0x26E55F3C}, {0xE92491B1, 0x607801C6}, {0xF0A5B9D5, 0x82B2C1FB}, {0x06064CF3, 0xFA51A3DA}, {0xDA79FA60, 0x207CC464}, {0xBED20560, 0x3C3C74F3}, {0x89F9C9F8, 0xD2D14B61}, {0x35FA38C6, 0xBB04A2C1}, {0xCB49E3C6, 0xC5626167}};

    static String secMsGec(long unixSeconds) {
        long t = unixSeconds + 11644473600L;
        t -= t % 300;
        byte[] data = ((t * 10000000L) + TOKEN).getBytes(StandardCharsets.US_ASCII);
        byte[] digest = sha(data);
        StringBuilder sb = new StringBuilder();
        for (int v : cs64(data, digest)) sb.append(String.format("%08X", Integer.reverseBytes(v)));
        sb.append('-');
        for (byte b : digest) sb.append(String.format("%02X", b & 0xFF));
        return sb.toString();
    }

    private static int s0(int x) { return Integer.rotateRight(x, 7) ^ Integer.rotateRight(x, 18) ^ (x >>> 3); }
    private static int s1(int x) { return Integer.rotateRight(x, 17) ^ Integer.rotateRight(x, 19) ^ (x >>> 10); }
    private static int be(byte[] d, int off, int n) { int v = 0; for (int i = 0; i < n; i++) v = (v << 8) | (d[off + i] & 0xFF); return v; }

    private static void expand(int[] w, int from) { for (int i = from; i < 64; i++) w[i] = s1(w[i - 2]) + w[i - 7] + s0(w[i - 15]) + w[i - 16]; }

    private static int[] rounds(int[] st, int[] w, int first, int k14) {
        int a = st[0], b = st[1], c = st[2], d = st[3], e = st[4], f = st[5], g = st[6], h = st[7];
        for (int i = first; i < 64; i++) {
            int k = i == 14 && first == 14 ? k14 : K[i];
            int t1 = h + (Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^ Integer.rotateRight(e, 25)) + (g ^ (e & (f ^ g))) + k + w[i];
            int t2 = (Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^ Integer.rotateRight(a, 22)) + ((a & b) | (c & (a | b)));
            h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
        }
        return new int[]{a, b, c, d, e, f, g, h};
    }

    /** edge-tts v2 의 변형 SHA-256 */
    private static byte[] sha(byte[] data) {
        int[] w = new int[64];
        w[14] = be(data, 0, 3);
        w[15] = be(data, 3, 4);
        for (int i = 16; i < 30; i++) {
            int v = SCHEDULE[i - 16];
            if (i - 2 >= 14) v += i == 16 ? (s1(w[i - 2]) ^ 0x000B92C0) : s1(w[i - 2]);
            if (i - 7 >= 14) v += w[i - 7];
            if (i - 15 >= 14) v += i == 29 ? (s0(w[i - 15]) ^ 0x059C0B80) : s0(w[i - 15]);
            w[i] = v;
        }
        w[30] = s1(w[28]) + w[23] + s0(w[15]) + w[14] + 0xC9DC06A7 - K[14];
        expand(w, 31);
        int[] r = rounds(STATE, w, 14, 0xC9DC06A7);
        int[] state = new int[8];
        for (int i = 0; i < 8; i++) state[i] = INITIAL[i] + r[i];

        int length = 57 + data.length;
        int zeros = Math.floorMod(55 - length, 64);
        byte[] p = new byte[data.length - 7 + 1 + zeros + 8];
        System.arraycopy(data, 7, p, 0, data.length - 7);
        p[data.length - 7] = (byte) 0x80;
        long bits = (long) length * 8;
        for (int i = 0; i < 8; i++) p[p.length - 1 - i] = (byte) (bits >>> (8 * i));
        for (int off = 0; off < p.length; off += 64) {
            int[] x = new int[64];
            for (int i = 0; i < 16; i++) x[i] = be(p, off + i * 4, 4);
            expand(x, 16);
            int[] q = rounds(state, x, 0, 0);
            for (int i = 0; i < 8; i++) state[i] += q[i];
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) out[i] = (byte) (state[i / 4] >>> (24 - 8 * (i % 4)));
        return out;
    }

    private static int le(byte[] d, int off) { int v = 0; for (int i = 3; i >= 0; i--) v = (v << 8) | (off + i < d.length ? d[off + i] & 0xFF : 0); return v; }
    private static int rol(int v) { return Integer.rotateLeft(v, 16); }

    private static int[] cs64(byte[] data, byte[] digest) {
        int keyA = le(digest, 0) | 1, keyB = le(digest, 4) | 1;
        int[] fac = {keyA * 0x82893933, keyB * 0x82893933};
        byte[] src = new byte[data.length + 1];
        System.arraycopy(data, 0, src, 1, data.length);
        int words = (src.length + 3) / 4;
        words += words % 2;
        int[] terms = new int[CS.length + words], offs = new int[CS.length + words];
        for (int i = 0; i < CS.length; i++) { terms[i] = CS[i][0] * fac[i % 2]; offs[i] = CS[i][1]; }
        for (int i = 0; i < words; i++) {
            int word = le(src, i * 4);
            int term = word * (i % 2 == 0 ? keyA : keyB);
            int off = rol(word) * (i % 2 == 0 ? 0xEF0569FB : 0xC31713DB);
            if (i == 0) { term += 0xF2F90B1A * fac[0]; off += 0x0B1A0000; }
            terms[CS.length + i] = term; offs[CS.length + i] = off;
        }
        int swapAcc = 0, swapLast = 0, state = 0, acc = 0;
        for (int i = 0; i < terms.length; i += 2) {
            int x = terms[i], y = terms[i + 1];
            int q = rol(offs[i] + x) * 0x76F50F34;
            swapAcc += rol(q) * 0xC3EFEA97 + q;
            q = rol(offs[i + 1] + y) * 0x1881CE3C;
            swapLast = rol(q) * 0x35BD1EC9 + q;
            swapAcc += swapLast;
            state = state * keyA + x;
            state = rol(state) * 0xCF98B111;
            state = rol(state) * 0x87085B9F;
            state = rol(state) * 0x12CEB96D;
            state = rol(state) * 0x257E1D83;
            acc += state;
            int t = state * keyB + y;
            t = rol(t) * 0xA27416F5;
            t = rol(t) * 0xD38396FF;
            state = rol(rol(t) * 0x7C932B89) * 0xBFA49F69;
            acc += state;
        }
        return new int[]{swapLast ^ state, swapAcc ^ acc};
    }

    // ───────────── 합성 ─────────────
    private static final class Refused extends IOException {
        final long serverTime;
        Refused(String m, long t) { super(m); serverTime = t; }
    }

    /** 글 → MP3(24kHz 48kbps mono). voice 예: ko-KR-SunHiNeural */
    public static byte[] synthesize(String text, String voice) throws IOException {
        return synthesize(text, voice, 0);
    }

    /** ratePct: 말 속도 증감(%) — 예: -5 는 5% 느리게 */
    public static byte[] synthesize(String text, String voice, int ratePct) throws IOException {
        final int rate = Math.max(-50, Math.min(50, ratePct));
        try { return once(text, voice, rate); }
        catch (Refused e) {
            if (e.serverTime <= 0) throw e;
            skewSeconds = e.serverTime - System.currentTimeMillis() / 1000;   // 시계 보정 후 한 번 더
            return once(text, voice, rate);
        }
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RND.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 && c != '\t' && c != '\n' && c != '\r') sb.append(' ');
            else if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') if (c != '\r') b.write(c);
        if (c < 0 && b.size() == 0) throw new IOException("연결이 끊김");
        return b.toString("ISO-8859-1");
    }

    private static void frame(OutputStream out, int opcode, byte[] data) throws IOException {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode);
        if (data.length < 126) f.write(0x80 | data.length);
        else { f.write(0x80 | 126); f.write(data.length >>> 8); f.write(data.length); }
        byte[] mask = new byte[4];
        RND.nextBytes(mask);
        f.write(mask);
        for (int i = 0; i < data.length; i++) f.write(data[i] ^ mask[i % 4]);
        out.write(f.toByteArray());
        out.flush();
    }

    private static byte[] once(String text, String voice, int rate) throws IOException {
        if (!voice.matches("[A-Za-z]{2,3}-[A-Za-z]{2}-[A-Za-z]+")) throw new IOException("잘못된 음성 이름");
        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(HOST, 443), 5000);
        try (SSLSocket s = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, HOST, 443, true)) {
            SSLParameters sp = s.getSSLParameters();
            sp.setEndpointIdentificationAlgorithm("HTTPS");      // 인증서의 호스트 이름 확인
            s.setSSLParameters(sp);
            s.setSoTimeout(8000);
            s.startHandshake();
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream()));

            byte[] key = new byte[16];
            RND.nextBytes(key);
            String major = CHROME.substring(0, CHROME.indexOf('.'));
            String req = "GET " + PATH + TOKEN + "&ConnectionId=" + hex(16)
                    + "&Sec-MS-GEC=" + secMsGec(System.currentTimeMillis() / 1000 + skewSeconds)
                    + "&Sec-MS-GEC-Version=2-" + CHROME + " HTTP/1.1\r\n"
                    + "Host: " + HOST + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(key) + "\r\nSec-WebSocket-Version: 13\r\n"
                    + "Pragma: no-cache\r\nCache-Control: no-cache\r\n"
                    + "Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold\r\n"
                    + "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + major + ".0.0.0 Safari/537.36 Edg/" + major + ".0.0.0\r\n"
                    + "Accept-Language: en-US,en;q=0.9\r\n"
                    + "Cookie: muid=" + hex(16).toUpperCase(Locale.ROOT) + ";\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String status = readLine(in);
            long serverTime = 0;
            String line;
            while (!(line = readLine(in)).isEmpty()) {
                if (line.regionMatches(true, 0, "Date:", 0, 5)) {
                    try { serverTime = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(line.substring(5).trim()).getTime() / 1000; }
                    catch (java.text.ParseException ignore) { }
                }
            }
            if (!status.contains(" 101 ")) throw new Refused("Edge TTS 연결 거부: " + status, status.contains(" 403") ? serverTime : 0);

            SimpleDateFormat df = new SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US);
            df.setTimeZone(TimeZone.getTimeZone("UTC"));
            String now = df.format(new Date());
            frame(out, 1, ("X-Timestamp:" + now + "\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n"
                    + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"},"
                    + "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n").getBytes(StandardCharsets.UTF_8));
            frame(out, 1, ("X-RequestId:" + hex(16) + "\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:" + now + "Z\r\nPath:ssml\r\n\r\n"
                    + "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'><voice name='" + voice + "'>"
                    + "<prosody pitch='+0Hz' rate='" + (rate >= 0 ? "+" : "") + rate + "%' volume='+0%'>" + escape(text) + "</prosody></voice></speak>").getBytes(StandardCharsets.UTF_8));

            ByteArrayOutputStream audio = new ByteArrayOutputStream(), msg = new ByteArrayOutputStream();
            int type = 0;
            while (true) {
                int b0 = in.readUnsignedByte(), b1 = in.readUnsignedByte();
                long len = b1 & 0x7F;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                if (len < 0 || len > 4_000_000 || audio.size() > 8_000_000) throw new IOException("응답이 너무 큼");
                byte[] d = new byte[(int) len];
                in.readFully(d);
                int op = b0 & 0x0F;
                if (op == 8) throw new IOException("음성을 다 받기 전에 연결이 닫힘");
                if (op == 9) { frame(out, 10, d); continue; }
                if (op == 10) continue;
                if (op != 0) { type = op; msg.reset(); }
                msg.write(d);
                if ((b0 & 0x80) == 0) continue;             // 나뉘어 오는 메시지는 끝까지 모은다
                byte[] m = msg.toByteArray();
                if (type == 1) {
                    if (new String(m, StandardCharsets.UTF_8).contains("Path:turn.end")) break;
                } else if (type == 2 && m.length >= 2) {
                    int hl = ((m[0] & 0xFF) << 8) | (m[1] & 0xFF);
                    if (hl + 2 <= m.length && new String(m, 2, hl, StandardCharsets.ISO_8859_1).contains("Path:audio")) audio.write(m, hl + 2, m.length - hl - 2);
                }
            }
            if (audio.size() == 0) throw new IOException("음성 데이터가 없음");
            return audio.toByteArray();
        }
    }
}
