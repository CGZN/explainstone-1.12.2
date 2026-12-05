package com.ginka.explainstone.logic;

/**
 * 一个 tick 内的配额窗口：同一 tick 里最多放行多少个单位，下一次 tick 自动重置。
 *
 * <p>用途是给"一个网络包换一次磁盘 IO"的路径（分片收发）装一道闸：正常客户端的行为是
 * **收一片才要下一片**，一台设备一个在途请求，几十片每 tick 是不可能的；但服务端从来不知道
 * 对面是不是正常客户端——一个改过的客户端可以按网络速度无限要片，于是磁盘 IO 变成
 * "网络速度决定的随机读"，全服跟着卡。这道闸把上界收回到一个常数。
 *
 * <p>纯逻辑、无依赖，可以直接单测。
 */
public final class TickAllowance {

    /** 同一 tick 内允许的单位数。 */
    private final int limit;
    /** 本 tick 已用掉的单位数。 */
    private int used;
    /** 当前窗口标识（调用方给的 tick 号）；{@link Long#MIN_VALUE} = 还没用过。 */
    private long window = Long.MIN_VALUE;

    public TickAllowance(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须 > 0: " + limit);
        }
        this.limit = limit;
    }

    /**
     * 申请 {@code units} 个单位。
     *
     * <p>{@code now} 与上一次不同就视为新窗口（**允许跳号**：调用方可能跨了很多 tick 才来
     * 问一次，中间那些 tick 的额度本来也用不上）。
     *
     * @return true = 额度够，已扣减；false = 本 tick 用完了，调用方应当放弃这一次
     */
    public boolean take(int units, long now) {
        if (units <= 0) {
            return true;
        }
        if (now != window) {
            window = now;
            used = 0;
        }
        if (used + units > limit) {
            return false;
        }
        used += units;
        return true;
    }

    /** 本 tick 还剩多少（排障用）。 */
    public int remaining(long now) {
        if (now != window) {
            return limit;
        }
        return Math.max(0, limit - used);
    }

    public int limit() {
        return limit;
    }
}
