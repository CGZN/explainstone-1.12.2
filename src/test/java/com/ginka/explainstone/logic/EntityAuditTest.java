package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * 实体审计判据：**缺了该补、该下架，还是先不动**。
 *
 * <p>这几条错了的后果都不是日志能补救的：把"正在落地"的实体下架，它自己会被复制一份再消失；
 * 盘没挂上时把列表清空，管理员以为所有歌都没了；只补不下架，则 `store/` 与投放口都被清空的状态
 * 会一直挂着死条目。
 */
public class EntityAuditTest {

    private static EntityAudit.Item item(int index, String name) {
        return new EntityAudit.Item(TrackId.of(hex(index)), name);
    }

    /** 造一个 40 位十六进制的 id（只要合法且互不相同即可）。 */
    private static String hex(int index) {
        StringBuilder builder = new StringBuilder(40);
        String tail = Integer.toHexString(index);
        for (int i = tail.length(); i < 40; i++) {
            builder.append('0');
        }
        return builder.append(tail).toString();
    }

    /** `store/` 里有这些文件。 */
    private static Set<String> store(String... names) {
        return new HashSet<String>(Arrays.asList(names));
    }

    /** 原件在的名单。 */
    private static EntityAudit.Sources present(final String... names) {
        final Set<String> set = new HashSet<String>(Arrays.asList(names));
        return new EntityAudit.Sources() {
            @Override
            public Boolean has(String name) {
                return Boolean.valueOf(set.contains(name));
            }
        };
    }

    /** 原件"判断不了"（投放口目录没挂上）。 */
    private static EntityAudit.Sources unknown() {
        return new EntityAudit.Sources() {
            @Override
            public Boolean has(String name) {
                return null;
            }
        };
    }

    private static List<EntityAudit.Item> items(EntityAudit.Item... entries) {
        return new ArrayList<EntityAudit.Item>(Arrays.asList(entries));
    }

    @Test
    public void nothingMissingMeansNothingToDo() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a), store(a.entityName()), 1,
            present("a.ogg"));
        assertFalse(plan.changed());
        assertEquals(0, plan.missing());
        assertEquals(0, plan.deferred());
    }

    /** 正在落地（只写了 `.ogg.copy`）不算缺：这时候下架，等于一边复制一边删掉它自己。 */
    @Test
    public void copyInFlightIsNotMissing() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a),
            store(a.entityName() + EntityAudit.COPY_SUFFIX), 1, present("a.ogg"));
        assertFalse(plan.changed());
        assertEquals(0, plan.missing());
    }

    /** 原件还在：补一份，不下架。 */
    @Test
    public void missingWithSourceIsRestored() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a), store(), 1, present("a.ogg"));
        assertEquals(1, plan.missing());
        assertEquals(1, plan.restore().size());
        assertEquals("a.ogg", plan.restore().get(0).name);
        assertTrue(plan.drop().isEmpty());
        assertEquals(0, plan.deferred());
    }

    /** 两处都没有：下架。**不受"每轮补几个"的名额限制**——这条路上没有整文件复制。 */
    @Test
    public void missingWithoutSourceIsDroppedEvenWithNoBudget() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a), store(), 0, present());
        assertEquals(1, plan.drop().size());
        assertTrue(plan.restore().isEmpty());
        assertEquals(0, plan.deferred());
    }

    /** 名额只有 1、两份都缺且原件都在：这一轮补 1 个，另一个推迟（**不是下架**）。 */
    @Test
    public void budgetCapsRestoresNotDrops() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Item b = item(2, "b.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a, b), store(), 1,
            present("a.ogg", "b.ogg"));
        assertEquals(2, plan.missing());
        assertEquals(1, plan.restore().size());
        assertEquals(1, plan.deferred());
        assertTrue(plan.drop().isEmpty());
    }

    /** 一件要补、三件要下架：下架的三件不占补的名额。 */
    @Test
    public void dropsDoNotConsumeRestoreBudget() {
        EntityAudit.Item keep = item(1, "keep.ogg");
        EntityAudit.Item g1 = item(2, "gone1.ogg");
        EntityAudit.Item g2 = item(3, "gone2.ogg");
        EntityAudit.Item g3 = item(4, "gone3.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(keep, g1, g2, g3), store(), 1,
            present("keep.ogg"));
        assertEquals(1, plan.restore().size());
        assertEquals(3, plan.drop().size());
        assertEquals(0, plan.deferred());
    }

    /** 判断不了（投放口目录没挂上）：只推迟，**绝不下架**。 */
    @Test
    public void unknownSourceNeverDrops() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a), store(), 1, unknown());
        assertTrue(plan.drop().isEmpty());
        assertTrue(plan.restore().isEmpty());
        assertEquals(1, plan.deferred());
    }

    /** 连 `store/` 的名单都读不出来（null）：一条结论都不下，不是"全部下架"。 */
    @Test
    public void unreadableStoreListingConcludesNothing() {
        EntityAudit.Item a = item(1, "a.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(a), null, 1, present());
        assertFalse(plan.changed());
        assertEquals(0, plan.missing());
        assertEquals(0, plan.deferred());
    }

    /** 空表、null 条目、缺 id/名字的脏数据：不抛异常，也不产生动作。 */
    @Test
    public void degenerateInputIsIgnored() {
        assertFalse(EntityAudit.plan(null, store(), 1, present()).changed());
        assertFalse(EntityAudit.plan(new ArrayList<EntityAudit.Item>(), store(), 1,
            present()).changed());
        assertFalse(EntityAudit.plan(items(null, new EntityAudit.Item(null, "x.ogg"),
            new EntityAudit.Item(TrackId.of(hex(9)), null)), store(), 1, present()).changed());
    }

    /** 条数口径：missing 含补的、下架的、推迟的。 */
    @Test
    public void missingCountsEveryKind() {
        EntityAudit.Item restore = item(1, "r.ogg");
        EntityAudit.Item drop = item(2, "d.ogg");
        EntityAudit.Item defer = item(3, "f.ogg");
        EntityAudit.Plan plan = EntityAudit.plan(items(restore, drop, defer), store(), 1,
            present("r.ogg", "f.ogg"));
        assertEquals(3, plan.missing());
        assertEquals(1, plan.restore().size());
        assertEquals(1, plan.drop().size());
        assertEquals(1, plan.deferred());
    }
}
