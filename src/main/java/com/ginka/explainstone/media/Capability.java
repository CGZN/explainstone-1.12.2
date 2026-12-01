package com.ginka.explainstone.media;

/**
 * 客户端能力位（协议里"我会什么"的那一个 int）。
 *
 * <p><b>为什么单独一个类</b>：这三个常量要同时被三个地方引用——握手包（报能力）、目录请求（按能力过滤）、
 * 服务端过滤规则（纯逻辑 + 单测）。放在 {@code media} 里是为了让过滤规则不依赖 {@code net}，
 * 这样 {@link CatalogFilter} 可以在没有 Minecraft、没有 netty 的单测里跑。
 *
 * <p><b>为什么是"位"而不是"版本号"</b>：能力是客户端**能不能做**，版本是客户端**是什么**。
 * 拿版本比大小会在"以后加第三种编码"时立刻退化成一堆 {@code >=} 判断；位可以一直加，
 * 旧端读到不认识的位就当没有（见 {@code PacketClientHello} 的兜底）。
 */
public final class Capability {

    /** 什么都不会（老客户端、或包太短读不到能力）。 */
    public static final int NONE = 0;
    /** 能解 Opus（3.0.1 起）。**唯一会影响目录内容的能力位**。 */
    public static final int OPUS = 1;

    /**
     * 3.0.2 客户端的自报值。
     *
     * <p>解码能力是编译期就定死的（Concentus 摊在 jar 里，没有"运行时缺库"这回事），
     * 所以不需要再去问后端"你能解吗"——那只会让能力位随环境漂移，服务端更难判断。
     */
    public static final int CURRENT_CLIENT = OPUS;

    private Capability() {
    }

    public static boolean hasOpus(int capabilities) {
        return (capabilities & OPUS) != 0;
    }

    /** 日志用：把位翻成人话，认不出的位原样标出来（别静默丢掉，否则未来对不上账）。 */
    public static String describe(int capabilities) {
        if (capabilities == NONE) {
            return "none";
        }
        StringBuilder text = new StringBuilder();
        if (hasOpus(capabilities)) {
            text.append("opus");
        }
        int unknown = capabilities & ~OPUS;
        if (unknown != 0) {
            if (text.length() > 0) {
                text.append('+');
            }
            text.append("0x").append(Integer.toHexString(unknown));
        }
        return text.toString();
    }
}
