package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link DeletedIndex}：账本的空文件与标记行。
 *
 * <p>守的是"0 字节到底是什么"：压缩恒写一行标记，所以正常的账本永远不是 0 字节，
 * 读到 0 字节就是被外部清空 / 截断——要报 {@code emptyFile}，让调用方重写一份带标记的空账本。
 * 不这么做的话，账本被清空时没有任何提示，删过的歌下次上传就悄悄复活了。
 */
public class DeletedIndexTest {

    private static File root;

    @BeforeClass
    public static void setUp() throws Exception {
        root = Files.createTempDirectory("explainstone-deleted").toFile();
        Explainstone.configDir = root;
    }

    @AfterClass
    public static void tearDown() {
        File modDir = new File(root, Explainstone.MODID);
        File[] files = modDir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        modDir.delete();
        root.delete();
        Explainstone.configDir = null;
    }

    private static String hex(char c) {
        StringBuilder builder = new StringBuilder(40);
        for (int i = 0; i < 40; i++) {
            builder.append(c);
        }
        return builder.toString();
    }

    private static void write(String text) throws Exception {
        File file = DeletedIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** 空账本压缩出来也要有标记行：否则它与"被清空"长得一模一样。 */
    @Test
    public void compactedLedgerKeepsMarkerWhenEmpty() throws Exception {
        byte[] empty = DeletedIndex.compacted(new DeletedTracks()).encode();
        assertEquals("{\"op\":\"v\",\"v\":1}", new String(empty, StandardCharsets.UTF_8).trim());
    }

    /** 有记录时标记在最前面，重放不把它当坏行，也不多出记录。 */
    @Test
    public void markerIsNotARecord() throws Exception {
        Files.deleteIfExists(DeletedIndex.file().toPath());
        DeletedTracks tracks = new DeletedTracks();
        TrackId id = TrackId.parseOrNull(hex('a'));
        tracks.record(id, "a.ogg");
        write(new String(DeletedIndex.compacted(tracks).encode(), StandardCharsets.UTF_8));

        DeletedIndex.Load load = DeletedIndex.load();
        assertTrue(load.ok);
        assertFalse(load.emptyFile);
        assertEquals(1, load.tracks.size());
        assertTrue(load.tracks.contains(id));
        assertEquals("a.ogg", load.tracks.records().get(0).name());
    }

    /** 0 字节 = 被清空：报 {@code emptyFile}，但不禁写（账本比索引轻得多）。 */
    @Test
    public void emptyFileIsReportedAsWiped() throws Exception {
        Files.deleteIfExists(DeletedIndex.file().toPath());
        write("");
        DeletedIndex.Load load = DeletedIndex.load();
        assertTrue(load.ok);
        assertTrue(load.emptyFile);
        assertEquals(0, load.tracks.size());
    }
}
