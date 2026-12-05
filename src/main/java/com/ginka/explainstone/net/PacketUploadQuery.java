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
    /**
     * 客户端已经问过玩家"这首服务端删过，还传吗"，玩家说"传"。
     *
     * <p><b>追加字段</b>：老客户端的包里没有它，读不到就按 {@code false} 处理——
     * 正是想要的保守默认（宁可多问一次，也不悄悄复活被删的歌）。反过来，新客户端发给
     * 老服务端时多一个字节在包尾，老服务端的 {@code fromBytes} 读完三个字段就结束，不受影响。
     */
    private boolean confirmed;
    /**
     * 这一次询问的**关联标识**：服务端把它原样放进 {@link PacketUploadReply} 回来，客户端据此判断
     * "这句回话是不是在说我现在这一首"。
     *
     * <p><b>为什么要有</b>（4.2.11）：回执原先没有任何关联字段，客户端只判"通道里有没有任务"。
     * 于是 A 在等服务端受理时压过 10 秒被判超时、队列在同一 tick 接上 B 之后，A 的迟到回执会被
     * 当成 B 的：{@code DONE} 把 B 记成"传成功"（一片都没发），{@code NAME_TAKEN} / {@code TOO_LARGE}
     * 直接把 B 判死并显示 A 的理由。服务端会话是按玩家开的、超时 30 秒，迟到回执在结构上是常态。
     *
     * <p><b>0 的含义</b>：不认这个字段的对端。老客户端发的包没有它 → 0；新客户端发不出 0（从 1 起）。
     * 客户端见到 0 就退回旧行为（只认当前任务）——跨版本互通时宁可偶发错配，也不能把老服务端的
     * 所有回执全丢掉。
     *
     * <p><b>追加字段</b>，与 {@link #confirmed} 同一套：老服务端读完 {@code totalBytes} /
     * {@code confirmed} 就结束，包尾多 4 个字节不影响它。
     */
    private int token;

    public PacketUploadQuery() {
    }

    /** 老写法：未确认（服务端会按删除账本拦一次），也没有关联标识。 */
    public PacketUploadQuery(TrackId id, String name, long totalBytes) {
        this(id, name, totalBytes, false, 0);
    }

    public PacketUploadQuery(TrackId id, String name, long totalBytes, boolean confirmed) {
        this(id, name, totalBytes, confirmed, 0);
    }

    public PacketUploadQuery(TrackId id, String name, long totalBytes, boolean confirmed, int token) {
        this.id = id == null ? "" : id.hex();
        this.name = name == null ? "" : name;
        this.totalBytes = totalBytes;
        this.confirmed = confirmed;
        this.token = token;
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

    /** 玩家是否已确认"删过也要传"。 */
    public boolean confirmed() {
        return confirmed;
    }

    /** 这条询问的关联标识；0 = 发这条包的对端不认这个字段（老客户端）。 */
    public int token() {
        return token;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        id = ByteBufUtils.readUTF8String(buffer);
        name = ByteBufUtils.readUTF8String(buffer);
        totalBytes = buffer.readLong();
        // 追加字段：老客户端的请求没有它，读不到就当"没确认"
        confirmed = buffer.isReadable(1) && buffer.readBoolean();
        // 再一个追加字段：**读不满 4 字节就当 0**（老的 confirmed 之后就没有了）。只读一部分
        // 长整型会让整个包解析失败——那比"没有关联标识"严重得多
        token = buffer.isReadable(4) ? buffer.readInt() : 0;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        ByteBufUtils.writeUTF8String(buffer, name);
        buffer.writeLong(totalBytes);
        buffer.writeBoolean(confirmed);
        buffer.writeInt(token);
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
