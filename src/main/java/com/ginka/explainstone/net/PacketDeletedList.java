package com.ginka.explainstone.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.client.DeletedMirror;
import com.ginka.explainstone.logic.DeletedView;
import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：**删除账本的简表**（id 27）。只有内容 sha1，**没有名字**。
 *
 * <p>为什么要下发：服务端知道"这首删过"，客户端不知道——于是玩家把同一份文件再传一遍，
 * 服务端要么直接收下（复活了管理员刚删的歌），要么一句提示都没有。上传前的第一道比对要靠这份表
 * （决策 AR）。
 *
 * <p><b>整份替换，不做增量</b>：账本的语义是"当前删过哪些"，增量包一旦丢一个就永久对不上；
 * 整份最大 512 条 × 40 位十六进制 ≈ 21 KB，一个包发得下（1.12.2 上限 32 KB）。
 * 服务端每 10 秒比一次版本、变了才推（{@link DeletedSync}），所以稳态下这条通道是安静的。
 *
 * <p>客户端只读它、不落盘：换服即作废（AR 的作用域：A 服删过不代表 B 服删过）。
 *
 * <p><b>只发给要过它的客户端</b>：没注册这个 id 的老客户端收到它会被 FML 的
 * {@code rejectHandshake} 断开，所以服务端等客户端先发 {@link PacketDeletedRequest} 才记进推送名单
 * （见 {@code DeletedSync}）。
 */
public class PacketDeletedList implements IMessage {

    private int version = -1;
    private List<TrackId> ids = Collections.emptyList();

    public PacketDeletedList() {
    }

    private PacketDeletedList(int version, List<TrackId> ids) {
        this.version = version;
        this.ids = ids == null ? Collections.<TrackId>emptyList() : ids;
    }

    /** 把整份账本发给一个玩家（登录、应答请求、10 秒推送都走这里）。 */
    public static void sendTo(EntityPlayerMP player, int version, List<TrackId> ids) {
        if (player == null) {
            return;
        }
        ModNetwork.sendTo(player, new PacketDeletedList(version, ids));
    }

    public int version() {
        return version;
    }

    public List<TrackId> ids() {
        return ids;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        version = buffer.readInt();
        int count = buffer.readInt();
        if (count <= 0) {
            ids = Collections.emptyList();
            return;
        }
        if (count > DeletedView.MAX_IDS) {
            // 超出上限的包不可能是我们发的：整份丢掉，客户端保留手上那份（比"收半份"安全）
            ids = Collections.emptyList();
            version = -1;
            return;
        }
        List<TrackId> read = new ArrayList<TrackId>(count);
        for (int i = 0; i < count; i++) {
            TrackId id = TrackId.parseOrNull(ByteBufUtils.readUTF8String(buffer));
            if (id != null) {
                read.add(id);
            }
        }
        ids = read;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(version);
        buffer.writeInt(ids.size());
        for (TrackId id : ids) {
            ByteBufUtils.writeUTF8String(buffer, id.hex());
        }
    }

    public static class Handler implements IMessageHandler<PacketDeletedList, IMessage> {

        @Override
        public IMessage onMessage(final PacketDeletedList message, MessageContext context) {
            if (message.version < 0) {
                return null;
            }
            // 集合是写时复制的：换引用这一下很便宜，但仍回主线程，免得与"换服时 reset"抢
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    DeletedMirror.accept(message.version, message.ids());
                }
            });
            return null;
        }
    }
}
