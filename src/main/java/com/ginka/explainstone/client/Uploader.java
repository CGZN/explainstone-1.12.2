package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.client.audio.PlaybackEngine;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.OggProbe;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.text.TextComponentString;

/**
 * 客户端上传：`/es upload <文件名>` → 问服务端收不收 → 一片片发 → 等收尾回执（b3）。
 *
 * <p><b>为什么先算 sha1 再问</b>：id 就是内容哈希，服务端靠它判"这份是不是已经有了"。
 * 本地算一遍（后台线程，32MB 约几十毫秒）比"传完 32MB 再说已经有"便宜太多。
 *
 * <p><b>为什么每 tick 只发几片</b>：一次把 32MB 全塞进网络会让这一 tick 卡住、也会把别人的
 * 游戏流量挤掉。{@link #CHUNKS_PER_TICK} × 28KB ≈ 112KB/tick（约 2.2MB/s），
 * 一首 5MB 的歌 2–3 秒传完，32MB 约 15 秒。
 *
 * <p><b>为什么只允许一个任务</b>：上传是玩家显式动作，同时传两首既没必要，也会让"传完了吗"
 * 这类提示混在一起。要传下一首，等这首结束。
 *
 * <p>线程：除哈希在后台线程，其余全部在客户端主线程（与 {@link FileFetcher} 同一套约定）。
 */
public final class Uploader {

    /** 每 tick 发几片（28KB/片）。 */
    private static final int CHUNKS_PER_TICK = 4;
    /** 等回执的时限（tick）。200 tick = 10 秒：正常情况下服务端下一 tick 就回。 */
    private static final int TIMEOUT_TICKS = 200;

    private static final int PHASE_HASHING = 0;
    private static final int PHASE_WAIT_ACCEPT = 1;
    private static final int PHASE_SENDING = 2;
    private static final int PHASE_WAIT_DONE = 3;

    private static final class Job {
        final File file;
        final String name;
        final long size;
        TrackId id;
        RandomAccessFile in;
        int nextChunk;
        int chunkCount;
        int phase = PHASE_HASHING;
        long lastTick;
        /**
         * "正在上传"那句提示打过了没有。
         *
         * <p>上传只给三条消息：**开始 → 上传中 → 完成**。不打百分比：玩家要的是"它还在动 / 它成了"，
         * 而不是每秒刷一行的数字（一首 32MB 的歌会刷出十几行，把别的回话顶出屏幕）。
         */
        boolean announcedUploading;

        Job(File file, String name, long size) {
            this.file = file;
            this.name = name;
            this.size = size;
        }
    }

    private static Job job;
    /** 排队中的**下一首**（决策 AX：手动上传不打断当前任务，排到下一个）。 */
    private static Job pending;
    private static long tick;

    private Uploader() {
    }

    /** 有没有正在进行的上传（命令用来回"先等这首传完"）。 */
    public static boolean isBusy() {
        return job != null;
    }

    /** 正在传的名字，没有就 {@code null}（上传界面据此标「上传中」）。 */
    public static String currentName() {
        return job == null ? null : job.name;
    }

    /** 排队中的名字，没有就 {@code null}。 */
    public static String pendingName() {
        return pending == null ? null : pending.name;
    }

    /** 已发片数 / 总片数（0–100）；不在发片阶段时返回 -1。 */
    public static int progressPercent() {
        Job current = job;
        if (current == null || current.chunkCount <= 0 || current.phase != PHASE_SENDING) {
            return -1;
        }
        int percent = (int) (current.nextChunk * 100L / current.chunkCount);
        return percent < 0 ? 0 : (percent > 100 ? 100 : percent);
    }

    /**
     * 开始一次上传。校验都在这里做完，**不合格就不发包**（省得玩家等一圈才看到"名字不合法"）。
     */
    public static void start(File file, String rawName) {
        start(file, rawName, null);
    }

    /**
     * 同 {@link #start(File, String)}，但**哈希已经算过**（自动上传在后台算身份时顺手算的）。
     *
     * <p>既然已经算过一次，就没道理在 {@code start} 里再读一遍整个文件——32MB 的歌等于白读一次磁盘。
     */
    public static void startWithId(File file, String rawName, TrackId knownId) {
        if (knownId == null) {
            start(file, rawName, null);
            return;
        }
        start(file, rawName, knownId);
    }

