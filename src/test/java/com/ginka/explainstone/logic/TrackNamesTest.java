package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * 曲目名校验。这里每一条都对应一个真实风险：写松了会路径穿越，写紧了玩家勾了不播还查不出原因。
 */
public class TrackNamesTest {

    @Test
    public void acceptsPlainOggName() {
        assertEquals("song.ogg", TrackNames.sanitize("song.ogg"));
    }

    @Test
    public void trimsSurroundingSpaces() {
        assertEquals("song.ogg", TrackNames.sanitize("  song.ogg  "));
    }

    @Test
    public void acceptsUppercaseExtension() {
        assertEquals("SONG.OGG", TrackNames.sanitize("SONG.OGG"));
    }

    @Test
    public void acceptsSpacesBracketsAndApostrophes() {
        assertEquals("My Song (live) [1]'s.ogg", TrackNames.sanitize("My Song (live) [1]'s.ogg"));
    }

    /** 0.7.0 用 ASCII 白名单，中文曲名会被静默丢弃（勾了不播、也不报错）。 */
    @Test
    public void acceptsNonAsciiName() {
        assertEquals("中文歌名.ogg", TrackNames.sanitize("中文歌名.ogg"));
        assertEquals("日本語.ogg", TrackNames.sanitize("日本語.ogg"));
        assertEquals("café.ogg", TrackNames.sanitize("café.ogg"));
    }

    @Test
    public void rejectsNullAndEmpty() {
        assertNull(TrackNames.sanitize(null));
        assertNull(TrackNames.sanitize(""));
        assertNull(TrackNames.sanitize("   "));
    }

    @Test
    public void rejectsPathSeparators() {
        assertNull(TrackNames.sanitize("dir/song.ogg"));
        assertNull(TrackNames.sanitize("dir\\song.ogg"));
    }

    @Test
    public void rejectsParentTraversal() {
        assertNull(TrackNames.sanitize("../song.ogg"));
        assertNull(TrackNames.sanitize("..\\song.ogg"));
        assertNull(TrackNames.sanitize("a..b.ogg"));
    }

    /** Windows 上 a:b.ogg 是 NTFS 备用数据流，拼进路径后行为不确定。 */
    @Test
    public void rejectsColonAndWildcards() {
        assertNull(TrackNames.sanitize("a:b.ogg"));
        assertNull(TrackNames.sanitize("a*b.ogg"));
        assertNull(TrackNames.sanitize("a?b.ogg"));
        assertNull(TrackNames.sanitize("a\"b.ogg"));
        assertNull(TrackNames.sanitize("a<b.ogg"));
        assertNull(TrackNames.sanitize("a>b.ogg"));
        assertNull(TrackNames.sanitize("a|b.ogg"));
    }

    /** 曲目名以 \n 分隔打包上传，控制字符会破坏协议。 */
    @Test
    public void rejectsControlCharacters() {
        assertNull(TrackNames.sanitize("a\nb.ogg"));
        assertNull(TrackNames.sanitize("a\tb.ogg"));
        assertNull(TrackNames.sanitize("a\u0000b.ogg"));
        assertNull(TrackNames.sanitize("a\u007Fb.ogg"));
    }

    @Test
    public void requiresOggExtension() {
        assertNull(TrackNames.sanitize("song.mp3"));
        assertNull(TrackNames.sanitize("song"));
        assertNull(TrackNames.sanitize("song.ogg.bak"));
    }

    @Test
    public void enforcesLengthLimit() {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < TrackNames.MAX_LENGTH - 4; i++) {
            name.append('a');
        }
        name.append(".ogg");
        assertEquals(TrackNames.MAX_LENGTH, name.length());
        assertEquals(name.toString(), TrackNames.sanitize(name.toString()));

        assertNull(TrackNames.sanitize("a" + name.toString()));
    }
}
