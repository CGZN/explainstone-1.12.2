package com.ginka.explainstone.speaker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 播放模式的存档/网络读取：认不出来就回落，不能让旧数据把方块搞坏。 */
public class PlayModeTest {

    @Test
    public void readsKnownIds() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId("sequence"));
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.byId("repeat_one"));
    }

    @Test
    public void unknownIdFallsBackToSequence() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId("nonsense"));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId(""));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId(null));
    }

    @Test
    public void outOfRangeOrdinalFallsBackToSequence() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.byOrdinal(-1));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byOrdinal(99));
    }

    /**
     * 0.12.10 起随机模式关闭（决策 BL）：三个入口都要折回 SEQUENCE。
     *
     * <p>只拦命令是不够的——旧存档里可能存着 `Mode=shuffle`，网络包里也可能带着它的 ordinal，
     * 漏掉任一条，方块就又能随机播放，多端各播各的。
     */
    @Test
    public void shuffleIsFoldedBackWhileDisabled() {
        assertTrue(!PlayMode.SHUFFLE_ENABLED);
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId("shuffle"));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byOrdinal(PlayMode.SHUFFLE.ordinal()));
        assertEquals(PlayMode.SEQUENCE, PlayMode.sanitize(PlayMode.SHUFFLE));
    }

    @Test
    public void sanitizeKeepsAvailableModesAndRejectsNull() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.sanitize(null));
        assertEquals(PlayMode.SEQUENCE, PlayMode.sanitize(PlayMode.SEQUENCE));
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.sanitize(PlayMode.REPEAT_ONE));
    }

    /** 界面只放开 SEQUENCE 与 REPEAT_ONE，SHUFFLE 不在切换链里。 */
    @Test
    public void nextActiveCyclesThroughExposedModes() {
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.SEQUENCE.nextActive());
        assertEquals(PlayMode.SEQUENCE, PlayMode.REPEAT_ONE.nextActive());
        assertEquals(PlayMode.SEQUENCE, PlayMode.SHUFFLE.nextActive());
    }

    @Test
    public void translationKeyUsesId() {
        assertEquals("gui.explainstone.mode.repeat_one", PlayMode.REPEAT_ONE.getTranslationKey());
    }
}
