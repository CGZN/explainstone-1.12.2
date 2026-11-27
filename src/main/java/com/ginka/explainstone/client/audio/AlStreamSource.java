package com.ginka.explainstone.client.audio;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;

import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;

/**
 * 自建 OpenAL 流式音源：队列式喂 buffer，能暂停、能取"播到第几毫秒"。
 *
 * <p>这是 A1（{@code ISound}）做不到的两件事——**暂停保留进度**与**按位置起播**——的实现基础。
 * 播放本身的语义交给 {@link PlaybackEngine}，这里只做三件事：把 PCM 块排进 AL、报告位置、
 * 设置增益与坐标。
 *
 * <p><b>位置怎么算</b>：AL 的 {@code AL_SAMPLE_OFFSET} 只给"当前 buffer 内的偏移"。所以自己维护
 * {@code playedFrames}：每当一个 buffer 被标记为 processed，就把它含的帧数累加进去。位置 =
 * (playedFrames + 当前偏移) / 采样率。这个值就是**玩家真正听到的位置**，进度条读它（决策 E）。
 *
 * <p><b>坐标</b>：用绝对坐标 + {@code AL_ROLLOFF_FACTOR=0}。距离衰减由我们自己算（要乘方块音量
 * 与增益预算，引擎那套曲线对不上），所以只借 AL 的"听者坐标系"来做左右/前后定位。
 *
 * <p>线程：**所有方法都必须在客户端主线程调用**（AL 的 context 不是线程安全的）。
 */
public final class AlStreamSource {

    /** 4 个 buffer 轮转：太少会饿死（卡顿），太多则暂停后还会继续放几百毫秒。 */
    private static final int BUFFER_COUNT = 4;
    /** 兜底上限，防止预算算错把耳朵炸掉。 */
    private static final float MAX_GAIN = 8.0F;

    private final int source;
    private final int[] bufferIds = new int[BUFFER_COUNT];
    private final boolean[] bufferInUse = new boolean[BUFFER_COUNT];
    private final IntBuffer unqueueScratch = BufferUtils.createIntBuffer(1);
    /** 入队用的单元素缓冲：每块都 new 一个会不停产生短命对象。 */
    private final IntBuffer queueScratch = BufferUtils.createIntBuffer(1);
    /** 复用的直接缓冲：{@code alBufferData} 会立刻拷走数据，所以可以重复使用。 */
    private ByteBuffer payloadScratch;

    /** 每个已入队 buffer 的帧数，按入队顺序；unqueue 时同步丢弃。 */
    private final ArrayDeque<Integer> queuedFrames = new ArrayDeque<Integer>();

    private final int format;
    private final int sampleRate;
    private final int bytesPerFrame;

    private long playedFrames;
    private float gain = Float.NaN;
    private boolean paused;
    private boolean disposed;

    public AlStreamSource(int channels, int sampleRate) {
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("只支持单声道或立体声，收到 " + channels);
        }
        this.format = channels == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;
        this.sampleRate = Math.max(1, sampleRate);
        this.bytesPerFrame = channels * 2;

