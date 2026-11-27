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
 * 客户端 → 服务端：上传的第 index 片（id 10，b3）。
 *
 * <p>分片规则与下载**共用** {@link ChunkPlan}（28KB）：同一个文件在两个方向上必须切得一模一样，
 * 否则"客户端以为的第 7 片"和"服务端以为的第 7 片"长度不同，校验永远过不去。
 *
 * <p>服务端只认"下一片"：跳号、重发、超长一律中止（见 {@code UploadSession}）。
 */
public class PacketUploadChunk implements IMessage {

    private String id = "";
    private int index;
    private byte[] data = new byte[0];

    public PacketUploadChunk() {
    }

    public PacketUploadChunk(TrackId id, int index, byte[] data) {
        this.id = id == null ? "" : id.hex();
        this.index = Math.max(0, index);
        this.data = data == null ? new byte[0] : data;
    }

    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public int index() {
        return index;
    }

    public byte[] data() {
        return data;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        id = ByteBufUtils.readUTF8String(buffer);
        index = Math.max(0, buffer.readInt());
        int length = buffer.readInt();
        if (length < 0 || length > ChunkPlan.CHUNK_BYTES) {
            // 越界长度当空片：宁可让会话判失败，也不在这里分配可疑大小的数组
            data = new byte[0];
            return;
        }
        data = new byte[length];
        buffer.readBytes(data);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        buffer.writeInt(index);
        buffer.writeInt(data.length);
        buffer.writeBytes(data);
    }

    public static class Handler implements IMessageHandler<PacketUploadChunk, IMessage> {

        @Override
        public IMessage onMessage(final PacketUploadChunk message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            // 28KB 写盘在主线程是微秒级；会话状态只在主线程改，避免加锁
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    UploadStore.onChunk(player, message);
                }
            });
            return null;
        }
    }
}
