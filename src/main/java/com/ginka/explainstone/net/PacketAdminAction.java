package com.ginka.explainstone.net;

import com.ginka.explainstone.server.AdminService;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 客户端 → 服务端：**执行一个管理动作**（id 25）。
 *
 * <p>为什么不直接让客户端发一条 {@code /explainstone server …} 聊天命令：装了本模组的客户端会先
 * 被自己的 {@code ClientCommandHandler} 拦住，那条命令根本到不了服务端；把参数翻译成动作、走本模组
 * 通道，才能保证"带模组的客户端"与"控制台"落到同一个裁决入口（{@code AdminService}）。
 *
 * <p>包里**没有权限字段**，也永远不要加：等级由服务端按发送者现查。客户端能声明的只有"我想做什么"，
 * "我能不能做"必须由服务端回答。
 *
 * <p><b>{@code target} 是可选尾字段</b>（U7 的 {@code delete <名字>}）：老客户端发来的包只有两个
 * 字符串，读到第二个就没了，{@code target} 留空 —— 于是 {@code delete} 因"缺参数"被拒，
 * 不会误删任何东西。这样不用抬 {@code PROTOCOL_VERSION}，也不会破坏 4.0.x 的互连。
 *
 * <p>回话不走网络包：{@code AdminService} 直接给发送者发一条可翻译的聊天消息，服务端构造、客户端
 * 按自己的语言渲染。
 */
public class PacketAdminAction implements IMessage {

    private String actionId = "";
    /** 动作参数（眼下只有 delete 用：曲目名）；空串 = 没给。 */
    private String target = "";

    public PacketAdminAction() {
    }

    public PacketAdminAction(String actionId, String target) {
        this.actionId = actionId == null ? "" : actionId;
        this.target = target == null ? "" : target;
    }

    public String actionId() {
        return actionId;
    }

    public String target() {
        return target;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        actionId = readString(buffer);
        // 老客户端的包到这里已经读完：readString 会回空串，delete 于是被当成"没给名字"
        target = readString(buffer);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, actionId);
        ByteBufUtils.writeUTF8String(buffer, target);
    }

    /** 读不出来就给空串：动作名空 → {@code AdminService} 回"未知动作"，不静默成功。 */
    private static String readString(ByteBuf buffer) {
        if (!buffer.isReadable()) {
            return "";
        }
        try {
            return ByteBufUtils.readUTF8String(buffer);
        } catch (RuntimeException e) {
            return "";
        }
    }

    public static class Handler implements IMessageHandler<PacketAdminAction, IMessage> {

        @Override
        public IMessage onMessage(final PacketAdminAction message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            // 主线程：动作会读写目录、发聊天消息
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    String target = message.target();
                    AdminService.run(player, message.actionId(),
                        target.isEmpty() ? new String[0] : new String[]{target});
                }
            });
            return null;
        }
    }
}
