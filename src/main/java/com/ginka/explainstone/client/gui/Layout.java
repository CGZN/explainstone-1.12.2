package com.ginka.explainstone.client.gui;

/**
 * **两页共用的几何**：竖排标题列、左栏宽度、右侧内容区矩形、左栏底部的输入框、底部状态行与列表下沿。
 *
 * <p>全部是纯算术、不碰渲染，所以能单测——上一版 {@code StatusLayout} 只算了状态行一件事，
 * 结果两页各写一套 {@code listTop/listBottom}，改一处忘一处。
 *
 * <p><b>4.3.1 的两处口径变化</b>：
 * <ol>
 *   <li><b>上边缘对齐</b>：左栏第一格与右侧内容区从同一条线（{@link #SIDE_TOP}）开始，
 *       列表行的网格再往下让 1px，让列表边框正好压在那条线上（{@link #ROW_TOP}）。</li>
 *   <li><b>输入框搬进左栏</b>：音量 / 范围不再横在右侧内容区的底部，而是钉在左栏最下面。
 *       于是右侧只剩"状态行 + 列表"，{@link #listBottom} 不再有"给输入框让位"这回事。</li>
 * </ol>
 *
 * <p><b>4.3.4</b>：窗口标题从页面顶部居中挪到**最左边竖排**，于是左栏整体让出 {@link #TITLE_W}
 * 一列，两页的最小宽度跟着加这一列；列表背景框改为只包住整数行（{@link #rowsBottom}），
 * 不再在底部留一条只有底色的空行。
 *
 * <p><b>4.3.5</b>：标题改成"横排文本框整体旋转 270°"并上下居中（见 {@code ChromeText#drawVertical}），
 * 顶部不再需要那条 22px 的标题带——{@link #SIDE_TOP} 降到 {@link #PAD}，左右两栏的上留白
 * 与下留白（输入框 / 状态行贴底）都是 {@link #PAD}，四条边一样宽。
 *
 * <p><b>4.3.6</b>：输入框的宽扣掉 {@link #FIELD_FRAME}——{@code GuiTextField} 会在 width 之外
 * 多画一圈 1px 边框，不扣就比按钮的右边缘多伸出去 1～2px。
 *
 * <p>自底向上分配（右侧）：底部先让给状态行，剩下的才是列表；状态行折成多行时向上长，列表跟着让。
 */
public final class Layout {

    private Layout() {
    }

    /** 页面四周的留白。 */
    public static final int PAD = 6;

    /** 竖排标题列宽：旋转后占一个字高（9px）+ 3px 与左栏的间隙。 */
    public static final int TITLE_W = 12;

    /** 左栏宽（与 {@link Sidebar#WIDTH} 同值；两处必须一致，{@link #contentLeft()} 靠它）。 */
    public static final int SIDE_W = Sidebar.WIDTH;

    /** 折行文本的行距（右侧内容区，原字号）。 */
    public static final int LINE_H = 11;
    /** 列表行高。 */
    public static final int ROW_H = 12;

    /**
     * 左栏第一格与右侧内容区的**公共顶边**：从这里往下才是内容。
     *
     * <p>4.3.5 起等于 {@link #PAD}：标题挪成最左边一列竖排后，顶部不再有横排标题占着，
     * 于是上留白与下留白（输入框 / 状态行贴住 {@code height - PAD}）一样宽。
     */
    public static final int SIDE_TOP = PAD;

    /**
     * 列表行的网格比内容区顶边再让出的 1px。
     *
     * <p>列表背景框画在 {@code listTop-1}（边框占 1px）；让这一行，边框的上边就正好落在
     * {@link #SIDE_TOP} 上，与左栏第一格的上边缘齐平。不让的话框会高出 1px，看起来两栏没对齐。
     */
    public static final int ROW_TOP = 1;

    /** 左栏底部输入框的高度（原 16 → 12）。 */
    public static final int SIDE_FIELD_H = Chrome.px(16);
    /** 两个输入框之间的缝。 */
    public static final int SIDE_FIELD_GAP = 2;
    /** 输入框左边留给标签（「音量」/「范围」）的宽。 */
    public static final int SIDE_LABEL_W = Chrome.px(22);
    /**
     * 输入框右边缘要多让出来的 2px。
     *
     * <p>两件事各占 1px：
     * <ol>
     *   <li>{@code GuiTextField} 在自己的 {@code width} **之外**还要画一圈 1px 边框
     *       （{@code drawRect(x - 1, y - 1, x + width + 1, y + height + 1, …)}）；</li>
     *   <li>按钮贴图最外那一列是**纯黑**（{@code u=199}），在深色背景上看不见——也就是说按钮
     *       "看得见的右边缘"比它的盒子小 1px，分隔线也是按这一条收的（见 {@link Sidebar#DIV_INSET_X}）。</li>
     * </ol>
     *
     * <p>不扣就是"输入框比按钮伸出去一截"（4.3.6 实测到的）。
     */
    public static final int FIELD_FRAME = 2;
    /** 输入框自身的宽：列宽减掉标签，再减掉上面那 2px。 */
    public static final int SIDE_FIELD_W = SIDE_W - SIDE_LABEL_W - FIELD_FRAME;
    /** 两个输入框连缝一共占的高度。 */
    public static final int SIDE_FIELDS_H = 2 * SIDE_FIELD_H + SIDE_FIELD_GAP;

