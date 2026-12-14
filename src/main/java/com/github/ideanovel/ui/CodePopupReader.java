package com.github.ideanovel.ui;

import com.github.ideanovel.model.Book;
import com.github.ideanovel.service.NovelReaderService;
import com.github.ideanovel.settings.NovelSettingsState;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationActivationListener;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.InputValidator;
import com.intellij.openapi.ui.InputValidatorEx;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.IdeFrame;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.ui.awt.RelativePoint;

import java.awt.Point;
import com.intellij.util.messages.MessageBusConnection;

/**
 * 代码提示框的宿主：把 {@link MiniTooltipContent} 装进一个 JBPopup，贴在光标旁。
 *
 * <p>「内容 / 宿主」分家的原因同大窗（1.0.9 的 CodePopupContent，后被本类替换）：
 * JBPopupFactory 这些平台 API 在 IDE 之外用不了，内容面板必须保持纯 Swing
 * 才能离线渲染验证。
 *
 * <p>视觉上就是 IDE 的悬停提示：一小块浮层、正文加 (n/N) 段进度，
 * 贴在光标下方的代码上。别人瞟一眼只会以为是编辑器弹了什么提示。
 *
 * <p>同时只允许存在一个：再按一次快捷键是关掉，不是再叠一个出来。
 */
public final class CodePopupReader implements Disposable, NovelReaderService.NovelListener {

    /** 当前打开的提示框。同时开一个就够了，多了反而挡代码 */
    private static CodePopupReader active;

    private final Project project;
    private final MiniTooltipContent content = new MiniTooltipContent();

    /**
     * 「在章首往前翻」时置位：等下一章内容到达后直接落在最后一段。
     * 这是内容和宿主之间的握手——内容自己发 prevChapter 请求，但新章节
     * 是通过 chapterChanged 事件回来的，请求意图只能由宿主捎带过去。
     */
    private boolean jumpToEndPending;

    /** 上一次 chapterChanged 的章号。用于识别「同章内容刷新」，换书时重置，避免串书 */
    private int lastChapterIndex = -1;

    private JBPopup popup;

    /** 监听「切到其他程序」，切走时关掉弹窗、暂停阅读 */
    private MessageBusConnection activationConnection;
    private boolean disposed;
    private boolean listenerAttached;

    private CodePopupReader(Project project) {
        this.project = project;
        content.setResizeListener(size -> {
            // 内容变了（翻段/字号变化）尺寸会变。JBPopup 的 setSize 直接定尺寸，
            // 比 setPreferredSize + pack 更可靠——pack 可能因为内容组件还没重排而量错。
            if (popup != null && !popup.isDisposed()) {
                popup.setSize(new java.awt.Dimension(size.width, size.height));
            }
        });
        content.setNav(new MiniTooltipContent.Nav() {
            @Override
            public void close() {
                CodePopupReader.this.close();
            }

            @Override
            public void nextChapter() {
                NovelReaderService.getInstance().nextChapter();
            }

            @Override
            public void prevChapter() {
                jumpToEndPending = true;
                NovelReaderService.getInstance().prevChapter();
            }

            @Override
            public void reloadChapter() {
                NovelReaderService.getInstance().reloadCurrentChapter();
            }

            @Override
            public void toggleAutoAdvance() {
                // 空格切换自动翻段：用上次填的间隔，没填过就用默认 5 秒
                if (content.isAutoAdvancing()) {
                    content.stopAuto();
                } else {
                    NovelSettingsState s = NovelSettingsState.getInstance();
                    int seconds = (s == null || s.popupAutoSeconds <= 0) ? 5 : s.popupAutoSeconds;
                    content.setAutoAdvance(seconds);
                }
            }

            @Override
            public void changeAutoSeconds() {
                // S 键：在弹窗内部输入间隔秒数（不走模态对话框，见 MiniTooltipContent.showSecondsInput）
                NovelSettingsState s = NovelSettingsState.getInstance();
                int last = (s == null || s.popupAutoSeconds <= 0) ? 5 : s.popupAutoSeconds;
                content.showSecondsInput(last, seconds -> {
                    NovelSettingsState st = NovelSettingsState.getInstance();
                    if (st != null) {
                        st.popupAutoSeconds = seconds;
                    }
                    content.setAutoAdvance(seconds);
                    // 设置完把焦点交还编辑器：用户多半是想接着写代码
                    restoreEditorFocus();
                });
            }
        });
    }

