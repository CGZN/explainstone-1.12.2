package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.media.TrackId;

/**
 * **被服务端删掉过的曲目记录**（决策 AJ 的补充，0.10.10）。
 *
 * <p>为什么要有：条目被摘掉之后，客户端手里那份草稿仍然指着那个名字（草稿只增不删，决策 AE）。
 * 玩家再提交时，服务端只会把这些名字当成"没这个文件"而已，界面上却看不出"它是被删的"还是
 * "它是刚上传还没登记"。记下"删过什么"，才能在提交前问一句"这首服务端删过，还提交吗"。
 *
 * <p><b>身份只有内容（哈希）一条</b>：改名不算另一首歌。同一份内容换个名字传回来，仍然是"删过的
 * 那一首"——玩家要的是"这首歌回来了没有"，不是"这个文件名出现过没有"。所以：
 * <ul>
 *   <li>{@link #record} 按 id 去重（同一个 id 只留一条，名字跟着最新那次删的走）；</li>
 *   <li>{@link #contains} 只比 id，名字不参与判定；</li>
 *   <li>{@link #forget} 也是按 id 抹（一份内容重新登记了，就该把这条彻底抹掉）。</li>
 * </ul>
 * 名字只用来给人看（日志、排查），不参与任何判定。
 *
 * <p>上限 {@link #MAX_RECORDS}：这是**只增不减**的账本（重新登记时才会抹掉一条），不封顶的话
 * 反复删/传会把 `deleted.json` 与每客户端的同步包越养越大。超了丢最早的——记录只是提示，
 * 不是法律档案。
 *
 * <p>纯逻辑（无 `net.minecraft`、无文件 IO），存盘在 {@code server.DeletedIndex}，单测见
 * {@code DeletedTracksTest}。
 */
public final class DeletedTracks {

    /** 最多记这么多条，超了丢最早的。 */
    public static final int MAX_RECORDS = 512;

    /** 一条记录：内容哈希 + 最近一次删掉时它叫什么（名字只给人看）。 */
    public static final class Record {
        private final TrackId id;
        private final String name;

        public Record(TrackId id, String name) {
            this.id = id;
            this.name = name;
        }

        public TrackId id() {
            return id;
        }

        public String name() {
            return name;
        }

        @Override
        public String toString() {
            return name + " (" + (id == null ? "?" : id.shortHex()) + ")";
        }
    }

    private final List<Record> records = new ArrayList<Record>();

    /**
     * 记一条：**按内容去重**，同一个 id 只留一条（名字更新成最近这次删的名字），并挪到队尾。
     *
     * <p>id 为空时不记：没有内容的记录无法判定任何东西。
     */
    public void record(TrackId id, String name) {
        if (id == null) {
            return;
        }
        forget(id);
        records.add(new Record(id, name == null ? "" : name));
        while (records.size() > MAX_RECORDS) {
            records.remove(0);
        }
    }

    /**
     * 抹掉这份内容的记录（同一份内容以任何名字重新登记时调用）。
     *
     * @return 真的删掉了才 true——调用方据此决定要不要落盘
     */
    public boolean forget(TrackId id) {
        if (id == null) {
            return false;
        }
        boolean removed = false;
        for (int i = records.size() - 1; i >= 0; i--) {
            if (id.equals(records.get(i).id())) {
                records.remove(i);
                removed = true;
            }
        }
        return removed;
    }

    /** **这份内容**被删过吗：只比哈希，名字不影响结果。 */
    public boolean contains(TrackId id) {
        if (id == null) {
            return false;
        }
        for (Record record : records) {
            if (id.equals(record.id())) {
                return true;
            }
        }
        return false;
    }

    public List<Record> records() {
        return Collections.unmodifiableList(records);
    }

    public int size() {
        return records.size();
    }

    public boolean isEmpty() {
        return records.isEmpty();
    }

    public void clear() {
        records.clear();
    }

    /** 存盘用：一行一条 `id\thex`，name 放最后（名字里不会有 tab——上传/扫描都校验过）。 */
    public List<String> toLines() {
        List<String> lines = new ArrayList<String>(records.size());
        for (Record record : records) {
            String hex = record.id() == null ? "" : record.id().hex();
            lines.add(hex + "\t" + record.name());
        }
        return lines;
    }

    /** 读盘用：认不出的行直接跳过（旧文件、手改坏一行都不该让服务端起不来）。 */
    public static DeletedTracks fromLines(List<String> lines) {
        DeletedTracks tracks = new DeletedTracks();
        if (lines == null) {
            return tracks;
        }
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            TrackId id = TrackId.parseOrNull(line.substring(0, tab).trim());
            if (id == null) {
                continue;
            }
            String name = tab + 1 < line.length() ? line.substring(tab + 1).trim() : "";
            tracks.record(id, name);
        }
        return tracks;
    }
}
