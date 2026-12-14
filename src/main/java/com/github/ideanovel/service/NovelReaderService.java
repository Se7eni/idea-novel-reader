package com.github.ideanovel.service;

import com.github.ideanovel.model.Book;
import com.github.ideanovel.model.Chapter;
import com.github.ideanovel.model.ReadingProgress;
import com.github.ideanovel.model.SourceType;
import com.github.ideanovel.parser.ChapterParser;
import com.github.ideanovel.settings.NovelSettingsState;
import com.github.ideanovel.source.LocalFileSource;
import com.github.ideanovel.source.RemoteNovelSource;
import com.intellij.notification.NotificationGroup;
import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 应用级阅读服务：管当前书、当前章节、异步加载和进度读写。
 * UI 通过监听器被动更新，不反向依赖界面。
 */
public final class NovelReaderService {

    private static final Logger LOG = Logger.getInstance(NovelReaderService.class);
    private static final String GROUP_ID = "Idea Novel Reader";

    static {
        RemoteNovelSource.setProxy(resolveProxy());
    }

    /**
     * 取一个可用的 HTTP 代理：优先 IDEA 的 HTTP Proxy 设置，其次环境变量。
     *
     * <p>大陆网络直连不了 bqquge 这类境外站，而 Java 的 HttpClient 不会自动读
     * 系统/IDE 的代理，不显式设置就一直「Remote host terminated the handshake」。
     * 都没有配就返回 null（直连，国内站够用）。
     */
    private static java.net.ProxySelector resolveProxy() {
        try {
            com.intellij.util.net.HttpConfigurable cfg =
                    com.intellij.util.net.HttpConfigurable.getInstance();
            if (cfg != null && cfg.USE_HTTP_PROXY
                    && cfg.PROXY_HOST != null && !cfg.PROXY_HOST.isBlank()) {
                int port = cfg.PROXY_PORT > 0 ? cfg.PROXY_PORT : 80;
                LOG.info("使用 IDEA 代理: " + cfg.PROXY_HOST + ":" + port);
                return java.net.ProxySelector.of(
                        new java.net.InetSocketAddress(cfg.PROXY_HOST, port));
            }
        } catch (Throwable ignored) {
            // 探针环境里没有 HttpConfigurable
        }
        java.net.ProxySelector system = readWindowsSystemProxy();
        if (system != null) {
            return system;
        }
        for (String key : new String[]{"https_proxy", "HTTPS_PROXY", "http_proxy", "HTTP_PROXY"}) {
            java.net.ProxySelector selector = parseProxyEnv(System.getenv(key));
            if (selector != null) {
                LOG.info("使用环境变量代理: " + key);
                return selector;
            }
        }
        return null;
    }

    /**
     * 读 Windows 系统代理（Clash 这类工具勾「系统代理」就是写这两个键）。
     *
     * <p>IDEA 的 HttpConfigurable 只在用户手工配过时才非空；只开系统代理的话
     * 那条路径拿不到，而 Java 的 HttpClient 又完全不看注册表。
     *
     * <p>用 JNA（IDEA 自带，原生库在 lib/jna/amd64）；平台自己的 WinRegistry
     * 在 262 已经移除，不能用 {@code reg.exe}（部分企业策略会禁止起子进程）。
     */
    private static java.net.ProxySelector readWindowsSystemProxy() {
        try {
            String path = "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
            int enabled = com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(
                    com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, path, "ProxyEnable");
            if (enabled == 0) {
                return null;
            }
            String server = com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(
                    com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, path, "ProxyServer");
            if (server == null || server.isBlank()) {
                return null;
            }
            java.net.ProxySelector selector = parseProxyEnv(server);
            if (selector != null) {
                LOG.info("使用 Windows 系统代理: " + server);
            }
            return selector;
        } catch (Throwable ignored) {
            // 键不存在 / 非 Windows
            return null;
        }
    }

    private static java.net.ProxySelector parseProxyEnv(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        // 系统代理可能写成 "http=127.0.0.1:7897;https=127.0.0.1:7897"
        if (value.contains("=")) {
            String picked = null;
            for (String part : value.split(";")) {
                String p = part.trim();
                if (p.startsWith("http=")) {
                    picked = p.substring(5);
                    break;
                }
                if (picked == null && p.startsWith("https=")) {
                    picked = p.substring(6);
                }
            }
            if (picked == null) {
                return null;
            }
            value = picked;
        }
        try {
            java.net.URI uri = java.net.URI.create(value.contains("://") ? value : "http://" + value);
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            return java.net.ProxySelector.of(new java.net.InetSocketAddress(host, port));
        } catch (Exception e) {
            return null;
        }
    }

