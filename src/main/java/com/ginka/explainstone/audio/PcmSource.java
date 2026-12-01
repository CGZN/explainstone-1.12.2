package com.ginka.explainstone.audio;

/**
 * 一路**解码出来的**交错 16 位 PCM。
 *
 * <p>它只回答三件事：什么格式、下一块在哪、还有没有。编码怎么解（Vorbis / Opus）、
 * 容器怎么读（Ogg 页与包），全都是实现内部的事——播放与"量时长/峰值"两条路都只用这个接口，
 * 所以加一种编码不需要动它们任何一行。
 *
 * <p><b>线程</b>：不是线程安全的，一个实例只在一个线程里用（播放各用自己的解码线程，
 * 分析用后台单线程）。
 */
public interface PcmSource {

    /** 声道数（1 或 2）。 */
    int channels();

    /** 采样率（Hz）。 */
    int sampleRate();

    /**
     * 读一块。已写到 {@code out} 的字节数是 {@code 2 × 声道数 × 帧数}，永远是帧宽的整数倍。
     *
     * @return 实际写入的字节数；{@code -1} 表示流结束
     * @throws RuntimeException 流里的数据解不开（上层按"文件损坏"处理）
     */
    int read(byte[] out);

    /** 释放解码器持有的资源。可以重复调用。 */
    void close();
}
