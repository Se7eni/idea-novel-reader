package com.github.ideanovel.source;

import com.github.ideanovel.model.Book;
import com.github.ideanovel.model.Chapter;
import com.github.ideanovel.model.SourceType;
import com.github.ideanovel.parser.HtmlTextExtractor;
import com.github.ideanovel.settings.NovelSettingsState;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网络小说源。
 *
 * 打开一个地址时先判断是目录页还是正文页：
 * - 目录页：解析出章节链接列表，正文按需懒加载
 * - 正文页：整页当一章读
 */
public class RemoteNovelSource implements NovelSource {

    private static final Pattern CHAPTER_TEXT = Pattern.compile(
            "第\\s*[0-9零一二三四五六七八九十百千万两]+\\s*[章节回卷篇集]");

    private static final Pattern META_CHARSET = Pattern.compile(
            "<meta[^>]+charset\\s*=\\s*[\"']?\\s*([A-Za-z0-9\\-_]+)", Pattern.CASE_INSENSITIVE);

    private static final Pattern CONTENT_TYPE_CHARSET = Pattern.compile(
            "charset\\s*=\\s*([A-Za-z0-9\\-_]+)", Pattern.CASE_INSENSITIVE);

    private static HttpClient client;

    /**
     * 宿主注入的代理；null 表示直连。
     *
     * <p>Java 的 HttpClient 不会自动读系统/IDE 的代理设置，
     * 不显式设置的话，被墙的站点（bqquge 这类境外站）会一直握手失败。
     */
    private static volatile java.net.ProxySelector proxySelector;

    /** 由 NovelReaderService 在启动时注入；探针不注入，保持直连 */
    public static void setProxy(java.net.ProxySelector selector) {
        proxySelector = selector;
        synchronized (RemoteNovelSource.class) {
            client = null;   // 让下次请求用新的代理重建连接池
        }
    }

    private static synchronized HttpClient http() {
        if (client == null) {
            HttpClient.Builder builder = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    // 强制 HTTP/1.1：默认走 HTTP/2 时要做 ALPN 协商，
                    // 不少小说站的服务器不支持，直接掐断连接，
                    // 报出来就是「Remote host terminated the handshake」
                    .version(HttpClient.Version.HTTP_1_1);
            if (proxySelector != null) {
                builder.proxy(proxySelector);
            }
            client = builder.build();
        }
        return client;
    }

    @Override
    public Book load(String url) throws Exception {
        String html = fetch(url);
        String title = HtmlTextExtractor.extractTitle(html);

        Book book = new Book(Book.idOf(SourceType.REMOTE, url),
                title.isEmpty() ? url : title, SourceType.REMOTE, url);

        // 详情页顶部常单列「最新章节」，真正的目录在下面的容器里。
        // 只解析目录那块，否则最新几章会和目录重复、排序也乱。
        NovelSettingsState settings = NovelSettingsState.getInstance();
        int limit = settings == null ? 0 : settings.remoteChapterLimit;
        // 老版本默认上限是 50，长书会被截断（速读谷那本 1295 章只解析出 48 章）。
        // 读到历史默认值就按「不限制」处理，避免老用户升级后还是只有几十章。
        if (limit == 50) {
            limit = 0;
        }

        List<Chapter> chapters = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Set<String> visitedPages = new LinkedHashSet<>();
        String current = url;
        // 目录本身也可能分页（速读谷：第 1 页 998 章，p-2.html 还有 296 章），
        // 顺着「下一页」把每页的章节都收进来。visitedPages 防站点把下一页指回第 1 页。
        for (int page = 0; page < 20 && current != null && visitedPages.add(current); page++) {
            String pageHtml = page == 0 ? html : fetch(current);
            String catalog = extractCatalog(pageHtml);
            List<HtmlTextExtractor.Link> links =
                    pickChapterLinks(catalog != null ? catalog : pageHtml, current);
            for (HtmlTextExtractor.Link link : links) {
                // 相对链接要按「当前页」解析，不能一直用第一页的地址
                String abs = HtmlTextExtractor.resolveUrl(current, link.href);
                if (!seen.add(abs)) {
                    continue;
                }
                Chapter c = new Chapter(chapters.size(), link.text, 0, 0);
                c.setUrl(abs);
                chapters.add(c);
                if (limit > 0 && chapters.size() >= limit) {
                    break;
                }
            }
            if (limit > 0 && chapters.size() >= limit) {
                break;
            }
            current = HtmlTextExtractor.findNextPageUrl(pageHtml, current);
        }

        if (chapters.size() >= 3) {
            // 目录页常把「最新章节」置顶，按出现顺序会导致章序错乱，这里按章节号重排
            sortByChapterNumber(chapters);
            book.setChapters(chapters);
            book.setLazyChapters(true);
        } else {
            // 单页正文，没有目录
            String text = HtmlTextExtractor.toText(html);
            book.setContent(text);
            chapters.clear();
            chapters.add(new Chapter(0, book.getTitle(), 0, text.length()));
            book.setChapters(chapters);
            book.setLazyChapters(false);
        }
        return book;
    }

