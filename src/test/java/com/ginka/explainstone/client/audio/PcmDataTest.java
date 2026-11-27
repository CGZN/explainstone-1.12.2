package com.ginka.explainstone.client.audio;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** {@link PcmData} 只是"时长 + 峰值"的载体，没有样本可丢（0.8.8 起）。 */
public class PcmDataTest {

    @Test
    public void framesAndSeconds() {
        PcmData pcm = PcmData.summary(2, 44100, 441000, 0.5f);
        assertEquals(441000, pcm.frames());
        assertEquals(10.0f, pcm.seconds(), 1.0E-4f);
    }

    @Test
    public void negativeFrameCountClamped() {
        assertEquals(0, PcmData.summary(2, 44100, -5, 0.5f).frames());
    }

    @Test
    public void zeroSampleRateMeansZeroSeconds() {
        assertEquals(0f, PcmData.summary(2, 0, 100, 0.5f).seconds(), 0f);
    }
}
