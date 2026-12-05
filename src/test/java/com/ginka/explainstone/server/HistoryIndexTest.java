package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link HistoryIndex}：事件流水的重放。
 *
 * <p>这里守的是 {@link HistoryIndex} 里最容易写错的两点：
 * <ul>
 *   <li>**组按"最后活动"排序**：文件里事件是按时间追加的、组会交错，重放必须先按 id 聚合，
 *       并把"又动了一次"的组挪到队尾——否则容量淘汰会从最新的一头开始丢；</li>
 *   <li>**{@code earlier} 取最后一条**：它只在组内事件超容量时增长，末条就是最新的值。</li>
 * </ul>
 */
public class HistoryIndexTest {

    private static File root;

    @BeforeClass
    public static void setUp() throws Exception {
        root = Files.createTempDirectory("explainstone-history").toFile();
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

    private static String event(String hex, int earlier, long at, String kind, String name) {
        return "{\"op\":\"ev\",\"id\":\"" + hex + "\",\"earlier\":" + earlier
            + ",\"at\":" + at + ",\"kind\":\"" + kind + "\",\"name\":\"" + name
            + "\",\"who\":\"Steve\"}";
    }

    private static void write(String text) throws Exception {
        File file = HistoryIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** 组交错出现：重放后按"最后一次活动"排序，最后动过的在队尾。 */
    @Test
    public void replayOrdersGroupsByLastActivity() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('a');
        String b = hex('b');
        write(event(a, 0, 100L, "uploaded", "a.ogg") + "\n"
            + event(a, 0, 200L, "deleted", "a.ogg") + "\n"
            + event(b, 0, 300L, "uploaded", "b.ogg") + "\n"
            + event(a, 0, 400L, "reregistered", "a.ogg") + "\n");
        HistoryIndex.Load load = HistoryIndex.load();
        History history = load.history;
        assertEquals(2, history.groupCount());
        assertEquals(4, history.eventCount());
        List<History.Group> groups = new ArrayList<History.Group>(history.groups());
        // a 在 at=400 又动了一次：队尾是 a，队首是 b
        assertEquals(b, groups.get(0).id().hex());
        assertEquals(a, groups.get(1).id().hex());
        assertEquals(3, groups.get(1).size());
        // 组内顺序仍是时间先后
        assertEquals(History.Kind.UPLOADED, groups.get(1).events().get(0).kind());
        assertEquals(History.Kind.REREGISTERED, groups.get(1).events().get(2).kind());
    }

    /** {@code earlier} 取该组最后一条：只在超容量时增长，末条最新。 */
    @Test
    public void earlierTakesLastRow() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('c');
        write(event(a, 0, 1L, "uploaded", "c.ogg") + "\n"
            + event(a, 5, 2L, "deleted", "c.ogg") + "\n");
        History.Group group = HistoryIndex.load().history.group(TrackId.parseOrNull(a));
        assertEquals(5, group.earlier());
    }

    /** 认不出的事件类型只丢那一条，同组其它事件照常恢复（将来加类型时的前向兼容）。 */
    @Test
    public void unknownKindIsSkipped() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('d');
        write(event(a, 0, 1L, "uploaded", "d.ogg") + "\n"
            + event(a, 0, 2L, "blocked_by_future_version", "d.ogg") + "\n"
            + event(a, 0, 3L, "deleted", "d.ogg") + "\n");
        History.Group group = HistoryIndex.load().history.group(TrackId.parseOrNull(a));
        assertEquals(2, group.size());
    }

    /** 增量：`delta` 编出去的事件，重放回来就是同一条时间线。 */
    @Test
    public void deltaRoundTrip() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        TrackId id = TrackId.parseOrNull(hex('e'));
        History history = new History();
        history.record(id, History.Kind.UPLOADED, "e.ogg", "Steve", 1000L);
        List<HistoryIndex.Pending> pending = new ArrayList<HistoryIndex.Pending>();
        pending.add(new HistoryIndex.Pending(id,
            new History.Event(1000L, History.Kind.UPLOADED, "e.ogg", "Steve")));
        byte[] lines = HistoryIndex.delta(history, pending);
        assertTrue(lines.length > 0);
        write(new String(lines, StandardCharsets.UTF_8));

        History replayed = HistoryIndex.load().history;
        assertEquals(1, replayed.groupCount());
        assertEquals(1, replayed.eventCount());
        History.Group group = replayed.group(id);
        assertEquals("e.ogg", group.events().get(0).name());
        assertEquals("Steve", group.events().get(0).who());
        assertEquals(1000L, group.events().get(0).atMs());
    }
}
