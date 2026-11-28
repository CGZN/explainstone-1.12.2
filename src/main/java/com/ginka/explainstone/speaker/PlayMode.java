package com.ginka.explainstone.speaker;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 播放模式。
 *
 * <p>0.12.8 起简单界面**右上角有模式按钮**，点一下在 {@link #ACTIVE} 这两项之间切
 * （顺序播放 ⇄ 单曲循环，`/es mode` 同样可设）。
 *
 * <p><b>{@link #SHUFFLE} 自 0.12.10 起在代码层面关闭</b>（决策 BL）：现在的实现是
 * "每端各自 {@code Math.random()} 取下一首"，多端必然各播各的，与"服务端权威、所有人
 * 听同一首"直接冲突；单机下也没有"上一首"可回。{@link #sanitize} 把存档里残留的
 * {@code shuffle} 与网络上传来的 {@code shuffle} 一律折回 {@link #SEQUENCE}，命令也拒收。
 * 枚举常量保留，是为了让旧存档按名字读出来时还能认出这个值（认不出的会被当成 SEQUENCE，
 * 等于悄悄改播放行为），也方便 U16 重做时不改 id。
 *
 * <p>存档与网络都用 {@link #getId()} 的字符串，不用 ordinal：枚举顺序以后可能调整，
 * 而旧存档是按名字读的（见 PLAN 3.4 字段表与决策 I）。
 */
public enum PlayMode {

    /** 按列表顺序播，列表放完即停（曲末由服务端时间轴判定，见 PLAN 决策 N）。 */
    SEQUENCE("sequence"),
    /** 单曲循环。 */
    REPEAT_ONE("repeat_one"),
    /**
     * 随机推进。0.12.10 起<b>不可用</b>（决策 BL，{@link #SHUFFLE_ENABLED} 为 false），
     * 只作为旧存档的识别值保留；U16 会重做成"服务端出顺序、可回上一首"的真随机。
     */
    SHUFFLE("shuffle");

    /** 随机模式当前是否可用；关着时 {@link #sanitize} 会把 SHUFFLE 折回 SEQUENCE（决策 BL）。 */
    public static final boolean SHUFFLE_ENABLED = false;

    /** 界面上允许切换的模式，按切换顺序排列。 */
    public static final List<PlayMode> ACTIVE =
        Collections.unmodifiableList(Arrays.asList(SEQUENCE, REPEAT_ONE));

    private static final PlayMode[] VALUES = values();

    private final String id;

    PlayMode(String id) {
        this.id = id;
    }

    public String getId() {
        return id;
    }

    /** 界面文案走本地化，枚举里不放中文，免得客户端语言切换后仍是中文。 */
    public String getTranslationKey() {
        return "gui.explainstone.mode." + id;
    }

    /** 在 {@link #ACTIVE} 里取下一个；当前值不在 ACTIVE 时回落到第一个。 */
    public PlayMode nextActive() {
        int index = ACTIVE.indexOf(this);
        if (index < 0) {
            return ACTIVE.get(0);
        }
        return ACTIVE.get((index + 1) % ACTIVE.size());
    }

    /**
     * 把"当前不可用"的模式折回默认值。
     *
     * <p>三个入口都要过这一道：存档读出来（{@link #byId}）、网络收到（{@link #byOrdinal}）、
     * 命令/界面设进去（{@code SpeakerTileEntity#setMode}）。只在其中一处拦，另外两处照样能把
     * 方块设成随机——0.12.10 之前的 `/es mode shuffle` 就是这么绕过去的。
     */
    public static PlayMode sanitize(PlayMode mode) {
        if (mode == null) {
            return SEQUENCE;
        }
        if (mode == SHUFFLE && !SHUFFLE_ENABLED) {
            return SEQUENCE;
        }
        return mode;
    }

    /** 存档/网络读数。认不出来就回落 {@link #SEQUENCE}，不让旧数据把方块搞坏。 */
    public static PlayMode byId(String id) {
        if (id != null) {
            for (PlayMode mode : VALUES) {
                if (mode.id.equals(id)) {
                    return sanitize(mode);
                }
            }
        }
        return SEQUENCE;
    }

    /** 网络里用 byte 传 ordinal，服务端与客户端是同一个 jar，顺序一致。 */
    public static PlayMode byOrdinal(int ordinal) {
        return ordinal >= 0 && ordinal < VALUES.length ? sanitize(VALUES[ordinal]) : SEQUENCE;
    }
}
