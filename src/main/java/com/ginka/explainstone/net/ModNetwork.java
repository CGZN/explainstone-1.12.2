package com.ginka.explainstone.net;

import java.util.ArrayList;

import com.ginka.explainstone.Explainstone;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.network.NetworkRegistry;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import net.minecraftforge.fml.relauncher.Side;

/**
 * 本模组唯一的网络通道。
 *
 * <p>1.12.2 用 {@link SimpleNetworkWrapper}，没有 1.13+ 的 {@code CustomPacketPayload}。
 * 通道在 preInit 建一次（两个端都要建，具体消息各自带 {@link Side}），之后各处只调
 * 这里的方法，不直接碰 wrapper。
 *
 * <p><b>可扩展约定</b>：新增消息只需两件事——这里 {@code registerMessage} 加一个不重复
 * 的 id，再写一个实现 {@code IMessage} 的类。id 一旦发布就不要改（老客户端按 id 反序列化）。
 */
public final class ModNetwork {

    private static final String CHANNEL_NAME = Explainstone.MODID;
    /** 客户端 → 服务端：界面上的所有操作。 */
    private static final int ID_SPEAKER_ACTION = 0;
    /** 服务端 → 客户端的状态快照。id 1 已退役、不复用，所以从 2 开始。 */
    private static final int ID_SPEAKER_STATE = 2;
    /**
     * 客户端 → 服务端：要**按 id** 的文件的一片（b2）。id 7 是旧的"按名字要"，**已退役、不复用**。
     */
    private static final int ID_FILE_REQUEST = 12;
    /** 服务端 → 客户端：按 id 的文件的一片（b2）。id 8 同上，已退役。 */
    private static final int ID_FILE_CHUNK = 13;
    /**
     * 9/10/11：上传三步（b3）。**这几个 id 已被占用，不要再拿去干别的**。
     * 语义分别是"收不收"、第 N 片、收尾；方向全是 C→S，回话另用 14。
     */
    private static final int ID_UPLOAD_QUERY = 9;
    private static final int ID_UPLOAD_CHUNK = 10;
    private static final int ID_UPLOAD_DONE = 11;
    /**
     * 14：服务端对上传的唯一回话（S→C）。**不复用 1/7/8**（都已退役）；也不占用 12/13
     * ——那两个已经是按 id 的文件收发（b2）。
     */
    private static final int ID_UPLOAD_REPLY = 14;
    /** 服务端 → 客户端：音频文件列表（整份或分批，或只有版本号）。 */
    private static final int ID_CATALOG_DIGEST = 5;
    /** 客户端 → 服务端：我手上是第几版音频文件列表。 */
    private static final int ID_CATALOG_REQUEST = 6;
    /** 服务端 → 客户端：请你打开这个方块的界面。 */
    private static final int ID_OPEN_SPEAKER = 15;
    /** 服务端 → 客户端：你提交的列表已落盘（Send 回执）。 */
    private static final int ID_PLAYLIST_COMMITTED = 16;
    /**
     * 5 秒对账：20 = 客户端问"该在哪"，21 = 服务端回答权威进度。
     *
     * <p>**20/21 已被 5 秒对账占用**，原规划给 `NearbySnapshot` 的 id 因此顺延到 22 起。
     * 17 已退役、18 不再使用、19 留给 1.0 之后的 `Blacklist`、27/28 是删除账本，都不要动。
     */
    private static final int ID_SYNC_REQUEST = 20;
    private static final int ID_SYNC_STATE = 21;
    /**
     * 登录握手：3 = 客户端报协议版本（C→S），4 = 服务端回协议版本 + OP 位 + 会话 id（S→C）。
     *
     * <p>这两个 id 原本是 1.0 规划里最早预留的两个（见 PLAN §4.4「规划中」），现在归登录握手。
     * 它们只交换"我们是不是同一代"和"谁是管理员"，不参与任何数据同步。
     */
    private static final int ID_CLIENT_HELLO = 3;
    private static final int ID_SERVER_HELLO = 4;
    /**
     * 23：服务端**拒收**了刚才那个包（{@code PacketRejected}）。
     *
     * <p>取 23 而不是 22：22 是 §4.4「规划中」留给 `NearbySnapshot` 的号。
     * 这条包的意思是"服务端一个字段都没改"，客户端据此弹一条聊天提示并记一行 WARN。
     */
    private static final int ID_REJECTED = 23;
    /**
     * 24：服务端 → 客户端的**方块曲目名单**（{@link PacketSpeakerList}）。
     *
     * <p>为什么单独开一条：名单若跟着状态快照走，每次状态变化都要重发一遍，满编能到 ~100 KB。
     * 所以快照只带版本号，名单按版本拉一次、按 24 KB 分批。
     * 22 仍留给 §4.4「规划中」的 {@code NearbySnapshot}。
     */
    private static final int ID_SPEAKER_LIST = 24;
    /**
     * 25：客户端 → 服务端的**管理动作**（{@link PacketAdminAction}）。
     *
     * <p>4.0 起权限骨架的唯一入口：包里只有"想做什么"与确认短码，等级由服务端按发送者现查。
     * 26 留给同一条线里"服务端把管理结果推回界面"（现在的回话直接走聊天，不需要包）。
     */
    private static final int ID_ADMIN_ACTION = 25;
    /**
     * 27：服务端 → 客户端的**删除账本简表**（{@link PacketDeletedList}，只有 sha1）。
     *
     * <p>28：客户端 → 服务端"再给我一份"（{@link PacketDeletedRequest}）。
     * 取 27/28 是因为 26 留给"管理结果推回界面"（同一条线，还没用上）、17/18/19 已退役或预留。
     *
     * <p>**这两条不能"纯追加了就不管"**：FML 收到没注册过的判别器会 {@code rejectHandshake}
     * 直接断开（不是丢包）。所以它们只发给握手时确认支持的对面——客户端看
     * {@link Protocol#FEATURE_DELETED_LIST} 才发 28，服务端只把 27 推给发过 28 的人。
     * 协议号因此仍然不动（3）。
     */
    private static final int ID_DELETED_LIST = 27;
    private static final int ID_DELETED_REQUEST = 28;
    /** 服务端 → 客户端：请打开讲解石界面。 */
    /**
     * id 1 是旧界面的 {@code PacketOpenSpeaker}，**已退役、不要复用**——
     * 复用会让"旧客户端 + 新服务端"的错配从崩溃变成灵异。
     */

