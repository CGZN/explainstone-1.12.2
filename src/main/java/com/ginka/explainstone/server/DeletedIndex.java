package com.ginka.explainstone.server;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * `deleted.ndjson` 的读写：服务端「哪些歌被删过」的账本。
 *
 * <p>为什么单独一个文件、不塞进 `index.ndjson`：`index.ndjson` 是**当前事实**（决策 AF：唯一事实来源），
 * 被删掉的东西不在事实里；这个账本恰恰记的是"已经不存在的那些"。两者混在一起，
 * 一次索引重写/迁移就可能把账本一起丢掉，而它丢了的后果是"提交时不再提示"，属于静默退化。
 *
 * <p><b>行格式</b>（4.2.7 起）：
 * <pre>
 *   {"op":"add","id":"&lt;sha1&gt;","name":"x.ogg"}
 *   {"op":"del","id":"&lt;sha1&gt;"}
 * </pre>
 * 4.2.6 及以前是 `<sha1>\t<名字>` 一行一条的紧凑格式。改成 JSON 行是为了和另外两份用同一套
 * 解析与压缩（坏行规则、op 语义都一致），代价是每行多几十字节——账本上限 {@link
 * DeletedTracks#MAX_RECORDS} 条，总共差几十 KB，可以接受。
 *
 * <p>迁移：`deleted.ndjson` 不存在时读 `deleted.json` 一次，并由调用方立刻压缩出 ndjson。
 */
final class DeletedIndex {

    private static final String OP_ADD = "add";
    private static final String OP_DELETE = "del";

    private static final Gson GSON = new GsonBuilder().create();

    private DeletedIndex() {
    }

    static File file() {
        return WriteQueue.file(WriteQueue.Kind.DELETED);
    }

    /**
     * 读盘：优先 ndjson，没有再读迁移前的行式文件。
     *
     * @return 读到的账本；{@code migrated = true} 表示读的是旧格式，调用方要立刻压缩一份 ndjson
     */
    static Load load() {
        File ndjson = file();
        // **0 字节就是"空账本"，不回退旧格式**：空账本压缩出来本来就是 0 字节（没有版本行可写），
        // 与"被外部清空"无法区分；而账本丢了只影响"上传时要不要提示删过"，不像索引那样一丢就是
        // 列表全空（那边的 0 字节防御见 {@link CatalogIndex#load}）。若在这里回退，迁移后旧文件
        // 还在，空账本会让旧账本每次启动都被重新读回来。
        if (ndjson.isFile()) {
            return replay(ndjson);
        }
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.DELETED);
        if (legacy.isFile()) {
            return migrate(legacy);
        }
        return new Load(new DeletedTracks(), false);
    }

    /** 读盘结果 + 是否需要迁移。 */
    static final class Load {
        final DeletedTracks tracks;
        final boolean migrated;

        Load(DeletedTracks tracks, boolean migrated) {
            this.tracks = tracks;
            this.migrated = migrated;
        }
    }

    private static Load replay(File file) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.warn("deleted read failed file=" + file.getAbsolutePath());
            return new Load(new DeletedTracks(), false);
        }
        DeletedTracks tracks = new DeletedTracks();
        int bad = 0;
        for (String text : lines) {
            Line line;
            try {
                line = GSON.fromJson(text, Line.class);
            } catch (RuntimeException e) {
                bad++;
                continue;
            }
            if (line == null || line.op == null) {
                bad++;
                continue;
            }
            TrackId id = TrackId.parseOrNull(line.id);
            if (id == null) {
                bad++;
                continue;
            }
            if (OP_DELETE.equals(line.op)) {
                tracks.forget(id);
                continue;
            }
            if (OP_ADD.equals(line.op)) {
                // record 自带"按 id 去重并放队尾"的语义，重放顺序与原文件一致
                tracks.record(id, line.name == null ? "" : line.name);
                continue;
            }
            bad++;
        }
        if (bad > 0) {
            Log.warn("deleted rows skipped count=" + bad + " file=" + file.getAbsolutePath());
        }
        return new Load(tracks, false);
    }

    /** 迁移路径：4.2.6 的 `<sha1>\t<名字>` 一行一条。 */
    private static Load migrate(File file) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.warn("deleted read failed file=" + file.getAbsolutePath());
            return new Load(new DeletedTracks(), false);
        }
        DeletedTracks tracks = DeletedTracks.fromLines(new java.util.ArrayList<String>(lines));
        Log.info("deleted legacy migrated records=" + tracks.size()
            + " file=" + file.getAbsolutePath());
        return new Load(tracks, true);
    }

    // ------------------------------------------------------------------ 增量

    /**
     * 把"这一轮动过的 id"按**当前账本状态**编成 add / del 行（主线程调用）。
     *
     * <p>与 {@link CatalogIndex#delta} 同一条思路：只编变过的那几条，不重写整本账。
     */
    static byte[] delta(DeletedTracks tracks, Collection<String> dirtyHex) {
        if (dirtyHex == null || dirtyHex.isEmpty()) {
            return new byte[0];
        }
        // 一次遍历建索引：账本上限 512 条，比逐条 dirty × 逐条账本(O(n²))便宜得多
        Map<String, String> names = new HashMap<String, String>(tracks.size() * 2);
        for (DeletedTracks.Record record : tracks.records()) {
            if (record.id() != null) {
                names.put(record.id().hex(), record.name() == null ? "" : record.name());
            }
        }
        StringBuilder builder = new StringBuilder(dirtyHex.size() * 80);
        for (String hex : dirtyHex) {
            TrackId id = TrackId.parseOrNull(hex);
            if (id == null) {
                continue;
            }
            String name = names.get(id.hex());
            if (name == null) {
                builder.append("{\"op\":\"").append(OP_DELETE).append("\",\"id\":\"")
                    .append(id.hex()).append("\"}\n");
            } else {
                builder.append("{\"op\":\"").append(OP_ADD).append("\",\"id\":\"")
                    .append(id.hex()).append("\",\"name\":").append(GSON.toJson(name))
                    .append("}\n");
            }
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 压缩

    /** 拍一份全量快照（主线程）：把当前账本复制成行文本，之后不再看 {@code tracks}。 */
    static WriteQueue.Snapshot compacted(DeletedTracks tracks) {
        if (tracks == null) {
            return null;
        }
        final List<DeletedTracks.Record> records =
            new java.util.ArrayList<DeletedTracks.Record>(tracks.records());
        return new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                StringBuilder builder = new StringBuilder(records.size() * 80);
                for (DeletedTracks.Record record : records) {
                    if (record.id() == null) {
                        continue;
                    }
                    builder.append("{\"op\":\"").append(OP_ADD).append("\",\"id\":\"")
                        .append(record.id().hex()).append("\",\"name\":")
                        .append(GSON.toJson(record.name() == null ? "" : record.name()))
                        .append("}\n");
                }
                return builder.toString().getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    /** 一行记录。 */
    private static final class Line {
        String op;
        String id;
        String name;
    }
}
