package com.ginka.explainstone.server;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketCatalogDigest;
import com.ginka.explainstone.net.PacketServerHello;
import com.ginka.explainstone.net.Protocol;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * 服务端音频文件列表的**热更新驱动**：定时重扫，变了就喊一嗓子。
 *
 * <p>这条链的出口是"管理员把歌拷进去，两端都不用重启"——那件事只能靠轮询发现，因为文件系统不会
 * 通知我们。重扫间隔按两端分档：**单人（集成服务端）1 秒、专用服 2 秒**。单人只有自己一个人在玩，
 * 扫描就是几趟目录列举，调快一倍换来"丢完歌就看见"；专用服那边可能是网络盘、几千首、多人同时在线，
 * 余量留给它们。
 *
 * <p>**广播与重扫解耦**：登记一旦完成（哈希队列跑空）当拍就喊，不等重扫节拍；只有在一批文件还在
 * 陆续登记时才退回按节拍喊（否则客户端会被拉着反复拉整份列表）。见 {@link #onServerTick}。
 *
 * <p><b>广播只发版本号</b>（{@link PacketCatalogDigest#ANNOUNCE}）：真正落后的客户端自己来要全量，
 * 不落后的一个字节都不用收。
 *
 * <p>登录时补推一次：客户端进服那一刻还没发过任何请求，而"目录变化"可能发生在他登录之前。
 * 客户端侧还有 40 tick 的重试兜底，所以这个包丢了也不会永久卡住。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID)
public final class CatalogTicker {

    /** 专用服的重扫间隔（tick）。2 秒：补歌后去点列表，基本感觉不到延迟。 */
    private static final int INTERVAL_DEDICATED = 40;

    /**
     * 单人（集成服务端）的重扫间隔：1 秒。
     *
     * <p>一次重扫是"拒收治理 + 限额 + 目录列举"三趟，几百首时不到 1 毫秒，1 秒一次毫无压力。
     * 收益是把"丢进 music/ → 列表里出现"这头的等待从最多 2 秒压到最多 1 秒。
     */
    private static final int INTERVAL_INTEGRATED = 20;

    /** 自己数 tick，不去读 `MinecraftServer` 的计数器——那个字段的映射名在各版本里不一样。 */
    private static int tickCounter;

    private CatalogTicker() {
    }

    /**
     * 服务端关停：把重扫节拍归零。
     *
     * <p>不归零的后果很轻（下一个世界最多晚 2 秒扫第一次），但保留它会让"世界一加载就扫"
     * 这件事变得看运气——计数器停在 39 时下一个世界第一个 tick 就扫，停在 1 时要等 39 tick。
     * 归零后行为固定，排查时不用猜。
     */
    public static void reset() {
        tickCounter = 0;
        ChunkBudget.reset();
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        // 分片收发的每玩家额度按 tick 归零：**放在取 server 之前**，任何提前 return 都不影响它，
        // 否则某一拍漏了归零，之后所有分片请求都会被算进"同一个 tick"，全被额度挡掉
        ChunkBudget.tick();
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return;
        }
        // 每 tick 最多算一个文件的 sha1（决策 AG）：摊在 tick 里，秒级出结果又不卡服。
        // 真正的读写发生在内部的后台线程上，这里只做"取一个名字 + 登记上一轮结果"，是几次 isFile()
        CatalogStore.pumpHashQueue(!server.isDedicatedServer());
        // 上传会话的过期清理也走每 tick——它只判断"多久没片了"，不做 IO（b3）
        UploadStore.tick();
        // 删除账本的下发：内部只在第 200 拍（10 秒）比一次版本，变了才推
        DeletedSync.tick();
        tickCounter++;
        int interval = server.isDedicatedServer() ? INTERVAL_DEDICATED : INTERVAL_INTEGRATED;
        boolean beat = tickCounter % interval == 0;
        // 目录变了就喊，**不等重扫节拍**：哈希队列一跑空（这批文件都登记完了）就当拍广播，
        // 单曲"扫描那一拍 + 2 tick"就能通知到客户端。
        // 队列还没空时退回按节拍喊：一批十几首同时落进来，若每登记一首就广播，客户端会被拉着
        // 反复拉整份列表；按节拍则最多 1 秒（单人）/ 2 秒（专用服）见一次进度。
        if ((beat || CatalogStore.hashQueueIdle()) && CatalogStore.takeDirty()) {
            announce(server);
        }
        if (!beat) {
            return;
        }
        // 扫投放口：新文件入队，下一 tick 开始算
        CatalogStore.refreshIfChanged();
        // 扫描路径这一拍里可能登记了十几首（每首都只标记了"要写盘"）：这里把攒下的脏 id
        // **编成增量行**交出去；文件长了该压缩时才拍一份全量快照。序列化 + 写 + 改名
        // 都在 explainstone-writer 上，并且再叠 1–2 秒 debounce（内容一直变也不会被饿死，见 WriteSchedule）
        CatalogStore.flushDeferred();
    }

    /** 喊一嗓子"目录有新版本"，只发版本号；落后的客户端自己来要全量。 */
    private static void announce(MinecraftServer server) {
        for (EntityPlayerMP player : server.getPlayerList().getPlayers()) {
            PacketCatalogDigest.announce(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP)) {
            return;
        }
        EntityPlayerMP player = (EntityPlayerMP) event.player;
        // 先握手（协议版本 + OP 位 + 会话 id + 能力位），再报目录版本。
        // 顺序有意义：客户端拿到 ServerHello 才知道自己是管理员（界面据此决定画不画管理员区），
        // 也才知道这个服务端会哪些可选包——删除账本就靠它，见 Protocol.FEATURE_DELETED_LIST
        ModNetwork.sendTo(player, new PacketServerHello(Protocol.PROTOCOL_VERSION,
            Permissions.level(player), Protocol.SESSION_NONE, Protocol.SERVER_FEATURES));
        CatalogStore.ensureScanned();
        PacketCatalogDigest.announce(player);
        // 玩家进入时也扫一次 `store/` 的孤儿（残片 / 没被引用的实体 → `rejected/`）。
        // 用登录这种"人员变动"的时刻而不是每 2 秒一次：`store/` 可能有几千个文件，
        // 一趟 listFiles 不该挂在扫描节拍上
        CatalogStore.sweepOrphans("login");
        // **不在这里塞删除账本**：老客户端不认识 id 27，被动收到会直接断线。新客户端看到
        // 握手的能力位之后自己会发 id 28 来要（见 ClientSession），一样是当场拿到
    }

    /** 下线：进行中的上传直接作废（他的客户端已经发不出片，留着只会等超时）。 */
    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.player != null) {
            UploadStore.cancel(event.player.getUniqueID());
        }
        if (event.player instanceof EntityPlayerMP) {
            // 推送名单跟着连接走：下次进服重新要，不能替一个已经不存在的连接记着
            DeletedSync.forget((EntityPlayerMP) event.player);
            // 分片额度也一起摘：下次进服从满额度开始，不带着上一局的计数
            ChunkBudget.forget(event.player.getUniqueID());
            // 下线时清一次 `store/` 的孤儿。放在 cancel 之后：他正在传的那份 `.part`
            // 已经被删或至少不在写了，清扫不会撞上一个还开着的句柄
            CatalogStore.sweepOrphans("logout");
        }
    }
}
