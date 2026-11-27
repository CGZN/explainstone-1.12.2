package com.ginka.explainstone.client.audio;

/**
 * 曲目元信息的载体：**只有峰值与时长，没有样本**。
 *
 * <p>0.8.0 之后解码归 {@link OggStream} 流式做，这里只回答两个问题：
 * 增益预算要多大的峰值（{@link #peak}）、这一首多长（{@link #seconds}）。
 * 0.7.x 那套"整段样本 + {@code discardSamples()}"的路径已删除——留着它只会让人
 * 以为还能拿到 PCM（D.22 的清理）。
 */
public final class PcmData {

    public final int channels;
    public final int sampleRate;
    /** 每声道采样帧数。 */
    public final int frameCount;
    /**
     * 峰值幅度，归一化到 0..1（满量程 = 1.0）。
     *
     * <p>多声源做增益预算时要用它：真正的削顶点取决于素材本身有多响，而不是固定的 1.0 增益。
     */
    public final float peak;

    private PcmData(int channels, int sampleRate, int frameCount, float peak) {
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.frameCount = Math.max(0, frameCount);
        this.peak = peak;
    }

    /** 由扫描结果构造（唯一入口）。 */
    public static PcmData summary(int channels, int sampleRate, int frameCount, float peak) {
        return new PcmData(channels, sampleRate, frameCount, peak);
    }

    public int frames() {
        return frameCount;
    }

    public float seconds() {
        return sampleRate > 0 ? (float) frameCount / sampleRate : 0f;
    }
}