    /**
     * 快捷键 / 工具栏入口：已开着就关掉，没开就先问自动换句秒数再打开。
     * 流程：按一次 → 弹数字输入框 → 确定开始自动换句 → 再按一次关闭。
     */
    public static void toggle(Project project) {
        if (project == null || project.isDisposed()) {
            return;
        }
        if (active != null && active.isOpen()) {
            active.close();
            return;
        }
        int seconds = askAutoSeconds(project);
        if (seconds <= 0) {
            return; // 用户取消
        }
        CodePopupReader reader = new CodePopupReader(project);
        Disposer.register(project, reader);
        reader.show();
        reader.content.setAutoAdvance(seconds);
        // 输入秒数的对话框关掉后焦点会落到不确定的地方（可能是工具窗）。
        // 弹窗只是「悬挂显示」，不该抢焦点——明确交还给编辑器，光标回到刚才那一行
        reader.restoreEditorFocus();
    }

    /**
     * 小键盘 + / - 的入口之一：弹出框开着时优先翻弹出框（用户正看着它）。
     * 返回 false 表示弹出框没开，动作该落到状态栏 widget 上。
     */
    public static boolean pageIfOpen(boolean forward) {
        if (active != null && active.isOpen()) {
            if (forward) {
                active.content.nextChunk();
            } else {
                active.content.prevChunk();
            }
            return true;
        }
        return false;
    }

    /** 把焦点还给当前编辑器：设置完间隔后用户通常要继续写代码 */
    private void restoreEditorFocus() {
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        if (editor != null) {
            javax.swing.SwingUtilities.invokeLater(
                    () -> editor.getContentComponent().requestFocus());
        }
    }

    /** 输入自动换句间隔秒数。取消或非法返回 -1；合法返回正整数并记住 */
    private static int askAutoSeconds(Project project) {
        NovelSettingsState settings = NovelSettingsState.getInstance();
        int last = settings == null ? 5 : Math.max(1, settings.popupAutoSeconds);
        String input = Messages.showInputDialog(project,
                "自动换句间隔（秒）：", "Moyu Reader · 代码弹出框",
                Messages.getQuestionIcon(), String.valueOf(last), positiveIntValidator());
        if (input == null) {
            return -1;
        }
        try {
            int seconds = Integer.parseInt(input.trim());
            if (seconds > 0) {
                if (settings != null) {
                    settings.popupAutoSeconds = seconds;
                }
                return seconds;
            }
        } catch (NumberFormatException ignored) {
            // 校验器已经拦住，到不了这里
        }
        return -1;
    }

