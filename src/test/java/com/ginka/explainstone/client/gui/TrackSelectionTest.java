package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * {@link TrackSelection}：勾选、缺失项、全选 / 清除 / 反选。
 *
 * <p>这里是主界面最容易出"静默改玩家设置"的地方，所以覆盖三类边界：勾着的歌在下一次目录
 * 刷新里消失了怎么处理、反选时缺失项算不算一行、回执带回目录里没有的名字之后列表还看得见吗。
 */
public class TrackSelectionTest {

    private static List<String> names(String... values) {
        return Arrays.asList(values);
    }

    @Test
    public void rowsFollowCatalogOrder() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("b", "a", "c"));
        assertEquals(names("b", "a", "c"), selection.rows());
        assertTrue(selection.isEmpty());
    }

    @Test
    public void toggleChecksAndUnchecks() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        assertTrue(selection.isChecked("a"));
        assertEquals(1, selection.size());
        selection.toggle("a");
        assertFalse(selection.isChecked("a"));
        assertEquals(0, selection.size());
    }

    @Test
    public void missingSelectionStaysVisibleButMarked() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        // 服务端把 a 删了：勾选不静默丢，而是补在末尾并标成缺失
        selection.updateCatalog(names("b"));
        assertEquals(names("b", "a"), selection.rows());
        assertTrue(selection.isMissing("a"));
        assertTrue(selection.isChecked("a"));
    }

    @Test
    public void uncheckingMissingRowDropsItFromList() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        selection.updateCatalog(names("b"));
        assertEquals(2, selection.rows().size());
        selection.toggle("a");
        assertEquals(names("b"), selection.rows());
        assertFalse(selection.isMissing("a"));
    }

    @Test
    public void selectAllTakesEveryVisibleRow() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c"));
        selection.selectAll();
        assertEquals(3, selection.size());
        assertEquals(names("a", "b", "c"), selection.list());
        // 再点一次不会重复
        selection.selectAll();
        assertEquals(3, selection.size());
    }

    @Test
    public void clearDropsEverythingIncludingMissingRows() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.selectAll();
        selection.updateCatalog(names("b"));
        assertEquals(2, selection.rows().size());
        selection.clear();
        assertTrue(selection.isEmpty());
        assertEquals(names("b"), selection.rows());
    }

    @Test
    public void invertTurnsTheWholeListAround() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c", "d"));
        selection.toggle("b");
        selection.invert();
        assertEquals(names("a", "c", "d"), selection.list());
        // 再反选一次回到原样
        selection.invert();
        assertEquals(names("b"), selection.list());
    }

    @Test
    public void invertUnchecksMissingRowsToo() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        selection.updateCatalog(names("b"));
        // 可见行 = [b, a(缺失)]；a 勾着 → 反选后只剩 b
        selection.invert();
        assertEquals(names("b"), selection.list());
        assertEquals(names("b"), selection.rows());
    }

    @Test
    public void seedOnlyFillsOnceAndOnlyWhenEmpty() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        assertTrue(selection.seed(names("a")));
        assertTrue(selection.seeded());
        // 已经种过：快照再来一份也不覆盖（玩家可能刚改过）
        assertFalse(selection.seed(names("b")));
        assertEquals(names("a"), selection.list());
    }

    @Test
    public void seedDoesNothingWhenPlayerAlreadyTickedSomething() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("b");
        assertFalse(selection.seed(names("a")));
        assertEquals(names("b"), selection.list());
    }

    @Test
    public void seedKeepsTracksThatAreNotInTheCatalog() {
        // 方块的列表可以包含目录里没有的名字（服务端保留缺失项）：打开界面时要看得见
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a"));
        selection.seed(names("a", "gone"));
        assertEquals(names("a", "gone"), selection.rows());
        assertTrue(selection.isMissing("gone"));
    }

    @Test
    public void replaceWithReceiptWins() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c"));
        selection.selectAll();
        selection.replaceWith(names("c", "x"));
        assertEquals(names("c", "x"), selection.list());
        assertTrue(selection.isMissing("x"));
        assertTrue(selection.seeded());
    }

    @Test
    public void duplicateCatalogEntriesAreIgnored() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "a", "b"));
        assertEquals(names("a", "b"), selection.rows());
    }

    @Test
    public void nullCatalogMeansEmptyList() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(null);
        assertEquals(Collections.emptyList(), selection.rows());
    }
}