    private static SimpleNetworkWrapper channel;

    private ModNetwork() {
    }

    public static void init() {
        SimpleNetworkWrapper net = NetworkRegistry.INSTANCE.newSimpleChannel(CHANNEL_NAME);
        net.registerMessage(PacketSpeakerAction.Handler.class, PacketSpeakerAction.class,
            ID_SPEAKER_ACTION, Side.SERVER);
        net.registerMessage(PacketSpeakerState.Handler.class, PacketSpeakerState.class,
            ID_SPEAKER_STATE, Side.CLIENT);
        // 24：方块曲目名单。与状态快照分开，按版本拉、按 24 KB 分批
        net.registerMessage(PacketSpeakerList.Handler.class, PacketSpeakerList.class,
            ID_SPEAKER_LIST, Side.CLIENT);
        net.registerMessage(PacketFileRequest.Handler.class, PacketFileRequest.class,
            ID_FILE_REQUEST, Side.SERVER);
        net.registerMessage(PacketFileChunk.Handler.class, PacketFileChunk.class,
            ID_FILE_CHUNK, Side.CLIENT);
        // 音频文件列表的热更新。id 5/6 已被占用，不要复用
        net.registerMessage(PacketCatalogDigest.Handler.class, PacketCatalogDigest.class,
            ID_CATALOG_DIGEST, Side.CLIENT);
        net.registerMessage(PacketCatalogRequest.Handler.class, PacketCatalogRequest.class,
            ID_CATALOG_REQUEST, Side.SERVER);
        // 界面。15 = 服务端让客户端开界面（必须由服务端发起，距离校验在服务端），
        // 16 = Send 的回执（客户端不做乐观更新，只认这条才把草稿转正）
        net.registerMessage(PacketOpenSpeaker.Handler.class, PacketOpenSpeaker.class,
            ID_OPEN_SPEAKER, Side.CLIENT);
        net.registerMessage(PacketPlaylistCommitted.Handler.class, PacketPlaylistCommitted.class,
            ID_PLAYLIST_COMMITTED, Side.CLIENT);
        // b3：上传三步（C→S）+ 唯一一句回话（S→C）。9/10/11/14 已被占用
        net.registerMessage(PacketUploadQuery.Handler.class, PacketUploadQuery.class,
            ID_UPLOAD_QUERY, Side.SERVER);
        net.registerMessage(PacketUploadChunk.Handler.class, PacketUploadChunk.class,
            ID_UPLOAD_CHUNK, Side.SERVER);
        net.registerMessage(PacketUploadDone.Handler.class, PacketUploadDone.class,
            ID_UPLOAD_DONE, Side.SERVER);
        net.registerMessage(PacketUploadReply.Handler.class, PacketUploadReply.class,
            ID_UPLOAD_REPLY, Side.CLIENT);
        // 5 秒对账（C→S 问、S→C 答）。只读，不改任何状态
        net.registerMessage(PacketSyncRequest.Handler.class, PacketSyncRequest.class,
            ID_SYNC_REQUEST, Side.SERVER);
        net.registerMessage(PacketSyncState.Handler.class, PacketSyncState.class,
            ID_SYNC_STATE, Side.CLIENT);
        // 登录握手。只报版本与权限，不同步任何数据（协议版本不一致只提示、不断线）
        net.registerMessage(PacketClientHello.Handler.class, PacketClientHello.class,
            ID_CLIENT_HELLO, Side.SERVER);
        net.registerMessage(PacketServerHello.Handler.class, PacketServerHello.class,
            ID_SERVER_HELLO, Side.CLIENT);
        // 23：整包拒收的报告（动作包不合格时回一条，服务端什么都不改）
        net.registerMessage(PacketRejected.Handler.class, PacketRejected.class,
            ID_REJECTED, Side.CLIENT);
        // 25：管理动作（C→S）。等级、二次确认、审计全在服务端 AdminService 里
        net.registerMessage(PacketAdminAction.Handler.class, PacketAdminAction.class,
            ID_ADMIN_ACTION, Side.SERVER);
        // 27/28：删除账本简表（S→C）与"再给我一份"（C→S）。只有 sha1，10 秒一拍
        net.registerMessage(PacketDeletedList.Handler.class, PacketDeletedList.class,
            ID_DELETED_LIST, Side.CLIENT);
        net.registerMessage(PacketDeletedRequest.Handler.class, PacketDeletedRequest.class,
            ID_DELETED_REQUEST, Side.SERVER);
        channel = net;
    }

