package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.media.Codec;

/** 上传界面那五个状态的判定：纯逻辑，不碰渲染、也不碰磁盘（输入是扫描快照）。 */
public class LocalTrackStatusTest {

    /** 造一条扫描结果：不落盘，只带名字与体积。 */
    private static LocalFile file(String name, long bytes) {
        return new LocalFile(new File(name), name, bytes, 0L, Codec.VORBIS);
    }

    private static Set<String> set(String... names) {
        return new HashSet<String>(Arrays.asList(names));
    }

    @Test
    public void uploadedWhenServerAlreadyHasTheName() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertNull(rows.get(0).reason);
    }

    @Test
    public void uploadingWhenItIsTheCurrentOne() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), "a.ogg", set());
        assertEquals(LocalTrackStatus.State.UPLOADING, rows.get(0).state);
    }

    @Test
    public void retryingWhenItFailedBefore() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), "a.ogg", set("a.ogg"));
        assertEquals(LocalTrackStatus.State.RETRYING, rows.get(0).state);
    }

    @Test
    public void readyWhenServerDoesNotHaveIt() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("b.ogg"), null, null);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
        assertTrue(rows.get(0).actionable());
    }

    @Test
    public void blockedWhenNotOggOrEmpty() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("note.txt", 10), file("empty.ogg", 0)), set(), null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("not_ogg", rows.get(0).reason);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(1).state);
        assertEquals("empty", rows.get(1).reason);
    }

    @Test
    public void blockedWhenNameIsTooLong() {
        char[] big = new char[200];
        Arrays.fill(big, 'a');
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file(new String(big) + ".ogg", 10)), set(), null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("bad_name", rows.get(0).reason);
    }

    @Test
    public void blockedWhenTooLarge() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", LocalTrackStatus.MAX_BYTES + 1L)), set(), null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("too_large", rows.get(0).reason);
    }

    @Test
    public void uploadedWinsOverUploading() {
        // 服务端已经有了：即便本机文件还在传（例如刚登记完的瞬间），也按"已上传"显示
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), "a.ogg", null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
    }

    @Test
    public void uploadedRowIsNotActionable() {
        // 「已上传」在界面上是禁止项：点它不许发任何包（界面按 actionable() 分派）
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void everyStateButReadyIsNotActionable() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("a.ogg", 10), file("b.ogg", 10), file("x.txt", 10)),
            set("a.ogg"), "b.ogg", null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertEquals(LocalTrackStatus.State.UPLOADING, rows.get(1).state);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(2).state);
        for (LocalTrackStatus.Row row : rows) {
            assertFalse(row.name, row.actionable());
        }
    }

    @Test
    public void unknownCatalogNeverReportsUploaded() {
        // 目录还没到（null）：一行都不能判「已上传」——界面据此整页禁用点击，等服务端答复
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), null, null, null);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
    }

    @Test
    public void emptySnapshotBuildsNoRows() {
        assertTrue(LocalTrackStatus.build(new ArrayList<LocalFile>(), set(), null, null).isEmpty());
        assertTrue(LocalTrackStatus.build(null, set(), null, null).isEmpty());
    }
}
