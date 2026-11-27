package com.ginka.explainstone.logic;

/**
 * 传输侧的**唯一**上限：单首音频文件 32 MiB。
 *
 * <p>为什么单独一个类：这个数字同时被三处用到——服务端决定"存不存/发不发"（{@code AudioStore}）、
 * 服务端上传入口决定"收不收"（{@code UploadStore}）、客户端上传前本地预检（{@code Uploader}）与
 * 上传界面判「不可上传」（{@code LocalTrackStatus}）。它**是双方的约定**，不是某一端的内政：
 * 各写一份字面量（或让客户端 import 服务端的存储类去取）都会在"哪天调上限"时变成两端不一致——
 * 客户端放行、服务端拒收，玩家看到的是"传完了才说太大"。
 *
 * <p>纯常量，不引用任何 Minecraft 类型，两端都直接引用同一个值。
 */
public final class TransferLimits {

    /** 单首音频文件的字节上限（32 MiB）。两侧任何一处改这个数，等于同时改协议。 */
    public static final long MAX_TRACK_BYTES = 32L * 1024L * 1024L;

    private TransferLimits() {
    }
}
