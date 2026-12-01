package com.ginka.explainstone.block;

/**
 * 讲解石的外形（按朝向），逐层给出，不是一个大外包。
 *
 * <p><b>纯算术，不引用任何 Minecraft 类型</b>，这样能用普通单测锁住数据与旋转方向——
 * 四个朝向里只要有一个转反了，游戏里就是"贴边点不到、隔着空气被挡住"，很难靠肉眼发现。
 *
 * <p>数值来自 {@code models/block/speaker_block.json} 的 elements（单位 1/16 格）。模型从下往上
 * <b>一道台阶段往里收一次</b>，所以外盒也必须分层，否则最上面那圈会把整块方块的平面都盖住：
 *
 * <table>
 *   <tr><th>层</th><th>y</th><th>x</th><th>z</th><th>对应 elements</th></tr>
 *   <tr><td>0</td><td>0 – 9.2</td><td>0.9 – 14.4</td><td>1.5 – 12.9</td><td>两侧立柱 + 底座 + 主箱体</td></tr>
 *   <tr><td>1</td><td>9.2 – 12.2</td><td>1.9 – 13.4</td><td>2.1 – 12.4</td><td>9.2 高的那圈檐</td></tr>
 *   <tr><td>2</td><td>12.2 – 14.4</td><td>3.0 – 12.0</td><td>2.8 – 12.0</td><td>12.2 那圈</td></tr>
 *   <tr><td>3</td><td>14.4 – 16.0</td><td>4.6 – 10.4</td><td>4.2 – 10.8</td><td>顶部小方块</td></tr>
 * </table>
 *
 * <p>朝北时正面的格栅在 z 小的那一侧。其余三个朝向由 {@link #levels(int)} 按 {@code blockstate}
 * 里 {@code y: 90/180/270} 的同一方向（自上而下看顺时针）推出：{@code (x, z) → (1 - z, x)}。
 *
 * <p><b>朝向 → 圈数要用 {@link #quarterTurns(String)}，不能用 {@code EnumFacing#getHorizontalIndex()}</b>：
 * 后者的次序是「南 0、西 1、北 2、东 3」（1.7 时代为了方块 metadata 留下来的老约定，见 1.12.2
 * {@code EnumFacing} 的构造参数），而模型按 {@code blockstate} 转的是「北 0、东 1、南 2、西 3」。
 * 2.1.1 及之前拿它当下标，四个朝向整体错位——朝北被当成 180°，框看着往后退了一截。
 */
public final class SpeakerShape {

    /** 模型从地面长到 16/16，竖直方向不随朝向变化。 */
    public static final double MIN_Y = 0.0;
    public static final double MAX_Y = 1.0;

    /** 层数。层 0 在最下，往上逐层往里收。 */
    public static final int LEVEL_COUNT = 4;

    /**
     * 朝北时的逐层外形，单位 1/16 格。
     * 每项 {@code {minX, minY, minZ, maxX, maxY, maxZ}}，下标就是层号。
     */
    private static final double[][] LEVELS_NORTH = {
        { 0.9, 0.0, 1.5, 14.4, 9.2, 12.9 },
        { 1.9, 9.2, 2.1, 13.4, 12.2, 12.4 },
        { 3.0, 12.2, 2.8, 12.0, 14.4, 12.0 },
        { 4.6, 14.4, 4.2, 10.4, 16.0, 10.8 },
    };

    private SpeakerShape() {
    }

    /**
     * 朝向名（{@code EnumFacing#getName2()}，即 {@code "north"} 等）→ 顺时针四分之一圈数。
     *
     * <p>只认四个水平朝向；认不出的（含 {@code "up"} / {@code "down"}）回落 0，与
     * {@code withProperty(FACING, NORTH)} 的默认值一致。
     *
     * <p><b>不要换回 {@code getHorizontalIndex()}</b>：那是「南 0、西 1、北 2、东 3」的老次序。
     * 这里要的是 {@code blockstate} 的 {@code y: 0/90/180/270} 次序：「北 0、东 1、南 2、西 3」。
     */
    public static int quarterTurns(String facingName) {
        if ("east".equals(facingName)) {
            return 1;
        }
        if ("south".equals(facingName)) {
            return 2;
        }
        if ("west".equals(facingName)) {
            return 3;
        }
        return 0;
    }

