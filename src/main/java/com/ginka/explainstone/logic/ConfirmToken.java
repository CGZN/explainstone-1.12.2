package com.ginka.explainstone.logic;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 危险动作的二次确认：**发一个短码，再拿它换一次执行**。
 *
 * <p>为什么不是"再敲一遍命令就执行"：命令会被聊天栏的上箭头重复、会被宏重复，误触一次就够毁掉
 * 整个投放口。短码把"我想清空"从一次按键变成两次有意识的动作，而且码是这一次签发的——旧截图、
 * 别人的聊天记录里的码都用不了。
 *
 * <p>约束（三条都是刻意的）：
 * <ul>
 *   <li>**一次性**：换成功即作废，同一个码不能用第二次；</li>
 *   <li>**有时限**：{@link #TTL_MS} 之后自动失效，避免"半小时后手滑"；</li>
 *   <li>**按主体隔离**：{@code scope} 由调用方拼（玩家 + 动作），A 的码不能替 B 确认。</li>
 * </ul>
 *
 * <p>纯逻辑：时间由调用方传入（毫秒），方便单测把时钟拨快。线程安全靠 {@code synchronized}——
 * 服务端主线程与网络线程都可能碰到。
 */
public final class ConfirmToken {

    /** 短码有效期。60 秒够读完提示再敲，又不至于让码在聊天栏里躺太久。 */
    public static final long TTL_MS = 60_000L;
    /** 码的位数。6 位数字：手抄不累，猜中的概率是百万分之一，且还有一次性与时限。 */
    public static final int DIGITS = 6;

    private final SecureRandom random = new SecureRandom();
    /** scope → 待确认的码与到期时刻。 */
    private final Map<String, Pending> pending = new HashMap<String, Pending>();

    private static final class Pending {
        final String code;
        final long expiresAtMs;

        Pending(String code, long expiresAtMs) {
            this.code = code;
            this.expiresAtMs = expiresAtMs;
        }
    }

    /**
     * 为这个主体签发一个新码，**顶掉它之前那个**。
     *
     * <p>顶掉而不是并存：同一个人对同一个动作同时握着两个有效码，只说明他点了两次"清空"，
     * 让旧的作废能减少"我到底该敲哪个"的困惑。
     */
    public synchronized String issue(String scope, long nowMs) {
        expire(nowMs);
        String code = nextCode();
        pending.put(key(scope), new Pending(code, nowMs + TTL_MS));
        return code;
    }

    /**
     * 核对并消费。
     *
     * @return 码对且没过期 → {@code true}，同时把它删掉；否则 {@code false}，**不改动**现有的码
     *         （输错一次不该让原来的码失效，否则误触一次就得重新敲命令）
     */
    public synchronized boolean consume(String scope, String code, long nowMs) {
        expire(nowMs);
        if (code == null) {
            return false;
        }
        String normalized = code.trim();
        if (normalized.isEmpty()) {
            return false;
        }
        Pending entry = pending.get(key(scope));
        if (entry == null) {
            return false;
        }
        if (!entry.code.equalsIgnoreCase(normalized)) {
            return false;
        }
        pending.remove(key(scope));
        return true;
    }

    /** 主动作废（换存档、玩家退出时用得上）。 */
    public synchronized void clear(String scope) {
        pending.remove(key(scope));
    }

    /** 当前有几个待确认；只给诊断与单测用。 */
    public synchronized int size() {
        return pending.size();
    }

    private void expire(long nowMs) {
        Iterator<Map.Entry<String, Pending>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAtMs <= nowMs) {
                it.remove();
            }
        }
    }

    private String nextCode() {
        StringBuilder builder = new StringBuilder(DIGITS);
        for (int i = 0; i < DIGITS; i++) {
            builder.append((char) ('0' + random.nextInt(10)));
        }
        return builder.toString();
    }

    /** scope 允许为 null（调用方拼错时也不要 NPE，直接当空串）。 */
    private static String key(String scope) {
        return scope == null ? "" : scope;
    }
}
