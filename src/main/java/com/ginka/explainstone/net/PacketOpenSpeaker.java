package com.ginka.explainstone.net;

import com.ginka.explainstone.client.gui.SpeakerScreen;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：**这块方块允许你操作**（R5 的入口包，id 15）。
 *
 * <p>为什么由服务端发起（PLAN 4.7）：能改的是服务端数据，打开动作必须先过服务端的
 * 距离与方块类型校验。客户端自己判定等于把"能不能改这块方块"的决定权交给客户端。
 *
 * <p>**0.12.0 起是"简单界面"**：一页到底、只显示服务端目录（{@link SpeakerScreen}）。
 * 完整界面（三模式、候选池、子页面）推到 1.0 之后（PLAN 的 U13），源码存档在 `R5-UI-存档.txt`。
 *
 * <p>id 1 曾是旧界面的同名包（0.8.7 随旧界面删除，**未复用**）；本包从 0.10.0 起用 id 15。
 */
public class PacketOpenSpeaker implements IMessage {

    private long pos;

    public PacketOpenSpeaker() {
    }

    public PacketOpenSpeaker(BlockPos pos) {
        this.pos = pos.toLong();
    }

    public BlockPos getPos() {
        return BlockPos.fromLong(pos);
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        pos = buffer.readLong();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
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
