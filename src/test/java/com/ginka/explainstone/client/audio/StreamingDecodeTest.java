package com.ginka.explainstone.client.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.Assume;
import org.junit.Test;

/**
 * 用**真实 ogg**验证新的流式解码链（流式解码的核心风险点）。
 *
 * <p>为什么走环境变量而不是放进 {@code src/test/resources}：一首 4MB 的音频不该进仓库
 * （旧存档式的仓库膨胀问题）。本设备验证时这样跑：
 * <pre>
 *   EXPLAINSTONE_TEST_OGG="D:/PCL2/.minecraft/versions/1.12.2-Forge_Dev/config/explainstone/music/C418 - Sweden.ogg" \
 *     gradle test --tests "com.ginka.explainstone.client.audio.StreamingDecodeTest" --offline
 * </pre>
 * 没设变量时这条用例自动跳过（{@link Assume}），CI/别人的机器上不会红。
 *
 * <p>它覆盖三件事，任何一件坏了都会表现为"点了播放没声音"：
 * <ol>
 *   <li>{@link VorbisStreamReader} 能从头解到尾（不抛异常、不是 0 字节）；</li>
 *   <li>{@link PeakScanner} 与流式解码对**同一文件**给出同样的声道数与时长；</li>
 *   <li>{@link OggStream} 的后台线程能产出块，且 seek 之后照样有数据。</li>
 * </ol>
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
    public void decodesWholeFileInChunks() throws Exception {
        File file = sample();
        byte[] raw = Files.readAllBytes(file.toPath());
        VorbisStreamReader reader = new VorbisStreamReader(raw);
        assertTrue("声道数应在 1..2", reader.channels == 1 || reader.channels == 2);
        assertTrue("采样率应像样", reader.sampleRate >= 8000);

        byte[] buffer = new byte[16 * 1024];
        long total = 0L;
        while (true) {
            int read = reader.read(buffer);
            if (read < 0) {
                break;
            }
            total += read;
        }
        assertTrue("应当解出音频数据", total > 0L);
        assertTrue("时长应大于 1 秒", reader.positionMs() > 1000L);
        // 16bit 交错：字节数必须能被帧宽整除，否则缓冲拼接错位（听感是爆音）
        int frameBytes = reader.channels * 2;
        assertEquals(0L, total % frameBytes);
    }

    @Test
    public void peakScanMatchesStreamingDuration() throws Exception {
        File file = sample();
        byte[] raw = Files.readAllBytes(file.toPath());
        VorbisStreamReader reader = new VorbisStreamReader(raw);
        while (reader.read(new byte[16 * 1024]) >= 0) {
            // 读完为止
        }
        long streamedMs = reader.positionMs();

        PcmData summary = PeakScanner.scan(raw);
        assertEquals(reader.channels, summary.channels);
        assertEquals(reader.sampleRate, summary.sampleRate);
        assertEquals("两条路径应给出同样时长", streamedMs, Math.round(summary.seconds() * 1000f), 120L);
        assertTrue("峰值应在 (0,1] 之间", summary.peak > 0f && summary.peak <= 1.0f);
    }

    @Test
    public void streamThreadProducesChunksAfterSeek() throws Exception {
        File file = sample();
        OggStream stream = new OggStream(file, 5000L);
        try {
            byte[] chunk = null;
            long deadline = System.currentTimeMillis() + 10_000L;
            while (chunk == null && System.currentTimeMillis() < deadline) {
                chunk = stream.pollChunk();
                if (chunk == null) {
                    Thread.sleep(10L);
                }
            }
            assertNotNull("seek 到 5 秒后仍应有数据", chunk);
            assertTrue("块长度不应为 0", chunk.length > 0);
        } finally {
            stream.close();
        }
    }
}
