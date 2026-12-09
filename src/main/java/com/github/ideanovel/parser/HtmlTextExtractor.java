package com.github.ideanovel.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 HTML 处理：不引第三方依赖，用正则把网页正文抠出来。
 * 目标是够用，不是做一个完整的浏览器引擎。
 */
public final class HtmlTextExtractor {

    /** 目录页里常见的干扰文案，直接丢掉 */
    private static final String[] NOISE = {
            "上一章", "下一章", "返回目录", "目录", "加入书签", "推荐票", "手机阅读",
            "本章未完", "点击阅读", "小说", "首页", "书架", "登录", "注册", "举报",
            "版权", "Copyright", "copyright", "请记住", "最新网址",
            // 站点导航 / 推荐区：真实站点上抓进来过，整行匹配才丢，避免误杀正文里的词
            "菜单", "收起", "排行榜", "最新更新", "阅读记录", "网站换肤", "设置",
            "相关小说", "推荐阅读", "猜你喜欢", "热门推荐", "全部", "更多",
            "上一页", "下一页", "章节目录", "返回书页", "章节列表",
            "分类", "排行", "榜单", "完本", "全本", "字体", "夜间模式"
    };

    /** 「下一页」的几种写法（比较前会去掉空白，这里都写紧凑形式） */
    private static final String[] NEXT_PAGE_TEXTS = {
            "下一页", "下页", "下一頁", "下—页",
            "下一页>", "下一页>>", "下一页»", "下页>", "下一頁»"
    };

    /** 正文容器常见的 id/class 关键字，按具体程度排序 */
    private static final String[] CONTENT_KEYS = {
            "chaptercontent", "chapter-content", "read-content", "readcontent",
            "booktext", "novelcontent", "htmlcontent",
            "con", "content", "article", "txt", "text", "read"
    };

    /**
     * 有的站点把正文 Base64 塞进 JS 里：{@code document.writeln(qsbs.bb('PHA+...'))}。
     *
     * <p>必须<b>整个 script 一起替换</b>：只替换 {@code qsbs.bb(...)} 的话，解码出来的
     * {@code <p>} 还是留在 script 里，紧接着删 script 会把正文一起删掉（biqugen 踩过）。
     */
    private static final Pattern JS_B64 = Pattern.compile(
            "(?is)<script[^>]*>[^<]*?qsbs\\.bb\\(\\s*['\"]([A-Za-z0-9+/=]+)['\"]\\s*\\)[^<]*?</script>");

    /** 容器标签起始，捕获标签名和 id/class 值 */
    private static final Pattern CONTAINER_START = Pattern.compile(
            "<(div|section|article|td)[^>]*\\b(?:id|class)\\s*=\\s*[\"']([^\"']*)[\"'][^>]*>",
            Pattern.CASE_INSENSITIVE);

    /** 没有 id/class 的 {@code <article>}：现代站点常用，直接当正文容器 */
    private static final Pattern ARTICLE_TAG = Pattern.compile(
            "(?is)<article[^>]*>[\\s\\S]*?</article>");

    /** 站点广告语：出现在正文里也要删掉 */
    private static final String[] SPAM_MARKERS = {
            "本书首发", "无错章节", "无乱序章节", "请记住本站", "本站域名",
            "谷内无错", "可以速读", "手机版阅读", "全文阅读尽在", "更新最快",
            // 章节分页提示：各站文案不一（「本章未完」「这章没有结束」），
            // 都用「请点击下一页」这个共同尾巴兜住
            "请点击下一页", "本章未完", "这章没有结束", "点击下一页继续"
    };

    private static final Pattern LINK_PATTERN = Pattern.compile(
            "<a\\s+[^>]*href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>([\\s\\S]*?)</a>",
            Pattern.CASE_INSENSITIVE);

    private HtmlTextExtractor() {
    }

    public static class Link {
        public final String href;
        public final String text;

        public Link(String href, String text) {
            this.href = href;
            this.text = text;
        }
    }

