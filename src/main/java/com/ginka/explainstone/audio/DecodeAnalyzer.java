package com.ginka.explainstone.audio;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.util.Log;

/**
 * {@link TrackAnalyzer} 的实现：后台单线程解码，结果回主线程落表。
 *
 * <p>这个类**不认识 Minecraft**：需要回主线程的地方走构造时注入的 {@link Executor}，
 * "解不开的文件要不要报给校验器"走 {@link FailureListener}。两条策略都由上层给，
 * 音频层只负责解码与记账。
 *
 * <p>为什么要单线程：解码本身就有一份临时峰值内存，并发解多首会叠加；串行化之后任意时刻
 * 最多只有一首在解，代价是六首歌全部拿到峰值要等几秒——这段等待里增益按满量程保守估算
 * （{@code Group#peak}），听感上只是叠加响度还没校准，不影响出声。
 */
public final class DecodeAnalyzer implements TrackAnalyzer {

    /** 解码失败的通知口。回调在 {@link Executor} 那个线程上（客户端 = 主线程）。 */
    public interface FailureListener {
        /**
         * @param corrupt true = 文件内容解不开（该怀疑盘上那份已损坏）；false = 这一版不支持 / 读不出来
         */
        void onAnalyzeFailed(String key, File file, boolean corrupt);
    }

    private final AudioBackend backend;
    private final Executor mainThread;
    private final FailureListener listener;

    private final Map<String, TrackAnalysis> cache = new ConcurrentHashMap<String, TrackAnalysis>();
    private final Set<String> loading = ConcurrentHashMap.newKeySet();
    private final Set<String> failed = ConcurrentHashMap.newKeySet();

    /**
     * 缓存代次：每次 {@link #clear()} 加一。
     *
     * <p>解码在后台线程，clear() 在主线程。没有这个计数时，"clear 之后才解完的那一首"
     * 会把自己写回缓存——/es reload 或下载完成后整表作废的语义直接失效，界面上看到的是旧时长、
     * 旧峰值（于是增益预算按错误素材算）。带上代次就能把"上一代的结果"整批丢掉。
     */
    private volatile int generation;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "explainstone-decode");
            thread.setDaemon(true);
            return thread;
        }
    });

    public DecodeAnalyzer(AudioBackend backend, Executor mainThread, FailureListener listener) {
        this.backend = backend;
        this.mainThread = mainThread;
        this.listener = listener;
    }

    @Override
    public TrackAnalysis get(String key) {
        return cache.get(key);
    }

    @Override
    public boolean hasFailed(String key) {
        return failed.contains(key);
    }

    @Override
    public void request(final String key, final File file) {
        if (cache.containsKey(key) || failed.contains(key) || !loading.add(key)) {
            return;
        }
        final int gen = generation;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                TrackAnalysis analysis = null;
                Exception error = null;
                PcmSource source = null;
                try {
                    source = backend.openPcm(file);
                    analysis = PeakScanner.scan(source);
                } catch (Exception e) {
                    error = e;
                } finally {
                    if (source != null) {
                        source.close();
                    }
                }
                final TrackAnalysis result = analysis;
                final Exception failure = error;
                mainThread.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != generation) {
                            // 解的是"已经被清掉的那一代"的文件：结果作废（loading 也已随 clear 清空）
                            return;
                        }
                        if (result != null) {
                            cache.put(key, result);
                            loading.remove(key);
                            return;
                        }
                        loading.remove(key);
                        failed.add(key);
                        boolean corrupt = isCorrupt(failure);
                        Log.warn("解码失败 name=" + key + " path=" + file.getAbsolutePath()
                            + " corrupt=" + corrupt + " error=" + failure);
                        if (listener != null) {
                            listener.onAnalyzeFailed(key, file, corrupt);
                        }
                    }
                });
            }
        });
    }

    /**
     * 只有"内容坏了"才值得让缓存校验去怀疑盘上那份文件（决策 AQ）。
     *
     * <p>运行时异常 = 解码器在流里撞到不认识的东西，也算内容坏了；{@link AudioException} 按它
     * 自己带的类别判；剩下的（读盘失败）交给下载与校验那条线，别在这里删玩家的文件。
     */
    private static boolean isCorrupt(Exception error) {
        if (error == null) {
            return false;
        }
        if (error instanceof AudioException) {
            return ((AudioException) error).isCorrupt();
        }
        return error instanceof RuntimeException;
    }

    @Override
    public void clearFailures() {
        failed.clear();
    }

    /**
     * 整表作废（`/es reload` 用）。
     *
     * <p>只清失败标记是不够的：同名文件被换掉之后，时长与峰值还留在缓存里，
     * 服务端会继续按旧时长推进曲末。重扫目录时一起清掉，下一轮扫描自然重算。
     */
    @Override
    public void clear() {
        // 先换代次再清表：正在解的那几首回来后会被代次检查挡掉（见 generation 的注释）。
        // loading 也要清，否则 clear 之后同一首的新请求会被"已经在解"挡回去，永远等不到结果。
        generation++;
        cache.clear();
        failed.clear();
        loading.clear();
    }
}
