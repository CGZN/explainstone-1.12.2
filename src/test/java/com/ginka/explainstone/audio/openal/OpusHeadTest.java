package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioException;

/**
 * Opus 标识头（{@code OpusHead}）的解析。
 *
 * <p>为什么值得单独测：{@code pre_skip} 与声道数一旦读错，唯一的表现是"开头短一截 / 声道错乱"，
 * 游戏里根本看不出是哪一步错的。这里用**手工构造的字节**，不需要真音频文件，也不依赖环境变量。
 */
public class OpusHeadTest {

    /** 造一个 family = 0 的头：19 字节，没有映射表。 */
    private static byte[] head(int version, int channels, int preSkip, int inputRate) {
        byte[] data = new byte[OpusHead.MIN_BYTES];
        byte[] magic = "OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, data, 0, magic.length);
        data[8] = (byte) version;
        data[9] = (byte) channels;
        data[10] = (byte) (preSkip & 0xFF);
        data[11] = (byte) ((preSkip >> 8) & 0xFF);
        data[12] = (byte) (inputRate & 0xFF);
        data[13] = (byte) ((inputRate >> 8) & 0xFF);
        data[14] = (byte) ((inputRate >> 16) & 0xFF);
        data[15] = (byte) ((inputRate >> 24) & 0xFF);
        data[16] = 0;
        data[17] = 0;
        data[18] = 0; // mapping family
        return data;
    }

    @Test
    public void readsStereoHeader() throws Exception {
        OpusHead head = OpusHead.parse(head(1, 2, 312, 44100), 0, OpusHead.MIN_BYTES);
        assertEquals(1, head.version());
        assertEquals(2, head.channels());
        assertEquals(312, head.preSkip());
        assertEquals(44100L, head.inputSampleRate());
        assertEquals(0, head.mappingFamily());
    }

    @Test
    public void readsPreSkipAsUnsigned16() throws Exception {
        // pre_skip 是 uint16：0xFF00 = 65280，不能被读成负数
        OpusHead head = OpusHead.parse(head(1, 1, 0xFF00, 48000), 0, OpusHead.MIN_BYTES);
        assertEquals(65280, head.preSkip());
    }

    @Test
    public void toleratesFutureMinorVersions() throws Exception {
        // RFC 7845：0..15 都按同一套结构读
        assertEquals(15, OpusHead.parse(head(15, 1, 0, 48000), 0, OpusHead.MIN_BYTES).version());
    }

    @Test
    public void rejectsTooNewVersion() {
        assertKind(AudioException.Kind.UNSUPPORTED, head(16, 2, 0, 48000));
    }

    @Test
    public void rejectsMultichannelMappingFamily() {
        byte[] data = head(1, 6, 0, 48000);
        data[18] = 1; // family 1 = 带映射表的 1–8 声道
        assertKind(AudioException.Kind.UNSUPPORTED, data);
    }

    @Test
    public void rejectsZeroChannels() {
        assertKind(AudioException.Kind.CORRUPT, head(1, 0, 0, 48000));
    }

    @Test
    public void rejectsShortPacket() {
        byte[] data = new byte[10];
        assertKind(AudioException.Kind.CORRUPT, data);
    }

    @Test
    public void rejectsWrongMagic() {
        byte[] data = head(1, 2, 0, 48000);
        data[0] = 'X';
        assertKind(AudioException.Kind.CORRUPT, data);
    }

    private static void assertKind(AudioException.Kind expected, byte[] data) {
        try {
            OpusHead.parse(data, 0, data.length);
            fail("应当拒绝：" + expected);
        } catch (AudioException e) {
            assertEquals(expected, e.kind());
        }
    }
}
