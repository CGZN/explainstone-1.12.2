package com.ginka.explainstone.block;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link SpeakerShape}：讲解石判定盒的数据与旋转方向。
 *
 * <p>这组用例锁的是 3.1.1 之后的口径：讲解石只有**一个**外形——
 * 能包住整个方块的最小轴对齐包围盒（朝北 x 3–13、y 0–12、z 4–13，单位 1/16 格）。
 *
 * <p>盒子由朝北那一份旋转出来，所以**旋转方向**是这里最要紧的不变量——
 * 转反了游戏里表现成"贴边点不到 / 隔着空气被挡住"，四个朝向要一个个放才知道，肉眼很难发现。
 */
public class SpeakerShapeTest {

    /** 母版 {@code models/block/speaker_base.json} 的 17 个 element 求并集（单位 1/16 格）。 */
    private static final double MIN_X = 3.0 / 16.0;
    private static final double MIN_Y = 0.0;
    private static final double MIN_Z = 4.0 / 16.0;
    private static final double MAX_X = 13.0 / 16.0;
    private static final double MAX_Y = 12.0 / 16.0;
    private static final double MAX_Z = 13.0 / 16.0;

    @Test
    public void northBoxMatchesModelExtents() {
        double[] b = SpeakerShape.bounds(0);
        assertEquals(MIN_X, b[0], 1e-9);
        assertEquals(MIN_Y, b[1], 1e-9);
        assertEquals(MIN_Z, b[2], 1e-9);
        assertEquals(MAX_X, b[3], 1e-9);
        assertEquals(MAX_Y, b[4], 1e-9);
        assertEquals(MAX_Z, b[5], 1e-9);
    }

    /**
     * 旋转必须是**刚体变换**：四个朝向的水平面积一致、高度不变。
     *
     * <p>这里原本是一条 {@code bounds(turns) == singleBox(turns)} 的用例——但 {@code bounds}
     * 的实现就是 {@code return singleBox(...)}，那条断言永远成立，测不出任何东西
     * （空转用例比没有用例更坏：它让人以为这块被守住了）。换成真会写坏的不变量：
     * 谁把 {@link SpeakerShape} 的旋转改成"乘个系数"或"只翻一个方向"，面积与高度立刻对不上。
     */
    @Test
    public void rotationIsRigidForEveryFacing() {
        double[] north = SpeakerShape.bounds(0);
        double area = (north[3] - north[0]) * (north[5] - north[2]);
        double height = north[4] - north[1];
        assertTrue("朝北的面积应当为正", area > 0.0);
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.bounds(turns);
            assertEquals("turns=" + turns, area, (b[3] - b[0]) * (b[5] - b[2]), 1e-9);
            assertEquals("turns=" + turns, height, b[4] - b[1], 1e-9);
        }
    }

    @Test
    public void everyFacingStaysInsideTheBlock() {
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.bounds(turns);
            assertTrue("turns=" + turns, b[0] >= 0.0 && b[0] < b[3] && b[3] <= 1.0);
            assertTrue("turns=" + turns, b[2] >= 0.0 && b[2] < b[5] && b[5] <= 1.0);
        }
    }

    /** 竖直方向不随朝向变：模型只到 12/16（不是满高 16/16）。 */
    @Test
    public void heightIsTheSameForEveryFacing() {
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.bounds(turns);
            assertEquals("turns=" + turns, MIN_Y, b[1], 1e-9);
            assertEquals("turns=" + turns, MAX_Y, b[4], 1e-9);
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
        assertEquals(1.0 - MIN_Z, SpeakerShape.bounds(1)[3], 1e-9); // 东：maxX
        assertEquals(1.0 - MIN_Z, SpeakerShape.bounds(2)[5], 1e-9); // 南：maxZ
        assertEquals(MIN_Z, SpeakerShape.bounds(3)[0], 1e-9);       // 西：minX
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
        assertNotSame(SpeakerShape.bounds(0), SpeakerShape.bounds(0));
    }

    // ---- 朝向 → 圈数的映射（2.1.2 起的回归用例，一直有效） ----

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
        double[] box = SpeakerShape.singleBox(turns);
        double[] expected = { MIN_X, MIN_Y, MIN_Z, MAX_X, MAX_Y, MAX_Z };
        for (int i = 0; i < 6; i++) {
            assertEquals("coord " + i, expected[i], box[i], 1e-9);
        }
    }
}
