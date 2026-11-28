package com.ginka.explainstone.playback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 时间轴的不变量。核心那条：**暂停多久都不丢进度，续播回到同一位置**。
 *
 * <p>0.7.x 做不到这条（A1 不能 seek，暂停=停止），于是"暂停后再播回到曲首"被写进决策 M 当规则。
 * 0.8.0 改 A3 之后它变成必须守住的行为，所以用测试钉住，而不是靠验收时人肉听。
 */
public class PlaybackTimelineTest {

    /** 一个"已经有世界时间"的时刻，避免和"锚点 0 = 缺失"的哨兵混淆。 */
    private static final long T0 = 10000L;

    private static PlaybackTimeline playing(long nowTick, long durationMs) {
        PlaybackTimeline timeline = new PlaybackTimeline();
        timeline.setDurationMs(durationMs);
        timeline.play(nowTick);
        return timeline;
    }

    @Test
    public void stoppedHasNoProgress() {
        PlaybackTimeline timeline = new PlaybackTimeline();
        assertEquals(PlaybackState.STOPPED, timeline.state());
        assertEquals(0L, timeline.elapsedAt(T0));
        assertEquals(0L, timeline.elapsedAt(T0 + 1000L));
    }

    @Test
    public void playingAdvancesFiftyMillisPerTick() {
        PlaybackTimeline timeline = playing(T0, 0L);
        assertEquals(0L, timeline.elapsedAt(T0));
        assertEquals(500L, timeline.elapsedAt(T0 + 10L));
        assertEquals(30_000L, timeline.elapsedAt(T0 + 600L));
    }

    /** 暂停：进度冻结在暂停那一刻，之后过多久都不变。 */
    @Test
    public void pauseFreezesProgress() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.pause(T0 + 120L); // 6 秒

