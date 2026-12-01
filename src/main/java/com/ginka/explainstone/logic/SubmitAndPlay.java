package com.ginka.explainstone.logic;

import java.util.List;

/**
 * 「提交并播放」该做什么（U21）：覆盖列表、只播放、还是拒收。
 *
 * <p><b>为什么这是个独立的小类</b>：三条分支各对应一条验收判据，而它们全都能在拿到
 * 服务端状态之后判定——把这层判断抽成纯逻辑，就能用单测锁住，不必为了试"勾选与列表一致
 * 时到底覆盖没覆盖"去开游戏。
 *
 * <p><b>判断为什么在服务端</b>：客户端手里的列表是快照，可能滞后（方块实体的 NBT 同步会
 * 整份重置，D.21）。拿滞后的副本去比"和现有列表一致吗"，结果是"该覆盖时没覆盖"——
 * 玩家明明改了勾选，服务端却按普通播放置之不理，列表还是旧的。
 *
 * <p><b>比较的是清洗之后的名字</b>：{@code incoming} 应当在 {@code TrackListPayload.parse}
 * 之后（去重、限长、非法名已剔），{@code current} 是方块实体里存的那份，两者同为清洗结果，
 * 字面相等才算"一致"。
 */
public final class SubmitAndPlay {

    /** 三种结果，与界面上的三条判据一一对应。 */
    public enum Decision {
        /** 列表不同 → 写列表 + 从第一首开头播。 */
        COVER,
        /**
         * 列表完全一致 → **不写列表**，等同点一次「播放」。
         *
         * <p>这一条不是省钱，是防误伤：玩家打开界面什么都没改、手滑点了「提交并播放」，
         * 若照样覆盖一遍，正在播的那一首会被打断重来（展台上就是全场断一次）。
         * 不写列表顺带保住了 {@code configured}：只有 {@code setTracksAndPlay} 会把它刷成 true，
         * 手滑点一下的人不会被记成"改过配置"。
         *
         * <p><b>「最后一个操作者」保不住</b>：归属写入在动作分派<b>之前</b>执行
         * （{@code PacketSpeakerAction} 的 {@code handle} 里，switch 之前那几行），只排除 {@code REQUEST_STATE} /
         * {@code QUERY} / {@code REPORT_DURATION} 三个只读动作，动作 14 不在排除名单里。
         * 所以点完之后状态行走会显示"（X 操作）"。这是**有意**的——手滑点一下也算你动过它，
         * 与点「播放」同性质；别把它当成这个分支的副作用去"修"。
         */
        PLAY_ONLY,
        /**
         * 空勾选 → 拒收。
         *
         * <p>「提交并播放」的空列表等于"清空并播放"，没人想要这个结果；界面上按钮是灰的，
         * 但服务端不能指望客户端守规矩（伪造包 / 老客户端）。
         */
        EMPTY
    }

    private SubmitAndPlay() {
    }

    public static Decision decide(List<String> incoming, List<String> current) {
        if (incoming == null || incoming.isEmpty()) {
            return Decision.EMPTY;
        }
        if (incoming.equals(current)) {
            return Decision.PLAY_ONLY;
        }
        return Decision.COVER;
    }
}
