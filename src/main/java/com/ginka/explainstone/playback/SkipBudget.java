package com.ginka.explainstone.playback;

/**
 * 把"一段 PCM 字节"换算成时长（毫秒）。
 *
 * <p>只服务一件事：对账判定"本机落后服务端太多"时，要从流里解码丢弃对应时长
 * （决策 W 要求**不重建声源**）。丢多少块、每块多长，得有个换算。
 *
 * <p>纯算术，不碰 OpenAL，也不认识 Minecraft 类型——可以脱离游戏断言边界。
 */
public final class SkipBudget {

    private SkipBudget() {
    }

    /**
     * @param bytes      16 位 PCM 的字节数（JOrbis 输出固定是 16 位）
     * @param channels   声道数（1 或 2）
     * @param sampleRate 采样率（Hz）
     * @return 这段数据对应的毫秒数；参数非法时返回 0（宁可少丢，也不要把进度算飞）
     */
    public static long millisOf(int bytes, int channels, int sampleRate) {
        if (bytes <= 0 || channels <= 0 || sampleRate <= 0) {
            return 0L;
        }
        return (long) bytes * 1000L / ((long) channels * 2L * (long) sampleRate);
    }
}
