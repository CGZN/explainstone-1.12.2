package com.ginka.explainstone.net;

/**
 * 协议层的公共常量。**不引用任何 Minecraft 类型**，所以能被单测直接覆盖。
 *
 * <p>为什么要单独一个类：协议版本、会话 id、入口来源这三样东西散落在各个包里迟早会漂移
 * ——服务端按 1 判断、客户端按 2 判断这种错，症状是"能连上但什么都不对"。这里只放常量与
 * 纯函数，不放任何收发逻辑。
 *
 * <p><b>版本号怎么用</b>：只在握手包里出现（{@link PacketClientHello} / {@link PacketServerHello}）。
 * 由它判定的"差异"只打日志、不主动断开——真正跨代联机在更早一步就被 FML 的
 * `acceptableRemoteVersions`（3.0.6 起 `[3.0.6,4.0.0)`）拒掉，根本到不了这里；能走到这里的，
 * 已经是同一代内、字段都能读的客户端。
 */
public final class Protocol {

    /**
     * 当前协议版本。
     *
     * <p>改动判据：**字段语义变了**才 +1（删字段、改单位、改枚举含义），纯追加字段不升
     * （读端一律用 {@code isReadable} 兜底，见 {@link PacketSpeakerState#fromBytes}）。
     * 握手包之前没有版本号，这个值从 1 起算。
     *
     * <p><b>2</b>（3.0.6）：{@link PacketSpeakerState} 去掉整份名单，改为 {@code listVersion}
     * + {@code trackCount}（名单走 {@link PacketSpeakerList}）；{@link PacketSpeakerAction}
     * 的文本字段从 short 前缀改为 int 前缀。两者都让 3.0.5 及更早的读端错位。
     */
    public static final int PROTOCOL_VERSION = 2;

    /** 没有全局会话：状态跟着方块走（当前唯一形态）。 */
    public static final int SESSION_NONE = 0;
    /**
     * 全服会话（1.0 之后的 U14）。目前只让这个值**能被表达**，服务端不会签发它。
     *
     * <p>用负数是为了和"方块坐标哈希/序号"这类未来的正整数 id 天然分开：看到负数就知道
     * 这不是某一块方块。
     */
    public static final int SESSION_GLOBAL = -1;

    /** 入口来源：右键方块。 */
    public static final byte SOURCE_BLOCK = 0;
    /** 入口来源：手持物品（特朗谱）。物品本体随 U10 到 1.0 之后。 */
    public static final byte SOURCE_ITEM = 1;

    private Protocol() {
    }

    /** 客户端与自己的协议版本是否一致。 */
    public static boolean isCompatible(int version) {
        return version == PROTOCOL_VERSION;
    }

    /** 这个会话 id 是不是"全服"。 */
    public static boolean isSessionGlobal(int sessionId) {
        return sessionId == SESSION_GLOBAL;
    }

    /**
     * 这个入口来源现在能不能用。
     *
     * <p>只有 {@link #SOURCE_BLOCK} 算实现过。{@code ITEM} 的入口（特朗谱）本体还没写，
     * 在 U10 之前**一律拒收**——留一条"能收但收下什么都不做"的路，等于给将来留一个
     * "伪造来源"的洞。U10 落地时改这一个方法即可。
     */
    public static boolean isSourceImplemented(byte source) {
        return source == SOURCE_BLOCK;
    }

    /** 日志用的可读名字；未知值也给出确定字符串，别让日志里出现 "null"。 */
    public static String nameOfSource(byte source) {
        if (source == SOURCE_BLOCK) {
            return "BLOCK";
        }
        if (source == SOURCE_ITEM) {
            return "ITEM";
        }
        return "UNKNOWN(" + source + ")";
    }
}
