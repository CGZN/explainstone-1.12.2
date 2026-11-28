package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;

import net.minecraft.client.Minecraft;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

import com.ginka.explainstone.client.audio.PlaybackEngine;
import com.ginka.explainstone.playback.PlaybackState;

/**
 * 服务端 → 客户端：**权威进度**（R6 的 5 秒对账回包，id 21）。
 *
 * <p>只回答"该在哪"，不说"你该怎么办"——分不分区、要不要 seek，由客户端用
 * {@link com.ginka.explainstone.playback.SeekPlan} 自己判（偏差 ≤750ms 只改界面数字，
 * 不重建声源，见决策 W）。
 *
 * <p>{@code seq} 原样带回请求里的那个：客户端只认最后发出的序号，晚到的旧回包直接丢。
 */
public class PacketSyncState implements IMessage {

    private long pos;
    private int seq;
    private byte state;
    private long elapsedMs;
    private long durationMs;
    private int current;
    /** 发包瞬间的服务端世界时间（tick）。 */
    private long serverTick;
    /** 时间轴锚点；客户端用它与 {@code serverTick} 一起判断"是不是还在起播等待期"。 */
    private long anchorTick;
    /** 回显客户端自报的位置，只用于日志排障。 */
    private long clientPosMs;

    public PacketSyncState() {
    }

    public PacketSyncState(BlockPos pos, int seq, PlaybackState state, long elapsedMs,
                           long durationMs, int current, long serverTick, long anchorTick,
                           long clientPosMs) {
        this.pos = pos.toLong();
        this.seq = seq;
        this.state = (byte) (state == null ? PlaybackState.STOPPED.ordinal() : state.ordinal());
        this.elapsedMs = Math.max(0L, elapsedMs);
        this.durationMs = Math.max(0L, durationMs);
        this.current = current;
        this.serverTick = Math.max(0L, serverTick);
        this.anchorTick = Math.max(0L, anchorTick);
        this.clientPosMs = clientPosMs;
    }

    public BlockPos getPos() {
        return BlockPos.fromLong(pos);
    }

    public int getSeq() {
        return seq;
    }

    public PlaybackState getState() {
        return PlaybackState.byOrdinal(state);
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public int getCurrent() {
        return current;
    }

    public long getServerTick() {
        return serverTick;
    }

    public long getAnchorTick() {
        return anchorTick;
    }

    public long getClientPosMs() {
        return clientPosMs;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        pos = buffer.readLong();
        seq = buffer.readInt();
        state = buffer.readByte();
        elapsedMs = buffer.readLong();
        durationMs = buffer.readLong();
        current = buffer.readInt();
        serverTick = buffer.readLong();
        anchorTick = buffer.readLong();
        clientPosMs = buffer.readLong();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeInt(seq);
        buffer.writeByte(state);
        buffer.writeLong(elapsedMs);
        buffer.writeLong(durationMs);
        buffer.writeInt(current);
        buffer.writeLong(serverTick);
        buffer.writeLong(anchorTick);
        buffer.writeLong(clientPosMs);
    }

    public static class Handler implements IMessageHandler<PacketSyncState, IMessage> {

        @Override
        public IMessage onMessage(final PacketSyncState message, MessageContext context) {
            // 对账要碰声源（seek / 重建），必须在客户端主线程
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    PlaybackEngine.acceptSync(message);
                }
            });
            return null;
        }
    }
}
