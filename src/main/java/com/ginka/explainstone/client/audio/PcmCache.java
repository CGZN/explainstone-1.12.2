package com.ginka.explainstone.client.audio;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.client.CacheVerifier;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;

/**
 * 曲目元信息缓存（时长 + 峰值）。
 *
 * <p>解码在后台线程做（{@code PeakScanner} 是 CPU 活，绝不能占客户端 tick），
 * 解完再把结果丢回客户端线程。同一个曲目只解一次——多个方块播同一首歌时共享同一份结果。
 *
 * <p><b>0.8.0 起只缓存"摘要"，样本一个字节都不留</b>：播放由 {@link OggStream} 自己流式解码，
 * 增益预算要 {@link PcmData#peak}，曲末推进要 {@link PcmData#seconds()}。
 * 0.7.0 把整段 PCM 常驻在缓存里（53MB/首）是当时的头号内存事故。
 *
 * <p>扫描本身也改成流式（{@link PeakScanner}）：以前"整段解码再丢弃"的峰值内存同样是 53MB，
 * 现在只有一块 16KB。
 */
public final class PcmCache {

    private static final Map<String, PcmData> CACHE = new ConcurrentHashMap<>();
    private static final Set<String> LOADING = ConcurrentHashMap.newKeySet();
    private static final Set<String> FAILED = ConcurrentHashMap.newKeySet();
    /**
     * 缓存代次：每次 {@link #clear()} 加一。
     *
     * <p>解码在后台线程，clear() 在客户端线程。没有这个计数时，"clear 之后才解完的那一首"
     * 会把自己写回缓存——/es reload 或下载完成后整表作废的语义直接失效，界面上看到的是旧时长、
     * 旧峰值（于是增益预算按错误素材算）。带上代次就能把"上一代的结果"整批丢掉。
     */
    private static volatile int generation;
    /**
     * 单线程解码。
     *
     * <p>解码过程本身就有一份"整段 PCM"的临时峰值内存（{@code ByteArrayOutputStream} 扩容 +
     * {@code toByteArray()} 再拷一份），并发解多首会把这些临时峰值叠加起来。串行化之后
     * 任意时刻最多只有一首在解，代价是六首歌全部拿到峰值要等几秒——这段等待里增益按满量程
     * 保守估算（{@code Group#peak}），听感上只是叠加响度还没校准，不影响出声。
     */
    private static final ExecutorService WORKER =
        Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "explainstone-decode");
                thread.setDaemon(true);
                return thread;
            }
        });

    private PcmCache() {
    }

    /** 已解码的 PCM；还没好（或解码失败）时返回 null。 */
    public static PcmData get(String key) {
        return CACHE.get(key);
    }

    public static boolean hasFailed(String key) {
        return FAILED.contains(key);
    }

    /** 异步解码，重复调用只会有一次实际工作。 */
    public static void request(final String key, final File file) {
        if (CACHE.containsKey(key) || FAILED.contains(key) || !LOADING.add(key)) {
            return;
        }
        final int gen = generation;
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final PcmData pcm = PeakScanner.scan(file);
                    Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != generation) {
                                // 解的是"已经被清掉的那一代"的文件：结果作废（LOADING 也已随 clear 清空）
                                return;
                            }
                            CACHE.put(key, pcm);
                            LOADING.remove(key);
                        }
                    });
                } catch (final Exception e) {
                    if (gen != generation) {
                        return;
                    }
                    LOADING.remove(key);
                    FAILED.add(key);
                    Log.warn("解码失败 " + file.getAbsolutePath() + ": " + e);
                    // 缓存里的文件解不开，多半是内容已经不是它该有的那份（决策 AQ）：
                    // 让校验器在后台算一遍 sha1，不符就删掉重下。
                    // **必须回主线程**：suspect() 读 ClientCatalog 的 name→id 表、写 VERIFIED/RUNNING，
                    // 那些都是客户端线程独占的状态（这里是解码线程）。
                    Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                        @Override
                        public void run() {
                            if (gen == generation) {
                                CacheVerifier.suspect(key, file);
                            }
                        }
                    });
                }
            }
        });
    }

    /** 目录内容变了（新增/删除曲目）时清掉失败标记，允许重试。 */
    public static void clearFailures() {
        FAILED.clear();
    }

    /**
     * 整表作废（`/es reload` 用）。
     *
     * <p>只清失败标记是不够的：同名文件被换掉之后，时长与峰值还留在缓存里，
     * 服务端会继续按旧时长推进曲末。重扫目录时一起清掉，下一轮流式扫描自然重算。
     */
    public static void clear() {
        // 先换代次再清表：正在解的那几首回来后会被代次检查挡掉（见 generation 的注释）。
        // LOADING 也要清，否则 clear 之后同一首的新请求会被"已经在解"挡回去，永远等不到结果。
        generation++;
        CACHE.clear();
        FAILED.clear();
        LOADING.clear();
    }
}
