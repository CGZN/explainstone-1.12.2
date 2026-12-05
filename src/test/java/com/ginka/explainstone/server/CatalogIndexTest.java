package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link CatalogIndex}：NDJSON 的重放与增量编码。
 *
 * <p>守三件事：
 * <ul>
 *   <li>**重放语义**：`put` 覆盖、`del` 移除、`v` 取最大，顺序无关；</li>
 *   <li>**坏行只丢一行**：半行、手改错、认不出的 op 都不该让整份索引作废；</li>
 *   <li>**增量与全量等价**：{@code delta} 写出去再读回来，结果必须与内存里那份一致。</li>
 * </ul>
 */
public class CatalogIndexTest {

    private static File root;

    @BeforeClass
    public static void setUp() throws Exception {
        root = Files.createTempDirectory("explainstone-index").toFile();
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

    private static String put(String hex, String name, long size) {
        return "{\"op\":\"put\",\"id\":\"" + hex + "\",\"name\":\"" + name + "\",\"size\":" + size
            + ",\"durationMs\":1000,\"codec\":\"vorbis\",\"mtimeMs\":7,\"addedAt\":0}";
    }

    private static void clearFiles() throws Exception {
        Files.deleteIfExists(CatalogIndex.file().toPath());
        Files.deleteIfExists(WriteQueue.legacyFile(WriteQueue.Kind.INDEX).toPath());
    }

    private static void write(String text) throws Exception {
        File file = CatalogIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** `put` 覆盖、`del` 移除、`v` 取最大——重放结果就是"当前事实"。 */
    @Test
    public void replayAppliesPutAndDelete() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":7}\n"
            + put(hex('a'), "a.ogg", 10L) + "\n"
            + put(hex('b'), "b.ogg", 20L) + "\n"
            // 同一 id 再来一条：以最后一条为准（改名 + 换大小）
            + "{\"op\":\"put\",\"id\":\"" + hex('a') + "\",\"name\":\"a2.ogg\",\"size\":11,"
            + "\"durationMs\":2000,\"codec\":\"vorbis\",\"mtimeMs\":8,\"addedAt\":0}\n"
            + "{\"op\":\"del\",\"id\":\"" + hex('b') + "\"}\n");
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertEquals(7, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("a2.ogg"));
        assertNull(catalog.entryByName("a.ogg"));
        assertNull(catalog.entryByName("b.ogg"));
        assertEquals(11L, catalog.entryByName("a2.ogg").sizeBytes());
        assertEquals(2000L, catalog.entryByName("a2.ogg").durationMs());
    }

    /** 坏行只丢一行：半行、手改错、认不出的 op 都不能让整份索引作废。 */
    @Test
    public void badLinesAreSkipped() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":3}\n"
            + "{\"op\":\"put\",\"id\":\"too-short\"\n"      // 半行 / 坏 JSON
            + "\n"                                          // 空行
            + "{\"op\":\"future\",\"id\":\"" + hex('c') + "\"}\n"   // 认不出的 op
            + put(hex('d'), "d.ogg", 42L) + "\n");
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.ok);
        assertEquals(3, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("d.ogg"));
    }

    /** 版本行取**最大**：乱序（手改、两次压缩交错）时不能把版本读回去。 */
    @Test
    public void versionTakesMaximum() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":9}\n{\"op\":\"v\",\"v\":4}\n");
        TrackCatalog catalog = new TrackCatalog();
        assertEquals(9, CatalogIndex.load(catalog).version);
    }

    /** 增量与全量等价：`delta` 写出去再读回来，结果与内存那份一致。 */
    @Test
    public void deltaRoundTrip() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        TrackId a = TrackId.parseOrNull(hex('a'));
        TrackId b = TrackId.parseOrNull(hex('b'));
        catalog.add(new TrackEntry(a, "a.ogg", 100L, 0L, Codec.VORBIS));
        catalog.add(new TrackEntry(b, "b.ogg", 200L, 0L, Codec.VORBIS));
        catalog.updateDuration(a, 5000L);

        // 这一轮只动了 a（补时长）——这正是"改一首不重写整表"的场景
        List<String> dirty = new ArrayList<String>();
        dirty.add(a.hex());
        byte[] lines = CatalogIndex.delta(catalog, 12, true, null, null, dirty);
        write(new String(lines, StandardCharsets.UTF_8)
            // 后面再来一轮：b 被删
            + "{\"op\":\"del\",\"id\":\"" + b.hex() + "\"}\n");

        TrackCatalog replayed = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(replayed);
        assertEquals(12, result.version);
        assertEquals(1, replayed.size());
        assertNotNull(replayed.entryByName("a.ogg"));
        assertEquals(5000L, replayed.entryByName("a.ogg").durationMs());
        assertNull(replayed.entryByName("b.ogg"));
    }

    /** 迁移：只有旧 `index.json` 时读得出来，并且标 `migrated`（调用方要立刻压缩出 ndjson）。 */
    @Test
    public void legacyFileIsMigrationSource() throws Exception {
        clearFiles();
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.INDEX);
        legacy.getParentFile().mkdirs();
        Files.write(legacy.toPath(), ("{\"version\":5,\"tracks\":[" + put(hex('e'), "e.ogg", 9L)
            + "]}").getBytes(StandardCharsets.UTF_8));
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.migrated);
        assertEquals(5, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("e.ogg"));
    }

    /** 压缩产物能被自己读回来（`v` 行 + 每首一条 put 行）。 */
    @Test
    public void compactedOutputReplays() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        LinkedHashMap<String, Long> mtimes = new LinkedHashMap<String, Long>();
        catalog.add(new TrackEntry(TrackId.parseOrNull(hex('f')), "f.ogg", 1L, 0L, Codec.VORBIS));
        mtimes.put("f.ogg", Long.valueOf(123L));
        byte[] bytes = CatalogIndex.compacted(catalog, 21, mtimes, null).encode();
        write(new String(bytes, StandardCharsets.UTF_8));

        TrackCatalog replayed = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(replayed);
        assertEquals(21, result.version);
        assertEquals(1, replayed.size());
        assertEquals(123L, result.mtimes.get("f.ogg").longValue());
    }
}
