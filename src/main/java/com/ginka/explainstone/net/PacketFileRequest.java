package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.server.AudioStore;
import com.ginka.explainstone.server.ChunkBudget;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 客户端 → 服务端：**要 id 的第 index 片**。id 12（按内容寻址；7 号已退役，不复用）。
 *
 * <p>按片请求而不是"给我整个文件"：一首 5MB 的歌一次发不完（1.12.2 单包上限 32767 字节），
 * 而且分片让客户端能边收边写、断线后从下一片继续。
 *
 * <p><b>为什么从名字换成 id</b>：名字只是别名。同一个文件被管理员改过名，按名字要就会拿不到；
 * 而 id 是内容，改多少名字都对得上。顺带解决了"同名不同内容"——那种情况下按名字根本回答不了
 * "客户端拿到的到底是哪一首"。
 */
public class PacketFileRequest implements IMessage {

    private String id = "";
    private int index;

    public PacketFileRequest() {
    }

    public PacketFileRequest(TrackId id, int index) {
        this.id = id == null ? "" : id.hex();
        this.index = Math.max(0, index);
    }

    /** 解析后的 id；形状不合法返回 null（畸形包不该让服务端去猜）。 */
    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    /** 原始字符串，只用于日志与回绝。 */
    public String rawId() {
        return id;
    }

    public int index() {
        return index;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        id = ByteBufUtils.readUTF8String(buffer);
        index = Math.max(0, buffer.readInt());
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        buffer.writeInt(index);
    }

    public static class Handler implements IMessageHandler<PacketFileRequest, IMessage> {

        @Override
        public IMessage onMessage(final PacketFileRequest message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    TrackId id = message.trackId();
                    if (id == null) {
                        // 畸形 id：明确回一句"没有"，别让客户端干等满 5 秒超时
                        ModNetwork.sendTo(player, PacketFileChunk.missing(message.rawId()));
                        return;
                    }
                    // 读文件是阻塞 IO，而且**每一片都要读一次**（不是"只在该玩家第一次需要这首时"）。
                    // 正常客户端一片一回、一台设备一个在途请求；改过的客户端可以按网络速度刷包，
                    // 所以这里按玩家每 tick 限个数（见 ChunkBudget）。超额**静默丢弃**：
                    // 回一句"没有"会让客户端把这首记成 60 秒内不存在，那是误伤
                    if (!ChunkBudget.allowDownload(player.getUniqueID())) {
                        return;
                    }
                    AudioStore.send(player, id, message.index());
                }
            });
            return null;
        }
    }
}
