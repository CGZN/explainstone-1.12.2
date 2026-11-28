package com.ginka.explainstone.playback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 对账分级：什么时候值得为"进度不准"付一次断音的代价。
 *
 * <p>这组用例的核心是**边界**：容差内一律不动、容差外一律动、往回退必须重开文件。
 * 0.7.6 的错误是"让两个错的时钟一起走"，这组用例防的是"每次都对齐，于是每秒都断一次"。
 */
public class SeekPlanTest {

    @Test
    public void withinToleranceDoesNothing() {
        SeekPlan plan = SeekPlan.decide(10_000L, 10_500L);
        assertEquals(SeekPlan.Action.NONE, plan.action());
        assertFalse(plan.isSeekNeeded());
        assertEquals(10_500L, plan.targetMs());
        assertEquals(0L, plan.skipMs());
    }

    /** 128ms（一次网络往返）不该触发 seek。 */
    @Test
    public void smallDriftDoesNothing() {
        assertEquals(SeekPlan.Action.NONE, SeekPlan.decide(60_000L, 60_128L).action());
    }

    /** 正好等于容差：算"可以接受"，不动。边界写成 &lt; 就会为了 1ms 断一次音。 */
    @Test
    public void boundaryAtToleranceIsStillNone() {
        SeekPlan plan = SeekPlan.decide(10_000L, 10_000L + SeekPlan.DEFAULT_TOLERANCE_MS);
        assertEquals(SeekPlan.Action.NONE, plan.action());
    }

    @Test
    public void justBeyondToleranceSkipsForward() {
        SeekPlan plan = SeekPlan.decide(10_000L, 10_000L + SeekPlan.DEFAULT_TOLERANCE_MS + 1L);
        assertEquals(SeekPlan.Action.SKIP_FORWARD, plan.action());
        assertEquals(SeekPlan.DEFAULT_TOLERANCE_MS + 1L, plan.skipMs());
    }

    /** 目标在当前之后很远（卡顿、漏包）：向前解码丢弃，源不重建。 */
    @Test
    public void farForwardSkipsForward() {
        SeekPlan plan = SeekPlan.decide(5_000L, 65_000L);
        assertEquals(SeekPlan.Action.SKIP_FORWARD, plan.action());
        assertEquals(60_000L, plan.skipMs());
        assertEquals(65_000L, plan.targetMs());
    }

    /** 目标远在当前之前（别人重播/切歌/拖回）：没有"倒退"，只能重开文件再跳过。 */
    @Test
    public void largeBackwardJumpRequiresRestart() {
        SeekPlan plan = SeekPlan.decide(60_000L, 10_000L);
        assertEquals(SeekPlan.Action.RESTART_AND_SKIP, plan.action());
        assertEquals(10_000L, plan.skipMs());
        assertTrue(plan.isSeekNeeded());
    }

    /**
     * 只超前 1ms **不许**重开——实测（S1）这条正是"每 5 秒断一次"的来源：
     * 客户端位置跟真实时间走、目标位置按 tick 累加，落后一点点超前一点点都是常态。
     */
    @Test
    public void tinyBackwardDriftIsIgnored() {
        assertEquals(SeekPlan.Action.NONE, SeekPlan.decide(10_000L, 9_999L).action());
        assertEquals(SeekPlan.Action.NONE, SeekPlan.decide(10_000L, 9_900L).action());
        assertEquals(SeekPlan.Action.NONE, SeekPlan.decide(10_000L, 9_000L).action());
    }

    /** 超前到重开门槛（2 秒）以外才动手：那时已经能听出"两边不是同一句"。 */
    @Test
    public void largeBackwardDriftRestarts() {
        assertEquals(SeekPlan.Action.RESTART_AND_SKIP, SeekPlan.decide(10_000L, 7_000L).action());
        assertEquals(SeekPlan.Action.NONE,
            SeekPlan.decide(10_000L, 10_000L - SeekPlan.RESTART_TOLERANCE_MS).action());
    }

    @Test
    public void negativeInputsAreTreatedAsZero() {
        assertEquals(SeekPlan.Action.NONE, SeekPlan.decide(0L, -5_000L).action());
        SeekPlan plan = SeekPlan.decide(-3_000L, 0L);
        assertEquals(SeekPlan.Action.NONE, plan.action());
    }

    /** 容差 0 = 必须精确：差 1ms 就动。给"管理员强制对齐"留的入口。 */
    @Test
    public void zeroToleranceIsExact() {
        assertEquals(SeekPlan.Action.NONE, SeekPlan.decide(1_000L, 1_000L, 0L).action());
        assertEquals(SeekPlan.Action.SKIP_FORWARD, SeekPlan.decide(1_000L, 1_001L, 0L).action());
    }

    /** 估算停顿：60 秒的跳过在 20 倍解码速度下约 3 秒——这种要提示"正在对齐…"。 */
    @Test
    public void estimatesSilenceForLongSkip() {
        SeekPlan plan = SeekPlan.decide(0L, 60_000L);
        assertEquals(3_000L, plan.estimatedSkipMillis());
        assertTrue(plan.isNoticeable());
    }

    @Test
    public void shortSkipIsNotNoticeable() {
        // 容差外一点点：1000ms 的跳过 → 50ms 停顿，人耳几乎无感
        SeekPlan plan = SeekPlan.decide(0L, 1_000L);
        assertEquals(50L, plan.estimatedSkipMillis());
        assertFalse(plan.isNoticeable());
    }

    @Test
    public void toStringIsDiagnosable() {
        String text = SeekPlan.decide(0L, 30_000L).toString();
        assertTrue(text.contains("SKIP_FORWARD"));
        assertTrue(text.contains("30000ms"));
    }

    // ---------------------------------------------------------------- 起播点保护

    /** 正常位置原样返回。 */
    @Test
    public void restartTargetKeepsNormalPosition() {
        assertEquals(1_000L, SeekPlan.restartTarget(1_000L, 60_000L));
        assertEquals(0L, SeekPlan.restartTarget(0L, 60_000L));
    }

    /** 落在结尾保护区（500ms 内）：从头播，别"建源即播完"。 */
    @Test
    public void restartTargetSnapsToZeroNearEnd() {
        assertEquals(0L, SeekPlan.restartTarget(59_600L, 60_000L));
        assertEquals(0L, SeekPlan.restartTarget(60_000L, 60_000L));
        assertEquals(0L, SeekPlan.restartTarget(99_999L, 60_000L));
        // 保护区外一点点仍按原样
        assertEquals(59_000L, SeekPlan.restartTarget(59_000L, 60_000L));
    }

    /** 时长未知（还没扫到）时不猜，原样返回——猜成 0 会把正常的晚到对齐也毁掉。 */
    @Test
    public void restartTargetPassesThroughWhenDurationUnknown() {
        assertEquals(45_000L, SeekPlan.restartTarget(45_000L, 0L));
        assertEquals(45_000L, SeekPlan.restartTarget(45_000L, -5L));
    }

    @Test
    public void restartTargetClampsNegative() {
        assertEquals(0L, SeekPlan.restartTarget(-1_000L, 60_000L));
    }
}
