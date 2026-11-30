package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link TrackId} 的形状校验。
 *
 * <p>为什么值得这么多用例：id 会进磁盘路径（{@code store/<sha1>.ogg}）与网络包。放进来一个
 * 非十六进制串，轻则建出奇怪文件名，重则路径穿越。所以"合法"的边界要钉死。
 */
public class TrackIdTest {

    /** "abc" 的 SHA-1，用来验证摘要→十六进制的转换本身没错。 */
    private static final String ABC_SHA1 = "a9993e364706816aba3e25717850c26c9cd0d89d";

    @Test
    public void acceptsFortyLowercaseHex() {
        assertEquals(ABC_SHA1, TrackId.of(ABC_SHA1).hex());
    }

    @Test
    public void normalisesUppercaseToLowercase() {
        TrackId id = TrackId.of(ABC_SHA1.toUpperCase());
        assertEquals(ABC_SHA1, id.hex());
        assertEquals(TrackId.of(ABC_SHA1), id);
    }

    @Test
    public void rejectsWrongLength() {
        assertFalse(TrackId.isValid("a9993e36"));
        assertFalse(TrackId.isValid(ABC_SHA1 + "0"));
        assertNull(TrackId.parseOrNull("a9993e36"));
    }

    @Test
    public void rejectsNonHexCharacters() {
        // 40 个字符但含 g / 空格 / 中文
        assertFalse(TrackId.isValid("g9993e364706816aba3e25717850c26c9cd0d89d"));
        assertFalse(TrackId.isValid(" 9993e364706816aba3e25717850c26c9cd0d89d"));
        assertFalse(TrackId.isValid("a9993e364706816aba3e25717850c26c9cd0d89中"));
    }

    @Test
    public void rejectsNull() {
        assertFalse(TrackId.isValid(null));
        assertNull(TrackId.parseOrNull(null));
    }

    /** {@code of} 用于"内部已知合法"，不合法必须炸，而不是返回一个坏对象。 */
    @Test
    public void ofThrowsOnInvalid() {
        try {
            TrackId.of("not-a-hash");
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不是合法的曲目 id"));
        }
    }

    @Test
    public void fromDigestProducesHex() {
        byte[] digest = new byte[20];
        for (int i = 0; i < 20; i++) {
            digest[i] = (byte) (i * 7);
        }
        TrackId id = TrackId.fromDigest(digest);
        assertEquals(TrackId.HEX_LENGTH, id.hex().length());
        assertTrue(TrackId.isValid(id.hex()));
    }

    /** 16 字节（MD5）或 32 字节（SHA-256）必须拒绝：长度不对的 id 会永远和别人对不上。 */
    @Test
    public void fromDigestRejectsWrongLength() {
        try {
            TrackId.fromDigest(new byte[16]);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("20 字节"));
        }
        try {
            TrackId.fromDigest(null);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("null"));
        }
    }

    @Test
    public void shortHexIsFirstEightChars() {
        assertEquals("a9993e36", TrackId.of(ABC_SHA1).shortHex());
    }

    @Test
    public void equalityAndHashFollowContent() {
        TrackId a = TrackId.of(ABC_SHA1);
        TrackId b = TrackId.of(ABC_SHA1.toUpperCase());
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, TrackId.of("b9993e364706816aba3e25717850c26c9cd0d89d"));
    }
}
