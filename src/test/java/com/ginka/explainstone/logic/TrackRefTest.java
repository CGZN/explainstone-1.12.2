package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 管理员 delete 的指向物解析：**先认 id（形状），再退名字**。
 *
 * <p>这些用例盯的是"哪一种写法会被当成 id"——判错了要么删不掉（名字带 sha1 时），
 * 要么把一首歌误当另一首的前缀。
 */
public class TrackRefTest {

    private static final String SHA = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";

    @Test
    public void fullShaIsAnId() {
        TrackRef ref = TrackRef.parse(SHA);
        assertTrue(ref.isId());
        assertEquals(SHA, ref.fullHex());
        assertEquals(SHA, ref.hexPrefix());
        assertNull(ref.name());
    }

    @Test
    public void shaWithOggSuffixIsAnId() {
        // store/ 里的实体就叫 <sha1>.ogg：管理员多半是照着这个名字敲的
        TrackRef ref = TrackRef.parse(SHA + ".ogg");
        assertTrue(ref.isId());
        assertEquals(SHA, ref.fullHex());
    }

    @Test
    public void eightCharacterPrefixIsAnId() {
        TrackRef ref = TrackRef.parse("a1b2c3d4");
        assertTrue(ref.isId());
        assertEquals("a1b2c3d4", ref.hexPrefix());
        // 短于 40 位就没有"完整 id"这回事：调用方必须按前缀去查，查不到不能猜
        assertNull(ref.fullHex());
    }

    @Test
    public void uppercaseIsNormalized() {
        // 不同工具算摘要有的大写有的小写，但指的是同一段内容
        TrackRef ref = TrackRef.parse("A1B2C3D4E5F6");
        assertEquals("a1b2c3d4e5f6", ref.hexPrefix());
    }

    @Test
    public void tooShortHexIsAName() {
        // 7 位十六进制在几十首里就可能撞上，不承认它是 id
        TrackRef ref = TrackRef.parse("a1b2c3d");
        assertFalse(ref.isId());
        assertEquals("a1b2c3d", ref.name());
    }

    @Test
    public void longHexIsAName() {
        TrackRef ref = TrackRef.parse(SHA + "ab");
        assertFalse(ref.isId());
        assertNull(ref.hexPrefix());
    }

    @Test
    public void ordinaryNameStaysAName() {
        TrackRef ref = TrackRef.parse("C418 - Sweden.ogg");
        assertFalse(ref.isId());
        assertEquals("C418 - Sweden.ogg", ref.name());
    }

    @Test
    public void nonHexOggNameStaysAName() {
        // 以 .ogg 结尾不等于 id：去掉后缀后不是十六进制，就还是名字
        TrackRef ref = TrackRef.parse("deadbeefg.ogg");
        assertFalse(ref.isId());
        assertEquals("deadbeefg.ogg", ref.name());
    }

    @Test
    public void blankReturnsNull() {
        assertNull(TrackRef.parse(null));
        assertNull(TrackRef.parse(""));
        assertNull(TrackRef.parse("   "));
    }

    @Test
    public void whitespaceIsTrimmed() {
        TrackRef ref = TrackRef.parse("  a1b2c3d4  ");
        assertTrue(ref.isId());
        assertEquals("a1b2c3d4", ref.hexPrefix());
    }

    @Test
    public void describeKeepsTheTwoKindsApart() {
        // 审计里要能看出"当时是按什么删的"：按 id 删和按名字删，查起来是两条路
        assertEquals("id:" + SHA, TrackRef.parse(SHA).describe());
        assertEquals("name:song.ogg", TrackRef.parse("song.ogg").describe());
    }
}
