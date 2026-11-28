package com.ginka.explainstone.client.audio;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 峰值计算（纯函数）。它决定增益预算的归一化系数：
 * 算小了 → 安静素材被压死；算大了 → 母带级素材一放就削顶。
 */
public class PeakScannerTest {

    private static final float EPS = 1e-3F;

    private static byte[] pcm16(short... samples) {
        byte[] data = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            data[i * 2] = (byte) (samples[i] & 0xFF);
            data[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xFF);
        }
        return data;
    }

    @Test
    public void fullScaleIsOne() {
        byte[] data = pcm16((short) 0, Short.MIN_VALUE);
        assertEquals(1.0F, PeakScanner.peakOf(data, data.length), EPS);
    }

    @Test
    public void quietMaterialKeepsItsPeak() {
        byte[] data = pcm16((short) 1474, (short) -1474);
        assertEquals(1474f / 32768f, PeakScanner.peakOf(data, data.length), EPS);
    }

    @Test
    public void silenceFallsBackToTinyPeak() {
        byte[] data = pcm16((short) 0, (short) 0);
        assertEquals(1.0E-4F, PeakScanner.peakOf(data, data.length), 1e-9F);
    }

    /** 只算到 length：最后一块通常不满，不能把缓冲区尾部的垃圾算进峰值。 */
    @Test
    public void respectsLengthBound() {
        byte[] data = pcm16((short) 100, (short) 20000);
        assertEquals(100f / 32768f, PeakScanner.peakOf(data, 2), EPS);
        assertEquals(20000f / 32768f, PeakScanner.peakOf(data, 4), EPS);
    }
}
