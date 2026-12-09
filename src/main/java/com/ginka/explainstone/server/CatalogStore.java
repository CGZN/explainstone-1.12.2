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
import java.util.Arrays;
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
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.EntityAudit;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.logic.TrackNames;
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
 * 全服跟着一卡一卡。现在这两个动作都在 {@link #HASHER} 的后台线程上做，主线程只负责
 * 「取下一个名字」与「把算好的结果登记进内存」，登记前后的状态修改仍然只发生在主线程。
 * 积压时最多 **{@link #MAX_IN_FLIGHT} 路并行**（只剩一首时仍是一路），线程池大小就是它；
 * 登记**按投出顺序**进行，所以两路并行不会把后算完的插到前面去——一批导入的先后仍与目录列举顺序一致。
 *
 * <p><b>版本号与指纹不是一回事</b>（决策 AD）：指纹只用来判断"目录变没变"；
 * 对外的 {@link #version()} 是每次登记/改名 +1 的整数——协议要用 `>` 比较，日志要能看出"第几次变更"。
 *
 * <p>线程：对外方法全部在主线程（ServerTick / 登录事件 / 包处理）调用，并且 `synchronized`；
 * 只有 {@link HashTask} 跑在后台线程，它不碰任何静态状态，结果经 {@link #HASHED} 队列交回。
 * 复制实体（{@link #copy}）可能同时来自后台与主线程，用 {@link #COPY_LOCK} 互斥。
 */
public final class CatalogStore {

    /** 外部可见的版本号：单调递增；0 = 还没加载/扫描过。 */
    private static int version;

    /**
     * 这个世界**最后一次有效读到的版本**：`ensureLoaded` 每次清表重读前把它记下来。
     *
     * <p>只有一个用途——{@code adopt} 重建索引时用"它 + 1"收尾，保证新版本严格大于客户端
     * 在闸之前拿到的任何一份目录。否则"认领 N 首 → 版本 N、客户端也是 N"会让客户端收到
     * UNCHANGED，守着旧目录永远不换。
     */
    private static int versionBeforeReset;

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
     * 实体审计的间隔（次重扫）。专用服 5 × 2 秒 = 10 秒、单人 5 × 1 秒 = 5 秒：`store/` 里少了一份，
     * 一两轮扫描内就下架，又不至于每 tick 都去遍历目录。判"在不在"只看一次 `list()` 的名字集合，不逐条 stat。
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
     * 同时在飞的哈希任务上限。
     *
     * <p>2 的理由：一整批导入时，每个任务都是"读一遍源文件 + 写一份实体"，两路刚好把 CPU 与
     * 磁盘都喂住；再多就会把机械盘 / 网络盘的寻道打散，整批反而更慢。只剩一首时投出去的仍是一路
     * （见 {@link #pumpHashQueue}），所以单曲的路径与串行时完全一样。
     */
    private static final int MAX_IN_FLIGHT = 2;
    /**
     * 后台哈希线程池：大小 = {@link #MAX_IN_FLIGHT}。
     *
     * <p>不是一条线程：那会把整批导入的墙钟时间按"每首一趟整读"线性拉长。线程按需创建、
     * 常驻两条 daemon，空闲时什么都不做。
     */
    private static final ExecutorService HASHER = Executors.newFixedThreadPool(MAX_IN_FLIGHT,
        new ThreadFactory() {
            private int index;

            @Override
            public synchronized Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "explainstone-hash-" + (++index));
                thread.setDaemon(true);
                return thread;
            }
        });
    /** 后台算完、等主线程登记的结果。 {@link #HASH_LOCK} 保护。 */
    private static final Queue<Hashed> HASHED = new ArrayDeque<Hashed>();
    private static final Object HASH_LOCK = new Object();
    /**
     * 已经投出去、还没登记的名字，**按投出顺序**（同时充当限流阀：{@code size()} 就是在途数）。
     *
     * <p>为什么要按顺序记：并行之后结果回来的先后取决于文件大小，若"谁先回来谁先登记"，
     * 一次拖进十首的目录顺序就会随机；而这个顺序会跟着列表提交进方块，进而决定顺序播放的次序。
     * 有它就仍然是"谁先被发现谁在前面"。
     *
     * <p>顺带顶替了原先的单名字字段：名字从 {@link #PENDING} 取出到登记之间，扫描若再看见它，
     * 查这里就能跳过，不会把一份 32MB 的文件读两遍。
     */
    private static final LinkedHashSet<String> SUBMITTED = new LinkedHashSet<String>();
    /**
     * 算完但还不能登记的结果（前面还有更早投出的名字没回来）。键集合始终是 {@link #SUBMITTED}
     * 的子集；登记或丢弃时顺手移除。
     */
    private static final Map<String, Hashed> READY = new HashMap<String, Hashed>();
    /**
     * 哈希任务的代次：{@link #reset()} 时 +1。
     *
     * <p>为什么需要：停服/换存档时后台可能正读着一份文件，它的结果会在下一个世界加载之后才回来。
     * 不做代次检查，那一份结果就会被登记进**新世界**的列表（名字对不上、id 对不上，还会白写一次
     * `index.ndjson`）。
     */
    private static int hashEpoch;
    /**
     * 复制实体的互斥。后台哈希线程会顺手把 {@code store/<id>.ogg} 落实体，主线程的
     * {@link #ensureEntity} 也会——两条线同时复制同一个 id 会抢同一个 {@code .ogg.copy} 临时文件，
     * 谁后改名谁就把对方那份写到一半的内容顶掉。
     */
    private static final Object COPY_LOCK = new Object();
    /**
     * 扫描路径攒下的"要落盘"标记（{@link #flushDeferred()} 一次提交）。
     *
     * <p>攒的是 {@link #DIRTY_INDEX} 里那批**变过的 id**，不是整份快照：一次拖进 50 首，
     * 2 秒后只编 50 行（约 10KB），写成本只与"改了几条"有关，与库的总规模无关
     * （整份快照的写法在 5000 首的服上改一首也要写 1 MB）。
     *
     * <p>上传/下架这类玩家显式动作不等这 2 秒（走 {@code saveIndexNow}），但仍然异步。
     */
    private static boolean indexSaveDeferred;
    private static boolean historySaveDeferred;
    private static boolean deletedSaveDeferred;

    /**
     * 这一轮改过的曲目 id（十六进制）。**"哪条变过"就够了**，不需要描述变了哪个字段——
     * 追加写的是整行 `put`，覆盖即最新。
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
     * 上一次读盘**可信**吗：{@code false} = 三份文件里有一份没读出来，或 index 被截成 0 字节。
     *
     * <p>此时内存里是空表，**任何落盘都是拿"零条"覆盖盘上的真实内容**——index 尤其致命：
     * 上传来的曲目没有 {@code music/} 原件，条目一丢就再也重建不了。所以这一位为 false 时
     * {@link #putIndex} / {@link #putDeleted} / {@link #putHistory} 与三个压缩一律直接返回，
     * 等 {@link #ensureLoaded} 重试成功再恢复（审计 F1 / F2）。
     */
    private static boolean trusted;
    /** 读盘失败后隔多久再试（毫秒）：别每个 tick 都去撞同一个坏文件。 */
    private static final long LOAD_RETRY_MS = 5000L;
    /** 下一次允许尝试读盘的时刻；0 = 随时可以。 */
    private static long nextLoadAttempt;
    /**
     * "写入被禁"那行日志只打一次。
     *
     * <p>闸关着的时候 {@link #ensureLoaded} 每 5 秒重试一次，而每次重试都会让排队的写盘再撞一次
     * 闸——所以这一位**只在读盘成功时复位**（失败时保持已打），否则就成了每 5 秒一行的噪声。
     */
    private static boolean blockedLogged;
    /** "读不出来"那一行也只打一次，理由同上。 */
    private static boolean unreadableLogged;
    /**
     * **索引文件不见了，可 `store/` 里还有实体**。
     *
     * <p>为什么不能当成"全新安装"：`index.ndjson` 不存在是两种完全不同的处境——
     * <ul>
     *   <li>这个服还没用过（`store/` 也是空的）：空表就是事实，接着写没问题；</li>
     *   <li>索引被删 / 丢了（`store/` 里还躺着几十个实体）：空表**不是**事实。当成全新安装会
     *       立刻把 `v` 行写回去，之后每次上传都压在这份空索引上，那些实体从此谁也认不出——
     *       而旧 `index.json` 迁移完成后即删，没有第二份可回滚。</li>
     * </ul>
     * 所以这一位为 true 时走"不可信"（{@link #trusted} = false，禁写、5 秒重试），
     * 由管理员决定：恢复备份，或者用 `/es server adopt` 把实体认领回来（{@link #adoptStore()}）。
     */
    private static boolean indexMissing;
    /** "索引丢了但有实体"那行错误日志只打一次：它不是自愈状态，每 5 秒刷一行只会淹没别的东西。 */
    private static boolean indexMissingLogged;
    /**
     * 客户端要过、但发不出去的实体（0 字节 / 超限），且没有原件可补。
     *
     * <p>由下载路径 {@code AudioStore.resolveById} 记进来，下一轮 {@link #auditEntities()} 摘条目：
     * 不摘的话就是一个死结——索引说这首歌在、实体永远坏、玩家重传又被判"已经有这份内容"，谁也修不了。
     */
    private static final Set<String> SUSPECT = new LinkedHashSet<String>();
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
        return new File(new File(Explainstone.configDir, Explainstone.MODID), Explainstone.STORE_DIR);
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
     * 最近一次扫描 / 审计的分项计数，只给 {@link #rescanNow()} 回话用。
     *
     * <p>为什么不从 {@code EntityAudit.Plan} 直接带到回话里：审计是每 10 秒自动跑的，
     * 手动重扫只是"现在立刻再跑一次"；把两个入口的计数放在同一组字段上，
     * 日志里的 `catalog audit …` 与命令回话就不会出现两套口径。
     */
    private static int lastScanFiles;
    private static int lastAuditMissing;
    private static int lastAuditRestored;
    private static int lastAuditDropped;
    private static int lastAuditDeferred;

    /** 手动重扫的结果。{@code ok=false} = 基线读不出来，什么都没扫。 */
    public static final class RescanResult {
        public final boolean ok;
        /**
         * 拒绝的原因是不是"索引文件不见了、`store/` 里却还有实体"。
         *
         * <p>与"读盘失败"分开报：两者的处置完全不同——前者要管理员做决定
         * （{@code /es server adopt} 或恢复备份），后者只是等 5 秒重试。
         */
        public final boolean indexMissing;
        /** 投放口里被扫描到的 `.ogg` 数（不含被拒收 / 被忽略的）。 */
        public final int files;
        /** 这次新排进哈希队列的（含之前没算完的）。 */
        public final int queued;
        public final int missing;
        public final int restored;
        public final int dropped;
        public final int deferred;

        RescanResult(boolean ok, boolean indexMissing, int files, int queued, int missing,
                     int restored, int dropped, int deferred) {
            this.ok = ok;
            this.indexMissing = indexMissing;
            this.files = files;
            this.queued = queued;
            this.missing = missing;
            this.restored = restored;
            this.dropped = dropped;
            this.deferred = deferred;
        }
    }

    /** 认领的结果（{@code /es server adopt}）。 */
    public static final class AdoptResult {
        /** 真的执行了（可能一首都没认领，比如 `store/` 里只剩中间文件）。 */
        public final boolean ok;
        /** 没执行，而且是"`store/` 读不出名单"（另一个没执行的原因见 {@link #ok}）。 */
        public final boolean unreadable;
        /** 认领进列表的实体数。 */
        public final int adopted;
        /** 判为不合规、删掉的实体数。 */
        public final int dropped;
        /** 账本里"删过"被抹掉的条数（认领回来的内容不该再问"服务端删过"）。 */
        public final int cleared;
        /** 名字取自内容历史的条数（其余是 `<sha1>.ogg`）。 */
        public final int named;

        AdoptResult(boolean ok, boolean unreadable, int adopted, int dropped, int cleared,
                    int named) {
            this.ok = ok;
            this.unreadable = unreadable;
            this.adopted = adopted;
            this.dropped = dropped;
            this.cleared = cleared;
            this.named = named;
        }
    }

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

    /**
     * 客户端要过、但实体发不出去（0 字节 / 超限），而且没有原件可补——这份内容只能摘掉，不能留着。
     *
     * <p>为什么不指望"补一份"：上传来的曲目在 {@code music/} 里没有原件，{@link #ensureEntity}
     * 无从下手；而索引留着它，玩家重传又会被判"已经有这份内容"（{@link #registerUploaded} 的
     * ALREADY_PRESENT），于是谁也修不了。摘掉之后名字释放，玩家再传一次就回来了——账本里会留
     * 一条"删过"，上传前正好问一句。
     *
     * <p>只处理"确认两处都没有"的：原件在（或判断不了）就交给 {@link EntityAudit} 的"补"那条路，
     * 那边有冷却与名额，不会把一条本来能自愈的歌删掉。
     */
    private static int dropSuspectedEntities() {
        if (SUSPECT.isEmpty()) {
            return 0;
        }
        List<String> pending = new ArrayList<String>(SUSPECT);
        SUSPECT.clear();
        int dropped = 0;
        for (String hex : pending) {
            TrackId id = TrackId.parseOrNull(hex);
            if (id == null) {
                continue;
            }
            String name = CATALOG.nameOf(id);
            if (name == null) {
                continue;                       // 条目已经不在列表里了
            }
            File entity = new File(audioDir(), id.hex() + ".ogg");
            long length = entity.isFile() ? entity.length() : -1L;
            if (length > 0L) {
                continue;                       // 已经修好了（补上了 / 重传过了）
            }
            if (new File(audioDir(), entity.getName() + COPY_SUFFIX).isFile()) {
                SUSPECT.add(hex);               // 正在落地：下一轮再看，别跟复制抢同一个 id
                continue;
            }
            Boolean source = SOURCES.has(name);
            if (source == null || source.booleanValue()) {
                continue;                       // 原件在（或判断不了）：交给"补"，不摘
            }
            Log.warn("catalog drop broken entity id=" + id.shortHex()
                + " name=" + name + " bytes=" + Math.max(0L, length));
            if (dropEntity(id, name)) {
                dropped++;
            }
        }
        return dropped;
    }

    /**
     * 下载路径发现"实体发不出去、又没有原件"时登记一下，下一轮审计处理
     * （见 {@link #dropSuspectedEntities()}）。
     */
    public static synchronized void suspectBrokenEntity(TrackId id) {
        if (id != null) {
            SUSPECT.add(id.hex());
        }
    }

    private static void auditEntities() {
        // 计数每轮先清零：这是"这一次看到什么"，不是累计值（rescan 的回话直接读它）
        lastAuditMissing = 0;
        lastAuditRestored = 0;
        lastAuditDropped = 0;
        lastAuditDeferred = 0;
        // 先处理"客户端要过、但发不出去"的那几份（实体 0 字节且没有原件）：它们不会出现在
        // 下面的名字集合判据里（文件名在、所以"看起来在"），只能靠这条单独的通道摘掉
        int suspected = dropSuspectedEntities();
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
        lastAuditMissing = plan.missing();
        lastAuditDeferred = plan.deferred();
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
        lastAuditRestored = restored;
        lastAuditDropped = dropped;
        if (restored > 0 || dropped > 0 || suspected > 0 || plan.deferred() > 0) {
            Log.info("catalog audit missing=" + plan.missing() + " restored=" + restored
                + " dropped=" + dropped + " suspected=" + suspected
                + " deferred=" + plan.deferred() + " version=" + version);
        }
        if (dropped > 0 || suspected > 0) {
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
        if (loaded && trusted) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextLoadAttempt) {
            // 上一轮读失败了，还没到重试的时刻：不重复撞同一个坏文件，也不把空表当成"读好了"
            return;
        }
        nextLoadAttempt = now + LOAD_RETRY_MS;
        loaded = true;
        // **追加写的基线**：这一次读盘看到的三份文件有多大，就是"往后追加之后应该
        // 不少于"的起点。放在这里而不是成功路径的末尾，是因为**闸分支也要记**——索引不见了 /
        // 读不出来时基线必须归零，否则等 `adopt` 重建完、第一条追加就会被"比基线小"挡住。
        // `noteBaseline` 自己会跳过"正有内容在排队"的槽（那时的文件大小不代表写完之后的大小）
        WriteQueue.noteBaseline(WriteQueue.Kind.INDEX);
        WriteQueue.noteBaseline(WriteQueue.Kind.DELETED);
        WriteQueue.noteBaseline(WriteQueue.Kind.HISTORY);
        // **清表前记住这个世界最后一次有效版本**：`adopt` 重建索引时要给出一个
        // 比客户端手上那份更大的版本号——否则"认领 11 首 → 版本 11、客户端也是 11"会让
        // 客户端收到 UNCHANGED，守着旧目录永远不换（闸之前它拿到的就是 11）
        if (version > versionBeforeReset) {
            versionBeforeReset = version;
        }
        // **每次尝试都从零开始**：失败的那一轮里，扫描 / 上传仍然会被调用，它们会往这几张表里
        // 塞东西；不清的话，重试成功时会叠在真实数据上（名字冲突、来源串号）
        CATALOG.clear();
        IDS.clear();
        MTIME.clear();
        OWNERS.clear();
        // 指纹也要作废：失败的那一轮里扫描可能已经跑过、并把指纹更新成了"当前目录"——重试成功后
        // 不清它，那些文件就再也不会被排进哈希队列（内存已清空，目录又"看着没变"）
        lastFingerprint = Long.MIN_VALUE;
        PENDING.clear();
        // 正在算的那几条也一并作废：它们算完之后若还往刚清空的表里登记，就成了"版本归零后
        // 又冒出孤零零一首"的来源。结果到达时 drainHashed 按 epoch 丢弃；
        // SUBMITTED 也一起清掉，否则旧名字会永远堵在队头，新的结果全登记不了
        hashEpoch++;
        SUBMITTED.clear();
        READY.clear();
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
        // 三份里有一份没读出来，就整份不可信：内存里是空表（或只有半份），落盘等于覆盖真实内容
        trusted = result.ok && deletedLoad.ok && historyLoad.ok;
        indexMissing = false;
        if (!result.ok || result.fresh) {
            // 索引这一份没有可用内容：**缺失**（fresh = 可能被删了）或**读不出来**（!ok = 被截成
            // 0 字节 / 读盘失败）。两种都不是"空索引"，而只要 `store/` 里还有实体，就必须当成
            // "索引丢了"处理——当成新装的服接着写，等于立刻把空表落盘，那些实体从此
            // 谁也认不出。旧 `index.json` 迁移完成后即删、没有第二份可回滚，所以这一定是闸
            int entities = countStoreEntities();
            if (entities > 0) {
                trusted = false;
                indexMissing = true;
                if (!indexMissingLogged) {
                    indexMissingLogged = true;
                    Log.error("catalog index lost but store has entities count=" + entities
                        + " fresh=" + result.fresh + " readable=" + result.ok
                        + " -> writes disabled"
                        + " (restore index.ndjson, or claim them with /explainstone adopt)"
                        + " store=" + audioDir().getAbsolutePath());
                }
                return;
            }
        }
        if (!indexMissing) {
            // 退出这个状态（恢复正常读盘 / 认领完成）后，下次再丢能再报一次
            indexMissingLogged = false;
        }
        if (!trusted) {
            // 5 秒重试会把这里反复走一遍：一行就够，别把日志刷成心跳
            if (!unreadableLogged) {
                unreadableLogged = true;
                Log.error("catalog unreadable: writes disabled until it loads"
                    + " index=" + result.ok + " deleted=" + deletedLoad.ok
                    + " history=" + historyLoad.ok + " retryMs=" + LOAD_RETRY_MS
                    + " dir=" + musicDir().getAbsolutePath());
            }
            return;
        }
        // 这一轮读成功了：两条"只打一次"的日志重新上膛，下一次出问题能再各报一行
        blockedLogged = false;
        unreadableLogged = false;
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
        if (result.tailDropped > 0) {
            // 末尾那条半行已经丢掉，但**必须马上压缩**把它从文件里清掉：留着它，下一次追加会在
            // 它前面补一个换行，它就永久留在文件中间——下次启动会被判成"内容缺了一块"而禁写
            // （见 {@link CatalogIndex#replay}）。压缩本身也把丢掉的条目数落进日志
            compactIndex(true);
            Log.warn("catalog index rewritten after dropping half line count="
                + result.tailDropped + " file=" + CatalogIndex.file().getAbsolutePath());
        }
        if (result.codecBackfilled > 0) {
            // 索引里没有 codec 字段，上面已经按文件头补对：回写一次，
            // 免得每次启动都为这些曲目重读一遍页头。**不涨版本号**——内容没变，只是补了元数据
            compactIndex(true);
            Log.info("catalog codec backfill rows=" + result.codecBackfilled);
        }
        // **迁移必须在这里、而且必须是压缩**：读到的是 4.2.6 的整份 JSON，ndjson 里一个字节都没有。
        // 这时候要是走追加，得到的是"只有增量、没有基础数据"的文件，下次启动一读就是空列表。
        //
        // 旧 `.json` **迁移写完就删**。顺序只能是"先写成功、再删"——压缩还在队列里时
        // 旧文件是唯一一份完整数据，先删它就等于把回滚的路也一起断了（写入失败的情形由
        // WriteQueue 的标记兜住：没写成功，标记就一直留着，文件也一直在）。
        if (result.migrated) {
            WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.INDEX);
            compactIndex(true);
            Log.info("catalog migrated to ndjson tracks=" + CATALOG.size()
                + " file=" + CatalogIndex.file().getAbsolutePath()
                + " legacy=" + WriteQueue.legacyFile(WriteQueue.Kind.INDEX).getName()
                + " (legacy is removed once the ndjson write succeeds)");
        } else if (result.ok) {
            // 正常读到 ndjson：目录里若还躺着旧 `.json`，它已经被取代（上一次迁移写完但没来得及删）。
            // **只有 ok 才删**：读失败时旧文件可能就是唯一一份完整数据
            WriteQueue.dropLegacyNow(WriteQueue.Kind.INDEX);
        }
        if (deletedLoad.migrated) {
            WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.DELETED);
            compactDeleted(true);
        } else if (deletedLoad.emptyFile) {
            // 0 字节 = 被清空（日志已在读盘时打过）。就地重写一份带标记的空账本：
            // 不写这一次，下一次启动仍然分不清"没有记录"与"又被清空"
            compactDeleted(true);
        } else if (deletedLoad.ok) {
            WriteQueue.dropLegacyNow(WriteQueue.Kind.DELETED);
        }
        if (historyLoad.migrated) {
            WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.HISTORY);
            compactHistory(true);
        } else if (historyLoad.emptyFile) {
            compactHistory(true);
        } else if (historyLoad.ok) {
            WriteQueue.dropLegacyNow(WriteQueue.Kind.HISTORY);
        }
        // 迁移完成之前的"提交"只可能在内存里（上面三行都是直接压缩），
        // 版本号基线在这里对齐：之后只有真的变了才写 `v` 行
        persistedVersion = version;
        // **残片不在这里删**：`<id>.ogg.part` / `.ogg.copy` 由
        // {@link #sweepOrphans(String)} 挪进 `rejected/`——删掉就再也找不回来了，而它们可能是
        // 一次中断事故里唯一能看的现场。启动与玩家进出各跑一次，见 {@code Explainstone#serverStarting}
        // 与 {@link CatalogTicker}。这里删的话，sweep 永远看不到它们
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
     * 基线可信吗（见 {@link #trusted}）：{@code false} 时所有落盘都被禁，上传也会被拒。
     *
     * <p>顺手跑一次 {@link #ensureLoaded}——它内部有 5 秒退避，调用方每 tick 问一次也不会变成
     * 每 tick 撞一次坏盘。
     */
    public static synchronized boolean isTrusted() {
        ensureLoaded();
        return trusted;
    }

    /** 基线不可信时禁止落盘（并只打一行日志）。三个 put 与三个压缩的入口都要走这一关。 */
    private static boolean writesBlocked() {
        if (trusted) {
            return false;
        }
        if (!blockedLogged) {
            blockedLogged = true;
            Log.error("catalog write blocked: baseline unreadable, nothing is written"
                + " (waiting for the next load attempt)");
        }
        return true;
    }

    /**
     * 扫一次投放口，把"新出现或内容变了"的名字排进哈希队列。
     *
     * <p>这里**不做哈希**——哈希在 {@link #pumpHashQueue} 里按 tick 摊开。
     *
     * @return true = 有新的待处理项
     */
    public static synchronized boolean refreshIfChanged() {
        return scanOnce(true);
    }

    /**
     * 扫描本体。
     *
     * @param periodicAudit 到点要不要顺手做实体审计（自动节拍为 true；手动重扫为 false——
     *                      那边紧接着会自己做一次，避免一次命令跑两轮审计、把"补/摘"算两遍）
     */
    private static boolean scanOnce(boolean periodicAudit) {
        ensureLoaded();
        if (!trusted) {
            // **基线不可信时一次都不扫**。这条路径每 2 秒来一次，而 ensureLoaded 每 5 秒
            // 会把内存表清空重读（它必须从零开始，否则重试成功时旧内容会叠在新数据上）。两者一撞，
            // 就出现"版本从 1 一路涨到 N、5 秒后又归零"的震荡：客户端每 5 秒收到一份空目录，
            // 界面上勾着的曲目全部变成"已不在目录"。
            //
            // 禁写期间登记出来的条目本来就落不了盘（见 writesBlocked），扫了没有任何意义；
            // 恢复可信后 ensureLoaded 会把指纹作废，第一次扫描仍然会把这些文件重新排队。
            return false;
        }
        // **投放口容量与格式治理放在扫描之前**（U3/U4）：格式不在 `limit.json` 的
        // `dropFormats` 里的、超单文件上限的都先挪进 rejected/，超总量的按加入时间挤掉最老的。
        // 放在扫描之后的话，"这一轮看到的目录"已经包含了马上要被挪走的文件，指纹与入队都得重算一遍。
        long singleFileLimit = DropCapacity.singleFileLimit(DropLimit.bytes());
        DropStore.rejectInvalid(singleFileLimit, DropLimit.formats());
        DropStore.enforceLimit();
        CatalogScan.Snapshot snapshot = CatalogScan.scan(musicDir(), singleFileLimit);
        lastScanFiles = snapshot.entries().size();
        // **先记"被忽略的文件"，再判指纹**：不合格的文件不进指纹，若放在 early return 之后，
        // 往目录里丢一个 .mp3 会完全静默（"补歌不生效"最常见的一类）。
        logSkipped(snapshot.skipped());
        warnStrayFiles();
        // 实体审计也要能周期性跑：管理员在服务端运行中删掉 store/ 里的文件时，
        // 只靠启动那次审计就得等到重启才摘掉死条目。
        if (++scanCount % AUDIT_EVERY_SCANS == 0 && periodicAudit) {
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
            if (PENDING.contains(entry.name) || SUBMITTED.contains(entry.name)) {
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

    /**
     * 管理员要的"现在立刻重扫一遍"（{@code /es server rescan}；OP 与控制台可用）。
     *
     * <p>与每 2 秒的自动扫描是**同一条路**，只是把"指纹没变就提前返回"这一步跳过：
     * 扫描、投放口治理、拒收区上限、实体审计全部照旧跑一遍，因此不会出现"手动重扫和平时扫出
     * 两种结果"这种第二套口径。之后新增 / 变过的文件照常排队，哈希仍按 tick 摊开（不在这里
     * 抢主线程），所以命令回话先给"排队多少首"，几秒后列表才补齐。
     *
     * <p><b>它不重新哈希"大小与 mtime 都没变"的文件</b>：判据就是 {@link #isUnchanged}，
     * 与自动扫描完全一致。要强制换掉一份同大小、同时间戳的内容，先 touch 一下那个文件。
     *
     * <p>`store/` 不是发现源（决策 AF）：这里做的是实体审计——看索引里的条目还在不在、
     * 该补的补、两处都没有的摘掉。往 `store/` 里直接丢文件仍然不会被登记。
     */
    public static synchronized RescanResult rescanNow() {
        ensureLoaded();
        if (!trusted) {
            // 基线读不出来时"重扫"是危险的：内存里是空表，扫完再落盘就把真实索引盖掉了。
            // 索引文件丢了（indexMissing）与读盘失败分开报：前者要管理员拍板，后者等 5 秒重试
            return new RescanResult(false, indexMissing, 0, 0, 0, 0, 0, 0);
        }
        // 指纹作废：否则目录没变时 refreshIfChanged 会在"指纹相同"那里直接返回，
        // 而"目录没变"正是自动扫描早就知道的事——手动命令的意义是**现在再确认一次**
        lastFingerprint = Long.MIN_VALUE;
        scanOnce(false);
        // 审计不必等 10 秒那一拍：命令的语义就是"store/ 也现在看"
        auditEntities();
        Log.info("catalog rescan files=" + lastScanFiles + " queued=" + PENDING.size()
            + " missing=" + lastAuditMissing + " restored=" + lastAuditRestored
            + " dropped=" + lastAuditDropped + " deferred=" + lastAuditDeferred);
        return new RescanResult(true, false, lastScanFiles, PENDING.size(), lastAuditMissing,
            lastAuditRestored, lastAuditDropped, lastAuditDeferred);
    }

    /**
     * 一次 `store/` 孤儿清扫的结果。
     */
    public static final class OrphanSweep {
        /** 挪进 `rejected/` 的文件数。 */
        public final int moved;
        /** 留在 `store/` 里的文件数（索引引用的实体、正在写的半成品、索引不可信时的全部实体）。 */
        public final int kept;
        /** 想挪但挪不走的（被占用 / 权限）；这些下一轮还会再试。 */
        public final int failed;

        OrphanSweep(int moved, int kept, int failed) {
            this.moved = moved;
            this.kept = kept;
            this.failed = failed;
        }
    }

    /**
     * 把 `store/` 里**没有任何条目引用**的文件挪进 `rejected/`。
     *
     * <p>为什么要有：`store/` 是内部存储，但它是普通目录——上传中断、复制中断、改过名字、
     * 索引被手工编辑过，都会在这里留下"没人认领"的字节。它们既不会被列表发出去、也不会被扫描看到，
     * 只是静静占盘，而下次 `adopt` 还要拿它们逐个判合规。
     *
     * <p>**什么时候跑**：服务端启动、玩家登录、玩家登出（{@code Explainstone#serverStarting} 与
     * {@link CatalogTicker}）。这三个时刻没有正在进行的列表变更，挪文件不会和扫描 / 上传交错。
     *
     * <p>**什么算孤儿**：
     * <ul>
     *   <li>名字像实体（`<sha1>.ogg`）但索引里没有这个 id；</li>
     *   <li>半成品（`.ogg.copy` / `.ogg.part` / `.ogg.rename`）——崩溃 / 中断的残留，下一次复制或
     *       上传会重新生成；</li>
     *   <li>其他任何普通文件（`store/` 里不该有，扫描也永远看不到它们）。</li>
     * </ul>
     * 子目录与特殊文件一概不动。
     *
     * <p>**两条保护，缺一不可**：
     * <ol>
     *   <li>mtime 在 {@link DropStore#isSettling} 窗口内的不碰：那是正在写的上传（`.part`）或
     *       复制（`.copy`），挪走就是把一次进行中的写入打断；</li>
     *   <li>索引不可信（`indexMissing` / 读盘失败）时**一个实体都不挪**：那时候"索引里没有"
     *       不等于"没人要"，挪走等于把整个 `store/` 搬进拒收区。残片与怪名字与索引无关，
     *       照常清——它们在任何状态下都不是数据。</li>
     * </ol>
     *
     * <p>挪进 `rejected/` 而不是删：这些字节可能是唯一一份真身，管理员还能自己看一眼；
     * 拒收区本来就有上限（{@link DropCapacity#planReject}）与清空入口（{@code /es clear}）。
     *
     * @param trigger 日志里的来源（`startup` / `login` / `logout`），用来分辨是谁触发的
     */
    public static synchronized OrphanSweep sweepOrphans(String trigger) {
        ensureLoaded();
        File store = audioDir();
        File[] files = store.isDirectory() ? store.listFiles() : null;
        if (files == null) {
            return new OrphanSweep(0, 0, 0);
        }
        // 索引不可信时不能下"没人引用"的结论（见方法注释第二条）
        boolean judgeEntities = trusted && !indexMissing;
        int moved = 0;
        int kept = 0;
        int failed = 0;
        for (File file : files) {
            if (file == null || !file.isFile()) {
                // 子目录 / 特殊文件：留着让人自己看，不替管理员决定
                kept++;
                continue;
            }
            String name = file.getName();
            TrackId id = AdoptRules.idOf(name);
            if (id != null && (!judgeEntities || CATALOG.entry(id) != null)) {
                // 索引引用的实体，或索引不可信状态下的一切实体
                kept++;
                continue;
            }
            if (DropStore.isSettling(file)) {
                // 正在被写（`.copy` 的复制 / `.part` 的上传）：这一轮不碰，下一轮再看
                kept++;
                continue;
            }
            if (DropStore.moveToReject(file, "store-orphan")) {
                moved++;
            } else {
                failed++;
            }
        }
        if (moved > 0) {
            // 一次可能挪进几十 MB，当场收口，别等 5 分钟那一拍
            DropStore.enforceRejectLimit();
        }
        if (moved > 0 || failed > 0) {
            // 字段名 ASCII：中文控制台 grep 不到（附录 C.34）
            Log.info("catalog sweep trigger=" + trigger + " moved=" + moved + " kept=" + kept
                + " failed=" + failed + " entities=" + judgeEntities
                + " store=" + store.getAbsolutePath());
        } else {
            Log.debug("catalog sweep trigger=" + trigger + " moved=0 kept=" + kept);
        }
        return new OrphanSweep(moved, kept, failed);
    }

    /**
     * 索引文件丢了没有：{@code true} = 闸已经触发，`store/` 里还有实体等着被认领。
     *
     * <p>给 {@code /es server adopt} 判"适用条件"，也让命令层能把"索引丢了"与"读盘失败"
     * 分开回话——两种处境下管理员的下一步完全不同。
     */
    public static synchronized boolean indexMissing() {
        return indexMissing;
    }

    /**
     * **认领 `store/` 里的实体**（{@code /es server adopt}；OP 与控制台可用）。
     *
     * <p>只在一个状态下可用：索引这一份**没有可用内容**（文件不见了，或被截成 0 字节 / 读不出来），
     * 而 `store/` 里还留着实体（{@link #indexMissing}）。正常状态下这条命令没有意义——列表本来就有
     * 条目，再"认领"一遍只会被 {@link TrackCatalog#add} 判成 ALREADY_PRESENT。
     *
     * <p>做三件事：
     * <ol>
     *   <li>**判合规**（{@link AdoptRules}）：名字必须是 `<sha1>.ogg`、体积大于 0、页头认得出
     *       Vorbis / Opus。不合规的直接删——`store/` 是内容寻址目录，那些字节本来就不可能被
     *       发送路径认出来，留着只占盘。中间文件（`.ogg.copy` / `.ogg.part`）不动。</li>
     *   <li>**强制认领**留下的：不看配额、不看来源，名字优先取内容历史里该 id 最后一次的名字
     *       （`history.ndjson` 里就有），没有就退回 `<sha1>.ogg`。</li>
     *   <li>**记账**：历史里记一条 {@link History.Kind#ADOPTED}，来源写 {@code unknown}——
     *       这条时间线要说的正是"这份内容的来源已经无从查起"；账本里若记着"删过"，一并抹掉
     *       （列表里有它、又提示"服务端删过"，玩家每次提交都会被多问一句）。</li>
     * </ol>
     *
     * <p>做完建立基线（{@link #trusted} = true）并整份压缩落盘：此刻盘上还没有索引，追加没有意义。
     * 顺序是"先改内存、再写盘"——写盘失败时内存里仍是这份认领结果，下一次 flush 会再试。
     */
    public static synchronized AdoptResult adoptStore() {
        ensureLoaded();
        if (!indexMissing) {
            return new AdoptResult(false, false, 0, 0, 0, 0);
        }
        File store = audioDir();
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            // 目录不在 / 读不出名单：**什么都不动**。认领一半再放弃，比不认领更难收拾
            Log.error("catalog adopt cannot list dir=" + store.getAbsolutePath());
            return new AdoptResult(false, true, 0, 0, 0, 0);
        }
        // 名字有冲突时的先后顺序不能由目录顺序决定：同一个 `store/` 每次读出来的顺序可能不同，
        // 认领结果就会跟着变。按文件名排，至少是同一条命令永远给同一个结果
        Arrays.sort(names);
        int adopted = 0;
        int dropped = 0;
        int cleared = 0;
        int named = 0;
        for (String fileName : names) {
            File file = new File(store, fileName);
            TrackId id = AdoptRules.idOf(fileName);
            long bytes = file.isFile() ? file.length() : -1L;
            Codec codec = bytes > 0L ? OggCodec.detect(file) : Codec.UNKNOWN;
            AdoptRules.Verdict verdict = AdoptRules.check(fileName, bytes, codec);
            if (verdict == AdoptRules.Verdict.SKIP_TEMP) {
                continue;
            }
            if (verdict != AdoptRules.Verdict.CLAIM || id == null) {
                if (deleteAdopted(file, verdict)) {
                    dropped++;
                }
                continue;
            }
            // **认领之前先把文件名规范成 `<小写 id>.ogg`**。`AdoptRules.idOf` 大小写
            // 不敏感（Windows 上十六进制段可能被改成大写），而发送路径一律按 `store/<小写>.ogg`
            // 拼（{@link AudioStore#resolveById}）：在**大小写敏感**的文件系统上，认领了
            // `ABC….OGG` 之后那次查找永远落空——条目在列表里、每次下载都失败。
            // 改不成就跳过：文件本身是合规的，改名失败不等于该删
            File canonical = canonicalEntity(store, file, id);
            if (canonical == null) {
                continue;
            }
            file = canonical;
            String preferred = historyNameOf(id);
            String name = adoptedName(id, preferred);
            if (name == null) {
                // 连 `<sha1>.ogg` 都腾不出来（名字被别的条目占着）：留着文件、下次再说。
                // 这种情况只可能出现在"索引丢了、但内存里已经扫进了一份投放口"的混合状态
                Log.warn("catalog adopt skip name taken id=" + id.shortHex());
                continue;
            }
            TrackEntry entry = new TrackEntry(id, name, bytes, durationOf(id), codec);
            if (CATALOG.add(entry) != TrackCatalog.AddResult.ADDED) {
                Log.warn("catalog adopt skip add refused id=" + id.shortHex()
                    + " name=" + name);
                continue;
            }
            adopted++;
            if (preferred != null && preferred.equals(name)) {
                named++;
            }
            IDS.put(name, id);
            MTIME.put(name, Long.valueOf(file.lastModified()));
            // 来源不明：既不写玩家名也不写 UUID（配额统计按 UUID 过滤，空 UUID 不匹配任何人）
            OWNERS.put(id, TrackOwner.untracked());
            markIndex(id);
            version++;
            recordHistory(id, History.Kind.ADOPTED, name, "unknown");
            if (deleted.forget(id)) {
                // 账本里记着"删过"：现在它在列表里，那条提示必须跟着消失（与重新登记同一口径）
                markDeleted(id);
                deletedSaveDeferred = true;
                bumpDeletedVersion();
                cleared++;
            }
        }
        // 盘上那份索引要么不在、要么读不出来：**先把它挪到一边再写**。读不出来的文件可能是
        // 被截断（没什么可惜的），也可能只是"偶发读失败、里面还有东西"——认领要整份覆盖它，
        // 覆盖掉就没法再拿回来看了。改名几乎不花钱，留个证据给管理员
        File current = CatalogIndex.file();
        if (current.isFile()) {
            File backup = new File(current.getParentFile(), current.getName() + ".rejected");
            if (backup.isFile() && !backup.delete()) {
                Log.warn("catalog adopt cannot replace old backup file=" + backup.getName());
            }
            if (current.renameTo(backup)) {
                Log.info("catalog adopt kept old index file=" + backup.getName()
                    + " bytes=" + backup.length());
            } else {
                Log.warn("catalog adopt cannot move old index aside file=" + current.getName());
            }
        }
        // 基线建立：从此读写都算"有凭据"了（这个状态本来就是因为没有索引才进来的）
        indexMissing = false;
        indexMissingLogged = false;
        trusted = true;
        loaded = true;
        nextLoadAttempt = 0L;
        blockedLogged = false;
        // **版本要保证"比客户端手上那份大"**：认领把版本从 0 一路数上来（每首 +1），
        // 但它可能正好等于客户端在闸之前拿到的旧值（11 首 → 11，客户端也是 11）——
        // 那样 sendCatalog 会回 UNCHANGED，客户端守着旧目录永不更新。用"闸前版本 + 1"
        // 收尾：客户端持有的版本不可能超过它，于是必然换来一次全量
        version = Math.max(version, versionBeforeReset) + 1;
        dirty = adopted > 0 || cleared > 0;
        // 盘上还没有索引：只能整份写（追加出来的会是一份"只有增量"的文件，重启就空）
        compactIndex(true);
        if (cleared > 0) {
            saveDeletedNow();
        }
        saveHistoryNow();
        Log.info("catalog adopt claimed=" + adopted + " dropped=" + dropped
            + " cleared=" + cleared + " named=" + named + " version=" + version
            + " tracks=" + CATALOG.size() + " dir=" + store.getAbsolutePath());
        return new AdoptResult(true, false, adopted, dropped, cleared, named);
    }

    /** 认领时给一条实体取名字：优先历史里最后一次的名字，冲突就退回 `<sha1>.ogg`。 */
    private static String adoptedName(TrackId id, String preferred) {
        String fallback = id.hex() + ".ogg";
        if (preferred != null) {
            String safe = TrackNames.sanitize(preferred);
            if (safe != null && !takenByOther(safe, id)) {
                return safe;
            }
        }
        return takenByOther(fallback, id) ? null : fallback;
    }

    private static boolean takenByOther(String name, TrackId id) {
        TrackId owner = CATALOG.resolveName(name);
        return owner != null && !owner.equals(id);
    }

    /**
     * 一次「把 `cache/` 收进曲库」的结果（{@code /es adoptcache}）。
     */
    public static final class CacheAdoptResult {
        /** {@code false} = 索引不可信，一个文件都没动（见 {@link #indexMissing}）。 */
        public final boolean ok;
        public final boolean indexMissing;
        /** `cache/` 里名字像实体的文件数（子目录与杂物不算）。 */
        public final int scanned;
        /** 真正进了列表的份数。 */
        public final int adopted;
        /** 曲库本来就有这个 id，跳过的份数。 */
        public final int already;
        /** 名字 / 体积 / 页头不合规，留在原地没动的份数。 */
        public final int skipped;
        /** 登记失败的份数（复制出错、名字腾不出来）。 */
        public final int failed;
        /** 收完之后从 `cache/` 删掉的份数（真的"搬"过去了）。 */
        public final int moved;
        /** 其中没有名字、只能挂 `<sha1>.ogg` 的份数。 */
        public final int hashNamed;

        CacheAdoptResult(boolean ok, boolean indexMissing, int scanned, int adopted,
                         int already, int skipped, int failed, int moved, int hashNamed) {
            this.ok = ok;
            this.indexMissing = indexMissing;
            this.scanned = scanned;
            this.adopted = adopted;
            this.already = already;
            this.skipped = skipped;
            this.failed = failed;
            this.moved = moved;
            this.hashNamed = hashNamed;
        }
    }

    /**
     * **把本机 `cache/` 里"曲库没有"的内容收进 `store/`**（{@code /es adoptcache}）。
     *
     * <p>为什么需要：多人下载落的是 {@code cache/<sha1>.ogg}，那是**别人那个服**在这台机器上的副本，
     * 只服务于"那个服"，不参与本地列表。玩久了会攒下一批本地曲库没有的内容——换服、清缓存、
     * 或者只想离线听，它们就跟着没了。收进 `store/` 之后它们才成为"我的曲目"：进列表、能播、
     * 重启与清扫都不会动它们。
     *
     * <p>做法是「登记 + 搬字节」，顺序不能反：
     * <ol>
     *   <li>按 id 判曲库有没有（{@link TrackCatalog#entry}）：已经有就跳过，**不改目录、不涨版本**；</li>
     *   <li>名字优先取内容历史里最后一次用过的那个（{@link #historyNameOf}），没有就退回
     *       `<sha1>.ogg`——与 {@code /es server adopt} 同一条规则（{@link #adoptedName}）。
     *       从别的服取回来的内容，本地历史里通常没有名字，所以大多数条目会是哈希名；</li>
     *   <li>登记走 {@link #register}：它顺手把实体复制进 `store/`（已存在就跳过），并写索引、
     *       涨版本、标脏——于是 `store/` 里这份**立刻有了索引条目**，不会被
     *       {@link #sweepOrphans} 当孤儿清走（这是这步必须先登记的原因）；</li>
     *   <li>复制成功、且 `store/` 那份字节数对得上，才删 `cache/` 那份（"移动"）。删不掉就留着：
     *       两份内容相同，多占的是缓存，不是数据。</li>
     * </ol>
     *
     * <p>**只收合规的量**（名字 `<sha1>.ogg`、非 0 字节、页头认得出 Vorbis / Opus，
     * 判据就是 {@link AdoptRules#check}）：不合规的留在 `cache/` 原地——那不是我们的目录，
     * 替玩家决定"这份没用了"是越界。
     *
     * <p>**索引不可信时一个都不收**：与 {@link #rescanNow()} / {@link #sweepOrphans} 同一条底线，
     * 那时"曲库有没有"这个问题没有答案。
     */
    public static synchronized CacheAdoptResult adoptCache() {
        ensureLoaded();
        if (!trusted) {
            return new CacheAdoptResult(false, indexMissing, 0, 0, 0, 0, 0, 0, 0);
        }
        File cache = new File(new File(Explainstone.configDir, Explainstone.MODID),
            Explainstone.CACHE_DIR);
        String[] names = cache.isDirectory() ? cache.list() : null;
        if (names == null) {
            // 目录不在 / 读不出名单：与"空缓存"分开报，但动作本身没有可做的
            Log.debug("catalog adoptcache no dir=" + cache.getAbsolutePath());
            return new CacheAdoptResult(true, false, 0, 0, 0, 0, 0, 0, 0);
        }
        // 顺序不能由目录列举决定：同一批内容的登记次序会跟着进列表，进而决定顺序播放的先后
        Arrays.sort(names);
        int scanned = 0;
        int adopted = 0;
        int already = 0;
        int skipped = 0;
        int failed = 0;
        int moved = 0;
        int hashNamed = 0;
        for (String fileName : names) {
            File file = new File(cache, fileName);
            TrackId id = AdoptRules.idOf(fileName);
            if (id == null || !file.isFile()) {
                // 不是内容寻址的名字 / 子目录：不是这条路上该处理的东西，也不删
                skipped++;
                continue;
            }
            scanned++;
            if (CATALOG.entry(id) != null) {
                already++;
                continue;
            }
            long bytes = file.length();
            Codec codec = bytes > 0L ? OggCodec.detect(file) : Codec.UNKNOWN;
            if (AdoptRules.check(fileName, bytes, codec) != AdoptRules.Verdict.CLAIM) {
                skipped++;
                continue;
            }
            String preferred = historyNameOf(id);
            String name = adoptedName(id, preferred);
            if (name == null) {
                // 连 `<sha1>.ogg` 都腾不出来：留着文件，等下一次
                failed++;
                continue;
            }
            if (name.equals(id.hex() + ".ogg")) {
                hashNamed++;
            }
            // 先登记（它会按需把实体复制进 store/ 并写索引），再谈"移动"
            register(name, file, id);
            if (CATALOG.entry(id) == null) {
                failed++;
                continue;
            }
            adopted++;
            recordHistory(id, History.Kind.ADOPTED, name, "cache");
            File entity = new File(audioDir(), id.hex() + ".ogg");
            if (!entity.isFile() || entity.length() != bytes) {
                // 实体没落地 / 落地的字节对不上：**不删缓存**，让这份内容至少还有一份
                Log.warn("catalog adoptcache entity mismatch name=" + name
                    + " id=" + id.shortHex());
                continue;
            }
            if (file.delete()) {
                moved++;
            } else {
                Log.warn("catalog adoptcache delete failed file=" + file.getAbsolutePath());
            }
        }
        if (adopted > 0) {
            saveHistoryDeferred();
        }
        Log.info("catalog adoptcache scanned=" + scanned + " adopted=" + adopted
            + " already=" + already + " skipped=" + skipped + " failed=" + failed
            + " moved=" + moved + " hashNamed=" + hashNamed
            + " version=" + version + " tracks=" + CATALOG.size()
            + " dir=" + cache.getAbsolutePath());
        return new CacheAdoptResult(true, false, scanned, adopted, already, skipped, failed,
            moved, hashNamed);
    }

    /**
     * 把一份实体的文件名规范成 `<小写 id>.ogg`；做不到返回 {@code null}。
     *
     * <p>为什么非得改：{@link AdoptRules#idOf} 大小写不敏感（Windows 的文件名可能被改成大写），
     * 而 {@link AudioStore#resolveById} 一律按 `store/<小写 hex>.ogg` 找。在大小写敏感的卷上，
     * `ABC….OGG` 认领进列表之后**每次下载都找不到实体**——列表里有、点开就失败。
     *
     * <p>改名失败**不删文件**：合规的字节比规范的名字值钱，留着下次启动再试。中间名
     * （{@code *.ogg.rename}）是给 Windows 上"只改大小写"的改名准备的——那里目标"已存在"
     * （其实就是同一个文件），直接换名会被当成覆盖而失败。该后缀在 {@link AdoptRules#isTemp}
     * 里算临时文件，残留不会被当成"该删的怪名字"。
     */
    private static File canonicalEntity(File store, File file, TrackId id) {
        String wanted = id.hex() + ".ogg";
        if (file.getName().equals(wanted)) {
            return file;
        }
        File target = new File(store, wanted);
        if (target.isFile() && !sameEntity(file, target)) {
            // 同一份内容已经有规范名了（大小写敏感的卷上 `abc.ogg` 与 `ABC.OGG` 是两个文件）。
            // 两份都留着、这一份不认领：删哪个都可能删错，而且它们可能真的是两份不同的内容
            Log.warn("catalog adopt skip duplicate entity file=" + file.getName()
                + " canonical=" + wanted);
            return null;
        }
        if (file.renameTo(target)) {
            Log.info("catalog adopt renamed file=" + file.getName() + " -> " + wanted);
            return target;
        }
        File mid = new File(store, wanted + RENAME_SUFFIX);
        if (mid.isFile() && !mid.delete()) {
            Log.warn("catalog adopt rename blocked file=" + file.getName()
                + " by=" + mid.getName());
            return null;
        }
        if (!file.renameTo(mid) || !mid.renameTo(target)) {
            // 中转也失败：**把文件改回原名**，不认领（改名失败不是删文件）
            if (mid.isFile() && !mid.renameTo(file)) {
                Log.error("catalog adopt rename rollback failed file=" + mid.getName()
                    + " -> " + file.getName());
            }
            Log.warn("catalog adopt rename failed file=" + file.getName()
                + " -> " + wanted);
            return null;
        }
        Log.info("catalog adopt renamed file=" + file.getName() + " -> " + wanted);
        return target;
    }

    /** 两个 {@code File} 指向同一个文件吗（光比路径会漏掉大小写不敏感的卷）。 */
    private static boolean sameEntity(File a, File b) {
        try {
            return Files.isSameFile(a.toPath(), b.toPath());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 某份内容在历史里最后用过的名字；没有返回 {@code null}。
     *
     * <p>这里用 {@link History#group} 的深拷贝版本：认领是管理员手动触发的低频动作，
     * 一次几十上百份内容，拷贝量可以忽略（热路径才需要 {@code earlierOf} 那种不吃拷贝的取法）。
     */
    private static String historyNameOf(TrackId id) {
        History.Group group = history.group(id);
        if (group == null) {
            return null;
        }
        String latest = group.latestName();
        return latest == null || latest.isEmpty() ? null : latest;
    }

    /** 删一个判为不合规的 `store/` 文件。**只删普通文件**：目录、正在被占用的都留着并记一行。 */
    private static boolean deleteAdopted(File file, AdoptRules.Verdict verdict) {
        if (file == null || !file.isFile()) {
            return false;
        }
        long bytes = file.length();
        if (file.delete()) {
            Log.info("catalog adopt drop file=" + file.getName() + " bytes=" + bytes
                + " why=" + AdoptRules.reason(verdict));
            return true;
        }
        Log.warn("catalog adopt drop failed file=" + file.getName() + " bytes=" + bytes
            + " why=" + AdoptRules.reason(verdict));
        return false;
    }

    /**
     * `store/` 里现存的实体个数（名字形如 `<sha1>.ogg`）。
     *
     * <p>只做一趟 `list()` + 名字形状判断，**不 stat**：5 秒一次的重试路径上不能有"每个文件一次
     * 系统调用"，几千首时那就是几千次 stat（与实体审计同一条理由）。
     */
    private static int countStoreEntities() {
        File store = audioDir();
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            return 0;
        }
        int count = 0;
        for (String name : names) {
            if (AdoptRules.idOf(name) != null) {
                count++;
            }
        }
        return count;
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
     * 哈希队列是不是已经跑空：没有待算的名字，也没有在飞的任务（或等主线程登记的结果）。
     *
     * <p>{@code CatalogTicker} 用它决定"现在能不能喊一声目录变了"：一批文件同时落进投放口时，
     * 中途每一次登记都喊，客户端就会被拉着反复拉整份列表；等队列空了再喊，只需一次。
     *
     * <p>**别把它当成"目录已经稳定"**——刚算完的这一批是稳定了，但下一拍的重扫随时可能发现新文件。
     * 它只回答"手上这一批处理完了没有"。
     */
    public static synchronized boolean hashQueueIdle() {
        return PENDING.isEmpty() && SUBMITTED.isEmpty();
    }

    /**
     * 推进哈希队列（每个 tick 调一次）。
     *
     * <p>只做三件轻活：登记上一轮算好的结果、取下一个名字、把任务丢给后台。**整读文件与整写
     * 实体都不在这里**——那两步在 {@link #HASHER} 上做，主线程这一段只有几次 `isFile()`。
     *
     * <p>这一拍能投几个由"还剩多少"决定，不按固定节奏：队列里只有一首就只投一首（单曲路径与
     * 串行时一字不差），有积压才填满到 {@link #MAX_IN_FLIGHT}。投出去的任务算完不直接登记，
     * 见 {@link #drainHashed}——登记按投出顺序来。
     *
     * <p>任何一步失败都只记一行日志并跳过这个名字——**不能让一个坏文件挡住后面几十首**。
     *
     * @param allowParallel 允许积压时两路并行。集成服务端为 {@code true}；专用服为 {@code false}
     *                      ——那边可能是机械盘或网络盘，两路读会把寻道打散，整批反而更慢
     */
    public static synchronized void pumpHashQueue(boolean allowParallel) {
        ensureLoaded();
        if (!trusted) {
            // 同 {@link #scanOnce}：清表与登记交替的 5 秒循环里，这里再登记一条会让"版本归零"
            // 之后又冒出一条孤立的条目。在跑的哈希任务 epoch 已经被 ensureLoaded 作废，
            // 它的结果到了会被 drainHashed 丢掉
            return;
        }
        drainHashed();
        int limit = allowParallel ? MAX_IN_FLIGHT : 1;
        while (SUBMITTED.size() < limit) {
            String name = pollPending();
            if (name == null) {
                return;
            }
            File source = new File(musicDir(), name);
            if (!source.isFile()) {
                MTIME.remove(name);
                continue;
            }
            SUBMITTED.add(name);
            Log.debug("hash start name=" + name + " inflight=" + SUBMITTED.size());
            HASHER.execute(new HashTask(name, source, hashEpoch));
        }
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
     *
     * <p>**登记按投出顺序**：结果先全部收进 {@link #READY}，再从头 {@link #SUBMITTED} 逐个取。
     * 前面的名字还没回来，后面的就等着——两路并行时"谁先算完"取决于文件大小，不按这个顺序登记
     * 的话，一次拖进十首的目录次序会随机，而这个次序会跟着列表提交进方块、决定顺序播放的先后。
     * 代价是慢的那一首会拖住它后面的一首（至多一个任务的时间），换来的是顺序确定。
     */
    private static void drainHashed() {
        Hashed done;
        while (true) {
            synchronized (HASH_LOCK) {
                done = HASHED.poll();
            }
            if (done == null) {
                break;
            }
            if (done.epoch != hashEpoch || !SUBMITTED.contains(done.name)) {
                // 上一个世界/上一次加载的任务，或者已经不在队列里的名字：对新表没有意义
                Log.debug("hash result dropped name=" + done.name + " epoch=" + done.epoch);
                continue;
            }
            READY.put(done.name, done);
        }
        while (!SUBMITTED.isEmpty()) {
            String head = SUBMITTED.iterator().next();
            Hashed ready = READY.remove(head);
            if (ready == null) {
                // 还在算：它后面的先不登记，等下一拍
                return;
            }
            SUBMITTED.remove(head);
            applyHashed(ready);
        }
    }

    /** 登记一条算好的结果（主线程，且已经轮到它）。 */
    private static void applyHashed(Hashed done) {
        if (done.error != null) {
            // 记下这次看到的时间：文件没再被改动就不再反复重试（否则每 2 秒刷一行日志）。
            // 正在被拷贝的文件大小/mtime 还在变，下一轮自然会重试。
            MTIME.put(done.name, Long.valueOf(done.mtimeMs));
            Log.error("hash failed name=" + done.name, done.error);
            return;
        }
        if (done.id == null) {
            // 文件在排队与读取之间消失了：当它没出现过，等下一轮扫描重新发现
            MTIME.remove(done.name);
            return;
        }
        register(done.name, new File(musicDir(), done.name), done.id);
    }

    /**
     * 后台任务：算 sha1 + 落实体。**不碰任何静态可变状态**，结果只往 {@link #HASHED} 里放一条。
     *
     * <p>异常必须自己吞掉并交一条"失败结果"回去：漏一条，它的名字就永远留在 {@link #SUBMITTED}
     * 里，后面的结果全被它堵住、整个队列从此停摆（而且日志里什么都看不到）。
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
                // Error（OOM 之类）也兜住：漏一条结果，它的名字就永远堵在 {@link #SUBMITTED} 里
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
        if (writesBlocked()) {
            // 基线没读出来：删内存里的条目既落不了盘，重启又会回来——不如直接说"现在不能删"
            return new DeleteResult(false, null, 0L, false, false);
        }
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
     * <p>写盘在后台线程上，所以"内存改过了"不等于"盘上已经有了"。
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
        SUBMITTED.clear();
        READY.clear();
        synchronized (HASH_LOCK) {
            HASHED.clear();
        }
        deleted = new DeletedTracks();
        deletedRevision = 0;
        history = new History();
        version = 0;
        versionBeforeReset = 0;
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
        // 基线可信位也要清：下一个世界还没读盘，这期间任何落盘都不该发生
        trusted = false;
        // "索引丢了"是**这个世界**的事：换存档 / 重启后由下一次 ensureLoaded 重新判
        indexMissing = false;
        indexMissingLogged = false;
        nextLoadAttempt = 0L;
        blockedLogged = false;
        SUSPECT.clear();
        if (was) {
            Log.info("catalog reset (server stopping)");
        }
    }

    /**
     * 把攒下的变更交给 {@link WriteQueue}（{@link CatalogTicker} 每 2 秒调一次）。
     *
     * <p><b>这里只编码增量行，不写盘</b>：一次上传/扫描改几条就编几条（几十到几百字节），
     * 与库的总规模无关。序列化与写盘仍在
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
     *
     * <p><b>多一条前置判据</b>：盘上那份文件比已知基线**小**（被删 / 被截断）时，
     * 这一轮不追加、直接整份重写。判据来自 {@link WriteQueue#baselineLost}（定时看门狗：
     * 没人写、只是文件被删）与 {@link WriteQueue#rebuildNeeded}（写线程在"写之前那一刻"发现，
     * 覆盖看门狗之后、这次写落地之前的那几百毫秒）。不这么做的话，下一次追加会在 0 字节上
     * 重建一个"只有后几行"的文件：重启读得出来（{@code ok=true}）、条目却少一大半，
     * 而且绕过"索引丢了"的闸——"列表全部变成已删除"就是这么来的。
     */
    public static synchronized void flushDeferred() {
        if (!loaded) {
            // 还没读过盘：此时的 CATALOG 是空的，写出去等于把 index.ndjson 清空
            return;
        }
        boolean indexCompacted = false;
        if (baselineLost(WriteQueue.Kind.INDEX)) {
            compactIndex(false);
            indexCompacted = true;
            indexSaveDeferred = false;
        } else if (indexSaveDeferred) {
            indexSaveDeferred = false;
            indexCompacted = putIndex(false);
        }
        boolean deletedCompacted = false;
        if (baselineLost(WriteQueue.Kind.DELETED)) {
            compactDeleted(false);
            deletedCompacted = true;
            deletedSaveDeferred = false;
        } else if (deletedSaveDeferred) {
            deletedSaveDeferred = false;
            deletedCompacted = putDeleted(false);
        }
        boolean historyCompacted = false;
        if (baselineLost(WriteQueue.Kind.HISTORY)) {
            compactHistory(false);
            historyCompacted = true;
            historySaveDeferred = false;
        } else if (historySaveDeferred) {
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

    /**
     * 这一份文件的追加基线丢了吗：{@code true} = 这一轮必须整份重写。
     *
     * <p>已经有全量在排队 / 在写时不算——那份快照写完就把基线立回去了，再拍一份只是重复劳动。
     * 两条来源见 {@link #flushDeferred} 的注释。
     */
    private static boolean baselineLost(WriteQueue.Kind kind) {
        if (WriteQueue.compactQueued(kind)) {
            return false;
        }
        return WriteQueue.rebuildNeeded(kind) || WriteQueue.baselineLost(kind);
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
        if (writesBlocked()) {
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
        if (writesBlocked()) {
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
        if (writesBlocked()) {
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
        if (writesBlocked()) {
            return;
        }
        DIRTY_INDEX.clear();
        persistedVersion = version;
        WriteQueue.compact(WriteQueue.Kind.INDEX,
            CatalogIndex.compacted(CATALOG, version, MTIME, OWNERS), urgent);
    }

    private static void compactDeleted(boolean urgent) {
        if (writesBlocked()) {
            return;
        }
        DIRTY_DELETED.clear();
        WriteQueue.compact(WriteQueue.Kind.DELETED, DeletedIndex.compacted(deleted), urgent);
    }

    private static void compactHistory(boolean urgent) {
        if (writesBlocked()) {
            return;
        }
        HISTORY_PENDING.clear();
        historyOverflow = false;
        WriteQueue.compact(WriteQueue.Kind.HISTORY, HistoryIndex.compacted(history), urgent);
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 拷贝实体的中间文件后缀：`<id>.ogg.copy`。
     *
     * <p>不以 `.ogg` 结尾，所以目录扫描看不见它；崩溃残留由 {@link #sweepOrphans(String)}
     * 挪进 `rejected/`（启动 / 玩家进出时跑）。放在这里是因为**写入方**是这个类。
     */
    static final String COPY_SUFFIX = EntityAudit.COPY_SUFFIX;

    /**
     * `adopt` 改大小写时借用的中间名后缀：`<id>.ogg.rename`。
     *
     * <p>只存在两次改名之间那几毫秒。写在这里是为了让 {@link AdoptRules#isTemp} 认得它——
     * 万一进程在中间被强杀，残留的那份**是真实数据**，绝不能被下一次 adopt 当成"名字不合规"删掉。
     */
    static final String RENAME_SUFFIX = ".rename";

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
