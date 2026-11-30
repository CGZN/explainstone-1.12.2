package com.ginka.explainstone.net;

import com.ginka.explainstone.client.gui.SpeakerScreen;
import com.ginka.explainstone.util.Log;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：**这块方块允许你操作**（入口包，id 15）。
 *
 * <p>为什么由服务端发起（PLAN 4.7）：能改的是服务端数据，打开动作必须先过服务端的
 * 距离与方块类型校验。客户端自己判定等于把"能不能改这块方块"的决定权交给客户端。
 *
 * <p>**0.12.0 起是"简单界面"**：一页到底、只显示服务端目录（{@link SpeakerScreen}）。
 * 完整界面（三模式、候选池、子页面）推到 1.0 之后（PLAN 的 U13），源码存档在 `R5-UI-存档.txt`。
 *
 * <p>id 1 曾是旧界面的同名包（0.8.7 随旧界面删除，**未复用**）；本包从 0.10.0 起用 id 15。
 *
 * <p><b>补 {@code source}</b>：入口有两类（右键方块 / 手持物品）。字段追加在末尾，
 * 读端用 {@code isReadable(1)} 兜底——老服务端发的包读不到就当 {@code BLOCK}，正好是它唯一
 * 会发的值。服务端侧统一走 {@link #sendEntry}，拒收规则只写在那一处。
 */
public class PacketOpenSpeaker implements IMessage {

    private long pos;
    /** 入口来源，见 {@link Protocol#SOURCE_BLOCK} / {@link Protocol#SOURCE_ITEM}。 */
    private byte source = Protocol.SOURCE_BLOCK;

    public PacketOpenSpeaker() {
    }

    public PacketOpenSpeaker(BlockPos pos) {
        this(pos, Protocol.SOURCE_BLOCK);
    }

    public PacketOpenSpeaker(BlockPos pos, byte source) {
        this.pos = pos.toLong();
        this.source = source;
    }

    public BlockPos getPos() {
        return BlockPos.fromLong(pos);
    }

    public byte getSource() {
        return source;
    }

    /**
     * 服务端唯一允许发入口包的地方。**拒收规则只有这一份**（PLAN §4.8 的「操作入口」）。
     *
     * <p>为什么要在发送前拦：{@code source} 决定界面之后要按哪套规则校验（方块看距离，
     * 物品看主手）。物品本体还没做（U10），此时放一个 {@code ITEM} 的入口出去，客户端会开出
     * 一个"看起来能用、其实后端起不到作用"的界面——宁可不开，并留一行日志。
     *
     * @return 是否真的把包发了出去
     */
    public static boolean sendEntry(EntityPlayerMP player, BlockPos pos, byte source) {
        if (!Protocol.isSourceImplemented(source)) {
            Log.warn("入口拒收 player=" + player.getName()
                + " pos=" + pos + " source=" + Protocol.nameOfSource(source)
                + " reason=source-not-implemented");
            player.sendMessage(new TextComponentTranslation("msg.explainstone.entry_disabled"));
            return false;
        }
        ModNetwork.sendTo(player, new PacketOpenSpeaker(pos, source));
        return true;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        pos = buffer.readLong();
        source = buffer.isReadable(1) ? buffer.readByte() : Protocol.SOURCE_BLOCK;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeByte(source);
    }

    public static class Handler implements IMessageHandler<PacketOpenSpeaker, IMessage> {

        @Override
        public IMessage onMessage(final PacketOpenSpeaker message, MessageContext context) {
            // 开界面必须回到客户端主线程：displayGuiScreen 会碰渲染与输入队列
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    Minecraft minecraft = Minecraft.getMinecraft();
                    // 已经开着同一个方块的界面就别重开（右键连点会反复 initGui、丢掉输入框焦点）
                    if (minecraft.currentScreen instanceof SpeakerScreen
                        && ((SpeakerScreen) minecraft.currentScreen).pos().equals(message.getPos())) {
                        return;
                    }
                    minecraft.displayGuiScreen(new SpeakerScreen(message.getPos()));
                }
            });
            return null;
        }
    }
}