    /** 只允许正整数的校验器：输入框层面限制，非数字/非正整数点不了「确定」 */
    private static InputValidator positiveIntValidator() {
        return new InputValidatorEx() {
            @Override
            public String getErrorText(String inputString) {
                return checkInput(inputString) ? null : "只能输入正整数（秒）";
            }

            @Override
            public boolean checkInput(String inputString) {
                if (inputString == null) {
                    return false;
                }
                try {
                    return Integer.parseInt(inputString.trim()) > 0;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
        };
    }

    private boolean isOpen() {
        return !disposed && popup != null && !popup.isDisposed();
    }

    private void show() {
        restorePosition();
        refresh();

        // 不可缩放、不可拖动、不记尺寸——提示框就该是提示框的样子，大小由内容决定。
        // 注意：setCancelOnClickOutside(false)——挂机自动翻段时用户要一边看代码一边瞟弹窗，
        // 点代码不该把弹窗关掉；关掉靠 Esc 或再按一次快捷键。
        popup = JBPopupFactory.getInstance()
                .createComponentPopupBuilder(content, content)
                .setResizable(false)
                .setMovable(false)
                // 拿到焦点 Esc/方向键/空格/S 才落到内容自己的键位表上
                .setRequestFocus(false)
                .setCancelOnClickOutside(false)
                .setCancelKeyEnabled(true)
                .setCancelCallback(() -> {
                    // 失焦 / 点外部 / 被系统取消都会走到这里（不只是显式 close）。
                    // 必须先记下读到哪，否则下次打开只能恢复到更早保存的位置，
                    // 表现就是「切出去再回来，跳回章节开头」。
                    savePosition();
                    content.stopAuto();
                    detach();
                    return true;
                })
                .createPopup();

        attach();
        active = this;
        popup.show(anchorPoint());
        registerActivationListener();
    }

    /**
     * 切到其他程序时关掉弹窗、暂停阅读。
     *
     * <p>不能只靠 JBPopup 的 setCancelOnOtherWindowOpen：弹窗设了 setRequestFocus(false)
     * 不拿焦点，那条规则就不生效了（实测切到别的应用后还在自己往下翻）。
     * 直接听应用失活事件最可靠。
     */
    private void registerActivationListener() {
        if (activationConnection != null) {
            return;
        }
        activationConnection = ApplicationManager.getApplication().getMessageBus().connect(this);
        activationConnection.subscribe(ApplicationActivationListener.TOPIC,
                new ApplicationActivationListener() {
                    @Override
                    public void applicationDeactivated(com.intellij.openapi.wm.IdeFrame ideFrame) {
                        // 回调不一定在 EDT，cancel popup 必须回 EDT
                        ApplicationManager.getApplication().invokeLater(() -> {
                            if (isOpen()) {
                                close();
                            }
                        });
                    }
                });
    }

    /** 打开时恢复到上次读到的章节 + 段位置（记忆位置只按当前书匹配） */
    private void restorePosition() {
        NovelReaderService service = NovelReaderService.getInstance();
        Book book = service.getBook();
        NovelSettingsState s = NovelSettingsState.getInstance();
        if (book == null || s == null || s.popupBookId == null) {
            return;
        }
        if (!s.popupBookId.equals(book.getId())) {
            return;
        }
        // 只恢复「读到第几句」，章节一律以当前阅读进度为准。
        //
        // 以前这里会把阅读器拽回弹窗上次关闭时的章节（service.gotoChapter(target)）：
        // 用户在侧边栏翻到下一章后再打开弹窗，整个阅读器会跳回旧章，
        // 表现就是「我切了下一章又自己跳回去」/「弹窗和侧边栏不是同一章」。
        // 弹窗是辅助窗口，不该主导阅读位置。
        if (s.popupChapterIndex == service.getChapterIndex()) {
            content.setPendingChunk(s.popupChunkIndex);
        }
    }

    /** 关掉时记住当前书 + 章节 + 段位置 */
    private void savePosition() {
        NovelReaderService service = NovelReaderService.getInstance();
        Book book = service.getBook();
        NovelSettingsState s = NovelSettingsState.getInstance();
        if (book == null || s == null) {
            return;
        }
        s.popupBookId = book.getId();
        s.popupChapterIndex = service.getChapterIndex();
        s.popupChunkIndex = content.chunkIndex();
    }

    /** 章节正文变了就重新切段。jumpToEndPending 只消费一次 */
    private void refresh() {
        NovelReaderService service = NovelReaderService.getInstance();
        Book book = service.getBook();
        if (book == null) {
            jumpToEndPending = false;
            content.setPlaceholder("还没有打开小说。先在「Moyu Reader」窗口里打开一本，再按 Alt+Shift+N。");
            return;
        }
        // 用带标题的版本：章节页本身没有标题，弹窗里得能看到「第几章」
        String text = service.currentTextWithTitle();
        // 网络章节还在异步加载：显示「加载中 + 章节名」而不是停在上一个片段，
        // 否则读者不知道跳到了哪一章
        if (service.isLoadingChapter() && (text == null || text.isEmpty())) {
            String label = service.currentChapterLabel();
            content.setPlaceholder(label.isEmpty() ? "正在加载章节…" : "正在加载：" + label);
            return;
        }
        boolean jumpToEnd = jumpToEndPending;
        jumpToEndPending = false;
        content.setChapterTitle(service.currentChapterTitle());
        content.setChapter(text, service.getChapterIndex(), jumpToEnd);
    }

    /**
     * 贴在光标下方。用光标行而不是屏幕正中：这正是 IDE 悬停提示出现的位置，
     * 视线不用移动，也最容易被人当成编辑器自己弹的。
     */
    private RelativePoint anchorPoint() {
        Editor editor = selectedEditor();
        if (editor != null) {
            Point caret = editor.visualPositionToXY(editor.getCaretModel().getVisualPosition());
            Point target = new Point(caret.x + 24, caret.y + editor.getLineHeight() + 6);
            return new RelativePoint(editor.getContentComponent(), target);
        }
        IdeFrame frame = ideFrame();
        if (frame != null && frame.getComponent() != null) {
            return RelativePoint.getCenterOf(frame.getComponent());
        }
        return RelativePoint.getCenterOf(content);
    }

    private Editor selectedEditor() {
        try {
            return FileEditorManager.getInstance(project).getSelectedTextEditor();
        } catch (Exception ignored) {
            return null;
        }
    }

    private IdeFrame ideFrame() {
        try {
            return WindowManager.getInstance().getIdeFrame(project);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void attach() {
        if (!listenerAttached) {
            NovelReaderService.getInstance().addListener(this);
            listenerAttached = true;
        }
    }

    private void detach() {
        try {
            if (listenerAttached) {
                NovelReaderService.getInstance().removeListener(this);
            }
        } catch (Exception ignored) {
            // 关闭阶段服务可能已经不可用，不影响收尾
        }
        listenerAttached = false;
        if (active == this) {
            active = null;
        }
    }

    /** 关掉提示框。Esc、再按一次快捷键、项目关闭都会走到这里，所以必须幂等 */
    public void close() {
        savePosition();
        content.stopAuto();
        if (isOpen()) {
            popup.cancel();
        }
        detach();
    }

    // ---------------- 服务回调 ----------------

    @Override
    public void chapterChanged(int index, String text) {
        if (isOpen()) {
            // 网络章节异步加载完成会再触发一次同章事件；此时要保留当前段，
            // 否则 refresh() 里的 setChapter 会把读到一半的人打回第一段
            boolean sameChapter = lastChapterIndex == index && lastChapterIndex >= 0;
            lastChapterIndex = index;
            if (sameChapter) {
                content.setPendingChunk(content.chunkIndex());
            }
            refresh();
        }
    }

    @Override
    public void loading(String tip) {
        if (!isOpen()) {
            return;
        }
        // tip == null 表示加载结束：正文已经由 chapterChanged 设好了，
        // 这里再 setPlaceholder 会把刚显示出来的正文又盖成「正在加载…」
        if (tip == null) {
            return;
        }
        content.setPlaceholder(tip);
    }

    @Override
    public void bookChanged(Book book) {
        if (isOpen()) {
            // 换书：清掉同章判断，避免把旧书的段位置套到新书
            lastChapterIndex = -1;
            refresh();
        }
    }

    @Override
    public void settingsChanged() {
        // 弹窗字号固定 13，不跟阅读字号联动（单行显示需要字号可控），设置页改动这里不处理
    }

    @Override
    public void dispose() {
        disposed = true;
        savePosition();
        content.stopAuto();
        if (popup != null && !popup.isDisposed()) {
            popup.cancel();
        }
        detach();
    }
}
