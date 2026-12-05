package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * 状态行短消息的到期语义（4.3.2）。
 *
 * <p>守的是 V56 ③ 那个现象：消息挂上去以后必须**自己消失**，否则底部再也不会回到
 * 「正在播放 / 已暂停」——`currentLine()` 只在没消息时才上屏。
 */
public class TransientStatusTest {

    @Test
    public void messageIsVisibleUntilItsDeadline() {
        TransientStatus status = new TransientStatus();
        status.set("已请求刷新", 100L, 100);
        assertEquals("已请求刷新", status.text(100L));
        assertEquals("已请求刷新", status.text(199L));
        // 到点即撤（now >= until）：不是"到点后还要多挂一 tick"
        assertNull(status.text(200L));
        assertNull(status.text(201L));
    }

    @Test
    public void laterMessageReplacesEarlierOne() {
        TransientStatus status = new TransientStatus();
        status.set("已选 3 首", 0L, 100);
        status.set("已请求播放", 50L, 100);
        assertEquals("已请求播放", status.text(50L));
        // 第二条的期限是 150，不是第一条的 100
        assertEquals("已请求播放", status.text(149L));
        assertNull(status.text(150L));
    }

    @Test
    public void clearTakesEffectImmediately() {
        TransientStatus status = new TransientStatus();
        status.set("提交中…", 0L, 100);
        status.clear();
        assertNull(status.text(0L));
        assertNull(status.text(1L));
    }

    @Test
    public void zeroOrNegativeTicksStillLastsOneTick() {
        // 界面上不会传 0，但传了也不能变成"负的期限"（那会让消息永远挂着）
        TransientStatus status = new TransientStatus();
        status.set("x", 10L, 0);
        assertEquals("x", status.text(10L));
        assertNull(status.text(11L));
        status.set("y", 10L, -5);
        assertEquals("y", status.text(10L));
        assertNull(status.text(11L));
    }

    @Test
    public void clockGoingBackwardsKeepsTheMessage() {
        // 换维度后 totalWorldTime 会跳回去；这时消息多挂一会儿，不能反过来"永远消失"
        TransientStatus status = new TransientStatus();
        status.set("已请求刷新", 500L, 100);
        assertEquals("已请求刷新", status.text(20L));
    }
}
