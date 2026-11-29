package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/** U21「提交并播放」的三条分支。 */
public class SubmitAndPlayTest {

    private static List<String> list(String... names) {
        return new ArrayList<String>(Arrays.asList(names));
    }

    @Test
    public void differentListIsCovered() {
        assertEquals(SubmitAndPlay.Decision.COVER,
            SubmitAndPlay.decide(list("a.ogg", "b.ogg"), list("c.ogg")));
    }

    @Test
    public void identicalListOnlyPlays() {
        // 不写列表：既防"手滑点一下把正在播的那首打断"，也不刷 configured 与操作者
        assertEquals(SubmitAndPlay.Decision.PLAY_ONLY,
            SubmitAndPlay.decide(list("a.ogg", "b.ogg"), list("a.ogg", "b.ogg")));
    }

    @Test
    public void reorderedListCountsAsDifferent() {
        // 顺序就是播放顺序，换了顺序必须真写一遍，否则"从第一首开头"落到的是另一首
        assertEquals(SubmitAndPlay.Decision.COVER,
            SubmitAndPlay.decide(list("b.ogg", "a.ogg"), list("a.ogg", "b.ogg")));
    }

    @Test
    public void sameSizeDifferentContentIsCovered() {
        assertEquals(SubmitAndPlay.Decision.COVER,
            SubmitAndPlay.decide(list("a.ogg", "x.ogg"), list("a.ogg", "b.ogg")));
    }

    @Test
    public void emptySelectionIsRejected() {
        assertEquals(SubmitAndPlay.Decision.EMPTY,
            SubmitAndPlay.decide(Collections.<String>emptyList(), list("a.ogg")));
        // 方块本来就没列表时同样拒收：空列表没有任何可播的东西
        assertEquals(SubmitAndPlay.Decision.EMPTY,
            SubmitAndPlay.decide(Collections.<String>emptyList(), Collections.<String>emptyList()));
    }

    @Test
    public void emptyIsCheckedBeforeEquality() {
        // 两边都空时若先判"一致"会走 PLAY_ONLY，等于放一个空动作过去——
        // 顺序写反了不会报错，只会让"空列表点一下"变成静默无效
        assertEquals(SubmitAndPlay.Decision.EMPTY, SubmitAndPlay.decide(null, null));
    }

    @Test
    public void emptyCurrentListIsCoveredWhenSomethingIsChecked() {
        assertEquals(SubmitAndPlay.Decision.COVER,
            SubmitAndPlay.decide(list("a.ogg"), Collections.<String>emptyList()));
    }
}
