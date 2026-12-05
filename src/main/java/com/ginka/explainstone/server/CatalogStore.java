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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.EntityAudit;
import com.ginka.explainstone.logic.History;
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
 *   <li>{@code index.ndjson} —— **唯一事实来源**：重启先读它，再把投放口里新出现的文件合并进来。</li>
 * </ul>
 *
 * <p><b>哈希为什么排队算</b>（决策 AG）：一首 3MB 的歌算 sha1 约 10–20ms，32MB 的上限下能到
 * 一两百毫秒。一次性算完几十首就是好几秒的卡顿，所以排成队列、一次一个。
 *
 * <p><b>但"一次一个"不等于"放在 tick 里"</b>：一趟读满 32MB 再写一份到 {@code store/}，放在
 * 服务端主线程上就是**一整拍都停在那儿**——管理员一次拖进 50 首，就是连续 50 拍的重 IO，
 * 全服跟着一卡一卡。现在这两个动作都在 {@link #HASHER} 这一条后台线程上做，主线程只负责
 * 「取下一个名字」与「把算好的结果登记进内存」，登记前后的状态修改仍然只发生在主线程。
 * 同一时刻只允许一个哈希任务在跑（{@link #hashInFlight}），所以后台不会自己堆成一条长队。
 *
 * <p><b>版本号与指纹不是一回事</b>（决策 AD）：指纹只用来判断"目录变没变"；
 * 对外的 {@link #version()} 是每次登记/改名 +1 的整数——协议要用 `>` 比较，日志要能看出"第几次变更"。
 *
 * <p>线程：对外方法全部在主线程（ServerTick / 登录事件 / 包处理）调用，并且 `synchronized`；
 * 只有 {@link #runHash} 跑在后台线程，它不碰任何静态状态，结果经 {@link #HASHED} 队列交回。
 * 复制实体（{@link #copy}）可能同时来自后台与主线程，用 {@link #COPY_LOCK} 互斥。
 */
public final class CatalogStore {

    /** 外部可见的版本号：单调递增；0 = 还没加载/扫描过。 */
    private static int version;

    /** 内存索引：id → 条目 + 名字别名（规则全在 {@link TrackCatalog}，那边有 16 条单测）。 */
    private static final TrackCatalog CATALOG = new TrackCatalog();

    /**
     * 投放口里每个名字上一次见到的 mtime（大小另有出处：{@link TrackEntry#sizeBytes()}）。
     * 两者一起才足以判断"这份文件是不是换了内容"——只比大小会漏掉"同大小改写"。
     * **必须持久化**（写进 index.ndjson）：不然每次重启都会把全部文件重算一遍 sha1。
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
    /**
     * 实体审计的间隔（次重扫）。5 × 2 秒 = 10 秒：`store/` 里少了一份，10 秒内就下架，
     * 又不至于每 tick 都去遍历目录。判"在不在"只看一次 `list()` 的名字集合，不逐条 stat。
     */
    private static final int AUDIT_EVERY_SCANS = 5;
    /** 名字 → 已登记的 id，省去每次反查。 */
    private static final Map<String, TrackId> IDS = new HashMap<String, TrackId>();
    /**
     * id → 来源记录（b3）：谁上传的、什么时候。**个人配额的唯一依据**，必须与 index.ndjson 一起落盘。
     * 投放口扫描登记的条目**没有**记录（不是谁上传的），读取时统一当 {@link TrackOwner#untracked()}。
     */
    private static final Map<TrackId, TrackOwner> OWNERS = new HashMap<TrackId, TrackOwner>();
    /**
     * 待哈希的名字队列（先进先出，一次处理一个）。
     *
     * <p>用 {@link LinkedHashSet} 而不是 {@code ArrayList}：入队要按名字去重（同一份文件在
     * "排进去了还没算完"时被再次发现，不该排第二遍），而扫描路径每 2 秒会对**每个**条目做一次
     * "在不在队列里"的询问——{@code List.contains} 是 O(n)，5000 个文件就是每秒数百万次字符串
     * 比较，纯 CPU 的假风暴。{@code LinkedHashSet} 的 contains 是 O(1) 且保留插入顺序。
     */
    private static final LinkedHashSet<String> PENDING = new LinkedHashSet<String>();
    /**
     * 后台哈希线程：**唯一**一条。
     *
     * <p>为什么单线程：一次只处理一个文件，磁盘不会被随机读打散；同时它天然给出"最多一个
     * 待登记结果"的上界，主线程不必维护队列长度。
     */
    private static final ExecutorService HASHER = Executors.newSingleThreadExecutor(
        new ThreadFactory() {
            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "explainstone-hash");
                thread.setDaemon(true);
                return thread;
            }
        });
    /** 后台算完、等主线程登记的结果。 {@link #HASH_LOCK} 保护。 */
    private static final Queue<Hashed> HASHED = new ArrayDeque<Hashed>();
    private static final Object HASH_LOCK = new Object();
    /**
     * 有一个哈希任务在跑（或者结果还没被主线程登记）。**它同时是限流阀**：为 true 时
     * {@link #hashOnePending()} 不再取下一个名字，所以后台永远只有一份在途。
     */
    private static boolean hashInFlight;
    /**
     * 哈希任务的代次：{@link #reset()} 时 +1。
     *
     * <p>为什么需要：停服/换存档时后台可能正读着一份文件，它的结果会在下一个世界加载之后才回来。
     * 不做代次检查，那一份结果就会被登记进**新世界**的列表（名字对不上、id 对不上，还会白写一次
     * `index.ndjson`）。
     */
    private static int hashEpoch;
    /**
     * 正在后台算的那个名字（{@code null} = 没有）。
     *
     * <p>为什么要单独记：名字从 {@link #PENDING} 里取出、到结果回来之间有一段时间，这期间
     * 目录要是被改了一下（管理员又丢了一首），扫描会把"还没登记"的它**再排一次**，于是一份
     * 32MB 的文件被读两遍。扫描那边查这个字段就能跳过。
     */
    private static String hashInFlightName;
    /**
     * 复制实体的互斥。后台哈希线程会顺手把 {@code store/<id>.ogg} 落实体，主线程的
     * {@link #ensureEntity} 也会——两条线同时复制同一个 id 会抢同一个 {@code .ogg.copy} 临时文件，
     * 谁后改名谁就把对方那份写到一半的内容顶掉。
     */
    private static final Object COPY_LOCK = new Object();
    /**
     * 扫描路径攒下的"要落盘"标记（{@link #flushDeferred()} 一次提交）。
     *
     * <p>4.2.7 起攒的不再是快照，而是 {@link #DIRTY_INDEX} 里那批**变过的 id**：一次拖进 50 首，
     * 2 秒后只编 50 行（约 10KB），而不是重写整表——写成本只与"改了几条"有关，与库的总规模无关。
     * 4.2.6 及以前攒的是整份快照，5000 首的服上改一首也要写 1 MB。
     *
     * <p>上传/下架这类玩家显式动作不等这 2 秒（走 {@code saveIndexNow}），但仍然异步。
     */
    private static boolean indexSaveDeferred;
    private static boolean historySaveDeferred;
    private static boolean deletedSaveDeferred;

    /**
     * 这一轮改过的曲目 id（十六进制）。**"哪条变过"就够了**，不需要描述变了哪个字段——
     * 追加写的是整行 `put`，覆盖即最新（4.2.7）。
     *
     * <p>用 {@link LinkedHashSet}：同一首在一轮里被改两次（扫描登记 + 补时长）只追加一行；
     * 顺序稳定，出问题时日志/文件都能对上。
     */
    private static final Set<String> DIRTY_INDEX = new LinkedHashSet<String>();
    /** 这一轮动过的账本 id：编码时按**当前**账本状态决定写 `add` 还是 `del`。 */
    private static final Set<String> DIRTY_DELETED = new LinkedHashSet<String>();
    /**
     * 待追加的历史事件。**不能用集合**：历史是流水，同一首动两次要留两行，去重就把时间线掐断了。
     */
    private static final List<HistoryIndex.Pending> HISTORY_PENDING =
        new ArrayList<HistoryIndex.Pending>();
    /**
     * 待追加事件的上限。到顶说明"攒了很久没落盘"（正常每 2 秒就 flush 一次）：
     * 此时改成**整份压缩**——压缩写的是内存里的全部历史，天然包含这些事件。
     */
    private static final int MAX_HISTORY_PENDING = 4096;
    /** 上一条触发的"必须压缩"标记；压缩成功提交后才清。 */
    private static boolean historyOverflow;
    /**
     * 上一次提交出去的索引版本号。
     *
     * <p>追加写只在版本变了时才带一条 `v` 行：不带的话重启会读回旧版本号，客户端列表版本回退
     * （表现为"明明加了歌，客户端还是老的"）。每 2 秒都带一条又太浪费（一天几万行）。
     */
    private static int persistedVersion;
    /**
     * 单次增量最多编多少行。超过就改成整份压缩：一次写 500 条 put 行（约 100KB）未必比
     * 写一份全量（几千条，几百 KB）省，而且留下更多历史行等下一轮压缩来吃。
     */
    private static final int MAX_DELTA_ROWS = 512;
    /** 上一次扫描的指纹；{@link Long#MIN_VALUE} = 还没扫过。 */
    private static long lastFingerprint = Long.MIN_VALUE;
    /** index.ndjson 读过了吗。 */
    private static boolean loaded;
    /**
     * 「哪些歌被删过」的账本（`deleted.ndjson`）：条目被摘掉时记一条，同一份内容以同名重新登记时抹掉。
     *
     * <p>用途只有一个：客户端提交前能分清"这首是服务端删过的"与"这首是刚上传还没登记的"，
     * 前者要问一句，后者不该拦。
     */
    private static DeletedTracks deleted = new DeletedTracks();
    /**
     * 删除账本的**版本号**：新增一条（下架）或抹掉一条（重新登记）都 +1。
     *
     * <p>它是下发给客户端那份"删过的 sha 简表"唯一的变更信号：服务端每 10 秒比一次版本，
     * 变了才推（见 {@code DeletedSync}）。**不能拿账本条数当版本**——"删一首、回来一首"
     * 条数不变，客户端就永远不知道该把那条抹掉。
     */
    private static int deletedRevision;
    /**
     * 内容历史（`history.ndjson`，U12）：上传、删除、复活按哈希分组排成时间线。
     *
     * <p>它记的是**过程**，与上面那份"当前删过什么"的账本分工明确：账本会被重新登记抹掉，
     * 历史不会。只给管理员看、不下发（见 {@link History} 的类注释）。
     */
    private static History history = new History();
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
     * 实体审计：索引里登记着、`store/<id>.ogg` 却不在的那几条该怎么办。
     *
     * <p>**为什么要有**：`store/` 是普通目录，实测有人当垃圾清过。清掉之后条目还挂在列表里，
     * 客户端点一次白等一次超时，症状是"列表里有歌、点下去没声音"，而管理员往往很久之后才发现。
     *
     * <p>**多久跑一次**：每 {@link #AUDIT_EVERY_SCANS} 次重扫（5 × 2 秒 = 10 秒），启动时另有一次。
     * 判"在不在"用的是一次目录遍历（`list()` 拿名字集合），不是逐条 `isFile()`：5000 首时
     * 前者是一趟 `readdir`、后者是 5000 次 `stat`——这才敢把间隔从 30 秒缩到 10 秒。
     *
     * <p>**缺了怎么办**（判据全在 {@link EntityAudit}，那边有单测）：
     * <ul>
     *   <li>原件还在 → 补一份；每轮最多 {@link #MAX_RESTORES_PER_AUDIT} 个，因为一次补就是一次
     *       整文件复制（最长 32MB），而这段跑在主线程上；</li>
     *   <li>原件也不在 → **立刻下架**，且**不受上面那个名额限制**：下架只是改内存 + 落一次索引，
     *       没有复制。两件事共用一个名额，会让"`store/` 与投放口都被清空"的状态按 30 秒一首
     *       拖上几个小时——那正是这次要修的症状；</li>
     *   <li>判断不了（投放口目录没挂上）→ 只记 deferred，**绝不清列表**。</li>
     * </ul>
     *
     * <p>这里**不判"实体是不是 0 字节"**：写实体是先写 `.copy` 再原子改名，正常路径产生不了 0 字节；
     * 真被外部截断时，发送路径（{@code AudioStore.resolveById} → {@link #ensureEntity}）的
     * `length > 0` 检查会把它当缺失并顺手补一份（按 id 冷却 60 秒），不需要审计每轮为它 stat 一遍。
     */
    private static final int MAX_RESTORES_PER_AUDIT = 1;

    /**
     * 原件还在不在。
     *
     * <p>投放口目录整个不在时一律回"不知道"：盘没挂上、目录被改名，都会让"逐个文件都不存在"，
     * 这时候下"内容真没了"的结论等于把整个列表删掉——比缺几首歌严重得多。
     */
    private static final EntityAudit.Sources SOURCES = new EntityAudit.Sources() {
        @Override
        public Boolean has(String name) {
            File music = musicDir();
            if (!music.isDirectory()) {
                return null;
            }
            return Boolean.valueOf(new File(music, name).exists());
        }
    };

    private static void auditEntities() {
        // 目录不在 = 一个实体都没有（该补 / 该下架）；目录在但读不出名单 = 不下任何结论
        File store = audioDir();
        String[] names = store.isDirectory() ? store.list() : new String[0];
        if (names == null) {
            Log.warn("catalog audit cannot list dir=" + store.getAbsolutePath()
                + " (entries kept)");
            return;
        }
        Set<String> storeNames = new HashSet<String>(Math.max(16, names.length * 2));
        Collections.addAll(storeNames, names);
        List<EntityAudit.Item> items = new ArrayList<EntityAudit.Item>(CATALOG.size());
        for (TrackEntry entry : CATALOG.entries()) {
            items.add(new EntityAudit.Item(entry.id(), entry.name()));
        }
        EntityAudit.Plan plan = EntityAudit.plan(items, storeNames, MAX_RESTORES_PER_AUDIT, SOURCES);
        int restored = 0;
        for (EntityAudit.Item item : plan.restore()) {
            if (ensureEntity(item.id, item.name)) {
                restored++;
            }
        }
        int dropped = 0;
        for (EntityAudit.Item item : plan.drop()) {
            if (dropEntity(item.id, item.name)) {
                dropped++;
            }
        }
        if (restored > 0 || dropped > 0 || plan.deferred() > 0) {
            Log.info("catalog audit missing=" + plan.missing() + " restored=" + restored
                + " dropped=" + dropped + " deferred=" + plan.deferred()
                + " version=" + version);
        }
        if (dropped > 0) {
            // 版本已经涨过：落盘，否则重启后又把死条目读回来。
            // 这里一次性提交：上面是逐条改内存的，一条一交会把一次审计变成 N 份快照
            saveIndexNow();
            // 账本同样要落盘：丢了的后果是"以后提交不再提示"，属于静默退化
            saveDeletedNow();
            saveHistoryNow();
        }
    }

    /**
     * 摘掉一条"两处都没有"的条目（审计路径）。**只改内存**，落盘由调用方合并做一次。
     *
     * <p>动手前再对一次名字：审计是一趟目录遍历 + 一趟条目遍历，中间夹着别的线程登记是可能的
     * （比如后台哈希刚登记了一首同名歌）。名字对不上就什么都不做——宁可下一轮再判，也不能摘错。
     *
     * @return 是否真的摘掉了
     */
    private static boolean dropEntity(TrackId id, String name) {
        String known = CATALOG.nameOf(id);
        if (known == null || !known.equals(name)) {
            return false;
        }
        CATALOG.remove(id);
        IDS.remove(name);
        MTIME.remove(name);
        OWNERS.remove(id);
        // **对外的版本号也要涨**：CATALOG.remove 只涨它自己那份（索引语义），
        // 而协议与日志用的是这里的 version。漏了这一行，客户端永远不会知道列表少了东西
        // （条目没了而版本没变，客户端列表里就会挂着死条目）。
        version++;
        dirty = true;
        markIndex(id);
        droppedLog(id, name);
        return true;
    }

    /** 下架时那几笔账：删除账本（客户端提交前的比对）、账本版本、内容历史、一行警告。 */
    private static void droppedLog(TrackId id, String name) {
        // **记一笔"这首被删过"**：客户端提交时才知道该不该问一句。
        // 记的是内容哈希 + 删掉时的名字——同名换内容的重新上传不该被当成"还是那一首"。
        deleted.record(id, name);
        markDeleted(id);
        // 账本变了：客户端那份 10 秒镜像要跟着变，否则上传前的第一道比对会漏
        bumpDeletedVersion();
        // 同一件事在**历史**里也留一条：账本会被重新登记抹掉，历史不会（U12）
        recordHistory(id, History.Kind.DELETED, name, "server");
        Log.warn("catalog drop id=" + id.shortHex()
            + " name=" + name + " reason=no-entity-no-source");
    }

    /**
     * 这份内容重新登记了：把"被删过"那条抹掉（**按内容抹，名字无关**）。
     *
     * <p>不抹的话，玩家删了又传回来，以后每次提交都会再问他一遍"这首服务端删过，还提交吗"——
     * 明明已经重新登记了。换名字传回来同样要抹：账本记的是"这首歌"。
     *
     * @param who       让这份内容回来的人（上传者名）；扫描路径没有提交者，传 {@code server}
     * @param immediate 立即落盘（上传这类显式动作）还是跟扫描节拍合并（扫描路径：一次补 50 首
     *                  回来时不该写 50 遍账本）
     */
    private static void forgetDeleted(TrackId id, String name, String who, boolean immediate) {
        if (deleted.forget(id)) {
            markDeleted(id);
            if (immediate) {
                saveDeletedNow();
            } else {
                deletedSaveDeferred = true;
            }
            // 抹掉也是一次变化：客户端要停止对这首弹"删过"的确认
            bumpDeletedVersion();
            // 账本上看不出"删过又回来"，历史里才有这条时间线（U12）。只有真的抹掉了才记：
            // 首次上传时账本里本来就没有这一条，不该凭空写一个 reregistered
            recordHistory(id, History.Kind.REREGISTERED, name, who);
            if (immediate) {
                saveHistoryNow();
            } else {
                saveHistoryDeferred();
            }
            Log.debug("deleted forget id=" + id.shortHex() + " name=" + name);
        }
    }

    /**
     * 记住"这份内容第一次进列表的时刻"（投放口淘汰的判据，U3）。
     *
     * <p>**只在没有记录时写**：已有 {@code addedAt} 的（上传登记写下的、升级后第一次扫描记下的）
     * 一律不刷新——每次扫描都刷新等于把它永久变成"最新"，淘汰永远轮不到它。
     *
     * <p>写的是 {@link TrackOwner}，但名字与 UUID 都留空：投放口扫描来的内容不属于任何玩家，
     * 配额统计按 UUID 过滤（空 UUID 不匹配任何人），所以这里只借用它的 {@code addedAt} 字段。
     */
    private static void rememberFirstSeen(TrackId id) {
        if (OWNERS.containsKey(id)) {
            return;
        }
        OWNERS.put(id, new TrackOwner(TrackOwner.NONE, TrackOwner.NO_UUID,
            System.currentTimeMillis()));
    }

    /** 账本快照（下发给客户端；调用方只读）。 */
    public static synchronized List<DeletedTracks.Record> deletedRecords() {
        ensureLoaded();
        return new ArrayList<DeletedTracks.Record>(deleted.records());
    }

    /**
     * 下发用的**简表**：只有内容 id，没有名字。
     *
     * <p>客户端拿它做上传前的第一道比对（只比哈希），所以名字一个字节都不用发——
     * 512 条 × 40 位十六进制 ≈ 21 KB，整份一个包就装得下（上限 32 KB）。
     */
    public static synchronized List<TrackId> deletedIds() {
        ensureLoaded();
        List<TrackId> ids = new ArrayList<TrackId>(deleted.size());
        for (DeletedTracks.Record record : deleted.records()) {
            if (record.id() != null) {
                ids.add(record.id());
            }
        }
        return ids;
    }

    /** 这份内容在删除账本里吗。**服务端才是权威**：客户端那份镜像可能落后 10 秒。 */
    public static synchronized boolean isDeleted(TrackId id) {
        if (id == null) {
            return false;
        }
        ensureLoaded();
        return deleted.contains(id);
    }

    /** 账本版本（见字段注释）；下发给客户端的那份简表用它判"要不要更新"。 */
    public static synchronized int deletedVersion() {
        ensureLoaded();
        return deletedRevision;
    }

    /** 账本变了：服务端 10 秒一次的推送据此发现变化。 */
    private static void bumpDeletedVersion() {
        deletedRevision++;
    }

    /**
     * 内容历史快照（U12；调用方只读，深拷贝）。
     *
     * <p>**不进协议、不下发**：给将来的管理员视图（U9）与排查用；眼下管理员直接读
     * `history.ndjson`。玩家侧没有、也不该有这条通道。
     */
    public static synchronized List<History.Group> historyGroups() {
        ensureLoaded();
        return history.groups();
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

    /** 第一次用到之前把 index.ndjson 读进来（重启后版本不回退、不重复广播）。 */
    public static synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        // 账本先读：后面的 auditEntities 会往里记新删的条目；历史同理（只加不减）
        DeletedIndex.Load deletedLoad = DeletedIndex.load();
        deleted = deletedLoad.tracks;
        // 读盘时账本里已经有东西：版本给个非 0 值，10 秒推送才会把它发出去。
        // （文件里没有版本号，也不需要——客户端的镜像每次进服都是空的）
        deletedRevision = deleted.isEmpty() ? 0 : 1;
        HistoryIndex.Load historyLoad = HistoryIndex.load();
        history = historyLoad.history;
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
            // 索引里没有 codec 字段，上面已经按文件头补对：回写一次，
            // 免得每次启动都为这些曲目重读一遍页头。**不涨版本号**——内容没变，只是补了元数据
            compactIndex(true);
            Log.info("catalog codec backfill rows=" + result.codecBackfilled);
        }
        // **迁移必须在这里、而且必须是压缩**：读到的是 4.2.6 的整份 JSON，ndjson 里一个字节都没有。
        // 这时候要是走追加，得到的是"只有增量、没有基础数据"的文件，下次启动一读就是空列表。
        if (result.migrated) {
            compactIndex(true);
            // 旧 `index.json` **保留不删、但从此不再更新**：万一 ndjson 出问题，它还能当回溯点。
            // 代价要说清：降级回 4.2.6 会读到迁移前那一刻的状态（之后的上传/删除它都不知道），
            // 所以这不是"可以随意回滚"，只是"数据不丢"。
            Log.info("catalog migrated to ndjson tracks=" + CATALOG.size()
                + " file=" + CatalogIndex.file().getAbsolutePath()
                + " legacy=" + WriteQueue.legacyFile(WriteQueue.Kind.INDEX).getName()
                + " (kept for rollback, no longer updated)");
        }
        if (deletedLoad.migrated) {
            compactDeleted(true);
        }
        if (historyLoad.migrated) {
            compactHistory(true);
        }
        // 迁移完成之前的"提交"只可能在内存里（上面三行都是直接压缩），
        // 版本号基线在这里对齐：之后只有真的变了才写 `v` 行
        persistedVersion = version;
        // 上传不支持续传：上一个进程被打断时留下的 `<id>.ogg.part` 谁也接不上，启动就删
        UploadStore.discardPartials();
        auditEntities();
        warnStrayFiles();
        if (!musicDir().isDirectory()) {
            // 目录整个不在（盘没挂、被改名、被删）：条目一律保留，但要让人知道"现在补不回来"
            Log.warn("catalog warn music-dir-missing dir="
                + musicDir().getAbsolutePath() + " (entries kept, nothing can be restored)");
        }
        // **无论空不空都打一行，而且带目录**：放错目录是"补歌不生效"最常见的原因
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
        // **投放口容量与格式治理放在扫描之前**（U3/U4，4.2.8 加格式）：格式不在 `limit.json` 的
        // `dropFormats` 里的、超单文件上限的都先挪进 rejected/，超总量的按加入时间挤掉最老的。
        // 放在扫描之后的话，"这一轮看到的目录"已经包含了马上要被挪走的文件，指纹与入队都得重算一遍。
        long singleFileLimit = DropCapacity.singleFileLimit(DropLimit.bytes());
        DropStore.rejectInvalid(singleFileLimit, DropLimit.formats());
        DropStore.enforceLimit();
        CatalogScan.Snapshot snapshot = CatalogScan.scan(musicDir(), singleFileLimit);
        // **先记"被忽略的文件"，再判指纹**：不合格的文件不进指纹，若放在 early return 之后，
        // 往目录里丢一个 .mp3 会完全静默（"补歌不生效"最常见的一类）。
        logSkipped(snapshot.skipped());
        warnStrayFiles();
        // 实体审计也要能周期性跑：管理员在服务端运行中删掉 store/ 里的文件时，
        // 只靠启动那次审计就得等到重启才摘掉死条目。
        if (++scanCount % AUDIT_EVERY_SCANS == 0) {
            auditEntities();
        }
        // 拒收区（rejected/）也要有上限：它只会在"有文件被拒收"时变大，所以平时不用扫；
        // 这里按自己的节拍（5 分钟）看一次，顺带兜住"管理员自己往里面塞东西"
        DropStore.maybeEnforceRejectLimit();
        if (snapshot.fingerprint == lastFingerprint) {
            return false;
        }
        lastFingerprint = snapshot.fingerprint;
        boolean queued = false;
        for (CatalogScan.Entry entry : snapshot.entries()) {
            if (PENDING.contains(entry.name) || entry.name.equals(hashInFlightName)) {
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
     * 推进哈希队列一步（每个 tick 调一次）。
     *
     * <p>只做三件轻活：登记上一轮算好的结果、取下一个名字、把任务丢给后台。**整读文件与整写
     * 实体都不在这里**——那两步在 {@link #HASHER} 上做，主线程这一段只有几次 `isFile()`。
     *
     * <p>任何一步失败都只记一行日志并跳过这个名字——**不能让一个坏文件挡住后面几十首**。
     */
    public static synchronized void hashOnePending() {
        ensureLoaded();
        drainHashed();
        if (hashInFlight || PENDING.isEmpty()) {
            return;
        }
        String name = pollPending();
        if (name == null) {
            return;
        }
        File source = new File(musicDir(), name);
        if (!source.isFile()) {
            MTIME.remove(name);
            return;
        }
        hashInFlight = true;
        hashInFlightName = name;
        HASHER.execute(new HashTask(name, source, hashEpoch));
    }

    /** 从队列头取一个名字（{@code LinkedHashSet} 没有 {@code removeFirst}，用迭代器）。 */
    private static String pollPending() {
        Iterator<String> iterator = PENDING.iterator();
        if (!iterator.hasNext()) {
            return null;
        }
        String name = iterator.next();
        iterator.remove();
        return name;
    }

    /**
     * 把后台算好的结果登记进索引（**主线程**）。
     *
     * <p>这一段必须在主线程：它改 {@code CATALOG} / {@code IDS} / {@code version}，还会写
     * `index.ndjson`——这些状态没有一处是并发安全的，也不该为了一条后台线程去加锁。
     */
    private static void drainHashed() {
        Hashed done;
        while (true) {
            synchronized (HASH_LOCK) {
                done = HASHED.poll();
            }
            if (done == null) {
                return;
            }
            // 结果到手才算"这次任务结束"：在算完的那一刻就放开，会在登记之前又投一个新任务，
            // 于是两份结果交替登记、后半段还得排队等锁
            hashInFlight = false;
            hashInFlightName = null;
            if (done.epoch != hashEpoch) {
                // 上一个世界/上一次加载的任务：结果对新世界没有意义，直接丢掉
                Log.debug("hash result dropped name=" + done.name + " epoch=" + done.epoch);
                continue;
            }
            if (done.error != null) {
                // 记下这次看到的时间：文件没再被改动就不再反复重试（否则每 2 秒刷一行日志）。
                // 正在被拷贝的文件大小/mtime 还在变，下一轮自然会重试。
                MTIME.put(done.name, Long.valueOf(done.mtimeMs));
                Log.error("hash failed name=" + done.name, done.error);
                continue;
            }
            if (done.id == null) {
                // 文件在排队与读取之间消失了：当它没出现过，等下一轮扫描重新发现
                MTIME.remove(done.name);
                continue;
            }
            register(done.name, new File(musicDir(), done.name), done.id);
        }
    }

    /**
     * 后台任务：算 sha1 + 落实体。**不碰任何静态可变状态**，结果只往 {@link #HASHED} 里放一条。
     *
     * <p>异常必须自己吞掉并交一条"失败结果"回去：漏一条，{@link #hashInFlight} 就永远是 true，
     * 整个队列从此停摆（而且日志里什么都看不到）。
     */
    private static final class HashTask implements Runnable {
        private final String name;
        private final File source;
        private final int epoch;

        HashTask(String name, File source, int epoch) {
            this.name = name;
            this.source = source;
            this.epoch = epoch;
        }

        @Override
        public void run() {
            TrackId id = null;
            long mtime = 0L;
            IOException error = null;
            try {
                mtime = source.lastModified();
                id = Hasher.sha1Of(source);
                ensureEntityOffThread(id, source);
            } catch (IOException e) {
                error = e;
            } catch (RuntimeException e) {
                // 内存不够、路径非法这类：当成一次失败，队列必须能继续往下走
                error = new IOException(e.toString(), e);
            } catch (Throwable e) {
                // Error（OOM 之类）也兜住：漏一条结果，hashInFlight 就永远是 true，队列从此停摆
                error = new IOException(e.toString());
            }
            synchronized (HASH_LOCK) {
                HASHED.add(new Hashed(name, id, mtime, error, epoch));
            }
        }
    }

    /** 一次哈希的结果（名字 + 内容 id 或失败原因）。 */
    private static final class Hashed {
        final String name;
        final TrackId id;
        final long mtimeMs;
        final IOException error;
        final int epoch;

        Hashed(String name, TrackId id, long mtimeMs, IOException error, int epoch) {
            this.name = name;
            this.id = id;
            this.mtimeMs = mtimeMs;
            this.error = error;
            this.epoch = epoch;
        }
    }

    /**
     * 后台线程上把 {@code store/<id>.ogg} 落实体（已存在就跳过）。
     *
     * <p>放在后台是为了让"复制 32MB"也离开 tick；{@link #register} 里那段复制因此变成兜底
     * （只有后台复制失败时才会走到，那种情况下它至少还能再试一次）。
     */
    private static void ensureEntityOffThread(TrackId id, File source) throws IOException {
        if (id == null) {
            return;
        }
        File target = new File(audioDir(), id.hex() + ".ogg");
        if (target.isFile() && target.length() > 0L) {
            return;
        }
        File dir = audioDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create audio dir: " + dir);
        }
        copy(source, target);
    }

    private static void register(String name, File source, TrackId id) {
        if (!source.isFile()) {
            // 排队时在、轮到它时没了（管理员刚删掉）：不登记——否则会写进一条 size=0、
            // codec=UNKNOWN 的坏条目，客户端每次点它都白等一次超时。留给下一轮扫描按目录实际情况处理
            MTIME.remove(name);
            return;
        }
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
            // 旧 id 从列表里消失了：追加写要把它编成一条 `del`，否则重启后它会"复活"
            markIndex(previous);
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
            // 旧内容从列表里消失了（同名换了内容），历史里记一条 deleted：
            // 不记的话这首的时间线就断在"上传"上，看不出它是被顶掉还是自己没的
            recordHistory(previous, History.Kind.DELETED, name, "server");
            saveHistoryDeferred();
        }
        // 编码在登记时认一次：投放口那份就在手上，读 8KB 页头，比之后再去 store/ 读一遍更省
        TrackEntry entry = new TrackEntry(id, name, source.length(), durationOf(id),
            OggCodec.detect(source));
        TrackCatalog.AddResult result = CATALOG.add(entry);
        switch (result) {
            case ADDED:
            case RENAMED:
                IDS.put(name, id);
                forgetDeleted(id, name, "server", false);
                version++;
                dirty = true;
                markIndex(id);
                MTIME.put(name, Long.valueOf(source.lastModified()));
                rememberFirstSeen(id);
                saveIndexDeferred();
                Log.info("catalog add name=" + name
                    + " id=" + id.shortHex() + " codec=" + entry.codec().name()
                    + " version=" + version + " tracks=" + CATALOG.size());
                break;
            case ALREADY_PRESENT:
                IDS.put(name, id);
                forgetDeleted(id, name, "server", false);
                // 内容没变、只是 mtime 被外部动过（拷贝/还原文件）：刷新持久化的 mtime，
                // 否则每次重启都会把这首重算一遍 sha1。**不动版本号**——客户端不需要重拉。
                Long knownMtime = MTIME.get(name);
                long currentMtime = source.lastModified();
                if (knownMtime == null || knownMtime.longValue() != currentMtime) {
                    MTIME.put(name, Long.valueOf(currentMtime));
                    // mtime 也是 `put` 行的一部分：不标脏的话这一轮什么都没有提交，重启又重算 sha1
                    markIndex(id);
                    saveIndexDeferred();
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
     *
     * @param freshContent 三处都没有这份内容（{@link com.ginka.explainstone.logic.SubmissionRule}）。
     *                     为 {@code false} 时条目照登、**归属不写**：盘上已有残留说明这份内容
     *                     不是他带来的，记他名下会把他没贡献的体积算进他的配额
     */
    public static synchronized TrackCatalog.AddResult registerUploaded(TrackId id, String name,
                                                                      long sizeBytes, String ownerName,
                                                                      String ownerUuid, long addedAt,
                                                                      boolean freshContent) {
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
            // 上传历史从这里开始记（U12）：latest.log 会轮转，旧账留不住，历史文件不会。
            // 先记 uploaded，再让 forgetDeleted 补 reregistered（这份内容删过又回来时才有）
            recordHistory(id, History.Kind.UPLOADED, name, ownerName);
            forgetDeleted(id, name, ownerName, true);
            saveHistoryNow();
            // 只有"三处都为空"的提交才写归属：盘上还有残留时，这份内容不是他带来的，
            // 写了他的名字就会把别人的内容算进他的配额（见 SubmissionRule）
            if (freshContent) {
                OWNERS.put(id, new TrackOwner(ownerName, ownerUuid, addedAt));
            }
            version++;
            dirty = true;
            markIndex(id);
            saveIndexNow();
            // 字段名一律 ASCII：控制台是平台编码（中文 Windows = GBK），中文 grep 不到（附录 C.34）
            Log.info("catalog upload name=" + name + " id=" + id.shortHex()
                + " by=" + ownerName + " bytes=" + sizeBytes
                + " owner=" + (freshContent ? "new" : "kept")
                + " codec=" + CATALOG.entry(id).codec().name() + " version=" + version
                + " tracks=" + CATALOG.size());
        }
        return result;
    }

    /**
     * 名字 → 首次进列表的毫秒时刻；{@code -1} = **还没登记**（刚拷进投放口、哈希还没轮到）。
     *
     * <p>返回 -1 而不是 0：0 在 {@link TrackOwner} 里表示"升级前的老条目"（那时没有这个字段），
     * 它是**真的老**，淘汰时排最前；而"还没登记"是**最新**的，两者不能混成一个值。
     */
    public static synchronized long addedAtOfName(String name) {
        ensureLoaded();
        if (name == null) {
            return -1L;
        }
        TrackId id = IDS.get(name);
        if (id == null) {
            return -1L;
        }
        TrackOwner owner = OWNERS.get(id);
        return owner == null ? 0L : owner.addedAt();
    }

    /** 管理员删条目（U7）的结果。 */
    public static final class DeleteResult {
        /** 条目是否真的被摘掉（两处文件都清干净了才算）。 */
        public final boolean ok;
        /** 条目的名字；没找到时为 {@code null}。 */
        public final String name;
        /** 两处合计释放的字节数（删除前取的长度）。 */
        public final long bytes;
        /** 投放口原件是否被删掉（原本就不存在也算"清干净"）。 */
        public final boolean dropRemoved;
        /** {@code store/} 实体是否被删掉。 */
        public final boolean entityRemoved;

        DeleteResult(boolean ok, String name, long bytes, boolean dropRemoved,
                     boolean entityRemoved) {
            this.ok = ok;
            this.name = name;
            this.bytes = bytes;
            this.dropRemoved = dropRemoved;
            this.entityRemoved = entityRemoved;
        }
    }

    /**
     * **下架一首歌**：删 {@code store/<id>.ogg} 与投放口原件，再摘索引条目（U7，管理员专属）。
     *
     * <p><b>为什么必须两处一起删</b>（PLAN §4.13 U3 限制④）：只剩 {@code store/} 时，
     * {@code auditEntities} 下轮就从投放口原件重建；只剩投放口时，下一轮扫描会把
     * 同一个文件重新登记回来——两种"删除"都会表现为"删了又出现"。
     *
     * <p><b>删不干净就不摘条目</b>：文件被播放器占着（Windows）时删除会失败，这时保留条目、
     * 返回 {@code ok=false}，管理员能重试；硬摘条目只会让"文件还在、列表里没了"变成更难查的状态。
     *
     * @param actor 操作者名（审计与历史里记这个）
     */
    public static synchronized DeleteResult deleteTrack(TrackId id, String actor) {
        ensureLoaded();
        if (id == null) {
            return new DeleteResult(false, null, 0L, false, false);
        }
        String name = CATALOG.nameOf(id);
        if (name == null) {
            return new DeleteResult(false, null, 0L, false, false);
        }
        long bytes = 0L;
        // 两条路径各自判"原本在不在、删没删掉"：只有"原本就不在"和"删掉了"算干净
        File drop = new File(musicDir(), name);
        boolean dropExisted = drop.isFile();
        boolean dropRemoved = false;
        if (dropExisted) {
            bytes += drop.length();
            dropRemoved = drop.delete();
        }
        File entity = new File(audioDir(), id.hex() + ".ogg");
        boolean entityExisted = entity.isFile();
        boolean entityRemoved = false;
        if (entityExisted) {
            bytes += entity.length();
            entityRemoved = entity.delete();
        }
        boolean dropClean = !dropExisted || dropRemoved;
        boolean entityClean = !entityExisted || entityRemoved;
        if (!dropClean || !entityClean) {
            Log.warn("catalog delete failed name=" + name + " id=" + id.shortHex()
                + " by=" + actor
                + " drop=" + (dropExisted ? String.valueOf(dropRemoved) : "absent")
                + " entity=" + (entityExisted ? String.valueOf(entityRemoved) : "absent"));
            return new DeleteResult(false, name, bytes, dropRemoved, entityRemoved);
        }
        // 两处都清干净了才摘条目：顺序反了的话，中途失败会留下"文件在、索引没了"的空档
        CATALOG.remove(id);
        IDS.remove(name);
        MTIME.remove(name);
        OWNERS.remove(id);
        version++;
        dirty = true;
        markIndex(id);
        saveIndexNow();
        // 账本要记：同名内容再传回来时，客户端会问一句"这首服务端删过"（决策 AR）
        deleted.record(id, name);
        markDeleted(id);
        bumpDeletedVersion();
        saveDeletedNow();
        recordHistory(id, History.Kind.DELETED, name, actor);
        saveHistoryNow();
        Log.info("catalog delete name=" + name + " id=" + id.shortHex()
            + " by=" + actor
            + " drop=" + (dropExisted ? "removed" : "absent")
            + " entity=" + (entityExisted ? "removed" : "absent")
            + " bytes=" + bytes + " version=" + version + " tracks=" + CATALOG.size());
        return new DeleteResult(true, name, bytes, dropRemoved, entityRemoved);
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
     * 记下客户端上报的时长（b4）。**时长是曲目属性，写进 `index.ndjson`，重启不丢。**
     *
     * <p>为什么不再用内存表：那套在重启后清空，于是"服务端明明知道这首歌多长"这件事
     * 每重启一次就要靠客户端再报一遍；没人报就一直 0，方块在顺序模式下不换歌。
     *
     * <p>三条规矩：
     * <ul>
     *   <li>**只在列表里查得到 id 时才记**：列表外的名字没有 id，也就没有地方持久化。
     *       这类名字（只有客户端本地有这个文件）的时长只留在那个方块自己的时间轴上，
     *       不跨方块补齐——它们本来也发不出文件；</li>
     *   <li>**只朝"更长"修正**：已经有值时不接受更短的（差 1 秒内算抖动）。若"只认第一个"，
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
        // 漏了这一行，客户端界面上的总时长要等下一次别的变更才更新。
        version++;
        dirty = true;
        markIndex(id);
        saveIndexNow();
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
     * 按 **sha1 前缀**找条目（管理员用 {@code store/<sha1>.ogg} 或摘要前 8 位下架时用）。
     *
     * <p>返回列表而不是单个：前缀天然可能撞车，**撞了就得多给几位**，不能随便挑一个删掉。
     * 结果按名字排序，让"对上了哪几首"的提示每次一致。
     */
    public static synchronized List<TrackEntry> findByPrefix(String hexPrefix) {
        ensureLoaded();
        List<TrackEntry> hits = new ArrayList<TrackEntry>();
        if (hexPrefix == null || hexPrefix.isEmpty()) {
            return hits;
        }
        String prefix = hexPrefix.toLowerCase(Locale.ROOT);
        for (TrackEntry entry : CATALOG.entries()) {
            if (entry.id().hex().startsWith(prefix)) {
                hits.add(entry);
            }
        }
        Collections.sort(hits, new java.util.Comparator<TrackEntry>() {
            @Override
            public int compare(TrackEntry a, TrackEntry b) {
                return a.name().compareToIgnoreCase(b.name());
            }
        });
        return hits;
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
     * 关停时等最后一次落盘的上限（毫秒）。盘真卡死时宁可丢掉最后一版也不能让关服挂在这里——
     * 5 秒是"机械盘寻道 + 几百 KB 写完"的几十倍余量。
     */
    private static final long FLUSH_TIMEOUT_MS = 5000L;

    /**
     * 服务端关停：把整份内存索引丢掉。**只清内存，不碰磁盘**。
     *
     * <p>为什么要有这一步：这些字段全是 {@code static}，而 mod 类只加载一次——单人游戏退出存档、
     * 再进另一个存档（或换一个专用服配置重启）时，进程不换、类不换，`loaded` 还是 true，
     * 于是**新世界直接沿用上一个世界的列表**：版本号从上一个世界接着涨、`music/` 与 `store/`
     * 指向上一个存档的目录、投放在旧目录里的文件被当成"这个世界也有"。症状是"进存档后列表里
     * 有一堆听不了的歌"，而日志里连一行 `catalog dir=` 都没有（因为它没重新加载）。
     *
     * <p>落盘这一步在 4.2.6 变了语义：写盘在后台线程上，"内存改过了"不再等于"盘上已经有了"。
     * 所以关停时要 {@link WriteQueue#flushAndWait(long)} 等最后一次落完——等不到（超时）只记一行，
     * 该关还是关：文件还在 {@code music/}，下次启动会重扫，只是版本号会回退。{@code dirty} 只是
     * "要不要广播"的标记，关停时没有客户端可广播。
     *
     * <p>`loaded=false` 是这里唯一真正重要的一行：下一次 `ensureLoaded` 会重新读 index.ndjson、
     * 重扫投放口、重算待哈希队列。
     */
    public static synchronized void reset() {
        boolean was = loaded;
        // 停服/换存档前把攒着的写盘交出去，并**等它落完**：扫描路径的登记只在这一点上落盘，
        // 直接清表等于把这一轮扫出来的条目全丢了（文件还在，下次启动会重扫，但版本号会退）
        flushDeferred();
        WriteQueue.flushAndWait(FLUSH_TIMEOUT_MS);
        CATALOG.clear();
        IDS.clear();
        MTIME.clear();
        OWNERS.clear();
        PENDING.clear();
        // 后台可能正读着一份文件：代次加一，它回来的结果会被 drainHashed 丢掉，
        // 不会登记进下一个世界的索引里
        hashEpoch++;
        hashInFlight = false;
        hashInFlightName = null;
        synchronized (HASH_LOCK) {
            HASHED.clear();
        }
        deleted = new DeletedTracks();
        deletedRevision = 0;
        history = new History();
        version = 0;
        lastFingerprint = Long.MIN_VALUE;
        loaded = false;
        dirty = false;
        scanCount = 0;
        lastSkippedLog = null;
        lastStrayLog = null;
        indexSaveDeferred = false;
        historySaveDeferred = false;
        deletedSaveDeferred = false;
        // 脏集合必须清：不清的话，下一个世界第一次 flush 会把"上一个世界改过的 id"
        // 当成"这个世界改过的"编成 put 行，追加到新存档的 ndjson 里——凭空多出条目
        DIRTY_INDEX.clear();
        DIRTY_DELETED.clear();
        HISTORY_PENDING.clear();
        historyOverflow = false;
        persistedVersion = 0;
        if (was) {
            Log.info("catalog reset (server stopping)");
        }
    }

    /**
     * 把攒下的变更交给 {@link WriteQueue}（{@link CatalogTicker} 每 2 秒调一次）。
     *
     * <p><b>这里只编码增量行，不写盘</b>：一次上传/扫描改几条就编几条（几十到几百字节），
     * 与库的总规模无关——这是 4.2.7 改追加写最直接的收益。序列化与写盘仍在
     * {@code explainstone-writer} 上，落盘时刻由 {@code WriteSchedule} 定（静默 1 秒 / 最迟 2 秒）。
     *
     * <p><b>什么时候转成压缩</b>，三条路：
     * <ol>
     *   <li>这一轮脏的 id 超过全表一半（或超过 {@link #MAX_DELTA_ROWS}）：编 500 行 put 不比
     *       写一份全量省，而且留下更多历史行等下一轮压缩来吃；</li>
     *   <li>历史待追加事件攒到 {@link #MAX_HISTORY_PENDING}：压缩天然包含它们；</li>
     *   <li>文件已经长了（{@link WriteQueue#shouldCompact}）——**即使这一轮没有新变更也要压**：
     *       追加写会让文件无限长，只有压缩能把它收回去。</li>
     * </ol>
     *
     * <p>两次写盘之间没有跨文件事务：三份文件各写各的，先写哪个都不影响正确性
     * （最坏是崩溃时索引多一条、账本少一条；前者下一轮扫描会自愈，后者只影响"要不要提示删过"）。
     */
    public static synchronized void flushDeferred() {
        if (!loaded) {
            // 还没读过盘：此时的 CATALOG 是空的，写出去等于把 index.ndjson 清空
            return;
        }
        boolean indexCompacted = false;
        if (indexSaveDeferred) {
            indexSaveDeferred = false;
            indexCompacted = putIndex(false);
        }
        boolean deletedCompacted = false;
        if (deletedSaveDeferred) {
            deletedSaveDeferred = false;
            deletedCompacted = putDeleted(false);
        }
        boolean historyCompacted = false;
        if (historySaveDeferred) {
            historySaveDeferred = false;
            historyCompacted = putHistory(false);
        }
        // 没有新变更、但文件已经被追加得够长了：这时也要压一次，否则它只会越来越长
        if (!indexCompacted && WriteQueue.shouldCompact(WriteQueue.Kind.INDEX)) {
            compactIndex(false);
        }
        if (!deletedCompacted && WriteQueue.shouldCompact(WriteQueue.Kind.DELETED)) {
            compactDeleted(false);
        }
        if (!historyCompacted && WriteQueue.shouldCompact(WriteQueue.Kind.HISTORY)) {
            compactHistory(false);
        }
    }

    /** 扫描路径的索引写盘：先攒着，由 {@link #flushDeferred()} 合并提交。 */
    private static void saveIndexDeferred() {
        indexSaveDeferred = true;
    }

    /** 扫描路径的历史写盘：同上。 */
    private static void saveHistoryDeferred() {
        historySaveDeferred = true;
    }

    /**
     * 立即提交索引（玩家显式动作：上传、下架、时长修正）。
     *
     * <p>"立即"= 不等静默，**不是**在主线程上写：写盘永远在 {@code explainstone-writer} 上。
     * 顺手取消掉攒着的那次，免得稍后再写一遍同样的内容。
     */
    private static void saveIndexNow() {
        indexSaveDeferred = false;
        putIndex(true);
    }

    /** 立即提交历史（玩家显式动作）。 */
    private static void saveHistoryNow() {
        historySaveDeferred = false;
        putHistory(true);
    }

    /** 立即提交账本。 */
    private static void saveDeletedNow() {
        deletedSaveDeferred = false;
        putDeleted(true);
    }

    // ------------------------------------------------------------------ 打标

    /** 曲目变过了（新增 / 改名 / 补时长 / 换内容 / 被摘掉）。 */
    private static void markIndex(TrackId id) {
        if (id != null) {
            DIRTY_INDEX.add(id.hex());
        }
    }

    /** 账本变过了（记了一条 `deleted` 或抹掉一条）。 */
    private static void markDeleted(TrackId id) {
        if (id != null) {
            DIRTY_DELETED.add(id.hex());
        }
    }

    /**
     * 记一条内容历史 + 排进"待追加"。
     *
     * <p>**所有历史写入都必须走这里**（U12 硬限制 1）：直接调 {@code history.record} 的话，
     * 事件只进了内存，落盘时不会被编进行里——重启后时间线就少一段，而且完全静默。
     */
    private static void recordHistory(TrackId id, History.Kind kind, String name, String who) {
        if (id == null || kind == null) {
            return;
        }
        long now = System.currentTimeMillis();
        history.record(id, kind, name, who, now);
        if (HISTORY_PENDING.size() >= MAX_HISTORY_PENDING) {
            // 攒太久了（正常每 2 秒就 flush）：改成整份压缩，压缩天然包含这些事件。
            // 清空队列是为了不让内存无限涨——它们已经在 history 里了
            historyOverflow = true;
            HISTORY_PENDING.clear();
            return;
        }
        HISTORY_PENDING.add(new HistoryIndex.Pending(id, new History.Event(now, kind, name, who)));
    }

    // ------------------------------------------------------------------ 落盘内容

    /**
     * 提交索引的变更（只编变过的那几条）。
     *
     * @return 这一轮走的是压缩（而不是追加）
     */
    private static boolean putIndex(boolean urgent) {
        if (!loaded || DIRTY_INDEX.isEmpty()) {
            return false;
        }
        // 脏的超过全表一半（或一次改太多）：整份重写更省，也顺手把历史行清掉
        if (DIRTY_INDEX.size() > MAX_DELTA_ROWS || DIRTY_INDEX.size() * 2 >= CATALOG.size()) {
            compactIndex(urgent);
            return true;
        }
        boolean versionLine = version != persistedVersion;
        byte[] lines = CatalogIndex.delta(CATALOG, version, versionLine, MTIME, OWNERS, DIRTY_INDEX);
        // 提交即算"交出去了"：字节已经进了 WriteQueue 的累积器，写失败也会留在那里等下一次
        DIRTY_INDEX.clear();
        persistedVersion = version;
        WriteQueue.append(WriteQueue.Kind.INDEX, lines, urgent);
        return false;
    }

    private static boolean putDeleted(boolean urgent) {
        if (!loaded || DIRTY_DELETED.isEmpty()) {
            return false;
        }
        // 账本上限 512 条：脏的超过当前条数的一半就整份重写，比一堆 add/del 行更省
        if (DIRTY_DELETED.size() * 2 >= deleted.size()) {
            compactDeleted(urgent);
            return true;
        }
        byte[] lines = DeletedIndex.delta(deleted, DIRTY_DELETED);
        DIRTY_DELETED.clear();
        WriteQueue.append(WriteQueue.Kind.DELETED, lines, urgent);
        return false;
    }

    private static boolean putHistory(boolean urgent) {
        if (!loaded) {
            return false;
        }
        if (historyOverflow) {
            compactHistory(urgent);
            return true;
        }
        if (HISTORY_PENDING.isEmpty()) {
            return false;
        }
        byte[] lines = HistoryIndex.delta(history, HISTORY_PENDING);
        HISTORY_PENDING.clear();
        WriteQueue.append(WriteQueue.Kind.HISTORY, lines, urgent);
        return false;
    }

    // ------------------------------------------------------------------ 压缩

    /** 索引整份重写：把同一 id 的历史记录并成一条，并把 {@code v} 行更新到当前版本。 */
    private static void compactIndex(boolean urgent) {
        DIRTY_INDEX.clear();
        persistedVersion = version;
        WriteQueue.compact(WriteQueue.Kind.INDEX,
            CatalogIndex.compacted(CATALOG, version, MTIME, OWNERS), urgent);
    }

    private static void compactDeleted(boolean urgent) {
        DIRTY_DELETED.clear();
        WriteQueue.compact(WriteQueue.Kind.DELETED, DeletedIndex.compacted(deleted), urgent);
    }

    private static void compactHistory(boolean urgent) {
        HISTORY_PENDING.clear();
        historyOverflow = false;
        WriteQueue.compact(WriteQueue.Kind.HISTORY, HistoryIndex.compacted(history), urgent);
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 拷贝实体的中间文件后缀：`<id>.ogg.copy`。
     *
     * <p>不以 `.ogg` 结尾，所以目录扫描看不见它；崩溃残留由 {@link UploadStore#discardPartials()}
     * 在下次加载目录时清掉。放在这里是因为**写入方**是这个类，清理由 UploadStore 借用。
     */
    static final String COPY_SUFFIX = EntityAudit.COPY_SUFFIX;

    /**
     * 复制一份实体到 {@code store/}。
     *
     * <p><b>先写 `.copy` 再原子改名</b>：这个文件是"下载这份音频的唯一来源"，一旦半截留在
     * {@code store/<id>.ogg}，下一次扫描看到"目标已存在且长度 > 0"就不会再复制，坏文件从此
     * 变成登记在 `index.ndjson` 里的正式曲目——所有客户端算出来的 SHA-1 永远对不上，只能人工删。
     *
     * <p>{@code ATOMIC_MOVE} 在同卷上是改名，不会出现"目标存在但内容不全"的窗口；文件系统不支持
     * （跨卷、部分网络盘）时退回 {@code REPLACE_EXISTING}。临时文件在异常路径上删掉。
     */
    private static void copy(File source, File target) throws IOException {
        // 后台哈希线程与主线程都可能走到这里（同一个 id 的实体只会有一份，但两条线会来抢）。
        // 只锁复制这一步：后台复制 32MB 期间，主线程该跑的 tick 照跑
        synchronized (COPY_LOCK) {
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
}
