package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * {@link TextWrap} 的折行与省略。
 *
 * <p>宽度用"字符数 × 6"模拟等宽字体，这样断言能写成人话（"一行最多 10 个字符"），
 * 也不用起 FontRenderer。
 */
public class TextWrapTest {

    private static final TextWrap.Measure SIX = new TextWrap.Measure() {
        @Override
        public int of(String text) {
            return text.length() * 6;
        }
    };

    private static List<String> wrap(String text, int charsPerLine) {
        return TextWrap.wrap(text, charsPerLine * 6, SIX);
    }

    @Test
    public void emptyOrNullGivesNoLines() {
        assertTrue(wrap("", 10).isEmpty());
        assertTrue(TextWrap.wrap(null, 60, SIX).isEmpty());
    }

    @Test
    public void shortTextStaysOnOneLine() {
        assertEquals(Arrays.asList("hello"), wrap("hello", 10));
    }

    @Test
    public void breaksOnSpaceInsteadOfMidWord() {
        assertEquals(Arrays.asList("alpha beta", "gamma"), wrap("alpha beta gamma", 10));
    }

    @Test
    public void wordLongerThanALineIsHardBroken() {
        assertEquals(Arrays.asList("aaaaa", "aaaaa", "aa"), wrap("aaaaaaaaaaaa", 5));
    }

    @Test
    public void cjkWithoutSpacesBreaksPerCharacter() {
        assertEquals(Arrays.asList("床前明月光", "疑是地上霜"), wrap("床前明月光疑是地上霜", 5));
    }

    @Test
    public void explicitNewlineStartsANewLine() {
        assertEquals(Arrays.asList("first", "second"), wrap("first\nsecond", 40));
    }

    @Test
    public void noLineEverExceedsTheLimit() {
        String text = "Click a \"ready\" row to upload (rows that are already uploaded are not sent again). "
            + "States: uploaded / uploading / retrying / blocked / ready";
        for (int chars = 4; chars <= 40; chars++) {
            for (String line : TextWrap.wrap(text, chars * 6, SIX)) {
                assertTrue("行超宽：" + line, SIX.of(line) <= chars * 6);
            }
        }
    }

    @Test
    public void wrappingKeepsEveryCharacter() {
        String text = "abc def ghi jkl mno";
        StringBuilder joined = new StringBuilder();
        for (String line : TextWrap.wrap(text, 8 * 6, SIX)) {
            joined.append(line.replace(" ", ""));
        }
        assertEquals("abcdefghijklmno", joined.toString());
    }

    @Test
    public void ellipsizeLeavesShortTextAlone() {
        assertEquals("abc", TextWrap.ellipsize("abc", 60, SIX));
    }

    @Test
    public void ellipsizeShortensLongTextAndFits() {
        String result = TextWrap.ellipsize("Camelia.ogg", 42, SIX);
        assertEquals("Came...", result);
        assertTrue(SIX.of(result) <= 42);
    }

    @Test
    public void ellipsizeSurvivesZeroWidth() {
        assertEquals("...", TextWrap.ellipsize("Camelia.ogg", 0, SIX));
        assertEquals("", TextWrap.ellipsize(null, 60, SIX));
    }
}