    /** 竖排标题的左边：贴着界面最左边（只让出通用留白）。 */
    public static int titleLeft() {
        return PAD;
    }

    /** 左栏的左边：整列让开竖排标题那一列。 */
    public static int sideLeft() {
        return PAD + TITLE_W;
    }

    /** 右侧内容区的左边界（标题列 + 左栏 + 两侧留白）。 */
    public static int contentLeft() {
        return sideLeft() + SIDE_W + PAD;
    }

    /** 右侧内容区的宽度。 */
    public static int contentWidth(int width) {
        return width - contentLeft() - PAD;
    }

    /** 右侧内容区的顶边（与左栏第一格同一条线）。 */
    public static int contentTop() {
        return SIDE_TOP;
    }

    /** 左栏底部输入块的上边界：整块贴着页底（下边缘在 {@code height - PAD}）。 */
    public static int sideFieldsTop(int height) {
        return height - PAD - SIDE_FIELDS_H;
    }

    /**
     * 第 {@code index} 个输入框（0 = 音量，1 = 范围）的顶边。
     *
     * @param height 界面高度（左栏贴底，所以它要随时算）
     */
    public static int sideFieldY(int height, int index) {
        return sideFieldsTop(height) + index * (SIDE_FIELD_H + SIDE_FIELD_GAP);
    }

    /** 状态行**最后一行**的顶边：右侧没有输入框了，贴着底边。 */
    public static int statusLastTop(int height) {
        return height - 14;
    }

    /** 状态行折成 {@code lines} 行时第一行的顶边（最后一行固定在 {@link #statusLastTop}）。 */
    public static int statusTop(int height, int lines) {
        return statusLastTop(height) - (Math.max(1, lines) - 1) * LINE_H;
    }

    /** 列表下沿：状态行之上留 6px。 */
    public static int listBottom(int height, int statusLines) {
        return statusTop(height, statusLines) - 6;
    }

    /** 列表一共能放几行（至少 1）。 */
    public static int visibleRows(int height, int statusLines) {
        return Math.max(1, (listBottom(height, statusLines) - (contentTop() + ROW_TOP)) / ROW_H);
    }

    /**
     * 列表背景框的**下边界**：最后一行网格的底边，不是 {@link #listBottom}。
     *
     * <p>为什么单列一个：{@code listBottom - listTop} 一般除不尽 {@link #ROW_H}（222 高时余 11px），
     * 背景框若一直画到 {@code listBottom}，底下就多出一条**只有底色、没有任何内容**的地方——
     * 11px 与 12px 的行高看起来就是"多了一行空的"（4.3.3 实测到的）。
     *
     * <p>点击 / 滚动的命中范围也跟着用这个值，否则空白那一条点下去还会切换列表里不存在的行。
     */
    public static int rowsBottom(int height, int statusLines) {
        return rowsBottomFrom(contentTop() + ROW_TOP, height, statusLines);
    }

    /**
     * 同上，但列表的起点由调用方给。
     *
     * <p>两页的起点在 4.3.7 之后是同一条线（{@link #contentTop()} + {@link #ROW_TOP}），所以页面
     * 一般直接用 {@link #rowsBottom}；这个重载留给"列表不从内容区顶边开始"的页面与单测。
     */
    public static int rowsBottomFrom(int listTop, int height, int statusLines) {
        int rows = Math.max(1, (listBottom(height, statusLines) - listTop) / ROW_H);
        return listTop + rows * ROW_H;
    }

    /**
     * 这个尺寸还排得下吗：下限、左栏排得完（且不与底部输入框叠上）、列表至少留一行。
     *
     * <p>三件事都要问，因为它们的失效方式不同：左栏排不完会盖住底部输入框，状态行放不下会压到
     * 列表，列表没行就整页只剩框。
     *
     * @param sideBottom 左栏按钮列的下边界（{@link Sidebar#bottom()}）
     * @param sideFields 左栏底部输入块的高度（{@link #SIDE_FIELDS_H}；没有输入框的页传 0）
     */
    public static boolean fits(int width, int height, int minWidth, int minHeight,
                               int sideBottom, int sideFields, int statusLines) {
        if (width < minWidth || height < minHeight) {
            return false;
        }
        int sideLimit = sideFields > 0 ? sideFieldsTop(height) : height - PAD;
        if (sideBottom > sideLimit) {
            return false;
        }
        return listBottom(height, statusLines) - (contentTop() + ROW_TOP) >= ROW_H;
    }
}
