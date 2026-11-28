package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/** {@link DeletedTracks}：删除账本的记账规则与序列化。**身份只有内容（哈希）**。 */
public class DeletedTracksTest {

    private static TrackId id(String seed) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(md.digest(seed.getBytes("UTF-8")));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void recordsWhatWasDeleted() {
        DeletedTracks tracks = new DeletedTracks();
        TrackId a = id("a");
        tracks.record(a, "a.ogg");
        assertTrue(tracks.contains(a));
        assertEquals(1, tracks.size());
        assertEquals("a.ogg", tracks.records().get(0).name());
    }

    /**
     * **换名字不算另一首歌**：同一份内容换个名字被删，仍然算"删过"；名字只影响展示。
     */
    @Test
    public void identityIsContentNotName() {
        DeletedTracks tracks = new DeletedTracks();
        TrackId a = id("a");
        tracks.record(a, "a.ogg");
        assertTrue("名字不同也还是这份内容", tracks.contains(a));
        assertFalse("没删过这份内容", tracks.contains(id("b")));
    }

    /** 同一份内容被删两次（不同名字）：只留一条，名字更新成最近那次。 */
    @Test
    public void recordDedupesByContent() {
        DeletedTracks tracks = new DeletedTracks();
        TrackId a = id("a");
        tracks.record(a, "old.ogg");
        tracks.record(a, "new.ogg");
        assertEquals("一份内容只留一条", 1, tracks.size());
        assertEquals("new.ogg", tracks.records().get(0).name());
    }

    /** 重新登记（同一份内容）要把这条彻底抹掉，否则以后每次提交都要问一遍。 */
    @Test
    public void forgetByContent() {
        DeletedTracks tracks = new DeletedTracks();
        TrackId a = id("a");
        tracks.record(a, "a.ogg");
        tracks.record(id("b"), "b.ogg");
        assertTrue(tracks.forget(a));
        assertEquals(1, tracks.size());
        assertFalse(tracks.contains(a));
        assertTrue(tracks.contains(id("b")));
        assertFalse("已经没有了，再抹一次不算数", tracks.forget(a));
    }

    /** 封顶：超了丢最早的，最近的留在队尾。 */
    @Test
    public void oldestRecordsFallOffTheEnd() {
        DeletedTracks tracks = new DeletedTracks();
        for (int i = 0; i <= DeletedTracks.MAX_RECORDS; i++) {
            tracks.record(id("song" + i), "s" + i + ".ogg");
        }
        assertEquals(DeletedTracks.MAX_RECORDS, tracks.size());
        assertFalse("最早那条该被挤掉", tracks.contains(id("song0")));
        assertTrue(tracks.contains(id("song" + DeletedTracks.MAX_RECORDS)));
    }

    /** 空 id 不记：没有内容的记录无法判定任何东西。 */
    @Test
    public void invalidInputIgnored() {
        DeletedTracks tracks = new DeletedTracks();
        tracks.record(null, "a.ogg");
        assertTrue(tracks.isEmpty());
        assertFalse(tracks.contains(null));
    }

    /** 序列化往返：内容与名字都要原样回来。 */
    @Test
    public void linesRoundTrip() {
        DeletedTracks tracks = new DeletedTracks();
        tracks.record(id("a"), "a.ogg");
        tracks.record(id("b"), "带空格 b.ogg");
        DeletedTracks restored = DeletedTracks.fromLines(tracks.toLines());
        assertEquals(tracks.size(), restored.size());
        assertTrue(restored.contains(id("a")));
        assertTrue(restored.contains(id("b")));
        assertEquals("带空格 b.ogg", restored.records().get(1).name());
    }

    /** 读盘时坏行跳过，不让整个文件作废。 */
    @Test
    public void badLinesAreSkipped() {
        List<String> lines = new ArrayList<String>(Arrays.asList(
            "not-a-hex\tbroken.ogg", null, "", "only-one-column", id("a").hex() + "\ta.ogg"));
        DeletedTracks tracks = DeletedTracks.fromLines(lines);
        assertEquals(1, tracks.size());
        assertTrue(tracks.contains(id("a")));
        assertTrue(DeletedTracks.fromLines(null).isEmpty());
    }
}
