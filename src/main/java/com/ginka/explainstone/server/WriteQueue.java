package com.ginka.explainstone.server;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.WriteSchedule;
import com.ginka.explainstone.util.Log;

/**
 * 磁盘写出的**唯一出口**：主线程拍内容，后台单线程编码 + 落盘。
 *
 * <p><b>两种写法，两条路</b>：
 * <ul>
 *   <li><b>追加</b>（{@link #append}）：文件是 NDJSON，一次变更只追加一行。这是常规路径——
 *       改一首歌不再重写整表，成本与库的规模无关。</li>
 *   <li><b>压缩</b>（{@link #compact}）：把当前状态全量写一遍再原子替换，把历史上同一 id 的
 *       多条记录一并扔掉。由调用方按"增量已经攒到多大"决定什么时候做（见
 *       {@link #shouldCompact}）。</li>
 * </ul>
 *
 * <p><b>追加绝不能"覆盖"</b>：4.2.6 的槽语义是"每个文件只有一个待写内容，新快照顶掉旧的"，
 * 那对全量覆盖是对的（中间版本对谁都没有意义），对增量是**致命的**——顶掉一次就是丢一批变更。
 * 所以追加字节在这里是**累积**的（{@code ByteArrayOutputStream}），只增不减；只有压缩会把它清零
 * （因为压缩写出的全量已经包含了它）。
 *
 * <p><b>压缩优先于追加</b>：两种都待写时先压缩。提交压缩时会先清掉累积器——快照是刚按内存拍的，
 * 已经包含那些行（不清的话 `history` 会把同一事件写两遍）；之后新到的追加留在累积器里，
 * 取走压缩任务时**拼在快照后面**一起写出，这样"快照之后、写盘之前"的变更也不会丢。
 * 万一压缩失败，那批追加会**放回队首**重试，不会丢。
 *
 * <p><b>失败</b>：写失败（盘满、文件被占用）隔 {@link #RETRY_MS} 重试一次；再失败就记一行
 * {@code write dropped} 并放弃自动重试。注意追加失败时字节**仍留在累积器里**，下一次任何提交
 * 都会连它一起写——所谓"放弃"只是不再自动重试，不是丢数据。
 *
 * <p><b>线程</b>：单线程 {@code explainstone-writer}，daemon。停服时
 * {@link #flushAndWait(long)} 由主线程调用（这是唯一会等它的地方，等不到就打一行 timeout 继续走）。
 */
public final class WriteQueue {

    /**
     * 一份**全量**内容（压缩用）。
     *
     * <p>实现类**必须**在主线程构造时把数据复制走（构造后不再引用任何可变容器），
     * {@link #encode()} 会被后台线程调用，而且可能被调用不止一次（重试）。
     */
    public interface Snapshot {
        /** 序列化成要原样写进文件的字节。在写线程上调用。 */
        byte[] encode();
    }

    /**
     * 三个落盘文件。
     *
     * <p>文件名只在这里出现一次：读、写、迁移三条路径都从这里取，免得各写一遍路径之后走岔。
     * {@code legacyName} 是 4.2.6 及以前的整份 JSON——只用于**首次迁移**读取，
     * 迁移完成后不再写它，也不删它（降级回旧版本时还能读到迁移前的那份）。
     */
    public enum Kind {
        INDEX("index.ndjson", "index.json"),
        DELETED("deleted.ndjson", "deleted.json"),
        HISTORY("history.ndjson", "history.json");

        private final String fileName;
        private final String legacyName;

        Kind(String fileName, String legacyName) {
            this.fileName = fileName;
            this.legacyName = legacyName;
        }
    }

    /** 攒多久（毫秒）：内容停下 1 秒就写。 */
    private static final long DEBOUNCE_MS = 1000L;
    /** 最长攒多久（毫秒）：一直有变化也要在这之前写一次，否则崩一次丢掉的就是一整段。 */
    private static final long MAX_WAIT_MS = 2000L;
    /** 写失败后隔多久重试（毫秒）。 */
    private static final long RETRY_MS = 5000L;
    /** 停服时等最后一次落盘的上限（毫秒）：等不到就放弃等待，别把关服卡死。 */
    private static final long FLUSH_TIMEOUT_MS = 5000L;
    /** 超过这个耗时就记一行 warn：盘开始变慢是"服务器周期性一顿"最早的信号。 */
    private static final long SLOW_WRITE_MS = 200L;
    /**
     * 压缩的最小门槛（字节）：增量小于它也压缩就是白折腾——小文件（几百条以内）全量写也就几十毫秒。
     *
     * <p>为什么不设成"增量超过全量的 1.5 倍"：全量很小的时候那个判据永远够不着，文件会一直长。
     * 两个条件取**或**：{@code 增量 > 64KiB} 或 {@code 增量 > 上次全量}，够哪个都压。
     */
    private static final long MIN_COMPACT_BYTES = 64L * 1024L;

