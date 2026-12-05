package com.ginka.explainstone.server;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * `index.ndjson` 的读写（决策 AF 的"唯一事实来源"）。
 *
 * <p><b>只是 IO，规则不在这里</b>：id 唯一、名字唯一、改名怎么算，全在 {@link TrackCatalog}（纯逻辑、有单测）。
 *
 * <p><b>4.2.7 起是"日志 + 压缩"</b>：文件不再是一份完整 JSON，而是**一行一条记录**，每次变更只追加
 * 一行；攒够了再整体压缩一次（把同一 id 的历史记录并成一条）。所以这个类有三个方向：
 * <ul>
 *   <li>{@link #load} —— 逐行重放（put 覆盖、del 移除、v 取最大），得到当前状态；</li>
 *   <li>{@link #delta} —— 把"这一轮改过的 id"按**当前状态**编成 put / del 行（主线程，几十条，很便宜）；</li>
 *   <li>{@link #compacted} —— 把当前状态全量编成 NDJSON（后台线程，压缩时用）。</li>
 * </ul>
 *
 * <p>行格式：
 * <pre>
 *   {"op":"v","v":12}
 *   {"op":"put","id":"&lt;sha1&gt;","name":"x.ogg","size":123,"durationMs":0,"codec":"opus","mtimeMs":0,...}
 *   {"op":"del","id":"&lt;sha1&gt;"}
 * </pre>
 * {@code v} 取**最大**而不是最后一条：版本号只涨，乱序（手改、截断）时取最大更抗糟。
 *
 * <p><b>为什么用"脏 id 集合"而不是精确 delta</b>：{@code put} 是整行覆盖，所以只要知道"哪条变过"
 * 就够了，不需要描述变了哪个字段。这省掉了在每个变更点区分"改名 / 补时长 / 换内容"的麻烦，
 * 也避免漏字段（漏一个字段就是静默丢数据）。
 *
 * <p><b>迁移</b>：4.2.6 及以前是 {@code index.json}（整份 JSON）。{@code *.ndjson} 不存在时读它一次，
 * 并由调用方立刻压缩出 ndjson（{@link LoadResult#migrated}）——**必须先压缩再追加**，
 * 否则第一次追加出来的是一个只有增量、没有基础数据的文件，重启就全丢。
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
        /**
         * 有多少行是"没有 codec 字段、靠读文件头补出来的"。
         *
         * <p>大于 0 就说明索引该回写一次：不然每次启动都要再读一遍这些文件的页头。
         */
        public final int codecBackfilled;
        /**
         * 这次读的是**迁移前的整份 JSON**（{@code index.json}）。
         *
         * <p>调用方必须立刻压缩出 {@code index.ndjson}：文件里一个字节都没有的时候追加，
         * 得到的是一个"只有增量"的文件，下次启动会把它当成全部内容——列表就空了。
         */
        public final boolean migrated;

        LoadResult(int version, int count, boolean ok, java.util.Map<String, Long> mtimes,
                   java.util.Map<String, TrackOwner> owners, int codecBackfilled, boolean migrated) {
            this.version = version;
            this.count = count;
            this.ok = ok;
            this.mtimes = mtimes;
            this.owners = owners;
            this.codecBackfilled = codecBackfilled;
            this.migrated = migrated;
        }
    }

    /** NDJSON 每行一条，**不能**用 pretty printing（会变成多行 JSON，整份文件就不是行式了）。 */
    private static final Gson GSON = new GsonBuilder().create();

    private CatalogIndex() {
    }

    public static File file() {
        return WriteQueue.file(WriteQueue.Kind.INDEX);
    }

    /**
     * 读盘并灌进 {@code catalog}：优先 {@code index.ndjson}，没有再读迁移前的 {@code index.json}。
     *
     * <p>文件不存在 = 全新安装（返回 version 0，不报错）；文件坏了 = 记一行日志当空处理，
     * **不抛异常**——索引坏掉最多让列表重扫一遍，不该把服务端起不来。
     */
    public static LoadResult load(TrackCatalog catalog) {
        File ndjson = file();
        // **0 字节的 ndjson 不算数**：压缩至少会写一条 `v` 行，所以空文件只可能是被外部清空
        // （有人当垃圾删了内容、磁盘写满留下空文件）。这时退回旧 `index.json`——
        // 拿"零条"当真会一夜之间把整个列表清掉，比读到一份过时的索引严重得多。
        if (ndjson.isFile() && Ndjson.sizeOf(ndjson) > 0L) {
            return replay(ndjson, catalog);
        }
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.INDEX);
        if (legacy.isFile() && Ndjson.sizeOf(legacy) > 0L) {
            return loadLegacy(legacy, catalog);
        }
        return empty(true, false);
    }

    private static LoadResult empty(boolean ok, boolean migrated) {
        return new LoadResult(0, 0, ok, new java.util.HashMap<String, Long>(),
            new java.util.HashMap<String, TrackOwner>(), 0, migrated);
    }

    // ------------------------------------------------------------------ 重放

    /**
     * 逐行重放 NDJSON。
     *
     * <p>先把行聚成"id → 最终那一行"（{@link LinkedHashMap}：`put` 覆盖不改位置，`del` 移除），
     * 再统一按老的校验规则灌进 catalog。**不要在循环里直接 add**：那样一条 `put` 失败之后就
     * 没法再被后面的 `put` 覆盖，重放结果会与"最终状态"不一致。
     */
    private static LoadResult replay(File file, TrackCatalog catalog) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.error("index read failed file=" + file.getAbsolutePath());
            return empty(false, false);
        }
        Map<String, Row> state = new LinkedHashMap<String, Row>();
        int version = 0;
        int bad = 0;
        for (String text : lines) {
            Row row;
            try {
                row = GSON.fromJson(text, Row.class);
            } catch (RuntimeException e) {
                // 半行（上一个进程写到一半被强杀）、手改坏的一行：只丢这一行
                bad++;
                continue;
            }
            if (row == null || row.op == null) {
                bad++;
                continue;
            }
            if (OP_VERSION.equals(row.op)) {
                if (row.v != null) {
                    version = Math.max(version, row.v.intValue());
                }
                continue;
            }
            TrackId id = TrackId.parseOrNull(row.id);
            if (id == null) {
                bad++;
                continue;
            }
            if (OP_DELETE.equals(row.op)) {
                state.remove(id.hex());
                continue;
            }
            if (OP_PUT.equals(row.op)) {
                if (row.name == null || row.name.isEmpty()) {
                    bad++;
                    continue;
                }
                // put 覆盖：同一 id 后面的行是更新的状态
                state.put(id.hex(), row);
                continue;
            }
            // 认不出的 op：将来加了新记录类型时，旧版本读新文件只跳过那些行，不整份作废
            bad++;
        }
        if (bad > 0) {
            Log.warn("index rows skipped count=" + bad + " file=" + file.getAbsolutePath());
        }
        return apply(state.values(), catalog, version, false);
    }

    /**
     * 迁移路径：读 4.2.6 及以前的整份 {@code index.json}。
     *
     * <p>结构与规则与 4.2.6 完全一致（这一层只换了**写**的形态，没有改数据模型），
     * 唯一的差别是结果里 {@code migrated = true}，让调用方立刻写一份 ndjson。
     */
    private static LoadResult loadLegacy(File file, TrackCatalog catalog) {
        Model model;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                StandardCharsets.UTF_8);
            model = GSON.fromJson(text, Model.class);
        } catch (java.io.IOException e) {
            Log.error("index read failed", e);
            return empty(false, false);
        } catch (RuntimeException e) {
            Log.error("index corrupt, starting empty", e);
            return empty(false, false);
        }
        if (model == null || model.tracks == null) {
            return empty(false, true);
        }
        List<Row> rows = new ArrayList<Row>(model.tracks.size());
        for (Row row : model.tracks) {
            if (row == null) {
                continue;
            }
            row.op = OP_PUT;
            rows.add(row);
        }
        Log.info("index legacy migrated rows=" + rows.size()
            + " file=" + file.getAbsolutePath());
        return apply(rows, catalog, Math.max(0, model.version), true);
    }

    /**
     * 把"最终状态行"灌进 catalog。迁移与重放共用这一份，**校验规则只写一遍**。
     *
     * @param migrated 这一次是不是从旧格式读出来的（原样带进结果）
     */
    private static LoadResult apply(Collection<Row> rows, TrackCatalog catalog,
                                    int version, boolean migrated) {
        int loaded = 0;
        int backfilled = 0;
        Map<String, Long> mtimes = new java.util.HashMap<String, Long>();
        Map<String, TrackOwner> owners = new java.util.HashMap<String, TrackOwner>();
        for (Row row : rows) {
            TrackId id = TrackId.parseOrNull(row.id);
            if (id == null || row.name == null || row.name.isEmpty()) {
                Log.warn("index row skipped (bad id/name)");
                continue;
            }
            // 这个名字之后要拼成 `music/<name>`（CatalogStore.ensureEntity）与 `store/<sha1>.ogg`，
            // 上传路径早就 sanitize 过，读盘这条却一直没校验：手改或损坏的索引写个 `../x.ogg`，
            // 服务端就会把目录外的文件复制进 store/ 并对外提供。
            String safeName = TrackNames.sanitize(row.name);
            if (safeName == null || !safeName.equals(row.name)) {
                Log.warn("index row skipped (unsafe name) id=" + row.id);
                continue;
            }
            Codec codec;
            if (row.codec == null) {
                // 索引里没有这个字段，但曲目可能已经是 Opus——
                // 一律按 Vorbis 兜底就会把已有的 Opus 曲目当成"谁都能播"，2.x 玩家又会点开没声。
                // 所以这里读一次文件头（8KB）把它补对；读不到（实体被删）就当 Vorbis，不隐藏。
                codec = OggCodec.detect(new File(CatalogStore.audioDir(), id.hex() + ".ogg"));
                if (codec == Codec.UNKNOWN) {
                    codec = Codec.VORBIS;
                }
                backfilled++;
            } else {
                codec = Codec.parse(row.codec);
            }
            long size = row.size == null ? 0L : row.size.longValue();
            long durationMs = row.durationMs == null ? 0L : row.durationMs.longValue();
            TrackCatalog.AddResult result = catalog.add(
                new TrackEntry(id, row.name, Math.max(0L, size), durationMs, codec));
            if (result == TrackCatalog.AddResult.NAME_TAKEN) {
                // 两份 index 抢同一个名字（手改过）：留先来的，后面的丢弃并记账
                Log.warn("index row rejected (name taken): " + row.name);
                continue;
            }
            loaded++;
            long mtime = row.mtimeMs == null ? 0L : row.mtimeMs.longValue();
            mtimes.put(row.name, Long.valueOf(mtime));
            owners.put(id.hex(), new TrackOwner(row.addedBy, row.addedByUuid,
                row.addedAt == null ? 0L : row.addedAt.longValue()));
        }
        return new LoadResult(Math.max(0, version), loaded, true, mtimes, owners, backfilled,
            migrated);
    }

    // ------------------------------------------------------------------ 增量

    /**
     * 把"这一轮改过的 id"按**当前状态**编成 put / del 行（主线程调用）。
     *
     * <p>只读 catalog 与两个映射表，不复制整表：一次上传/扫描改几条就编码几条，
     * 成本与库的总规模**无关**——这正是整份重写最吃亏的地方。
     *
     * @param dirtyHex    变过的 id（十六进制）；能不能在 catalog 里找到决定编 put 还是 del
     * @param versionLine 要不要顺带写一条版本行（版本变了才写，否则每条 delta 都多 20 字节）
     */
    public static byte[] delta(TrackCatalog catalog, int version, boolean versionLine,
                               Map<String, Long> mtimes, Map<TrackId, TrackOwner> owners,
                               Collection<String> dirtyHex) {
        StringBuilder builder = new StringBuilder(64 + dirtyHex.size() * 200);
        if (versionLine) {
            builder.append(versionRow(version)).append('\n');
        }
        for (String hex : dirtyHex) {
            TrackId id = TrackId.parseOrNull(hex);
            if (id == null) {
                continue;
            }
            TrackEntry entry = catalog.entry(id);
            if (entry == null) {
                builder.append("{\"op\":\"").append(OP_DELETE).append("\",\"id\":\"")
                    .append(id.hex()).append("\"}\n");
                continue;
            }
            builder.append(rowFor(entry, mtimes, owners)).append('\n');
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 第一条版本行；压缩时用。 */
    private static String versionRow(int version) {
        return "{\"op\":\"" + OP_VERSION + "\",\"v\":" + version + '}';
    }

    /**
     * 一条 `put` 行的 JSON：字段与 4.2.6 的整份索引**逐个对应**（这样迁移前后人读起来一致，
     * 也方便拿旧文件对照排查）。
     */
    private static String rowFor(TrackEntry entry, Map<String, Long> mtimes,
                                 Map<TrackId, TrackOwner> owners) {
        return GSON.toJson(rowOf(entry, mtimes, owners));
    }

    /** 一条曲目记录的行对象（`put` 行与压缩共用）。 */
    private static Row rowOf(TrackEntry entry, Map<String, Long> mtimes,
                             Map<TrackId, TrackOwner> owners) {
        Row row = new Row();
        row.op = OP_PUT;
        row.id = entry.id().hex();
        row.name = entry.name();
        row.size = Long.valueOf(entry.sizeBytes());
        row.durationMs = Long.valueOf(entry.durationMs());
        // 只在非 Vorbis 时写：老格式（没有这个字段）读回来仍是 Vorbis，写出来也不会多一条噪声
        row.codec = entry.codec() == Codec.VORBIS ? null
            : entry.codec().name().toLowerCase(Locale.ROOT);
        Long mtime = mtimes == null ? null : mtimes.get(entry.name());
        row.mtimeMs = Long.valueOf(mtime == null ? 0L : mtime.longValue());
        TrackOwner owner = owners == null ? null : owners.get(entry.id());
        row.addedBy = owner == null ? TrackOwner.NONE : owner.name();
        row.addedByUuid = owner == null ? TrackOwner.NO_UUID : owner.uuid();
        row.addedAt = Long.valueOf(owner == null ? 0L : owner.addedAt());
        return row;
    }

    // ------------------------------------------------------------------ 压缩

    /**
     * 拍一份**全量**快照（主线程调用，一次遍历、只分配对象，不碰磁盘）。
     *
     * <p>它只在"该压缩了"的时候才被调（增量超过 64 KiB 或超过上次全量），所以这一趟复制
     * 不是每次变更的固定成本。
     */
    public static WriteQueue.Snapshot compacted(TrackCatalog catalog, int version,
                                                Map<String, Long> mtimes,
                                                Map<TrackId, TrackOwner> owners) {
        List<Row> rows = new ArrayList<Row>(catalog.size());
        for (TrackEntry entry : catalog.entries()) {
            rows.add(rowOf(entry, mtimes, owners));
        }
        return new CompactSnapshot(rows, version);
    }

    /** 压缩本体：第一行版本，之后每条曲目一行。写线程上调用。 */
    private static final class CompactSnapshot implements WriteQueue.Snapshot {
        private final List<Row> rows;
        private final int version;

        CompactSnapshot(List<Row> rows, int version) {
            this.rows = rows;
            this.version = version;
        }

        @Override
        public byte[] encode() {
            StringBuilder builder = new StringBuilder(64 + rows.size() * 180);
            builder.append(versionRow(version)).append('\n');
            for (Row row : rows) {
                builder.append(GSON.toJson(row)).append('\n');
            }
            return builder.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ 行模型

    private static final String OP_VERSION = "v";
    private static final String OP_PUT = "put";
    private static final String OP_DELETE = "del";

    /** 迁移前的整份 JSON：只有版本与一列曲目。 */
    private static final class Model {
        int version;
        List<Row> tracks;
    }

    /**
     * 一行记录。**同时用于三种 op**——`v` 只用 {@code v}，`del` 只用 {@code id}，
     * 其余为 null 时 Gson 不会写出来（所以一行实际只有二三十到两百字节）。
     */
    private static final class Row {
        /** `v` / `put` / `del`；迁移来的行由调用方填 `put`。 */
        String op;
        /** 只有 `v` 行有。 */
        Integer v;

        String id;
        String name;
        Long size;
        Long durationMs;
        /** 小写编码名（"opus"）；缺省 null = Vorbis（老索引没有这个字段）。 */
        String codec;
        Long mtimeMs;
        String addedBy;
        /** 配额按 UUID 统计（改名不该翻倍）；老 index 没有这个字段 → null。 */
        String addedByUuid;
        Long addedAt;
    }
}
