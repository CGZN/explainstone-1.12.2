package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;

import com.ginka.explainstone.media.Capability;
import com.ginka.explainstone.media.CatalogFilter;
import com.ginka.explainstone.server.CatalogStore;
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
 * <p><b>3.0.4 起，跨代联机在登录阶段就被 FML 拒掉</b>（{@code acceptableRemoteVersions = [3.0.2,4.0.0)}）：
 * 2.x 与 3.0.0/3.0.1 读不懂 3.0.2+ 的目录包（每条曲目末尾多了 {@code codec} 字节），
 * 硬放进来只会得到"列表空了"这种查不出原因的状态。同一代内（3.0.2–3.0.x）协议号仍然只在
 * 字段语义变化时才 +1，握手这里只负责报差异，不做拦截。
 */
public class PacketClientHello implements IMessage {

    private int protocolVersion;
    private String modVersion;
    /** 能力位（3.0.2 追加；老客户端没有这个字段 → 0 = 只会 Vorbis）。 */
    private int capabilities = Capability.NONE;

    public PacketClientHello() {
    }

    public PacketClientHello(int protocolVersion, String modVersion) {
        this(protocolVersion, modVersion, Capability.CURRENT_CLIENT);
    }

    public PacketClientHello(int protocolVersion, String modVersion, int capabilities) {
        this.protocolVersion = protocolVersion;
        this.modVersion = modVersion == null ? "" : modVersion;
        this.capabilities = capabilities;
    }

    public int getProtocolVersion() {
        return protocolVersion;
    }

    public String getModVersion() {
        return modVersion;
    }

    public int getCapabilities() {
        return capabilities;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        protocolVersion = buffer.readInt();
        modVersion = ByteBufUtils.readUTF8String(buffer);
        // 追加字段：2.x 的包里没有它。读不到就当"什么都不会"——保守默认正是我们要的
        capabilities = buffer.isReadable(4) ? buffer.readInt() : Capability.NONE;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(protocolVersion);
        ByteBufUtils.writeUTF8String(buffer, modVersion);
        buffer.writeInt(capabilities);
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
            int capabilities = message.getCapabilities();
            Log.debug("client hello player=" + player.getName()
                + " protocol=" + message.getProtocolVersion()
                + " caps=" + Capability.describe(capabilities));
            // 3.0.4 起不在这里发"你看不到 N 首"的聊天提示：FML 的版本门槛（`acceptableRemoteVersions`）
            // 已经把 2.x 与 3.0.0/3.0.1 挡在登录之前，而那句提示的 lang 键在老客户端里不存在，
            // 只会把键名原样打出来（用户报的"提示为本地化字符串"）。留一条日志就够了。
            if (!Capability.hasOpus(capabilities)) {
                CatalogStore.ensureScanned();
                int hidden = CatalogFilter.opusCount(CatalogStore.entries());
                Log.debug("client without opus cap player=" + player.getName()
                    + " caps=" + Capability.describe(capabilities) + " hidden=" + hidden);
            }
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