    private static final Object LOCK = new Object();

    private static final int SLOTS = Kind.values().length;
    private static final WriteSchedule[] WHEN = new WriteSchedule[SLOTS];
    /** 待追加的字节（累积，**不覆盖**）。 */
    private static final ByteArrayOutputStream[] APPEND = new ByteArrayOutputStream[SLOTS];
    /** 待压缩的全量内容（可以覆盖：新的一定包含旧的）。 */
    private static final Snapshot[] COMPACT = new Snapshot[SLOTS];
    /** 自上次压缩以来提交过的追加字节数（"文件大概长到多大了"，用来判压缩）。 */
    private static final long[] APPENDED = new long[SLOTS];
    /** 上次压缩写出的字节数（0 = 还没压缩过）。 */
    private static final long[] COMPACT_BYTES = new long[SLOTS];
    /**
     * 压缩正在写（已取走、还没写完）。
     *
     * <p>{@link #shouldCompact} 必须看它：{@code APPENDED} 要等写**成功**才减，
     * 而写一份全量可能要好几百毫秒。不看的话，写线程还没写完，调用方每 2 秒就会再判一次
     * "该压了"，每次都拍一份全表快照（几千条 POJO 的拷贝），白白做几遍。
     */
    private static final boolean[] COMPACTING = new boolean[SLOTS];
    /** 这一份内容已经重试过一次了吗（失败两次就放弃自动重试，见类注释）。 */
    private static final boolean[] RETRIED = new boolean[SLOTS];

    static {
        for (int i = 0; i < SLOTS; i++) {
            WHEN[i] = new WriteSchedule(DEBOUNCE_MS, MAX_WAIT_MS);
            APPEND[i] = new ByteArrayOutputStream();
        }
    }

    /** 正在写的份数（0/1）：{@link #flushAndWait(long)} 要等它归零。 */
    private static int inFlight;
    private static Thread worker;

    private WriteQueue() {
    }

