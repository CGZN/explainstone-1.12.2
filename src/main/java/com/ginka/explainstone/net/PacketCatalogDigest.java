package com.ginka.explainstone.net;

import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.client.ClientCatalog;
import com.ginka.explainstone.media.CatalogBatch;
import com.ginka.explainstone.media.CatalogFilter;
import com.ginka.explainstone.media.Capability;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.server.CatalogStore;
import com.ginka.explainstone.util.Log;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：音频文件列表（id 5）。一个包干三件事，靠 {@link #total} 的取值区分。
 *
 * <table>
 *   <tr><th>{@code total}</th><th>含义</th><th>载荷</th></tr>
 *   <tr><td>{@code >= 0}</td><td>一整批条目，`total` 是全部条数、`offset` 是这一批的起点</td><td>有（id + 名字 + 体积 + 时长 + 编码）</td></tr>
 *   <tr><td>{@link #UNCHANGED}</td><td>版本和你手上的一样，不用更新</td><td>无</td></tr>
 *   <tr><td>{@link #ANNOUNCE}</td><td>"我这有新版本了，来要"（广播用，不推全量）</td><td>无</td></tr>
 * </table>
 *
 * <p><b>为什么广播不直接推全量</b>：十几个玩家各推一份几百条的列表，等于每次补歌都发几百 KB；
 * 而真正落后的可能只有一个客户端。所以广播只发一个版本号，落后的自己带着 `knownVersion` 来问。
 *
 * <p><b>为什么分批</b>：1.12.2 单包上限 32767 字节。条目平均 ~60 字节，580 首就会超——真超了不会报错，
 * 而是被拆包丢掉，表现是"客户端列表缺了一截"，最难查。所以按 24KB 预算主动切，客户端用
 * `offset == 已收条数` 拼回去。
 */
public class PacketCatalogDigest implements IMessage {

    /** 版本未变（回应 `CatalogRequest`）：客户端什么都不用做。 */
    public static final int UNCHANGED = -1;
    /** 有新版本（服务端广播）：客户端应发一次 `CatalogRequest`。 */
    public static final int ANNOUNCE = -2;

    /** 单包载荷预算（字节），低于 32767 留足包头余量。 */
    private static final int MAX_PAYLOAD = 24 * 1024;
    /** 单包条目数硬上限，防止有人构造超长包。 */
    private static final int MAX_ENTRIES_PER_PACKET = 512;

    private int version;
    private int total;
    private int offset;
    private List<TrackEntry> entries = Collections.emptyList();

    public PacketCatalogDigest() {
    }

    private PacketCatalogDigest(int version, int total, int offset, List<TrackEntry> entries) {
        this.version = version;
        this.total = total;
        this.offset = offset;
        this.entries = entries == null ? Collections.<TrackEntry>emptyList() : entries;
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

    public List<TrackEntry> entries() {
        return entries;
    }

    // ------------------------------------------------------------------ 发送端

    /** 通知这个玩家"有新版本"，不带载荷。 */
    public static void announce(EntityPlayerMP player) {
        CatalogStore.ensureScanned();
        if (!CatalogStore.isTrusted()) {
            // 基线不可信：连"有新版本"都不要喊（版本此刻是 0，喊了只会把客户端引得白问一趟，
            // 见 sendCatalog 那段注释）。恢复可信后第一次恢复登记会把 dirty 置上，那时才通告
            return;
        }
        ModNetwork.sendTo(player, new PacketCatalogDigest(CatalogStore.version(), ANNOUNCE, 0, null));
    }

    /**
     * 回应一次请求：版本相同只回"没变"，不同就把**这个客户端看得见的**列表分批发完。
     *
     * <p>过滤在这里、不在客户端：读不懂 {@code codec} 的客户端，发下去只会得到"看得到点不开"。
     * 规则本身在 {@link CatalogFilter}（纯逻辑 + 单测），这里只负责"藏了几首"落一行日志。
     *
     * @param knownVersion 客户端手上的版本；不知道时传 {@code Integer.MIN_VALUE}
     * @param capabilities 客户端能力位（{@link Capability}）；老客户端的请求读不到 → 0 → 藏起 Opus
     */
    public static void sendCatalog(EntityPlayerMP player, int knownVersion, int capabilities) {
        CatalogStore.ensureScanned();
        if (!CatalogStore.isTrusted()) {
            // **基线不可信时没有"可信的目录"**。这时内存里的表是空的（或只有半份），
            // 但"空"不等于"服务端真的没有歌"：发给客户端会把方块列表里的每一首都标成
            // "已不在目录"，而服务端 5 秒后重读一次，下一秒可能又是另一份。
            //
            // 回"你手上就是最新的"（UNCHANGED）：客户端保留它已经拿到的那份列表，什么都不改。
            // 从没拿到过列表的客户端会保持"未知"，每 40 tick 再问一次——界面显示"服务端目录
            // 暂不可用"，管理员据此去处理索引（/explainstone adopt 或放回备份）。
            ModNetwork.sendTo(player,
                new PacketCatalogDigest(CatalogStore.version(), UNCHANGED, 0, null));
            return;
        }
        int version = CatalogStore.version();
        if (version == knownVersion) {
            ModNetwork.sendTo(player, new PacketCatalogDigest(version, UNCHANGED, 0, null));
            return;
        }
        List<TrackEntry> catalog = CatalogStore.entries();
        List<TrackEntry> all = CatalogFilter.visible(catalog, capabilities);
        int hidden = CatalogFilter.hiddenCount(catalog, capabilities);
        if (hidden > 0) {
            // 每次请求都打一行会刷屏：只在"藏了东西"时说清是谁、为什么（字段名 ASCII，见附录 C.34）
            Log.debug("catalog filter player=" + player.getName() + " caps="
                + Capability.describe(capabilities) + " hidden=" + hidden
                + " visible=" + all.size() + "/" + catalog.size());
        }
        if (all.isEmpty()) {
            ModNetwork.sendTo(player, new PacketCatalogDigest(version, 0, 0, null));
            return;
        }
        // 切分规则在 CatalogBatch（纯逻辑 + 单测）：保证不重不漏，且"单条超预算也必须单独发"
        long[] costs = new long[all.size()];
        for (int i = 0; i < all.size(); i++) {
            costs[i] = entryCost(all.get(i));
        }
        for (int[] batch : CatalogBatch.plan(costs, MAX_PAYLOAD, MAX_ENTRIES_PER_PACKET)) {
            ModNetwork.sendTo(player, new PacketCatalogDigest(version, all.size(), batch[0],
                all.subList(batch[0], batch[1])));
        }
    }

    /** 线上是序号；越界（对方乱写）按 Vorbis，不整批作废——这一条不承载任何安全语义。 */
    private static Codec codecOf(byte ordinal) {
        Codec[] values = Codec.values();
        int index = ordinal & 0xFF;
        return index < values.length ? values[index] : Codec.VORBIS;
    }

    private static int entryCost(TrackEntry entry) {
        // id 与名字都用 UTF-8 写（各带 4 字节长度前缀），再加大小与时长两个 long。
        // id 固定 40 字符 = 44 字节，是最容易漏算的一项——漏了批次就会真的超预算。
        // codec 占一个字节：漏算它，边界批次就会真的超预算
        return (4 + TrackId.HEX_LENGTH) + 4
            + entry.name().getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 8 + 8 + 1;
    }

    // ------------------------------------------------------------------ 序列化

    @Override
    public void fromBytes(ByteBuf buffer) {
        version = buffer.readInt();
        total = buffer.readInt();
        offset = Math.max(0, buffer.readInt());
        int count = buffer.readInt();
        if (count <= 0) {
            // 两种正常情况都走这里：版本通告（total<0）与**空列表**（total==0）。
            // 只有"声称有条目却一个都没给"才是畸形包，退化成"来要一次"。
            entries = Collections.emptyList();
            if (total > 0) {
                total = ANNOUNCE;
            }
            return;
        }
        if (count > MAX_ENTRIES_PER_PACKET) {
            entries = Collections.emptyList();
            total = ANNOUNCE;
            return;
        }
        List<TrackEntry> read = new java.util.ArrayList<TrackEntry>(count);
        for (int i = 0; i < count; i++) {
            TrackId id = TrackId.parseOrNull(ByteBufUtils.readUTF8String(buffer));
            String name = ByteBufUtils.readUTF8String(buffer);
            long size = buffer.readLong();
            // 时长：服务端不解码，上传方补报之前恒为 0（之后会把它写进索引）
            long durationMs = buffer.readLong();
            // 末尾的可选字节：读不到按 Vorbis（早期曲目都是 Vorbis）
            Codec codec = buffer.isReadable(1) ? codecOf(buffer.readByte()) : Codec.VORBIS;
            if (id == null || name == null || name.isEmpty() || size < 0L || durationMs < 0L) {
                // 任何一条不合法就整批作废：半个列表比没列表更难查（与 CatalogAssembler 同一条原则）
                entries = Collections.emptyList();
                total = ANNOUNCE;
                return;
            }
            read.add(new TrackEntry(id, name, size, durationMs, codec));
        }
        entries = read;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(version);
        buffer.writeInt(total);
        buffer.writeInt(offset);
        buffer.writeInt(entries.size());
        for (TrackEntry entry : entries) {
            ByteBufUtils.writeUTF8String(buffer, entry.id().hex());
            ByteBufUtils.writeUTF8String(buffer, entry.name());
            buffer.writeLong(entry.sizeBytes());
            buffer.writeLong(entry.durationMs());
            buffer.writeByte(entry.codec().ordinal());
        }
    }

    public static class Handler implements IMessageHandler<PacketCatalogDigest, IMessage> {

        @Override
        public IMessage onMessage(final PacketCatalogDigest message, MessageContext context) {
            // 落到客户端主线程再写缓存/触发重扫：接受方要碰引擎与日志
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    ClientCatalog.accept(message);
                }
            });
            return null;
        }
    }
}