    /**
     * 拉取单个章节的正文。
     *
     * <p>不少站点一章会拆成好几页（页面底部有「下一页」），只抓第一页会缺半章。
     * 这里顺着「下一页」往下抓，最多 6 页：
     * <ul>
     *   <li>用 visited 去重，站点把「下一页」指回第一章也不会死循环</li>
     *   <li>后续页正文为空就停（多半是广告页/错误页）</li>
     * </ul>
     */
    public String loadChapterBody(String url) throws Exception {
        StringBuilder body = new StringBuilder();
        Set<String> visited = new LinkedHashSet<>();
        String current = url;
        for (int page = 0; page < 6 && current != null && visited.add(current); page++) {
            String html = fetch(current);
            String text = HtmlTextExtractor.toText(html);
            if (page > 0) {
                // 一章分多页的站点（bqquge 这类）每页正文前面都重复贴一次
                // 「第 N 章 xxx」，不去掉就会夹在正文中间
                text = stripChapterHeading(text);
            }
            if (text.isBlank() && page > 0) {
                break;
            }
            // 页与页之间留个空行，避免上一页末行和下一页首行被并成一段
            if (page > 0 && body.length() > 0) {
                body.append('\n');
            }
            body.append(text);
            current = HtmlTextExtractor.findNextPageUrl(html, current);
        }
        return body.toString().trim();
    }

    /**
     * 去掉正文开头的章节标题行。
     *
     * <p>只在第 2 页及以后调用：第 1 页的标题是正常内容，后面的都是站点重复贴的。
     * 判定收紧到「以第 N 章/回/节开头且不超过 40 字」，正常正文很少长这样。
     */
    private static String stripChapterHeading(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        int nl = text.indexOf('\n');
        String first = (nl < 0 ? text : text.substring(0, nl)).trim();
        if (first.length() <= 40
                && first.matches("^第\\s*[0-9一二三四五六七八九十百千]+\\s*[章回节].*")) {
            return nl < 0 ? "" : text.substring(nl + 1);
        }
        return text;
    }

    /**
     * 带一次重试的抓取。
     *
     * <p>小说站常见两类偶发故障：TLS 握手阶段直接断连
     * （「Remote host terminated the handshake」）、或者超时。
     * 重试一次通常就过了，只在真失败时多等 300ms。
     */
    private String fetch(String url) throws Exception {
        try {
            return fetchOnce(url);
        } catch (java.io.IOException first) {
            Thread.sleep(300);
            return fetchOnce(url);
        }
    }

    private String fetchOnce(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET()
                .build();

        HttpResponse<byte[]> response = http().send(request, HttpResponse.BodyHandlers.ofByteArray());
        int status = response.statusCode();
        if (status >= 400) {
            throw new java.io.IOException("请求失败，HTTP " + status + "：" + url);
        }
        byte[] body = response.body();
        Charset charset = resolveCharset(response.headers().firstValue("Content-Type").orElse(""), body);
        return new String(body, charset);
    }

