package com.ginka.explainstone.client;

import org.lwjgl.opengl.GL11;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.block.SpeakerBlock;

import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;

/**
 * 讲解石的多盒轮廓线。
 *
 * <p>1.12.2 的选中框只会画**一个** {@code AxisAlignedBB}（{@code RenderGlobal.drawSelectionBox}），
 * 而讲解石是台阶状往里收的：一个大盒子会在最上面盖出整块方块的平面，看着像"框往后退出去一截"。
 *
 * <p>所以分两半画：**最下面那一层交给原版**（{@code getSelectedBoundingBox} 返回的就是它），
 * <b>上面三层在这里补</b>。两边的盒子是同一份数据（{@link SpeakerBlock#parts}），
 * 颜色、线宽、{@code grow(0.002)} 的偏移都照抄原版，所以接缝上看不出区别。
 *
 * <p>只画玩家正看着的那一块：{@code objectMouseOver} 已经是原版射线追踪的结果，
 * 拿它比自己再追踪一遍省事，也保证和原版的选中框同步（含触及距离、隐身等判定）。
 *
 * <p><b>层数据要按方块实例取</b>（{@code ((SpeakerBlock) state.getBlock()).layers(state)}），
 * 不能直接读 {@link SpeakerBlock#parts}：那是讲解石的四层台阶，颂美铃只有一层薄片，
 * 混用会给它叠上三层不存在的黑框（3.0.3 之前就是这样）。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID, value = Side.CLIENT)
public final class SpeakerOutline {

    /** 原版选中框的颜色与线宽（{@code RenderGlobal.drawSelectionBox}）。 */
    private static final float RED = 0.0F;
    private static final float GREEN = 0.0F;
    private static final float BLUE = 0.0F;
    private static final float ALPHA = 0.4F;
    private static final float LINE_WIDTH = 2.0F;

    /** 与原版 {@code axisalignedbb.grow(0.002D)} 同一个量，避免和模型表面 z-fighting。 */
    private static final double GROW = 0.002D;

    private SpeakerOutline() {
    }

    @SubscribeEvent
    public static void onRenderWorldLast(RenderWorldLastEvent event) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.getRenderViewEntity() == null || mc.objectMouseOver == null) {
            return;
        }
        if (mc.objectMouseOver.typeOfHit != RayTraceResult.Type.BLOCK) {
            return;
        }
        BlockPos pos = mc.objectMouseOver.getBlockPos();
        IBlockState state = mc.world.getBlockState(pos);
        if (!(state.getBlock() instanceof SpeakerBlock)) {
            return;
        }

        Entity view = mc.getRenderViewEntity();
        double partial = event.getPartialTicks();
        double viewX = view.lastTickPosX + (view.posX - view.lastTickPosX) * partial;
        double viewY = view.lastTickPosY + (view.posY - view.lastTickPosY) * partial;
        double viewZ = view.lastTickPosZ + (view.posZ - view.lastTickPosZ) * partial;

        drawUpperParts(((SpeakerBlock) state.getBlock()).layers(state), pos, viewX, viewY, viewZ);
    }

    /** 画层 1 往上（层 0 由原版画，重复画会叠成双倍黑）。 */
    private static void drawUpperParts(AxisAlignedBB[] parts, BlockPos pos, double viewX, double viewY, double viewZ) {
        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buffer = tessellator.getBuffer();

        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
            GlStateManager.DestFactor.ZERO);
        GlStateManager.glLineWidth(LINE_WIDTH);
        GlStateManager.disableTexture2D();
        GlStateManager.depthMask(false);

        buffer.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 1; i < parts.length; i++) {
            AxisAlignedBB box = parts[i].offset(pos).grow(GROW);
            addEdges(buffer, box.minX - viewX, box.minY - viewY, box.minZ - viewZ,
                box.maxX - viewX, box.maxY - viewY, box.maxZ - viewZ);
        }
        tessellator.draw();

        GlStateManager.depthMask(true);
        GlStateManager.enableTexture2D();
        GlStateManager.disableBlend();
    }

    /** 12 条棱、24 个顶点（{@code GL_LINES} 每条线要两个顶点）。 */
    private static void addEdges(BufferBuilder buffer,
                                 double x1, double y1, double z1, double x2, double y2, double z2) {
        // 上下两个矩形
        edge(buffer, x1, y1, z1, x2, y1, z1);
        edge(buffer, x2, y1, z1, x2, y1, z2);
        edge(buffer, x2, y1, z2, x1, y1, z2);
        edge(buffer, x1, y1, z2, x1, y1, z1);
        edge(buffer, x1, y2, z1, x2, y2, z1);
        edge(buffer, x2, y2, z1, x2, y2, z2);
        edge(buffer, x2, y2, z2, x1, y2, z2);
        edge(buffer, x1, y2, z2, x1, y2, z1);
        // 四条立柱
        edge(buffer, x1, y1, z1, x1, y2, z1);
        edge(buffer, x2, y1, z1, x2, y2, z1);
        edge(buffer, x2, y1, z2, x2, y2, z2);
        edge(buffer, x1, y1, z2, x1, y2, z2);
    }

    private static void edge(BufferBuilder buffer,
                             double x1, double y1, double z1, double x2, double y2, double z2) {
        buffer.pos(x1, y1, z1).color(RED, GREEN, BLUE, ALPHA).endVertex();
        buffer.pos(x2, y2, z2).color(RED, GREEN, BLUE, ALPHA).endVertex();
    }
}
