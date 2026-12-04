package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 「勾选名单」文本（换行分隔的曲目名）的解析与校验。纯逻辑，不碰 Minecraft，单测直接调。
 *
 * <p><b>为什么单独成类</b>：这是服务端唯一接受"客户端送来一整份列表"的地方，而它的三种毛病
 * 一旦按**静默降级**处理，代价分别是——
 * <ul>
 *   <li>文本超长 → 整包当空列表：{@code SET_TRACKS} 收到空列表等于**把玩家的勾选清空**；</li>
 *   <li>条数超上限 → 悄悄截断，玩家看到"勾了 300 首，实际只存了 256 首"；</li>
 *   <li>某一行名字非法 → 只丢那一行，玩家看到"勾了却不播"，且没有一句解释。</li>
 * </ul>
 *
 * <p>本类的口径是**一处不合格就整份拒收**：调用方拿到 {@link Problem} 不是 {@code NONE} 时
 * 什么都不改，只把原因回给玩家（{@code PacketRejected}）。半个列表比没有列表更难查——
 * 与 {@code CatalogAssembler}「一条不合法就整批作废」同一条原则。
 */
public final class TrackListPayload {

    /**
     * 名单文本的上限（字符）。
     *
     * <p>必须容得下满编列表：{@code MAX_TRACKS} ×（名字上限 + 换行）≈ 33k，这里留到 64k。
     * 正常客户端永远到不了，超过就是异常。
     */
    public static final int MAX_TEXT_LENGTH = 64 * 1024;

    /** 拒收原因。{@code NONE} 表示没有问题。 */
    public enum Problem {
        NONE,
        /** 文本长度超过 {@link #MAX_TEXT_LENGTH}。 */
        TOO_LONG,
        /** 曲目条数超过调用方给的上限。 */
        TOO_MANY,
        /** 某一行不是合法的曲目名（见 {@link TrackNames#sanitize}）。 */
        BAD_NAME
    }

    /** 解析结果：要么 names 可用且 problem 为 NONE，要么 problem 指明哪儿不对。 */
    public static final class Result {
        private final Problem problem;
        private final List<String> names;
        private final String detail;

        private Result(Problem problem, List<String> names, String detail) {
            this.problem = problem;
            this.names = names;
            this.detail = detail;
        }

        public Problem problem() {
            return problem;
        }

        /** 解析出的名字；只有 {@link #problem()} 为 NONE 时才有意义（否则恒为空表）。 */
        public List<String> names() {
            return names;
        }

        /**
         * 给玩家/日志看的细节：**语言中立**（数字或原始名字），因为文案在 lang 里。
         *
         * <p>超长与超量都写成「实得/上限」，这样改了上限不必再回来改文案。
         */
        public String detail() {
            return detail;
        }

        public boolean ok() {
            return problem == Problem.NONE;
        }
    }

    private TrackListPayload() {
    }

    /**
     * 解析一份名单文本。
     *
     * <p>空文本是**合法**的（= 空列表）：{@code PLAY} 不带列表时就是这么发的，
     * {@code SET_TRACKS} 也可能是玩家真的把勾选全取消。空行同样跳过（尾随换行是正常的）。
     *
     * @param text      换行分隔的曲目名；null 当空
     * @param maxTracks 允许的条数上限（调用方传 {@code SpeakerTileEntity.MAX_TRACKS}）
     */
    public static Result parse(String text, int maxTracks) {
        if (text == null || text.isEmpty()) {
            return new Result(Problem.NONE, Collections.<String>emptyList(), "");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            return new Result(Problem.TOO_LONG, Collections.<String>emptyList(),
                text.length() + "/" + MAX_TEXT_LENGTH);
        }
        List<String> names = new ArrayList<String>();
        // 只用 \n 切分会把 Windows 名单（CRLF）的每一行都带上 \r，而 \r 是控制字符，
        // sanitize 一律判非法——整份名单随即被当成 BAD_NAME 退回。我们自己的客户端只拼 \n，
        // 但这份文本是线上来的，也可能是玩家从编辑器里粘出来的，先归一化再切。
        for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String safe = TrackNames.sanitize(line);
            if (safe == null) {
                return new Result(Problem.BAD_NAME, Collections.<String>emptyList(), shortOf(line));
            }
            names.add(safe);
            if (names.size() > maxTracks) {
                return new Result(Problem.TOO_MANY, Collections.<String>emptyList(),
                    names.size() + "/" + maxTracks);
            }
        }
        return new Result(Problem.NONE, names, "");
    }

    /** 细节里带原始名字时截一下：它是给聊天栏与日志看的，不该因为一行脏数据变成长文。 */
    private static String shortOf(String value) {
        String trimmed = value.length() > 32 ? value.substring(0, 32) + "…" : value;
        StringBuilder builder = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            // 控制字符会把聊天栏与日志搞乱，替换掉而不是原样透传
            builder.append(c < 0x20 || c == 0x7F ? '?' : c);
        }
        return builder.toString();
    }
}
