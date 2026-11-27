package com.ginka.explainstone.net;

import com.ginka.explainstone.client.FileFetcher;
import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：id 的一份文件的第 index 片。id 13（b2 起按内容寻址；8 号已退役，不复用）。
 *
 * <p>{@code totalBytes < 0} 是"服务端也没有这个 id"的约定值——**必须回一个明确的否**，
 * 否则客户端会一直等下一片，又变成"没声音也没提示"。
 */
public class PacketFileChunk implements IMessage {

    /** 表示"服务端没有这个文件"。 */
    public static final long MISSING = -1L;

    private String id = "";
    private long totalBytes;
    private int index;
    private byte[] data = new byte[0];

    public PacketFileChunk() {
    }

    public PacketFileChunk(TrackId id, long totalBytes, int index, byte[] data) {
        this.id = id == null ? "" : id.hex();
        this.totalBytes = totalBytes;
        this.index = index;
        this.data = data == null ? new byte[0] : data;
    }

    /** 服务端确实没有这个 id（或读不出来）。参数是原始字符串，畸形 id 也能原样回绝。 */
    public static PacketFileChunk missing(String rawId) {
        PacketFileChunk chunk = new PacketFileChunk();
        chunk.id = rawId == null ? "" : rawId;
        chunk.totalBytes = MISSING;
        return chunk;
    }

    /** 解析后的 id；形状不合法返回 null，调用方直接丢弃。 */
    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public long totalBytes() {
        return totalBytes;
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
        totalBytes = buffer.readLong();
        index = buffer.readInt();
        int length = buffer.readInt();
        if (length < 0 || length > ChunkPlan.CHUNK_BYTES) {
            // 越界长度当空片：宁可让上层判失败，也不在这里分配可疑大小的数组
            data = new byte[0];
            return;
        }
        data = new byte[length];
        buffer.readBytes(data);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        buffer.writeLong(totalBytes);
        buffer.writeInt(index);
        buffer.writeInt(data.length);
        buffer.writeBytes(data);
    }

    public static class Handler implements IMessageHandler<PacketFileChunk, IMessage> {

        @Override
        public IMessage onMessage(final PacketFileChunk message, MessageContext context) {
            // 写盘、校验与重扫都放在客户端线程：FileFetcher 不是线程安全的，而 28KB 落盘是微秒级
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    FileFetcher.onChunk(message);
                }
            });
            return null;
        }
    }
}
