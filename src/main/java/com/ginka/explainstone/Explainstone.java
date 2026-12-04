package com.ginka.explainstone;

import com.ginka.explainstone.client.ClientSetup;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.server.ServerState;

import java.io.File;

import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Explainstone and Songmelyn —— Minecraft 1.12.2 移植版。
 *
 * <p>上游是 1.21 / 26.x 的 Fabric + NeoForge 双平台实现，本项目按 1.12.2 的 API 重写。
 * 代码分五层：{@code logic} / {@code media} / {@code playback} / {@code audio} 是纯逻辑
 * （零 {@code net.minecraft} 引用、带单测），{@code server} 与 {@code client} 各自接平台 API，
 * {@code net} 只走本模组自己的通道。
 *
 * <p>{@code audio} 只有接口与"与平台无关的那半"（{@link com.ginka.explainstone.audio.AudioBackend}、
 * {@code AudioTrack}、{@code TrackAnalyzer}）；真正出声的实现是
 * {@code audio.openal}（自建 OpenAL 流式音源，用 lwjgl 与 JOrbis，**只能在客户端加载**）。
 * 客户端侧的播放调度 {@code client.SpeakerPlayback} 只认接口，不认识 OpenAL。
 */
/*
 * `acceptableRemoteVersions` 是联机版本门槛在 Forge 侧的唯一落点：
 * 不写它时 FML 的默认校验要求客户端与服务端的**版本号逐字相同**，握手直接拒收
 * （聊天栏 "Server Mod rejections: Requires version 1.1.4 but client has 1.1.2."，连接断开）。
 *
 * <p>当前取 `[3.1.9,4.0.0)`。下限由"两端必须一致的本地资源与判定"决定：颂美铃的正面是 11×15 的
 * 格子画（模型宽 11、高 15、底面贴地，判定盒 x 2.5–13.5 / y 0–15 / z 11.2–15.9），外观与碰撞箱
 * 都是**客户端本地**的资源与判定，两端不一致时同一个方块长得不一样、能点到的地方也不一样；
 * 与其"能连但看着不一样"，不如在握手阶段就明确拒掉。**凡改模型、贴图或判定盒，就把下限抬到
 * 当版。**
 *
 * <p>区间左闭右开，**上限必须高于本版**（否则会把自己拒掉）；4.0.0 起按决策 BT 另开
 * `[4.0.0,5.0.0)`。这个范围由**客户端与服务端两侧各自的 jar** 提供，判定时两边都会检查。
 */
@Mod(modid = Explainstone.MODID, name = Explainstone.NAME, version = Explainstone.VERSION,
     acceptableRemoteVersions = "[3.1.9,4.0.0)",
     acceptedMinecraftVersions = "[1.12,1.13)")
public class Explainstone {

    public static final String MODID = "explainstone";
    public static final String NAME = "Explainstone and Songmelyn";
    public static final String VERSION = "3.2.5";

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

    /**
     * 服务端关停：清掉所有 {@code static} 运行时状态（见 {@link ServerState}）。
     *
     * <p>单人游戏退出存档时 IntegratedServer 也会走这个事件，所以"换存档后列表全是上一个存档的歌"
     * 这类问题在这里收口。**只清内存，不动磁盘**——`index.json` / `store/` / `music/` 是持久数据。
     */
    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        ServerState.reset();
    }

    /** 单独抽出来标 SideOnly，服务端调用时方法体已被剥离，不会加载客户端类。 */
    @SideOnly(Side.CLIENT)
    private void clientInit() {
        ClientSetup.init(configDir);
    }
}
