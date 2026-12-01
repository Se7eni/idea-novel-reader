import com.github.ideanovel.parser.HtmlTextExtractor;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 多站点正文提取冒烟：遍历一个目录下的 HTML 样本，逐个输出提取结果，人工看质量。
 *
 * <p>判定只做的最低要求：不能是空、不能整页都是导航。
 * 具体哪段是正文，还是要看输出。
 *
 * <p>用法：{@code java MultiSiteProbe <samples目录>}
 */
public class MultiSiteProbe {

    /** 明显不该出现在正文里的东西 */
    private static final String[] SUSPECTS = {
            "排行榜", "最新更新", "网站换肤", "相关小说", "加入书架", "章节目录",
            "保存书签", "请记住本站", "本书首发", "上一章", "下一章"
    };

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));

        Path dir = Paths.get(args.length > 0 ? args[0] : "samples");
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(p -> p.toString().endsWith(".html")).sorted().collect(Collectors.toList());
        }
        if (files.isEmpty()) {
            System.out.println("no samples in " + dir.toAbsolutePath());
            System.exit(2);
        }

        int bad = 0;
        for (Path f : files) {
            String html = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
            String body = HtmlTextExtractor.extractBody(html);
            String text = HtmlTextExtractor.toText(html);
            String head = text.length() > 70 ? text.substring(0, 70) : text;
            String flat = text.replace("\n", " / ");

            System.out.println("=== " + f.getFileName() + " ===");
            System.out.println("  container: " + (body == null ? "(未识别，用整页)" : firstTag(body)));
            System.out.println("  chars=" + text.length() + "  lines=" + text.split("\n").length);
            System.out.println("  head: " + head);

            String hit = null;
            for (String s : SUSPECTS) {
                if (flat.contains(s)) {
                    hit = s;
                    break;
                }
            }
            System.out.println("  suspect: " + (hit == null ? "无" : "发现「" + hit + "」"));

            // 短样例可能本来就只有几十字，阈值放低，主要看有没有导航残留
            boolean ok = text.length() >= 40 && hit == null;
            System.out.println("  => " + (ok ? "OK" : "CHECK"));
            if (!ok) {
                bad++;
            }
            System.out.println();
        }

        System.out.println(bad == 0 ? "ALL SAMPLES OK" : "NEED REVIEW: " + bad);
        if (bad > 0) {
            System.exit(1);
        }
    }

    private static String firstTag(String html) {
        int end = html.indexOf('>');
        return end > 0 ? html.substring(0, Math.min(end + 1, 60)) : html.substring(0, Math.min(60, html.length()));
    }
}
