package com.ginka.explainstone.client.gui;

/**
 * 状态行的**一条短消息**：设上、到期自己消失。
 *
 * <p><b>为什么需要它</b>：底部那行原来是"设了就不清"——刷新、全选、暂停都往里写一句，写完就永远
 * 停在那儿，{@code currentLine()} 再也没机会上屏。于是「已请求刷新：本地重扫 + 服务端目录（答复
 * 稍后到）」在答复早就到、甚至已经开始播放之后还挂在屏幕上（4.3.0 的 V56 ③ 实测就是这个现象），
 * 底部从此不再是"现在在干什么"。
 *
 * <p>**纯算术**：{@code now} 由调用方给（界面给 {@code world.getTotalWorldTime()}），不引任何
 * Minecraft 类型，所以能单测。到期判定是 {@code now >= until}：同一 tick 写第二条会直接覆盖第一条。
 */
public final class TransientStatus {

    private String text;
    private long until;

    /** 设一条消息，{@code ticks} 之后自动消失（至少 1 tick，0 或负数当 1）。 */
    public void set(String text, long now, int ticks) {
        this.text = text;
        this.until = now + Math.max(1, ticks);
    }

    /** 立刻撤掉（当前没消息时无害）。 */
    public void clear() {
        text = null;
        until = 0L;
    }

    /**
     * 现在该显示什么；过期返回 {@code null}，由调用方回落到底部那句实时状态。
     *
     * <p>时钟往回跳（换维度、世界重载）时 {@code now < until} 仍成立，消息会多挂一会儿——
     * 这条路径上界面本来就会被关掉，不值得为它加"时钟倒退"判定。
     */
    public String text(long now) {
        return text != null && now < until ? text : null;
    }
}
