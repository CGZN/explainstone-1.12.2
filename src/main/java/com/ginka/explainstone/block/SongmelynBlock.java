package com.ginka.explainstone.block;

import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;

/**
 * 颂美铃：壁挂式音响。
 *
 * <p>朝向与 playing 状态都在父类 {@link SpeakerBlock} 里，这里只负责按薄片模型收窄碰撞箱与
 * 选中框；名字走语言文件（{@code tile.explainstone.songmelyn_block.name}），Java 侧不再存中文。
 *
 * <p><b>注意</b>：上游并没有"必须贴墙才能放置"的约束（没有 canPlaceBlockAt 之类的判断），
 * 只是在 {@code SongmelynBlock} 里把 shape / collisionShape 换成了按朝向分的薄片。
 * 下面四个盒子直接取自上游，数值与本地模型几何吻合（模型 z 方向占用 10.8–15.9）。
 * 缺了这段就是满方块碰撞箱：看着是薄片，实际隔着一整个方块就被挡住。
 */
public class SongmelynBlock extends SpeakerBlock {

    private static final AxisAlignedBB SHAPE_NORTH =
        new AxisAlignedBB(1.5 / 16.0, 1.0 / 16.0, 11.0 / 16.0, 14.5 / 16.0, 15.2 / 16.0, 16.0 / 16.0);
    private static final AxisAlignedBB SHAPE_SOUTH =
        new AxisAlignedBB(1.5 / 16.0, 1.0 / 16.0, 0.0 / 16.0, 14.5 / 16.0, 15.2 / 16.0, 5.0 / 16.0);
    private static final AxisAlignedBB SHAPE_EAST =
        new AxisAlignedBB(0.0 / 16.0, 1.0 / 16.0, 1.5 / 16.0, 5.0 / 16.0, 15.2 / 16.0, 14.5 / 16.0);
    private static final AxisAlignedBB SHAPE_WEST =
        new AxisAlignedBB(11.0 / 16.0, 1.0 / 16.0, 1.5 / 16.0, 16.0 / 16.0, 15.2 / 16.0, 14.5 / 16.0);

    private static AxisAlignedBB shapeOf(IBlockState state) {
        EnumFacing facing = state.getValue(FACING);
        switch (facing) {
            case SOUTH:
                return SHAPE_SOUTH;
            case EAST:
                return SHAPE_EAST;
            case WEST:
                return SHAPE_WEST;
            default:
                return SHAPE_NORTH;
        }
    }

    /**
     * 选中框 / 渲染轮廓。
     *
     * <p><b>返回值必须是方块内相对坐标（0..1）</b>，不能自己 {@code offset(pos)}——
     * 1.12.2 的调用方（{@code Block.addCollisionBoxToList}、{@code getSelectedBoundingBox}）
     * 会统一做一次偏移。这里多加一次会把盒子整体推到两个方块之外，
     * 表现为选不中、没有轮廓线、也不产生碰撞，但 TNT 仍能炸掉。
     */
    @Override
    public AxisAlignedBB getBoundingBox(IBlockState state, IBlockAccess source, BlockPos pos) {
        return shapeOf(state);
    }

    /** 碰撞箱。语义同 {@link #getBoundingBox}，同样是相对坐标。 */
    @Override
    public AxisAlignedBB getCollisionBoundingBox(IBlockState state, IBlockAccess worldIn, BlockPos pos) {
        return shapeOf(state);
    }
}
