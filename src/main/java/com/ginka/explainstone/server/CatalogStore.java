package com.ginka.explainstone.server;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.playback.PlaybackTimeline;
import com.ginka.explainstone.util.Log;

/**
 * 服务端音频文件列表：内存索引 + 内容寻址实体 + 单调版本号（含 sha1 内容寻址）。
 *
 * <p><b>三份东西，分工见决策 AF</b>：
 * <ul>
 *   <li>{@code music/} —— **投放口**：管理员/上传往这里丢文件；它变没变由 {@link CatalogScan} 的指纹判断；</li>
 *   <li>{@code store/<sha1>.ogg} —— **服务端实体**：登记时从投放口复制过来，之后发数据只读这里（天然去重）；</li>
 *   <li>{@code index.json} —— **唯一事实来源**：重启先读它，再把投放口里新出现的文件合并进来。</li>
 * </ul>
 *
 * <p><b>哈希为什么排队算</b>（决策 AG）：一首 3MB 的歌算 sha1 约 10–20ms。73 首一次性算完就是
 * 一秒多的卡顿；放进 tick 里一次一个，只会让启动后几秒钟内列表慢慢长出来，谁也感觉不到。
 * {@link CatalogTicker} 每 tick 调一次 {@link #hashOnePending()}，本类不自己开线程
 * （服务端状态只在主线程改）。
 *
 * <p><b>版本号与指纹不是一回事</b>（决策 AD）：指纹只用来判断"目录变没变"；
 * 对外的 {@link #version()} 是每次登记/改名 +1 的整数——协议要用 `>` 比较，日志要能看出"第几次变更"。
 *
 * <p>线程：主线程（ServerTick / 登录事件 / 包处理）调用，方法全部 synchronized。
 */
public final class CatalogStore {

    /** 外部可见的版本号：单调递增；0 = 还没加载/扫描过。 */
    private static int version;

    /** 内存索引：id → 条目 + 名字别名（规则全在 {@link TrackCatalog}，那边有 16 条单测）。 */
    private static final TrackCatalog CATALOG = new TrackCatalog();

    /**
     * 投放口里每个名字上一次见到的 mtime（大小另有出处：{@link TrackEntry#sizeBytes()}）。
     * 两者一起才足以判断"这份文件是不是换了内容"——只比大小会漏掉"同大小改写"。
     * **必须持久化**（写进 index.json）：不然每次重启都会把全部文件重算一遍 sha1。
     */
    private static final Map<String, Long> MTIME = new HashMap<String, Long>();
    /**
     * 上一次打过的"被忽略文件"清单。只在**发生变化**时打日志：目录里有几个常驻的 `.txt`
     * 不该每 2 秒刷一行，但"刚丢了首 `.mp3` 进来"必须立刻看得见。
     */
    private static String lastSkippedLog;
    /** 上一次报过的"放错目录"的文件集合（变了才打）。 */
    private static String lastStrayLog;
    /** 重扫次数，用来决定多久跑一次"实体审计"（启动时另有一次）。 */
    private static int scanCount;
    /** 实体审计的间隔（次重扫）。15 × 2 秒 = 30 秒：删了文件半分钟内自愈，又不至于每 tick 都 stat 一遍。 */
    private static final int AUDIT_EVERY_SCANS = 15;
    /** 名字 → 已登记的 id，省去每次反查。 */
    private static final Map<String, TrackId> IDS = new HashMap<String, TrackId>();
    /**
     * id → 来源记录（b3）：谁上传的、什么时候。**个人配额的唯一依据**，必须与 index.json 一起落盘。
     * 投放口扫描登记的条目**没有**记录（不是谁上传的），读取时统一当 {@link TrackOwner#untracked()}。
     */
    private static final Map<TrackId, TrackOwner> OWNERS = new HashMap<TrackId, TrackOwner>();
    /** 待哈希的名字队列（先进先出，一次处理一个）。 */
    private static final List<String> PENDING = new ArrayList<String>();
    /** 上一次扫描的指纹；{@link Long#MIN_VALUE} = 还没扫过。 */
    private static long lastFingerprint = Long.MIN_VALUE;
    /** index.json 读过了吗。 */
    private static boolean loaded;
    /**
     * 「哪些歌被删过」的账本（`deleted.json`）：条目被摘掉时记一条，同一份内容以同名重新登记时抹掉。
     *
     * <p>用途只有一个：客户端提交前能分清"这首是服务端删过的"与"这首是刚上传还没登记的"，
     * 前者要问一句，后者不该拦（0.10.10）。
     */
    private static DeletedTracks deleted = new DeletedTracks();
    /** 自上次广播以来有没有变化（由 {@link CatalogTicker} 每 2 秒收一次）。 */
    private static boolean dirty;