    /** 抽取网页标题 */
    public static String extractTitle(String html) {
        if (html == null) {
            return "";
        }
        Matcher m = Pattern.compile("<title[^>]*>([\\s\\S]*?)</title>", Pattern.CASE_INSENSITIVE).matcher(html);
        if (m.find()) {
            String t = unescape(m.group(1)).trim();
            if (!t.isEmpty()) {
                // 很多站点标题带"_某某小说网"，去掉尾巴
                int cut = t.lastIndexOf('_');
                if (cut > 3) {
                    t = t.substring(0, cut).trim();
                }
                return t;
            }
        }
        Matcher h1 = Pattern.compile("<h1[^>]*>([\\s\\S]*?)</h1>", Pattern.CASE_INSENSITIVE).matcher(html);
        if (h1.find()) {
            return stripTags(h1.group(1)).trim();
        }
        return "";
    }

    /** 网页正文转纯文本 */
    public static String toText(String html) {
        if (html == null || html.isEmpty()) {
            return "";
        }
        // 优先只取正文容器：导航、面包屑、「相关小说」都在容器外，
        // 比「整页收进来再过滤」干净得多（速读谷这类站点正文在 <div class="con">）
        String scoped = extractBody(html);
        String s = scoped == null ? html : scoped;
        // 先把 JS 里 Base64 编码的正文还原回来，否则下面删 script 会连正文一起删
        s = inlineJsBase64(s);
        s = s.replaceAll("(?is)<script[\\s\\S]*?</script>", " ");
        s = s.replaceAll("(?is)<style[\\s\\S]*?</style>", " ");
        s = s.replaceAll("(?is)<!--[\\s\\S]*?-->", " ");
        s = s.replaceAll("(?i)<br\\s*/?>", "\n");
        // a 也算块级：导航和「相关小说」都是一串 <a>，不换行会连成一整行，
        // 既匹配不到噪音词，也识别不出「连续短行列表」
        s = s.replaceAll("(?i)</?(p|div|tr|li|h[1-6]|blockquote|a|dd|dt)[^>]*>", "\n");
        s = s.replaceAll("(?s)<[^>]+>", "");
        s = unescape(s);

        List<String> lines = new ArrayList<>();
        for (String raw : s.split("\n", -1)) {
            String line = raw.replace('\u00A0', ' ')
                    .replaceAll("^[ \t]+", "")
                    .replaceAll("[ \t]+$", "")
                    .trim();
            if (line.isEmpty() || isNoise(line) || isSpam(line)) {
                continue;
            }
            lines.add(line);
        }
        // 连续短行块（导航菜单 / 「相关小说」名单）整段丢掉：
        // 正文段落通常带逗号句号，连续三行都不带标点又很短，基本就是列表
        dropListBlocks(lines);

        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    /**
     * 找正文容器（按 id/class）。
     *
     * <p>找不到时返回 null，调用方退回「整页 + 行级过滤」。
     * 用「同名标签计数」找闭合位置，不吃嵌套结构。
     */
    public static String extractBody(String html) {
        if (html == null || html.isEmpty()) {
            return null;
        }
        Matcher m = CONTAINER_START.matcher(html);
        while (m.find()) {
            String attr = m.group(2);
            if (attr == null || attr.isEmpty() || !isContentAttr(attr)) {
                continue;
            }
            int end = findMatchingClose(html, m.end(), m.group(1));
            if (end > m.end()) {
                return html.substring(m.start(), end);
            }
        }
        // 很多现代站点直接写成 <article>，没有 id/class，这时整块就是正文
        Matcher art = ARTICLE_TAG.matcher(html);
        if (art.find()) {
            return art.group();
        }
        return null;
    }

    /**
     * 按 id 或 class 收集所有匹配的区块（div/ul/ol/section/dl）。
     *
     * <p>目录不一定叫 div，也不一定只有一个：bqquge 的目录是
     * 两个 {@code <div class="dir clear">} —— 前一个是「最新章节」卡片（24 章），
     * 后一个才是完整目录（1735 章）。合并后交给章节去重和排序处理。
     *
     * <p>key 按词边界匹配，避免 class="listing" 命中 "list"。
     */
    public static java.util.List<String> extractAllSections(String html, String key) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (html == null || key == null || key.isEmpty()) {
            return out;
        }
        Pattern p = Pattern.compile(
                "<(div|ul|ol|section|dl)[^>]*?\\b(?:id|class)\\s*=\\s*[\"']([^\"']*)[\"'][^>]*>",
                Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(html);
        while (m.find()) {
            if (!containsToken(m.group(2), key)) {
                continue;
            }
            int end = findMatchingClose(html, m.end(), m.group(1));
            if (end > m.end()) {
                out.add(html.substring(m.start(), end));
            }
        }
        return out;
    }

    /** class 是空格分隔的多个词，按整词比对而不是 contains */
    private static boolean containsToken(String attr, String key) {
        for (String token : attr.split("\\s+")) {
            if (token.equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按 id 截取一个 div 片段（含标签本身），找不到返回 null。
     *
     * <p>书籍详情页常把「最新章节」放在顶部、真正的目录放在 &lt;div id="list"&gt; 里。
     * 只取目录这块，才不会把置顶的最新几章混进来（它们会和目录重复、顺序也乱）。
     */
    public static String extractById(String html, String id) {
        if (html == null || id == null || id.isEmpty()) {
            return null;
        }
        Pattern p = Pattern.compile(
                "<div[^>]*\\bid\\s*=\\s*[\"']" + Pattern.quote(id) + "[\"'][^>]*>",
                Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(html);
        while (m.find()) {
            int end = findMatchingClose(html, m.end(), "div");
            if (end > m.end()) {
                return html.substring(m.start(), end);
            }
        }
        return null;
    }

    /** 从 openEnd 起按同名标签计数，返回匹配闭合标签的结束位置；找不到返回 -1 */
    private static int findMatchingClose(String html, int openEnd, String tag) {
        Pattern p = Pattern.compile("(?is)<(/?)" + Pattern.quote(tag) + "\\b[^>]*>");
        Matcher m = p.matcher(html);
        m.region(openEnd, html.length());
        int depth = 1;
        while (m.find()) {
            if (m.group(1).isEmpty()) {
                depth++;
            } else {
                depth--;
                if (depth == 0) {
                    return m.end();
                }
            }
        }
        return -1;
    }

    /**
     * 这个 id/class 是不是正文容器。
     *
     * <p>按空白/下划线/中划线分词后<b>整词</b>匹配，避免 {@code class="container"}
     * 被 "con" 误命中（速读谷的推荐区就叫 container）。
     */
    private static boolean isContentAttr(String attr) {
        String lower = attr.toLowerCase();
        if (lower.contains("container") || lower.contains("header") || lower.contains("footer")
                || lower.contains("nav") || lower.contains("menu") || lower.contains("list")
                || lower.contains("related") || lower.contains("recommend")
                || lower.contains("btn") || lower.contains("button")) {
            return false;
        }
        for (String token : lower.split("[\\s_\\-]+")) {
            for (String key : CONTENT_KEYS) {
                if (token.equals(key)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 站点广告语，出现在正文里也要删 */
    private static boolean isSpam(String line) {
        for (String marker : SPAM_MARKERS) {
            if (line.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** 把「script 里 Base64 编码的正文」整段替换成解码后的 HTML */
    private static String inlineJsBase64(String html) {
        Matcher m = JS_B64.matcher(html);
        if (!m.find()) {
            return html;
        }
        StringBuilder sb = new StringBuilder();
        do {
            m.appendReplacement(sb, Matcher.quoteReplacement(decodeBase64(m.group(1))));
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static String decodeBase64(String s) {
        try {
            return new String(java.util.Base64.getDecoder().decode(s),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 丢掉「连续 3 行以上的短行列表」。
     *
     * <p>真实站点上，导航菜单（排行榜/最新更新/阅读记录…）和章节末尾的
     * 「相关小说」都是这种形态：每行十来字、不带逗号句号。正文段落很少这样。
     */
    private static void dropListBlocks(List<String> lines) {
        int i = 0;
        while (i < lines.size()) {
            if (!isShortLine(lines.get(i))) {
                i++;
                continue;
            }
            int j = i;
            while (j < lines.size() && isShortLine(lines.get(j))) {
                j++;
            }
            if (j - i >= 3) {
                lines.subList(i, j).clear();
            } else {
                i = j;
            }
        }
    }

    /**
     * 列表项特征：短，且<b>不带句号</b>。
     *
     * <p>判据用「句号」而不是「任何标点」，是因为书名里本来就可能有逗号或感叹号
     * （「全民恐怖求生：我觉醒加点序列！」），但正文句子几乎总以句号收尾，
     * 而书名/导航项基本不会。
     */
    private static boolean isShortLine(String line) {
        if (line.length() >= 18) {
            return false;
        }
        return line.indexOf('。') < 0;
    }

    /**
     * 找「同一章的下一页」。
     *
     * <p>要点：
     * <ul>
     *   <li>只认「下一页/下页」这类文案，不认「下一章」——后者由目录控制</li>
     *   <li>必须同域名，避免被广告链接带跑</li>
     *   <li>调用方要限制最大页数并去重，防止站点把「下一页」指向第一章形成死循环</li>
     * </ul>
     */
    public static String findNextPageUrl(String html, String baseUrl) {
        if (html == null || baseUrl == null) {
            return null;
        }
        String baseHost = hostOf(baseUrl);
        for (Link link : extractLinks(html)) {
            // 去掉所有空白再比：「下一页 >」「下一页&nbsp;»」这类写法很常见
            String text = link.text.trim().replaceAll("\\s+", "");
            if (text.contains("章")) {
                continue;   // 「下一章」不是分页
            }
            boolean matched = false;
            for (String candidate : NEXT_PAGE_TEXTS) {
                if (text.equals(candidate)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                continue;
            }
            String abs = resolveUrl(baseUrl, link.href);
            if (abs == null || abs.equals(baseUrl)) {
                continue;
            }
            String host = hostOf(abs);
            if (host.isEmpty() || !host.equals(baseHost)) {
                continue;   // 跨域，不是同一章的分页
            }
            return abs;
        }
        return null;
    }

    private static String hostOf(String url) {
        try {
            String h = java.net.URI.create(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /** 抽取所有链接 */
    public static List<Link> extractLinks(String html) {
        List<Link> links = new ArrayList<>();
        if (html == null) {
            return links;
        }
        Matcher m = LINK_PATTERN.matcher(html);
        while (m.find()) {
            String href = m.group(1).trim();
            String text = unescape(stripTags(m.group(2))).trim();
            if (href.isEmpty() || text.isEmpty()) {
                continue;
            }
            if (href.startsWith("#") || href.startsWith("javascript:")) {
                continue;
            }
            links.add(new Link(href, text));
        }
        return links;
    }

    /** 把相对地址补全成绝对地址 */
    public static String resolveUrl(String base, String relative) {
        if (relative == null) {
            return null;
        }
        if (relative.startsWith("http://") || relative.startsWith("https://")) {
            return relative;
        }
        try {
            java.net.URI baseUri = java.net.URI.create(base);
            if (relative.startsWith("//")) {
                return baseUri.getScheme() + ":" + relative;
            }
            if (relative.startsWith("/")) {
                return baseUri.getScheme() + "://" + baseUri.getHost() + relative;
            }
            String path = baseUri.getPath();
            String dir = path.contains("/") ? path.substring(0, path.lastIndexOf('/') + 1) : "/";
            return baseUri.getScheme() + "://" + baseUri.getHost() + dir + relative;
        } catch (Exception e) {
            return relative;
        }
    }

    private static boolean isNoise(String line) {
        if (line.length() < 4 && !isCjk(line)) {
            return true;
        }
        String t = line.trim();
        for (String n : NOISE) {
            if (t.equals(n)) {
                return true;
            }
            // 导航项常带箭头/括号后缀：「排行榜 >」「全部 »
            // 用 startsWith 而不是 contains，避免把正文里的「他设置了一个陷阱」误杀
            if (t.length() <= n.length() + 3 && t.startsWith(n)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private static String stripTags(String s) {
        return s.replaceAll("(?s)<[^>]+>", "").trim();
    }

    private static String unescape(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&ldquo;", "\u201C")
                .replace("&rdquo;", "\u201D")
                .replace("&mdash;", "\u2014")
                .replace("&hellip;", "\u2026");
    }
}
