package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

/** {@link TrackListPayload} 的解析与拒收判定。 */
public class TrackListPayloadTest {

    private static final int MAX = 256;

    @Test
    public void emptyTextIsAnEmptyListNotAProblem() {
        TrackListPayload.Result result = TrackListPayload.parse("", MAX);
        assertTrue(result.ok());
        assertTrue(result.names().isEmpty());
        assertTrue(TrackListPayload.parse(null, MAX).ok());
    }

    @Test
    public void namesKeepOrderAndBlankLinesAreSkipped() {
        TrackListPayload.Result result = TrackListPayload.parse("b.ogg\n a.ogg \n\n", MAX);
        assertTrue(result.ok());
        assertEquals(Arrays.asList("b.ogg", "a.ogg"), result.names());
    }

    @Test
    public void oversizedTextIsRejectedWithBothNumbers() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i <= TrackListPayload.MAX_TEXT_LENGTH; i++) {
            builder.append('a');
        }
        TrackListPayload.Result result = TrackListPayload.parse(builder.toString(), MAX);
        assertEquals(TrackListPayload.Problem.TOO_LONG, result.problem());
        assertFalse(result.ok());
        assertTrue(result.names().isEmpty());
        assertEquals((TrackListPayload.MAX_TEXT_LENGTH + 1) + "/" + TrackListPayload.MAX_TEXT_LENGTH,
            result.detail());
    }

    @Test
    public void tooManyTracksIsRejectedInsteadOfTruncated() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i <= MAX; i++) {
            if (i > 0) {
                builder.append('\n');
            }
            builder.append(i).append(".ogg");
        }
        TrackListPayload.Result result = TrackListPayload.parse(builder.toString(), MAX);
        assertEquals(TrackListPayload.Problem.TOO_MANY, result.problem());
        assertTrue(result.names().isEmpty());
        assertEquals((MAX + 1) + "/" + MAX, result.detail());
    }

    @Test
    public void exactlyTheLimitIsAccepted() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < MAX; i++) {
            if (i > 0) {
                builder.append('\n');
            }
            builder.append(i).append(".ogg");
        }
        TrackListPayload.Result result = TrackListPayload.parse(builder.toString(), MAX);
        assertTrue(result.ok());
        assertEquals(MAX, result.names().size());
    }

    @Test
    public void oneBadNameRejectsTheWholePayload() {
        TrackListPayload.Result result = TrackListPayload.parse("ok.ogg\n../evil.ogg\nfine.ogg", MAX);
        assertEquals(TrackListPayload.Problem.BAD_NAME, result.problem());
        assertTrue(result.names().isEmpty());
        assertEquals("../evil.ogg", result.detail());
    }

    @Test
    public void crlfListIsAccepted() {
        // 从编辑器/Windows 工具粘出来的名单是 CRLF：不归一化就会把每行的 \r 当成控制字符，
        // 整份名单被判 BAD_NAME（线上表现为"提交失败、说名字非法"）。
        TrackListPayload.Result result = TrackListPayload.parse("a.ogg\r\nb.ogg\r\n", MAX);
        assertTrue(result.ok());
        assertEquals(2, result.names().size());
        assertEquals("b.ogg", result.names().get(1));
    }

    @Test
    public void nonOggIsABadName() {
        assertEquals(TrackListPayload.Problem.BAD_NAME,
            TrackListPayload.parse("song.mp3", MAX).problem());
    }

    @Test
    public void detailStripsControlCharacters() {
        // 控制字符本身就让名字非法（TrackNames 挡掉），细节里再出现会把聊天栏与日志搞乱
        assertEquals("bad?name.ogg", TrackListPayload.parse("bad\u0001name.ogg", MAX).detail());
    }

    @Test
    public void detailIsBounded() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            builder.append('y');
        }
        // 200 字符超过名字上限 128 → BAD_NAME；细节截到 32 字符再加一个省略号
        String detail = TrackListPayload.parse(builder.toString(), MAX).detail();
        assertEquals(33, detail.length());
        assertTrue(detail.endsWith("…"));
    }
}
