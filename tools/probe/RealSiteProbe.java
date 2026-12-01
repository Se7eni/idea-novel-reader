import com.github.ideanovel.parser.HtmlTextExtractor;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * 用真实站点（速读谷）的 HTML 跑一遍正文提取，确认：
 * 正文容器能定位、导航/推荐/广告不进正文、分页链接能识别。
 *
 * <p>用法：{@code java RealSiteProbe <html文件> [页面URL]}
 */
public class RealSiteProbe {

    private static int failed;

    public static void main(String[] args) throws Exception {
        // JBR 的控制台默认按系统编码，中文会乱码；这里强制 UTF-8
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));

        String html = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8);
        String url = args.length > 1 ? args[1] : "https://www.sudugu520.com/205/237526.html";

        String body = HtmlTextExtractor.extractBody(html);
        check(body != null, "找到正文容器");
        check(body != null && body.contains("清晨时分"), "容器内有正文");

        String text = HtmlTextExtractor.toText(html);
        check(text.contains("清晨时分，梧桐树下。"), "正文保留");
        check(!text.contains("排行榜"), "无导航「排行榜」");
        check(!text.contains("网站换肤"), "无导航「网站换肤」");
        check(!text.contains("相关小说"), "无推荐区标题");
        check(!text.contains("你的技能很好"), "无推荐书名");
        check(!text.contains("本书首发"), "无站点广告");
        check(!text.contains("玩家重载 > 第1章"), "无面包屑");

        String next = HtmlTextExtractor.findNextPageUrl(html, url);
        check("https://www.sudugu520.com/205/237526-2.html".equals(next), "识别分页 URL（" + next + "）");

        System.out.println("\n--- 正文前 160 字 ---");
        System.out.println(text.length() > 160 ? text.substring(0, 160) : text);
        System.out.println("\n--- 行数 " + text.split("\n").length + "，字数 " + text.length() + " ---");

        System.out.println(failed == 0 ? "\nALL PASS" : "\nFAILED: " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void check(boolean ok, String name) {
        System.out.println((ok ? "  [OK]   " : "  [FAIL] ") + name);
        if (!ok) {
            failed++;
        }
    }
}
