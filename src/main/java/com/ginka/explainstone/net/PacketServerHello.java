package com.ginka.explainstone.net;

import com.ginka.explainstone.client.ClientSession;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：**你是谁、你算不算管理员、这段时间的状态归谁管**（R6 批 3，id 4）。
 *
 * <p>三样东西：
 * <ul>
 *   <li>{@code protocolVersion}：服务端的协议版本，与 {@link PacketClientHello} 对得上才算同代；</li>
 *   <li>{@code opLevel}：0–4 的权限等级，{@code >= 2} 算 OP（与 {@code canUseCommand(2, …)} 同口径）；</li>
 *   <li>{@code sessionId}：{@link Protocol#SESSION_NONE} = 跟着方块；{@link Protocol#SESSION_GLOBAL}
 *       = 全服会话。<b>R6 只让这个值能被表达</b>，服务端目前一律发 {@code SESSION_NONE}，
 *       全服会话的方块与命令随 U14 到 1.0 之后。</li>
 * </ul>
 *
 * <p>客户端<b>不做任何权限判断</b>：OP 位只用来决定界面里"管理员区"要不要画出来。真正拦人的
 * 永远是服务端——见 PLAN §4.8「操作入口」。
 */
public class PacketServerHello implements IMessage {

    private int protocolVersion;
    private int opLevel;
    private int sessionId;

    public PacketServerHello() {
    }

    public PacketServerHello(int protocolVersion, int opLevel, int sessionId) {
        this.protocolVersion = protocolVersion;
        this.opLevel = clampLevel(opLevel);
        this.sessionId = sessionId;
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

    /** OP 的判据与命令层一致：等级 2（{@code canUseCommand(2, …)}）及以上。 */
    public boolean isOp() {
        return opLevel >= 2;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        protocolVersion = buffer.readInt();
        opLevel = clampLevel(buffer.readInt());
        sessionId = buffer.readInt();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(protocolVersion);
        buffer.writeInt(opLevel);
        buffer.writeInt(sessionId);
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
