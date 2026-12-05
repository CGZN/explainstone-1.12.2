package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** {@link TickAllowance}：每 tick 额度的窗口语义。 */
public class TickAllowanceTest {

    /** 同一 tick 内累加到上限为止，再多一件就拒。 */
    @Test
    public void exhaustsWithinOneWindow() {
        TickAllowance allowance = new TickAllowance(3);
        long tick = 100L;
        assertTrue(allowance.take(1, tick));
        assertTrue(allowance.take(2, tick));
        // 3/3 用完了
        assertFalse(allowance.take(1, tick));
        assertEquals(0, allowance.remaining(tick));
    }

    /** 换一个 tick 就重新给满额度。 */
    @Test
    public void resetsOnNextTick() {
        TickAllowance allowance = new TickAllowance(2);
        assertTrue(allowance.take(2, 1L));
        assertFalse(allowance.take(1, 1L));
        assertTrue(allowance.take(1, 2L));
        assertEquals(1, allowance.remaining(2L));
    }

    /** 跨了很多 tick 才来问一次：中间那些额度的"丢失"是应该的，不能攒成一大笔。 */
    @Test
    public void doesNotAccumulateAcrossIdleTicks() {
        TickAllowance allowance = new TickAllowance(4);
        assertTrue(allowance.take(4, 1L));
        assertFalse(allowance.take(1, 1L));
        // 跳到第 1000 tick：额度仍是 4，不是 4 × 999
        assertTrue(allowance.take(4, 1000L));
        assertFalse(allowance.take(1, 1000L));
    }

    /** 申请超过上限的单个请求：一次也放不过（它本来就不该出现，放过去等于没有上限）。 */
    @Test
    public void singleRequestLargerThanLimitIsRejected() {
        TickAllowance allowance = new TickAllowance(4);
        assertFalse(allowance.take(5, 7L));
        // 被拒的请求不占额度：同 tick 内正常的 4 个单位照样能过
        assertTrue(allowance.take(4, 7L));
    }

    /** 0 或负数的请求不算单位，也不该把窗口搞乱。 */
    @Test
    public void nonPositiveRequestIsFree() {
        TickAllowance allowance = new TickAllowance(2);
        assertTrue(allowance.take(0, 5L));
        assertTrue(allowance.take(-3, 5L));
        assertEquals(2, allowance.remaining(5L));
        assertTrue(allowance.take(2, 5L));
        assertFalse(allowance.take(1, 5L));
    }

    /** 上限必须是正数：写错了应当在构造时就炸，而不是悄悄放行一切。 */
    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveLimit() {
        new TickAllowance(0);
    }
}
