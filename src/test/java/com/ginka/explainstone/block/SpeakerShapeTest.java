package com.ginka.explainstone.block;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link SpeakerShape}：讲解石外包盒的数据与旋转方向。
 *
 * <p>这组用例锁的是 2.1.0 的改动：碰撞箱与选中框从"整个 1×1×1"收到模型实际占的
 * x 0.9–14.4、z 1.5–12.9（1/16 格）。盒子由朝北那一份旋转出来，所以**旋转方向**是这里最要紧的不变量——
 * 转反了游戏里表现成"贴边点不到 / 隔着空气被挡住"，四个朝向要一个个放才知道，肉眼很难发现。
 */
public class SpeakerShapeTest {

    /** 模型 elements 的外包（单位 1/16 格）。改模型就要同步改这里，同步改 {@code SpeakerShape}。 */
    private static final double MODEL_MIN_X = 0.9 / 16.0;
    private static final double MODEL_MIN_Z = 1.5 / 16.0;
    private static final double MODEL_MAX_X = 14.4 / 16.0;
    private static final double MODEL_MAX_Z = 12.9 / 16.0;

    @Test
    public void northBoxMatchesModelExtents() {
        double[] b = SpeakerShape.bounds(0);
        assertEquals(MODEL_MIN_X, b[0], 1e-9);
        assertEquals(0.0, b[1], 1e-9);
        assertEquals(MODEL_MIN_Z, b[2], 1e-9);
        assertEquals(MODEL_MAX_X, b[3], 1e-9);
        assertEquals(1.0, b[4], 1e-9);
        assertEquals(MODEL_MAX_Z, b[5], 1e-9);
    }

    @Test
    public void everyFacingStaysInsideTheBlock() {
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.bounds(turns);
            assertTrue("turns=" + turns, b[0] >= 0.0 && b[0] < b[3] && b[3] <= 1.0);
            assertTrue("turns=" + turns, b[2] >= 0.0 && b[2] < b[5] && b[5] <= 1.0);
        }
    }

    @Test
    public void heightIsFullBlockForEveryFacing() {
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.bounds(turns);
            assertEquals(0.0, b[1], 1e-9);
            assertEquals(1.0, b[4], 1e-9);
        }
    }

    /** 旋转 90° 后水平两个方向的跨度互换：东的 x 跨度 = 北的 z 跨度，反之亦然。 */
    @Test
    public void quarterTurnSwapsHorizontalSpans() {
        double[] north = SpeakerShape.bounds(0);
        double[] east = SpeakerShape.bounds(1);
        assertEquals(north[5] - north[2], east[3] - east[0], 1e-9);
        assertEquals(north[3] - north[0], east[5] - east[2], 1e-9);
    }

    /** 朝南是朝北转 180°，只翻水平跨度、长度不变。 */
    @Test
    public void southKeepsBothSpans() {
        double[] north = SpeakerShape.bounds(0);
        double[] south = SpeakerShape.bounds(2);
        assertEquals(north[3] - north[0], south[3] - south[0], 1e-9);
        assertEquals(north[5] - north[2], south[5] - south[2], 1e-9);
    }

    /**
     * 旋转方向：朝北时正面（格栅）在 z 小的那一侧，转 90° 到东之后它必须落在 **x 大**的那一侧；
     * 转到南落在 z 大侧；转到西落在 x 小侧。搞反了就是格栅朝里、玩家点不到正面。
     */
    @Test
    public void frontFaceFollowsFacing() {
        assertEquals(1.0 - MODEL_MIN_Z, SpeakerShape.bounds(1)[3], 1e-9); // 东：maxX
        assertEquals(1.0 - MODEL_MIN_Z, SpeakerShape.bounds(2)[5], 1e-9); // 南：maxZ
        assertEquals(MODEL_MIN_Z, SpeakerShape.bounds(3)[0], 1e-9);       // 西：minX
    }

    @Test
    public void fourTurnsReturnToStart() {
        double[] north = SpeakerShape.bounds(0);
        double[] back = SpeakerShape.bounds(4);
        for (int i = 0; i < 6; i++) {
            assertEquals(north[i], back[i], 1e-9);
        }
    }

    @Test
    public void turnsAreTakenModuloFour() {
        double[] south = SpeakerShape.bounds(2);
        double[] alsoSouth = SpeakerShape.bounds(6);
        for (int i = 0; i < 6; i++) {
            assertEquals(south[i], alsoSouth[i], 1e-9);
        }
    }

    /** 每次返回新数组：调用方（方块）会拿去构造 AABB，不能被上一次的结果污染。 */
    @Test
    public void boundsReturnAFreshArray() {
        double[] first = SpeakerShape.bounds(0);
        assertNotSame(first, SpeakerShape.bounds(0));
    }
}