    private static Charset resolveCharset(String contentType, byte[] body) {
        Matcher m = CONTENT_TYPE_CHARSET.matcher(contentType);
        if (m.find()) {
            Charset c = tryCharset(m.group(1));
            if (c != null) {
                return c;
            }
        }
        // header 里没有就看 meta
        String head = new String(body, 0, Math.min(body.length, 4096), StandardCharsets.ISO_8859_1);
        Matcher meta = META_CHARSET.matcher(head);
        if (meta.find()) {
            Charset c = tryCharset(meta.group(1));
            if (c != null) {
                return c;
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static Charset tryCharset(String name) {
        try {
            return Charset.forName(name.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 从一堆链接里挑出像章节的那些 */
    /**
     * 按「第 N 章」里的数字重排。
     *
     * <p>目录页常把「最新章节」置顶（速读谷就是第1295章、第1294章排最前），
     * 不排的话章节列表顺序是乱的。
     *
     * <p>判定放宽到「90% 以上能解析出编号」：目录里常夹杂几个「番外」「感言」，
     * 这类没有编号，排到最后即可，不能因为它们就整体放弃排序。
     * 中文数字章节（「第一章」）解析不了，占比过高时仍然不排，免得全挤到末尾。
     */
    private static void sortByChapterNumber(List<Chapter> chapters) {
        if (chapters.size() < 2) {
            return;
        }
        int numbered = 0;
        for (Chapter c : chapters) {
            if (chapterNumberOf(c.getTitle()) > 0) {
                numbered++;
            }
        }
        if (numbered < chapters.size() * 0.9) {
            return;
        }
        chapters.sort(java.util.Comparator.comparingInt(c -> {
            int n = chapterNumberOf(c.getTitle());
            return n > 0 ? n : Integer.MAX_VALUE;   // 番外/感言排最后
        }));
        for (int i = 0; i < chapters.size(); i++) {
            chapters.get(i).setIndex(i);
        }
    }

    private static final Pattern CHAPTER_NO = Pattern.compile("第\\s*(\\d+)\\s*章");

    private static int chapterNumberOf(String title) {
        if (title == null) {
            return -1;
        }
        Matcher m = CHAPTER_NO.matcher(title);
        if (!m.find()) {
            return -1;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 目录容器的常见 id：详情页顶部「最新章节」不在这些容器里 */
    private static final String[] CATALOG_IDS = {
            "list", "dir", "chapterlist", "chapter-list", "catalog", "mulu", "chapters", "booklist"
    };

    /**
     * 找目录容器；找不到或里面没有章节链接就返回 null，调用方退回整页解析。
     *
     * <p>同一 key 可能有多个块（bqquge 是两个 {@code div.dir.clear}），全部合并，
     * 重复章节靠上层 {@code seen} 去重。
     */
    private static String extractCatalog(String html) {
        for (String key : CATALOG_IDS) {
            StringBuilder merged = new StringBuilder();
            for (String section : HtmlTextExtractor.extractAllSections(html, key)) {
                if (CHAPTER_TEXT.matcher(section).find()) {
                    merged.append(section);
                }
            }
            if (merged.length() > 0) {
                return merged.toString();
            }
        }
        return null;
    }

    private static List<HtmlTextExtractor.Link> pickChapterLinks(String html, String baseUrl) {
        List<HtmlTextExtractor.Link> all = HtmlTextExtractor.extractLinks(html);
        List<HtmlTextExtractor.Link> strong = new ArrayList<>();
        List<HtmlTextExtractor.Link> weak = new ArrayList<>();

        for (HtmlTextExtractor.Link link : all) {
            String text = link.text;
            if (text.length() > 40) {
                continue;
            }
            if (CHAPTER_TEXT.matcher(text).find()) {
                strong.add(link);
            } else if (looksLikeChapterUrl(link.href) && containsCjk(text) && text.length() >= 2) {
                weak.add(link);
            }
        }
        return strong.size() >= 3 ? strong : weak;
    }

    /** 章节页 URL 通常带数字 id，比如 /book/123/45678.html */
    private static boolean looksLikeChapterUrl(String href) {
        if (href == null) {
            return false;
        }
        String lower = href.toLowerCase();
        if (lower.contains("javascript") || lower.startsWith("#")) {
            return false;
        }
        int digits = 0;
        for (char c : lower.toCharArray()) {
            if (Character.isDigit(c)) {
                digits++;
            }
        }
        return digits >= 3 && (lower.endsWith(".html") || lower.endsWith(".htm")
                || lower.endsWith("/") || lower.contains("read") || lower.contains("chapter"));
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }
}
