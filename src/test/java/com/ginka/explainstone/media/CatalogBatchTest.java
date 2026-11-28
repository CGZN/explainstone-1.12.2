package com.ginka.explainstone.media;

import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 分片切分的回归网（R4a）。
 *
 * <p>盯着两条不变量：**不重不漏**（所有批合起来正好覆盖全部条目）、**单条超预算也要发**
 * （宁可超一点，也不能因为装不下而把一首歌悄悄丢掉——那会表现成"客户端列表少一首"）。
 */
public class CatalogBatchTest {

    @Test
    public void emptyInputProducesNoBatch() {
        assertTrue(CatalogBatch.plan(new long[0], 1000L, 100).isEmpty());
        assertTrue(CatalogBatch.plan(null, 1000L, 100).isEmpty());
    }

    @Test
    public void everythingInOneBatchWhenItFits() {
        List<int[]> plan = CatalogBatch.plan(costs(3, 60L), 1000L, 100);
        assertEquals(1, plan.size());
        assertEquals(0, plan.get(0)[0]);
        assertEquals(3, plan.get(0)[1]);
    }

    @Test
    public void exactBudgetStillFits() {
        // 4 条 × 60 = 240，正好等于预算：边界不能多切一刀
        List<int[]> plan = CatalogBatch.plan(costs(4, 60L), 240L, 100);
        assertEquals(1, plan.size());
        assertEquals(4, plan.get(0)[1]);
    }

    @Test
    public void oversizedSingleEntryIsStillSent() {
        // 第二条比整个预算还大：它必须独占一批，不能被跳过
        long[] costs = {60L, 5000L, 60L};
        List<int[]> plan = CatalogBatch.plan(costs, 1000L, 100);
        assertEquals(3, plan.size());
        assertEquals(0, plan.get(0)[0]);
        assertEquals(1, plan.get(0)[1]);
        assertEquals(1, plan.get(1)[0]);
        assertEquals(2, plan.get(1)[1]);
        assertEquals(3, plan.get(2)[1]);
    }

    @Test
    public void respectsMaxEntriesPerPacket() {
        List<int[]> plan = CatalogBatch.plan(costs(10, 1L), 100000L, 4);
        assertEquals(3, plan.size());
        assertEquals(4, plan.get(0)[1] - plan.get(0)[0]);
        assertEquals(4, plan.get(1)[1] - plan.get(1)[0]);
        assertEquals(2, plan.get(2)[1] - plan.get(2)[0]);
    }

    @Test
    public void batchesCoverEverythingExactlyOnce() {
        // 600 条 × 60 字节 = 36KB，24KB 预算 -> 必然多批
        int count = 600;
        long maxPayload = 24 * 1024L;
        long[] costs = costs(count, 60L);
        List<int[]> plan = CatalogBatch.plan(costs, maxPayload, 512);

        assertTrue("600 条放不进一个包", plan.size() > 1);
        int expectedOffset = 0;
        for (int[] batch : plan) {
            assertEquals("批必须首尾相接", expectedOffset, batch[0]);
            assertTrue("每批至少一条", batch[1] > batch[0]);
            long sum = 0L;
            for (int i = batch[0]; i < batch[1]; i++) {
                sum += costs[i];
            }
            if (batch[1] - batch[0] > 1) {
                assertTrue("多条的批不能超预算", sum <= maxPayload);
            }
            expectedOffset = batch[1];
        }
        assertEquals("必须覆盖到最后一条", count, expectedOffset);
    }

    @Test
    public void nonPositiveLimitsDoNotLoopForever() {
        List<int[]> plan = CatalogBatch.plan(costs(5, 10L), 0L, 0);
        assertEquals(1, plan.size());
        assertEquals(5, plan.get(0)[1]);
    }

    private static long[] costs(int count, long each) {
        long[] costs = new long[count];
        for (int i = 0; i < count; i++) {
            costs[i] = each;
        }
        return costs;
    }
}