    /** 当前文件（NDJSON）。读、写两侧都从这里取。 */
    public static File file(Kind kind) {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), kind.fileName);
    }

    /** 迁移前的整份 JSON（4.2.6 及以前）。只在 {@code *.ndjson} 不存在时读一次。 */
    public static File legacyFile(Kind kind) {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), kind.legacyName);
    }

    /**
     * 追加若干行（{@code lines} 必须以 {@code \n} 结尾，空数组直接忽略）。
     *
     * @param urgent {@code true} = 不等静默，下一拍就写（玩家显式动作）；仍然异步
     */
    public static void append(Kind kind, byte[] lines, boolean urgent) {
        if (kind == null || lines == null || lines.length == 0) {
            return;
        }
        // 行没有以换行结尾时补一个：两行拼在一起会变成一条坏行，而且是"一条坏、一条丢"。
        // 调用方（三个 Index）都按行拼好了，这里是最后一道防线。
        byte[] payload = lines;
        if (lines[lines.length - 1] != '\n') {
            payload = new byte[lines.length + 1];
            System.arraycopy(lines, 0, payload, 0, lines.length);
            payload[lines.length] = '\n';
        }
        int slot = kind.ordinal();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            APPEND[slot].write(payload, 0, payload.length);
            APPENDED[slot] += payload.length;
            RETRIED[slot] = false;
            if (urgent) {
                WHEN[slot].touchNow(now);
            } else {
                WHEN[slot].touch(now);
            }
            startWorker();
            LOCK.notifyAll();
        }
    }

    /**
     * 提交一份**全量**内容，实际写入走压缩（重写整个文件）。
     *
     * <p>覆盖同一文件上一份没写的全量：新快照来自"当前内存状态"，一定比旧的完整。
     *
     * <p><b>提交时清掉累积器</b>：快照是调用方**刚刚照着内存拍的**，累积器里那些还没写出的行
     * 一定已经被它包含。留着它们会在压缩写完之后再写一遍——`index` / `deleted` 是幂等的，但
     * `history` 的 `ev` 会重复计数，时间线凭空多一条。所以这里连同 {@link #APPENDED} 一起清掉。
     *
     * <p><b>契约</b>：调用方必须"先拍快照、紧接着调这个方法"，中间不提交别的变更（现有三个
     * {@code compactXxx} 都在同一线程顺序做这两件事）。之后到来的追加不受影响：它们留在累积器里，
     * 由 {@link #take} 取走、拼在快照后面写出去（见 {@code write}）。
     */
    public static void compact(Kind kind, Snapshot snapshot, boolean urgent) {
        if (kind == null || snapshot == null) {
            return;
        }
        int slot = kind.ordinal();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            drain(slot);
            APPENDED[slot] = 0L;
            COMPACT[slot] = snapshot;
            RETRIED[slot] = false;
            if (urgent) {
                WHEN[slot].touchNow(now);
            } else {
                WHEN[slot].touch(now);
            }
            startWorker();
            LOCK.notifyAll();
        }
    }

    /** 自上次压缩以来累计提交的追加字节数（压缩判据用）。 */
    public static long appendedBytes(Kind kind) {
        synchronized (LOCK) {
            return APPENDED[kind.ordinal()];
        }
    }

    /** 上次压缩写出的字节数（0 = 还没压缩过）。 */
    public static long compactedBytes(Kind kind) {
        synchronized (LOCK) {
            return COMPACT_BYTES[kind.ordinal()];
        }
    }

    /**
     * 现在该压缩了吗：增量超过 {@link #MIN_COMPACT_BYTES}，或者超过上次全量的规模。
     *
     * <p>"超过上次全量"这条保证文件最多长到两倍：再多就直接重写一遍，把历史记录全扔掉。
     */
    public static boolean shouldCompact(Kind kind) {
        synchronized (LOCK) {
            int slot = kind.ordinal();
            if (COMPACTING[slot] || COMPACT[slot] != null) {
                // 已经有一份全量在写 / 在等着写了：再拍一份只是重复劳动
                return false;
            }
            long appended = APPENDED[slot];
            if (appended <= 0L) {
                return false;
            }
            long limit = Math.max(MIN_COMPACT_BYTES, COMPACT_BYTES[slot]);
            return appended > limit;
        }
    }

    /**
     * 把攒着的全部写掉，并等它们落盘（**只在停服/换存档时调**）。
     *
     * <p>为什么必须等：写盘搬进后台之后，"内存已经改了"不再等于"盘上已经有了"。停服这一下要是
     * 不等，最后 1–2 秒的变更（正好是"管理员拷完歌就 stop"最常见的那一段）会丢——文件还在
     * {@code music/}，下次启动会重扫，但版本号会回退，客户端那份列表也会跟着回退。
     *
     * <p>调用方持有自己的锁也没关系：写线程不回调 {@code CatalogStore}（快照是纯数据）。
     */
    public static void flushAndWait(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        synchronized (LOCK) {
            startWorker();
            while (inFlight > 0 || anyPending()) {
                // 每一轮都把"攒着"改成"现在就写"：包括刚刚因为失败被排到 5 秒后的那一份——
                // 关服不等它，但也不该为了它多等 5 秒（重试一次还是失败就会放弃，见 loop）
                long now = System.currentTimeMillis();
                for (int i = 0; i < SLOTS; i++) {
                    if (WHEN[i].isPending()) {
                        WHEN[i].touchNow(now);
                    }
                }
                LOCK.notifyAll();
                long left = deadline - now;
                if (left <= 0L) {
                    Log.warn("write flush timeout in-flight=" + inFlight
                        + " pending=" + pendingKinds());
                    return;
                }
                try {
                    LOCK.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** 还在等写吗（排障用）。 */
    public static boolean isIdle() {
        synchronized (LOCK) {
            return inFlight == 0 && !anyPending();
        }
    }

    /** 一个待写任务：压缩（全量）或追加（增量）。 */
    private static final class Task {
        final Kind kind;
        final boolean compact;
        final Snapshot snapshot;
        final byte[] lines;
        /** 取走任务那一刻 {@link #APPENDED} 的值：写成功后减掉它，压缩期间新提交的增量才不会被误清零。 */
        final long appendedAtTake;

        Task(Kind kind, boolean compact, Snapshot snapshot, byte[] lines, long appendedAtTake) {
            this.kind = kind;
            this.compact = compact;
            this.snapshot = snapshot;
            this.lines = lines;
            this.appendedAtTake = appendedAtTake;
        }
    }

    // ------------------------------------------------------------------ 后台

    /** 调用方必须持有 {@link #LOCK}。 */
    private static boolean anyPending() {
        for (int i = 0; i < SLOTS; i++) {
            if (WHEN[i].isPending()) {
                return true;
            }
        }
        return false;
    }

    /** 调用方必须持有 {@link #LOCK}。 */
    private static String pendingKinds() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < SLOTS; i++) {
            if (WHEN[i].isPending()) {
                if (builder.length() > 0) {
                    builder.append(',');
                }
                builder.append(Kind.values()[i].fileName);
            }
        }
        return builder.length() == 0 ? "none" : builder.toString();
    }

    /** 调用方必须持有 {@link #LOCK}。 */
    private static void startWorker() {
        if (worker != null) {
            return;
        }
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "explainstone-writer");
        // daemon：客户端退出时不必等它；停服路径另有 flushAndWait
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 取走一个槽的任务（调用方必须持有 {@link #LOCK}）。
     *
     * <p>压缩优先。**累积器里此刻的字节一定是"快照提交之后"的新增**（{@link #compact} 已把
     * 提交前的清掉了），所以它们要跟着压缩一起写出去，不能丢——{@code write} 会把它们拼在
     * 快照后面。
     */
    private static Task take(int slot) {
        Kind kind = Kind.values()[slot];
        long appended = APPENDED[slot];
        byte[] lines = drain(slot);
        Snapshot snapshot = COMPACT[slot];
        COMPACT[slot] = null;
        WHEN[slot].take();
        if (snapshot != null) {
            COMPACTING[slot] = true;
            return new Task(kind, true, snapshot, lines, appended);
        }
        if (lines.length == 0) {
            // 没有内容可写（只可能发生在"提交了空数组"这种调用上）：丢掉这次调度
            return null;
        }
        return new Task(kind, false, null, lines, appended);
    }

    /** 取走累积器里的字节并换一个新的（调用方必须持有 {@link #LOCK}）。 */
    private static byte[] drain(int slot) {
        byte[] bytes = APPEND[slot].toByteArray();
        if (bytes.length > 0) {
            APPEND[slot] = new ByteArrayOutputStream();
        }
        return bytes;
    }

    /**
     * 把字节放回累积器**前面**（调用方必须持有 {@link #LOCK}）。
     *
     * <p>必须放前面：写失败的是"较早那批"，而失败期间主线程可能又追加了新字节，顺序不能反。
     */
    private static void prepend(int slot, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        byte[] now = APPEND[slot].toByteArray();
        ByteArrayOutputStream merged = new ByteArrayOutputStream(bytes.length + now.length);
        merged.write(bytes, 0, bytes.length);
        merged.write(now, 0, now.length);
        APPEND[slot] = merged;
    }

    private static void loop() {
        while (true) {
            Task task = null;
            synchronized (LOCK) {
                while (task == null) {
                    long now = System.currentTimeMillis();
                    long best = WriteSchedule.NONE;
                    int bestSlot = -1;
                    for (int i = 0; i < SLOTS; i++) {
                        if (!WHEN[i].isPending()) {
                            continue;
                        }
                        long at = WHEN[i].deadline();
                        if (at < best) {
                            best = at;
                            bestSlot = i;
                        }
                    }
                    if (bestSlot < 0) {
                        if (!pause(0L)) {
                            return;
                        }
                        continue;
                    }
                    long wait = best - now;
                    if (wait > 0L && !pause(wait)) {
                        return;
                    }
                    if (wait > 0L) {
                        // 被提前叫醒（有新内容 / 变成紧急）：重新算最近的截止时刻
                        continue;
                    }
                    task = take(bestSlot);
                    if (task == null) {
                        continue;
                    }
                    inFlight++;
                }
            }
            long written;
            try {
                written = write(task);
            } catch (Throwable t) {
                // **线程绝不能死**：`worker` 非空就不再重启，一次意外异常（安全策略、OOM 边缘的
                // RuntimeException）之后整条落盘链会永久停摆，而且没有人会再写。当成一次 IO 失败处理。
                Log.error("write crashed file=" + task.kind.fileName, t);
                written = -1L;
            }
            // 失败的重排也要在锁里做（重置"已重试"标记由 append/compact 负责）
            synchronized (LOCK) {
                inFlight--;
                int slot = task.kind.ordinal();
                String name = task.kind.fileName;
                if (task.compact) {
                    // 这一份全量已经落地（或彻底放弃）：解除在途标记，让下一轮重新判断要不要再压
                    COMPACTING[slot] = false;
                }
                if (written < 0L) {
                    // 两种失败都要把字节放回队首：压缩失败时那是"被它清掉的增量"，
                    // 追加失败时那是"还没写出去的那批"——不放回去，这批变更就只存在于内存里
                    prepend(slot, task.lines);
                    boolean newer = COMPACT[slot] != null && task.compact;
                    if (newer) {
                        // 已经有更新的全量在等着：它一定包含这一份的状态，旧的直接作废
                        Log.debug("write stale dropped file=" + name);
                    } else if (!RETRIED[slot]) {
                        if (task.compact) {
                            COMPACT[slot] = task.snapshot;
                        }
                        RETRIED[slot] = true;
                        WHEN[slot].retry(System.currentTimeMillis(), RETRY_MS);
                        Log.warn("write retry in " + RETRY_MS + "ms file=" + name);
                    } else {
                        // 重试也失败：放弃自动重试。**追加的字节还留在累积器里**，
                        // 下一次任何提交都会连它一起写；内容没有丢
                        Log.error("write dropped file=" + name);
                    }
                } else {
                    RETRIED[slot] = false;
                    if (task.compact) {
                        COMPACT_BYTES[slot] = written;
                        // 只减掉"取走那一刻"的统计：压缩期间新提交的增量要留着，那才是下一次压缩的判据
                        APPENDED[slot] = Math.max(0L, APPENDED[slot] - task.appendedAtTake);
                    }
                }
                LOCK.notifyAll();
            }
        }
    }

    /** 在锁里等；被中断返回 false（线程该结束了）。{@code millis == 0} = 一直等到有人叫。 */
    private static boolean pause(long millis) {
        try {
            if (millis > 0L) {
                LOCK.wait(millis);
            } else {
                LOCK.wait();
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 真正写一个文件。
     *
     * @return 写入的字节数；{@code -1} = IO 失败（值得重排）
     */
    private static long write(Task task) {
        File target = file(task.kind);
        long startedAt = System.currentTimeMillis();
        long written;
        if (task.compact) {
            byte[] bytes;
            try {
                bytes = task.snapshot.encode();
            } catch (RuntimeException e) {
                // 编码失败是内容本身的问题，重试一万次也是同一份坏数据。但**增量行是好的**：
                // 返回 -1 走失败路径，`prepend` 会把它们放回累积器，下一次照样能写出去。
                // （旧实现返回 0 当成成功，那批增量就跟着被清掉的统计一起没了。）
                Log.error("write encode failed file=" + task.kind.fileName, e);
                return -1L;
            } catch (Throwable t) {
                Log.error("write encode failed file=" + task.kind.fileName, t);
                return -1L;
            }
            // 压缩写出的是"快照 + 快照提交之后新追加的行"：后者在快照里没有，丢了就是静默丢变更
            byte[] payload;
            if (task.lines.length == 0) {
                payload = bytes;
            } else {
                payload = new byte[bytes.length + task.lines.length];
                System.arraycopy(bytes, 0, payload, 0, bytes.length);
                System.arraycopy(task.lines, 0, payload, bytes.length, task.lines.length);
            }
            try {
                Ndjson.replace(target, payload);
            } catch (IOException e) {
                Log.error("write failed file=" + task.kind.fileName + " bytes=" + payload.length, e);
                return -1L;
            }
            written = payload.length;
        } else {
            try {
                Ndjson.append(target, task.lines);
            } catch (IOException e) {
                Log.error("write failed file=" + task.kind.fileName
                    + " bytes=" + task.lines.length, e);
                return -1L;
            }
            written = task.lines.length;
        }
        long tookMs = System.currentTimeMillis() - startedAt;
        // 字段名一律 ASCII（附录 C.34）：中文 Windows 的控制台是 GBK，中文 grep 不到
        String mode = task.compact ? "compact" : "append";
        if (tookMs >= SLOW_WRITE_MS) {
            Log.warn("write slow file=" + task.kind.fileName + " mode=" + mode
                + " bytes=" + written + " tookMs=" + tookMs);
        } else {
            Log.debug("write ok file=" + task.kind.fileName + " mode=" + mode
                + " bytes=" + written + " tookMs=" + tookMs);
        }
        return written;
    }
}
