package com.ginka.explainstone.net;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.client.ClientSpeakerCache;
import com.ginka.explainstone.media.CatalogBatch;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：一个方块的**曲目列表**（id 24），按 {@link #offset} 分批。
 *
 * <p><b>为什么从 {@link PacketSpeakerState} 里拆出来</b>：快照在每次状态变化时都要广播，
 * 而列表绝大多数时候不变。以前整份列表跟着快照走，满编（256 首 × 128 字符）能到 ~100 KB，
 * 每推一次状态就重发一遍：既没有大小预算，也把"状态"这件小事变成了大流量。
 * 现在快照只带 {@code listVersion}，列表按版本单独拉一次，且单包限制在 24 KB。
 *
 * <p><b>版本语义</b>：{@code listVersion} 由方块实体在列表变化时递增，服务端重启后从 1 重新开始。
 * 客户端收到快照发现版本与自己手上的不同，就发一条 {@code REQUEST_LIST} 来要；
 * 拿到的每一批按 {@code offset == 已收条数} 拼接，收满 {@code total} 才算完整。
 *
 * <p><b>单个名字的长度前缀用 int</b>，不是 {@code writeUTF8String} 的 short：
 * 那边超过 32767 字节会把长度写坏（见 {@link PacketSpeakerAction} 的同一条修复）。
 */
public class PacketSpeakerList implements IMessage {

    /** 单包载荷预算（字节），与目录列表同一条口径：低于 32767 留足包头余量。 */
    private static final int MAX_PAYLOAD = 24 * 1024;
    /** 单包条数硬上限，防构造超长包。 */
    private static final int MAX_NAMES_PER_PACKET = 512;
    /**
     * 单个名字的字节上限。名字本身在 {@code TrackNames} 里限制 128 字符，
     * UTF-8 最坏 3 字节/字符（BMP）→ 384 字节；这里留到 4 KB，正常客户端永远到不了。
     */
    private static final int MAX_NAME_BYTES = 4 * 1024;

    private BlockPos pos;
    private int version;
    private int total;
    private int offset;
    private List<String> names = Collections.emptyList();
    /** 解析阶段判定为畸形（null = 正常）。畸形批次整份丢弃，不发请求回调。 */
    private String malformed;

    public PacketSpeakerList() {
    }

    private PacketSpeakerList(BlockPos pos, int version, int total, int offset, List<String> names) {
        this.pos = pos;
        this.version = version;
        this.total = total;
        this.offset = offset;
        this.names = names == null ? Collections.<String>emptyList() : names;
    }

    public BlockPos getPos() {
        return pos;
    }

    public int version() {
        return version;
    }

    public int total() {
        return total;
    }

    public int offset() {
        return offset;
    }

    public List<String> names() {
        return names;
    }

    public String malformed() {
        return malformed;
    }

    // ------------------------------------------------------------------ 发送端

    /**
     * 把这份列表分批发给一个玩家。
     *
     * <p>空列表也要发一包（{@code total = 0}）：客户端靠"收到完整的 0 条"来确认
     * "服务端确实没有曲目"，而不是一直等。
     */
    public static void sendTo(EntityPlayerMP player, SpeakerTileEntity tile) {
        if (player == null || tile == null) {
            return;
        }
        BlockPos at = tile.getPos();
        List<String> all = tile.tracks();
        int version = tile.listVersion();
        if (all.isEmpty()) {
            ModNetwork.sendTo(player, new PacketSpeakerList(at, version, 0, 0, null));
            return;
        }
        long[] costs = new long[all.size()];
        for (int i = 0; i < all.size(); i++) {
            costs[i] = costOf(all.get(i));
        }
        for (int[] batch : CatalogBatch.plan(costs, MAX_PAYLOAD, MAX_NAMES_PER_PACKET)) {
            ModNetwork.sendTo(player, new PacketSpeakerList(at, version, all.size(), batch[0],
                all.subList(batch[0], batch[1])));
        }
    }

    /** 线上开销：4 字节长度前缀 + UTF-8 正文。 */
    private static int costOf(String name) {
        return 4 + name.getBytes(StandardCharsets.UTF_8).length;
    }

    // ------------------------------------------------------------------ 序列化

    @Override
    public void fromBytes(ByteBuf buffer) {
        // pos(8) + version(4) + total(4) + offset(4) + count(4) = 24
        if (buffer.readableBytes() < 24) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        pos = BlockPos.fromLong(buffer.readLong());
        version = buffer.readInt();
        total = buffer.readInt();
        offset = Math.max(0, buffer.readInt());
        int count = buffer.readInt();
        if (total < 0 || count < 0 || count > MAX_NAMES_PER_PACKET
            || offset > total || count > total - offset) {
            malformed = "条数越界（total=" + total + " offset=" + offset + " count=" + count + "）";
            names = Collections.emptyList();
            return;
        }
        List<String> read = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            if (!buffer.isReadable(4)) {
                malformed = "第 " + i + " 条没有长度前缀";
                names = Collections.emptyList();
                return;
            }
            int length = buffer.readInt();
            if (length < 0 || length > MAX_NAME_BYTES || !buffer.isReadable(length)) {
                malformed = "第 " + i + " 条名字长度 " + length;
                names = Collections.emptyList();
                return;
            }
            byte[] bytes = new byte[length];
            buffer.readBytes(bytes);
            read.add(new String(bytes, StandardCharsets.UTF_8));
        }
        names = read;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos.toLong());
        buffer.writeInt(version);
        buffer.writeInt(total);
        buffer.writeInt(offset);
        buffer.writeInt(names.size());
        for (String name : names) {
            byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
            buffer.writeInt(bytes.length);
            buffer.writeBytes(bytes);
        }
    }

    public static class Handler implements IMessageHandler<PacketSpeakerList, IMessage> {

        @Override
        public IMessage onMessage(final PacketSpeakerList message, MessageContext context) {
            // 与快照一样回主线程：拼装与刷新缓存都要碰渲染/世界
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    if (message.malformed() != null) {
                        // 畸形批次整份丢弃：客户端会按版本重新要一次（见 ClientSpeakerCache）
                        Log.warn("丢弃一批畸形的方块曲目列表：" + message.malformed());
                        EntityPlayer player = Minecraft.getMinecraft().player;
                        if (player != null) {
                            player.sendMessage(new TextComponentTranslation(
                                "msg.explainstone.state.bad", message.malformed()));
                        }
                        return;
                    }
                    ClientSpeakerCache.acceptList(message);
                }
            });
            return null;
        }
    }
}
