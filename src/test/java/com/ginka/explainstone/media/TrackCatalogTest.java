package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * {@link TrackCatalog} 的唯一性、别名解析与版本号。
 *
 * <p>这些不变量是"旧存档不坏"的地基：名字只能指向一个 id、解析不到的**保留**而不是删、
 * 同名不同内容的上传必须被拒。
 */
public class TrackCatalogTest {

    private static TrackId id(char fill) {
        StringBuilder builder = new StringBuilder(40);
        for (int i = 0; i < 40; i++) {
            builder.append(fill);
        }
        return TrackId.of(builder.toString());
    }

    private static TrackEntry entry(char fill, String name, long size) {
        return new TrackEntry(id(fill), name, size, 180000L);
    }

    @Test
    public void addNewEntryRaisesVersion() {
        TrackCatalog catalog = new TrackCatalog();
        assertEquals(0, catalog.version());
        assertEquals(TrackCatalog.AddResult.ADDED, catalog.add(entry('a', "a.ogg", 100L)));
        assertEquals(1, catalog.size());
        assertEquals(1, catalog.version());
        assertNotNull(catalog.entry(id('a')));
    }

    /** 同 id 同名字再传一次：幂等，不涨版本、不改体积。 */
    @Test
    public void reAddingSameIdWithSameNameIsIdempotent() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        int version = catalog.version();

        TrackCatalog.AddResult result = catalog.add(new TrackEntry(id('a'), "a.ogg", 999L, 1L));