        assertEquals(PlaybackState.PAUSED, timeline.state());
        assertEquals(6000L, timeline.elapsedAt(T0 + 120L));
        assertEquals(6000L, timeline.elapsedAt(T0 + 120L + 20_000L));
    }

    /** 续播：从暂停点继续，**不是**从头。 */
    @Test
    public void resumeContinuesFromPausePosition() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.pause(T0 + 120L);       // 6.000s
        long resumeAt = T0 + 5000L;
        timeline.play(resumeAt);         // 过了 4 分钟才点播放

        assertEquals(6000L, timeline.elapsedAt(resumeAt));
        assertEquals(7000L, timeline.elapsedAt(resumeAt + 20L)); // 再放 1 秒
    }

    /** 已在播时再点播放：幂等，锚点不动（否则每次点都像"重置进度"）。 */
    @Test
    public void playWhilePlayingIsIdempotent() {
        PlaybackTimeline timeline = playing(T0, 0L);
        long elapsed = timeline.elapsedAt(T0 + 100L);
        timeline.play(T0 + 100L);
        assertEquals(elapsed, timeline.elapsedAt(T0 + 100L));
        assertEquals(T0, timeline.anchorTick());
    }

    /** 停止：进度归零，但**列表位置不动**（回第一首是服务端动作的事）。 */
    @Test
    public void stopResetsProgressButKeepsIndex() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.selectTrack(3, T0);
        timeline.play(T0);
        timeline.pause(T0 + 100L);
        timeline.stop();

        assertEquals(PlaybackState.STOPPED, timeline.state());
        assertEquals(0L, timeline.elapsedAt(T0 + 100L));
        assertEquals(3, timeline.currentIndex());
        assertEquals(PlaybackTimeline.NO_ANCHOR, timeline.anchorTick());
    }

    @Test
    public void selectTrackResetsProgressAndDuration() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.play(T0 + 500L);
        timeline.selectTrack(2, T0 + 600L);

        assertEquals(2, timeline.currentIndex());
        assertEquals(0L, timeline.elapsedAt(T0 + 600L));
        assertEquals(0L, timeline.durationMs());
    }

    @Test
    public void seekToWhilePlayingKeepsAdvancing() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.seekTo(83_000L, T0 + 400L);

        assertEquals(83_000L, timeline.elapsedAt(T0 + 400L));
        assertEquals(84_000L, timeline.elapsedAt(T0 + 420L));
    }

    @Test
    public void seekToWhilePausedStaysFrozen() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.pause(T0 + 100L);
        timeline.seekTo(45_000L, T0 + 200L);
        assertEquals(45_000L, timeline.elapsedAt(T0 + 900L));
    }

    /** 服务器时间回拨 / 客户端时钟被拽：返回 0，不出现负进度。 */
    @Test
    public void backwardClockClampsToZero() {
        PlaybackTimeline timeline = playing(T0, 0L);
        assertEquals(0L, timeline.elapsedAt(T0 - 500L));
    }

    /** 进度不能超过时长（进度条越界是 0.7.0 的老 bug）。 */
    @Test
    public void elapsedNeverExceedsDuration() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        assertEquals(10_000L, timeline.elapsedAt(T0 + 1000L));
        assertTrue(timeline.isFinishedAt(T0 + 1000L));
    }

    @Test
    public void finishedOnlyWhenPlayingAndDurationKnown() {
        PlaybackTimeline unknown = playing(T0, 0L);
        assertFalse(unknown.isFinishedAt(T0 + 100_000L));

        PlaybackTimeline paused = playing(T0, 10_000L);
        paused.pause(T0 + 300L);
        assertFalse(paused.isFinishedAt(T0 + 100_000L));
    }

    @Test
    public void advanceMovesToNextTrackFromZero() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        assertTrue(timeline.advance(T0 + 300L, 3, false));
        assertEquals(1, timeline.currentIndex());
        assertEquals(0L, timeline.elapsedAt(T0 + 300L));
        assertEquals(0L, timeline.durationMs());
    }

    @Test
    public void advanceAtEndStops() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        timeline.selectTrack(2, T0);
        timeline.play(T0 + 10L);
        assertFalse(timeline.advance(T0 + 400L, 3, false));
        assertEquals(PlaybackState.STOPPED, timeline.state());
        assertEquals(2, timeline.currentIndex());
    }

    @Test
    public void repeatOneStaysOnSameTrack() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        timeline.selectTrack(1, T0);
        timeline.play(T0 + 10L);
        assertTrue(timeline.advance(T0 + 400L, 3, true));
        assertEquals(1, timeline.currentIndex());
        assertEquals(0L, timeline.elapsedAt(T0 + 400L));
    }

    @Test
    public void advanceOnStoppedDoesNothing() {
        PlaybackTimeline timeline = new PlaybackTimeline();
        assertFalse(timeline.advance(T0, 3, true));
        assertEquals(0, timeline.currentIndex());
    }

    /** 对账：状态一致时**不碰进度**（纠偏另算），状态不同才跟随。 */
    @Test
    public void followStateOnlyActsOnRealChanges() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        long before = timeline.elapsedAt(T0 + 200L);

        assertFalse(timeline.followState(PlaybackState.PLAYING, 999_999L, T0 + 200L));
        assertEquals(before, timeline.elapsedAt(T0 + 200L));

        assertTrue(timeline.followState(PlaybackState.PAUSED, 42_000L, T0 + 240L));
        assertEquals(PlaybackState.PAUSED, timeline.state());
        assertEquals(42_000L, timeline.elapsedAt(T0 + 5000L));
    }

    @Test
    public void followStateBackToPlayingUsesServerElapsed() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.followState(PlaybackState.PAUSED, 42_000L, T0 + 100L);
        timeline.followState(PlaybackState.PLAYING, 42_000L, T0 + 200L);

        assertEquals(42_000L, timeline.elapsedAt(T0 + 200L));
        assertEquals(43_000L, timeline.elapsedAt(T0 + 220L));
    }

    @Test
    public void snapshotCapturesMoment() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.selectTrack(1, T0);
        timeline.setDurationMs(200_000L); // 换歌后时长要重新拿到（selectTrack 会清成未知）
        PlaybackTimeline.Snapshot snapshot = timeline.snapshot(T0 + 20L);

        assertEquals(PlaybackState.PLAYING, snapshot.state);
        assertEquals(1, snapshot.currentIndex);
        assertEquals(1000L, snapshot.elapsedMs);
        assertEquals(200_000L, snapshot.durationMs);
    }

    /**
     * 恢复时进度超过已知时长 → 归零。
     *
     * <p>0.8.19 的实测：删掉一首再塞一首，方块把上一首的进度带过来了，新歌一开口就是 1:00。
     * 服务端修了来源（列表变更作废进度），这里再兜一次结果：**从结尾起播等于没声音**。
     */
    @Test
    public void restoreDropsProgressBeyondDuration() {
        PlaybackTimeline timeline = PlaybackTimeline.restore(
            PlaybackState.PLAYING, 0, 120_000L, T0, 60_000L);
        assertEquals(0L, timeline.baseElapsedMs());
    }

    /** 进度在时长之内则原样保留——这条不能误伤"正常续播"。 */
    @Test
    public void restoreKeepsProgressWithinDuration() {
        PlaybackTimeline timeline = PlaybackTimeline.restore(
            PlaybackState.PAUSED, 3, 42_000L, 0L, 240_000L);
        assertEquals(42_000L, timeline.baseElapsedMs());
        assertEquals(3, timeline.currentIndex());
        assertEquals(240_000L, timeline.durationMs());
    }

    /** 时长未知（0）时不猜：进度按原样保留，交给起播时的结尾保护区去处理。 */
    @Test
    public void restoreKeepsProgressWhenDurationUnknown() {
        PlaybackTimeline timeline = PlaybackTimeline.restore(
            PlaybackState.PLAYING, 0, 120_000L, T0, 0L);
        assertEquals(120_000L, timeline.baseElapsedMs());
    }

    /** 三态的 byte 值要稳定：NBT 与网络包都按 ordinal 走。 */
    @Test
    public void stateOrdinalsAreStable() {        assertEquals(PlaybackState.STOPPED, PlaybackState.byOrdinal(0));
        assertEquals(PlaybackState.PLAYING, PlaybackState.byOrdinal(1));
        assertEquals(PlaybackState.PAUSED, PlaybackState.byOrdinal(2));
        assertEquals(PlaybackState.STOPPED, PlaybackState.byOrdinal(7));
        assertEquals(PlaybackState.STOPPED, PlaybackState.byOrdinal(-1));
        assertTrue(PlaybackState.PLAYING.isAudible());
        assertFalse(PlaybackState.PAUSED.isAudible());
        assertTrue(PlaybackState.PAUSED.hasProgress());
        assertFalse(PlaybackState.STOPPED.hasProgress());
    }
}
