package com.ginka.explainstone.speaker;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 播放模式的存档/网络读取：认不出来就回落，不能让旧数据把方块搞坏。 */
public class PlayModeTest {

    /** 只有两个值。加第三个值之前先想清楚"服务端权威、所有人听同一首"还成不成立。 */
    @Test
    public void hasExactlySequenceAndRepeatOne() {
        assertEquals(2, PlayMode.values().length);
        assertEquals(2, PlayMode.ACTIVE.size());
    }

    @Test
    public void readsKnownIds() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId("sequence"));
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.byId("repeat_one"));
    }

    /** 认不出来的 id 都回落 SEQUENCE：老存档里可能留着某个已不存在的模式名。 */
    @Test
    public void unknownIdFallsBackToSequence() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId("nonsense"));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId(""));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byId(null));
    }

    /** 越界 ordinal 同样回落：存档里写过第三个值时，它的 ordinal 现在已没有对应项。 */
    @Test
    public void outOfRangeOrdinalFallsBackToSequence() {
        assertEquals(PlayMode.SEQUENCE, PlayMode.byOrdinal(-1));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byOrdinal(2));
        assertEquals(PlayMode.SEQUENCE, PlayMode.byOrdinal(99));
    }

    /** 界面只放开 SEQUENCE 与 REPEAT_ONE。 */
    @Test
    public void nextActiveCyclesThroughExposedModes() {
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.SEQUENCE.nextActive());
        assertEquals(PlayMode.SEQUENCE, PlayMode.REPEAT_ONE.nextActive());
    }

    @Test
    public void translationKeyUsesId() {
        assertEquals("gui.explainstone.mode.repeat_one", PlayMode.REPEAT_ONE.getTranslationKey());
    }
}