    public static SimpleNetworkWrapper channel() {
        if (channel == null) {
            throw new IllegalStateException("ModNetwork 尚未初始化（应在 preInit 调 init）");
        }
        return channel;
    }

    public static void sendToServer(IMessage message) {
        channel().sendToServer(message);
    }

    public static void sendTo(EntityPlayerMP player, IMessage message) {
        channel().sendTo(message, player);
    }

    /** 把状态快照推给"能看到这个方块"的玩家（64 格内，够覆盖可听范围上限 48）。 */
    public static void broadcastSpeakerState(World world, BlockPos pos,
                                             IMessage message) {
        if (world == null || world.isRemote) {
            return;
        }
        double limitSq = 64.0D * 64.0D;
        for (EntityPlayer raw : new ArrayList<EntityPlayer>(world.playerEntities)) {
            if (!(raw instanceof EntityPlayerMP)) {
                continue;
            }
            if (raw.getDistanceSq(pos) <= limitSq) {
                sendTo((EntityPlayerMP) raw, message);
            }
        }
    }

    /**
     * 名单变了：推给"能看到这个方块"的玩家（同一半径口径，见 {@link #broadcastSpeakerState}）。
     *
     * <p>每个玩家单独分批——{@code PacketSpeakerList} 是按人发的包，不能复用同一个实例。
     */
    public static void broadcastSpeakerList(World world, BlockPos pos,
                                            com.ginka.explainstone.tile.SpeakerTileEntity tile) {
        if (world == null || world.isRemote || tile == null) {
            return;
        }
        double limitSq = 64.0D * 64.0D;
        for (EntityPlayer raw : new ArrayList<EntityPlayer>(world.playerEntities)) {
            if (!(raw instanceof EntityPlayerMP)) {
                continue;
            }
            if (raw.getDistanceSq(pos) <= limitSq) {
                PacketSpeakerList.sendTo((EntityPlayerMP) raw, tile);
            }
        }
    }

}
