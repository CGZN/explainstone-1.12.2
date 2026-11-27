package com.ginka.explainstone.media;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 算音频文件的 `<sha1>`（R4b 的内容寻址 id）。纯 `java.io` / `java.security`，不引用 Minecraft。
 *
 * <p><b>为什么 id 是内容哈希</b>（决策 O/V）：文件名会被改、同名文件内容会被换、换台机器可能重名。
 * 内容哈希让"同一首歌"在任何机器、任何名字下都是同一个 id，去重与缓存校验都变成一句话。
 *
 * <p><b>为什么必须分块流式算</b>：一首 5MB 的歌整读进内存只为算哈希，等于把 R4b 做成第二个
 * 0.7.0 的 53MB 事故。这里固定 64KB 缓冲，内存占用与文件大小无关。
 *
 * <p>调用方（`CatalogStore`）负责**控制频率**：一次只算一个文件，别在 tick 里连算几十首。
 */
public final class Hasher {

    /** 读盘缓冲：64KB 是顺序读的甜点，再大对哈希没帮助。 */
    private static final int BUFFER_BYTES = 64 * 1024;

    private Hasher() {
    }

    /** 新建一个 SHA-1 摘要器：给"边收边算"的场景用（客户端下载时不重读一遍整文件）。 */
    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            // Java 8 一定带 SHA-1；真没有也只能当致命错误，不能悄悄退化成"没有 id"
            throw new IllegalStateException("JVM 不支持 SHA-1", e);
        }
    }

    /** 收尾：把摘要器变成 id。调用后摘要器被重置（与 {@link MessageDigest#digest()} 一致）。 */
    public static TrackId finish(MessageDigest digest) {
        return TrackId.fromDigest(digest.digest());
    }

    /**
     * @return 文件的 sha1（40 位小写十六进制）
     * @throws IOException 文件读不了（不存在、被占用、权限）
     */
    public static TrackId sha1Of(File file) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[BUFFER_BYTES];
        InputStream in = new FileInputStream(file);
        try {
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 只读流，关不掉不影响哈希结果
            }
        }
        return finish(digest);
    }
}
