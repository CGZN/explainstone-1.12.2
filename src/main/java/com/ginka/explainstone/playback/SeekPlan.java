package com.ginka.explainstone.playback;

/**
 * "要不要把声源挪到某个位置"的判定（决策 W 的对账分级）。
 *
 * <p>背景：服务端每 5 秒给一次权威进度，客户端每秒会收到很多次心跳级的数字变化。**每次都对账就
 * seek 一次，听感上是持续性的"咔"**——这正是 0.7.6 那种"看起来准了、实际更难听"的坑。
 * 所以把判定抽出来：
 *
 * <table>
 *   <tr><th>情况</th><th>动作</th></tr>
 *   <tr><td>目标在当前位置**之前**</td><td>{@code RESTART_AND_SKIP}（只能重开文件从头跳过）</td></tr>
 *   <tr><td>目标在之后，但差距 ≤ 容差</td><td>{@code NONE}（只改界面数字）</td></tr>
 *   <tr><td>目标在之后，差距 &gt; 容差</td><td>{@code SKIP_FORWARD}（解码丢弃）</td></tr>
 * </table>
 *
 * <p>纯逻辑，不碰 OpenAL——真正的 seek 由引擎执行，这里只回答"值不值得"。
 */
public final class SeekPlan {

    /** 默认容差 750ms：人耳能听出 100ms 级的不同步，但每隔几秒一次的 100ms 回归没人注意，而 seek 的代价是明显停顿。 */
    public static final long DEFAULT_TOLERANCE_MS = 750L;

    /** 解码速度的规划用常量：JOrbis 在开发机上约 20 倍实时。
     *
     * <p>它只用来**估算**"跳 3 分钟要静音多久"（R2 出口要量这个数），不参与播放决策。
     * 实测若差太多，改这里并更新 PLAN 5.6。
     */
    public static final int DECODE_SPEED_FACTOR = 20;

    /** 起播点离曲末小于这个距离时，改从 0 开始（见 {@link #restartTarget}）。 */
    public static final long TAIL_GUARD_MS = 500L;

    public enum Action {
        /** 不动声源。 */
        NONE,
        /** 当前源继续，向前解码丢弃 {@code skipMs}。 */
        SKIP_FORWARD,
        /** 目标在当前之前：必须重开文件，再解码丢弃 {@code skipMs}。 */
        RESTART_AND_SKIP
    }

    private final Action action;
    private final long targetMs;
    private final long skipMs;

    private SeekPlan(Action action, long targetMs, long skipMs) {
        this.action = action;
        this.targetMs = targetMs;
        this.skipMs = skipMs;
    }

    public static SeekPlan decide(long enginePositionMs, long targetMs) {
        return decide(enginePositionMs, targetMs, DEFAULT_TOLERANCE_MS);
    }

    /**
     * 结尾保护区：目标离曲末不到 500ms 时，干脆从头开始。
     *
     * <p><b>为什么需要它</b>：0.8.0 R2 的首个实测 bug——第一次点播放没声音，去列表里取消再勾选
     * 一下就有了。排查下来是"建源时给的起播位置落在了曲末"：源建出来立刻播完，之后没有任何东西
     * 会重建它，于是就静音到玩家手动改列表为止（改列表会让组被回收重建）。
     *
     * <p>与其纠缠"那个位置是怎么算错的"，不如先立一条规则：**如果起播点已经在结尾附近，
     * 从头播比从结尾播更有用**。差 500ms 的位置对齐远不如"有声音"重要。
     *
     * @param targetMs   想从哪里开始
     * @param durationMs 曲目时长；0/负数表示未知，此时原样返回
     */
    public static long restartTarget(long targetMs, long durationMs) {
        long safe = Math.max(0L, targetMs);
        if (durationMs > 0L && safe >= durationMs - TAIL_GUARD_MS) {
            return 0L;
        }
        return safe;
    }

    /**
     * @param enginePositionMs 本设备声源现在的位置（听到哪了）
     * @param targetMs         服务端认为应该在哪
     * @param toleranceMs      允许不动的偏差；<=0 表示"必须精确"
     */
    public static SeekPlan decide(long enginePositionMs, long targetMs, long toleranceMs) {
        long safeTarget = Math.max(0L, targetMs);
        long safeEngine = Math.max(0L, enginePositionMs);
        long tolerance = Math.max(0L, toleranceMs);

        if (safeTarget < safeEngine) {
            // 往回退：AL 的源没有"倒退"，只能关掉重开、解码丢弃到目标
            return new SeekPlan(Action.RESTART_AND_SKIP, safeTarget, safeTarget);
        }
        long diff = safeTarget - safeEngine;
        if (diff <= tolerance) {
            return new SeekPlan(Action.NONE, safeTarget, 0L);
        }
        return new SeekPlan(Action.SKIP_FORWARD, safeTarget, diff);
    }

    public Action action() {
        return action;
    }

    public long targetMs() {
        return targetMs;
    }

    /** 需要解码丢弃多少毫秒的音频。 */
    public long skipMs() {
        return skipMs;
    }

    public boolean isSeekNeeded() {
        return action != Action.NONE;
    }

    /** 估算这次 seek 会让声音停顿多久（毫秒）。用于决定要不要在界面写"正在对齐…"。 */
    public long estimatedSkipMillis() {
        if (skipMs <= 0L) {
            return 0L;
        }
        return skipMs / DECODE_SPEED_FACTOR;
    }

    /** 估算停顿超过这个阈值，界面就该给个提示，而不是安静地等。 */
    public boolean isNoticeable() {
        return estimatedSkipMillis() > 200L;
    }

    @Override
    public String toString() {
        return "SeekPlan{" + action + ", target=" + targetMs + "ms, skip=" + skipMs + "ms}";
    }
}
