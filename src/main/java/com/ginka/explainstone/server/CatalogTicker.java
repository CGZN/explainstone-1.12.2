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
 * 通知我们。2 秒一次（40 tick）是权衡：够快到"拷完就去看列表"；一次重扫只是几百次 `stat`。
 *
 * <p><b>广播只发版本号</b>（{@link PacketCatalogDigest#ANNOUNCE}）：真正落后的客户端自己来要全量，
 * 不落后的一个字节都不用收。
 *
 * <p>登录时补推一次：客户端进服那一刻还没发过任何请求，而"目录变化"可能发生在他登录之前。
 * 客户端侧还有 40 tick 的重试兜底，所以这个包丢了也不会永久卡住。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID)
public final class CatalogTicker {

    /** 重扫间隔（tick）。2 秒：补歌后去点列表，基本感觉不到延迟。 */
    private static final int INTERVAL = 40;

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
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return;
        }
        // 每 tick 最多算一个文件的 sha1（决策 AG）：摊在 tick 里，秒级出结果又不卡服
        CatalogStore.hashOnePending();
        // 上传会话的过期清理也走每 tick——它只判断"多久没片了"，不做 IO（b3）
        UploadStore.tick();
        if (++tickCounter % INTERVAL != 0) {
            return;
        }
        // 扫投放口：新文件入队，下一 tick 开始算
        CatalogStore.refreshIfChanged();
        // 这 2 秒里登记了几个文件也只广播一次——不然客户端会被十几次"有新版本"轰一遍
        if (!CatalogStore.takeDirty()) {
            return;
        }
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
        // 先握手（协议版本 + OP 位 + 会话 id），再报目录版本。
        // 顺序有意义：客户端拿到 ServerHello 才知道自己是管理员，界面据此决定画不画管理员区
        ModNetwork.sendTo(player, new PacketServerHello(Protocol.PROTOCOL_VERSION,
            Permissions.level(player), Protocol.SESSION_NONE));
        CatalogStore.ensureScanned();
        PacketCatalogDigest.announce(player);
    }

    /** 下线：进行中的上传直接作废（他的客户端已经发不出片，留着只会等超时）。 */
    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.player != null) {
            UploadStore.cancel(event.player.getUniqueID());
        }
    }
}
