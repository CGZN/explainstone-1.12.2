package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * 分批名单的拼装：只认"offset 正好接在尾部"。
 *
 * <p>这一条错一次，症状是"名单看起来有内容、但播的是别的歌"，比空列表难查得多，
 * 所以边界（错位、越界、坏名字、空名单）都单独钉住。
 */
public class TrackListAssemblyTest {

    private static final List<String> NONE = Collections.emptyList();

    @Test
    public void singleBatchCompletes() {
        TrackListAssembly.Result result = TrackListAssembly.accept(2, 0,
            Arrays.asList("a.ogg", "b.ogg"), NONE);
        assertTrue(result.accepted());
        assertTrue(result.complete());
        assertEquals(Arrays.asList("a.ogg", "b.ogg"), result.names());
    }

    @Test
    public void twoBatchesJoinInOrder() {
        TrackListAssembly.Result first = TrackListAssembly.accept(3, 0,
            Arrays.asList("a.ogg", "b.ogg"), NONE);
        assertTrue(first.accepted());
        assertFalse("还没收满，不能算完整", first.complete());

        TrackListAssembly.Result second = TrackListAssembly.accept(3, 2,
            Arrays.asList("c.ogg"), first.names());
        assertTrue(second.accepted());
        assertTrue(second.complete());
        assertEquals(Arrays.asList("a.ogg", "b.ogg", "c.ogg"), second.names());
    }

    @Test
    public void emptyListIsComplete() {
        TrackListAssembly.Result result = TrackListAssembly.accept(0, 0, NONE, NONE);
        assertTrue(result.accepted());
        assertTrue("空名单也是完整的名单：不能一直等下去", result.complete());
        assertTrue(result.names().isEmpty());
    }

    @Test
    public void outOfOrderBatchIsRejectedAndKeepsOld() {
        List<String> already = Arrays.asList("a.ogg");
        TrackListAssembly.Result result = TrackListAssembly.accept(3, 2,
            Arrays.asList("c.ogg"), already);
        assertFalse(result.accepted());
        assertEquals("拒绝时原样返回已收到的部分", already, result.names());
    }

    @Test
    public void duplicateBatchIsRejected() {
        List<String> already = Arrays.asList("a.ogg");
        TrackListAssembly.Result result = TrackListAssembly.accept(3, 0,
            Arrays.asList("a.ogg"), already);
        assertFalse("offset 0 但手上已有一条：重复批次", result.accepted());
    }

    @Test
    public void batchCrossingTotalIsRejected() {
        TrackListAssembly.Result result = TrackListAssembly.accept(2, 0,
            Arrays.asList("a.ogg", "b.ogg", "c.ogg"), NONE);
        assertFalse(result.accepted());
    }

    @Test
    public void illegalNameRejectsWholeBatch() {
        TrackListAssembly.Result result = TrackListAssembly.accept(2, 0,
            Arrays.asList("a.ogg", "../escape.ogg"), NONE);
        assertFalse("一条不合法就整批作废（与上传路径同一口径）", result.accepted());
    }

    @Test
    public void negativeOffsetOrTotalIsRejected() {
        assertFalse(TrackListAssembly.accept(-1, 0, NONE, NONE).accepted());
        assertFalse(TrackListAssembly.accept(1, -1, NONE, NONE).accepted());
    }
}