    private static void start(File file, String rawName, TrackId knownId) {
        if (job != null) {
            // 决策 AX：不打断当前任务，排到下一个。只留一个位置——再多就是排队游戏，玩家也看不清。
            if (pending != null) {
                reply(I18n.format("msg.explainstone.upload.busy", job.name));
                return;
            }
            if (pending == null && file != null && file.isFile()
                && TrackNames.sanitize(file.getName()) != null) {
                pending = new Job(file, file.getName(), file.length());
                reply(I18n.format("msg.explainstone.upload.queued", file.getName()));
                return;
            }
            reply(I18n.format("msg.explainstone.upload.busy", job.name));
            return;
        }
        if (file == null || !file.isFile()) {
            reply(I18n.format("msg.explainstone.upload.not_found",
                file == null ? String.valueOf(rawName) : file.getAbsolutePath()));
            return;
        }
        String name = file.getName();
        // 与下发侧同一条规则：单层文件名、.ogg 结尾、不超过 128 字
        if (TrackNames.sanitize(name) == null) {
            reply(I18n.format("msg.explainstone.upload.bad_name", name));
            return;
        }
        long size = file.length();
        if (size <= 0L) {
            reply(I18n.format("msg.explainstone.upload.empty", name));
            return;
        }
        if (size > TransferLimits.MAX_TRACK_BYTES) {
            reply(I18n.format("msg.explainstone.upload.too_large", name,
                mib(TransferLimits.MAX_TRACK_BYTES)));
            return;
        }
        // **上传前先看一眼头 4 字节**：扩展名是 .ogg、内容却不是（最常见的是 mp3 改名），
        // 服务端收齐后会拒收。这里**不阻断**（玩家可能就是想在服务端那边拿个明确的"不收"），
        // 但必须当场说一句，别让他等十几秒才看到失败。
        if (!OggProbe.looksLikeOgg(file)) {
            reply(I18n.format("msg.explainstone.upload.not_ogg_hint", name));
            // 日志字段名一律 ASCII：客户端 latest.log 是平台编码（中文 Windows = GBK），中文 grep 不到
            System.err.println("[Explainstone] upload warn not-ogg name=" + name + " size=" + size
                + " (upload continues, the server will reject it)");
        }
        final Job fresh = new Job(file, name, size);
        fresh.chunkCount = ChunkPlan.chunkCount(size, ChunkPlan.CHUNK_BYTES);
        fresh.lastTick = tick;
        job = fresh;
        if (knownId != null) {
            // 自动上传已经算过哈希（用于核删除账本）：直接进"问服务端收不收"
            fresh.id = knownId;
            fresh.phase = PHASE_WAIT_ACCEPT;
            fresh.lastTick = tick;
            ModNetwork.sendToServer(new PacketUploadQuery(knownId, fresh.name, fresh.size));
            System.err.println("[Explainstone] upload query name=" + fresh.name
                + " id=" + knownId.shortHex() + " bytes=" + fresh.size + " via=auto");
            return;
        }
        // 不打"正在计算标识"：上传只给三条消息（开始 / 上传中 / 完成），
        // 哈希 32MB 也就几百毫秒，多一句只会把三条冲成四条
        // 哈希走后台：32MB 在主线程要卡一帧多，而这一瞬间玩家还在等"开始传了吗"
        Thread hasher = new Thread(new Runnable() {
            @Override
            public void run() {
                final TrackId id;
                try {
                    id = Hasher.sha1Of(fresh.file);
                } catch (IOException e) {
                    Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                        @Override
                        public void run() {
                            if (job == fresh) {
                                fail(fresh, I18n.format("msg.explainstone.upload.read_failed",
                                    String.valueOf(e.getMessage())));
                            }
                        }
                    });
                    return;
                }
                Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                    @Override
                    public void run() {
                        // 期间玩家可能又发了命令（会被 busy 挡住），但仍要确认这个任务还在
                        if (job != fresh) {
                            return;
                        }
                        fresh.id = id;
                        fresh.phase = PHASE_WAIT_ACCEPT;
                        fresh.lastTick = tick;
                        ModNetwork.sendToServer(new PacketUploadQuery(id, fresh.name, fresh.size));
                        System.err.println("[Explainstone] upload query name=" + fresh.name
                            + " id=" + id.shortHex() + " bytes=" + fresh.size);
                    }
                });
            }
        }, "explainstone-upload-hash");
        hasher.setDaemon(true);
        hasher.start();
    }

    /** 客户端每 tick 调一次（挂在 {@link PlaybackEngine#tick()} 之后）。 */
    public static void tick() {
        tick++;
        Job current = job;
        if (current == null) {
            Job next = pending;
            if (next != null) {
                pending = null;
                // 走同一条 start：校验、读盘、算哈希都在那里，别复制一遍
                start(next.file, next.name, null);
            }
            return;
        }
        if (current.phase == PHASE_SENDING) {
            // **发片阶段不算"卡住"**：服务端对每一片都不回话（回了就是每 tick 一个包），
            // 所以这段时间的进度只能由本端推进。若也拿 lastTick 判超时，一首 32MB 的歌传到第 10 秒
            // 就会被自己判死（28KB × 4/tick ≈ 2.2MB/s，14 秒才传完）。
            current.lastTick = tick;
            for (int i = 0; i < CHUNKS_PER_TICK; i++) {
                if (!sendOne(current)) {
                    return;
                }
            }
            return;
        }
        if (tick - current.lastTick > TIMEOUT_TICKS) {
            fail(current, I18n.format("msg.explainstone.upload.timeout"));
        }
    }

    /** 服务端的回话（客户端线程）。 */
    public static void onReply(PacketUploadReply message) {
        Job current = job;
        if (current == null) {
            // 迟到的回执：上一次上传已经收尾/失败，忽略即可
            return;
        }
        current.lastTick = tick;
        switch (message.code()) {
            case PacketUploadReply.ACCEPT:
                if (!openInput(current)) {
                    fail(current, I18n.format("msg.explainstone.upload.read_failed", current.name));
                    return;
                }
                current.phase = PHASE_SENDING;
                reply(I18n.format("msg.explainstone.upload.started", current.name));
                return;
            case PacketUploadReply.DONE:
                finish(current);
                return;
            case PacketUploadReply.DUPLICATE:
                fail(current, I18n.format("msg.explainstone.upload.duplicate", message.text()));
                return;
            case PacketUploadReply.DUPLICATE_OTHER_NAME:
                fail(current, I18n.format("msg.explainstone.upload.duplicate_other",
                    message.text()));
                return;
            case PacketUploadReply.NAME_TAKEN:
                fail(current, I18n.format("msg.explainstone.upload.name_taken", message.text()));
                return;
            case PacketUploadReply.TOO_LARGE:
                fail(current, I18n.format("msg.explainstone.upload.too_large", current.name,
                    mib(message.a())));
                return;
            case PacketUploadReply.EMPTY:
                fail(current, I18n.format("msg.explainstone.upload.empty", current.name));
                return;
            case PacketUploadReply.QUOTA_BYTES:
                fail(current, I18n.format("msg.explainstone.upload.quota_bytes",
                    mib(message.a()), mib(message.b())));
                return;
            case PacketUploadReply.QUOTA_TRACKS:
                fail(current, I18n.format("msg.explainstone.upload.quota_tracks",
                    String.valueOf(message.a()), String.valueOf(message.b())));
                return;
            case PacketUploadReply.BAD_NAME:
                fail(current, I18n.format("msg.explainstone.upload.bad_name", current.name));
                return;
            case PacketUploadReply.HASH_MISMATCH:
                fail(current, I18n.format("msg.explainstone.upload.hash_mismatch"));
                return;
            case PacketUploadReply.SHORT:
                fail(current, I18n.format("msg.explainstone.upload.short",
                    String.valueOf(message.a()), String.valueOf(message.b())));
                return;
            case PacketUploadReply.NO_SESSION:
                fail(current, I18n.format("msg.explainstone.upload.no_session"));
                return;
            case PacketUploadReply.IO_ERROR:
                fail(current, I18n.format("msg.explainstone.upload.io_error"));
                return;
            case PacketUploadReply.NOT_OGG:
                fail(current, I18n.format("msg.explainstone.upload.not_ogg", current.name));
                return;
            case PacketUploadReply.ABORTED:
            default:
                fail(current, I18n.format("msg.explainstone.upload.aborted", message.text()));
        }
    }

    /**
     * **断开连接时作废全部上传任务**（正在传的那首 + 排队的那首）——这是上传**唯一的中断入口**。
     *
     * <p>界面上没有「取消」，命令里也没有：上传是玩家按一下就走开的事，多一个取消按钮只是多一个
     * 能按错的键。要停就断开连接（换世界 / 回主菜单 / 退游戏），本方法随之被
     * {@code ClientSetup.Ticker} 每 tick 调到（{@code world == null || player == null}）。
     *
     * <p>本端只关句柄——上传没有本地 `.part`（读的是 `music/` 原件，写的是服务端）。服务端那半截
     * `store/<id>.ogg.part` 由它自己的下线钩子删（{@code UploadStore.cancel}）。
     */
    public static void reset() {
        String canceled = null;
        if (pending != null) {
            canceled = pending.name;
        }
        if (job != null) {
            canceled = canceled == null ? job.name : canceled + "," + job.name;
        }
        pending = null;
        if (job != null) {
            closeQuietly(job);
            job = null;
        }
        if (canceled != null) {
            // 日志字段名一律 ASCII（附录 C.34）；有这一行，E.5 的 H9 才能在客户端日志里对上
            System.err.println("[Explainstone] upload canceled on disconnect names=" + canceled);
        }
    }

    // ------------------------------------------------------------------ 内部

    /** 发一片；返回 false = 这一轮该停下了（发完了 / 出错）。 */
    private static boolean sendOne(Job current) {
        if (current.in == null) {
            return false;
        }
        if (current.nextChunk >= current.chunkCount) {
            // 片发完了：显式收尾，等服务端复核 sha1 再登记
            current.phase = PHASE_WAIT_DONE;
            current.lastTick = tick;
            ModNetwork.sendToServer(new PacketUploadDone(current.id));
            return false;
        }
        int index = current.nextChunk;
        int length = ChunkPlan.chunkLength(index, current.size, ChunkPlan.CHUNK_BYTES);
        byte[] data = new byte[length];
        try {
            current.in.seek(ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES));
            current.in.readFully(data);
        } catch (IOException e) {
            fail(current, I18n.format("msg.explainstone.upload.read_failed",
                String.valueOf(e.getMessage())));
            return false;
        }
        ModNetwork.sendToServer(new PacketUploadChunk(current.id, index, data));
        current.nextChunk++;
        // "上传中"只在日志里报一次，而且只对"不止一片"的文件报：聊天栏里界面已经显示「上传中」，
        // 单片的歌三条消息连着出只是噪音（附录 F 的「聊天栏 vs 日志」）
        if (!current.announcedUploading && current.nextChunk > 0 && current.chunkCount > 1) {
            current.announcedUploading = true;
            System.err.println("[Explainstone] upload chunking name=" + current.name
                + " chunks=" + current.chunkCount + " bytes=" + current.size);
        }
        return true;
    }

    private static boolean openInput(Job current) {
        try {
            current.in = new RandomAccessFile(current.file, "r");
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void finish(Job current) {
        closeQuietly(current);
        job = null;
        reply(I18n.format("msg.explainstone.upload.done", current.name));
        // 服务端已经登记并涨了版本：立刻要一份新列表，不然这条要等下一次广播
        ClientCatalog.requestRefresh();
        PlaybackEngine.requestScan();
        System.err.println("[Explainstone] upload done name=" + current.name + " id="
            + (current.id == null ? "-" : current.id.shortHex()));
    }

    private static void fail(Job current, String reason) {
        if (job == current) {
            job = null;
        }
        closeQuietly(current);
        reply(reason);
        System.err.println("[Explainstone] upload failed name=" + current.name + " reason=" + reason);
    }

    private static void closeQuietly(Job current) {
        if (current.in != null) {
            try {
                current.in.close();
            } catch (IOException ignored) {
                // 只读句柄，关不掉不影响结论
            }
            current.in = null;
        }
    }

    private static String mib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", Double.valueOf(bytes / 1048576.0D));
    }

    private static void reply(String text) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.player != null) {
            minecraft.player.sendMessage(new TextComponentString(
                Explainstone.CHAT_PREFIX + text));
        }
    }
}
