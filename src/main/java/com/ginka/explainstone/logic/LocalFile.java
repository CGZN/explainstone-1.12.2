package com.ginka.explainstone.logic;

import java.io.File;

import com.ginka.explainstone.media.Codec;

/**
 * 本机 {@code music/} 里的一个文件——**扫描结果的一行**，不是"现在再去问一次磁盘"。
 *
 * <p>为什么要有这个值类型：界面每 0.5 秒要在主线程上 {@code listFiles} + 逐个
 * {@code isFile()/length()/lastModified()}，一页几十首就是几十次系统调用，机械盘 / 杀软下能把
 * 一帧按出几十毫秒。磁盘只在后台线程碰一次，结果装进这个不可变对象，界面与自动上传都只读它。
 *
 * <p>所以它**是快照，不是实时状态**：文件在两次扫描之间被改掉，这份仍是旧的（最多旧一个扫描周期）。
 * 需要"现在到底多大"的地方（上传前的真实读盘）走 {@link File} 自己再查一次。
 */
public final class LocalFile {

    private final File file;
    private final String name;
    private final long sizeBytes;
    private final long modifiedMs;
    private final Codec codec;

    public LocalFile(File file, String name, long sizeBytes, long modifiedMs, Codec codec) {
        this.file = file;
        this.name = name;
        this.sizeBytes = sizeBytes;
        this.modifiedMs = modifiedMs;
        this.codec = codec == null ? Codec.UNKNOWN : codec;
    }

    /** 磁盘上的那个文件（上传时要用它的路径）。 */
    public File file() {
        return file;
    }

    public String name() {
        return name;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    /** 修改时间（毫秒）：识别"同名文件被换掉"用。 */
    public long modifiedMs() {
        return modifiedMs;
    }

    /** 扫描时判定的编码；非 {@code .ogg} 一律是 {@link Codec#UNKNOWN}（没读过它的头）。 */
    public Codec codec() {
        return codec;
    }

    /** 会话内的处理标记：名字 + 体积 + 修改时间。内容被替换过就会变。 */
    public String sessionKey() {
        return name + "|" + sizeBytes + "|" + modifiedMs;
    }
}
