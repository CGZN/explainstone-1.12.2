package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * `index.json` 的读写（决策 AF 的"唯一事实来源"）。
 *
 * <p><b>只是 IO，规则不在这里</b>：id 唯一、名字唯一、改名怎么算，全在 {@link TrackCatalog}（纯逻辑、有单测）。
 * 这一层负责的是"别把索引写坏"：先写 `.tmp` 再整体替换，写到一半掉电不会留下半个 JSON。
 *
 * <p>JSON 结构见 §4.3：
 * <pre>
 *   { "version": 12, "tracks": [ { "id": "sha1", "name": "x.ogg", "size": 123,
 *                                  "durationMs": 0, "mtimeMs": 0,
 *                                  "addedBy": "Steve", "addedByUuid": "...", "addedAt": 0 } ] }
 * </pre>
 * `addedBy` / `addedByUuid` / `addedAt` 由 b3（上传）填，是**个人配额的唯一依据**：
 * 不落盘的话，重启后所有人都"没上传过东西"，配额等于不存在。投放口扫描登记的条目这三个字段留空
 * （{@link TrackOwner#untracked()}）——它们不是谁上传的。
 */
public final class CatalogIndex {

    /** 读盘结果。`mtimes` 必须带出去：没有它，重启后第一次扫描会把所有文件当成"变了"重算 sha1。 */
    public static final class LoadResult {
        public final int version;
        public final int count;
        public final boolean ok;
        public final java.util.Map<String, Long> mtimes;
        /** id（40 位十六进制） → 来源记录；老 index 没有这几个字段时为空记录。 */
        public final java.util.Map<String, TrackOwner> owners;

        LoadResult(int version, int count, boolean ok, java.util.Map<String, Long> mtimes,
                   java.util.Map<String, TrackOwner> owners) {
            this.version = version;
            this.count = count;
            this.ok = ok;
            this.mtimes = mtimes;
            this.owners = owners;
        }
    }


    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private CatalogIndex() {
    }

    public static File file() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), "index.json");
    }

    /**
     * 读盘并灌进 {@code catalog}。
     *
     * <p>文件不存在 = 全新安装（返回 version 0，不报错）；文件坏了 = 记一行日志当空处理，
     * **不抛异常**——索引坏掉最多让列表重扫一遍，不该把服务端起不来。
     */
    public static LoadResult load(TrackCatalog catalog) {
        File file = file();
        if (!file.isFile()) {
            return new LoadResult(0, 0, true, new java.util.HashMap<String, Long>(),
                new java.util.HashMap<String, TrackOwner>());
        }
        Model model;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            model = GSON.fromJson(text, Model.class);
        } catch (IOException e) {
            System.err.println("[Explainstone] index read failed: " + e.getMessage());
            return new LoadResult(0, 0, false, new java.util.HashMap<String, Long>(),
                new java.util.HashMap<String, TrackOwner>());
        } catch (RuntimeException e) {
            System.err.println("[Explainstone] index corrupt, starting empty: " + e.getMessage());
            return new LoadResult(0, 0, false, new java.util.HashMap<String, Long>(),
                new java.util.HashMap<String, TrackOwner>());
        }
        if (model == null || model.tracks == null) {
            return new LoadResult(0, 0, false, new java.util.HashMap<String, Long>(),
                new java.util.HashMap<String, TrackOwner>());
        }
        int loaded = 0;
        java.util.Map<String, Long> mtimes = new java.util.HashMap<String, Long>();
        java.util.Map<String, TrackOwner> owners = new java.util.HashMap<String, TrackOwner>();
        for (Row row : model.tracks) {
            if (row == null) {
                continue;
            }
            TrackId id = TrackId.parseOrNull(row.id);
            if (id == null || row.name == null || row.name.isEmpty()) {
                System.err.println("[Explainstone] index row skipped (bad id/name)");
                continue;
            }
            TrackCatalog.AddResult result = catalog.add(
                new TrackEntry(id, row.name, Math.max(0L, row.size), row.durationMs));
            if (result == TrackCatalog.AddResult.NAME_TAKEN) {
                // 两份 index 抢同一个名字（手改过）：留先来的，后面的丢弃并记账
                System.err.println("[Explainstone] index row rejected (name taken): " + row.name);
                continue;
            }
            loaded++;
            mtimes.put(row.name, Long.valueOf(row.mtimeMs));
            owners.put(id.hex(), new TrackOwner(row.addedBy, row.addedByUuid, row.addedAt));
        }
        return new LoadResult(Math.max(0, model.version), loaded, true, mtimes, owners);
    }

    /**
     * 整份写盘。先写 `.tmp` 再替换，避免写一半留下坏文件。
     *
     * @param mtimes 名字 → 投放口里那次见到的 mtime（与 {@code size} 一起判"文件有没有变"）
     * @param owners id → 来源记录（个人配额靠它过重启；b3 起非空）
     */
    public static void save(TrackCatalog catalog, int version, java.util.Map<String, Long> mtimes,
                            java.util.Map<TrackId, TrackOwner> owners) {
        Model model = new Model();
        model.version = version;
        model.tracks = new ArrayList<Row>();
        for (TrackEntry entry : catalog.entries()) {
            Row row = new Row();
            row.id = entry.id().hex();
            row.name = entry.name();
            row.size = entry.sizeBytes();
            row.durationMs = entry.durationMs();
            Long mtime = mtimes == null ? null : mtimes.get(entry.name());
            row.mtimeMs = mtime == null ? 0L : mtime.longValue();
            TrackOwner owner = owners == null ? null : owners.get(entry.id());
            row.addedBy = owner == null ? TrackOwner.NONE : owner.name();
            row.addedByUuid = owner == null ? TrackOwner.NO_UUID : owner.uuid();
            row.addedAt = owner == null ? 0L : owner.addedAt();
            model.tracks.add(row);
        }
        File target = file();
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            System.err.println("[Explainstone] index dir create failed: " + parent);
            return;
        }
        File tmp = new File(target.getPath() + ".tmp");
        try {
            Files.write(tmp.toPath(), GSON.toJson(model).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                // 有些文件系统不支持原子替换（网络盘）：退化成普通覆盖，至少不丢内容
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[Explainstone] index write failed: " + e.getMessage());
            tmp.delete();
        }
    }

    // ------------------------------------------------------------------ JSON 模型

    private static final class Model {
        int version;
        List<Row> tracks;
    }

    private static final class Row {
        String id;
        String name;
        long size;
        long durationMs;
        long mtimeMs;
        String addedBy;
        /** b3 新增：配额按 UUID 统计（改名不该翻倍）；老 index 没有这个字段 → null。 */
        String addedByUuid;
        long addedAt;
    }
}
