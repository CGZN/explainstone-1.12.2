package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.client.audio.PcmCache;
import com.ginka.explainstone.client.audio.PlaybackEngine;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;

import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 缓存文件是不是它自己（决策 AQ）：{@code cache/<sha1>.ogg} 里躺的必须是 sha1 对得上的那份内容。
 *
 * <p><b>为什么不在播放路径上校验</b>：引擎每 tick 都要拿一次文件，30MB 的曲子算一遍 sha1
 * 是几十到上百毫秒，等于每帧卡一次。所以平时不校验，只在两种情况下做——
 * <ol>
 *   <li>{@link #suspect}：已经在怀疑这份文件（解码失败、打开失败、{@code /es reload}）；</li>
 *   <li>{@link #audit}：玩家明确要求"全部缓存"时，把已存在的文件逐个算一遍。</li>
 * </ol>
 *
 * <p><b>为什么要真的删文件</b>：坏文件留在原地，{@code TrackLibrary.hasCached()} 永远为真，
 * 于是"去要一份"的路永久短路——表现就是这一首在整台机器上永远没声，也永远不自愈。
 * 删掉 + {@link FileFetcher#refetch(String)} 是唯一的出口。
 *
 * <p>线程：算哈希在后台（自己一条 daemon 线程），删文件、重取、回调都回主线程。
 */
@SideOnly(Side.CLIENT)
public final class CacheVerifier {

    /** 校验结束的通知（主线程回调）。 */
    public interface Result {
        /**
         * @param ok {@code true} = 内容与 id 对得上；{@code false} = 对不上或读不了。
         *           **读不了**时文件不会被删（可能是被占用），调用方不要据此重下。
         */
        void onVerified(boolean ok);
    }

    /** 本会话里已确认对得上的 id：同一份文件不重复算。 */
    private static final Set<TrackId> VERIFIED = new HashSet<TrackId>();
    /** 正在算的 id：同一份文件同时只算一次。 */
    private static final Set<TrackId> RUNNING = new HashSet<TrackId>();

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "explainstone-verify");
            thread.setDaemon(true);
            return thread;
        }
    });

    private CacheVerifier() {
    }

    /**
     * 报告"这份文件可能坏了"。不是缓存里的文件、或者列表还没到（没有可比对的 id）时什么都不做。
     *
     * <p>重复调用无害：算过的、正在算的都会直接返回。
     */
    public static void suspect(String track, File file) {
        check(track, file, "怀疑缓存文件已损坏", null);
    }

    /**
     * 主动校验一份缓存文件（「全部缓存」用）。对不上就删掉并立刻重下。
     *
     * <p>与 {@link #suspect} 的差别只有日志措辞与回调：这里不是"怀疑"，是"体检"。
     * 已经确认过的文件会直接回调 {@code true}，不重复算。
     */
    public static void audit(String track, File file, Result result) {
        check(track, file, "校验缓存", result);
    }

    private static void check(String track, File file, String why, final Result result) {
        if (track == null || file == null) {
            done(result, false);
            return;
        }
        File cacheDir = TrackLibrary.cacheDir();
        File parent = file.getParentFile();
        if (cacheDir == null || parent == null || !parent.equals(cacheDir)) {
            // 投放口 music/ 里的文件是玩家自己的，没有"应该是哪份内容"的说法
            done(result, true);
            return;
        }
        final TrackId id = ClientCatalog.idOf(track);
        if (id == null) {
            // 列表还没到：这张文件名里虽有 sha1，但无法确认它对应哪个曲目名
            done(result, false);
            return;
        }
        if (!file.getName().equals(id.hex() + ".ogg")) {
            done(result, false);
            return;
        }
        if (VERIFIED.contains(id)) {
            done(result, true);
            return;
        }
        if (!RUNNING.add(id)) {
            // 已经在算了：这次不再排一份，等那份结果（回调只在真正算完那次触发）
            return;
        }
        System.err.println("[Explainstone] " + why + " id=" + id.shortHex() + " name=" + track);
        final File target = file;
        final String name = track;
        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                TrackId actual = null;
                String error = null;
                try {
                    actual = Hasher.sha1Of(target);
                } catch (IOException e) {
                    error = e.getMessage();
                }
                final TrackId hash = actual;
                final String failure = error;
                Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                    @Override
                    public void run() {
                        finish(name, target, id, hash, failure, result);
                    }
                });
            }
        });
    }

    /** `/es reload` 时调用：允许把已经确认过的文件再算一遍（玩家可能刚手工换过文件）。 */
    public static void reset() {
        VERIFIED.clear();
    }

    private static void done(Result result, boolean ok) {
        if (result != null) {
            result.onVerified(ok);
        }
    }

    private static void finish(String track, File file, TrackId expected, TrackId actual, String error,
                               Result result) {
        RUNNING.remove(expected);
        if (actual == null) {
            System.err.println("[Explainstone] 缓存校验读不了文件「" + track + "」：" + error
                + "（保留原文件，下次再试）");
            done(result, false);
            return;
        }
        if (actual.equals(expected)) {
            VERIFIED.add(expected);
            System.err.println("[Explainstone] 缓存校验通过 id=" + expected.shortHex());
            done(result, true);
            return;
        }
        System.err.println("[Explainstone] 缓存校验失败：期望 id=" + expected.shortHex()
            + " 实际 id=" + actual.shortHex() + "，删掉重下 name=" + track);
        if (!file.delete() && file.exists()) {
            System.err.println("[Explainstone] 缓存文件删不掉（可能被杀软/线程占用）："
                + file.getAbsolutePath());
            done(result, false);
            return;
        }
        // 解码失败标记与已算出的峰值/时长都基于旧内容，必须整表作废
        PcmCache.clear();
        PlaybackEngine.requestScan();
        FileFetcher.refetch(track);
        done(result, false);
    }
}
