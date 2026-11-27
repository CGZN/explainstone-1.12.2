package com.ginka.explainstone.client.audio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 一首曲目的**流式**音源：后台线程解码，客户端线程按需取块。
 *
 * <p>为什么要有后台线程：JOrbis 解码一块 16KB 的立体声约 3–6ms。放在客户端 tick 里做，
 * 一首歌 5 分钟就是每 tick 都在给音频"交税"，FPS 会抖。这里是"解码线程只管产出，AL 只负责取"，
 * 两边通过一个容量 4 的队列解耦（约 370ms 的缓冲）。
 *
 * <p><b>seek = 重开文件 + 解码丢弃</b>（不是字节跳转）：OGG 的 granulepos 跳页能做，但需要
 * 一套额外的页索引；而"解码丢弃"实现简单、行为确定，5 分钟曲子跳到 3 分钟只要 0.1–0.3 秒。
 * 若 R2 实测超过 0.3 秒（见 PLAN 5.6），再考虑跳页——先量再优化。
 *
 * <p>缓冲只用 64KB 队列 + 一块 16KB 暂存：**绝不整段常驻 PCM**（0.7.0 的 53MB/首就是这么来的）。
 */
public final class OggStream {

    /**
     * 一块的大小：44100Hz 立体声 16bit 下约 93ms。
     *
     * <p>和 AL 的 4 个 buffer 配合，最多预存约 370ms；再大就"点了暂停还有半秒声音"。
     */
    public static final int CHUNK_BYTES = 16 * 1024;

    /** 队列容量：4 块 ≈ 370ms 缓冲。够吸收一次 GC 停顿，又不会让暂停拖泥带水。 */
    private static final int QUEUE_CAPACITY = 4;

    private final File file;
    private final byte[] ogg;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(QUEUE_CAPACITY);
    private final Thread worker;

    private volatile boolean closed;
    private volatile boolean finished;

    private final int channels;
    private final int sampleRate;

    /**
     * @param startMs 从第几毫秒开始播（晚到/重连/续播都走这里，等价于一次 seek）
     */
    public OggStream(File file, long startMs) throws IOException {
        this.file = file;
        this.ogg = Files.readAllBytes(file.toPath());
        VorbisStreamReader probe = new VorbisStreamReader(ogg);
        this.channels = probe.channels;
        this.sampleRate = probe.sampleRate;

        final long initial = Math.max(0L, startMs);
        this.worker = new Thread(new Runnable() {
            @Override
            public void run() {
                decodeLoop(initial);
            }
        }, "explainstone-stream-" + file.getName());
        this.worker.setDaemon(true);
        this.worker.start();
    }

    public OggStream(File file) throws IOException {
        this(file, 0L);
    }

    public int channels() {
        return channels;
    }

    public int sampleRate() {
        return sampleRate;
    }

    /** 一整块才能播（AL 需要知道长度），所以这里返回 null 表示"暂时没有"。 */
    public byte[] pollChunk() {
        return queue.poll();
    }

    public boolean isFinished() {
        return finished;
    }

    public void close() {
        closed = true;
        worker.interrupt();
        queue.clear();
    }

    private void decodeLoop(long initialMs) {
        VorbisStreamReader reader;
        try {
            reader = new VorbisStreamReader(ogg);
        } catch (IOException e) {
            finished = true;
            return;
        }
        skipTo(reader, initialMs);

        while (!closed) {
            byte[] chunk = new byte[CHUNK_BYTES];
            int length;
            try {
                length = reader.read(chunk);
            } catch (RuntimeException e) {
                // 解码中途损坏：当作播完，不要把异常抛到客户端线程
                finished = true;
                return;
            }
            if (length < 0) {
                finished = true;
                return;
            }
            if (length < CHUNK_BYTES) {
                chunk = Arrays.copyOf(chunk, length);
            }
            try {
                queue.put(chunk);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * 解码丢弃到目标位置。
     *
     * <p>精度就是一块（约 93ms）：跳到 83.4 秒可能实际从 83.37 秒开始。
     * 对"和别人对齐"来说足够——服务端的年龄本身也只有 50ms 粒度。
     */
    private void skipTo(VorbisStreamReader reader, long targetMs) {
        if (targetMs <= 0L) {
            return;
        }
        byte[] scratch = new byte[CHUNK_BYTES];
        while (!closed && reader.positionMs() < targetMs) {
            int read = reader.read(scratch);
            if (read < 0) {
                finished = true;
                return;
            }
        }
    }

    @Override
    public String toString() {
        return "OggStream{" + file.getName() + ", " + sampleRate + "Hz/" + channels + "ch}";
    }
}
