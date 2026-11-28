package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 上传界面那五个状态的判定：纯逻辑，不碰渲染。 */
public class LocalTrackStatusTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File file(String name, int bytes) throws IOException {
        File f = tmp.newFile(name);
        byte[] data = new byte[bytes];
        java.io.FileOutputStream out = new java.io.FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
        return f;
    }

    private static Set<String> set(String... names) {
        return new HashSet<String>(Arrays.asList(names));
    }

    @Test
    public void uploadedWhenServerAlreadyHasTheName() throws Exception {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertNull(rows.get(0).reason);
    }

    @Test
    public void uploadingWhenItIsTheCurrentOne() throws Exception {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), "a.ogg", set());
        assertEquals(LocalTrackStatus.State.UPLOADING, rows.get(0).state);
    }

    @Test
    public void retryingWhenItFailedBefore() throws Exception {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), "a.ogg", set("a.ogg"));
        assertEquals(LocalTrackStatus.State.RETRYING, rows.get(0).state);
    }

    @Test
    public void readyWhenServerDoesNotHaveIt() throws Exception {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("b.ogg"), null, null);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
        assertTrue(rows.get(0).actionable());
    }

    @Test
    public void blockedWhenNotOggOrEmpty() throws Exception {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("note.txt", 10), file("empty.ogg", 0)), set(), null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("not_ogg", rows.get(0).reason);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(1).state);
        assertEquals("empty", rows.get(1).reason);
    }

    @Test
    public void blockedWhenNameIsTooLong() throws Exception {
        char[] big = new char[200];
        java.util.Arrays.fill(big, 'a');
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file(new String(big) + ".ogg", 10)), set(), null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("bad_name", rows.get(0).reason);
    }

    @Test
    public void uploadedWinsOverUploading() throws Exception {
        // 服务端已经有了：即便本机文件还在传（例如刚登记完的瞬间），也按"已上传"显示
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), "a.ogg", null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
    }

    @Test
    public void uploadedRowIsNotActionable() throws Exception {
        // 「已上传」在界面上是禁止项：点它不许发任何包（界面按 actionable() 分派）
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void everyStateButReadyIsNotActionable() throws Exception {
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
    public void unknownCatalogNeverReportsUploaded() throws Exception {
        // 目录还没到（null）：一行都不能判「已上传」——界面据此整页禁用点击，等服务端答复
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), null, null, null);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
    }
}
