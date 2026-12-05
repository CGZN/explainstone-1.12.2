package com.ginka.explainstone.server;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * `history.ndjson` 的读写（U12 / 决策 BF）：服务端本地的**内容历史**，按哈希分组。
 *
 * <p><b>只是 IO，规矩不在这里</b>：分组、容量、事件类型全在 {@link History}（纯逻辑、有单测）。
 *
 * <p><b>为什么这份最适合追加写</b>：它本来就是"只加不减"的事件流水（除了容量淘汰）。
 * 4.2.6 以前每记一条事件就要把整份分组结构重写一遍——事件越多、写得越贵，方向是反的。
 * 现在一条事件就是一行，写成本与历史总量无关。
 *
 * <p>行格式：
 * <pre>
 *   {"op":"ev","id":"&lt;sha1&gt;","earlier":0,"at":1764000000000,"kind":"uploaded",
 *    "name":"x.ogg","who":"Steve"}
 * </pre>
 *
 * <p>{@code earlier} 是**组级**的"更早还有 N 条被容量挤掉了"。它只在组内事件超过
 * {@link History#MAX_EVENTS_PER_GROUP} 时才涨，而追加写的时候不知道"这一组最终会涨到多少"，
 * 所以每行都带上**编码那一刻**的值，重放时取该组所有行里的**最大值**（它只会单调增长；
 * 取"最后一条"会被手改乱序的文件带偏）。
 *
 * <p>压缩时同组每条事件都写同一个（最终的）{@code earlier}，重放结果与内存完全一致。
 *
 * <p><b>不下发、不进协议</b>：客户端不需要它，也不该为它多一次同步。认不出的 `kind` 只会被跳过
 * 并记一行日志——将来加了事件类型，旧版本读新文件不至于整份丢掉。
 */
final class HistoryIndex {

    private static final String OP_EVENT = "ev";

    private static final Gson GSON = new GsonBuilder().create();

    private HistoryIndex() {
    }

    static File file() {
        return WriteQueue.file(WriteQueue.Kind.HISTORY);
    }

    /**
     * 读盘：优先 ndjson，没有再读迁移前的整份 {@code history.json}。
     *
     * @return 读到的历史；{@code migrated = true} 表示读的是旧格式，调用方要立刻压缩一份 ndjson
     */
    static Load load() {
        File ndjson = file();
        // **0 字节就是"空历史"**：空历史压缩出来就是 0 字节，与"被外部清空"无法区分；
        // 历史丢了只影响管理员回看，不像索引那样一丢就是列表全空（见 {@link CatalogIndex#load}）。
        // 在这里回退旧格式的话，迁移后旧 `history.json` 还在，空历史会让它每次启动都被重新读回来。
        if (ndjson.isFile()) {
            return replay(ndjson);
        }
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.HISTORY);
        if (legacy.isFile()) {
            return migrate(legacy);
        }
        return new Load(new History(), false);
    }

    /** 读盘结果 + 是否需要迁移。 */
    static final class Load {
        final History history;
        final boolean migrated;

        Load(History history, boolean migrated) {
            this.history = history;
            this.migrated = migrated;
        }
    }

    /**
     * 逐行重放。
     *
     * <p>先把事件按 id 归拢（{@code remove} 再 {@code put} 把组挪到队尾，与 {@link History#record}
     * 的"动过的组放队尾"一致），再整组 {@link History#restore}——**不能逐条 record**，
     * 那会把每条都当成"刚发生"，容量修剪会以错误的方向丢数据（应丢最早的）。
     */
    private static Load replay(File file) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.warn("history read failed file=" + file.getAbsolutePath());
            return new Load(new History(), false);
        }
        Map<String, Acc> byId = new LinkedHashMap<String, Acc>();
        int bad = 0;
        for (String text : lines) {
            Line line;
            try {
                line = GSON.fromJson(text, Line.class);
            } catch (RuntimeException e) {
                bad++;
                continue;
            }
            if (line == null || line.op == null || !OP_EVENT.equals(line.op)) {
                bad++;
                continue;
            }
            TrackId id = TrackId.parseOrNull(line.id);
            History.Kind kind = History.Kind.byId(line.kind);
            if (id == null) {
                bad++;
                continue;
            }
            if (kind == null) {
                // 认不出的事件类型：跳过这一条，不影响同组其它事件（将来加类型时的前向兼容）。
                // **必须说清是哪个 kind**：静默丢掉的话，手改文件或版本错配时看起来就是"没生效"。
                bad++;
                if (bad <= 8) {
                    Log.warn("history event skipped kind=" + line.kind + " file="
                        + file.getAbsolutePath() + " (history is read at startup only)");
                }
                continue;
            }
            Acc acc = byId.remove(id.hex());
            if (acc == null) {
                acc = new Acc(id);
            }
            acc.events.add(new History.Event(line.at, kind, line.name, line.who));
            // earlier 只会单调增长：取最大值而不是"最后一条"——手改过、行序乱了的时候，
            // 最后一条可能比前面小，按它走会把"更早还有 N 条"倒退回去
            acc.earlier = Math.max(acc.earlier, Math.max(0, line.earlier));
            byId.put(id.hex(), acc);
        }
        History history = new History();
        for (Acc acc : byId.values()) {
            history.restore(acc.id, acc.earlier, acc.events);
        }
        if (bad > 0) {
            Log.warn("history rows skipped count=" + bad + " file=" + file.getAbsolutePath()
                + " (history.ndjson is read at startup only)");
        }
        Log.info("history loaded groups=" + history.groupCount()
            + " events=" + history.eventCount() + " file=" + file.getAbsolutePath());
        return new Load(history, false);
    }

    /** 迁移路径：4.2.6 的 {@code { version, groups:[{id,earlier,events:[…]}] }}。 */
    private static Load migrate(File file) {
        Model model;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                StandardCharsets.UTF_8);
            model = GSON.fromJson(text, Model.class);
        } catch (java.io.IOException e) {
            Log.warn("history read failed", e);
            return new Load(new History(), false);
        } catch (RuntimeException e) {
            Log.warn("history corrupt, starting empty", e);
            return new Load(new History(), false);
        }
        History history = new History();
        if (model == null || model.groups == null) {
            return new Load(history, true);
        }
        int skipped = 0;
        for (GroupRow row : model.groups) {
            if (row == null) {
                skipped++;
                continue;
            }
            TrackId id = TrackId.parseOrNull(row.id);
            if (id == null || row.events == null || row.events.isEmpty()) {
                skipped++;
                continue;
            }
            List<History.Event> events = new ArrayList<History.Event>(row.events.size());
            for (EventRow event : row.events) {
                if (event == null) {
                    continue;
                }
                History.Kind kind = History.Kind.byId(event.kind);
                if (kind == null) {
                    skipped++;
                    continue;
                }
                events.add(new History.Event(event.at, kind, event.name, event.who));
            }
            history.restore(id, row.earlier, events);
        }
        if (skipped > 0) {
            Log.warn("history rows skipped count=" + skipped
                + " file=" + file.getAbsolutePath());
        }
        Log.info("history legacy migrated groups=" + history.groupCount()
            + " events=" + history.eventCount() + " file=" + file.getAbsolutePath());
        return new Load(history, true);
    }

    // ------------------------------------------------------------------ 增量

    /**
     * 一条待追加的事件：id + 事件本体。由 {@code CatalogStore} 在记历史时同时入队。
     *
     * <p>为什么不用"脏 id 集合"那一套：历史是**流水**，不是状态。同一个 id 动两次要在文件里
     * 留下两行，用集合会把前一次挤掉——时间线就断了。
     */
    static final class Pending {
        final TrackId id;
        final History.Event event;

        Pending(TrackId id, History.Event event) {
            this.id = id;
            this.event = event;
        }
    }

    /** 把待追加的事件编成行（主线程调用）。 */
    static byte[] delta(History history, List<Pending> pending) {
        if (pending == null || pending.isEmpty()) {
            return new byte[0];
        }
        StringBuilder builder = new StringBuilder(pending.size() * 120);
        for (Pending item : pending) {
            // earlierOf 不做深拷贝：待追加事件可能有几千条，复制整组事件在这里是纯浪费
            int earlier = history.earlierOf(item.id);
            History.Event event = item.event;
            builder.append("{\"op\":\"").append(OP_EVENT).append("\",\"id\":\"")
                .append(item.id.hex()).append("\",\"earlier\":").append(earlier)
                .append(",\"at\":").append(event.atMs())
                .append(",\"kind\":").append(GSON.toJson(event.kind().id()))
                .append(",\"name\":").append(GSON.toJson(event.name()))
                .append(",\"who\":").append(GSON.toJson(event.who()))
                .append("}\n");
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 压缩

    /**
     * 拍一份全量快照（主线程）：把分组/事件复制成不可变数据，之后不再看 {@code history}。
     *
     * <p>{@link History#groups()} 本身已是深拷贝，这里再取一层是因为快照要在**后台线程**上编码，
     * 而 {@code Group} 的字段不可变，直接持有就够——复制只是为了把 {@code earlier} 固定下来。
     */
    static WriteQueue.Snapshot compacted(History history) {
        if (history == null) {
            return null;
        }
        final List<GroupCopy> groups = new ArrayList<GroupCopy>();
        for (History.Group group : history.groups()) {
            GroupCopy copy = new GroupCopy();
            copy.id = group.id().hex();
            copy.earlier = group.earlier();
            for (History.Event event : group.events()) {
                copy.events.add(event);
            }
            groups.add(copy);
        }
        return new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                StringBuilder builder = new StringBuilder(groups.size() * 800);
                for (GroupCopy group : groups) {
                    for (History.Event event : group.events) {
                        builder.append("{\"op\":\"").append(OP_EVENT).append("\",\"id\":\"")
                            .append(group.id).append("\",\"earlier\":").append(group.earlier)
                            .append(",\"at\":").append(event.atMs())
                            .append(",\"kind\":").append(GSON.toJson(event.kind().id()))
                            .append(",\"name\":").append(GSON.toJson(event.name()))
                            .append(",\"who\":").append(GSON.toJson(event.who()))
                            .append("}\n");
                    }
                }
                return builder.toString().getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    /** 组的一份不可变副本（压缩用）。 */
    private static final class GroupCopy {
        String id;
        int earlier;
        final List<History.Event> events = new ArrayList<History.Event>();
    }

    /** 重放时的聚合累加器。 */
    private static final class Acc {
        final TrackId id;
        final List<History.Event> events = new ArrayList<History.Event>();
        int earlier;

        Acc(TrackId id) {
            this.id = id;
        }
    }

    // ------------------------------------------------------------------ 行模型

    /** 迁移前的整份 JSON。 */
    private static final class Model {
        int version;
        List<GroupRow> groups;
    }

    private static final class GroupRow {
        String id;
        int earlier;
        List<EventRow> events;
    }

    private static final class EventRow {
        long at;
        String kind;
        String name;
        String who;
    }

    /** 一行业务记录。 */
    private static final class Line {
        String op;
        String id;
        int earlier;
        long at;
        String kind;
        String name;
        String who;
    }
}
