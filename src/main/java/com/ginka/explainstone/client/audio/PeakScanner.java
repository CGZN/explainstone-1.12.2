package com.ginka.explainstone.client.audio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * 只算"时长 + 峰值"，不保留样本。
 *
 * <p>增益预算需要每首素材的峰值（{@link com.ginka.explainstone.logic.GainBudget} 按峰值归一，
 * 否则安静的素材永远放不响、母带级素材一放就削顶），服务端还需要时长做曲末推进。
 * 这两件事都**不需要留下 PCM**。
 *
 * <p>0.7.1 的做法是"整段解码 → 算峰值 → discardSamples"，峰值内存一首 53MB；
 * 这里改成流式扫一遍，峰值内存只有一块 16KB。同一首歌扫一次约 0.2–0.5 秒，仍在后台线程做
 * （见 {@link PcmCache}），但不再有"解码到一半堆爆掉"的风险。
 */
public final class PeakScanner {

    private static final int SCAN_CHUNK = 16 * 1024;

    private PeakScanner() {
    }

    /**
     * 一段交错 16bit PCM 的峰值（0..1）。全静音返回 1e-4 而不是 0——上层拿它当除数算可用增益。
     *
     * <p>抽成静态方法是为了能单测：峰值算错的表现是"安静的素材被压死 / 母带级素材一放就劈"。
     */
    public static float peakOf(byte[] buffer, int length) {
        int peak = 0;
        for (int i = 0; i + 1 < length; i += 2) {
            int sample = (short) ((buffer[i] & 0xFF) | (buffer[i + 1] << 8));
            int abs = sample < 0 ? -sample : sample;
            if (abs > peak) {
                peak = abs;
            }
        }
        return peak <= 0 ? 1.0E-4f : peak / 32768.0f;
    }

    public static PcmData scan(File file) throws IOException {
        return scan(Files.readAllBytes(file.toPath()));
    }

    public static PcmData scan(byte[] ogg) throws IOException {
        VorbisStreamReader reader = new VorbisStreamReader(ogg);
        byte[] buffer = new byte[SCAN_CHUNK];
        float peak = 0f;
        long bytes = 0L;
        while (true) {
            int read = reader.read(buffer);
            if (read < 0) {
                break;
            }
            peak = Math.max(peak, peakOf(buffer, read));
            bytes += read;
        }
        int frames = reader.channels > 0 ? (int) (bytes / (2L * reader.channels)) : 0;
        return PcmData.summary(reader.channels, reader.sampleRate, frames, peak);
    }
}
