package com.ginka.explainstone.playback;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 跳过预算的换算。对账"往前追"靠它把字节数折成毫秒，算错就会越追越偏，所以钉住。
 */
public class SkipBudgetTest {

    @Test
    public void oneSecondStereo44k() {
        // 44100 帧 × 2 声道 × 2 字节
        assertEquals(1000L, SkipBudget.millisOf(176_400, 2, 44_100));
    }

    @Test
    public void oneSecondMono22k() {
        assertEquals(1000L, SkipBudget.millisOf(44_100, 1, 22_050));
    }

    @Test
    public void decoderChunkIsAboutNinetyMillis() {
        // JOrbis 的一块 16KB，立体声 44.1k
        assertEquals(92L, SkipBudget.millisOf(16_384, 2, 44_100));
    }

    @Test
    public void invalidInputsGiveZero() {
        assertEquals(0L, SkipBudget.millisOf(0, 2, 44_100));
        assertEquals(0L, SkipBudget.millisOf(1000, 0, 44_100));
        assertEquals(0L, SkipBudget.millisOf(1000, 2, 0));
        assertEquals(0L, SkipBudget.millisOf(-5, 2, 44_100));
    }
}
