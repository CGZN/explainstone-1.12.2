package com.ginka.explainstone;

import com.ginka.explainstone.client.ClientSetup;
import com.ginka.explainstone.net.ModNetwork;

import java.io.File;

import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Explainstone and Songmelyn —— Minecraft 1.12.2 移植版。
 *
 * <p>上游是 1.21 / 26.x 的 Fabric + NeoForge 双平台实现，本项目按 1.12.2 的 API 重写。
 * 代码分四层：{@code logic} / {@code media} / {@code playback} 是纯逻辑（零 {@code net.minecraft}
 * 引用、带单测），{@code server} 与 {@code client} 各自接平台 API，{@code net} 只走本模组自己的通道。
 */
/*
 * `acceptableRemoteVersions` 是 §4.9 第 1 条（同大版本双向互通）在 Forge 侧的唯一落点：
 * 不写它时 FML 的默认校验要求客户端与服务端的**版本号逐字相同**，握手直接拒收
 * （聊天栏 "Server Mod rejections: Requires version 1.1.4 but client has 1.1.2."，连接断开）。
 * 写上版本范围之后，服务端只要求对端落在 [1.0.0, 2.0.0) 内；协议号本来就在大版本内不变，
 * 真正的差异由 PacketClientHello 报给玩家（"可能缺歌、进度对不上"，不断线）。
 * 注意：这个范围由**服务端**那侧的 jar 提供——服务端还停在旧版本时，旧 jar 仍按逐字相等拒收。
 */
@Mod(modid = Explainstone.MODID, name = Explainstone.NAME, version = Explainstone.VERSION,
     acceptableRemoteVersions = "[1.0.0,2.0.0)",
     acceptedMinecraftVersions = "[1.12,1.13)")
public class Explainstone {

    public static final String MODID = "explainstone";
    public static final String NAME = "Explainstone and Songmelyn";
    public static final String VERSION = "1.1.7";

    /** 客户端聊天行首的标识。**不翻译**：它是标识不是句子；放在一处，免得两处各写一遍。 */
    public static final String CHAT_PREFIX = "\u00A7b[Explainstone] \u00A7r";

    /** preInit 时记录，供客户端初始化使用（1.12.2 没有 FMLPaths）。 */
    public static File configDir;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        configDir = event.getModConfigurationDirectory();
        // 触发 CreativeTabs 的构造登记（必须在方块设置 creativeTab 之前）
        ExplainstoneTab.INSTANCE.getClass();
        ModBlocks.register();
        // 网络通道两个端都要建；具体消息的 Side 在 ModNetwork 里各自声明
        ModNetwork.init();
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide().isClient()) {
            clientInit();
        }
    }

    /** 单独抽出来标 SideOnly，服务端调用时方法体已被剥离，不会加载客户端类。 */
    @SideOnly(Side.CLIENT)
    private void clientInit() {
        ClientSetup.init(configDir);
    }
}
