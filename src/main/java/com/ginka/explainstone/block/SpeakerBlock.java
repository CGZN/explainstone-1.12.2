package com.ginka.explainstone.block;

import java.util.Locale;

import com.ginka.explainstone.net.PacketOpenSpeaker;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import net.minecraft.block.Block;
import net.minecraft.block.SoundType;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.PropertyBool;
import net.minecraft.block.properties.PropertyDirection;
import net.minecraft.block.state.BlockStateContainer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;

/**
 * 讲解石方块。6 个材质变体共用这一个类，差异只体现在 registryName 与贴图上。
 *
 * <p>状态与原模组对齐：{@code facing}（水平朝向）+ {@code playing}（是否在播放）。
 * {@code playing} 只由服务端写入（界面按钮 → 数据包 → 服务端），客户端扫描到状态变化
 * 后自行起停音频。
 *
 * <p><b>显示名走语言文件</b>：{@code tile.explainstone.<registryName>.name}。0.7.0 之前在
 * 这里存了一个中文字面量给界面当标题，英文客户端会看到"讲解石"。
 */
public class SpeakerBlock extends Block {

    public static final PropertyDirection FACING =
        PropertyDirection.create("facing", EnumFacing.Plane.HORIZONTAL);
    public static final PropertyBool PLAYING = PropertyBool.create("playing");

    /**
     * 四个朝向的外包盒，下标就是 {@link EnumFacing#getHorizontalIndex()}（北 0 / 东 1 / 南 2 / 西 3）。
     *
     * <p>盒子由 {@link SpeakerShape} 从模型几何算出来，这里只做一次转换。以前不覆写
     * {@code getBoundingBox} 时，判定是整个 1×1×1：模型明明只有 x 0.9–14.4、z 1.5–12.9（1/16 格），
     * 表现为"贴着边点不到""明明没挡住却挡视线"。
     */
    private static final AxisAlignedBB[] BODY = {
        toBox(SpeakerShape.bounds(0)),
        toBox(SpeakerShape.bounds(1)),
        toBox(SpeakerShape.bounds(2)),
        toBox(SpeakerShape.bounds(3)),
    };