    private CatalogStore() {
    }

    // ------------------------------------------------------------------ 目录

    /** 投放口：管理员直接把 .ogg 丢进来。 */
    public static File musicDir() {
        return AudioStore.musicDir();
    }

    /**
     * 内容寻址实体：`store/<sha1>.ogg`。**服务端内部存储，不要往里放东西**。
     *
     * <p>为什么叫 `store/` 而不叫 `audio/`：它和投放口 `music/` 并排放在 config/explainstone/ 下，
     * 名字比 `music/` 更像"音频文件夹"时，有人会直接把 `.ogg` 拷进来，于是"补歌不生效、
     * 版本不变、日志一个字都没有"——扫描只认 `music/`。**不认旧目录 `audio/`，也不搬它**：
     * 这里不考虑 0.x 的目录布局，放错地方的文件由 {@link #warnStrayFiles()} 指名报出来。
     */
    public static File audioDir() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), "store");
    }

    // ------------------------------------------------------------------ 加载 / 扫描

    /**
     * 启动时把"索引里有、store/ 里没有"的实体补回来（原件还在投放口就能补）。
     *
     * <p>只在启动做一次：正常情况每个条目一次 `isFile()`，没有 IO；真缺了才复制一份。
     * 发文件路径上还有一道 {@link #ensureEntity} 兜底，这里是为了让状态在**没人请求之前**就一致，
     * 免得"索引说有、目录里没有"这种半截状态被备份/迁移带走。
     */
    private static void healMissingEntities() {
        File music = musicDir();
        // **投放口目录本身不在时一律不动条目**：盘没挂上、目录被改名/移动，都会让"逐个文件
        // 都不存在"，这时候清索引等于把整个列表删掉——比缺几首歌严重得多。
        boolean musicUsable = music.isDirectory();
        int restored = 0;
        int dropped = 0;
        for (TrackEntry entry : CATALOG.entries()) {
            File target = new File(audioDir(), entry.id().hex() + ".ogg");
            if (target.isFile() && target.length() > 0L) {
                continue;
            }
            if (ensureEntity(entry.id(), entry.name())) {
                restored++;
                continue;
            }
            // 到这里：实体不在、原件也补不出来。下面三种情况都**不下结论**
            if (!musicUsable) {
                continue;
            }
            File source = new File(music, entry.name());
            if (source.isFile() && source.length() <= 0L) {
                continue;   // 正在被拷贝（0 字节），下一轮再看
            }
            // **两处都没有 = 内容真的没了**（决策 AJ）：摘掉条目并留一行警告。
            // 不摘的话列表里会永远挂着一个"缺失"且永远下不来的条目，客户端每次点它都白等一次超时。
            CATALOG.remove(entry.id());
            IDS.remove(entry.name());
            MTIME.remove(entry.name());
            OWNERS.remove(entry.id());
            // **对外的版本号也要涨**：CATALOG.remove 只涨它自己那份（索引语义），
            // 而协议与日志用的是这里的 version。漏了这一行，客户端永远不会知道列表少了东西
            // （0.9.7 第一版就是这么错的：drop 成功、版本没变、客户端列表里挂着死条目）。
            version++;
            dirty = true;
            dropped++;
            // **记一笔"这首被删过"**（0.10.10）：客户端提交时才知道该不该问一句。
            // 记的是内容哈希 + 删掉时的名字——同名换内容的重新上传不该被当成"还是那一首"。
            deleted.record(entry.id(), entry.name());
            Log.warn("catalog drop id=" + entry.id().shortHex()
                + " name=" + entry.name() + " reason=no-entity-no-source");
        }
        if (restored > 0 || dropped > 0) {
            Log.info("catalog heal restored=" + restored
                + " dropped=" + dropped + " version=" + version);
        }
        if (dropped > 0) {
            // 版本已经涨过（remove 会 +1）：落盘，否则重启后又把死条目读回来
            CatalogIndex.save(CATALOG, version, MTIME, OWNERS);
            // 账本同样要落盘：丢了的后果是"以后提交不再提示"，属于静默退化
            DeletedIndex.save(deleted);
        }
    }

    /**
     * 这份内容重新登记了：把"被删过"那条抹掉（**按内容抹，名字无关**）。
     *
     * <p>不抹的话，玩家删了又传回来，以后每次提交都会再问他一遍"这首服务端删过，还提交吗"——
     * 明明已经重新登记了。换名字传回来同样要抹：账本记的是"这首歌"。
     */
    private static void forgetDeleted(TrackId id, String name) {
        if (deleted.forget(id)) {
            DeletedIndex.save(deleted);
            Log.debug("deleted forget id=" + id.shortHex() + " name=" + name);
        }
    }

    /** 账本快照（下发给客户端；调用方只读）。 */
    public static synchronized List<DeletedTracks.Record> deletedRecords() {
        ensureLoaded();
        return new ArrayList<DeletedTracks.Record>(deleted.records());
    }

    /** 名字是不是本模组写的实体（40 位十六进制 + .ogg）。 */
    private static boolean isEntityName(String name) {
        if (name == null || name.length() != TrackId.HEX_LENGTH + 4
            || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
            return false;
        }
        String base = name.substring(0, TrackId.HEX_LENGTH);
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /**
     * 指出"放错地方"的文件：`store/` 里出现了不是本模组命名的 `.ogg`。
     *
     * <p>这类文件永远不会被扫描，症状与"根本没扫到"一模一样，所以必须留一行指名道姓的日志。
     * 只在集合变化时打，避免每 2 秒刷。
     */
    private static void warnStrayFiles() {
        StringBuilder found = new StringBuilder();
        int count = 0;
        File[] files = audioDir().isDirectory() ? audioDir().listFiles() : null;
        if (files != null) {
            for (File file : files) {
                if (file == null || !file.isFile()
                    || !file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")
                    || isEntityName(file.getName())) {
                    continue;
                }
                if (count++ < 5) {
                    if (found.length() > 0) {
                        found.append(" | ");
                    }
                    found.append(file.getAbsolutePath());
                }
            }
        }
        String text = count + ":" + found;
        if (text.equals(lastStrayLog)) {
            return;
        }
        lastStrayLog = text;
        if (count == 0) {
            return;
        }
        Log.warn("catalog warn stray-ogg count=" + count + " files=" + found
            + " hint=move them into " + musicDir().getAbsolutePath()
            + " (store/ is internal storage, it is NOT scanned)");
    }

    /** 第一次用到之前把 index.json 读进来（重启后版本不回退、不重复广播）。 */
    public static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        // 账本先读：后面的 healMissingEntities 会往里记新删的条目
        deleted = DeletedIndex.load();
        CatalogIndex.LoadResult result = CatalogIndex.load(CATALOG);
        version = result.version;
        for (TrackEntry entry : CATALOG.entries()) {
            IDS.put(entry.name(), entry.id());
        }
        MTIME.putAll(result.mtimes);
        for (Map.Entry<String, TrackOwner> owner : result.owners.entrySet()) {
            TrackId id = TrackId.parseOrNull(owner.getKey());
            if (id != null && owner.getValue() != null) {
                OWNERS.put(id, owner.getValue());
            }
        }
        if (result.codecBackfilled > 0) {
            // 3.0.1 的索引没有 codec 字段，上面已经按文件头补对：回写一次，
            // 免得每次启动都为这些曲目重读一遍页头。**不涨版本号**——内容没变，只是补了元数据
            CatalogIndex.save(CATALOG, version, MTIME, OWNERS);
            Log.info("catalog codec backfill rows=" + result.codecBackfilled);
        }
        // 上传不支持续传：上一个进程被打断时留下的 `<id>.ogg.part` 谁也接不上，启动就删
        UploadStore.discardPartials();
        healMissingEntities();
        warnStrayFiles();
        if (!musicDir().isDirectory()) {
            // 目录整个不在（盘没挂、被改名、被删）：条目一律保留，但要让人知道"现在补不回来"
            Log.warn("catalog warn music-dir-missing dir="
                + musicDir().getAbsolutePath() + " (entries kept, nothing can be restored)");
        }
        // **无论空不空都打一行，而且带目录**：0.9.5 用户报"补歌不生效"，最后发现是放错了目录
        // （多人的客户端 music/ 与被扫的服务端 music/ 是两个目录）。字段名一律 ASCII，
        // 因为客户端/服务端的控制台编码不同，中文 grep 不到（附录 C.34）。
        Log.info("catalog dir=" + musicDir().getAbsolutePath()
            + " loaded version=" + version + " tracks=" + CATALOG.size());
    }

    /**
     * 扫一次投放口，把"新出现或内容变了"的名字排进哈希队列。
     *
     * <p>这里**不做哈希**——哈希在 {@link #hashOnePending()} 里按 tick 摊开。
     *
     * @return true = 有新的待处理项
     */
    public static synchronized boolean refreshIfChanged() {
        ensureLoaded();
        CatalogScan.Snapshot snapshot = CatalogScan.scan(musicDir(), AudioStore.MAX_BYTES);
        // **先记"被忽略的文件"，再判指纹**：不合格的文件不进指纹，若放在 early return 之后，
        // 往目录里丢一个 .mp3 会完全静默（0.9.5 用户报"补歌不生效"，很可能就是这一类）。
        logSkipped(snapshot.skipped());
        warnStrayFiles();
        // 实体审计也要能周期性跑：管理员在服务端运行中删掉 store/ + 投放口原件时，
        // 只靠启动那次审计就得等到重启才摘掉死条目（决策 AJ）。
        if (++scanCount % AUDIT_EVERY_SCANS == 0) {
            healMissingEntities();
        }
        if (snapshot.fingerprint == lastFingerprint) {
            return false;
        }
        lastFingerprint = snapshot.fingerprint;
        boolean queued = false;
        for (CatalogScan.Entry entry : snapshot.entries()) {
            if (PENDING.contains(entry.name)) {
                continue;
            }
            TrackId known = IDS.get(entry.name);
            if (known != null && isUnchanged(entry.name, known, entry)) {
                continue;
            }
            // 新名字，或同名文件被换过（大小/mtime 变了）-> 需要（重新）算 id
            PENDING.add(entry.name);
            queued = true;
        }
        if (queued) {
            Log.debug("catalog scan files=" + snapshot.entries().size()
                + " queued=" + PENDING.size() + " dir=" + musicDir().getAbsolutePath());
        }
        return queued;
    }

    /** 目录里有、但不会被收进列表的文件：变了才打一行（字段名 ASCII，中文内容只作说明）。 */
    private static void logSkipped(List<String> skipped) {
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < skipped.size() && i < 5; i++) {
            if (i > 0) {
                joined.append(" | ");
            }
            joined.append(skipped.get(i));
        }
        String text = skipped.size() + ":" + joined;
        if (text.equals(lastSkippedLog)) {
            return;
        }
        lastSkippedLog = text;
        if (skipped.isEmpty()) {
            // 之前有、现在没有：说明用户把文件改好/挪走了，也值得留一行
            Log.debug("catalog skip count=0 (ok)");
            return;
        }
        Log.warn("catalog skip count=" + skipped.size()
            + " names=" + joined + " dir=" + musicDir().getAbsolutePath());
    }

    /** 已登记的名字，文件是否与索引里那份一致。 */
    private static boolean isUnchanged(String name, TrackId id, CatalogScan.Entry scanned) {
        TrackEntry entry = CATALOG.entry(id);
        if (entry == null || entry.sizeBytes() != scanned.sizeBytes) {
            return false;
        }
        Long knownMtime = MTIME.get(name);
        return knownMtime != null && knownMtime.longValue() == scanned.mtimeMs;
    }

    /**
     * 处理队列里的一个文件：算 sha1 → 复制进 `store/`（已存在就跳过）→ 登记进索引。
     *
     * <p>任何一步失败都只记一行日志并跳过这个名字——**不能让一个坏文件挡住后面几十首**。
     */
    public static synchronized void hashOnePending() {
        if (PENDING.isEmpty()) {
            return;
        }
        String name = PENDING.remove(0);
        File source = new File(musicDir(), name);
        if (!source.isFile()) {
            MTIME.remove(name);
            return;
        }
        TrackId id;
        try {
            id = Hasher.sha1Of(source);
        } catch (IOException e) {
            // 记下这次看到的时间：文件没再被改动就不再反复重试（否则每 2 秒刷一行日志）。
            // 正在被拷贝的文件大小/mtime 还在变，下一轮自然会重试。
            MTIME.put(name, Long.valueOf(source.lastModified()));
            Log.error("hash failed name=" + name, e);
            return;
        }
        register(name, source, id);
    }

    private static void register(String name, File source, TrackId id) {
        File target = new File(audioDir(), id.hex() + ".ogg");
        if (!target.isFile()) {
            if (!audioDir().isDirectory() && !audioDir().mkdirs()) {
                Log.error("cannot create audio dir: " + audioDir());
                return;
            }
            try {
                copy(source, target);
            } catch (IOException e) {
                Log.error("copy to store failed name=" + name, e);
                return;
            }
        }
        // **同一份内容换个名字出现：扫描不替玩家改名**（实测踩到过：把一首歌拷成副本，
        // 目录里原本那首会被"改名"成副本名，引用旧名字的方块全变"缺失"）。
        // 改名只由上传触发（那是玩家的显式声明）；扫描只负责"发现新文件"。
        TrackEntry sameContent = CATALOG.entry(id);
        if (sameContent != null && !sameContent.name().equals(name)) {
            IDS.put(name, id);
            MTIME.put(name, Long.valueOf(source.lastModified()));
            Log.debug("catalog dup name=" + name + " id=" + id.shortHex()
                + " already known as " + sameContent.name() + " (ignored)");
            return;
        }
        TrackId previous = CATALOG.resolveName(name);
        if (previous != null && !previous.equals(id)) {
            // 同名文件换了内容：旧 id 让位，否则 add() 会因为"名字被占用"拒收
            CATALOG.remove(previous);
            IDS.remove(name);
            // 一个 id 只对应一个名字，所以"名字被顶掉"之后这个 id 就成了孤儿。
            // 不删的话，每次"修好文件再传一遍"都会在 store/ 里留一份几十兆的垃圾。
            if (CATALOG.entry(previous) == null) {
                File orphan = new File(audioDir(), previous.hex() + ".ogg");
                if (orphan.isFile() && !orphan.delete()) {
                    Log.warn("orphan entity kept (locked): " + orphan.getName());
                }
                // 条目已经没了，来源记录也一起清：留着只会在配额统计里凭空多出一份用量
                OWNERS.remove(previous);
            }
        }
        // 编码在登记时认一次：投放口那份就在手上，读 8KB 页头，比之后再去 store/ 读一遍更省
        TrackEntry entry = new TrackEntry(id, name, source.length(), durationOf(id),
            OggCodec.detect(source));
        TrackCatalog.AddResult result = CATALOG.add(entry);
        switch (result) {
            case ADDED:
            case RENAMED:
                IDS.put(name, id);
                forgetDeleted(id, name);
                version++;
                dirty = true;
                MTIME.put(name, Long.valueOf(source.lastModified()));
                CatalogIndex.save(CATALOG, version, MTIME, OWNERS);
                Log.info("catalog add name=" + name
                    + " id=" + id.shortHex() + " codec=" + entry.codec().name()
                    + " version=" + version + " tracks=" + CATALOG.size());
                break;
            case ALREADY_PRESENT:
                IDS.put(name, id);
                forgetDeleted(id, name);
                // 内容没变、只是 mtime 被外部动过（拷贝/还原文件）：刷新持久化的 mtime，
                // 否则每次重启都会把这首重算一遍 sha1。**不动版本号**——客户端不需要重拉。
                Long knownMtime = MTIME.get(name);
                long currentMtime = source.lastModified();
                if (knownMtime == null || knownMtime.longValue() != currentMtime) {
                    MTIME.put(name, Long.valueOf(currentMtime));
                    CatalogIndex.save(CATALOG, version, MTIME, OWNERS);
                }
                break;
            case NAME_TAKEN:
                // 两个不同内容抢同一个名字：保留先来的，拒后来的（决策 O：名字全局唯一）
                Log.warn("catalog reject name=" + name
                    + " id=" + id.shortHex() + " (name taken)");
                break;
            default:
                break;
        }
    }

    /** 时长：服务端不解码，一律 0；客户端 `REPORT_DURATION` 写进索引后才非 0。 */
    private static long durationOf(TrackId id) {
        TrackEntry existing = CATALOG.entry(id);
        return existing == null ? 0L : existing.durationMs();
    }

    /**
     * 登记一份**玩家上传**的内容（b3）。调用前 `store/<id>.ogg` 必须已经就位。
     *
     * <p>与扫描路径 {@link #register} 的区别只有三处：
     * <ol>
     *   <li>没有投放口原件，所以**不写 MTIME**——`music/` 里没这个文件，写一个 mtime 只会让
     *       下一次扫描认为"文件变了"（其实根本没有文件可扫）；</li>
     *   <li>写来源记录（owner），个人配额靠它统计；</li>
     *   <li>**同内容换名不自动改名**：上传是显式声明，但别人可能正引用着旧名字，
     *       悄悄改名会让那些方块一起显示"缺失"。返回 {@link TrackCatalog.AddResult#ALREADY_PRESENT}，
     *       由调用方告诉上传者"这份内容已经在列表里，名字是 X"。</li>
     * </ol>
     */
    /**
     * 某条曲目实体的编码（读 `store/<sha1>.ogg` 的页头）。
     *
     * <p>认不出就记 {@link Codec#UNKNOWN}——那是"照老样子对所有人可见"，不是把歌藏起来。
     * 上传通道**不信任客户端自报的 codec**：这条路径只认磁盘上的字节，否则一个改过的客户端
     * 就能把自己的 Opus 歌伪装成 Vorbis 塞给 2.x 玩家。
     */
    private static Codec codecOf(TrackId id) {
        if (id == null) {
            return Codec.UNKNOWN;
        }
        return OggCodec.detect(new File(audioDir(), id.hex() + ".ogg"));
    }

    public static synchronized TrackCatalog.AddResult registerUploaded(TrackId id, String name,
                                                                      long sizeBytes, String ownerName,
                                                                      String ownerUuid, long addedAt) {
        ensureLoaded();
        if (id == null || name == null) {
            return TrackCatalog.AddResult.NAME_TAKEN;
        }
        TrackEntry existing = CATALOG.entry(id);
        if (existing != null) {
            Log.debug("catalog upload dup id=" + id.shortHex()
                + " name=" + name + " already known as " + existing.name());
            return TrackCatalog.AddResult.ALREADY_PRESENT;
        }
        TrackId nameOwner = CATALOG.resolveName(name);
        if (nameOwner != null && !nameOwner.equals(id)) {
            Log.warn("catalog upload reject name=" + name
                + " id=" + id.shortHex() + " (name taken)");
            return TrackCatalog.AddResult.NAME_TAKEN;
        }
        TrackCatalog.AddResult result = CATALOG.add(new TrackEntry(id, name, sizeBytes, 0L,
            codecOf(id)));
        if (result == TrackCatalog.AddResult.ADDED || result == TrackCatalog.AddResult.RENAMED) {
            IDS.put(name, id);
            forgetDeleted(id, name);
            OWNERS.put(id, new TrackOwner(ownerName, ownerUuid, addedAt));
            version++;
            dirty = true;
            CatalogIndex.save(CATALOG, version, MTIME, OWNERS);
            // 字段名一律 ASCII：控制台是平台编码（中文 Windows = GBK），中文 grep 不到（附录 C.34）
            Log.info("catalog upload name=" + name + " id=" + id.shortHex()
                + " by=" + ownerName + " bytes=" + sizeBytes
                + " codec=" + CATALOG.entry(id).codec().name() + " version=" + version
                + " tracks=" + CATALOG.size());
        }
        return result;
    }

    /** 某个玩家已上传的总字节数（配额判定用）。只算"上传"的，管理员放进投放口的不算谁的。 */
    public static synchronized long uploadedBytesOf(String playerUuid) {
        ensureLoaded();
        if (playerUuid == null || playerUuid.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (TrackEntry entry : CATALOG.entries()) {
            TrackOwner owner = OWNERS.get(entry.id());
            if (owner != null && owner.belongsTo(playerUuid)) {
                total += entry.sizeBytes();
            }
        }
        return total;
    }

    /** 某个玩家已上传的曲目数（配额判定用）。 */
    public static synchronized int uploadedCountOf(String playerUuid) {
        ensureLoaded();
        if (playerUuid == null || playerUuid.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (TrackEntry entry : CATALOG.entries()) {
            TrackOwner owner = OWNERS.get(entry.id());
            if (owner != null && owner.belongsTo(playerUuid)) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------ 时长（b4）

    /**
     * 记下客户端上报的时长（b4）。**时长是曲目属性，写进 `index.json`，重启不丢。**
     *
     * <p>为什么不再用内存表：那套在重启后清空，于是"服务端明明知道这首歌多长"这件事
     * 每重启一次就要靠客户端再报一遍；没人报就一直 0，方块在顺序模式下不换歌。
     *
     * <p>三条规矩：
     * <ul>
     *   <li>**只在列表里查得到 id 时才记**：列表外的名字没有 id，也就没有地方持久化。
     *       这类名字（只有客户端本地有这个文件）的时长只留在那个方块自己的时间轴上，
     *       不跨方块补齐——它们本来也发不出文件；</li>
     *   <li>**只朝"更长"修正**：已经有值时不接受更短的（差 1 秒内算抖动）。以前是"只认第一个"，
     *       但索引里可能留着早期版本记下的偏小值，于是歌没播完就被判曲末、跳到下一首——
     *       实测症状正是"换歌过早"。同一 id 是同一份内容，真实时长只有一份，取大者不会错：
     *       偏大最多晚切一点，偏小会把歌截断；</li>
     *   <li>**值域夹过再用**：上报来自客户端，坏值能把时长写成 1 tick（每 0.5 秒换歌）。</li>
     * </ul>
     *
     * @param name       曲目名（方块 NBT 里存的那个名字）
     * @param durationMs 毫秒；≤0 直接忽略
     * @return 是否已经把"这个时长"记在索引里
     */
    public static synchronized boolean reportDuration(String name, long durationMs) {
        ensureLoaded();
        if (name == null || durationMs <= 0L) {
            return false;
        }
        TrackId id = CATALOG.resolveName(name);
        TrackEntry existing = id == null ? null : CATALOG.entry(id);
        if (existing == null) {
            // 列表外的名字：不是错误，只是没有可持久化的位置（见方法注释第一条）
            return false;
        }
        long clamped = TrackEntry.clampDuration(durationMs);
        if (clamped <= 0L) {
            return false;
        }
        long old = existing.durationMs();
        if (old > 0L && clamped <= old + 1000L) {
            // 已经够用：更短的值一律不采信（会让歌提前被切），1 秒内的差视为抖动
            return true;
        }
        CATALOG.updateDuration(id, clamped);
        // TrackCatalog.updateDuration 只涨它自己那份版本；协议与日志用的是这里的 version。
        // 漏了这一行，客户端界面上的总时长要等下一次别的变更才更新（0.9.7 踩过同类）。
        version++;
        dirty = true;
        CatalogIndex.save(CATALOG, version, MTIME, OWNERS);
        Log.info("catalog duration name=" + name + " id=" + id.shortHex()
            + " ms=" + clamped + (old > 0L ? " (revised from " + old + "ms)" : "") + " version=" + version);
        return true;
    }

    /** 曲目的时长（tick）；索引里没有、或还不知道，返回 0。 */
    public static synchronized int durationTicksOf(String name) {
        ensureLoaded();
        TrackId id = name == null ? null : CATALOG.resolveName(name);
        TrackEntry entry = id == null ? null : CATALOG.entry(id);
        if (entry == null || entry.durationMs() <= 0L) {
            return 0;
        }
        // 至少 1 tick：上报的毫秒小于 50 时换算成 0 会让调用方以为"还不知道"
        return (int) Math.max(1L, entry.durationMs() / PlaybackTimeline.MILLIS_PER_TICK);
    }

    // ------------------------------------------------------------------ 查询

    /** 当前版本号；0 = 还没加载。 */
    public static synchronized int version() {
        ensureLoaded();
        return version;
    }

    /**
     * 条目快照（按登记顺序）。
     *
     * <p>现在直接给 {@link TrackEntry}（带 id）——线上协议、客户端缓存、索引三处从此是同一种条目，
     * 不再有"扫描结果去掉 id 再拼回去"这种丢信息的转换。
     */
    public static synchronized List<TrackEntry> entries() {
        ensureLoaded();
        return CATALOG.entries();
    }

    /**
     * 保证 `store/<id>.ogg` 存在；投放口里还有原件就重新复制一份。
     *
     * <p>为什么需要：`store/` 是服务端实体，但它是普通目录，人可能删掉/搬走里面的文件
     * （实测有人把 `store/*.ogg` 当垃圾清了）。实体没了只靠"回落投放口原件"能播，
     * 可一旦管理员再删掉投放口原件，这首就彻底没了。这里在发文件前顺手补回来。
     *
     * @return 实体是否可用
     */
    public static synchronized boolean ensureEntity(TrackId id, String name) {
        ensureLoaded();
        if (id == null) {
            return false;
        }
        File target = new File(audioDir(), id.hex() + ".ogg");
        if (target.isFile() && target.length() > 0L) {
            return true;
        }
        File source = name == null ? null : new File(musicDir(), name);
        if (source == null || !source.isFile() || source.length() <= 0L) {
            // 0 字节当"还在拷贝"：复制过去也是个空文件，等于把"缺失"变成"损坏"
            return false;
        }
        if (!audioDir().isDirectory() && !audioDir().mkdirs()) {
            return false;
        }
        try {
            copy(source, target);
            Log.debug("catalog entity restored id=" + id.shortHex()
                + " name=" + name);
            return true;
        } catch (IOException e) {
            Log.warn("entity restore failed id=" + id.shortHex(), e);
            return false;
        }
    }

    /** 这个 id 在不在列表里（按 id 要文件时的准入判断）。 */
    public static synchronized boolean containsId(TrackId id) {
        ensureLoaded();
        return id != null && CATALOG.entry(id) != null;
    }

    /** id → 条目；没登记过返回 null（上传去重时要拿它的名字回话）。 */
    public static synchronized TrackEntry entryOf(TrackId id) {
        ensureLoaded();
        return id == null ? null : CATALOG.entry(id);
    }

    /** 名字在不在列表里。 */
    public static synchronized boolean contains(String name) {
        ensureLoaded();
        return name != null && CATALOG.resolveName(name) != null;
    }

    /** 名字 → id；没登记过返回 null。 */
    public static synchronized TrackId idOf(String name) {
        ensureLoaded();
        return name == null ? null : CATALOG.resolveName(name);
    }

    /** id → 名字；没登记过返回 null。 */
    public static synchronized String nameOf(TrackId id) {
        ensureLoaded();
        return id == null ? null : CATALOG.nameOf(id);
    }

    /**
     * 保证"索引读过 + 目录至少扫过一次"。
     *
     * <p>用途：第一次有人要列表/要文件时，不必等 {@link CatalogTicker} 的 2 秒节拍。
     * **注意它不负责算哈希**——哈希要按 tick 摊（决策 AG），所以刚扫描完的那一瞬间列表可能还短，
     * 几秒后才补齐；这是有意的，不要为了"立刻完整"把哈希塞进这条路。
     */
    public static synchronized void ensureScanned() {
        ensureLoaded();
        if (lastFingerprint == Long.MIN_VALUE) {
            refreshIfChanged();
        }
    }

    public static synchronized int size() {
        ensureLoaded();
        return CATALOG.size();
    }

    /** 取走"有没有变化"的标记：{@link CatalogTicker} 每 2 秒用它决定要不要广播。 */
    public static synchronized boolean takeDirty() {
        boolean was = dirty;
        dirty = false;
        return was;
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 服务端关停：把整份内存索引丢掉。**只清内存，不碰磁盘**。
     *
     * <p>为什么要有这一步：这些字段全是 {@code static}，而 mod 类只加载一次——单人游戏退出存档、
     * 再进另一个存档（或换一个专用服配置重启）时，进程不换、类不换，`loaded` 还是 true，
     * 于是**新世界直接沿用上一个世界的列表**：版本号从上一个世界接着涨、`music/` 与 `store/`
     * 指向上一个存档的目录、投放在旧目录里的文件被当成"这个世界也有"。症状是"进存档后列表里
     * 有一堆听不了的歌"，而日志里连一行 `catalog dir=` 都没有（因为它没重新加载）。
     *
     * <p>落盘不用在这里补：登记/改名/时长每改一次都已经 `CatalogIndex.save`，`dirty` 只是
     * "要不要广播"的标记，关停时没有客户端可广播。
     *
     * <p>`loaded=false` 是这里唯一真正重要的一行：下一次 `ensureLoaded` 会重新读 index.json、
     * 重扫投放口、重算待哈希队列。
     */
    public static synchronized void reset() {
        boolean was = loaded;
        CATALOG.clear();
        IDS.clear();
        MTIME.clear();
        OWNERS.clear();
        PENDING.clear();
        deleted = new DeletedTracks();
        version = 0;
        lastFingerprint = Long.MIN_VALUE;
        loaded = false;
        dirty = false;
        scanCount = 0;
        lastSkippedLog = null;
        lastStrayLog = null;
        if (was) {
            Log.info("catalog reset (server stopping)");
        }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 拷贝实体的中间文件后缀：`<id>.ogg.copy`。
     *
     * <p>不以 `.ogg` 结尾，所以目录扫描看不见它；崩溃残留由 {@link UploadStore#discardPartials()}
     * 在下次加载目录时清掉。放在这里是因为**写入方**是这个类，清理由 UploadStore 借用。
     */
    static final String COPY_SUFFIX = ".ogg.copy";

    /**
     * 复制一份实体到 {@code store/}。
     *
     * <p><b>先写 `.copy` 再原子改名</b>：这个文件是"下载这份音频的唯一来源"，一旦半截留在
     * {@code store/<id>.ogg}，下一次扫描看到"目标已存在且长度 > 0"就不会再复制，坏文件从此
     * 变成登记在 `index.json` 里的正式曲目——所有客户端算出来的 SHA-1 永远对不上，只能人工删。
     *
     * <p>{@code ATOMIC_MOVE} 在同卷上是改名，不会出现"目标存在但内容不全"的窗口；文件系统不支持
     * （跨卷、部分网络盘）时退回 {@code REPLACE_EXISTING}。临时文件在异常路径上删掉。
     */
    private static void copy(File source, File target) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + COPY_SUFFIX);
        try {
            InputStream in = new FileInputStream(source);
            try {
                OutputStream out = new FileOutputStream(tmp);
                try {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }
}
