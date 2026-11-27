package com.ginka.explainstone;

import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.item.ItemStack;

/**
 * 创造模式物品栏标签页。
 *
 * <p>1.12.2 的 CreativeTabs 是在构造函数里自行登记进全局数组的，
 * 因此必须在 preInit 早期触发类加载（主类里显式访问 {@link #INSTANCE}）。
 */
public class ExplainstoneTab extends CreativeTabs {

    public static final ExplainstoneTab INSTANCE = new ExplainstoneTab();

    private ExplainstoneTab() {
        super(Explainstone.MODID);
    }

    @Override
    public ItemStack getTabIconItem() {
        return new ItemStack(ModBlocks.iconBlock());
    }
}
