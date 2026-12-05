package com.ginka.explainstone.server;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketDeletedList;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * 删除账本的下发：**服务端自己的节奏，10 秒一拍**。
 *
 * <p>它不是"谁改了谁喊"——那样一次批量删除会打出十几个包，而且下线的玩家永远补不上。
 * 这里每 200 tick 比一次版本号（{@link CatalogStore#deletedVersion()}），变了就把整份简表
 * 推给**要过它的人**；没变就一个字节都不发。稳态下这条通道是安静的。
 *
 * <p><b>只发给要过的人</b>：4.1.x 及更早的客户端没有注册 id 27，而 FML 收到不认识的判别器会
 * 直接 {@code rejectHandshake} 断开连接（不是丢包，见 {@link Protocol#FEATURE_DELETED_LIST}）。
 * 它们不会发 id 28，于是进不了 {@link #ASKED}；本类也**从不主动给登录的人塞一份**——
 * 主动上门等于把老客户端踢下线。新客户端在握手看到能力位之后自己会要，所以并不晚。
 *
 * <p>三个入口：
 * <ul>
 *   <li>定时（本类 {@link #tick()}，由 {@code CatalogTicker} 每 tick 带着走）；</li>
 *   <li>应答（{@link #answer}）：客户端进了服、点了上传 / 重扫，明确要一份最新的；</li>
 *   <li>下线（{@link #forget}）：从推送名单里摘掉，下次进服重新要。</li>
 * </ul>
 *
 * <p><b>为什么是 10 秒</b>：客户端只用它做"上传前先问一句"的预判，晚 10 秒的代价是"多问一次服务端"，
 * 不是误判；而更频繁的推送在 512 条时是每客户端 2 KB/s 的常驻流量，不值。
 */
public final class DeletedSync {

    /** 推送间隔（tick）：200 = 10 秒。 */
    private static final int INTERVAL_TICKS = 200;

    /** 自己数，不读世界 tick（换存档会归零，见 {@code AutoUploader} 的踩坑记录）。 */
    private static int counter;
    /** 上一次推出去的是哪一版；-1 = 还没推过（第一次一定推）。 */
    private static int lastVersion = -1;
    /**
     * 已经主动要过账本的玩家（**推送白名单**）。
     *
     * <p>只有发过 id 28 的客户端才认识 id 27；没要过的客户端一律不推，见类注释。
     */
    private static final Set<UUID> ASKED = new HashSet<UUID>();

    private DeletedSync() {
    }

    /**
     * 服务端关停：节拍、版本与推送名单一起归零。
     *
     * <p>不归零的后果：单人退出存档再进另一个存档，{@code CatalogStore.reset()} 把账本版本清回 0，
     * 而这里还记着"上次推的就是 0"，于是新世界那份账本（非空）要等下一次删除才会发出去。
     */
    public static void reset() {
        counter = 0;
        lastVersion = -1;
        ASKED.clear();
    }

    /** 服务端每 tick 调一次；内部只在第 200 拍做事。 */
    public static void tick() {
        if (++counter % INTERVAL_TICKS != 0) {
            return;
        }
        int version = CatalogStore.deletedVersion();
        if (version == lastVersion) {
            return;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            // 没拿到 server 就先别记版本：记了的话这一版永远不会再被推
            return;
        }
        lastVersion = version;
        List<TrackId> ids = CatalogStore.deletedIds();
        int sent = 0;
        for (EntityPlayerMP player : server.getPlayerList().getPlayers()) {
            if (!ASKED.contains(player.getUniqueID())) {
                continue;
            }
            PacketDeletedList.sendTo(player, version, ids);
            sent++;
        }
        // 字段名一律 ASCII（附录 C.34）：中文 Windows 的控制台是 GBK，中文 grep 不到
        Log.debug("deleted push version=" + version + " ids=" + ids.size()
            + " players=" + sent);
    }

    /** 给一个玩家发一份当前账本（**调用前必须已经确认他会这个包**）。 */
    private static void send(EntityPlayerMP player) {
        int version = CatalogStore.deletedVersion();
        List<TrackId> ids = CatalogStore.deletedIds();
        PacketDeletedList.sendTo(player, version, ids);
        Log.debug("deleted send player=" + player.getName() + " version=" + version
            + " ids=" + ids.size());
    }

    /** 应答一次 {@code PacketDeletedRequest}：记进推送名单，再给一份最新的（不判版本）。 */
    public static void answer(EntityPlayerMP player) {
        if (player == null) {
            return;
        }
        ASKED.add(player.getUniqueID());
        send(player);
    }

    /** 下线：从推送名单里摘掉（下次进服重新要，不替他记着）。 */
    public static void forget(EntityPlayerMP player) {
        if (player != null) {
            ASKED.remove(player.getUniqueID());
        }
    }
}