    private static AxisAlignedBB toBox(double[] bounds) {
        return new AxisAlignedBB(bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5]);
    }

    public SpeakerBlock() {
        super(Material.ROCK);
        setHardness(2.0F);
        setResistance(6.0F);
        setSoundType(SoundType.STONE);
        // 对应原模组的 noOcclusion()：模型不是满立方体，不能遮挡邻面、不能挡光
        setLightOpacity(0);
        setDefaultState(blockState.getBaseState()
            .withProperty(FACING, EnumFacing.NORTH)
            .withProperty(PLAYING, Boolean.FALSE));
    }

    @Override
    public boolean isOpaqueCube(IBlockState state) {
        return false;
    }

    @Override
    public boolean isFullCube(IBlockState state) {
        return false;
    }

    @Override
    public boolean isNormalCube(IBlockState state) {
        return false;
    }

    /**
     * 外形 = 模型外包。同时决定**选中框与渲染轮廓**：
     * {@code Block#getSelectedBoundingBox} 默认就是拿这个盒子再 {@code offset(pos)}。
     */
    @Override
    public AxisAlignedBB getBoundingBox(IBlockState state, IBlockAccess source, BlockPos pos) {
        return bodyOf(state);
    }

    /** 碰撞箱与外形同一份盒子；返回值同样是相对坐标，不要自己加偏移。 */
    @Override
    public AxisAlignedBB getCollisionBoundingBox(IBlockState state, IBlockAccess worldIn, BlockPos pos) {
        return bodyOf(state);
    }

    private static AxisAlignedBB bodyOf(IBlockState state) {
        return BODY[state.getValue(FACING).getHorizontalIndex()];
    }

    @Override
    protected BlockStateContainer createBlockState() {
        return new BlockStateContainer(this, FACING, PLAYING);
    }

    @Override
    public int getMetaFromState(IBlockState state) {
        int meta = state.getValue(FACING).getHorizontalIndex();
        if (state.getValue(PLAYING)) {
            meta |= 4;
        }
        return meta;
    }

    @Override
    public IBlockState getStateFromMeta(int meta) {
        return getDefaultState()
            .withProperty(FACING, EnumFacing.getHorizontal(meta & 3))
            .withProperty(PLAYING, (meta & 4) != 0);
    }

    @Override
    public IBlockState getStateForPlacement(World world, BlockPos pos, EnumFacing facing,
                                            float hitX, float hitY, float hitZ,
                                            int meta, EntityLivingBase placer, EnumHand hand) {
        return getDefaultState().withProperty(FACING, placer.getHorizontalFacing().getOpposite());
    }

    @Override
    public boolean hasTileEntity(IBlockState state) {
        return true;
    }

    @Override
    public TileEntity createTileEntity(World world, IBlockState state) {
        return new SpeakerTileEntity();
    }

    /**
     * 放下方块后，把这块**新的、空的状态**推给附近客户端。
     *
     * <p>不推的话，同一坐标上「打掉旧的 → 放新的」会让客户端继续拿着旧快照：曲目、进度都还在，
     * 状态还写着 PLAYING（于是进度照走），但方块本身是空的（于是没声音、没粒子）。
     */
    @Override
    public void onBlockPlacedBy(World world, BlockPos pos, IBlockState state,
                                EntityLivingBase placer, ItemStack stack) {
        super.onBlockPlacedBy(world, pos, state, placer, stack);
        if (!world.isRemote) {
            TileEntity raw = world.getTileEntity(pos);
            if (raw instanceof SpeakerTileEntity) {
                ((SpeakerTileEntity) raw).broadcastState();
            }
        }
    }

    /**
     * 右键：**服务端**发一条"开界面"的包（{@code PacketOpenSpeaker}）。
     *
     * <p>为什么由服务端发起：界面里能改的是服务端数据，打开动作必须先过距离与方块类型校验。
     * 客户端自己 {@code displayGuiScreen} 等于把"能不能改这块方块"的决定权交给客户端。
     *
     * <p>旧界面（0.8.7 删除）是在客户端直接开的，且打开时按本设备缓存顺手改写了服务端列表
     * （73 首被清成 0 的事故）——新的这条路径只有"请打开"一个参数，不携带任何列表数据，
     * 从结构上避免重演。
     */
    @Override
    public boolean onBlockActivated(World world, BlockPos pos, IBlockState state, EntityPlayer player,
                                    EnumHand hand, EnumFacing facing,
                                    float hitX, float hitY, float hitZ) {
        // 副手不重复触发
        if (hand != EnumHand.MAIN_HAND) {
            return true;
        }
        if (!world.isRemote && player instanceof EntityPlayerMP) {
            EntityPlayerMP serverPlayer = (EntityPlayerMP) player;
            if (!(world.getTileEntity(pos) instanceof SpeakerTileEntity)) {
                // 方块在、实体不在（区块刚加载/被别的模组动过）：明说，别让玩家对着空气右键
                serverPlayer.sendMessage(new TextComponentTranslation("gui.explainstone.block_missing"));
                Log.warn("open rejected tile-missing player=" + serverPlayer.getName()
                    + " pos=" + pos);
                return true;
            }
            // 与界面里的写操作同一道门槛：8 格。远处右键会被明确拒掉而不是开出一个改不动的界面
            if (serverPlayer.getDistanceSq(pos) > 64.0D) {
                serverPlayer.sendMessage(new TextComponentTranslation("msg.explainstone.too_far",
                    String.format(Locale.ROOT, "%.1f",
                        Double.valueOf(Math.sqrt(serverPlayer.getDistanceSq(pos)))),
                    "8"));
                Log.warn("open rejected too-far player=" + serverPlayer.getName()
                    + " pos=" + pos + " dist=" + String.format(Locale.ROOT, "%.1f",
                        Double.valueOf(Math.sqrt(serverPlayer.getDistanceSq(pos)))));
                return true;
            }
            // 走统一的入口发送点：ITEM 之类的未实现来源在那一处就拒收并留痕（PLAN §4.8）
            PacketOpenSpeaker.sendEntry(serverPlayer, pos, Protocol.SOURCE_BLOCK);
        }
        return true;
    }
}
