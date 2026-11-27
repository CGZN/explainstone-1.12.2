package com.ginka.explainstone.net;

import com.ginka.explainstone.server.CatalogStore;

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
 * <p><b>为什么不直接让服务端推全量</b>：服务端在广播时并不知道谁落后了。让客户端自报版本，
 * 才能做到"落后的才收全量"，这也是协议里唯一能让带宽与一致性同时成立的写法。
 */
public class PacketCatalogRequest implements IMessage {

    /** 客户端没有版本概念（刚进服 / 刚清过缓存）。 */
    public static final int UNKNOWN = Integer.MIN_VALUE;

    private int knownVersion;

    public PacketCatalogRequest() {
    }

    public PacketCatalogRequest(int knownVersion) {
        this.knownVersion = knownVersion;
    }

    public int knownVersion() {
        return knownVersion;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        knownVersion = buffer.readInt();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(knownVersion);
    }

    public static class Handler implements IMessageHandler<PacketCatalogRequest, IMessage> {

        @Override
        public IMessage onMessage(final PacketCatalogRequest message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    PacketCatalogDigest.sendCatalog(player, message.knownVersion);
                }
            });
            return null;
        }
    }
}