    /**
     * 逐层外形：{@code result[层号]} = {@code {minX, minY, minZ, maxX, maxY, maxZ}}，单位「格」。
     *
     * <p>坐标系是**方块内的相对坐标 0..1**，与 {@code Block#getBoundingBox} 的契约一致；
     * 不要在这里做 {@code offset(pos)}，调用方会再加一次偏移。
     *
     * @param quarterTurns 顺时针 90° 的次数，按 4 取模。
     *                     与 {@code blockstate} 的 {@code y} 对齐：0 = 北、1 = 东、2 = 南、3 = 西。
     *                     由朝向换算请走 {@link #quarterTurns(String)}。
     */
    public static double[][] levels(int quarterTurns) {
        double[][] out = new double[LEVEL_COUNT][];
        for (int i = 0; i < LEVEL_COUNT; i++) {
            out[i] = rotate(toBlocks(LEVELS_NORTH[i]), quarterTurns);
        }
        return out;
    }

    /**
     * 整块的外包盒，返回 {@code {minX, minY, minZ, maxX, maxY, maxZ}}，单位「格」。
     *
     * <p>射线追踪与"这一块大概占哪"用它；真正的碰撞与轮廓线用 {@link #levels(int)}。
     * 外包盒是层 0 的 x/z 加上 0–16 的整高，所以上方那圈会盖到空气里——这正是要分层的理由。
     */
    public static double[] bounds(int quarterTurns) {
        return rotate(new double[] {
            LEVELS_NORTH[0][0] / 16.0, MIN_Y, LEVELS_NORTH[0][2] / 16.0,
            LEVELS_NORTH[0][3] / 16.0, MAX_Y, LEVELS_NORTH[0][5] / 16.0,
        }, quarterTurns);
    }

    /**
     * 颂美铃（壁挂薄片）朝北时的外包，单位 1/16 格，取自
     * {@code models/block/songmelyn_block.json} 的 elements：
     * 后板 x 2.0–14.0 / y 1.6–14.8 / z 14.6–15.9，前面板 x 1.6–14.4 / y 1.2–15.2 / z 11.2–14.6，
     * 铭牌 x 6.6–9.4 / y 12.1–14.9 / z 10.8–11.22（铭牌是正面凸出的那一条，z 到 10.8）。
     *
     * <p>三者取并集：x 1.6–14.4、y 1.2–15.2、z 10.8–15.9。**z 下界 10.8 是有意义的**——
     * 旧版硬编码成 11.0，铭牌凸出的那 0.2/16 就落在判定框外面，正面上一条点不到。
     */
    private static final double[] WALL_NORTH = { 1.6, 1.2, 10.8, 14.4, 15.2, 15.9 };

    /**
     * 颂美铃的单个薄片盒（它只有一层，不像讲解石分四层台阶）。
     *
     * <p>朝向换算与 {@link #levels(int)} 完全同一套：{@code blockstate} 的 {@code y} 顺时针，
     * 朝北时贴着 z 大侧、正面朝 z 小侧。
     */
    public static double[] wallBounds(int quarterTurns) {
        return rotate(toBlocks(WALL_NORTH), quarterTurns);
    }

    /** 1/16 格 → 格。 */
    private static double[] toBlocks(double[] sixteenths) {
        return new double[] {
            sixteenths[0] / 16.0, sixteenths[1] / 16.0, sixteenths[2] / 16.0,
            sixteenths[3] / 16.0, sixteenths[4] / 16.0, sixteenths[5] / 16.0,
        };
    }

    /** 绕方块中心的 y 轴顺时针旋转（自上而下看），{@code (x, z) → (1 - z, x)}。 */
    private static double[] rotate(double[] box, int quarterTurns) {
        double minX = box[0];
        double minY = box[1];
        double minZ = box[2];
        double maxX = box[3];
        double maxY = box[4];
        double maxZ = box[5];
        for (int i = 0; i < (quarterTurns & 3); i++) {
            double nextMinX = 1.0 - maxZ;
            double nextMaxX = 1.0 - minZ;
            double nextMinZ = minX;
            double nextMaxZ = maxX;
            minX = nextMinX;
            maxX = nextMaxX;
            minZ = nextMinZ;
            maxZ = nextMaxZ;
        }
        return new double[] { minX, minY, minZ, maxX, maxY, maxZ };
    }
}
