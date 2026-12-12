package kr.simtools.homebot;

/** CI 점검: 실제 Edge TTS 서버에서 한국어 음성 두 가지를 받아 본다. */
public final class EdgeSmoke {
    public static void main(String[] args) throws Exception {
        for (String v : new String[]{"ko-KR-SunHiNeural", "ko-KR-InJoonNeural"}) {
            byte[] mp3 = EdgeTts.synthesize("안녕하세요. 홈봇 음성 점검입니다. 1 < 2 & 3", v);
            System.out.println("EDGE_OK " + v + " bytes=" + mp3.length);
        }
    }
}
