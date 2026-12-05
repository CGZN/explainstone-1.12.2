package com.ginka.explainstone.logic;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 提交新鲜度：三处都为空才算新提交，任何一处残留都不转移归属。 */
public class SubmissionRuleTest {

    @Test
    public void allClearIsFresh() {
        assertTrue(SubmissionRule.isFresh(false, false, false));
    }

    @Test
    public void anyLeftoverIsNotFresh() {
        // 三种残留各自都要拦住：漏一种就等于把别人的文件判给了上传者
        assertFalse(SubmissionRule.isFresh(true, false, false));
        assertFalse(SubmissionRule.isFresh(false, true, false));
        assertFalse(SubmissionRule.isFresh(false, false, true));
    }

    @Test
    public void severalLeftoversAreNotFresh() {
        assertFalse(SubmissionRule.isFresh(true, true, false));
        assertFalse(SubmissionRule.isFresh(true, false, true));
        assertFalse(SubmissionRule.isFresh(false, true, true));
        assertFalse(SubmissionRule.isFresh(true, true, true));
    }
}
