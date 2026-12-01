package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.OggProbe;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.UploadSession;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;

import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * 上传通道的服务端半边（b3）：一问一答 → 顺序收片 → **复算 sha1** → 落 `store/<id>.ogg` → 登记。
 *
 * <p><b>为什么要复算 sha1</b>（决策 U）：客户端说"内容 id 是 X"只是一句声明。不复算，
 * 改过的客户端就能往服务端写一份"内容不是 X 却顶着 X 的名字"的文件，之后所有客户端下载都会
 * 校验失败——坏的是别人的缓存，查起来还找不到原因。复算一次 32MB 大约几十毫秒，只在收尾那一瞬。
 *
 * <p><b>配额只拒收、不淘汰</b>：每人 {@link #PER_PLAYER_BYTES} / {@link #PER_PLAYER_TRACKS}，
 * 超了就明确回绝。§4.14 里"按最久未用淘汰"属于发布后的容量治理，**这里不做**——
 * 淘汰等于隐形下架，和"下架只能由管理员决定"（决策 AI）直接冲突，而且会把别人正在听的歌弄没。
 *
 * <p><b>为什么上传只落 `store/`、不写 `music/`</b>：写了就是同一份内容在盘上两份（32MB × 2），
 * 而投放口的作用是"把文件送进来"，上传已经直接把内容送进来了。代价是这份内容的原件只存在
 * 上传者的本机：管理员把 `store/<id>.ogg` 删掉之后它补不回来，会被 0.9.7 的自愈摘掉条目
 * （决策 AJ）——这与"管理员手动删实体"是同一个出口，不算新语义。
 *
 * <p>线程：全部在主线程（包的 Handler 会切回 ServerWorld 的调度队列）。
 */
public final class UploadStore {

    /**
     * 单文件上限。**值只有一处**（{@link TransferLimits#MAX_TRACK_BYTES}，客户端上传前拿同一个数预检）：
     * 超过就发不出去，收进来也没意义。
     */
    public static final long MAX_UPLOAD_BYTES = TransferLimits.MAX_TRACK_BYTES;
    /** 每人累计上限。 */
    public static final long PER_PLAYER_BYTES = 200L * 1024L * 1024L;
    /** 每人曲目数上限。 */
    public static final int PER_PLAYER_TRACKS = 50;
    /** 多久没有新片就丢弃会话（tick）。30 秒：正常上传每 tick 都在推进，停顿这么久基本是断线了。 */
    private static final int SESSION_TIMEOUT_TICKS = 600;
    /**
     * 上传残片后缀：`store/<id>.<owner8>.ogg.part`。不以 `.ogg` 结尾，所以扫描/告警都看不见它。
     *
     * <p>与 {@link CatalogStore#COPY_SUFFIX} 一起构成本类要清的两类残片（{@link #discardPartials}）。
     */
    private static final String PART_SUFFIX = ".ogg.part";

    /** 一次上传的现场。{@code session} 里管算术，这里只管"谁的、多久没动"。 */
    private static final class Job {
        final UploadSession session;
        final UUID uuid;
        final String playerName;
        long lastTick;

        Job(UploadSession session, UUID uuid, String playerName, long now) {
            this.session = session;
            this.uuid = uuid;
            this.playerName = playerName;
            this.lastTick = now;
        }
    }

    /** 每个玩家最多一个进行中的上传：两个人同时传不受影响，一个人同时传两份没有场景。 */
    private static final Map<UUID, Job> JOBS = new HashMap<UUID, Job>();
    private static long tick;
    /** "没有会话"的包只回一次就够：不然断线重连时每条残片都会换来一句提示。 */
    private static final Map<UUID, Long> NO_SESSION_WARNED = new HashMap<UUID, Long>();

    private UploadStore() {
    }

    /**
     * 临时文件：`store/<id>.<owner8>.ogg.part`。
     *
     * <p><b>为什么带上传者</b>：只按内容哈希命名时，两个玩家同时传同一首歌会落到同一个 `.part`
     * 上——一个 `begin()` 会先 `delete()` 对方的文件再 `setLength(0)`，先完成的那次还会把
     * 对方正在写的文件 `move` 走：Windows 上那个 move 会因句柄占用失败（先完成的人拿到莫名其妙的
     * IO_ERROR），Linux 上则让另一方最后收尾时找不到自己的残片（拿到 NOT_OGG）。内容本身不会错
     * （同一个 id 就是同一份字节），坏的是两个人的回话。每人一份就不可能撞。
     */
    public static File partFile(TrackId id, UUID owner) {
        String who = owner == null ? "unknown0" : owner.toString().replace("-", "").substring(0, 8);
        return new File(CatalogStore.audioDir(), id.hex() + "." + who + PART_SUFFIX);
    }

    /**
     * 启动时清掉上一个进程留下的残片：上传的 `store/<id>.<owner8>.ogg.part`，以及拷贝实体的
     * `store/<id>.ogg.copy`。
     *
     * <p>上传**不支持续传**（续传只做下载，`.part` 在客户端的 `cache/` 里，决策 AP），所以进程重启后
     * 这些半截文件谁也接不上：留着只是占盘，而且摆在那里像"服务端有一份残缺的歌"。正常断线由
     * {@link #cancel} 删，这里兜的是"服务端崩了 / 被 kill / 停电"，保证**盘上没有超过一次会话的残片**。
     *
     * <p>`.ogg.copy` 是 {@code CatalogStore.copy} 的中间文件（3.0.5 起先写它再原子改名，为的是不让
     * 半截内容落到正式文件名上）。崩在拷贝途中时它会留下来，而**下次会直接从原件重拷**，所以这份
     * 也纯是垃圾；不清的话它会一直躺在 `store/` 里，谁也认不出它属于哪次事故。
     *
     * <p>**不取本类的锁**：它只碰文件、不碰 {@link #JOBS}，而调用方 {@code CatalogStore.ensureLoaded}
     * 正握着目录的锁——两把锁反着拿就是给以后埋死锁。
     */
    public static int discardPartials() {
        File dir = CatalogStore.audioDir();
        File[] files = dir.isDirectory() ? dir.listFiles() : null;
        if (files == null) {
            return 0;
        }
        int parts = 0;
        int copies = 0;
        for (File file : files) {
            if (file == null || !file.isFile()) {
                continue;
            }
            String name = file.getName();
            boolean part = name.endsWith(PART_SUFFIX);
            boolean copy = name.endsWith(CatalogStore.COPY_SUFFIX);
            // 两个都不是就不碰：`store/` 里还有正式的 `<id>.ogg`，误删就是丢歌
            if (!part && !copy) {
                continue;
            }
            if (file.delete()) {
                if (part) {
                    parts++;
                } else {
                    copies++;
                }
            }
        }
        if (parts > 0 || copies > 0) {
            Log.info("upload discard part-files=" + parts + " copy-files=" + copies
                + " dir=" + dir.getAbsolutePath());
        }
        return parts + copies;
    }

    /** 服务端每 tick 调一次（由 {@link CatalogTicker} 带着走）：清掉过期会话与残片。 */
    public static synchronized void tick() {
        tick++;
        Iterator<Map.Entry<UUID, Job>> it = JOBS.entrySet().iterator();
        while (it.hasNext()) {
            Job job = it.next().getValue();
            if (tick - job.lastTick <= SESSION_TIMEOUT_TICKS) {
                continue;
            }
            it.remove();
            job.session.abort();
            Log.warn("upload timeout name=" + job.session.name()
                + " id=" + job.session.expected().shortHex() + " received="
                + job.session.received() + "/" + job.session.totalBytes() + " by=" + job.playerName);
            replyRaw(job.uuid, PacketUploadReply.NO_SESSION);
        }
    }

    /**
     * 玩家下线：**进行中的上传直接作废，半截 `.part` 立刻删**（他的客户端已经发不出片了）。
     *
     * <p>这是服务端唯一一条"取消上传"的路（对应客户端的 {@code Uploader.reset}）：下线的同一条
     * 事件里把会话从表里摘掉、关句柄、删残片，客户端重进后必须从头传。没有超时以外第二条路——
     * 超时（{@link #SESSION_TIMEOUT_TICKS}）不是"取消"，是"这个玩家不见了"的兜底。
     */
    public static synchronized void cancel(UUID uuid) {
        if (uuid == null) {
            return;
        }
        Job job = JOBS.remove(uuid);
        if (job != null) {
            job.session.abort();
            // 日志按**实际结果**写：abort 里的 delete 可能失败（句柄没关、盘只读），
            // 无条件写 "part=deleted" 会让人在排查残片时先怀疑自己看错了文件
            boolean gone = !job.session.part().exists();
            Log.info("upload canceled on logout name=" + job.session.name()
                + " id=" + job.session.expected().shortHex() + " received="
                + job.session.received() + "/" + job.session.totalBytes()
                + " part=" + (gone ? "deleted" : "left!") + " by=" + job.playerName);
        }
        NO_SESSION_WARNED.remove(uuid);
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 服务端关停：**所有进行中的上传一律作废**，半截 `.part` 立刻删。
     *
     * <p>与 {@link #cancel} 同一个道理（客户端已经发不出来了），区别只是"所有人"而不是"某个人"。
     * 不做这一步的后果不是丢数据——上传本来就不支持续传——而是**盘上留一堆残片**，而且
     * {@code JOBS} 里的 {@link Job} 还握着打开的文件句柄：进程不退出（单人存档退出后回到主菜单）
     * 时这些句柄不释放，Windows 上会阻止同名 `.part` 被删除/覆盖，下一次进存档就会看到
     * "上传一开始就 IO_ERROR"。
     *
     * <p>剩下的残片 {@link #discardPartials()} 会在下一次加载目录时兜掉，所以这里删失败也不致命。
     *
     * @return 作废的会话数（只为日志/测试）
     */
    public static synchronized int reset() {
        int count = JOBS.size();
        for (Job job : JOBS.values()) {
            job.session.abort();
        }
        JOBS.clear();
        NO_SESSION_WARNED.clear();
        tick = 0L;
        if (count > 0) {
            Log.info("upload reset sessions=" + count + " (server stopping)");
        }
        return count;
    }

    // ------------------------------------------------------------------ 三个入口

    /** 第一步：收不收？ */
    public static synchronized void onQuery(EntityPlayerMP player, PacketUploadQuery message) {
        String playerName = player.getName();
        UUID uuid = player.getUniqueID();

        TrackId id = message.trackId();
        if (id == null) {
            send(player, new PacketUploadReply(PacketUploadReply.BAD_NAME, message.rawId()));
            return;
        }
        String name = message.trackName();
        String safe = TrackNames.sanitize(name);
        // 清洗后必须与原值完全相同：否则 `../x.ogg` 会被"清洗成"另一个合法名字，等于绕过检查
        if (safe == null || !safe.equals(name)) {
            send(player, new PacketUploadReply(PacketUploadReply.BAD_NAME, name));
            return;
        }
        long total = message.totalBytes();
        if (total <= 0L) {
            send(player, new PacketUploadReply(PacketUploadReply.EMPTY));
            return;
        }
        if (total > MAX_UPLOAD_BYTES) {
            send(player, new PacketUploadReply(PacketUploadReply.TOO_LARGE, MAX_UPLOAD_BYTES, 0L));
            return;
        }

        CatalogStore.ensureScanned();
        // 已经有这份内容：不重复收。名字不同也**不改名**（别人可能正引用着旧名字）
        TrackEntry existing = CatalogStore.entryOf(id);
        if (existing != null) {
            send(player, existing.name().equals(name)
                ? new PacketUploadReply(PacketUploadReply.DUPLICATE, existing.name())
                : new PacketUploadReply(PacketUploadReply.DUPLICATE_OTHER_NAME, existing.name()));
            Log.debug("upload dup name=" + name + " id=" + id.shortHex()
                + " existing=" + existing.name() + " by=" + playerName);
            return;
        }
        // 名字被别的**内容**占着：玩家永远分不清播的是哪首，直接拒（决策 O）
        TrackId nameOwner = CatalogStore.idOf(name);
        if (nameOwner != null) {
            send(player, new PacketUploadReply(PacketUploadReply.NAME_TAKEN, nameOwner.shortHex()));
            return;
        }
        long used = CatalogStore.uploadedBytesOf(uuid.toString());
        if (used + total > PER_PLAYER_BYTES) {
            send(player, new PacketUploadReply(PacketUploadReply.QUOTA_BYTES, used + total,
                PER_PLAYER_BYTES));
            return;
        }
        int count = CatalogStore.uploadedCountOf(uuid.toString());
        if (count >= PER_PLAYER_TRACKS) {
            send(player, new PacketUploadReply(PacketUploadReply.QUOTA_TRACKS, count,
                PER_PLAYER_TRACKS));
            return;
        }

        // 同一玩家又开了一次：旧的直接作废（残片删掉），不留两份半截文件
        Job previous = JOBS.remove(uuid);
        if (previous != null) {
            previous.session.abort();
        }
        UploadSession session = new UploadSession(id, name, total, partFile(id, uuid));
        if (!session.begin()) {
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR));
            Log.error("upload begin failed id=" + id.shortHex()
                + " part=" + partFile(id, uuid).getAbsolutePath());
            return;
        }
        JOBS.put(uuid, new Job(session, uuid, playerName, tick));
        send(player, new PacketUploadReply(PacketUploadReply.ACCEPT));
        Log.info("upload accept name=" + name + " id=" + id.shortHex()
            + " bytes=" + total + " chunks=" + session.chunkCount() + " by=" + playerName);
    }

    /** 第二步：收一片。跳号/超长/写盘失败都中止整次上传。 */
    public static synchronized void onChunk(EntityPlayerMP player, PacketUploadChunk message) {
        UUID uuid = player.getUniqueID();
        Job job = JOBS.get(uuid);
        if (job == null) {
            warnNoSession(uuid, player, message.rawId());
            return;
        }
        TrackId id = message.trackId();
        if (id == null || !id.equals(job.session.expected())) {
            abort(player, job, "wrong-id");
            return;
        }
        if (!job.session.accept(message.index(), message.data())) {
            abort(player, job, "chunk#" + message.index());
            return;
        }
        job.lastTick = tick;
    }

    /** 第三步：收尾。复核字节数与摘要，通过才落实体并登记。 */
    public static synchronized void onDone(EntityPlayerMP player, PacketUploadDone message) {
        UUID uuid = player.getUniqueID();
        Job job = JOBS.remove(uuid);
        if (job == null) {
            warnNoSession(uuid, player, message.rawId());
            return;
        }
        TrackId id = job.session.expected();
        UploadSession.Result result = job.session.finish();
        if (result == UploadSession.Result.SHORT) {
            // finish() 已经删了残片；这里只需要说清"差多少"
            Log.warn("upload short id=" + id.shortHex()
                + " by=" + job.playerName);
            send(player, new PacketUploadReply(PacketUploadReply.SHORT, job.session.received(),
                job.session.totalBytes()));
            return;
        }
        if (result == UploadSession.Result.HASH_MISMATCH) {
            Log.warn("upload hash mismatch id=" + id.shortHex()
                + " by=" + job.playerName);
            send(player, new PacketUploadReply(PacketUploadReply.HASH_MISMATCH));
            return;
        }
        if (result != UploadSession.Result.OK) {
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR));
            return;
        }
        // 最后一关：名字是 .ogg，内容也得像。只读 4 个字节——服务端没有解码器，也不需要。
        // 客户端上传前已经用同一个判断提醒过一次（OggProbe），这里仍然要查：**客户端的话不能信**。
        if (!OggProbe.looksLikeOgg(job.session.part())) {
            job.session.part().delete();
            Log.warn("upload not-ogg id=" + id.shortHex()
                + " name=" + job.session.name() + " by=" + job.playerName);
            send(player, new PacketUploadReply(PacketUploadReply.NOT_OGG, job.session.name()));
            return;
        }
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        try {
            if (!CatalogStore.audioDir().isDirectory() && !CatalogStore.audioDir().mkdirs()) {
                throw new IOException("cannot create store dir");
            }
            if (target.isFile() && target.length() == job.session.totalBytes()) {
                // 同一份内容别人刚传完（或两次上传撞在一起）：目标已经在，直接丢掉临时文件。
                // **不要 REPLACE_EXISTING**：目标可能正被别人的下载读着，Windows 上替换会失败，
                // 而失败的原因（"文件被占用"）跟这次上传其实没关系。
                job.session.part().delete();
            } else {
                Files.move(job.session.part().toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            job.session.part().delete();
            Log.error("upload move failed id=" + id.shortHex(), e);
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR));
            return;
        }
        TrackCatalog.AddResult added = CatalogStore.registerUploaded(id, job.session.name(),
            job.session.totalBytes(), job.playerName, job.uuid.toString(),
            System.currentTimeMillis());
        if (added == TrackCatalog.AddResult.NAME_TAKEN) {
            // 只在竞态下发生（Query 与 Done 之间有人用同一个名字传了别的文件）。
            // 这一份内容没登记上：文件留着就是永远不会被引用的孤儿（最大 32 MiB）；
            // 但若同一份内容已被别人登记，`store/<id>.ogg` 正是他在用的实体，不能删。
            if (!CatalogStore.containsId(id)) {
                target.delete();
            }
            send(player, new PacketUploadReply(PacketUploadReply.NAME_TAKEN, job.session.name()));
            return;
        }
        send(player, new PacketUploadReply(PacketUploadReply.DONE, job.session.name(),
            job.session.totalBytes(), 0L));
    }

    // ------------------------------------------------------------------ 工具

    private static void abort(EntityPlayerMP player, Job job, String reason) {
        JOBS.remove(job.uuid);
        job.session.abort();
        Log.warn("upload aborted id=" + job.session.expected().shortHex()
            + " name=" + job.session.name() + " reason=" + reason + " by=" + job.playerName);
        send(player, new PacketUploadReply(PacketUploadReply.ABORTED, reason));
    }

    /** 没有会话时只回一次（同一玩家 5 秒内不重复），避免残片把聊天栏刷满。 */
    private static void warnNoSession(UUID uuid, EntityPlayerMP player, String rawId) {
        Long last = NO_SESSION_WARNED.get(uuid);
        if (last != null && tick - last.longValue() < 100L) {
            return;
        }
        NO_SESSION_WARNED.put(uuid, Long.valueOf(tick));
        send(player, new PacketUploadReply(PacketUploadReply.NO_SESSION, rawId));
    }

    private static void send(EntityPlayerMP player, PacketUploadReply reply) {
        if (player != null) {
            ModNetwork.sendTo(player, reply);
        }
    }

    /**
     * 超时/被顶掉时按 UUID 找玩家回一句。
     *
     * <p>以前这里只打一行日志、参数 {@code code} 根本没用，名字却叫 {@code replyRaw}——会话被
     * 超时清掉后客户端收不到 {@code NO_SESSION}，只能干等自己的界面超时。现在真的查一次在线
     * 玩家；已经下线（或服务端正在关停）时找不到人，落回日志。
     */
    private static void replyRaw(UUID uuid, byte code) {
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        EntityPlayerMP player = server == null ? null : server.getPlayerList().getPlayerByUUID(uuid);
        if (player != null) {
            send(player, new PacketUploadReply(code));
            return;
        }
        Log.debug("upload session expired code=" + code + " uuid=" + uuid + " (player offline)");
    }
}
