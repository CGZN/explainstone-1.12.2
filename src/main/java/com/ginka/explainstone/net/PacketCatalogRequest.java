package com.ginka.explainstone.net;

import com.ginka.explainstone.media.Capability;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 客户端 → 服务端：我手上是第几版音频文件列表（id 6）。
 *
 * <p>只带一个版本号，服务端据此决定"回一个没变"还是"回整份列表"（`PacketCatalogDigest`）。
 * 不知道版本时传 {@link #UNKNOWN}——第一次进服、或客户端缓存被清过。
 *
 * <p><b>为什么能力位跟着请求走，而不是在握手时记在服务端</b>：请求本来就是**按玩家**的，
 * 每问一次带一次能力，服务端就不用维护"谁是什么版本"这张表，也不用管登出清理；
 * 而升级客户端导致的"能力变了"天然表现为版本未知（{@code ClientCatalog} 的版本号只活在内存里），
 * 会重新拉一份全量，不存在"版本对得上、内容却少了"的窗口。
 *
 * <p><b>为什么不直接让服务端推全量</b>：服务端在广播时并不知道谁落后了。让客户端自报版本，
 * 才能做到"落后的才收全量"，这也是协议里唯一能让带宽与一致性同时成立的写法。
 */
public class PacketCatalogRequest implements IMessage {

    /** 客户端没有版本概念（刚进服 / 刚清过缓存）。 */
    public static final int UNKNOWN = Integer.MIN_VALUE;

    private int knownVersion;
    /** 客户端能力位（3.0.2 起的追加字段；老客户端读不到就是 0 = 只会 Vorbis）。 */
    private int capabilities = Capability.NONE;

    public PacketCatalogRequest() {
    }

    public PacketCatalogRequest(int knownVersion) {
        this(knownVersion, Capability.CURRENT_CLIENT);
    }

    /**
     * @param knownVersion 我手上是第几版
     * @param capabilities 我会解什么（{@link Capability}）
     */
    public PacketCatalogRequest(int knownVersion, int capabilities) {
        this.knownVersion = knownVersion;
        this.capabilities = capabilities;
    }

    public int knownVersion() {
        return knownVersion;
    }

    public int capabilities() {
        return capabilities;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        knownVersion = buffer.readInt();
        // 追加字段：2.x 的请求里没有它，读不到就当"什么都不会"——正是我们想要的保守默认
        capabilities = buffer.isReadable(4) ? buffer.readInt() : Capability.NONE;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(knownVersion);
        buffer.writeInt(capabilities);
    }

    public static class Handler implements IMessageHandler<PacketCatalogRequest, IMessage> {

        @Override
        public IMessage onMessage(final PacketCatalogRequest message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    PacketCatalogDigest.sendCatalog(player, message.knownVersion, message.capabilities());
                }
            });
            return null;
        }
    }
}
