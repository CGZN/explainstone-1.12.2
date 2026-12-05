package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * 投放口容量判据：**淘汰谁、什么时候不淘汰、单文件上限怎么算**。
 *
 * <p>这几条一旦错了，后果是"刚放进来的歌被删了"或者"删了不该删的那首"，都不是能靠日志补救的事。
 */
public class DropCapacityTest {

    private static final long MIB = 1024L * 1024L;

    private static DropCapacity.Item item(String name, long mib, long addedAt) {
        return new DropCapacity.Item(name, mib * MIB, addedAt);
    }

    @Test
    public void underLimitKeepsEverything() {
        List<DropCapacity.Item> files = Arrays.asList(
            item("a.ogg", 10, 100), item("b.ogg", 10, 200));
        assertTrue(DropCapacity.plan(files, 100 * MIB).isEmpty());
        assertFalse(DropCapacity.overLimit(files, 100 * MIB));
    }

    @Test
    public void exactlyAtLimitKeepsEverything() {
        // 边界写成 `<= limit` 还是 `< limit`：正好装满不算超，不该有人被删
        List<DropCapacity.Item> files = Arrays.asList(
            item("a.ogg", 40, 100), item("b.ogg", 60, 200));
        assertTrue(DropCapacity.plan(files, 100 * MIB).isEmpty());
        assertFalse(DropCapacity.overLimit(files, 100 * MIB));
    }

    @Test
    public void oneByteOverEvictsTheOldest() {
        List<DropCapacity.Item> files = Arrays.asList(
            item("new.ogg", 50, 200), item("old.ogg", 50, 100));
        assertEquals(Collections.singletonList("old.ogg"),
            DropCapacity.plan(files, 100 * MIB - 1));
    }

    @Test
    public void zeroAddedAtIsOldest() {
        // addedAt == 0 是升级前就存在的条目：它确实最老，要排在任何带时间的前面
        List<DropCapacity.Item> files = Arrays.asList(
            item("fresh.ogg", 40, 5000), item("legacy.ogg", 40, 0), item("mid.ogg", 40, 3000));
        assertEquals(Collections.singletonList("legacy.ogg"),
            DropCapacity.plan(files, 80 * MIB));
    }

    @Test
    public void sameAddedAtBreaksTiesByName() {
        // 同一毫秒拷进来两首：结果必须确定，否则两次扫描可能删不同的文件
        List<DropCapacity.Item> files = Arrays.asList(
            item("b.ogg", 40, 100), item("A.ogg", 40, 100));
        assertEquals(Collections.singletonList("A.ogg"),
            DropCapacity.plan(files, 40 * MIB));
        // 输入顺序反过来，结果必须一样
        List<DropCapacity.Item> reversed = Arrays.asList(
            item("A.ogg", 40, 100), item("b.ogg", 40, 100));
        assertEquals(Collections.singletonList("A.ogg"),
            DropCapacity.plan(reversed, 40 * MIB));
    }

    @Test
    public void evictsUntilItFits() {
        List<DropCapacity.Item> files = Arrays.asList(
            item("d.ogg", 30, 400), item("a.ogg", 30, 100),
            item("c.ogg", 30, 300), item("b.ogg", 30, 200));
        // 120 MiB 降到 60 MiB：最老的两首要走
        assertEquals(Arrays.asList("a.ogg", "b.ogg"),
            DropCapacity.plan(files, 60 * MIB));
    }

    @Test
    public void singleFileLargerThanLimitIsEvictedAlone() {
        // 总上限被配得比这首还小：它自己就装不下，删完就结束（不会把别的也拖下水）
        List<DropCapacity.Item> files = Arrays.asList(
            item("huge.ogg", 40, 100), item("small.ogg", 1, 200));
        assertEquals(Collections.singletonList("huge.ogg"),
            DropCapacity.plan(files, 8 * MIB));
    }

    @Test
    public void nullAndEmptyInputsAreSafe() {
        assertTrue(DropCapacity.plan(null, 10 * MIB).isEmpty());
        assertTrue(DropCapacity.plan(new ArrayList<DropCapacity.Item>(), 10 * MIB).isEmpty());
    }

