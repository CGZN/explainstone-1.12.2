package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/** 内容历史：按内容分组、组内按时间、容量上限与"更早还有 N 条"。 */
public class HistoryTest {

    private static TrackId id(int n) {
        // 40 位十六进制，n 只影响最后几位；不同的 n 一定得到不同的 id
        return TrackId.of(String.format("%040x", Integer.valueOf(n)));
    }

    @Test
    public void recordsGroupByContent() {
        History history = new History();
        history.record(id(1), History.Kind.UPLOADED, "a.ogg", "Steve", 100L);
        history.record(id(1), History.Kind.DELETED, "a.ogg", "server", 200L);
        assertEquals(1, history.groupCount());
        History.Group group = history.group(id(1));
        assertNotNull(group);
        assertEquals(2, group.size());
        assertEquals(History.Kind.UPLOADED, group.events().get(0).kind());
        assertEquals(History.Kind.DELETED, group.events().get(1).kind());
        assertEquals(100L, group.events().get(0).atMs());
    }

    @Test
    public void renameStaysInSameGroup() {
        // 身份只有内容一条：换名字还是同一组，名字只记"当时叫什么"
        History history = new History();
        history.record(id(2), History.Kind.UPLOADED, "old.ogg", "Steve", 1L);
        history.record(id(2), History.Kind.DELETED, "new.ogg", "server", 2L);
        assertEquals(1, history.groupCount());
        History.Group group = history.group(id(2));
        assertEquals(2, group.size());
        assertEquals("new.ogg", group.latestName());
        assertEquals("old.ogg", group.events().get(0).name());
    }

    @Test
    public void differentContentSeparateGroups() {
        History history = new History();
        history.record(id(3), History.Kind.UPLOADED, "a.ogg", "Steve", 1L);
        history.record(id(4), History.Kind.UPLOADED, "b.ogg", "Alex", 2L);
        assertEquals(2, history.groupCount());
        assertEquals(2, history.eventCount());
    }

    @Test
    public void nullIdOrKindIgnored() {
        History history = new History();
        history.record(null, History.Kind.UPLOADED, "a.ogg", "Steve", 1L);
        history.record(id(5), null, "a.ogg", "Steve", 1L);
        assertTrue(history.isEmpty());
        assertEquals(0, history.eventCount());
    }

    @Test
    public void perGroupCapKeepsNewestAndCountsEarlier() {
        History history = new History();
        int total = History.MAX_EVENTS_PER_GROUP + 8;
        for (int i = 0; i < total; i++) {
            history.record(id(6), History.Kind.UPLOADED, "a" + i + ".ogg", "Steve", i);
        }
        History.Group group = history.group(id(6));
        assertEquals(History.MAX_EVENTS_PER_GROUP, group.size());
        assertEquals(8, group.earlier());
        // 丢掉的是最早的 8 条：组内第一条应是第 8 次记录
        assertEquals(8L, group.events().get(0).atMs());
        assertEquals((long) (total - 1), group.events().get(group.size() - 1).atMs());
        assertEquals(1, history.groupCount());
    }

    @Test
    public void activeGroupMovesToEnd() {
        History history = new History();
        history.record(id(7), History.Kind.UPLOADED, "a.ogg", "Steve", 1L);
        history.record(id(8), History.Kind.UPLOADED, "b.ogg", "Alex", 2L);
        history.record(id(7), History.Kind.DELETED, "a.ogg", "server", 3L);
        List<History.Group> groups = history.groups();
        assertEquals(id(8), groups.get(0).id());
        assertEquals(id(7), groups.get(1).id());
    }

    @Test
    public void groupCapEvictsLeastRecentlyActive() {
        History history = new History();
        for (int i = 0; i < History.MAX_GROUPS; i++) {
            history.record(id(i), History.Kind.UPLOADED, "t" + i + ".ogg", "Steve", i);
        }
        assertEquals(History.MAX_GROUPS, history.groupCount());
        // 0 号是最久没动过的：再来一个新组就该把它挤掉
        history.record(id(History.MAX_GROUPS), History.Kind.UPLOADED, "new.ogg", "Steve", 1L);
        assertEquals(History.MAX_GROUPS, history.groupCount());
        assertNull(history.group(id(0)));
        assertNotNull(history.group(id(1)));
        assertNotNull(history.group(id(History.MAX_GROUPS)));
    }

    @Test
    public void snapshotDoesNotFollowLaterWrites() {
        History history = new History();
        history.record(id(9), History.Kind.UPLOADED, "a.ogg", "Steve", 1L);
        History.Group snapshot = history.group(id(9));
        history.record(id(9), History.Kind.DELETED, "a.ogg", "server", 2L);
        assertEquals(1, snapshot.size());
        assertEquals(2, history.group(id(9)).size());
    }

    @Test
    public void groupsListIsReadOnlyCopy() {
        History history = new History();
        history.record(id(10), History.Kind.UPLOADED, "a.ogg", "Steve", 1L);
        List<History.Group> groups = history.groups();
        history.record(id(11), History.Kind.UPLOADED, "b.ogg", "Steve", 2L);
        assertEquals(1, groups.size());
        assertEquals(2, history.groups().size());
    }

    @Test
    public void restoreKeepsFileOrderAndEarlier() {
        History history = new History();
        history.restore(id(12), 3, java.util.Arrays.asList(
            new History.Event(10L, History.Kind.DELETED, "old.ogg", "server"),
            new History.Event(20L, History.Kind.REREGISTERED, "new.ogg", "Steve")));
        History.Group group = history.group(id(12));
        assertEquals(2, group.size());
        assertEquals(3, group.earlier());
        assertEquals(10L, group.events().get(0).atMs());
        assertEquals(20L, group.events().get(1).atMs());
        assertEquals("new.ogg", group.latestName());
    }

    @Test
    public void restoreTrimsOverlongGroup() {
        History history = new History();
        List<History.Event> events = new java.util.ArrayList<History.Event>();
        for (int i = 0; i < History.MAX_EVENTS_PER_GROUP + 2; i++) {
            events.add(new History.Event(i, History.Kind.UPLOADED, "t" + i + ".ogg", "Steve"));
        }
        history.restore(id(13), 0, events);
        History.Group group = history.group(id(13));
        assertEquals(History.MAX_EVENTS_PER_GROUP, group.size());
        assertEquals(2, group.earlier());
        assertEquals(2L, group.events().get(0).atMs());
    }

    @Test
    public void restoreIgnoresEmptyAndNull() {
        History history = new History();
        history.restore(null, 0, java.util.Collections.singletonList(
            new History.Event(1L, History.Kind.UPLOADED, "a.ogg", "Steve")));
        history.restore(id(14), 0, null);
        history.restore(id(14), 0, java.util.Collections.<History.Event>emptyList());
        assertTrue(history.isEmpty());
    }

    @Test
    public void kindsRoundTripAndUnknownRejected() {
        for (History.Kind kind : History.Kind.values()) {
            assertSame(kind, History.Kind.byId(kind.id()));
            assertSame(kind, History.Kind.byId(kind.id().toUpperCase(java.util.Locale.ROOT)));
        }
        assertNull(History.Kind.byId("cooked"));
        assertNull(History.Kind.byId("cleared"));
        assertNull(History.Kind.byId(null));
    }

    @Test
    public void clearEmptiesEverything() {
        History history = new History();
        history.record(id(15), History.Kind.UPLOADED, "a.ogg", "Steve", 1L);
        history.clear();
        assertTrue(history.isEmpty());
        assertEquals(0, history.eventCount());
    }
}
