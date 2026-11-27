package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.server.UploadStore;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 客户端 → 服务端：**"我要传这份内容，收不收？"**（id 9，b3 上传的第一步）。
 *
 * <p>为什么先问一句再传：一首 32MB 的歌传一遍要十几秒。服务端这边可能因为"已经有了"
 * "名字被占了""你配额满了"根本不会收——不问就传，等于让玩家白等半分钟再被告知失败。
 *
 * <p>三个字段全是客户端自报的：{@code id} 是客户端算出的 sha1，{@code name} 是它想用的名字，
 * {@code totalBytes} 是文件大小。**一个都不能直接信**：id 与大小在服务端复算（决策 U），
 * 名字要过 {@code TrackNames.sanitize}。这里只是"申请"，不是"事实"。
 */
public class PacketUploadQuery implements IMessage {

    private String id = "";
    private String name = "";
    private long totalBytes;

    public PacketUploadQuery() {
    }

    public PacketUploadQuery(TrackId id, String name, long totalBytes) {
        this.id = id == null ? "" : id.hex();
        this.name = name == null ? "" : name;
        this.totalBytes = totalBytes;
    }

    /** 解析后的 id；形状不合法返回 null。 */
    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public String trackName() {
        return name;
    }

    public long totalBytes() {
        return totalBytes;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        id = ByteBufUtils.readUTF8String(buffer);
        name = ByteBufUtils.readUTF8String(buffer);
        totalBytes = buffer.readLong();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        ByteBufUtils.writeUTF8String(buffer, name);
        buffer.writeLong(totalBytes);
    }

    public static class Handler implements IMessageHandler<PacketUploadQuery, IMessage> {

        @Override
        public IMessage onMessage(final PacketUploadQuery message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            // 会话表不是线程安全的，而且这里要查索引/建临时文件——一律回主线程
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    UploadStore.onQuery(player, message);
                }
            });
            return null;
        }
    }
}
