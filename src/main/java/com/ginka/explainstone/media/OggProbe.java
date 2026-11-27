package com.ginka.explainstone.media;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 看一个文件**像不像** Ogg：只读头 4 字节是不是 `OggS`。
 *
 * <p>为什么需要它：玩家最常见的一种"传了没反应"是把 `.mp3` / `.flac` 改名成 `.ogg`。
 * 扩展名对了、大小对了、sha1 也是那份内容的 sha1，**一切都对，只有内容不是 ogg**。
 * 到了客户端解码那一步才失败，而失败发生在别人的机器上，还永远自愈不了
 * （文件名与 id 都是"对的"）。
 *
 * <p><b>只挡"扩展名骗人"这一种</b>，不校验 Ogg 页结构、不解码（专用服不一定有 JOrbis）。
 * 头 4 字节是免费的，读它不会把首播拖慢一毫秒。
 *
 * <p>两端共用：客户端在**上传前**据此提醒（但不阻断），服务端在**落盘前**据此拒收。
 * 两边用同一个判断，才不会出现"客户端说不像我，服务端却收了"这种自相矛盾。
 *
 * <p>纯 `java.io`，不引用 Minecraft，可直接单测。
 */
public final class OggProbe {

    /** Ogg 的页头魔数（"OggS"，即 capture pattern）。 */
    private static final byte[] MAGIC = {'O', 'g', 'g', 'S'};

    private OggProbe() {
    }

    /**
     * @return 文件存在、不少于 4 字节、且以 `OggS` 开头
     */
    public static boolean looksLikeOgg(File file) {
        if (file == null || !file.isFile() || file.length() < MAGIC.length) {
            return false;
        }
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] head = new byte[MAGIC.length];
            int read = 0;
            while (read < MAGIC.length) {
                int n = in.read(head, read, MAGIC.length - read);
                if (n <= 0) {
                    return false;
                }
                read += n;
            }
            for (int i = 0; i < MAGIC.length; i++) {
                if (head[i] != MAGIC[i]) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            // 读不了就当"不像"：调用方会给出提示，而不是静默放行
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // 只读句柄，关不掉不影响判断结果
                }
            }
        }
    }
}
