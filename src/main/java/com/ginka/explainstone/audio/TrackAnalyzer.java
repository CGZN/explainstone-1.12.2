package com.ginka.explainstone.audio;

import java.io.File;

/**
 * 异步的"时长 + 峰值"缓存。
 *
 * <p>解码一首 4 分钟的歌约 0.2–0.8 秒，**绝不能占客户端 tick**；同一个曲目只解一次
 * （几块方块播同一首歌时共享一份结果）。所以这里是"请求一次、之后同步查询"的形状：
 * {@link #request} 丢给后台，{@link #get} 每 tick 轮询。
 *
 * <p>实现必须保证：
 * <ul>
 *   <li>同一个 key 重复 {@link #request} 只做一次实际工作；</li>
 *   <li>失败也记账（{@link #hasFailed}），否则坏文件会被每 tick 重试一遍；</li>
 *   <li>{@link #clear()} 之后，正在解的那几首的结果回来要作废，不能写回缓存。</li>
 * </ul>
 */
public interface TrackAnalyzer {

    /** 已经算好的摘要；还没好（或失败）返回 {@code null}。 */
    TrackAnalysis get(String key);

    boolean hasFailed(String key);

    /** 异步分析。重复调用只会有一次实际工作。 */
    void request(String key, File file);

    /** 整表作废：文件内容换了、目录重扫时用。正在跑的结果会被丢弃。 */
    void clear();

    /**
     * 只作废一个 key（**这一首的文件换了**）。
     *
     * <p>与 {@link #clear()} 的差别很重要：整表作废会让**所有**曲目重新整文件解码一次，
     * 批量下载 20 首就是 20 轮全表重算（峰值扫描是把整首解一遍，CPU 与磁盘读都很实在）。
     * "刚下完这一首"没有任何理由怀疑别的曲子，所以只作废自己那一条。
     *
     * <p>在途结果的作废按 key 记账：不会误伤同一时刻正在解码的其它曲目。
     */
    void invalidate(String key);

    /** 只清失败标记（允许重试），保留已有结果。 */
    void clearFailures();
}