    @Test
    public void sanitizeRaisesTinyValues() {        assertEquals(DropCapacity.DEFAULT_BYTES, DropCapacity.sanitizeLimit(0L));
        assertEquals(DropCapacity.DEFAULT_BYTES, DropCapacity.sanitizeLimit(-5L));
        assertEquals(DropCapacity.MIN_BYTES, DropCapacity.sanitizeLimit(1L));
        assertEquals(64 * MIB, DropCapacity.sanitizeLimit(64 * MIB));
    }

    @Test
    public void singleFileLimitIsTheSmallerOfTheTwo() {
        // 默认 1 GiB：单文件仍受协议的 32 MiB 约束
        assertEquals(TransferLimits.MAX_TRACK_BYTES,
            DropCapacity.singleFileLimit(DropCapacity.DEFAULT_BYTES));
        // 总上限配成 8 MiB：单文件上限跟着降到 8 MiB，扫描与上传都按它拒收
        assertEquals(8 * MIB, DropCapacity.singleFileLimit(8 * MIB));
        // 配成下限（1 MiB）：单文件也只能是 1 MiB
        assertEquals(DropCapacity.MIN_BYTES, DropCapacity.singleFileLimit(DropCapacity.MIN_BYTES));
        // 0 = 没设，回默认上限，单文件仍是 32 MiB
        assertEquals(TransferLimits.MAX_TRACK_BYTES, DropCapacity.singleFileLimit(0L));
    }

    // ---------------------------------------------------------------- 拒收区（4.2.5）

    @Test
    public void rejectLimitHasItsOwnDefaultAndFloor() {
        // 0 / 负数 = 没设 -> 512 MiB
        assertEquals(512 * MIB, DropCapacity.DEFAULT_REJECT_BYTES);
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, DropCapacity.sanitizeRejectLimit(0L));
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, DropCapacity.sanitizeRejectLimit(-1L));
        // 比下限（16 MiB）小就抬到下限——**不是投放口那套 1 MiB 下限**
        assertEquals(DropCapacity.MIN_REJECT_BYTES, DropCapacity.sanitizeRejectLimit(1L));
        assertEquals(64 * MIB, DropCapacity.sanitizeRejectLimit(64 * MIB));
    }

    @Test
    public void rejectEvictionKeepsTheNewestRejections() {
        // 三份 200 MiB 的失败品，上限 512 MiB：只删最久以前被拒的那一份，最近两份留着让人回头看
        List<DropCapacity.Item> files = Arrays.asList(
            item("old.ogg", 200, 100), item("mid.ogg", 200, 200), item("new.ogg", 200, 300));
        assertEquals(Collections.singletonList("old.ogg"),
            DropCapacity.planReject(files, 512 * MIB));
        // 上限留够三份的量：一份都不删
        assertTrue(DropCapacity.planReject(files, 600 * MIB).isEmpty());
    }

    @Test
    public void rejectPlanUsesRejectFloorNotDropFloor() {
        // 配置写成 4 MiB：投放口按 4 MiB 判，10 MiB 的一份就要删；
        // 拒收区的下限是 16 MiB（一份失败品本来就比 16 MiB 大），同一个 4 MiB 被抬到 16 MiB，
        // 于是 10 MiB 反而放得下。两套下限共用的话，这条会失败
        List<DropCapacity.Item> files = Collections.singletonList(item("a.ogg", 10, 100));
        assertEquals(Collections.singletonList("a.ogg"), DropCapacity.plan(files, 4 * MIB));
        assertTrue(DropCapacity.planReject(files, 4 * MIB).isEmpty());
    }

    @Test
    public void rejectPlanIsSafeWithNullAndEmpty() {
        assertTrue(DropCapacity.planReject(null, 512 * MIB).isEmpty());
        assertTrue(DropCapacity.planReject(new ArrayList<DropCapacity.Item>(), 512 * MIB).isEmpty());
    }
}
