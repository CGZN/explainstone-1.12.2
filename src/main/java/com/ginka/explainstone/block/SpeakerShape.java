package com.ginka.explainstone.block;

/**
 * 讲解石的外包盒（按朝向）。
 *
 * <p><b>纯算术，不引用任何 Minecraft 类型</b>，这样能用普通单测锁住数据与旋转方向——
 * 四个朝向里只要有一个转反了，游戏里就是"贴边点不到、隔着空气被挡住"，很难靠肉眼发现。
 *
 * <p>数值来自 {@code models/block/speaker_block.json} 的 elements 外包（单位 1/16 格）：
 * <b>x 0.9–14.4、y 0–16.0、z 1.5–12.9</b>。朝北时正面的格栅在 z 小的那一侧。
 * 其余三个朝向由 {@link #bounds(int)} 按 {@code blockstate} 里 {@code y: 90/180/270}
 * 的同一方向（自上而下看顺时针）推出。
 */
public final class SpeakerShape {

    /** 模型从地面长到 16/16，竖直方向不随朝向变化。 */
    public static final double MIN_Y = 0.0;
    public static final double MAX_Y = 1.0;

    /** 朝北时的盒子：{minX, minZ, maxX, maxZ}，单位「格」。 */
    private static final double[] NORTH = {
        0.9 / 16.0, 1.5 / 16.0, 14.4 / 16.0, 12.9 / 16.0,
    };

    private SpeakerShape() {
    }

    /**
     * 取某个朝向的外包盒，返回 {@code {minX, minY, minZ, maxX, maxY, maxZ}}。
     *
     * <p>坐标系是**方块内的相对坐标 0..1**，与 {@code Block#getBoundingBox} 的契约一致；
     * 不要在这里做 {@code offset(pos)}，调用方会再加一次偏移。
     *
     * @param quarterTurns 顺时针 90° 的次数，按 4 取模。
     *                     与 {@code EnumFacing#getHorizontalIndex()} 对齐：
     *                     0 = 北、1 = 东、2 = 南、3 = 西
     */
    public static double[] bounds(int quarterTurns) {
        double minX = NORTH[0];
        double minZ = NORTH[1];
        double maxX = NORTH[2];
        double maxZ = NORTH[3];
        for (int i = 0; i < (quarterTurns & 3); i++) {
            // 自上而下看顺时针 90°：(x, z) → (1 - z, x)
            double nextMinX = 1.0 - maxZ;
            double nextMaxX = 1.0 - minZ;
            double nextMinZ = minX;
            double nextMaxZ = maxX;
            minX = nextMinX;
            maxX = nextMaxX;
            minZ = nextMinZ;
            maxZ = nextMaxZ;
        }
        return new double[] { minX, MIN_Y, minZ, maxX, MAX_Y, maxZ };
    }
}
