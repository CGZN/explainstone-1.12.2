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

    // ---- 2.1.1 起的分层外形 ----

    /** 朝北的四层数据：模型从下往上四道台阶，单位 1/16 格。改模型就要同步改这里。 */
    private static final double[][] LEVELS_NORTH = {
        { 0.9, 0.0, 1.5, 14.4, 9.2, 12.9 },
        { 1.9, 9.2, 2.1, 13.4, 12.2, 12.4 },
        { 3.0, 12.2, 2.8, 12.0, 14.4, 12.0 },
        { 4.6, 14.4, 4.2, 10.4, 16.0, 10.8 },
    };

    @Test
    public void fourLevelsNorthMatchModel() {
        assertEquals(4, SpeakerShape.LEVEL_COUNT);
        double[][] levels = SpeakerShape.levels(0);
        assertEquals(4, levels.length);
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 6; k++) {
                assertEquals("level " + i + " coord " + k, LEVELS_NORTH[i][k] / 16.0, levels[i][k], 1e-9);
            }
        }
    }

    /** 层 0 的 x/z 就是整体外包的 x/z，高到顶：外包由最下面那一层撑出来。 */
    @Test
    public void levelZeroCarriesTheUnionFootprint() {
        double[] first = SpeakerShape.levels(0)[0];
        double[] union = SpeakerShape.bounds(0);
        assertEquals(union[0], first[0], 1e-9);
        assertEquals(union[2], first[2], 1e-9);
        assertEquals(union[3], first[3], 1e-9);
        assertEquals(union[5], first[5], 1e-9);
        assertEquals(0.0, first[1], 1e-9);
    }

    /** 从下往上逐层往里收：每一层的水平范围都必须落在下面一层的里面，否则轮廓线会交叉。 */
    @Test
    public void levelsTaperInwards() {
        double[][] levels = SpeakerShape.levels(0);
        for (int i = 1; i < levels.length; i++) {
            double[] lower = levels[i - 1];
            double[] upper = levels[i];
            assertTrue("level " + i + " minX", upper[0] > lower[0]);
            assertTrue("level " + i + " minZ", upper[2] > lower[2]);
            assertTrue("level " + i + " maxX", upper[3] < lower[3]);
            assertTrue("level " + i + " maxZ", upper[5] < lower[5]);
        }
    }

    /** 四层在竖直方向首尾相接、不留缝也不重叠：台阶是连续的。 */
    @Test
    public void levelsStackFromGroundToTop() {
        double[][] levels = SpeakerShape.levels(0);
        assertEquals(0.0, levels[0][1], 1e-9);
        assertEquals(1.0, levels[levels.length - 1][4], 1e-9);
        for (int i = 1; i < levels.length; i++) {
            assertEquals(levels[i - 1][4], levels[i][1], 1e-9);
        }
    }

    /** 每一层都要跟着朝向转；层 0 的水平范围必须与同朝向的整体外包一致（同一个转法）。 */
    @Test
    public void everyLevelFollowsFacing() {
        for (int turns = 0; turns < 4; turns++) {
            double[][] levels = SpeakerShape.levels(turns);
            double[] union = SpeakerShape.bounds(turns);
            assertEquals("turns=" + turns, union[0], levels[0][0], 1e-9);
            assertEquals("turns=" + turns, union[2], levels[0][2], 1e-9);
            assertEquals("turns=" + turns, union[3], levels[0][3], 1e-9);
            assertEquals("turns=" + turns, union[5], levels[0][5], 1e-9);
            for (double[] level : levels) {
                assertTrue("turns=" + turns, level[0] >= 0.0 && level[3] <= 1.0);
                assertTrue("turns=" + turns, level[2] >= 0.0 && level[5] <= 1.0);
            }
        }
    }

    /** 每一层返回的也是新数组，四个朝向之间不共享。 */
    @Test
    public void levelsReturnFreshArrays() {
        assertNotSame(SpeakerShape.levels(0)[0], SpeakerShape.levels(0)[0]);
    }

    // ---- 2.1.2：朝向 → 圈数的映射（2.1.1 及之前用 getHorizontalIndex，四个朝向全错位） ----

    /**
     * 朝向名 → 圈数，次序必须与 {@code blockstate} 的 {@code y} 一致（北 0 / 东 90 / 南 180 / 西 270）。
     *
     * <p>这条是 2.1.2 的回归用例：2.1.1 拿 {@code EnumFacing#getHorizontalIndex()} 当下标，
     * 而它的次序是「南 0 / 西 1 / 北 2 / 东 3」，于是朝北的方块被套上 180° 的盒子，
     * 看上去"框整体往后退出去一截"。
     */
    @Test
    public void quarterTurnsFollowBlockstateOrder() {
        assertEquals(0, SpeakerShape.quarterTurns("north"));
        assertEquals(1, SpeakerShape.quarterTurns("east"));
        assertEquals(2, SpeakerShape.quarterTurns("south"));
        assertEquals(3, SpeakerShape.quarterTurns("west"));
    }

    /** 四个水平朝向必须一一对应到四个不同的圈数，不能有俩撞一起（撞了就是某个朝向错位）。 */
    @Test
    public void quarterTurnsCoverAllFourDistinctly() {
        boolean[] seen = new boolean[4];
        for (String name : new String[] { "north", "east", "south", "west" }) {
            int turns = SpeakerShape.quarterTurns(name);
            assertTrue(name, turns >= 0 && turns < 4);
            assertTrue("duplicate turns for " + name, !seen[turns]);
            seen[turns] = true;
        }
    }

    /** 认不出的名字回落 0（朝北），与方块的默认 state 一致，不会抛异常。 */
    @Test
    public void unknownFacingFallsBackToNorth() {
        assertEquals(0, SpeakerShape.quarterTurns("up"));
        assertEquals(0, SpeakerShape.quarterTurns("down"));
        assertEquals(0, SpeakerShape.quarterTurns(""));
        assertEquals(0, SpeakerShape.quarterTurns(null));
    }

    /** 朝北拿到的那份盒子必须就是模型的原始几何，不能是别的朝向转过来的。 */
    @Test
    public void northUsesTheUnrotatedGeometry() {
        int turns = SpeakerShape.quarterTurns("north");
        double[][] levels = SpeakerShape.levels(turns);
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 6; k++) {
                assertEquals("level " + i + " coord " + k, LEVELS_NORTH[i][k] / 16.0, levels[i][k], 1e-9);
            }
        }
    }
}
