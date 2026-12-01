package com.ginka.explainstone.audio.openal;

import com.ginka.explainstone.media.Codec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Assume;
import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.PeakScanner;
import com.ginka.explainstone.audio.TrackAnalysis;

/**
 * 用**真实 ogg**验证解码链（流式解码的核心风险点）。
 *
 * <p>为什么走环境变量而不是放进 {@code src/test/resources}：一首 4MB 的音频不该进仓库。
 * 本设备验证时这样跑：
 * <pre>
 *   EXPLAINSTONE_TEST_OGG="D:/PCL2/.minecraft/versions/1.12.2-Forge_Dev/config/explainstone/music/C418 - Sweden.ogg" \
 *     gradle test --tests "com.ginka.explainstone.audio.openal.StreamingDecodeTest" --offline
 * </pre>
 * 没设变量时这条用例自动跳过（{@link Assume}），CI/别人的机器上不会红。
 *
 * <p>它覆盖三件事，任何一件坏了都会表现为"点了播放没声音"：
 * <ol>
 *   <li>{@link VorbisPcmSource} 能从头解到尾（不抛异常、不是 0 字节）；</li>
 *   <li>{@link PeakScanner} 与流式解码对**同一文件**给出同样的时长；</li>
 *   <li>{@link ChunkProducer} 的后台线程能产出块，且 seek 之后照样有数据。</li>
 * </ol>
 * 出声那一步（{@link OpenAlTrack}）要真声卡，单测里不做——那是游戏内用例的事。
 */
public class StreamingDecodeTest {

    private static final String ENV = "EXPLAINSTONE_TEST_OGG";

    private File sample() {
        String path = System.getenv(ENV);
        Assume.assumeTrue("未设置 " + ENV + "，跳过真实音频用例", path != null && !path.isEmpty());
        File file = new File(path);
        Assume.assumeTrue("文件不存在: " + path, file.isFile());
        return file;
    }

    @Test
    public void recognizesVorbisContainer() throws Exception {
        File file = sample();
        assertEquals(Codec.VORBIS, OggFile.open(file).codec());
    }

    @Test
    public void decodesWholeFileInChunks() throws Exception {
        File file = sample();
        PcmSource source = OggFile.open(file).newStream();
        try {
            assertTrue("声道数应在 1..2", source.channels() == 1 || source.channels() == 2);
            assertTrue("采样率应像样", source.sampleRate() >= 8000);
            byte[] buffer = new byte[16 * 1024];
            long total = 0L;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    break;
                }
                total += read;
            }
            assertTrue("应当解出音频数据", total > 0L);
            // 16bit 交错：字节数必须能被帧宽整除，否则缓冲拼接错位（听感是爆音）
            int frameBytes = source.channels() * 2;
            assertEquals("字节数应是帧宽的整数倍", 0L, total % frameBytes);
        } finally {
            source.close();
        }
    }

    @Test
    public void peakScanMatchesStreamingDuration() throws Exception {
        File file = sample();
        PcmSource source = OggFile.open(file).newStream();
        long streamedMs;
        try {
            byte[] buffer = new byte[16 * 1024];
            long bytes = 0L;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    break;
                }
                bytes += read;
            }
            streamedMs = bytes * 1000L / (2L * source.channels() * source.sampleRate());
        } finally {
            source.close();
        }

        TrackAnalysis analysis = PeakScanner.scan(OggFile.open(file).newStream());
        assertEquals("两条路径应给出同样时长", streamedMs, analysis.durationMs, 120L);
        assertTrue("峰值应在 (0,1] 之间", analysis.peak > 0f && analysis.peak <= 1.0f);
    }

    @Test
    public void producerYieldsChunksAfterSeek() throws Exception {
        File file = sample();
        ChunkProducer producer = new ChunkProducer(OggFile.open(file).newStream(), 5000L);
        try {
            byte[] chunk = null;
            long deadline = System.currentTimeMillis() + 10_000L;
            while (chunk == null && System.currentTimeMillis() < deadline) {
                chunk = producer.poll();
                if (chunk == null) {
                    Thread.sleep(10L);
                }
            }
            assertNotNull("seek 到 5 秒后仍应有数据", chunk);
            assertTrue("块长度不应为 0", chunk.length > 0);
        } finally {
            producer.close();
        }
    }
}
