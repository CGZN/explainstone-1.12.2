package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 队列准入的那点算术：**都传完之后不超配额**。
 *
 * <p>这一条判错的两个方向都很难看：太松 → 排进去的挨个被服务端拒收；太紧 → 明明还能传却排不进队。
 * 所以边界（正好等于上限）单独成条。
 */
public class UploadQuotaTest {

    private static final long MB = 1024L * 1024L;

    @Test
    public void fitsWhenThereIsRoom() {
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(0L, 0, 5L * MB));
    }

    @Test
    public void exactlyAtTheByteLimitStillFits() {
        // 服务端判的是 used + total > limit，等于上限是收的；这边必须同一套口径
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES - 5L * MB, 1, 5L * MB));
    }

    @Test
    public void oneByteOverIsRefused() {
        assertEquals(UploadQuota.Verdict.BYTES,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES - 5L * MB, 1, 5L * MB + 1L));
    }

    @Test
    public void lastTrackStillFits() {
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(0L, UploadQuota.PER_PLAYER_TRACKS - 1, 1L));
    }

    @Test
    public void oneTrackTooManyIsRefused() {
        assertEquals(UploadQuota.Verdict.TRACKS,
            UploadQuota.admit(0L, UploadQuota.PER_PLAYER_TRACKS, 1L));
    }

    @Test
    public void bytesAreJudgedBeforeTracks() {
        // 两边都满时先报哪一条：与服务端一致，先字节——玩家先看到的就是真正拦下他的那一条
        assertEquals(UploadQuota.Verdict.BYTES,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES, UploadQuota.PER_PLAYER_TRACKS, 1L));
    }

    @Test
    public void negativeSizeCountsAsZero() {
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES, 0, -1L));
    }
}
