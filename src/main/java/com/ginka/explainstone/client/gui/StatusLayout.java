package com.ginka.explainstone.client.gui;

/**
 * 底部状态行的竖直排布（纯算术，可单测）。
 *
 * <p><b>为什么单独成一个类</b>：1.1.6 把状态行改成"折行 + 整体向上长"之后，长出的一行会往上
 * 侵占左侧按钮列的地盘——`1.1.9` 之前 GUI 高 222（`MIN_H`）时，单行状态行的 y 就是 184，
 * 而最下面那个按钮占 176–196，两段直接重合（实测「正在播放…」压在按钮上）。这里把
 * "状态行第一行落在哪、会不会撞按钮"算成两个纯函数，界面只负责按结论决定画在哪一栏。
 *
 * <p>判定只回答"竖直位置上是否进入按钮列的高度区间"，与 x 无关——这正是修复的用法：
 * 撞上了就把状态行**挪到按钮列右侧那一栏**（列表下方、同宽），不是砍文字，也不是改行数。
 */
public final class StatusLayout {

    private StatusLayout() {
    }

    /** 行间距。与 {@code UploadScreen} 的折行行距一致。 */
    public static final int LINE_H = 11;

    /**
     * 最后一行的基线距屏幕底边的距离：{@code height-38}。
     *
     * <p>与输入框（{@code height-26}）留 3px、与列表下沿（{@code height-44}）留 6px，
     * 这两个数在 1.1.6 就定死了，改这里必须同步 {@code SpeakerScreen} / {@code UploadScreen}。
     */
    public static final int BASELINE_FROM_BOTTOM = 38;

    /**
     * 左侧按钮列的顶边，以及算出来的下沿：24 + 24 + 24 + 32 + 24 + 24 + 24 + 20 = 196。
     * 按钮位置在 {@code SpeakerScreen#initGui} 里按同一串步进排出来。
     */
    public static final int BUTTON_TOP = 24;
    public static final int BUTTON_COLUMN_BOTTOM = 196;

    /** 撞按钮时留的余量：状态行底边与按钮下沿至少隔 3px。 */
    public static final int CLEARANCE = 3;

    /** 折成 {@code lineCount} 行时，第一行的 y（最后一行固定在 {@code height-38}）。 */
    public static int top(int height, int lineCount) {
        return height - BASELINE_FROM_BOTTOM - (Math.max(1, lineCount) - 1) * LINE_H;
    }

    /** 这个高度下折成这么多行，竖直方向会不会进入按钮列（含余量）。 */
    public static boolean hitsButtons(int height, int lineCount) {
        return top(height, lineCount) < BUTTON_COLUMN_BOTTOM + CLEARANCE;
    }
}
