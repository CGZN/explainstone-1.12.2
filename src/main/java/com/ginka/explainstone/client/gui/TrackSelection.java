package com.ginka.explainstone.client.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * **主界面的勾选（草稿）**：哪几行、勾了哪些、哪些已经不在服务端目录里。
 *
 * <p>为什么单独一个类：这三件事原本散在 `SpeakerScreen` 里（`rows` / `checked` / `missing` 三个
 * 字段 + 每处都要自己维护它们的一致性），4.3.0 又加了「全选 / 清除选择 / 反向选择」三个按钮，
 * 再塞进界面就会变成"点一下按钮，四行代码改三个集合"。这里把它们收成一份状态，界面只问结果。
 *
 * <p><b>仍是草稿</b>（决策 BG）：不落盘、不发包，关界面即丢；提交后以服务端回执为准
 * （{@link #replaceWith(List)}）。
 *
 * <p><b>缺失项不静默丢掉</b>：勾着但目录里已经没有的名字会留在列表末尾并标出来——一次刷新
 * 就把玩家的勾选悄悄改掉，和服务端 {@code /es add} 保留缺失项的口径正好相反。
 */
public final class TrackSelection {

    /** 服务端目录（顺序就是列表顺序）。 */
    private final List<String> catalog = new ArrayList<String>();
    private final Set<String> known = new HashSet<String>();
    /** 勾选，保序。 */
    private final LinkedHashSet<String> checked = new LinkedHashSet<String>();
    /** 显示用的行：目录在前，勾着的缺失项补在末尾。 */
    private final List<String> rows = new ArrayList<String>();
    /** {@link #rows} 里"勾着但目录里没有"的那些。 */
    private final Set<String> missing = new HashSet<String>();
    private boolean seeded;

    /** 换一份目录（服务端列表变了）。勾选与缺失项按新目录重算，已有的勾选一条都不丢。 */
    public void updateCatalog(List<String> names) {
        catalog.clear();
        known.clear();
        if (names != null) {
            for (String name : names) {
                if (name != null && known.add(name)) {
                    catalog.add(name);
                }
            }
        }
        rebuildRows();
    }

    private void rebuildRows() {
        rows.clear();
        rows.addAll(catalog);
        missing.clear();
        for (String name : checked) {
            if (!known.contains(name)) {
                rows.add(name);
                missing.add(name);
            }
        }
    }

    /** 列表要画的行（目录 + 缺失项）。 */
    public List<String> rows() {
        return Collections.unmodifiableList(rows);
    }

    public boolean isChecked(String name) {
        return checked.contains(name);
    }

    /** 这一行是不是"勾着但目录里已经没有了"。 */
    public boolean isMissing(String name) {
        return missing.contains(name);
    }

    public int size() {
        return checked.size();
    }

    public boolean isEmpty() {
        return checked.isEmpty();
    }

    /** 提交要发的那一份（保序）。 */
    public List<String> list() {
        return new ArrayList<String>(checked);
    }

    /** 点一行：勾上 / 取消。取消一个缺失项会顺手把它从列表里去掉（它已经没有理由占一行）。 */
    public void toggle(String name) {
        if (name == null) {
            return;
        }
        if (!checked.remove(name)) {
            checked.add(name);
            return;
        }
        if (missing.contains(name)) {
            rebuildRows();
        }
    }

    /** 全选：勾上当前列表里的每一行（目录 + 已有的缺失项）。 */
    public void selectAll() {
        checked.addAll(rows);
    }

    /** 清除选择：一首都不勾，缺失项也随之从列表里消失。 */
    public void clear() {
        checked.clear();
        rebuildRows();
    }

    /**
     * 反向选择：可见行逐行取反。
     *
     * <p>先拍一份"原来勾了什么"再清空，因为 {@link #rows} 里同时有勾着与没勾着的行——
     * 边遍历边改会把"这一行刚被勾上"当成"原来就勾着"。
     */
    public void invert() {
        List<String> before = new ArrayList<String>(rows);
        Set<String> wasChecked = new HashSet<String>(checked);
        checked.clear();
        for (String name : before) {
            if (!wasChecked.contains(name)) {
                checked.add(name);
            }
        }
        rebuildRows();
    }

    /**
     * 打开界面时用方块的当前列表填一次勾选（**只填一次，且只在玩家还没动过时**）。
     *
     * <p>不填的话，玩家什么都不改直接点「提交」，发出去的就是空列表——等于把方块的列表清空。
     *
     * @return 这次是否真的填了
     */
    public boolean seed(List<String> tracks) {
        if (seeded || !checked.isEmpty() || tracks == null) {
            return false;
        }
        checked.addAll(tracks);
        seeded = true;
        rebuildRows();
        return true;
    }

    public boolean seeded() {
        return seeded;
    }

    /** 服务端回执：以它为准换掉勾选（不做乐观更新，所以这是"成功"的唯一证据）。 */
    public void replaceWith(List<String> tracks) {
        checked.clear();
        if (tracks != null) {
            checked.addAll(tracks);
        }
        seeded = true;
        rebuildRows();
    }
}
