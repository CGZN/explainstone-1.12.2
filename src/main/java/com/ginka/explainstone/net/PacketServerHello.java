package com.ginka.explainstone.net;

import com.ginka.explainstone.client.ClientSession;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：**你是谁、你算不算管理员、这段时间的状态归谁管**（id 4）。
 *
 * <p>三样东西：
 * <ul>
 *   <li>{@code protocolVersion}：服务端的协议版本，与 {@link PacketClientHello} 对得上才算同代；</li>
 *   <li>{@code opLevel}：0–4 的权限等级，{@code >= 2} 算 OP（与 {@code canUseCommand(2, …)} 同口径）；</li>
 *   <li>{@code sessionId}：{@link Protocol#SESSION_NONE} = 跟着方块；{@link Protocol#SESSION_GLOBAL}
 *       = 全服会话。<b>目前只让这个值能被表达</b>，服务端目前一律发 {@code SESSION_NONE}，
 *       全服会话的方块与命令随 U14 到 1.0 之后。</li>
 *   <li>{@code features}（追加字段）：服务端会哪些可选包，见 {@link Protocol#FEATURE_DELETED_LIST}。
 *       **它决定客户端敢不敢发 id 28**——老服务端不认识那个 id，发过去会被 FML 直接断开。</li>
 * </ul>
 *
 * <p>客户端<b>不做任何权限判断</b>：OP 位只用来决定界面里"管理员区"要不要画出来。真正拦人的
 * 永远是服务端——见 PLAN §4.8「操作入口」。
 */
public class PacketServerHello implements IMessage {

    private int protocolVersion;
    private int opLevel;
    private int sessionId;
    /**
     * 能力位（追加字段）：服务端会哪些"可选包"。
     *
     * <p>老服务端的包里没有这一段，读不到就按 0——**保守默认**恰好是"什么都没说"，
     * 于是客户端不会去发它不认识的包（老服务端的判别器表里没有 id 28，发过去等于自杀，
     * 见 {@link Protocol#FEATURE_DELETED_LIST}）。
     */
    private int features;

    public PacketServerHello() {
    }

    public PacketServerHello(int protocolVersion, int opLevel, int sessionId) {
        this(protocolVersion, opLevel, sessionId, Protocol.SERVER_FEATURES);
    }

    public PacketServerHello(int protocolVersion, int opLevel, int sessionId, int features) {
        this.protocolVersion = protocolVersion;
        this.opLevel = clampLevel(opLevel);
        this.sessionId = sessionId;
        this.features = features;
    }

    public int getProtocolVersion() {
        return protocolVersion;
    }

    public int getOpLevel() {
        return opLevel;
    }

    public int getSessionId() {
        return sessionId;
    }

    /** 服务端声明的能力位；老服务端为 0。 */
    public int getFeatures() {
        return features;
    }

    /** 服务端会不会这一项。 */
    public boolean hasFeature(int feature) {
        return (features & feature) != 0;
    }

    /** OP 的判据与命令层一致：等级 2（{@code canUseCommand(2, …)}）及以上。 */
    public boolean isOp() {
        return opLevel >= 2;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        protocolVersion = buffer.readInt();
        opLevel = clampLevel(buffer.readInt());
        sessionId = buffer.readInt();
        // 追加字段：4.2.3 之前的服务端没有它，读不到就当"什么都不会"
        features = buffer.isReadable(4) ? buffer.readInt() : 0;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(protocolVersion);
        buffer.writeInt(opLevel);
        buffer.writeInt(sessionId);
        buffer.writeInt(features);
    }

    /** 等级只有 0–4；坏包给的怪值一律夹回 0，避免"负数等级也算 OP"这类荒唐判定。 */
    private static int clampLevel(int level) {
        if (level < 0) {
            return 0;
        }
        return Math.min(level, 4);
    }

    public static class Handler implements IMessageHandler<PacketServerHello, IMessage> {

        @Override
        public IMessage onMessage(final PacketServerHello message, MessageContext context) {
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    ClientSession.accept(message);
                }
            });
            return null;
        }
    }
}
