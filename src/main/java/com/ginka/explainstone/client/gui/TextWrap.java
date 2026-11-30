package com.ginka.explainstone.client.gui;

import java.util.ArrayList;
import java.util.List;

/**
 * 文字折行与省略（**纯逻辑，不碰 FontRenderer**）。
 *
 * <p>为什么要有：两个界面的提示文字原来都是 {@code trimStringToWidth} 一截了事。GUI 够宽时看不出来，
 * 一旦窗口变窄（GUI Scale 调大、分辨率小），后半句就无声地消失——"点「可上传」的行开始上传（已上传的行
 * 不重传）……"后面那串状态说明直接没了，玩家既不知道有这回事，也没有任何途径看到（不能滚动、没有 tooltip）。
 * 截断本身不是错，**截断了还不给补救**才是。
 *
 * <p>这里只做两件事，都不依赖游戏类，方便单测：
 * <ul>
 *   <li>{@link #wrap}：按宽度折成多行。英文优先在空格 / 常见分隔符后断，中文没有空格就逐字断；
 *       一个词长到一行放不下时硬断（宁可断开，也不让整行溢出）。</li>
 *   <li>{@link #ellipsize}：单行场景（列表里的曲目名）只截断并补 {@code ...}，不折行——行高是固定的 12，
 *       折行会把下面的行顶掉。</li>
 * </ul>
 *
 * <p>宽度测量通过 {@link Measure} 注入：界面传 {@code fontRenderer::getStringWidth}，
 * 单测传"字符数 × 常数"。这样这一层可以被 JUnit 直接覆盖，不需要起游戏。
 */
public final class TextWrap {

    /** 量一段文字在屏幕上的宽度（像素）。 */
    public interface Measure {
        int of(String text);
    }

    /** 省略号用三个点而不是 {@code …}：ASCII 在任何字体里都有，宽度也好算。 */
    private static final String DOTS = "...";

    private TextWrap() {
    }

    /**
     * 按宽度折行。返回的行已经去掉首尾空白；**空文本返回空列表**（不是含一个空串的列表），
     * 调用方据此决定"要不要画"。
     */
    public static List<String> wrap(String text, int maxWidth, Measure measure) {
        List<String> lines = new ArrayList<String>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        int limit = Math.max(1, maxWidth);
        StringBuilder paragraph = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : '\n';
            if (c == '\n') {
                String one = paragraph.toString().trim();
                if (!one.isEmpty()) {
                    wrapParagraph(one, limit, measure, lines);
                }
                paragraph.setLength(0);
            } else {
                paragraph.append(c);
            }
        }
        return lines;
    }

    /**
     * 单行省略：宽度够就原样返回，不够就截到能放下 {@code ...} 的位置再补上。
     * 返回的串**一定**不超过 {@code maxWidth}（除非连 {@code ...} 都放不下，那就只返回 {@code ...}）。
     */
    public static String ellipsize(String text, int maxWidth, Measure measure) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (measure.of(text) <= maxWidth) {
            return text;
        }
        int limit = maxWidth - measure.of(DOTS);
        if (limit <= 0) {
            return DOTS;
        }
        String head = text.substring(0, fitLength(text, limit, measure));
        int end = head.length();
        while (end > 0 && head.charAt(end - 1) == ' ') {
            end--;
        }
        return head.substring(0, end) + DOTS;
    }

    private static void wrapParagraph(String paragraph, int limit, Measure measure, List<String> out) {
        String rest = paragraph;
        while (!rest.isEmpty()) {
            int fit = fitLength(rest, limit, measure);
            if (fit >= rest.length()) {
                out.add(rest);
                return;
            }
            // 优先断在词边界上；找不到（中文、超长单词）就按能放下的长度硬断。
            // 正好停在空格前时不必回退——否则 "alpha beta" 会被断成 "alpha" + "beta"，
            // 行没占满却提前换了行，窄窗口下会多出一两行
            int cut = fit;
            boolean atBoundary = fit >= rest.length()
                || rest.charAt(fit) == ' '
                || isBreakAfter(rest.charAt(fit - 1));
            if (!atBoundary) {
                for (int i = fit; i > 0; i--) {
                    if (isBreakAfter(rest.charAt(i - 1))) {
                        cut = i;
                        break;
                    }
                }
            }
            String head = rest.substring(0, cut).trim();
            int consumed = cut;
            while (consumed < rest.length() && rest.charAt(consumed) == ' ') {
                consumed++;
            }
            if (head.isEmpty()) {
                // cut 落在开头那一串空格上：退回硬断，保证每轮至少吃掉一个字符
                head = rest.substring(0, fit);
                consumed = fit;
            }
            out.add(head);
            rest = rest.substring(consumed);
        }
    }

    /** 从 0 开始、能放进 {@code limit} 的最长前缀长度；至少返回 1，避免死循环。 */
    private static int fitLength(String text, int limit, Measure measure) {
        int fit = 0;
        while (fit < text.length()) {
            int next = fit + 1;
            if (Character.isHighSurrogate(text.charAt(fit)) && next < text.length()) {
                next++; // 不拆代理对
            }
            if (measure.of(text.substring(0, next)) > limit) {
                break;
            }
            fit = next;
        }
        if (fit == 0) {
            fit = Character.isHighSurrogate(text.charAt(0)) && text.length() > 1 ? 2 : 1;
        }
        return fit;
    }

    /** 这些字符**后面**可以断行，断完的字符留在行尾（标点不应出现在下一行行首）。 */
    private static boolean isBreakAfter(char c) {
        return c == ' ' || c == '\t' || c == ',' || c == ';' || c == '/'
            || c == '-' || c == '\uFF0C' || c == '\u3001' || c == '\uFF1B';
    }
}
