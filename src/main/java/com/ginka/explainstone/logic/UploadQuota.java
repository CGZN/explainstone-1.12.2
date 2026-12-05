package com.ginka.explainstone.logic;

/**
 * 上传配额的**唯一出处**：每人 200 MiB / 50 首。
 *
 * <p>为什么单独一个类（与 {@link TransferLimits} 同一个理由）：这两个数字同时被两端用到——
 * 服务端决定"收不收"（{@code UploadStore}），客户端决定"队列还能不能再排一首"（{@code Uploader}）。
 * 客户端要是自己写一份字面量，调额度的那天就会变成"界面说能排、服务端逐首拒收"，
 * 玩家看到的是排在队里的一首首挨个失败。所以**数只有一处**，判定也只有一处。
 *
 * <p><b>纯算术，不引用任何 Minecraft 类型</b>，也不碰磁盘。
 */
public final class UploadQuota {

    /** 每人累计字节上限（200 MiB）。 */
    public static final long PER_PLAYER_BYTES = 200L * 1024L * 1024L;
    /** 每人曲目数上限。 */
    public static final int PER_PLAYER_TRACKS = 50;

    /** 还能不能收下这一首。 */
    public enum Verdict {
        /** 收得下。 */
        FITS,
        /** 加上这首会超过字节上限。 */
        BYTES,
        /** 加上这首会超过曲目数上限。 */
        TRACKS
    }

    private UploadQuota() {
    }

    /**
     * 已经占用的（{@code heldBytes} / {@code heldTracks}）之外，还能不能再加一首 {@code addBytes}。
     *
     * <p>顺序与服务端一致（先判字节、再判首数）：两处提示同一套口径，玩家先看到的那一条就是真正拦下他的那一条。
     */
    public static Verdict admit(long heldBytes, int heldTracks, long addBytes) {
        if (heldBytes + Math.max(0L, addBytes) > PER_PLAYER_BYTES) {
            return Verdict.BYTES;
        }
        if (heldTracks + 1 > PER_PLAYER_TRACKS) {
            return Verdict.TRACKS;
        }
        return Verdict.FITS;
    }
}
