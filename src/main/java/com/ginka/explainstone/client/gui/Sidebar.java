package com.ginka.explainstone.client.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * **左侧按钮列**：一行一个按钮、若干条分隔线，位置全部在这一类里算好。
 *
 * <p><b>为什么不直接在界面里摆</b>：4.3.0 起两页共用同一套左栏，摆法一模一样。写两遍的下场是
 * 改一处漏一处——旧布局就是这样把按钮列的下边界和 {@code initGui} 的步进写成了两份，后来
 * 加一个按钮，状态行立刻压上去。
 *
 * <p><b>4.3.1 起整列跟着字号缩一档</b>（见 {@link Chrome}）：列宽 65、按钮 15 高、步进 16、
 * 分隔线 7。三连按钮不再是"固定 27 居中"，而是**铺满整列**——{@code 播放} 的左边缘与其它按钮
 * 同一条竖线，{@code 停止} 的右边缘也与其它按钮同一条竖线（这是 4.3.1 的明确要求）。
 *
 * <p><b>这一层不碰渲染也不碰 MC</b>：它只产出 {@link Slot}（x/y/宽/高/文案/id），界面按 slot
 * 建 {@link MiniButton}、画分隔线。因此布局算术可以单测，且改版式不必动界面代码。
 */
public final class Sidebar {

    /** 列宽（原 86 缩到 65）。两侧留白见 {@link Layout#contentLeft()}。 */
    public static final int WIDTH = Chrome.px(86);
    /** 按钮高（原 20 → 15；{@link MiniButton} 会把贴图也缩到这个高度）。 */
    public static final int BTN_H = Chrome.px(20);
    /** 按钮步进：15 + 1px 缝，按钮之间看得出是两格而不是一整块。 */
    public static final int BTN_STEP = BTN_H + 1;
    /** 分隔线占的高度（线 1px + 上下各 3px 空白）。 */
    public static final int DIV_H = Chrome.px(9);
    /**
     * 分隔线两端各收 1px。
     *
     * <p>按钮贴图最外那一列是纯黑（{@code u=0} / {@code u=199}），在深色背景上根本看不见——
     * 也就是说按钮"看得见的边缘"比按钮盒子小 1px。线要停在看得见的边缘上，否则会朝两边各探出
     * 1px，看着比按钮长（4.3.6 实测到的）。
     */
    public static final int DIV_INSET_X = 1;
    /**
     * 分隔线的颜色：淡白（30%）。
     *
     * <p>线本身已经是最细的 1px（再细就没有了），所以"更细"只能靠**更淡**来做：0x66（40%）
     * 在深背景上像一条实边，压到 0x4D 才是"一条很轻的界"。
     */
    public static final int DIV_COLOR = 0x4DFFFFFF;
    /** 三连按钮之间的缝。 */
    public static final int ROW3_GAP = 1;
    /**
     * 三连里每一格的宽。
     *
     * <p>由列宽反推：{@code (65 - 2×1) / 3 = 21}，三格加两条缝正好 65。**不能**再写死 27——
     * 那会让三连整体比列窄，也就做不到左右边缘对齐。
     */
    public static final int ROW3_W = (WIDTH - 2 * ROW3_GAP) / 3;
    /** 分隔线离上一格底边的距离。 */
    private static final int DIV_INSET = Chrome.px(4);

    public enum Kind {
        /** 一个按钮（占满列宽或三连里的一格）。 */
        BUTTON,
        /** 一条横线：分组用。 */
        DIVIDER
    }

    /** 排好的一格。按钮读 {@code id/label}，分隔线只读 {@code y}。 */
    public static final class Slot {

        public final Kind kind;
        public final int id;
        public final String label;
        public final int x;
        public final int y;
        public final int w;
        public final int h;

        Slot(Kind kind, int id, String label, int x, int y, int w, int h) {
            this.kind = kind;
            this.id = id;
            this.label = label;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }

        public boolean isButton() {
            return kind == Kind.BUTTON;
        }
    }

    private final int left;
    private final int top;
    private final List<Slot> slots = new ArrayList<Slot>();
    /** 下一个格子的顶边。 */
    private int cursor;

    public Sidebar(int left, int top) {
        this.left = left;
        this.top = top;
        this.cursor = top;
    }

    /** 一列的第一格顶边：右侧内容区的上边缘要与它对齐（见 {@link Layout#contentTop()}）。 */
    public int top() {
        return top;
    }

    /** 一列的左边缘（与 {@link Layout#PAD} 同值，留给"左边缘对齐"的判定用）。 */
    public int left() {
        return left;
    }

    /** 一个占满列宽的按钮。 */
    public Sidebar button(int id, String label) {
        slots.add(new Slot(Kind.BUTTON, id, label, left, cursor, WIDTH, BTN_H));
        cursor += BTN_STEP;
        return this;
    }

    /**
     * 三连按钮（播放 / 暂停 / 停止那种）：**铺满整列**，三格等宽、只有 1px 的缝。
     *
     * <p>为什么三连而不是三行：这三件事是同一个动作的三个方向，摆在一行才看得出是一组；
     * 两字中文在 21 宽里（0.75 号字约 14px）正好放得下。
     *
     * <p>右端用"列宽减去已用的两格与两条缝"收尾，而不是三格都用 {@link #ROW3_W}：
     * 列宽除不尽时（比如 65 ÷ 3），最后一格吃掉余数，右边缘才与其它按钮齐平。
     */
    public Sidebar row3(int id1, String label1, int id2, String label2, int id3, String label3) {
        int x1 = left;
        int x2 = left + ROW3_W + ROW3_GAP;
        int x3 = left + 2 * (ROW3_W + ROW3_GAP);
        int w3 = left + WIDTH - x3;
        slots.add(new Slot(Kind.BUTTON, id1, label1, x1, cursor, ROW3_W, BTN_H));
        slots.add(new Slot(Kind.BUTTON, id2, label2, x2, cursor, ROW3_W, BTN_H));
        slots.add(new Slot(Kind.BUTTON, id3, label3, x3, cursor, w3, BTN_H));
        cursor += BTN_STEP;
        return this;
    }

    /**
     * 一条分组线：**和按钮看得见的边缘一样长**（两端各让掉 {@link #DIV_INSET_X}）。
     *
     * <p>1px 高、极淡的白（见 {@link #DIV_COLOR}）：它只用来分组，不该比按钮更抢眼。
     */
    public Sidebar divider() {
        slots.add(new Slot(Kind.DIVIDER, -1, null,
            left + DIV_INSET_X, cursor + DIV_INSET, WIDTH - 2 * DIV_INSET_X, 1));
        cursor += DIV_H;
        return this;
    }

    public List<Slot> slots() {
        return Collections.unmodifiableList(slots);
    }

    /**
     * 整列的下边界（最下面那一格的底边）。
     *
     * <p>取所有格子 {@code y + h} 的最大值，**不是** {@code cursor}：cursor 停在下一次可以放
     * 东西的位置（最后一项之后又多走了一步），拿它当底边会让"刚好放得下"的窗口被判成放不下。
     */
    public int bottom() {
        int bottom = 0;
        for (Slot slot : slots) {
            bottom = Math.max(bottom, slot.y + slot.h);
        }
        return bottom == 0 ? cursor : bottom;
    }
}
