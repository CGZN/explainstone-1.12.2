package com.ginka.explainstone.media;

/**
 * 音频文件列表里的一条记录：**id + 显示名 + 体积 + 时长 + 编码**。
 *
 * <p>对应服务端 {@code index.json} 里的一个对象，同时也是客户端缓存索引的一行——两边结构一致，
 * 同步时不需要两套模型。
 *
 * <p><b>时长为什么由上传方提供</b>：专用服不一定加载得了 JOrbis（1.12.2 的 codec 库是客户端侧依赖），
 * 所以服务端不解码。时长只用于"曲末推进"和进度条总长，写错了最多让这一首提前/延后结束，
 * 所以服务端做区间校验（{@link #MIN_DURATION_MS}..{@link #MAX_DURATION_MS}）即可，不值得为它开解码器。
 *
 * <p>不可变对象：索引发生变化时换一个新实例，旧实例继续被正在播的会话安全引用。
 */
public final class TrackEntry {

    /** 1 秒。比这更短的曲子当作"时长未知/异常"，避免服务端每几 tick 就推进一次。 */
    public static final long MIN_DURATION_MS = 1000L;
    /** 30 分钟。超过就当上传方算错了（同时兜住 NBT / 包的数值范围）。 */
    public static final long MAX_DURATION_MS = 30L * 60L * 1000L;

    private final TrackId id;
    private final String name;
    private final long sizeBytes;
    private final long durationMs;
    /** 容器里的编码；3.0.2 起才有意义（之前的索引没有这个字段）。 */
    private final Codec codec;

    /** 不知道编码时的构造：按 Vorbis 记（3.0.x 之前的所有曲目都是 Vorbis）。 */
    public TrackEntry(TrackId id, String name, long sizeBytes, long durationMs) {
        this(id, name, sizeBytes, durationMs, Codec.VORBIS);
    }

    public TrackEntry(TrackId id, String name, long sizeBytes, long durationMs, Codec codec) {
        if (id == null) {
            throw new IllegalArgumentException("id 不能为空");
        }
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("名字不能为空");
        }
        if (sizeBytes < 0L) {
            throw new IllegalArgumentException("体积不能为负: " + sizeBytes);
        }
        this.id = id;
        this.name = name;
        this.sizeBytes = sizeBytes;
        this.durationMs = clampDuration(durationMs);
        this.codec = codec == null ? Codec.VORBIS : codec;
    }

    /** 把任意外来时长夹进合法区间。0 表示"还不知道"，原样保留（服务端会等上报）。 */
    public static long clampDuration(long durationMs) {
        if (durationMs <= 0L) {
            return 0L;
        }
        if (durationMs < MIN_DURATION_MS) {
            return MIN_DURATION_MS;
        }
        if (durationMs > MAX_DURATION_MS) {
            return MAX_DURATION_MS;
        }
        return durationMs;
    }

    public TrackId id() {
        return id;
    }

    public String name() {
        return name;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    /** 毫秒；0 = 未知。 */
    public long durationMs() {
        return durationMs;
    }

    public boolean hasDuration() {
        return durationMs > 0L;
    }

    /** 编码。{@link Codec#UNKNOWN} = 认不出，不等于"不能播"（按老样子对所有人可见）。 */
    public Codec codec() {
        return codec;
    }

    /** 只有这一个是"2.x 客户端放不了"的：目录按客户端能力过滤时只藏它。 */
    public boolean needsOpus() {
        return codec == Codec.OPUS;
    }

    /** 同一 id 换时长（上传方后来补报了时长）。名字、体积、编码不变。 */
    public TrackEntry withDuration(long newDurationMs) {
        return new TrackEntry(id, name, sizeBytes, newDurationMs, codec);
    }

    @Override
    public String toString() {
        return name + " (" + id.shortHex() + ", " + sizeBytes + "B, " + durationMs + "ms"
            + (codec == Codec.VORBIS ? "" : ", " + codec.name()) + ")";
    }
}
