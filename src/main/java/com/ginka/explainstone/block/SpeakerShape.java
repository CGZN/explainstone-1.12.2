package com.ginka.explainstone.block;

/**
 * 讲解石的外形（按朝向），只给一个盒子。
 *
 * <p><b>纯算术，不引用任何 Minecraft 类型</b>，这样能用普通单测锁住数据与旋转方向——
 * 四个朝向里只要有一个转反了，游戏里就是"贴边点不到、隔着空气被挡住"，很难靠肉眼发现。
 *
 * <p><b>3.1.1 起讲解石只有一种外形</b>：一个能包住整个方块的**最小六面体**
 * （每个面与某个坐标平面平行、每条棱与某个坐标轴平行）。
 * 四个讲解石变体（圆石 / 花岗岩 / 闪长岩 / 安山岩）现在**共用同一套几何**
 * （母版 {@code models/block/speaker_base.json}），只在贴图上不同，所以判定也共用这一份盒子。
 *
 * <p><b>3.1.1 之前</b>讲解石有两档外形并存：旧模型是四道台阶，新模型是单盒。
 * 3.1.1 把 {@code explainstone:speaker_block} 变体与旧贴图一并去掉之后，
 * **再没有方块用台阶档**，连同旧模型的四层数据一起删除——
 * 留着它就是留一份"对应模型已不存在"的常量副本，后人改了模型也不会同步改它。
 *
 * <p>数值来自 {@code models/block/speaker_base.json} 的 17 个 element 求并集，
 * 见 {@link #SINGLE_NORTH}。
 *
 * <p>朝北时正面的格栅在 z 小的那一侧。其余三个朝向按 {@code blockstate} 里 {@code y: 90/180/270}
 * 的同一方向（自上而下看顺时针）推出：{@code (x, z) → (1 - z, x)}。
 *
 * <p><b>朝向 → 圈数要用 {@link #quarterTurns(String)}，不能用 {@code EnumFacing#getHorizontalIndex()}</b>：
 * 后者的次序是「南 0、西 1、北 2、东 3」（1.7 时代为了方块 metadata 留下来的老约定，见 1.12.2
 * {@code EnumFacing} 的构造参数），而模型按 {@code blockstate} 转的是「北 0、东 1、南 2、西 3」。
 * 2.1.1 及之前拿它当下标，四个朝向整体错位——朝北被当成 180°，框看着往后退了一截。
 */
public final class SpeakerShape {

    /**
     * 讲解石朝北时的**最小包围六面体**，单位 1/16 格。
     *
     * <p>取法：把 {@code models/block/speaker_base.json} 里 17 个 element 的
     * {@code from}/{@code to} 求并集，得到 {@code x 3–13、y 0–12、z 4–13}。
     * 这组数与上游 {@code StoneSpeaker} 的 {@code SHAPE_NORTH}
     * （{@code Shapes.box(3/16, 0, 4/16, 13/16, 12/16, 13/16)}）**逐值一致**，所以不用再手调。
     *
     * <p>注意 z 下界是 4 而不是 0：新模型的正面（格栅）朝 z 小的一侧，底座只到 z 4，
     * 后面留出的空间本来就是空的——最小包围盒不包它。
     */
    private static final double[] SINGLE_NORTH = { 3.0, 0.0, 4.0, 13.0, 12.0, 13.0 };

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
     * 讲解石的单个六面体（单位「格」，方块内相对坐标 0..1）。
     *
     * <p>就是能包住整个方块的**最小轴对齐包围盒**：每个面与某个坐标平面平行、
     * 每条棱与某个坐标轴平行。
     *
     * @param quarterTurns 顺时针 90° 的次数，按 4 取模。
     *                     与 {@code blockstate} 的 {@code y} 对齐：0 = 北、1 = 东、2 = 南、3 = 西。
     *                     由朝向换算请走 {@link #quarterTurns(String)}。
     */
    public static double[] singleBox(int quarterTurns) {
        return rotate(toBlocks(SINGLE_NORTH), quarterTurns);
    }

    /**
     * 整块的外包盒（单位「格」），与 {@link #singleBox(int)} 同值。
     *
     * <p><b>纯别名，没有自己的数据</b>：3.1.1 之前它表示"整块外包"——旧台阶模型四层
     * （{@code 0.9–14.4 / 0–16 / 1.5–12.9}）的并集，比最下面那层还高出一截；
     * 现在讲解石本身就是那个最小盒，两个名字合流。保留别名是因为既有的调用方与单测
     * 都是按这个名字写的，改名只增噪音。
     */
    public static double[] bounds(int quarterTurns) {
        return singleBox(quarterTurns);
    }

    /**
     * 颂美铃（壁挂薄片）朝北时的外包，单位 1/16 格，取自
     * {@code models/block/songmelyn_block.json} 的 elements：
     * 后板 x 2.6–13.4 / y 1.6–14.8 / z 14.6–15.9，前面板 x 2.24–13.76 / y 1.2–15.2 / z 11.2–14.6。
     *
     * <p>两者取并集：x 2.24–13.76、y 1.2–15.2、z 11.2–15.9。
     *
     * <p><b>3.1.5 起宽度收窄 10%</b>：模型沿 x 以方块中心 8.0 为轴缩到 90%（{@code x → 8 + (x-8)×0.9}），
     * y / z 不动——贴墙的那一面必须还在原位，否则方块会浮离墙面。
     *
     * <p><b>3.1.6 起 z 下界由 10.8 收到 11.2</b>：原来凸在板前的那块铭牌（{@code z 10.8–11.22}，
     * 上面就是黑圆加白三角的徽记）连同贴图一起删了，正面最外侧只剩前面板的 11.2。
     * 判定框必须跟着退，否则方块前面会留 0.4/16 格点不到的空隙。
     *
     * <p>这个常量跟着模型一起改，{@code SongmelynShapeTest} 与
     * {@code SpeakerModelConsistencyTest} 都会核对两者是否一致。
     */
    private static final double[] WALL_NORTH = { 2.24, 1.2, 11.2, 13.76, 15.2, 15.9 };

    /**
     * 颂美铃的单个薄片盒（它始终只有一层；讲解石 3.1.1 起也是一个盒子，两者在这里不再有"层数"差别）。
     *
     * <p>朝向换算与 {@link #singleBox(int)} 完全同一套：{@code blockstate} 的 {@code y} 顺时针，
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
