package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link StatusLayout} 的两件纯算术：状态行第一行落在哪、会不会压到左侧按钮列。
 *
 * <p>这组用例锁的是 1.1.9 修掉的那个 bug：GUI 高 222（也就是 {@code SpeakerScreen.MIN_H}，
 * 界面能显示的最小高度）时，单行状态行的 y 是 184，而最下面那个按钮占 176–196——两段重合，
 * 表现为「正在播放…」压在按钮文字上。判据不是"看起来挤"，而是"顶边是否低于按钮下沿加余量"。
 */
public class StatusLayoutTest {

    @Test
    public void singleLineSitsAtBaseline() {
        assertEquals(202, StatusLayout.top(240, 1));
    }

    @Test
    public void extraLinesGrowUpwards() {
        assertEquals(191, StatusLayout.top(240, 2));
        assertEquals(180, StatusLayout.top(240, 3));
    }

    @Test
    public void zeroLinesBehaveLikeOne() {
        assertEquals(StatusLayout.top(240, 1), StatusLayout.top(240, 0));
        assertEquals(StatusLayout.top(240, 1), StatusLayout.top(240, -3));
    }

    @Test
    public void defaultHeightSingleLineClearsButtons() {
        // 240 是常见的默认 GUI 高度：184+... 单行落在 202，按钮下沿 196，余量 6
        assertFalse(StatusLayout.hitsButtons(240, 1));
    }

    @Test
    public void minimumHeightSingleLineHitsButtons() {
        // 这就是 1.1.6 之后一直存在、1.1.9 修掉的那一档
        assertTrue(StatusLayout.hitsButtons(222, 1));
    }

    @Test
    public void wrappedLinesAtDefaultHeightHitButtons() {
        assertTrue(StatusLayout.hitsButtons(240, 2));
        assertTrue(StatusLayout.hitsButtons(240, 3));
    }

    @Test
    public void tallWindowToleratesMoreLines() {
        // 260 高：两行 211、三行 200，都还在按钮下沿（196）之下；四行 189 才进来
        assertFalse(StatusLayout.hitsButtons(260, 2));
        assertFalse(StatusLayout.hitsButtons(260, 3));
        assertTrue(StatusLayout.hitsButtons(260, 4));
    }

    @Test
    public void clearanceIsIncludedInTheBoundary() {
        // 正好贴到按钮下沿的那一行不算"撞"：判定是 top < 196+3
        int height = StatusLayout.BUTTON_COLUMN_BOTTOM + StatusLayout.CLEARANCE
            + StatusLayout.BASELINE_FROM_BOTTOM;
        assertEquals(StatusLayout.BUTTON_COLUMN_BOTTOM + StatusLayout.CLEARANCE,
            StatusLayout.top(height, 1));
        assertFalse(StatusLayout.hitsButtons(height, 1));
        assertTrue(StatusLayout.hitsButtons(height - 1, 1));
    }
}
