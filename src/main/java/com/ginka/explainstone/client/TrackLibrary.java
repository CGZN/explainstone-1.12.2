package com.ginka.explainstone.client;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * 客户端可见的曲目列表。
 *
 * <p>0.7.x 这个角色由 {@code RuntimePack} 兼任：扫 {@code music/} → 生成资源包 → 顺带把列表暴露给界面。
 * A3 之后不再需要资源包，所以这里只做"扫目录给列表"这一件事，**不再有槽位上限**
 * （64 首截断随资源包一起消失，2.3 那条限制从此不存在）。
 *
 * <p>重扫按需发生（每次取列表最多每 2 秒查一次目录 mtime），不挂在 tick 上——
 * 0.7.x 在 tick 里重建资源包是"卡顿"的主要来源之一。
 */
public final class TrackLibrary {

    /** 目录检查的最小间隔，避免每帧开一次目录。 */
    private static final long CHECK_INTERVAL_MS = 2000L;

    private static File musicDir;
    /** 下载缓存目录（{@code cache/<sha1>.ogg}）；没设置时只用本地音频文件目录。 */
    private static File cacheDir;
    private static List<String> tracks = Collections.emptyList();
    private static long lastCheckMs;
    private static long lastModified = Long.MIN_VALUE;

    private TrackLibrary() {
    }

    public static void setMusicDir(File dir) {
        musicDir = dir;
        lastModified = Long.MIN_VALUE;
        rescan();
    }

    public static void setCacheDir(File dir) {
        cacheDir = dir;
    }

    /** 下载缓存目录；没初始化时返回 null（调用方据此跳过缓存）。 */
    public static File cacheDir() {
        return cacheDir;
    }

    /**
     * 某个 id 的缓存文件路径（不一定存在）。缓存是**内容寻址**的：同一份内容换个名字也算一份。
     */
    public static File cachedFileOf(TrackId id) {
        if (cacheDir == null || id == null) {
            return null;
        }
        return new File(cacheDir, id.hex() + ".ogg");
    }

    /** 这个 id 的内容在本设备上已经有了（缓存里有一份非空文件）。 */
    public static boolean hasCached(TrackId id) {
        File cached = cachedFileOf(id);
        return cached != null && cached.isFile() && cached.length() > 0L;
    }

    /**
     * 这首**本设备现在能不能出声**（界面上的"已缓存 / 未下载"）。
     *
     * <p>不能用 {@link #hasCached}：那只查 {@code cache/<sha1>.ogg}，而单人 / 自己上传的曲目
     * 走的是 {@code music/<name>.ogg}，缓存目录里根本没有——于是"已经播出来了，界面还写着未下载"。
     * 判定与引擎取文件用同一条路（{@link #fileOf}），两边不会再分叉。
     */
    public static boolean hasPlayable(String name) {
        File file = fileOf(name);
        return file != null && file.isFile() && file.length() > 0L;
    }

    /** 当前可用曲目（不可变）。目录有变化时会自动重扫。 */
    public static List<String> tracks() {
        maybeRescan();
        return tracks;
    }

    /** 始终可用：不再依赖资源包是否就绪（保留这个方法是给界面少改一点）。 */
    public static boolean isReady() {
        return musicDir != null;
    }

    /**
     * 曲目名 → 本设备文件（可能不存在，调用方自行 {@code isFile()} 判定）。
     *
     * <p>两个来源，缓存优先：
     * <ol>
     *   <li>{@code cache/<sha1>.ogg}——从服务端下来的（b2 起按 id 落地，改名也找得到）；</li>
     *   <li>{@code music/<name>.ogg}——玩家自己的曲源（单人/离线/上传源）。</li>
     * </ol>
     * 名字到 id 的解析走 {@link ClientCatalog}；列表还没到时只有第二项可用——
     * 这正是单人开局那几秒的正常状态，行为与 0.9.x 一致。
     *
     * <p><b>本地同名文件体积对不上时返回 null</b>：说明手里那份不是列表里的那一份
     * （多人下最常见：自己目录里躺着一份旧的同名歌）。这时"回落"就会播错内容，而且永远不会自愈。
     * 返回 null 会让引擎走"本设备没有 → 按 id 去要"，下一次就命中缓存里的正确内容。
     * 只比体积、不算哈希：这条路径在 tick 里，读整文件是绝不可能接受的。
     */
    public static File fileOf(String name) {
        if (musicDir == null || name == null) {
            return null;
        }
        TrackEntry entry = ClientCatalog.entry(name);
        File cached = cachedFileOf(entry == null ? null : entry.id());
        if (cached != null && cached.isFile() && cached.length() > 0L) {
            return cached;
        }
        File local = new File(musicDir, name);
        if (entry != null && local.isFile() && local.length() != entry.sizeBytes()) {
            return null;
        }
        return local;
    }

    private static void maybeRescan() {
        if (musicDir == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCheckMs < CHECK_INTERVAL_MS) {
            return;
        }
        lastCheckMs = now;
        long modified = musicDir.isDirectory() ? musicDir.lastModified() : 0L;
        if (modified != lastModified) {
            lastModified = modified;
            rescan();
        }
    }

    public static void rescan() {
        if (musicDir == null) {
            tracks = Collections.emptyList();
            return;
        }
        if (!musicDir.isDirectory()) {
            tracks = Collections.emptyList();
            return;
        }
        File[] files = musicDir.listFiles();
        if (files == null) {
            tracks = Collections.emptyList();
            return;
        }
        List<String> names = new ArrayList<String>();
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            String safe = TrackNames.sanitize(file.getName());
            if (safe != null) {
                names.add(safe);
            }
        }
        Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        tracks = Collections.unmodifiableList(names);
    }
}
