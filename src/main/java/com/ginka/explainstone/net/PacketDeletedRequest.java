package com.ginka.explainstone.net;

import com.ginka.explainstone.server.DeletedSync;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 客户端 → 服务端：**把删除账本再给我一份**（id 28）。
 *
 * <p>不带任何字段：账本按玩家无关，问的人只是"我这份可能旧了"。
 *
 * <p>什么时候问（都在客户端，见 {@code DeletedMirror}）：**握手确认服务端会这个包之后**、打开上传页、
 * 点某一行上传、点「重扫本地文件」、{@code /es reload}。10 秒一次的推送是服务端的节奏，
 * 这几种是"我马上要用，不等下一拍"。
 *
 * <p>**请求本身不阻塞界面**：发送在客户端自己的单线程后台里做（{@code DeletedMirror.request}），
 * 主线程只记一个节流时间戳。
 *
 * <p><b>只在服务端说会这个包时才发</b>：老服务端的判别器表里没有 id 28，发过去不是丢包，
 * 是 FML 的 {@code rejectHandshake}（直接掉线）。判断依据是握手包的能力位，见
 * {@link Protocol#FEATURE_DELETED_LIST}。
 */
public class PacketDeletedRequest implements IMessage {

    public PacketDeletedRequest() {
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 没有字段
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        // 没有字段
    }

    public static class Handler implements IMessageHandler<PacketDeletedRequest, IMessage> {

        @Override
        public IMessage onMessage(final PacketDeletedRequest message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            // 回主线程：要读 CatalogStore 的账本（它会 ensureLoaded，可能碰磁盘）
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    DeletedSync.answer(player);
                }
            });
            return null;
        }
    }
}
