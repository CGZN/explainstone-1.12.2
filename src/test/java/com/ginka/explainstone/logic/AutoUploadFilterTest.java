package com.ginka.explainstone.logic;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/** {@link AutoUploadFilter}：投放口新文件要不要自动上传。 */
public class AutoUploadFilterTest {

    private static final long MAX = 32L * 1024L * 1024L;

    private static Set<String> server(String... names) {
        Set<String> out = new HashSet<String>();
        for (String name : names) {
            out.add(name);
        }
        return out;
    }

    @Test
    public void newValidOggIsConsidered() {
        assertTrue(AutoUploadFilter.shouldConsider("a.ogg", 1024L, MAX, server()));
    }

    /** 服务端已经有这个名字：不必传（传了也会被拒），交给目录同步显示即可。 */
    @Test
    public void knownNameSkipped() {
        assertFalse(AutoUploadFilter.shouldConsider("a.ogg", 1024L, MAX, server("a.ogg")));
    }

    /** 列表还不知道时一律不放行：不知道服务端有什么，等于盲目重传。 */
    @Test
    public void unknownCatalogBlocks() {
        assertFalse(AutoUploadFilter.shouldConsider("a.ogg", 1024L, MAX, null));
    }

    /** 扩展名不对 / 名字带路径：与手工上传同一套规则，自动通道不能更宽松。 */
    @Test
    public void badNamesRejected() {
        assertFalse(AutoUploadFilter.shouldConsider("a.mp3", 1024L, MAX, server()));
        assertFalse(AutoUploadFilter.shouldConsider("../a.ogg", 1024L, MAX, server()));
        assertFalse(AutoUploadFilter.shouldConsider("", 1024L, MAX, server()));
        assertFalse(AutoUploadFilter.shouldConsider(null, 1024L, MAX, server()));
    }

    /** 0 字节是"正在拷贝"，超上限服务端必然拒收：都不进队列。 */
    @Test
    public void sizeBounds() {
        assertFalse(AutoUploadFilter.shouldConsider("a.ogg", 0L, MAX, server()));
        assertFalse(AutoUploadFilter.shouldConsider("a.ogg", MAX + 1L, MAX, server()));
        assertTrue(AutoUploadFilter.shouldConsider("a.ogg", MAX, MAX, server()));
    }
}
