package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

import com.ginka.explainstone.logic.AutoUploadFilter;
import com.ginka.explainstone.logic.TransferLimits;

import net.minecraft.client.Minecraft;
import net.minecraft.util.text.TextComponentString;

/**
 * **投放口出现新文件就自动上传**（0.10.12）。
 *
 * <p>为什么要有：手工 `/es upload 名字` 要玩家知道该打哪几个字，而"把歌拷进目录"才是人的自然动作。
 * 这个类只做一件事——发现本设备 `music/` 里冒出服务端还没有的 `.ogg`，就把它传上去。
 *
 * <p>取舍：
 * <ul>
 *   <li>**每 2 秒扫一次目录**，与 {@code TrackLibrary} 的重扫节奏一致；不挂在渲染上，也不做文件监听
 *       （Windows 的目录监听在中文路径与网络盘上不可靠，2 秒一次 `listFiles` 的成本可以忽略）；</li>
 *   <li>**一轮只处理一个**：上传本来就只允许一个任务，多挑也只是排队，反而让"现在在传哪首"变模糊；</li>
 *   <li>**不判删除记录**（0.12.0 起）：删除账本整体推迟到 1.0 之后，只要文件合格就传——
 *       "只要文件对，随便上传"（用户口径）。</li>
 *   <li>**本会话处理过的不再重试**（键 = 名字 + 大小 + mtime）：配额满、名字被占这类失败重试多少遍都一样，
 *       而反复重试会把聊天栏刷满。</li>
 * </ul>
 *
 * <p>线程：目录扫描与判定在主线程；读盘与算 sha1 全在 {@link Uploader} 里（它在后台线程算完再发包）。
 */
public final class AutoUploader {

    /** 扫目录的间隔（tick）：2 秒。 */
    private static final int SCAN_TICKS = 40;

    /** 本会话处理过的文件（名字 + 大小 + mtime）：失败也不重试，避免刷屏。 */
    private static final Set<String> HANDLED = new HashSet<String>();

    private static long nextScanTick;
    /**
     * 自己的 tick 计数，**不用 `world.getTotalWorldTime()`**（0.13.6 修）。
     *
     * <p>原因是踩坑 38 的同一类：世界 tick 每换一个存档/维度就从 0 重来，而 {@link #nextScanTick}
     * 是静态的、跨世界不清。在旧存档玩到几万 tick 再进新存档，`now < nextScanTick` 会一直成立，
     * 自动上传要等新世界把 tick 数追上来（最长几十分钟）才会恢复——现象是"拷了歌却一直不传"。
     * 自增计数在换世界时继续往前走，最多等一个扫描周期（2 秒）。
     */
    private static long tick;

    private AutoUploader() {
    }

    /** 客户端每 tick 调一次（在 {@link Uploader#tick()} 之后）。 */
    public static void tick() {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null || minecraft.player == null) {
            // 换世界/断线：本会话的"处理过"记录保留（同一份文件不必重传）
            return;
        }
        if (Uploader.isBusy()) {
            return;
        }
        // 列表还没到就什么都不做：不知道服务端有什么，等于盲目重传
        if (!ClientCatalog.isKnown()) {
            return;
        }
        tick++;
        if (tick < nextScanTick) {
            return;
        }
        nextScanTick = tick + SCAN_TICKS;
        File dir = ClientSetup.musicDir;
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return;
        }
        // 名字排序：多首同时拷进来时按字典序传，行为可预期（不是"随文件系统高兴"）
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File left, File right) {
                return left.getName().compareTo(right.getName());
            }
        });
        Set<String> serverNames = new HashSet<String>(ClientCatalog.names());
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            String key = keyOf(file);
            if (HANDLED.contains(key)) {
                continue;
            }
            if (!AutoUploadFilter.shouldConsider(file.getName(), file.length(),
                TransferLimits.MAX_TRACK_BYTES, serverNames)) {
                // 不合格（名字/大小/服务端已有）——记下来别每 2 秒重判一遍
                HANDLED.add(key);
                continue;
            }
            // 直接交给 Uploader：校验、读盘、算哈希、分片都在那里（0.12.0 起不再预判删除账本）
            HANDLED.add(key);
            Uploader.start(file, file.getName());
            return;     // 一轮只处理一个
        }
    }

    /** 本会话的处理标记：名字 + 大小 + mtime（内容被替换过就要重传）。 */
    private static String keyOf(File file) {
        return file.getName() + "|" + file.length() + "|" + file.lastModified();
    }

}
