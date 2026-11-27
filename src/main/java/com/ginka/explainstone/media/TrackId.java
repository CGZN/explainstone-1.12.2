package com.ginka.explainstone.media;

import java.util.Locale;

/**
 * 曲目的唯一标识：**SHA-1 十六进制串**（40 个字符，小写）。
 *
 * <p><b>为什么不用文件名当 id</b>：0.7.x 的方块存的是文件名。改名 / 同名不同内容 / 换机器都对不上，
 * 上传之后更是"两份内容叫同一个名字"。内容寻址之后，同一首歌天然去重，改名不影响引用。
 *
 * <p><b>为什么文件名还留着</b>：NBT 里仍写名字（决策 V），旧存档读进来靠名字解析成 id。
 * 名字是**别名**，不是身份。
 *
 * <p>纯逻辑类，不引用任何 Minecraft 类型（附录 F 的包职责约定），因此可以脱离游戏单测。
 */
public final class TrackId {

    /** SHA-1 是 20 字节 = 40 个十六进制字符。 */
    public static final int HEX_LENGTH = 40;

    private final String hex;

    private TrackId(String hex) {
        this.hex = hex;
    }

    /**
     * 解析一个 id；不合法直接抛异常。
     *
     * <p>用于"内部已经确认过合法"的地方（例如刚从摘要算出来）。来自网络或磁盘的字符串请用
     * {@link #parseOrNull(String)}——那里不合法是常态，不该靠异常控制流程。
     */
    public static TrackId of(String text) {
        TrackId id = parseOrNull(text);
        if (id == null) {
            throw new IllegalArgumentException("不是合法的曲目 id: " + text);
        }
        return id;
    }

    /**
     * 宽松解析：不合法返回 null。
     *
     * <p>大小写不敏感（大写十六进制会统一成小写），因为不同工具算摘要有的大写有的小写，
     * 但它们指的是同一段内容。
     */
    public static TrackId parseOrNull(String text) {
        if (!isValid(text)) {
            return null;
        }
        return new TrackId(text.toLowerCase(Locale.ROOT));
    }

    /** 只判断形状，不做归一化。允许大写，长度必须正好 40。 */
    public static boolean isValid(String text) {
        if (text == null || text.length() != HEX_LENGTH) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean isDigit = c >= '0' && c <= '9';
            boolean isLower = c >= 'a' && c <= 'f';
            boolean isUpper = c >= 'A' && c <= 'F';
            if (!isDigit && !isLower && !isUpper) {
                return false;
            }
        }
        return true;
    }

    /**
     * 由摘要字节算 id。
     *
     * <p>只接受 20 字节：传进来 16 字节（MD5）或 32 字节（SHA-256）时立刻失败，而不是悄悄生成一个
     * 长度不对的 id——那种 id 会在第一次上传后就和别人的对不上，且很难查。
     */
    public static TrackId fromDigest(byte[] digest) {
        if (digest == null || digest.length != 20) {
            throw new IllegalArgumentException("摘要必须是 20 字节（SHA-1），实际 "
                + (digest == null ? "null" : String.valueOf(digest.length)));
        }
        StringBuilder builder = new StringBuilder(HEX_LENGTH);
        for (byte b : digest) {
            builder.append(Character.forDigit((b >> 4) & 0xF, 16));
            builder.append(Character.forDigit(b & 0xF, 16));
        }
        return new TrackId(builder.toString());
    }

    /** 40 位完整 id，用于磁盘路径与索引。 */
    public String hex() {
        return hex;
    }

    /** 前 8 位，只用于界面显示（"sha1 a1b2c3d4…"）。**不能**拿它当键。 */
    public String shortHex() {
        return hex.substring(0, 8);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof TrackId)) {
            return false;
        }
        return hex.equals(((TrackId) other).hex);
    }

    @Override
    public int hashCode() {
        return hex.hashCode();
    }

    @Override
    public String toString() {
        return hex;
    }
}