        this.source = AL10.alGenSources();
        IntBuffer ids = BufferUtils.createIntBuffer(BUFFER_COUNT);
        AL10.alGenBuffers(ids);
        for (int i = 0; i < BUFFER_COUNT; i++) {
            bufferIds[i] = ids.get(i);
        }
        AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
        // 距离衰减归我们自己算：这里把引擎的衰减关掉，只保留方位
        AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 0.0F);
        AL10.alSourcef(source, AL10.AL_GAIN, 0.0F);
    }

    /** 还有几个空 buffer 可以喂。 */
    public int freeSlots() {
        if (disposed) {
            return 0;
        }
        int free = 0;
        for (boolean inUse : bufferInUse) {
            if (!inUse) {
                free++;
            }
        }
        return free;
    }

    /**
     * 喂一块 PCM。
     *
     * @return false = 没有空 buffer（调用方下一 tick 再试），不是错误
     */
    public boolean push(byte[] data, int length) {
        if (disposed || data == null || length <= 0) {
            return false;
        }
        int slot = -1;
        for (int i = 0; i < BUFFER_COUNT; i++) {
            if (!bufferInUse[i]) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            return false;
        }

        if (payloadScratch == null || payloadScratch.capacity() < length) {
            payloadScratch = BufferUtils.createByteBuffer(Math.max(length, 64 * 1024));
        }
        payloadScratch.clear();
        payloadScratch.put(data, 0, length);
        payloadScratch.flip();
        AL10.alBufferData(bufferIds[slot], format, payloadScratch, sampleRate);

        queueScratch.clear();
        queueScratch.put(0, bufferIds[slot]);
        AL10.alSourceQueueBuffers(source, queueScratch);

        bufferInUse[slot] = true;
        queuedFrames.add(Integer.valueOf(length / bytesPerFrame));
        return true;
    }

    /**
     * 回收已播完的 buffer（每 tick 调一次）。
     *
     * @return 回收的 buffer 数；>0 时调用方应该立刻补数据，否则会饿
     */
    public int recycle() {
        if (disposed) {
            return 0;
        }
        int processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
        int recycled = 0;
        while (processed-- > 0) {
            unqueueScratch.clear();
            AL10.alSourceUnqueueBuffers(source, unqueueScratch);
            int id = unqueueScratch.get(0);
            int slot = slotOf(id);
            if (slot >= 0) {
                bufferInUse[slot] = false;
            }
            Integer frames = queuedFrames.poll();
            if (frames != null) {
                playedFrames += frames.intValue();
            }
            recycled++;
        }
        return recycled;
    }

    /** 开始/继续发声。 */
    public void play() {
        if (disposed) {
            return;
        }
        paused = false;
        if (AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) != AL10.AL_PLAYING) {
            AL10.alSourcePlay(source);
        }
    }

    /**
     * 暂停（保留位置）。
     *
     * <p>用 AL 的 pause 而不是把增益设 0：后者只是静音，声源还在往前走，暂停十分钟回来就发现
     * 曲子已经播到一半了。
     */
    public void pause() {
        if (disposed || paused) {
            return;
        }
        paused = true;
        AL10.alSourcePause(source);
    }

    /** 0 表示静音但继续走；上限见 {@link #MAX_GAIN}。 */
    public void setGain(float value) {
        if (disposed) {
            return;
        }
        float safe = Math.max(0f, Math.min(MAX_GAIN, value));
        if (!Float.isNaN(gain) && Math.abs(safe - gain) < 1.0E-4f) {
            return;
        }
        gain = safe;
        AL10.alSourcef(source, AL10.AL_GAIN, safe);
    }

    /** 绝对坐标（方块中心）。方位由 AL 的听者坐标系处理，距离衰减已关闭。 */
    public void setPosition(double x, double y, double z) {
        if (disposed) {
            return;
        }
        AL10.alSource3f(source, AL10.AL_POSITION, (float) x, (float) y, (float) z);
    }

    /** 已播位置（毫秒）——这是**听到的位置**，不是服务端算的位置。 */
    public long positionMs() {
        if (disposed) {
            return 0L;
        }
        // AL_SAMPLE_OFFSET 在 AL11 里（AL10 只有字节偏移），但对队列源来说样本偏移才准
        int offset = AL10.alGetSourcei(source, AL11.AL_SAMPLE_OFFSET);
        long frames = playedFrames + Math.max(0, offset);
        return frames * 1000L / sampleRate;
    }

    /** 队列空了且引擎已经停下：这一首在本设备放完了。 */
    public boolean isDrained() {
        return queuedFrames.isEmpty();
    }

    public boolean isStopped() {
        return !disposed && AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) == AL10.AL_STOPPED;
    }

    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        AL10.alSourceStop(source);
        AL10.alSourcei(source, AL10.AL_BUFFER, 0);
        IntBuffer ids = BufferUtils.createIntBuffer(BUFFER_COUNT);
        for (int id : bufferIds) {
            ids.put(id);
        }
        ids.flip();
        AL10.alDeleteBuffers(ids);
        AL10.alDeleteSources(source);
        queuedFrames.clear();
    }

    private int slotOf(int bufferId) {
        for (int i = 0; i < BUFFER_COUNT; i++) {
            if (bufferIds[i] == bufferId) {
                return i;
            }
        }
        return -1;
    }
}