        assertEquals(TrackCatalog.AddResult.ALREADY_PRESENT, result);
        assertEquals(version, catalog.version());
        assertEquals(100L, catalog.entry(id('a')).sizeBytes());
    }

    /**
     * 同 id 换名字 = 改名（2026-11-25 用户决定）。
     *
     * <p>代价写在断言里：**老名字解析不到**了，旧存档里按老名字引用的方块会显示"缺失"。
     * 这条不兼容是明确接受的——名字是别名，`<sha1>` 才是身份。
     */
    @Test
    public void renamingSameIdMovesTheAlias() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "old.ogg", 100L));
        int version = catalog.version();

        TrackCatalog.AddResult result = catalog.add(new TrackEntry(id('a'), "new.ogg", 100L, 180000L));

        assertEquals(TrackCatalog.AddResult.RENAMED, result);
        assertEquals(version + 1, catalog.version());
        assertEquals("new.ogg", catalog.nameOf(id('a')));
        assertNull("老名字应失效", catalog.resolveName("old.ogg"));
        assertEquals(id('a'), catalog.resolveName("new.ogg"));
        // 老存档按老名字解析 → 缺失（不静默丢、不报错）
        assertEquals(Arrays.asList("old.ogg"), catalog.resolveAll(Arrays.asList("old.ogg")).missingNames());
    }

    /** 改名撞上别人的名字：拒绝，两边都不动。 */
    @Test
    public void renameToTakenNameIsRejected() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        catalog.add(entry('b', "b.ogg", 100L));
        int version = catalog.version();

        TrackCatalog.AddResult result = catalog.add(new TrackEntry(id('a'), "b.ogg", 100L, 180000L));

        assertEquals(TrackCatalog.AddResult.NAME_TAKEN, result);
        assertEquals(version, catalog.version());
        assertEquals("a.ogg", catalog.nameOf(id('a')));
        assertEquals("b.ogg", catalog.nameOf(id('b')));
    }

    /** 同名不同内容：拒绝。允许覆盖的话，旧存档里那首歌会悄悄变成另一首。 */
    @Test
    public void sameNameDifferentContentIsRejected() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "song.ogg", 100L));

        TrackCatalog.AddResult result = catalog.add(entry('b', "song.ogg", 200L));

        assertEquals(TrackCatalog.AddResult.NAME_TAKEN, result);
        assertEquals(1, catalog.size());
        assertEquals(id('a'), catalog.resolveName("song.ogg"));
    }

    @Test
    public void resolveNameAndNameOf() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "晴天.ogg", 100L));

        assertEquals(id('a'), catalog.resolveName("晴天.ogg"));
        assertEquals("晴天.ogg", catalog.nameOf(id('a')));
        assertNull(catalog.resolveName("不存在.ogg"));
        assertNull(catalog.nameOf(id('f')));
        assertNull(catalog.entryByName("不存在.ogg"));
        assertEquals("晴天.ogg", catalog.entryByName("晴天.ogg").name());
    }

    @Test
    public void removeDropsIdAndAlias() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        int version = catalog.version();

        assertTrue(catalog.remove(id('a')));
        assertEquals(version + 1, catalog.version());
        assertEquals(0, catalog.size());
        assertNull(catalog.resolveName("a.ogg"));
        assertFalse(catalog.remove(id('a')));
    }

    @Test
    public void updateDurationBumpsVersionOnlyWhenItChanges() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        int version = catalog.version();

        assertTrue(catalog.updateDuration(id('a'), 240000L));
        assertEquals(240000L, catalog.entry(id('a')).durationMs());
        assertEquals(version + 1, catalog.version());

        // 相同时长再报一次：不涨版本，避免客户端无意义重拉摘要
        assertTrue(catalog.updateDuration(id('a'), 240000L));
        assertEquals(version + 1, catalog.version());

        assertFalse(catalog.updateDuration(id('b'), 1000L));
    }

    /** 时长越界会被夹住：0 保留为"未知"，太短抬到 1 秒，太长压到 30 分钟。 */
    @Test
    public void durationIsClamped() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(new TrackEntry(id('a'), "a.ogg", 10L, 0L));
        assertEquals(0L, catalog.entry(id('a')).durationMs());
        assertFalse(catalog.entry(id('a')).hasDuration());

        catalog.add(new TrackEntry(id('b'), "b.ogg", 10L, 5L));
        assertEquals(TrackEntry.MIN_DURATION_MS, catalog.entry(id('b')).durationMs());

        catalog.add(new TrackEntry(id('c'), "c.ogg", 10L, Long.MAX_VALUE));
        assertEquals(TrackEntry.MAX_DURATION_MS, catalog.entry(id('c')).durationMs());
    }

    /**
     * 旧存档解析：三分类（成功 / 缺失 / 非法）。
     *
     * <p>混成一个列表就分不清"玩家删了文件"与"存档里本来就有脏数据"——前者要显示缺失，
     * 后者要静默丢。
     */
    @Test
    public void resolveAllSeparatesMissingFromInvalid() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        catalog.add(entry('b', "b.ogg", 100L));

        TrackCatalog.ResolvedTracks resolved = catalog.resolveAll(Arrays.asList(
            "b.ogg",
            "../etc/passwd",
            "gone.ogg",
            "a.ogg",
            "a.ogg",
            "not-a-song.txt",
            "",
            null));

        assertEquals(Arrays.asList(id('b'), id('a')), resolved.ids());
        assertEquals(Arrays.asList("gone.ogg"), resolved.missingNames());
        assertEquals(Arrays.asList("../etc/passwd", "not-a-song.txt"), resolved.invalidNames());
    }

    @Test
    public void resolveAllHandlesNullCollection() {
        TrackCatalog catalog = new TrackCatalog();
        TrackCatalog.ResolvedTracks resolved = catalog.resolveAll(null);
        assertTrue(resolved.ids().isEmpty());
        assertTrue(resolved.missingNames().isEmpty());
        assertTrue(resolved.invalidNames().isEmpty());
    }

    @Test
    public void totalBytesSumsEntries() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        catalog.add(entry('b', "b.ogg", 250L));
        assertEquals(350L, catalog.totalBytes());
    }

    /** 快照是副本：调用方拿到的列表不可变，改不动索引。 */
    @Test
    public void entriesIsUnmodifiableSnapshot() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        List<TrackEntry> entries = catalog.entries();
        assertEquals(1, entries.size());
        try {
            entries.add(entry('b', "b.ogg", 100L));
            org.junit.Assert.fail("应当是不可变列表");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void addNullRejected() {
        TrackCatalog catalog = new TrackCatalog();
        try {
            catalog.add(null);
            org.junit.Assert.fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不能为空"));
        }
    }

    /** withDuration 不改 id/名字，只换时长——上传方补报时用。 */
    @Test
    public void withDurationKeepsIdentity() {
        TrackEntry original = entry('a', "a.ogg", 100L);
        TrackEntry updated = original.withDuration(60000L);
        assertSame(original.id(), updated.id());
        assertEquals(original.name(), updated.name());
        assertEquals(60000L, updated.durationMs());
        assertEquals(180000L, original.durationMs());
    }

    /** clear 后索引必须**彻底**空：id 表、名字别名、版本号三样都不能留（服务端关停走这条路）。 */
    @Test
    public void clearDropsIdsAliasesAndVersion() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('a', "a.ogg", 100L));
        catalog.add(entry('b', "b.ogg", 200L));
        assertEquals(2, catalog.version());

        catalog.clear();

        assertEquals(0, catalog.size());
        assertEquals(0, catalog.version());
        assertTrue(catalog.isEmpty());
        assertNull(catalog.entry(id('a')));
        assertNull(catalog.resolveName("a.ogg"));
        assertNull(catalog.nameOf(id('b')));

        // 清完还能当新表用：同名重新登记不该被"上一个世界的别名"挡住
        assertEquals(TrackCatalog.AddResult.ADDED, catalog.add(entry('c', "a.ogg", 300L)));
        assertEquals(1, catalog.version());
        assertEquals(id('c'), catalog.resolveName("a.ogg"));
    }

    @Test
    public void entriesPreserveInsertionOrder() {
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(entry('c', "c.ogg", 1L));
        catalog.add(entry('a', "a.ogg", 1L));
        catalog.add(entry('b', "b.ogg", 1L));
        List<String> names = new ArrayList<String>();
        for (TrackEntry e : catalog.entries()) {
            names.add(e.name());
        }
        assertEquals(Arrays.asList("c.ogg", "a.ogg", "b.ogg"), names);
    }
}
