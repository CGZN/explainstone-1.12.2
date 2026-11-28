package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * "这文件像不像 ogg"的回归网。
 *
 * <p>这个判断只读 4 个字节，但它决定两件事：客户端要不要提醒"可能失败"、服务端收不收。
 * 判错的方向只有一种是致命的——**把非 ogg 判成 ogg**（于是坏文件进了列表，所有客户端解码失败）。
 * 反向判错（把 ogg 判成不像）只会多一句提醒，代价小得多，所以这里不做过松动。
 */
public class OggProbeTest {

    private File dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-oggprobe").toFile();
    }

    @After
    public void tearDown() {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    private File write(String name, byte[] content) throws IOException {
        File file = new File(dir, name);
        Files.write(file.toPath(), content);
        return file;
    }

    @Test
    public void oggHeaderIsAccepted() throws IOException {
        byte[] content = new byte[64];
        content[0] = 'O';
        content[1] = 'g';
        content[2] = 'g';
        content[3] = 'S';
        assertTrue(OggProbe.looksLikeOgg(write("a.ogg", content)));
    }

    /** 只认头 4 字节：后面是什么不管（真正的解码由客户端做）。 */
    @Test
    public void onlyTheFirstFourBytesMatter() throws IOException {
        byte[] content = "OggS".getBytes(StandardCharsets.US_ASCII);
        assertTrue(OggProbe.looksLikeOgg(write("header-only.ogg", content)));
    }

    /** 最常见的骗法：mp3 改名成 .ogg。 */
    @Test
    public void renamedMp3IsRejected() throws IOException {
        byte[] content = new byte[128];
        content[0] = 'I';
        content[1] = 'D';
        content[2] = '3';
        assertFalse(OggProbe.looksLikeOgg(write("fake.ogg", content)));
    }

    @Test
    public void tooShortIsRejected() throws IOException {
        assertFalse(OggProbe.looksLikeOgg(write("tiny.ogg", new byte[] {'O', 'g', 'g'})));
        assertFalse(OggProbe.looksLikeOgg(write("empty.ogg", new byte[0])));
    }

    @Test
    public void missingFileIsRejected() {
        assertFalse(OggProbe.looksLikeOgg(new File(dir, "nope.ogg")));
        assertFalse(OggProbe.looksLikeOgg(null));
    }

    /** 大小写敏感：`OGGS` 不是 Ogg 的魔数（真文件一定是 `OggS`）。 */
    @Test
    public void magicIsCaseSensitive() throws IOException {
        byte[] content = new byte[16];
        content[0] = 'O';
        content[1] = 'G';
        content[2] = 'G';
        content[3] = 'S';
        assertFalse(OggProbe.looksLikeOgg(write("upper.ogg", content)));
    }
}
