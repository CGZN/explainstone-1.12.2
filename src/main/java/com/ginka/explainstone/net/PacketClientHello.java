package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;

import com.ginka.explainstone.util.Log;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 客户端 → 服务端：**我进来了，这是我的协议版本**（id 3）。
 *
 * <p>为什么需要它：单向的 {@code ServerHello}（登录时服务端主动发）拿不到"对面是谁"，
 * 服务端就没法判断该不该提醒"你俩版本不一样"。两端各报一次，握手才是双向的。
 *
 * <p><b>版本不一致不做任何拦截</b>：只打日志 + 一条聊天提示。1.12.2 里"客户端与服务端装了
 * 不同版本"本来就是常见状态（玩家更新只更新一侧），断线只会变成一条没头没尾的"连接丢失"。
 * 真正会出问题的地方在具体字段（见各自的 {@code isReadable} 兜底），不在握手这一层。
 */
public class PacketClientHello implements IMessage {

    private int protocolVersion;
    private String modVersion;

    public PacketClientHello() {
    }

    public PacketClientHello(int protocolVersion, String modVersion) {
        this.protocolVersion = protocolVersion;
        this.modVersion = modVersion == null ? "" : modVersion;
    }

    public int getProtocolVersion() {
        return protocolVersion;
    }

    public String getModVersion() {
        return modVersion;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        protocolVersion = buffer.readInt();
        modVersion = ByteBufUtils.readUTF8String(buffer);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(protocolVersion);
        ByteBufUtils.writeUTF8String(buffer, modVersion);
    }

    public static class Handler implements IMessageHandler<PacketClientHello, IMessage> {

        @Override
        public IMessage onMessage(final PacketClientHello message, MessageContext context) {
            final EntityPlayerMP player = context.getServerHandler().player;
            player.getServerWorld().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    handle(player, message);
                }
            });
            return null;
        }

        private static void handle(EntityPlayerMP player, PacketClientHello message) {
            if (Protocol.isCompatible(message.getProtocolVersion())) {
                return;
            }
            // 版本不一致：只说明，不拦截。玩家通常只更新了一侧，断开他会以为是网络问题
            Log.warn("协议版本不一致 player=" + player.getName()
                + " client=" + message.getProtocolVersion() + " server=" + Protocol.PROTOCOL_VERSION
                + " clientMod=" + message.getModVersion());
            player.sendMessage(new TextComponentTranslation("msg.explainstone.version_mismatch",
                String.valueOf(message.getProtocolVersion()),
                String.valueOf(Protocol.PROTOCOL_VERSION),
                message.getModVersion()));
        }
    }
}
