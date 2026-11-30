package com.ginka.explainstone.client;

import com.ginka.explainstone.util.Log;

import java.awt.Desktop;
import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * 在系统的文件管理器里打开一个目录（1.1.9 的「新增本地音乐」按钮）。
 *
 * <p><b>为什么不在 GUI 里教玩家路径</b>：{@code .minecraft/config/explainstone/music} 在不同启动器
 * （PCL2 / HMCL / 官方启动器）、不同版本隔离设置下不是一个样子，让玩家自己去翻是常态性的劝退点。
 * 直接调起文件管理器，玩家往里面拖文件就行。
 *
 * <p><b>两条路，先礼后兵</b>：先试 {@link Desktop}（Java 自带、跨平台、不用拼命令）；
 * 它不可用（headless、某些 Linux 桌面没有 xdg 关联）时再按平台调系统命令。
 * Windows 上 Explorer 打开目录后**进程返回码经常是 1**，那是"复用已有窗口"的正常信号，
 * 不能拿 {@code exitValue() != 0} 当失败——所以这里只看"进程有没有起来"。
 */
public final class OpenFolder {

    private OpenFolder() {
    }

    /**
     * 打开目录；不存在就先建出来（玩家第一次点这个按钮时 {@code music/} 可能是空的但已由
     * {@link ClientSetup} 建好，这里再兜一次是因为玩家可能手动删了）。
     *
     * @return 是否已经把"打开"这个动作交出去了。**不代表窗口真的弹出来了**——
     *         文件管理器是别的进程，这里看不到它的结果。
     */
    public static boolean open(File dir) {
        if (dir == null) {
            return false;
        }
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            Log.warn("open folder: cannot create dir=" + dir.getAbsolutePath());
            return false;
        }
        if (openByDesktop(dir)) {
            return true;
        }
        return openByCommand(dir);
    }

    private static boolean openByDesktop(File dir) {
        try {
            if (!Desktop.isDesktopSupported()) {
                return false;
            }
            Desktop desktop = Desktop.getDesktop();
            if (!desktop.isSupported(Desktop.Action.OPEN)) {
                return false;
            }
            desktop.open(dir);
            return true;
        } catch (Exception e) {
            // HeadlessException / IOException / UnsupportedOperationException 都落这里，转下一条路
            Log.warn("open folder via Desktop failed dir=" + dir.getAbsolutePath(), e);
            return false;
        }
    }

    private static boolean openByCommand(File dir) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String[] cmd;
        if (os.contains("win")) {
            cmd = new String[] { "explorer", dir.getAbsolutePath() };
        } else if (os.contains("mac")) {
            cmd = new String[] { "open", dir.getAbsolutePath() };
        } else {
            cmd = new String[] { "xdg-open", dir.getAbsolutePath() };
        }
        try {
            new ProcessBuilder(cmd).start();
            return true;
        } catch (IOException e) {
            Log.warn("open folder via command failed cmd=" + cmd[0]
                + " dir=" + dir.getAbsolutePath(), e);
            return false;
        }
    }
}
