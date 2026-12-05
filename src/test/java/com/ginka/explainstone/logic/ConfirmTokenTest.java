package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 二次确认短码：一次性、有时限、按主体隔离。 */
public class ConfirmTokenTest {

    private static final long NOW = 1_000_000L;

    @Test
    public void issuedCodeIsSixDigits() {
        String code = new ConfirmToken().issue("purge:alice", NOW);
        assertEquals(ConfirmToken.DIGITS, code.length());
        for (int i = 0; i < code.length(); i++) {
            assertTrue("短码只该有数字: " + code, Character.isDigit(code.charAt(i)));
        }
    }

    @Test
    public void correctCodeIsAcceptedOnce() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        assertTrue(tokens.consume("purge:alice", code, NOW));
        // 一次性：同一个码不能用第二次
        assertFalse(tokens.consume("purge:alice", code, NOW));
        assertEquals(0, tokens.size());
    }

    @Test
    public void wrongCodeDoesNotBurnThePendingOne() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        assertFalse(tokens.consume("purge:alice", "000000", NOW));
        // 输错一次不该让原来的码失效，否则误触一次就得重新敲命令
        assertTrue(tokens.consume("purge:alice", code, NOW));
    }

    @Test
    public void expiredCodeIsRejected() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        assertFalse(tokens.consume("purge:alice", code, NOW + ConfirmToken.TTL_MS));
        assertEquals(0, tokens.size());
    }

    @Test
    public void justBeforeDeadlineStillWorks() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        assertTrue(tokens.consume("purge:alice", code, NOW + ConfirmToken.TTL_MS - 1L));
    }

    @Test
    public void scopesAreIsolated() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        // 同一个码，换个人 / 换个动作都不算数
        assertFalse(tokens.consume("purge:bob", code, NOW));
        assertFalse(tokens.consume("other:alice", code, NOW));
        assertTrue(tokens.consume("purge:alice", code, NOW));
    }

    @Test
    public void reissueReplacesTheOldCode() {
        ConfirmToken tokens = new ConfirmToken();
        String first = tokens.issue("purge:alice", NOW);
        String second = tokens.issue("purge:alice", NOW);
        assertNotEquals(first, second);
        assertEquals(1, tokens.size());
        assertFalse(tokens.consume("purge:alice", first, NOW));
        assertTrue(tokens.consume("purge:alice", second, NOW));
    }

    @Test
    public void codeIsTrimmedAndCaseInsensitive() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        assertTrue(tokens.consume("purge:alice", "  " + code + "  ", NOW));
    }

    @Test
    public void nullAndBlankAreRejected() {
        ConfirmToken tokens = new ConfirmToken();
        tokens.issue("purge:alice", NOW);
        assertFalse(tokens.consume("purge:alice", null, NOW));
        assertFalse(tokens.consume("purge:alice", "   ", NOW));
        assertEquals(1, tokens.size());
    }

    @Test
    public void clearDropsPendingCode() {
        ConfirmToken tokens = new ConfirmToken();
        String code = tokens.issue("purge:alice", NOW);
        tokens.clear("purge:alice");
        assertFalse(tokens.consume("purge:alice", code, NOW));
        assertEquals(0, tokens.size());
    }
}
