package com.ginka.explainstone.client;

import com.ginka.explainstone.util.Log;

import java.awt.Desktop;
import java.net.URI;
import java.util.Locale;

/**
 * **在系统浏览器里打开一个网页**（上传页「打开格式转换网站」）。
 *
 * <p>与 {@link OpenFolder} 同一套"先礼后兵"：先试 {@link Desktop}（Java 自带、跨平台），
 * 不可用（headless、Linux 没有 xdg 关联）时再按平台调系统命令。区别只有一个是开目录、
 * 一个是开网址——所以这里不重复那段注释，失败口径也一样：**只回答"动作交出去了没有"**，
 * 浏览器是别的进程，这里看不到它的结果。
 *
 * <p><b>地址写在代码里</b>：这一条是给玩家的顺手入口，不是功能。要换成别的站（或服主自建）
 * 改 {@link #FORMAT_CONVERTER} 一处即可——故意不做成配置项，否则又多一份要看管的文件。
 */
public final class Links {

    private Links() {
    }

    /**
     * 格式转换站（mp3 / flac → ogg）。
     *
     * <p>为什么指到"转 ogg"这一页而不是首页：这个按钮出现的地方，玩家手上的东西多半是
     * mp3 / flac / wav，直接落在转换页能少点两下。
     */
    public static final String FORMAT_CONVERTER = "https://convertio.co/zh/ogg-converter/";

    /**
     * 用系统默认浏览器打开。
     *
     * @return 是否已经把"打开"这个动作交出去了（**不代表浏览器真的弹出来了**）
     */
    public static boolean open(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        if (openByDesktop(url)) {
            return true;
        }
        return openByCommand(url);
    }

    private static boolean openByDesktop(String url) {
        try {
            if (!Desktop.isDesktopSupported()) {
                return false;
            }
            Desktop desktop = Desktop.getDesktop();
            if (!desktop.isSupported(Desktop.Action.BROWSE)) {
                return false;
            }
            desktop.browse(new URI(url));
            return true;
        } catch (Exception e) {
            // HeadlessException / IOException / URISyntaxException 都落这里，转下一条路
            Log.warn("open url via Desktop failed url=" + url, e);
            return false;
        }
    }

    private static boolean openByCommand(String url) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String[] cmd;
        if (os.contains("win")) {
            // 不用 cmd /c start：那条会把 URL 里的 & 当成命令分隔符（有的转换站带查询串）
            cmd = new String[] { "rundll32", "url.dll,FileProtocolHandler", url };
        } else if (os.contains("mac")) {
            cmd = new String[] { "open", url };
        } else {
            cmd = new String[] { "xdg-open", url };
        }
        try {
            new ProcessBuilder(cmd).start();
            return true;
        } catch (Exception e) {
            Log.warn("open url via command failed cmd=" + cmd[0] + " url=" + url, e);
            return false;
        }
    }
}
