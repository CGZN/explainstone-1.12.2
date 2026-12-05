package com.ginka.explainstone.client.gui;

/**
 * **左栏的"缩小一档"**（4.3.1）：字号与控件尺寸按同一个系数等比缩小。
 *
 * <p><b>只作用于左栏</b>（按钮、音量 / 范围）。标题与右侧内容区（提示、进度、选歌列表、
 * 状态行）保持原字号：那些是玩家要读的正文，缩小只会更难读；左栏是"贴在控件上的字"，
 * 本来就该比正文小一档。
 *
 * <p><b>为什么单独一个类</b>：{@link Sidebar} / {@link Layout} 里的每个尺寸都要跟着字号走，
 * 各写各的就会漂——4.3.0 就出现过"按钮 20、步进 21、分隔线 9"三处手写、加一项忘一处。
 * 这里只放换算（纯算术，不引任何 Minecraft 类型），所以能单测；真正按缩放画字的
 * 是 {@link ChromeText}。
 */
public final class Chrome {

    /** 缩小系数：9px 字 → 6.75px，20px 按钮 → 15px。 */
    public static final float SCALE = 0.75F;

    /** 缩放后的字高（{@code 9 × 0.75}，取整 7）。文字在按钮里垂直居中、在输入框旁对齐都用它。 */
    public static final int TEXT_H = Math.round(9 * SCALE);

    private Chrome() {
    }

    /** 原来的尺寸 → 缩放后的尺寸（四舍五入，避免 64.5 这类半像素）。 */
    public static int px(int full) {
        return Math.round(full * SCALE);
    }

    /**
     * 缩放后的坐标 → 原尺寸坐标。
     *
     * <p>给 {@code GuiTextField} 用：它只会按自己的坐标系画、按自己的坐标系判点击，想让它
     * 跟着缩，就得把"逻辑坐标 ÷ 0.75"喂给它，再由 {@link ChromeText#drawField} 整体缩放画出来。
     */
    public static int inv(int scaled) {
        return Math.round(scaled / SCALE);
    }
}
