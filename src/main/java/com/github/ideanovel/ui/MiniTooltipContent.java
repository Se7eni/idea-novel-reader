package com.github.ideanovel.ui;

import javax.swing.AbstractAction;
import javax.swing.ActionMap;
import javax.swing.BorderFactory;
import javax.swing.InputMap;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTextPane;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseWheelEvent;
import java.util.ArrayList;
import java.util.List;

/**
 * 代码提示框的内容：贴在代码中间的一小块浮层，一次显示一小截正文和 (n/N) 段进度。
 *
 * <p>和 1.0.9 的源码大窗是两种形态：大窗像「快速文档」，看得多但动静大；
 * 这个像 IDE 的悬停提示，一次瞟一兩句，几乎不挡代码。
 * 长相就是平台ToolTip：小、无边框标题、文字直接铺开，进度数字比正文淡一档。
 *
 * <p>翻段的粒度是「段」不是「章」：滚轮/方向键翻段，翻到章尾自动进入下一章的第一段，
 * 章首往后翻自动回到上一章最后一段——对使用者来说就是一条连续的文字流。
 *
 * <p>这个类只用标准 Swing，不碰 IntelliJ 平台类（理由同大窗：
 * 宿主 JBPopup 离线创建不了，内容和宿主必须分家才能渲染验证）。
 */
public class MiniTooltipContent extends JPanel {

    /** 回调宿主（CodePopupReader）接阅读服务 */
    public interface Nav {
        void close();

        void nextChapter();

        void prevChapter();

        /** 请求切换自动翻段（开/关）。宿主决定用什么间隔，通常是上次填的秒数 */
        void toggleAutoAdvance();

        /** 请求重新加载当前章（加载失败后手动重试） */
        default void reloadChapter() {
        }

        /** 请求设置间隔秒数并开始自动翻段。宿主弹输入框 */
        void changeAutoSeconds();
    }

    public enum ChunkAction {
        NONE, CLOSE, NEXT_CHUNK, PREV_CHUNK, NEXT_CHAPTER, PREV_CHAPTER, TOGGLE_AUTO, CHANGE_AUTO, RELOAD
    }

    private static final int CTRL = InputEvent.CTRL_DOWN_MASK;

