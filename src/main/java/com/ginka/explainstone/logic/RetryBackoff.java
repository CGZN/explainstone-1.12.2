package com.ginka.explainstone.logic;

/**
 * 失败重试的退避表（纯逻辑，不碰 Minecraft，单测直接调）。
 *
 * <p>要解决的问题：自动取回是**引擎每 tick 都会再问一次**的，如果失败后的冷却是个常数，
 * 一首始终失败（服务端 store 里的文件坏了、中间设备在丢片）的歌就会形成
 * 「每 10 秒重下一次整首」——32 MiB 的歌等于持续吃掉一两条宽带，而且每次都从第 0 片开始写盘。
 *
 * <p>规则：
 * <ul>
 *   <li>连续失败第 1 次就按基础冷却等；之后每再失败一次翻倍；</li>
 *   <li>封顶 {@link #MAX_BACKOFF_TICKS}（5 分钟），不让退避无限增长到"实际上再也不重试"；</li>
 *   <li>到 {@link #MAX_AUTO_RETRIES} 次就**停手**：此后只有玩家手动 {@code /es reload}
 *       或换曲目才会再试（把"一直重试"变成有限次，这是这一条存在的核心意义）。</li>
 * </ul>
 *
 * <p>成功一次即清零（由调用方 {@code FAILURES.remove}），所以"偶尔失败"不会累积成停手。
 */
public final class RetryBackoff {

    /** 连续失败到几次就停止自动重试。6 次按下面的退避约等于 10+20+40+80+160+300 秒。 */
    public static final int MAX_AUTO_RETRIES = 6;

    /** 失败一次的基础冷却（tick）：10 秒。 */
    public static final int BASE_TICKS = 200;

    /** 退避上限（tick）：5 分钟（20 tick × 300 秒）。 */
    public static final int MAX_BACKOFF_TICKS = 20 * 300;

    private RetryBackoff() {
    }

    /**
     * 第 {@code failures} 次连续失败之后该等多久（tick）。
     *
     * @param failures 已经连续失败的次数，从 1 开始；小于 1 当作 1
     */
    public static int delayTicks(int failures) {
        int steps = failures <= 1 ? 0 : failures - 1;
        long delay = BASE_TICKS;
        for (int i = 0; i < steps && delay < MAX_BACKOFF_TICKS; i++) {
            delay *= 2L;
        }
        return (int) Math.min(delay, (long) MAX_BACKOFF_TICKS);
    }

    /** 已经失败到这个次数，就不该再自动重试了。 */
    public static boolean exhausted(int failures) {
        return failures >= MAX_AUTO_RETRIES;
    }
}
