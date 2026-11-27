package com.ginka.explainstone.playback;

/**
 * 播放的三态（决策 Q）。
 *
 * <p>为什么是三个而不是"播放中/未播放 + 暂停标记"：0.7.x 用 {@code playing=false} 同时表示
 * "停止"和"暂停"，靠另一个人 {@code Paused} 字段区分，结果两者一错就整场对不上——
 * 玩家看到"已暂停"却还在响、或者"播放中"却没声音。三态把这件事变成一个不可能写错的值。
 *
 * <p>{@code PAUSED} 与 {@code STOPPED} 的关键差别：**前者保留进度**（{@code baseElapsedMs}），
 * 后者归零。
 */
public enum PlaybackState {

    /** 未播放，进度为 0。 */
    STOPPED,
    /** 正在播，进度随时间前进。 */
    PLAYING,
    /** 暂停，进度冻结在暂停那一刻。 */
    PAUSED;

    /** 是否应该发出声音。只有 PLAYING 会建声源。 */
    public boolean isAudible() {
        return this == PLAYING;
    }

    /** 三态之间的"有进度"判断：暂停和播放都有，停止没有。 */
    public boolean hasProgress() {
        return this != STOPPED;
    }

    /** 存档/网络里的 byte 值（0/1/2）。越界一律当 STOPPED，不抛异常。 */
    public static PlaybackState byOrdinal(int ordinal) {
        PlaybackState[] values = values();
        if (ordinal < 0 || ordinal >= values.length) {
            return STOPPED;
        }
        return values[ordinal];
    }
}
