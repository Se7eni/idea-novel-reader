import com.github.ideanovel.parser.HtmlTextExtractor;

/**
 * 在线阅读正文提取回归。
 *
 * 覆盖两件真实反馈过的事：
 * 1. 导航菜单 / 「相关小说」推荐名单被当成正文抓进来
 * 2. 一章拆成多页时只抓了第一页
 */
public class HtmlExtractProbe {

    private static int failed;

    public static void main(String[] args) {
        // 1. 站点导航不能混进正文（截图里出现的那几个链接）
        String nav = "<div class=\"nav\">"
                + "<a href=\"/\">速读谷</a>"
                + "<a href=\"/top\">排行榜</a>"
                + "<a href=\"/new\">最新更新</a>"
                + "<a href=\"/his\">阅读记录</a>"
                + "<a href=\"/theme\">网站换肤</a>"
                + "<a href=\"/set\">设置</a>"
                + "</div>"
                + "<div id=\"content\"><p>郑笙拿着菜刀，手起刀落。</p>"
                + "<p>他必须要在诡异找来之前，找到一辆能开的车。</p></div>";
        String t1 = HtmlTextExtractor.toText(nav);
        want(!t1.contains("排行榜"), "导航菜单被过滤（排行榜）", t1);
        want(!t1.contains("网站换肤"), "导航菜单被过滤（换肤）", t1);
        want(t1.contains("郑笙拿着菜刀"), "正文保留", t1);

        // 2. 章节末尾的「相关小说」名单
        String related = "<div><p>班教室坐下。</p><p>他必须要在诡异找来之前，找到一辆车。</p></div>"
                + "<div class=\"related\"><a href=\"/b1\">你的技能很好，现在我也有了</a>"
                + "<a href=\"/b2\">全民恐怖求生：我觉醒加点序列！</a>"
                + "<a href=\"/b3\">我加载了神秘学面板</a>"
                + "<a href=\"/b4\">废土求生从硬抗破伤风开始</a></div>";
        String t2 = HtmlTextExtractor.toText(related);
        want(!t2.contains("全民恐怖求生"), "相关小说列表被过滤", t2);
        want(t2.contains("班教室坐下"), "正文保留（推荐区之前）", t2);

        // 3. 正文里的「设置」不能被误杀
        String body = "<p>他设置了一个陷阱，等着对方踩进来。</p>";
        String t3 = HtmlTextExtractor.toText(body);
        want(t3.contains("设置了一个陷阱"), "正文里的「设置」不误杀", t3);

        // 4. 同章「下一页」
        String page = "<div>正文第一页</div><a href=\"/book/1_2.html\">下一页</a>";
        String next = HtmlTextExtractor.findNextPageUrl(page, "https://www.example.com/book/1_1.html");
        want("https://www.example.com/book/1_2.html".equals(next), "识别同章下一页", String.valueOf(next));

        // 5.「下一章」不是分页
        String chapterLink = "<a href=\"/book/2_1.html\">下一章</a>";
        want(HtmlTextExtractor.findNextPageUrl(chapterLink,
                "https://www.example.com/book/1_1.html") == null, "「下一章」不当分页", "");

        // 6. 跨域不算分页
        String cross = "<a href=\"https://other.com/x.html\">下一页</a>";
        want(HtmlTextExtractor.findNextPageUrl(cross,
                "https://www.example.com/book/1_1.html") == null, "跨域不当分页", "");

        // 7. 正常正文不该被列表过滤误伤
        String normal = "<p>清晨时分，梧桐树下。</p>"
                + "<p>「悬哥你可来了，作业借我抄抄。」</p>"
                + "<p>他推开门的时候，屋里的灯还亮着。</p>";
        String t7 = HtmlTextExtractor.toText(normal);
        want(t7.contains("清晨时分") && t7.contains("悬哥你可来了"), "正常短段落不误删", t7);

        System.out.println(failed == 0 ? "\n全部通过" : "\n失败 " + failed + " 项");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void want(boolean ok, String name, String detail) {
        String d = detail == null ? "" : detail.replace("\n", " / ");
        if (d.length() > 120) {
            d = d.substring(0, 120) + "...";
        }
        System.out.println((ok ? "  [通过] " : "  [失败] ") + name + (ok ? "" : " — 实际: " + d));
        if (!ok) {
            failed++;
        }
    }
}
