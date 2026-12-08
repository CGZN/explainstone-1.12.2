package com.ginka.explainstone.playback;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link PlaybackState} 的两个判据：出声与"有没有进度"。
 *
 * <p>这里钉的是 4.3.11 修掉那个 bug 的**唯一依据**：界面底部"正在播放：X"这句原来只要
 * {@code current} 落在列表范围内就念曲名，而停止时服务端把下标归零（{@code tile.stop()}），
 * 于是从未播放 / 刚停止都成了"正在播放：第一首"。现在改成先问 {@link PlaybackState#hasProgress()}，
 * 所以这个方法的语义（**停止没有进度、暂停与播放有**）必须被守住。
 */
public class PlaybackStateTest {

    @Test
    public void onlyPlayingIsAudible() {
        assertTrue(PlaybackState.PLAYING.isAudible());
        // 暂停是"有进度但没声音"，停止两者都没有
        assertFalse(PlaybackState.PAUSED.isAudible());
        assertFalse(PlaybackState.STOPPED.isAudible());
    }

    @Test
    public void stoppedHasNoProgressButPausedKeepsIt() {
        assertFalse(PlaybackState.STOPPED.hasProgress());
        assertTrue(PlaybackState.PAUSED.hasProgress());
        assertTrue(PlaybackState.PLAYING.hasProgress());
    }

    @Test
    public void outOfRangeOrdinalsFallBackToStopped() {
        // 坏包 / 旧存档的越界值一律当停止，不抛异常（界面据此不念曲名）
        assertTrue(PlaybackState.STOPPED == PlaybackState.byOrdinal(-1));
        assertTrue(PlaybackState.STOPPED == PlaybackState.byOrdinal(99));
    }
}
