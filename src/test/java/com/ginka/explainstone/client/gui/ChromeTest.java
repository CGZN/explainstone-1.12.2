package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link Chrome} 的换算：左栏"缩小一档"的全部数字都出自这里，错一个整列都会歪。
 *
 * <p>这个类刻意不引任何 Minecraft 类型，所以这些用例不需要游戏 classpath。
 */
public class ChromeTest {

    @Test
    public void smokeSizesRoundToWholePixels() {
        // 列宽 86 → 65（64.5 向上取整），按钮 20 → 15，输入框 16 → 12，分隔线 9 → 7
        assertEquals(65, Chrome.px(86));
        assertEquals(15, Chrome.px(20));
        assertEquals(12, Chrome.px(16));
        assertEquals(7, Chrome.px(9));
        assertEquals(3, Chrome.px(4));
    }

    @Test
    public void textHeightIsTheScaledLineHeight() {
        // 9 × 0.75 = 6.75 → 7；用来在 15 高的按钮里垂直居中
        assertEquals(7, Chrome.TEXT_H);
        assertTrue(Chrome.TEXT_H < 9);
    }

    @Test
    public void inverseGivesTheCoordinateSpaceForGuiTextField() {
        // 12 高的输入框在 0.75 的世界里要写成 16
        assertEquals(16, Chrome.inv(Chrome.px(16)));
        assertEquals(16, Chrome.inv(Layout.SIDE_FIELD_H));
        // px / inv 不是严格互逆：取整会挤掉半个像素（22 → 17 → 23），差 1 以内不影响点击
        assertEquals(17, Chrome.px(22));
        assertEquals(23, Chrome.inv(17));
        assertEquals(17, Layout.SIDE_LABEL_W);
        assertTrue(Chrome.inv(65) * Chrome.SCALE >= 65);
    }

    @Test
    public void scaleIsOneNotchNotHalf() {
        // 0.5 会把 9px 字糊成一片，5.0 就是没缩；这一档刻意留在 0.75
        assertTrue(Chrome.SCALE < 1.0F);
        assertTrue(Chrome.SCALE > 0.5F);
    }
}
