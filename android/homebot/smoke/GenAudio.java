import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import kr.simtools.homebot.EdgeTts;

/** 고정 멘트 mp3 만들기. 이미 있는 파일은 덮어쓰지 않는다(손으로 바꾼 mp3 보존). */
public final class GenAudio {
    public static void main(String[] args) throws Exception {
        File dir = new File(args[1]);
        dir.mkdirs();
        String[][] voices = {{"ko-KR-SunHiNeural", "선희가"}, {"ko-KR-InJoonNeural", "인준이"}};
        for (String line : Files.readAllLines(new File(args[0]).toPath(), StandardCharsets.UTF_8)) {
            String[] p = line.split("\t");
            if (p.length != 2) continue;
            for (String[] v : voices) {
                File out = new File(dir, v[0] + "_" + p[0] + ".mp3");
                if (out.exists()) continue;
                Files.write(out.toPath(), EdgeTts.synthesize(p[1].replace("{edge}", v[1]), v[0]));
                System.out.println("GEN " + out.getName() + " " + out.length());
            }
        }
        TreeSet<String> names = new TreeSet<>();
        for (File f : dir.listFiles()) if (f.getName().endsWith(".mp3")) names.add(f.getName());
        List<String> rows = new ArrayList<>();
        for (String n : names) rows.add("    \"" + n.substring(0, n.length() - 4) + "\": \"" + n + "\"");
        File man = new File(dir, "manifest.json");
        int ver = 1;
        if (man.exists()) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"ver\":\\s*(\\d+)").matcher(new String(Files.readAllBytes(man.toPath()), StandardCharsets.UTF_8));
            if (m.find()) ver = Integer.parseInt(m.group(1));
        }
        Files.write(man.toPath(), ("{\n  \"ver\": " + ver + ",\n  \"files\": {\n" + String.join(",\n", rows) + "\n  }\n}\n").getBytes(StandardCharsets.UTF_8));
        System.out.println("MANIFEST " + rows.size());
    }
}