    /** 字号可调范围 */
    public static final int MIN_FONT_SIZE = 9;
    public static final int MAX_FONT_SIZE = 48;

    /** UI 监听回调，全部在 EDT 触发 */
    public interface NovelListener {
        default void bookChanged(Book book) {
        }

        default void chapterChanged(int index, String text) {
        }

        default void loading(String tip) {
        }

        default void settingsChanged() {
        }

        /** 状态栏上的临时提示，比如调字号时回显当前值 */
        default void tip(String text) {
        }
    }

    private final List<NovelListener> listeners = new CopyOnWriteArrayList<>();

    private volatile Book currentBook;
    private volatile int chapterIndex;
    private volatile boolean loadingChapter;

    /** 正在后台预取的章节索引，避免同一章重复请求 */
    private final Set<Integer> prefetching = ConcurrentHashMap.newKeySet();

    private NovelReaderService() {
    }

    public static NovelReaderService getInstance() {
        return ApplicationManager.getApplication().getService(NovelReaderService.class);
    }

    public void addListener(NovelListener listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(NovelListener listener) {
        listeners.remove(listener);
    }

    public Book getBook() {
        return currentBook;
    }

    public int getChapterIndex() {
        return chapterIndex;
    }

    public boolean isLoadingChapter() {
        return loadingChapter;
    }

    /** 当前章节正文 */
    public String currentText() {
        Book book = currentBook;
        if (book == null) {
            return "";
        }
        return book.chapterText(chapterIndex);
    }

    /**
     * 带章节名的正文。
     *
     * <p>给代码弹窗这类「按段读」的地方用：章节页本身没有标题，
     * 不拼上去读者就不知道跳到哪一章了。
     * 字数统计、源码伪装仍用 {@link #currentText()}，避免把标题算进去。
     */
    public String currentTextWithTitle() {
        Book book = currentBook;
        if (book == null) {
            return "";
        }
        Chapter c = book.chapterAt(chapterIndex);
        return withChapterTitle(book.chapterText(chapterIndex), c == null ? "" : c.getTitle());
    }

    public String currentChapterTitle() {
        Book book = currentBook;
        if (book == null) {
            return "";
        }
        Chapter c = book.chapterAt(chapterIndex);
        return c == null ? "" : c.getTitle();
    }

    // ---------------- 打开书籍 ----------------

    public void openLocal(String path) {
        runAsync("正在读取本地小说...", () -> {
            Book book = new LocalFileSource().load(path);
            return book;
        });
    }

    public void openRemote(String url) {
        runAsync("正在解析网络小说...", () -> new RemoteNovelSource().load(url));
    }

    private void runAsync(String tip, Loader loader) {
        fireLoading(tip);
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                Book book = loader.load();
                ApplicationManager.getApplication().invokeLater(() -> setBook(book));
            } catch (Exception e) {
                LOG.warn("加载小说失败", e);
                ApplicationManager.getApplication().invokeLater(() -> {
                    fireLoading(null);
                    notify("加载失败：" + e.getMessage(), NotificationType.ERROR);
                });
            }
        });
    }

    private interface Loader {
        Book load() throws Exception;
    }

    private void setBook(Book book) {
        currentBook = book;
        NovelSettingsState settings = NovelSettingsState.getInstance();

        int index = 0;
        if (settings != null && settings.rememberProgress) {
            ReadingProgress p = settings.findProgress(book.getId());
            if (p != null && p.chapterIndex >= 0 && p.chapterIndex < book.getChapters().size()) {
                index = p.chapterIndex;
            }
        }
        chapterIndex = index;
        fireBookChanged(book);
        gotoChapter(index, true);
    }

    // ---------------- 章节切换 ----------------

    public void gotoChapter(int index) {
        gotoChapter(index, false);
    }

    private void gotoChapter(int index, boolean force) {
        Book book = currentBook;
        if (book == null) {
            return;
        }
        if (index < 0 || index >= book.getChapters().size()) {
            return;
        }
        if (!force && index == chapterIndex && loadingChapter) {
            return;
        }
        chapterIndex = index;

        Chapter c = book.chapterAt(index);
        if (c == null) {
            return;
        }

        // 网络章节正文还没拉，先异步取
        if (book.isLazyChapters() && !c.isRemoteLoaded() && c.getUrl() != null) {
            loadingChapter = true;
            // 带上章节名：弹窗只显示「正在加载…」的话，读者不知道跳到了哪一章
            fireLoading("正在加载：" + chapterLabel(index, c));
            String url = c.getUrl();
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                try {
                    String text = new RemoteNovelSource().loadChapterBody(url);
                    ApplicationManager.getApplication().invokeLater(() -> {
                        loadingChapter = false;
                        Chapter cur = currentBook == null ? null : currentBook.chapterAt(chapterIndex);
                        // 用户可能已经翻走了，只更新仍然对应的那一章
                        if (cur != null && url.equals(cur.getUrl())) {
                            String content = text.isEmpty()
                                    ? "（本章内容为空，可能来源站点有反爬限制）" : text;
                            cur.setRemoteContent(content);
                            fireChapterChanged(chapterIndex, withChapterTitle(content, cur.getTitle()));
                            prefetchNext(chapterIndex);
                        }
                        fireLoading(null);
                    });
                } catch (Exception e) {
                    LOG.warn("加载章节失败: " + url, e);
                    ApplicationManager.getApplication().invokeLater(() -> {
                        loadingChapter = false;
                        fireLoading(null);
                        Chapter cur = currentBook == null ? null : currentBook.chapterAt(chapterIndex);
                        if (cur != null && url.equals(cur.getUrl())) {
                            cur.setRemoteContent("（章节加载失败：" + e.getMessage()
                                    + "）\n按 R 重新加载（或在设置里配好代理后重试）");
                            fireChapterChanged(chapterIndex, cur.getRemoteContent());
                        }
                    });
                }
            });
            return;
        }

        fireChapterChanged(index, withChapterTitle(book.chapterText(index), c.getTitle()));
        prefetchNext(index);
    }

    public void nextChapter() {
        if (currentBook == null) {
            return;
        }
        gotoChapter(chapterIndex + 1);
    }

    public void prevChapter() {
        if (currentBook == null) {
            return;
        }
        gotoChapter(chapterIndex - 1);
    }

    /**
     * 重新加载当前章。
     *
     * <p>加载失败后（网络抖动、代理没开）手动重试用。必须先清掉失败时写入的内容，
     * 否则 {@code isRemoteLoaded()} 仍为 true，gotoChapter 会直接把那段错误提示当正文显示。
     */
    public void reloadCurrentChapter() {
        Book book = currentBook;
        if (book == null) {
            return;
        }
        int index = chapterIndex;
        Chapter c = book.chapterAt(index);
        if (c != null && book.isLazyChapters()) {
            c.setRemoteContent(null);
            prefetching.remove(index);
        }
        gotoChapter(index, true);
    }

    /**
     * 后台预取下一章。
     *
     * <p>在线阅读点「下一章」时要等整章抓完（一个章节可能有好几页，串行请求），
     * 体感就是「半天正在加载」。当前章一显示出来就先把下一章抓了，
     * 用户翻到章尾时通常已经是秒切。
     *
     * <p>失败静默：预取只是优化，真出问题等用户翻过去时正常流程还会再试一次。
     */
    private void prefetchNext(int currentId) {
        Book book = currentBook;
        if (book == null || !book.isLazyChapters()) {
            return;
        }
        int next = currentId + 1;
        if (next < 0 || next >= book.getChapters().size()) {
            return;
        }
        Chapter c = book.chapterAt(next);
        if (c == null || c.isRemoteLoaded() || c.getUrl() == null) {
            return;
        }
        if (!prefetching.add(next)) {
            return;   // 已经在抓了
        }
        String url = c.getUrl();
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                String text = new RemoteNovelSource().loadChapterBody(url);
                if (!text.isEmpty()) {
                    c.setRemoteContent(text);
                }
            } catch (Exception e) {
                LOG.debug("预取下一章失败: " + url + " — " + e.getMessage());
            } finally {
                prefetching.remove(next);
            }
        });
    }

    /** 当前章节的展示名，给弹窗的「加载中」占位用 */
    public String currentChapterLabel() {
        Book book = currentBook;
        if (book == null) {
            return "";
        }
        return chapterLabel(chapterIndex, book.chapterAt(chapterIndex));
    }

    /**
     * 正文前拼上章节名。
     *
     * <p>在线阅读的章节页通常只有正文，标题在目录里，读的时候看不到「这是第几章」。
     * 拼在正文第一行，侧边栏和代码弹窗都能直接看到。
     *
     * <p>有些站点把标题也放进了正文第一段（速读谷的 &lt;p&gt;第1章 怪谈&lt;/p&gt;），
     * 已经包含就不重复加。
     */
    private String withChapterTitle(String text, String title) {
        if (text == null || text.isEmpty() || title == null || title.isBlank()) {
            return text;
        }
        String head = text.length() > 60 ? text.substring(0, 60) : text;
        String compactTitle = title.replaceAll("\\s+", "");
        if (head.replaceAll("\\s+", "").contains(compactTitle)) {
            return text;
        }
        return title + "\n" + text;
    }

    /**
     * 章节展示名：优先用目录里解析出来的标题（一般已经带「第 N 章」），
     * 标题为空时退化成「第 N 章」。
     */
    private String chapterLabel(int index, Chapter c) {
        String title = c == null ? null : c.getTitle();
        if (title == null || title.isBlank()) {
            return "第 " + (index + 1) + " 章";
        }
        return title.trim();
    }

    // ---------------- 字号调节 ----------------

    /**
     * 调整正文字号，delta 为正放大、为负缩小。
     * 改完立刻刷新界面并在状态栏回显当前字号。
     */
    public void changeFontSize(int delta) {
        NovelSettingsState settings = NovelSettingsState.getInstance();
        if (settings == null) {
            return;
        }
        int current = settings.fontSize <= 0 ? 16 : settings.fontSize;
        int next = Math.max(MIN_FONT_SIZE, Math.min(MAX_FONT_SIZE, current + delta));
        if (next == current) {
            fireTip("字号已到" + (delta > 0 ? "上限" : "下限") + "：" + next);
            return;
        }
        settings.fontSize = next;
        fireSettingsChanged();
        // tip 排在 settingsChanged 之后发，避免被状态栏刷新覆盖
        fireTip("字号：" + next);
    }

    // ---------------- 进度 ----------------

    public void saveProgress(float chapterRatio) {
        saveProgressAt(chapterIndex, chapterRatio);
    }

    /** 保存指定章节的进度，切章时用得上 */
    public void saveProgressAt(int index, float chapterRatio) {
        Book book = currentBook;
        NovelSettingsState settings = NovelSettingsState.getInstance();
        if (book == null || settings == null || !settings.rememberProgress) {
            return;
        }
        ReadingProgress p = settings.findProgress(book.getId());
        if (p == null) {
            p = new ReadingProgress(book.getId(), book.getTitle(), book.getType(), book.getLocation());
        }
        p.chapterIndex = Math.max(0, index);
        p.chapterRatio = Math.max(0f, Math.min(1f, chapterRatio));
        p.updatedAt = System.currentTimeMillis();
        settings.saveProgress(p);
    }

    /**
     * 上次读到本章的位置，用于恢复滚动。
     * 只在「记住进度」开启时返回，否则会拿旧记录把用户翻到的新章节拽到中间。
     */
    public float savedChapterRatio() {
        Book book = currentBook;
        NovelSettingsState settings = NovelSettingsState.getInstance();
        if (book == null || settings == null || !settings.rememberProgress) {
            return 0f;
        }
        ReadingProgress p = settings.findProgress(book.getId());
        if (p == null || p.chapterIndex != chapterIndex) {
            return 0f;
        }
        return p.chapterRatio;
    }

    /** 重新按当前设置切分章节（改了正则之后用） */
    public void reparse() {
        Book book = currentBook;
        if (book == null || book.getType() != SourceType.LOCAL || book.getContent() == null) {
            return;
        }
        NovelSettingsState settings = NovelSettingsState.getInstance();
        List<Chapter> chapters = ChapterParser.parse(
                book.getContent(),
                settings == null || settings.useRegexChapter,
                settings == null ? null : settings.chapterRegex,
                settings == null ? 4000 : settings.chunkSize);
        book.setChapters(chapters);
        int keep = Math.min(chapterIndex, Math.max(0, chapters.size() - 1));
        chapterIndex = keep;
        fireBookChanged(book);
        gotoChapter(keep, true);
    }

    // ---------------- 事件分发 ----------------

    private void fireBookChanged(Book book) {
        ApplicationManager.getApplication().invokeLater(() -> {
            for (NovelListener l : listeners) {
                l.bookChanged(book);
            }
        });
    }

    private void fireChapterChanged(int index, String text) {
        ApplicationManager.getApplication().invokeLater(() -> {
            for (NovelListener l : listeners) {
                l.chapterChanged(index, text);
            }
        });
    }

    private void fireLoading(String tip) {
        ApplicationManager.getApplication().invokeLater(() -> {
            for (NovelListener l : listeners) {
                l.loading(tip);
            }
        });
    }

    private void fireTip(String text) {
        ApplicationManager.getApplication().invokeLater(() -> {
            for (NovelListener l : listeners) {
                l.tip(text);
            }
        });
    }

    public void fireSettingsChanged() {
        ApplicationManager.getApplication().invokeLater(() -> {
            for (NovelListener l : listeners) {
                l.settingsChanged();
            }
        });
    }

    private static void notify(String message, NotificationType type) {
        try {
            NotificationGroup group = NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID);
            Notifications.Bus.notify(group.createNotification("Moyu Reader", message, type));
        } catch (Exception e) {
            LOG.warn("通知发送失败: " + message, e);
        }
    }
}
