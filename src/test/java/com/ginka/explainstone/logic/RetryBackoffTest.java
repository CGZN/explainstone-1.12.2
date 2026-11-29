package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link RetryBackoff}：失败重试的退避与停手条件。 */
public class RetryBackoffTest {

    /** 第 1 次失败按基础冷却（10 秒），之后逐次翻倍。 */
    @Test
    public void delayDoublesFromBase() {
        assertEquals(200, RetryBackoff.delayTicks(1));
        assertEquals(400, RetryBackoff.delayTicks(2));
        assertEquals(800, RetryBackoff.delayTicks(3));
        assertEquals(1600, RetryBackoff.delayTicks(4));
        assertEquals(3200, RetryBackoff.delayTicks(5));
    }

    /** 封顶 5 分钟：再失败也不会等成"实际上再也不重试"。 */
    @Test
    public void delayIsCapped() {
        assertEquals(RetryBackoff.MAX_BACKOFF_TICKS, RetryBackoff.delayTicks(6));
        assertEquals(RetryBackoff.MAX_BACKOFF_TICKS, RetryBackoff.delayTicks(99));
    }

    /** 0 或负数按"第 1 次"处理，不返回 0——否则调用方会退化成每 tick 重试。 */
    @Test
    public void nonPositiveCountsBehaveLikeFirstFailure() {
        assertEquals(200, RetryBackoff.delayTicks(0));
        assertEquals(200, RetryBackoff.delayTicks(-3));
    }

    /** 到上限就停手：这是"把无限重试变成有限次"的唯一判据。 */
    @Test
    public void stopsAfterMaxRetries() {
        for (int i = 1; i < RetryBackoff.MAX_AUTO_RETRIES; i++) {
            assertFalse("第 " + i + " 次不该判停", RetryBackoff.exhausted(i));
        }
        assertTrue(RetryBackoff.exhausted(RetryBackoff.MAX_AUTO_RETRIES));
        assertTrue(RetryBackoff.exhausted(RetryBackoff.MAX_AUTO_RETRIES + 1));
    }
}
