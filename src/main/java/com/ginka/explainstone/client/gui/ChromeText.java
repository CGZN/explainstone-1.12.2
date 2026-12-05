package com.ginka.explainstone.client.gui;

import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 按 {@link Chrome#SCALE} 画字 / 画输入框。与 {@link Chrome} 分开放，是因为这里是唯一需要
 * Minecraft 类型的地方——{@link Chrome} 与 {@link Sidebar} / {@link Layout} 保持纯算术，单测
 * 不必拉整个游戏 classpath。
 *
 * <p><b>为什么用 GL 缩放而不是找小号字体</b>：1.12.2 只有一个 9px 的位图字体，没有"小一号"。
 * 缩到 0.75 会让笔画略软，但这是唯一能在不改字体贴图的前提下改字号的办法；0.75 在 GUI 缩放
 * 2～3 倍下仍然清楚（0.5 就糊成一片了）。
 *
 * <p>4.3.4 起这里还多了竖排标题（{@link #drawVertical}）：那是**原字号**，
 * 不走上面那套缩放——标题该和正文一样大。4.3.5 起整串只旋转一次，不再逐字换行。
 */
@SideOnly(Side.CLIENT)
public final class ChromeText {

    private ChromeText() {
    }

    /** 缩放后的文字宽度（折行、居中、算"放不放得下"都用它，不能用原字号的宽度）。 */
    public static int width(FontRenderer font, String text) {
        return font == null || text == null ? 0 : Math.round(font.getStringWidth(text) * Chrome.SCALE);
    }

    /** 在 {@code (x, y)} 处按 0.75 画一行字（{@code y} 是逻辑坐标，与未缩放的控件同一套）。 */
    public static void draw(FontRenderer font, String text, int x, int y, int color) {
        if (font == null || text == null) {
            return;
        }
        GlStateManager.pushMatrix();
        GlStateManager.translate((float) x, (float) y, 0.0F);
        GlStateManager.scale(Chrome.SCALE, Chrome.SCALE, 1.0F);
        // 调用点可能是从按钮/输入框的绘制里过来的，颜色与混合状态得自己摆正
        GlStateManager.enableBlend();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        font.drawString(text, 0, 0, color);
        GlStateManager.popMatrix();
    }

    /**
     * 以 {@code centerX} 为中心画一行字（与 {@code Gui.drawCenteredString} 同义，只是缩过）。
     *
     * <p><b>4.3.6：{@code centerX} 收 float，并且只用精确宽度算、最后才取整一次</b>。
     * 原来分两步取整——先 {@code width()} 把 13.5 舍成 14，再 {@code centerX - 14/2} 又舍一次——
     * 21 宽的按钮里两次都往下舍，字心落到 9.4 附近，而贴图中心在 10.5，看上去就是"字没居中、偏左"。
     * 现在按 {@code getStringWidth × 0.75} 算真正的一半，只在落笔时 round 一次。
     */
    public static void drawCentered(FontRenderer font, String text, float centerX, int y, int color) {
        if (font == null || text == null) {
            return;
        }
        float exact = font.getStringWidth(text) * Chrome.SCALE;
        draw(font, text, Math.round(centerX - exact / 2.0F), y, color);
    }

    /**
     * **竖排标题**（4.3.5）：整串横排文字**顺时针旋转 270°**，贴着界面最左边，
     * 且上下留白相等（整块以页面中线为轴）。
     *
     * <p>旋转的是**一张横排文本框**，不是逐个字换行：{@link FontRenderer#drawString} 只画一次，
     * 整串像一个词那样转过去，字与字的间距、连字、抗锯齿都还是字体自己的，不会像逐字画那样
     * 每个字单独对基线（4.3.4 那版就是那样，字距看着忽宽忽窄）。
     *
     * <p><b>方向</b>：转身后第一个字在底部、整串往上读，字头朝左（与"顺时针 270°"一致，
     * 也就是常见的书脊字）。文字沿屏幕 y 轴的跨度 = {@code getStringWidth(text)}。
     *
     * <p><b>字号不缩</b>：这里不走 {@link #draw}（那个是给左栏用的 0.75 版）。标题是玩家一眼要
     * 找的东西，缩了就不像标题了。
     *
     * <p><b>截断</b>：可用高度 = 页高 − 上下留白。超了在**末尾**（旋转后是顶端）画省略号，
     * 而不是让字排到页边之外；被裁掉半截字比省略号更像排版坏了。
     *
     * @param left   标题列的左边（贴界面左缘）
     * @param height 界面高度（用来算中线与可用长度）
     */
    public static void drawVertical(FontRenderer font, String text, int left, int height, int color) {
        if (font == null || text == null || text.isEmpty()) {
            return;
        }
        int avail = Math.max(1, height - 2 * Layout.PAD);
        String shown = font.getStringWidth(text) <= avail ? text : ellipsize(font, text, avail);
        int length = font.getStringWidth(shown);
        if (length <= 0) {
            return;
        }
        // 旋转后：局部 u 轴向上（文字长度），局部 v 轴向右（字高）。两个中心都对到 (cx, cy)，
        // 于是"上下留白相等"这一条由 cy = height/2 直接保证。
        float cx = left + font.FONT_HEIGHT / 2.0F;
        float cy = height / 2.0F;
        GlStateManager.pushMatrix();
        GlStateManager.translate(cx, cy, 0.0F);
        GlStateManager.rotate(270.0F, 0.0F, 0.0F, 1.0F);
        // 调用点从 drawScreen 来，颜色与混合状态得自己摆正
        GlStateManager.enableBlend();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        // 局部原点放在文字块的左下角（-长度/2, -字高/2），旋转后正好是页面中线的位置
        font.drawString(shown, -length / 2, -font.FONT_HEIGHT / 2, color);
        GlStateManager.popMatrix();
    }

    /** 缩到 {@code avail} 宽以内，末尾补一个省略号（补不下就只留省略号）。 */
    private static String ellipsize(FontRenderer font, String text, int avail) {
        String dots = "…";
        int room = avail - font.getStringWidth(dots);
        if (room <= 0) {
            return dots;
        }
        return font.trimStringToWidth(text, room) + dots;
    }

    /**
     * 把输入框整体按 0.75 缩放画出来：框、数字、光标一起缩。
     *
     * <p>前提是这个框是按 {@link Chrome#inv} 换算过的坐标建的（见 {@code SpeakerScreen#scaledField}），
     * 否则缩放之后会跑到别处去。
     */
    public static void drawField(GuiTextField field) {
        if (field == null) {
            return;
        }
        GlStateManager.pushMatrix();
        GlStateManager.scale(Chrome.SCALE, Chrome.SCALE, 1.0F);
        field.drawTextBox();
        GlStateManager.popMatrix();
    }
}
