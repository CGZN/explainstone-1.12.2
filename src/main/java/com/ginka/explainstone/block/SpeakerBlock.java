package com.ginka.explainstone.block;

import java.util.List;
import java.util.Locale;

import javax.annotation.Nullable;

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
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;

/**
 * 讲解石方块。5 个材质变体共用这一个类，差异只体现在 registryName 与贴图上。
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
     * 判定外形，{@code PARTS[圈数][层号]}，圈数是 {@code blockstate} 的 {@code y / 90}
     * （北 0 / 东 1 / 南 2 / 西 3，由 {@link #turnsOf} 从朝向换算）。
     *
     * <p>3.1.1 起讲解石只有**一个**盒子：能包住整个方块的最小轴对齐包围盒
     * （朝北 x 3–13、y 0–12、z 4–13，单位 1/16 格）。数值由 {@link SpeakerShape} 从
     * 模型几何算出来，这里只做一次转换。
     *
     * <p>3.1.1 之前是四层台阶（旧模型），现在旧模型与旧变体一并去掉了，
     * 讲解石只剩这一种外形——所以本数组的每行长度都是 1。
     *
     * <p><b>下标绝对不能用 {@code EnumFacing#getHorizontalIndex()}</b>：它的次序是
     * 「南 0、西 1、北 2、东 3」，而模型按 blockstate 转的是「北 0、东 1、南 2、西 3」。
     * 2.1.1 及之前拿它当了下标，四个朝向一律错位（朝北被当成 180°，框整体往后退 0.1 格）。
     */
    private static final AxisAlignedBB[][] PARTS = {
        singleBoxes(0),
        singleBoxes(1),
        singleBoxes(2),
        singleBoxes(3),
    };

    private static AxisAlignedBB[] singleBoxes(int quarterTurns) {
        return new AxisAlignedBB[] { toBox(SpeakerShape.singleBox(quarterTurns)) };
    }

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
     * 整块外包：**由判定盒派生**（{@link #layers} 的第一层），不再单独存一份数字。
     *
     * <p>3.1.1 之前这里挂的是独立常量 {@code BODY}（旧台阶模型四层的并集），与 {@link #PARTS}
     * 是两份各自维护的数字表——3.1.1 把讲解石的两档外形合成一档之后两者同值，
     * 那份拷贝随即删除：一份数据两个名字，迟早会出现"改了一处忘了另一处"。
     *
     * <p>留给 Forge 与第三方模组读（它们只接受一个盒子），也当
     * {@link #getCollisionBoundingBox} 的兜底。**它不是判定盒**：碰撞、准星、轮廓走
     * {@link #layers}。若将来某个子类让 {@code layers} 返回多层，这里只覆盖第一层，
     * 届时需要改成求并集。
     */
    @Override
    public AxisAlignedBB getBoundingBox(IBlockState state, IBlockAccess source, BlockPos pos) {
        return layers(state)[0];
    }

    /**
     * 判定盒：**碰撞、准星、轮廓三处判定的唯一来源**，子类只要覆写这一个方法，三处会一起跟着变。
     *
     * <p>3.0.3 之前的坑：颂美铃只覆写了 {@link #getBoundingBox} / {@link #getCollisionBoundingBox}，
     * 而本类的三条判定路径根本不读那两个方法（它们分别走 {@code getSelectedBoundingBox}、
     * {@code addCollisionBoxToList}、{@code collisionRayTrace}），于是颂美铃在游戏里一直按讲解石的
     * 四层盒判定——**看着是薄片，实际占一整块**，选中框也照讲解石的四层画。覆写点收在这里之后，
     * 再覆写形状只需要动一处。
     */
    public AxisAlignedBB[] layers(IBlockState state) {
        return PARTS[turnsOf(state)];
    }

    /**
     * 选中框（渲染轮廓）：原版只会画**一个**盒子，这里就交那一个。
     *
     * <p>3.1.1 起讲解石只有一个盒子（最小包围六面体），原版这一个就够画了；
     * 旧模型是四层台阶，那时才需要 {@code client/SpeakerOutline} 在 {@code RenderWorldLastEvent}
     * 里补画上面几层——那个类已随旧模型一并删除。
     */
    @Override
    public AxisAlignedBB getSelectedBoundingBox(IBlockState state, World worldIn, BlockPos pos) {
        return layers(state)[0].offset(pos);
    }

    /**
     * 整块外包盒，相对坐标、不要自己加偏移。
     *
     * <p>注意它**不是**判定盒：1.12.2 的碰撞实际走 {@link #addCollisionBoxToList}，那边才用
     * {@code layers(state)}。这个方法只为少数直接读 getter 的第三方代码留着，
     * 值来自 {@link #getBoundingBox}（3.1.1 起它由判定盒派生，不再单独存一份常数）。
     */
    @Override
    @Nullable
    public AxisAlignedBB getCollisionBoundingBox(IBlockState state, IBlockAccess worldIn, BlockPos pos) {
        return getBoundingBox(state, worldIn, pos);
    }

    /** 碰撞用判定盒：站得上去、走不过去，都按模型实际外形算。 */
    @Override
    public void addCollisionBoxToList(IBlockState state, World worldIn, BlockPos pos,
                                      AxisAlignedBB entityBox, List<AxisAlignedBB> collidingBoxes,
                                      @Nullable Entity entityIn, boolean isActualState) {
        for (AxisAlignedBB box : layers(state)) {
            addCollisionBoxToList(pos, entityBox, collidingBoxes, box);
        }
    }

    /**
     * 准星判定也用判定盒：点在方块外侧的空气里不再算命中，
     * 与画出来的轮廓线、实际碰撞保持一致（否则会出现"指着空气却亮框"）。
     */
    @Override
    @Nullable
    public RayTraceResult collisionRayTrace(IBlockState state, World worldIn, BlockPos pos, Vec3d start, Vec3d end) {
        RayTraceResult nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        for (AxisAlignedBB box : layers(state)) {
            RayTraceResult hit = rayTrace(pos, start, end, box);
            if (hit == null) {
                continue;
            }
            double distance = hit.hitVec.squareDistanceTo(start);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = hit;
            }
        }
        return nearest;
    }

    /**
     * 朝向 → 模型旋转的圈数（{@code blockstate} 的 {@code y / 90}）。四个水平朝向一一对应，
     * 其余（理论上不会出现）回落 0。换算表在 {@link SpeakerShape#quarterTurns(String)}，带单测。
     */
    private static int turnsOf(IBlockState state) {
        return SpeakerShape.quarterTurns(state.getValue(FACING).getName2());
    }

    @Override
    protected BlockStateContainer createBlockState() {
        return new BlockStateContainer(this, FACING, PLAYING);
    }

    /**
     * 存档 / 网络用的 metadata：{@code getHorizontalIndex()}（南 0 / 西 1 / 北 2 / 东 3）+ 播放位。
     *
     * <p>这里的「老次序」是**故意的**，与 {@link #getStateFromMeta} 的自洽，改了会让已放置的方块转 90°。
     * 它只是存储编码，**不能**拿去当 {@link #PARTS} 的下标（那是 {@link #turnsOf} 的活）。
     */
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
