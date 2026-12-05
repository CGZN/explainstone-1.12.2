package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * {@link DropFormats}：投放口"支持的格式"这一条配置的语义。
 *
 * <p>钉四件事：①写法宽容（`OGG`、`.ogg`、` ogg ` 都是同一个）；②**本构建不支持的格式被忽略**，
 * 不能让配置把 mp3 文件留在投放口里变成一首谁也播不了的歌；③空名单回默认（空名单等于"什么都不收"，
 * 会把整个投放口清空）；④判据只看扩展名，没有扩展名的文件不算任何一种格式。
 */
public class DropFormatsTest {

    @Test
    public void defaultIsOgg() {
        assertEquals(Collections.singletonList("ogg"), DropFormats.DEFAULTS);
        assertTrue(DropFormats.buildSupports("ogg"));
        assertFalse(DropFormats.buildSupports("mp3"));
    }

    @Test
    public void normalizeIsForgivingAboutSpelling() {
        List<String> formats = DropFormats.normalize(Arrays.asList(" OGG ", ".ogg", "Ogg"));
        assertEquals(Collections.singletonList("ogg"), formats);
    }

    @Test
    public void unsupportedFormatsAreIgnored() {
        List<String> formats = DropFormats.normalize(Arrays.asList("ogg", "mp3", "flac", ".wav"));
        assertEquals("只留下本构建真的能收的", Collections.singletonList("ogg"), formats);
        assertEquals(Arrays.asList("mp3", "flac", "wav"), DropFormats.ignored(
            Arrays.asList("ogg", "mp3", "flac", ".wav")));
        // 去重：同一项写两遍只报一次
        assertEquals(Collections.singletonList("mp3"),
            DropFormats.ignored(Arrays.asList("mp3", "MP3", ".mp3")));
    }

    @Test
    public void emptyOrUnusableFallsBackToDefault() {
        assertEquals(DropFormats.DEFAULTS, DropFormats.normalize(null));
        assertEquals(DropFormats.DEFAULTS, DropFormats.normalize(Collections.<String>emptyList()));
        assertEquals(DropFormats.DEFAULTS, DropFormats.normalize(Arrays.asList("  ", ".")));
        assertEquals("全是本构建不认的格式也回默认，不是「什么都不收」",
            DropFormats.DEFAULTS, DropFormats.normalize(Arrays.asList("mp3", "wav")));
    }

    @Test
    public void acceptsByExtensionOnly() {
        List<String> formats = DropFormats.DEFAULTS;
        assertTrue(DropFormats.accepts("song.ogg", formats));
        assertTrue("大小写不敏感（Windows 上常见）", DropFormats.accepts("Song.OGG", formats));
        assertFalse(DropFormats.accepts("song.mp3", formats));
        assertFalse(DropFormats.accepts("song.ogg.mp3", formats));
        assertFalse("没有扩展名不算任何一种格式", DropFormats.accepts("song", formats));
        assertFalse(DropFormats.accepts(".ogg", formats));
        assertFalse(DropFormats.accepts(null, formats));
        // 名单是空的（调用方没 normalize / 配置写坏）时按默认判，不能把整个投放口判成格式错误
        assertTrue(DropFormats.accepts("song.ogg", Collections.<String>emptyList()));
    }

    @Test
    public void extensionIsLowerCasedAndDotless() {
        assertEquals("ogg", DropFormats.extensionOf("a.b.OGG"));
        assertNull(DropFormats.extensionOf("no-extension"));
        assertNull(DropFormats.extensionOf(".hidden"));
        assertNull(DropFormats.extensionOf("trailing."));
        assertNull(DropFormats.extensionOf(null));
    }
}