    /** 键位表 + {@link #resolveKey} 的唯一数据源，和实际绑定不会漂移 */
    private static final Object[][] KEY_TABLE = {
            {KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), ChunkAction.CLOSE},
            {KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), ChunkAction.NEXT_CHUNK},
            {KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), ChunkAction.NEXT_CHUNK},
            {KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, 0), ChunkAction.NEXT_CHUNK},
            {KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), ChunkAction.PREV_CHUNK},
            {KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), ChunkAction.PREV_CHUNK},
            {KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, 0), ChunkAction.PREV_CHUNK},
            {KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, CTRL), ChunkAction.NEXT_CHAPTER},
            {KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, CTRL), ChunkAction.NEXT_CHAPTER},
            {KeyStroke.getKeyStroke(KeyEvent.VK_UP, CTRL), ChunkAction.PREV_CHAPTER},
            {KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, CTRL), ChunkAction.PREV_CHAPTER},
            // 空格切换自动翻段：手动看累了按一下就开始自己走，再按一下停
            {KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), ChunkAction.TOGGLE_AUTO},
            // S 设置间隔秒数并开始自动翻段（挂机阅读的入口）
            {KeyStroke.getKeyStroke(KeyEvent.VK_S, 0), ChunkAction.CHANGE_AUTO},
            // R 重新加载当前章（加载失败后重试，比如代理之前没开）
            {KeyStroke.getKeyStroke(KeyEvent.VK_R, 0), ChunkAction.RELOAD},
    };

    /** 弹窗宽度上限（像素）。单行文字再长也不超过这个，超出才折行 */
    private static final int MAX_WIDTH = 600;

    private final JTextPane textPane = new JTextPane();
    private final javax.swing.JLabel headerLabel = new javax.swing.JLabel(" ");

    /** 正文 / 秒数输入 两张卡片，输入框做在弹窗内部，不走模态对话框 */
    private final javax.swing.JPanel centerCard = new javax.swing.JPanel(new java.awt.CardLayout());
    private final javax.swing.JPanel secondsPanel =
            new javax.swing.JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
    private final javax.swing.JTextField secondsField = new javax.swing.JTextField(4);
    private java.util.function.IntConsumer secondsCallback;

    private Nav nav = new Nav() {
        @Override
        public void close() {
        }

        @Override
        public void nextChapter() {
        }

        @Override
        public void prevChapter() {
        }

        @Override
        public void toggleAutoAdvance() {
        }

        @Override
        public void changeAutoSeconds() {
        }
    };

    private int fontSize = 13;
    private List<String> chunks = new ArrayList<>();
    private int chunkIndex;
    private int chapterIndex;
    private String chapterTitle = "";

    /** 宿主在 chapterChanged 前指定的「从第几段开始」（记忆位置恢复用），-1 表示从头/末尾 */
    private int pendingChunk = -1;

    /** 定时自动翻段的计时器；null 表示手动模式（或已因失焦暂停） */
    private javax.swing.Timer autoTimer;

    /** 当前自动翻段的间隔秒数。0 表示用户主动关掉了自动 */
    private int autoSeconds;

    /** 是不是因为弹窗失焦才停的。只有这种情况才在重新聚焦时自动恢复 */
    private boolean autoPausedByFocus;

    /** 当前显示的是「加载中 / 无书」占位内容，不是正文。此时不能把「没有下一段」当成章尾去越章 */
    private boolean loading;

    /** 上次越章的时间戳。自动翻段到章尾会越章，加载慢或章节极短时没有这道闸会连续跳章 */
    private long lastChapterJumpAt;

    /** 尺寸变化时回调宿主，让 JBPopup 重新 pack。宿主 set 进来，内容不需要知道 JBPopup 长啥样 */
    private java.util.function.Consumer<Dimension> resizeListener;

    public MiniTooltipContent() {
        setLayout(new java.awt.BorderLayout());
        // 弹窗不显示章节名：只保留正文 + 段进度，越小越不碍事。
        // chapterTitle 仍然记录（宿主和探针可查），只是不参与渲染。
        headerLabel.setVisible(false);

        textPane.setEditable(false);
        textPane.setFocusable(false);
        textPane.setOpaque(false);
        textPane.addMouseWheelListener(this::handleWheel);

        // 秒数输入框做在弹窗内部：用模态对话框会触发 JBPopup 的
        // setCancelOnOtherWindowOpen，连带把弹窗关掉
        secondsPanel.setOpaque(false);
        javax.swing.JLabel secondsPrompt = new javax.swing.JLabel("自动换句间隔（秒）：");
        javax.swing.JLabel secondsHint = new javax.swing.JLabel("回车确定 · Esc 取消");
        secondsHint.setForeground(new java.awt.Color(0x8A8F98));
        secondsPanel.add(secondsPrompt);
        secondsPanel.add(secondsField);
        secondsPanel.add(secondsHint);
        secondsField.addActionListener(e -> confirmSecondsInput());
        secondsField.getInputMap().put(
                javax.swing.KeyStroke.getKeyStroke("ESCAPE"), "cancelSecondsInput");
        secondsField.getActionMap().put("cancelSecondsInput", new javax.swing.AbstractAction() {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                hideSecondsInput();
            }
        });

        centerCard.setOpaque(false);
        centerCard.add(textPane, "text");
        centerCard.add(secondsPanel, "seconds");
        add(centerCard, java.awt.BorderLayout.CENTER);

        // 自己要能拿焦点，按键才落到 WHEN_IN_FOCUSED_WINDOW 绑定上
        setFocusable(true);
        setFocusTraversalKeysEnabled(false);
        // 上下边距压到 3px：弹窗只有一行字，再多留白就显空
        setBorder(BorderFactory.createEmptyBorder(3, 11, 3, 11));
        installKeyBindings();
        applyFont();
        applyThemeColors();
    }

    // ---------------- 内容 ----------------

    /**
     * 塞入一章。jumpToEnd 为 true 时直接落在最后一段
     * （从第一章往前翻越章时，用户期望看到上一章的结尾，而不是开头）。
     */
    public void setChapter(String body, int chapterIndexOf, boolean jumpToEnd) {
        this.chapterIndex = Math.max(0, chapterIndexOf);
        chunks = ChapterChunks.split(body);
        loading = false;
        if (pendingChunk >= 0 && pendingChunk < chunks.size()) {
            chunkIndex = pendingChunk;
        } else {
            chunkIndex = jumpToEnd ? Math.max(0, chunks.size() - 1) : 0;
        }
        pendingChunk = -1;
        render();
    }

    /** 指定下次 setChapter 从第几段开始（记忆位置恢复）。只生效一次 */
    public void setPendingChunk(int index) {
        this.pendingChunk = index;
    }

    /** 章节标题（供顶部标题栏显示）。宿主在 chapterChanged 时顺带设置 */
    public void setChapterTitle(String title) {
        this.chapterTitle = title == null ? "" : title;
        updateHeader();
    }

    /** 没书可读 / 章节加载中时的占位文案 */
    public void setPlaceholder(String message) {
        chunks = new ArrayList<>();
        chunks.add(message == null ? "" : message);
        chunkIndex = 0;
        chapterIndex = 0;
        loading = true;
        render();
    }

    // ---------------- 秒数输入（弹窗内，不走模态对话框） ----------------

    /**
     * 在弹窗内显示秒数输入框。
     *
     * <p>不用 {@code Messages.showInputDialog}：那是模态窗口，会触发 JBPopup 的
     * 「其他窗口打开就自动关闭」，结果改完间隔弹窗直接消失、焦点也飘走。
     * 做在弹窗内部就只影响这一行，切到别的程序时弹窗该关还是关。
     */
    public void showSecondsInput(int defaultValue, java.util.function.IntConsumer onConfirm) {
        secondsCallback = onConfirm;
        secondsField.setText(String.valueOf(defaultValue));
        ((java.awt.CardLayout) centerCard.getLayout()).show(centerCard, "seconds");
        revalidate();
        repaint();
        javax.swing.SwingUtilities.invokeLater(() -> {
            secondsField.requestFocusInWindow();
            secondsField.selectAll();
        });
    }

    /** 收起输入框，回到正文 */
    public void hideSecondsInput() {
        secondsCallback = null;
        ((java.awt.CardLayout) centerCard.getLayout()).show(centerCard, "text");
        revalidate();
        repaint();
    }

    private void confirmSecondsInput() {
        int value;
        try {
            value = Integer.parseInt(secondsField.getText().trim());
        } catch (NumberFormatException e) {
            value = -1;
        }
        if (value <= 0) {
            secondsField.selectAll();   // 非法输入：留在输入框里重填
            return;
        }
        java.util.function.IntConsumer callback = secondsCallback;
        hideSecondsInput();
        if (callback != null) {
            callback.accept(value);
        }
    }

    public void nextChunk() {
        // 占位内容（加载中 / 无书）不是正文，不能把「没有下一段」当成章尾去越章。
        // 否则网络章节加载慢时，自动翻段的定时器会一格格把整本书跳过去。
        if (loading || chunks.isEmpty()) {
            return;
        }
        // 空章节（切出来只有一段空串）同样是「没内容」，别当成章尾
        if (chunks.size() == 1 && chunks.get(0).isEmpty()) {
            return;
        }
        // 自动翻段遇到「只有一段」的章节（极短章、加载失败的提示语）不越章：
        // 这种章节一进来就处在章尾，自动模式会一章接一章地跳过去。
        // 手动翻（方向键/滚轮）仍然允许越章，用户自己能判断。
        if (isAutoAdvancing() && chunks.size() <= 1) {
            return;
        }
        if (chunkIndex < chunks.size() - 1) {
            chunkIndex++;
            render();
            return;
        }
        // 章尾越章：自动翻段时限速。章节可能极短或内容异常，没有这道闸会连续跳章；
        // 手动翻（方向键/滚轮）要即时响应，不受限速影响
        long now = System.currentTimeMillis();
        if (isAutoAdvancing() && now - lastChapterJumpAt < 3000) {
            return;
        }
        lastChapterJumpAt = now;
        // 章尾往后 → 下一章第一段（chapterChanged 回来后 setChapter 从 0 开始，正好）
        nav.nextChapter();
    }

    public void prevChunk() {
        // 占位内容不是正文，别拿它当章首去往前越章（同 nextChunk 的保护）
        if (loading || chunks.isEmpty()) {
            return;
        }
        if (chunks.size() == 1 && chunks.get(0).isEmpty()) {
            return;
        }
        if (chunkIndex > 0) {
            chunkIndex--;
            render();
            return;
        }
        // 章首往前 → 上一章最后一段，由宿主在 chapterChanged 时传 jumpToEnd=true
        nav.prevChapter();
    }

    /** 当前显示的正文（不含进度数字），探针用 */
    public String bodyText() {
        try {
            StyledDocument doc = textPane.getStyledDocument();
            String text = doc.getText(0, doc.getLength());
            int cut = text.lastIndexOf('(');
            return cut > 0 ? text.substring(0, cut).stripTrailing() : text;
        } catch (BadLocationException e) {
            return "";
        }
    }

    /** 含进度尾巴的完整文本，探针比对用 */
    public String fullText() {
        try {
            StyledDocument doc = textPane.getStyledDocument();
            return doc.getText(0, doc.getLength());
        } catch (BadLocationException e) {
            return "";
        }
    }

    /** 顶部标题栏文字，探针用 */
    public String headerText() {
        return headerLabel.getText();
    }

    public int chunkIndex() {
        return chunkIndex;
    }

    public int chunkCount() {
        return chunks.size();
    }

    public int chapterIndex() {
        return chapterIndex;
    }

    public JTextPane textPane() {
        return textPane;
    }

    public void setNav(Nav nav) {
        if (nav != null) {
            this.nav = nav;
        }
    }

    /** 内容尺寸变化时回调（宿主用来让 JBPopup 重新 pack） */
    public void setResizeListener(java.util.function.Consumer<Dimension> listener) {
        this.resizeListener = listener;
    }

    /** 顶部标题栏：章节名 + 自动状态。标题通常已含「第N章」，不再重复加前缀 */
    private void updateHeader() {
        if (chapterTitle.isEmpty()) {
            headerLabel.setText(isAutoAdvancing() ? "▶ 自动翻段中" : "");
            return;
        }
        String auto = isAutoAdvancing() ? " · 自动" : "";
        headerLabel.setText(chapterTitle + auto);
    }

    private void render() {
        String text = chunks.isEmpty() ? "" : chunks.get(chunkIndex);
        StyledDocument doc = textPane.getStyledDocument();
        try {
            doc.remove(0, doc.getLength());
        } catch (BadLocationException ignored) {
            // 空文档
        }
        try {
            doc.insertString(doc.getLength(), text, new SimpleAttributeSet());
            if (chunks.size() > 0) {
                SimpleAttributeSet progress = new SimpleAttributeSet();
                StyleConstants.setForeground(progress, progressColor());
                doc.insertString(doc.getLength(), "  (" + (chunkIndex + 1) + "/" + chunks.size() + ")",
                        progress);
            }
        } catch (BadLocationException ignored) {
            // 理论上到不了
        }
        updateHeader();
        layoutForWidth();
    }

    /**
     * 单行布局：正文不折行，一次只显示一行（一句），宽度跟着文本走，上限封顶。
     *
     * <p>JTextPane 默认会按容器宽度折行（ParagraphView 响应宽度），所以量单行尺寸时
     * 要给一个远超文本的宽度，让它不折，拿到「一行」的真实宽高；再把弹窗宽度
     * 定为「文本单行宽 + 内边距」，上限 MAX_WIDTH，超出才折。
     */
    private void layoutForWidth() {
        textPane.setSize(MAX_WIDTH, Integer.MAX_VALUE);
        int lineWidth = textPane.getPreferredSize().width;
        // 单行高度必须用字体度量算。
        // JTextPane.getPreferredSize().height 会把文档尾部那个隐式段落结束符也算进去，
        // 一行文字量出来接近两行高——弹窗底部那条空白就是这么来的。
        int lineHeight = textPane.getFontMetrics(textPane.getFont()).getHeight();
        int width = Math.min(MAX_WIDTH, lineWidth + 24);
        // 上下各留 6px 的内边距就够了，弹窗贴着文字看起来才像 IDE 的原生提示
        Dimension size = new Dimension(width, lineHeight + 12);
        setPreferredSize(size);
        revalidate();
        repaint();
        if (resizeListener != null) {
            resizeListener.accept(size);
        }
    }

    // ---------------- 自动翻段 ----------------

    /**
     * 定时自动翻段（chapter_reader 那种「隔几秒换一句」的挂机模式）。
     * seconds 为正整数；传 0 或负数视为停止。
     * 翻到章尾会通过 nav 越章，所以开着计时器能把整本书连续挂下去。
     */
    public void setAutoAdvance(int seconds) {
        stopAuto();
        if (seconds <= 0) {
            updateHeader();
            return;
        }
        autoSeconds = seconds;
        autoTimer = new javax.swing.Timer(seconds * 1000, e -> perform(ChunkAction.NEXT_CHUNK));
        autoTimer.start();
        updateHeader();
    }

    /** 停止自动翻段。关窗、切手动模式都必须调，否则计时器会把弹窗的内容一直往后推 */
    public void stopAuto() {
        autoSeconds = 0;
        autoPausedByFocus = false;
        if (autoTimer != null) {
            autoTimer.stop();
            autoTimer = null;
            updateHeader();
        }
    }

    /**
     * 弹窗失焦（点代码、切窗口）时暂停自动翻段。
     *
     * <p>不这么做的话，人已经不在看弹窗了，定时器还在后面一直翻，
     * 到章尾就自己跳下一章——看起来就是「切出去了章节还在自动跳」。
     * 间隔记在 {@link #autoSeconds} 里，重新聚焦时能接着跑。
     */
    public void pauseAutoOnFocusLost() {
        if (autoTimer != null) {
            autoTimer.stop();
            autoTimer = null;
            autoPausedByFocus = true;
            updateHeader();
        }
    }

    /** 弹窗重新获得焦点：如果刚才是被失焦暂停的，恢复自动翻段 */
    public void resumeAutoOnFocusGained() {
        if (autoPausedByFocus && autoSeconds > 0) {
            autoPausedByFocus = false;
            autoTimer = new javax.swing.Timer(autoSeconds * 1000, e -> perform(ChunkAction.NEXT_CHUNK));
            autoTimer.start();
            updateHeader();
        }
    }

    public boolean isAutoAdvancing() {
        return autoTimer != null;
    }

    // ---------------- 字号 ----------------

    public void setFontSize(int size) {
        fontSize = Math.max(9, Math.min(48, size));
        applyFont();
        render();
    }

    public int fontSize() {
        return fontSize;
    }

    private void applyFont() {
        textPane.setFont(new Font(CodeDocument.editorFontFamily(), Font.PLAIN, fontSize));
    }

    // ---------------- 配色 ----------------

    /** 跟随平台 ToolTip 配色：真 IDE 里深浅主题各有一套，这里读同一份，不自己发明颜色 */
    public void applyThemeColors() {
        Color bg = colorOrDefault("ToolTip.background", new Color(0x3C, 0x3F, 0x41));
        Color fg = colorOrDefault("ToolTip.foreground", new Color(0xBC, 0xBC, 0xBC));
        setBackground(bg);
        textPane.setForeground(fg);
        // 标题栏颜色比正文淡一档，像 IDE 工具提示里的次要信息
        headerLabel.setForeground(blend(fg, bg, 0.55f));
        repaint();
    }

    private static Color blend(Color a, Color b, float ratio) {
        return new Color(
                Math.round(a.getRed() * ratio + b.getRed() * (1 - ratio)),
                Math.round(a.getGreen() * ratio + b.getGreen() * (1 - ratio)),
                Math.round(a.getBlue() * ratio + b.getBlue() * (1 - ratio)));
    }

    @Override
    public void updateUI() {
        super.updateUI();
        // 构造期间父类也可能走到这里，字段还没初始化时跳过
        if (textPane == null) {
            return;
        }
        applyThemeColors();
    }

    private static Color colorOrDefault(String key, Color fallback) {
        Color c = uiManagerColor(key);
        return c == null ? fallback : c;
    }

    private static Color uiManagerColor(String key) {
        try {
            return javax.swing.UIManager.getColor(key);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 进度数字比正文淡一档：往底色方向混 45% */
    private Color progressColor() {
        Color bg = getBackground();
        Color fg = textPane.getForeground();
        return new Color(
                Math.round(fg.getRed() * 0.55f + bg.getRed() * 0.45f),
                Math.round(fg.getGreen() * 0.55f + bg.getGreen() * 0.45f),
                Math.round(fg.getBlue() * 0.55f + bg.getBlue() * 0.45f));
    }

    // ---------------- 键位 ----------------

    public static ChunkAction resolveKey(KeyStroke stroke) {
        if (stroke == null) {
            return ChunkAction.NONE;
        }
        for (Object[] row : KEY_TABLE) {
            if (row[0].equals(stroke)) {
                return (ChunkAction) row[1];
            }
        }
        return ChunkAction.NONE;
    }

    public static List<KeyStroke> boundKeys() {
        List<KeyStroke> out = new ArrayList<>();
        for (Object[] row : KEY_TABLE) {
            out.add((KeyStroke) row[0]);
        }
        return out;
    }

    private void installKeyBindings() {
        InputMap keys = getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        ActionMap actions = getActionMap();
        int i = 0;
        for (Object[] row : KEY_TABLE) {
            KeyStroke stroke = (KeyStroke) row[0];
            ChunkAction action = (ChunkAction) row[1];
            String name = "ideanovel.mini." + action.name() + "." + (i++);
            keys.put(stroke, name);
            actions.put(name, new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    perform(action);
                }
            });
        }
    }

    /** 键盘和滚轮共用这一条路径 */
    public void perform(ChunkAction action) {
        switch (action) {
            case CLOSE:
                nav.close();
                break;
            case NEXT_CHUNK:
                nextChunk();
                break;
            case PREV_CHUNK:
                prevChunk();
                break;
            case NEXT_CHAPTER:
                nav.nextChapter();
                break;
            case PREV_CHAPTER:
                nav.prevChapter();
                break;
            case TOGGLE_AUTO:
                nav.toggleAutoAdvance();
                break;
            case CHANGE_AUTO:
                nav.changeAutoSeconds();
                break;
            case RELOAD:
                nav.reloadChapter();
                break;
            default:
                break;
        }
    }

    // ---------------- 滚轮 ----------------

    /**
     * 提示框没有滚动条，滚轮就是翻段。
     * 不注册的话 Swing 会把事件交给弹窗后面的编辑器滚代码——
     * 那才是真正灾难性的「滚一下看的是别的文字」。
     */
    private void handleWheel(MouseWheelEvent e) {
        perform(e.getWheelRotation() < 0 ? ChunkAction.PREV_CHUNK : ChunkAction.NEXT_CHUNK);
        e.consume();
    }

    // ---------------- 布局辅助 ----------------

    /** 摆好之后的实际尺寸，宿主看情况用；探针用来确认没有夸张的高宽比 */
    public Dimension laidOutSize() {
        return getPreferredSize();
    }

    /** 供宿主在主题切换后重取色 */
    public void refreshTheme() {
        SwingUtilities.invokeLater(this::applyThemeColors);
    }
}
