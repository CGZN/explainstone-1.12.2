package com.ginka.explainstone.logic;

import java.util.Locale;

import com.ginka.explainstone.media.TrackId;

/**
 * 管理员 {@code delete} 的"指向物"：**曲目名**，或**内容标识**（完整 sha1、或它的前缀，可带 {@code .ogg}）。
 *
 * <p>为什么允许 sha1：下架时人手上常常只有实体文件名 {@code store/<sha1>.ogg}，或者别的工具打印的
 * 摘要前 8 位，名字反倒不一定在手边（同名不同内容在服务端是两回事）。既然 id 是内容身份，
 * 就该能用它指认——只认名字等于逼人先回列表里找。
 *
 * <p>判定顺序只有一条：**先看形状像不像 id，像就按 id 走，不像就当名字**。
 * 于是 {@code deadbeef.ogg} 这种"名字恰好是 8 位十六进制"的极端情形会被当成 id 前缀；
 * 调用方在 id 前缀一个也对不上时**再退回名字查一遍**，所以不会因此删不了。
 *
 * <p>纯逻辑：不认磁盘、不认 Minecraft，可脱离游戏单测。
 */
public final class TrackRef {

    /** 短于 8 位的十六进制太容易撞（几十首里就可能重复），不承认它是 id 前缀。 */
    public static final int MIN_PREFIX = 8;

    private enum Kind {
        NAME,
        ID
    }

    private final Kind kind;
    /** NAME 时是原样的名字；ID 时是**小写**的十六进制前缀（长度 8..40）。 */
    private final String value;

    private TrackRef(Kind kind, String value) {
        this.kind = kind;
        this.value = value;
    }

    /**
     * 解析一个用户输入的指向物；空串返回 {@code null}。
     *
     * <p>只做形状判断，不查任何列表——"对不上"是调用方的事。
     */
    public static TrackRef parse(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        String candidate = text;
        // `.ogg` 是文件名的一部分，去掉它才可能露出十六进制主体（`<sha1>.ogg` 是 store/ 里的写法）
        if (candidate.length() > 4
            && candidate.substring(candidate.length() - 4).equalsIgnoreCase(".ogg")) {
            candidate = candidate.substring(0, candidate.length() - 4);
        }
        if (candidate.length() >= MIN_PREFIX && candidate.length() <= TrackId.HEX_LENGTH
            && isHex(candidate)) {
            return new TrackRef(Kind.ID, candidate.toLowerCase(Locale.ROOT));
        }
        return new TrackRef(Kind.NAME, text);
    }

    private static boolean isHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean lower = c >= 'a' && c <= 'f';
            boolean upper = c >= 'A' && c <= 'F';
            if (!digit && !lower && !upper) {
                return false;
            }
        }
        return true;
    }

    /** 是不是按内容标识解释（完整或前缀）。 */
    public boolean isId() {
        return kind == Kind.ID;
    }

    /** 完整的 sha1（40 位）——是前缀时返回 {@code null}。 */
    public String fullHex() {
        return kind == Kind.ID && value.length() == TrackId.HEX_LENGTH ? value : null;
    }

    /** 十六进制前缀（8..40 位，小写）；不是 id 时返回 {@code null}。 */
    public String hexPrefix() {
        return kind == Kind.ID ? value : null;
    }

    /** 原样名字（含 {@code .ogg}）；是 id 时返回 {@code null}。 */
    public String name() {
        return kind == Kind.NAME ? value : null;
    }

    /** 日志与审计里用：短而能对上的写法。 */
    public String describe() {
        return kind == Kind.ID ? "id:" + value : "name:" + value;
    }
}
