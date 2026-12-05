package com.ginka.explainstone.logic;

/**
 * 一次上传算不算"这份内容的新提交"。
 *
 * <p>提交者决定这份内容记在谁的配额上（{@link com.ginka.explainstone.media.TrackOwner}），
 * 所以"算不算提交"不能只看"这次上传成功了没有"。同一份内容在服务端可能有三份痕迹：投放口原件、
 * `index.ndjson` 条目、`store/<sha1>.ogg` 实体。**只要有一份还在，就说明这次不是它第一次出现**——
 * 可能是上次删除只删干净了两处，也可能是管理员手动放了原件。这时候把归属记给现在这个上传者，
 * 等于把别人早就在听的内容算到他头上。
 *
 * <p>所以规则是：三处都不存在，才算新提交；否则条目照登（内容确实可用），但归属保持原样。
 *
 * <p>纯逻辑：不碰文件系统，三处的"在不在"由调用方查好传进来。
 */
public final class SubmissionRule {

    private SubmissionRule() {
    }

    /**
     * @param inIndex {@code index.ndjson} 里已有这份内容（同 id）
     * @param inStore {@code store/} 里已有这份内容的实体
     * @param inMusic 投放口里已有同名原件
     * @return 三处都为空 → {@code true}，本次上传是这份内容的首次提交
     */
    public static boolean isFresh(boolean inIndex, boolean inStore, boolean inMusic) {
        return !inIndex && !inStore && !inMusic;
    }
}
