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
 * 客户端 → 服务端：**片发完了，收尾**（id 11，b3）。
 *
 * <p>为什么要显式这一步，而不是"收到最后一片就自动登记"：服务端只该在客户端**确认发完**之后
 * 才复核摘要并登记。少了这一步，"最后一片丢了"会被当成"传完了"——而那时 {@code UploadSession}
 * 自己知道字节数不够（{@code SHORT}），但服务端没有机会主动问一句。
 */
public class PacketUploadDone implements IMessage {

    private String id = "";

    public PacketUploadDone() {
    }

    public PacketUploadDone(TrackId id) {
        this.id = id == null ? "" : id.hex();
    }

    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        id = ByteBufUtils.readUTF8String(buffer);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
    }

    public static class Handler implements IMessageHandler<PacketUploadDone, IMessage> {

        @Override
        public IMessage onMessage(final PacketUploadDone message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            // 复核摘要 + 改名 + 写 index.ndjson 都在主线程（与 CatalogStore 的其他入口一致）
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    UploadStore.onDone(player, message);
                }
            });
            return null;
        }
    }
}
