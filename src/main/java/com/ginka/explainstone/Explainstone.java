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
 * <p>**3.0.4 起收紧到 `[3.0.2,4.0.0)`**（此前是 `[1.0.0,4.0.0)`）。原因不是"不想兼容"，是
 * **老客户端读不懂新目录包**：3.0.2 在每条曲目末尾追加了 `codec` 字节，2.1.x 与 3.0.0/3.0.1 的
 * `PacketCatalogDigest.fromBytes` 不知道要多吃这一字节，下一条的 id 就从前一条的编码字节开始读，
 * 整批被判畸形——表现正是「服务端有 Opus 曲目时，老客户端列表整个空掉」，比"看到点不开"更难查。
 * 3.0.2 曾想用一句聊天提示解释这件事，但那个 lang 键只存在于新 jar 里，老客户端只能把键名
 * 原样打出来（"提示为本地化字符串"），所以 3.0.4 起连键一起删了，改为登录阶段直接拒。
 *
 * <p>**3.0.6 进一步收紧到 `[3.0.6,4.0.0)`**：这一版把曲目名单从状态快照里拆出去
 * （新包 {@code PacketSpeakerList}，id 24），快照少了列表字段、动作包的名单改成 int 长度前缀。
 * 3.0.5 及更早的客户端读新快照会从 `listVersion` 开始当条数读，整份包作废；因此**不承诺与
 * 3.0.2–3.0.5 互连**，下限直接抬到自己这一版（§4.9 第 1 条：3.x 内不承诺前后兼容）。
 *
 * <p>区间左闭右开，**上限必须比自己的版本高一档**（写 `[3.0.6,3.0.7)` 会把自己拒掉），
 * 4.0.0 起按决策 BT 另开 `[4.0.0,5.0.0)`。
 * 注意：这个范围由**客户端与服务端两侧各自的 jar** 提供，判定时两边都会检查。
 *
 * <p>**3.1.0 起收紧到 `[3.1.0,4.0.0)`**：这一版把讲解石的**外观与判定几何**整个换掉了
 * （新模型 + 单盒碰撞箱，见 PLAN U27），3.0.x 与 3.1.x 的讲解石**不再互连**——
 * 这是一次主动打破原先的兼容性承诺：外观与碰撞箱是**客户端本地**的资源与判定，
 * 两端版本不一致时同一个方块在两边长得不一样、框也不一样（3.0.x 是四层台阶盒，
 * 3.1.x 是单盒），存档里已经放下的讲解石在两个版本里的手感不一样。
 * 与其让它"能连但看着不一样"，不如在握手阶段就明确拒掉。
 *
 * <p>**3.1.1 收紧到 `[3.1.1,4.0.0)`**：这一版把讲解石的**变体集合**换了——
 * 去掉 {@code explainstone:speaker_block}，圆石 / 花岗岩 / 闪长岩 / 安山岩四个变体
 * 全部换成新模型，碰撞箱与选中框统一为最小包围六面体（与石头讲解石一致）。
 * 方块注册名本身没变，所以旧存档里已放置的方块**不会崩**，但它们的**外观与判定框**
 * 在 3.1.0 与 3.1.1 之间是不同的一代：3.1.0 只有石头讲解石是新模型、其余四个还是旧台阶，
 * 3.1.1 五个都是新模型、判定统一成单盒。两端混装时同一个方块长得不一样、框也不一样，
 * 因此下限抬到 3.1.1，3.1.0 与更早一律拒连。
 *
 * <p>**3.1.2 – 3.1.4 保持 `[3.1.1,4.0.0)`**（不收窄下限）：那三版只删过孤儿贴图、清过 Java 内部结构
 * 与单测，**协议字段、方块注册名、外观、判定几何全都没变**。删一张没人引用的资源不构成
 * "两端长得不一样"，所以它们与 3.1.1 继续互通，协议号也不升。
 *
 * <p>**3.1.5 收紧到 `[3.1.5,4.0.0)`**：这一版又动了"两端必须一致"的那两样东西——
 * ① **删掉基础款 {@code explainstone:stone_speaker_block}**（方块 / 物品 / 配方 / 模型 / 贴图全去），
 * 旧存档里已放置的该方块**会变成空气**（这是已知代价，用户明示接受，不做无缝迁移）；
 * ② **颂美铃模型沿 x 收窄 10%，碰撞箱与选中框同步收窄**（贴墙面不动，声学位置不变）。
 * 前者让两个版本里的方块注册表不同，后者让同一个颂美铃在两边宽度、框都不一样，
 * 于是下限抬到 3.1.5，3.1.4 及更早一律拒连。协议号仍不升（字段语义没动，只换资源与本地判定）。
 *
 * <p>**3.1.6 保持 `[3.1.5,4.0.0)`**：这一版只改颂美铃的外形——前脸贴图方角化、上下留白收到 13px、
 * 删掉正面徽记（黑圆 + 白三角，连同那块凸出的铭牌 element 与贴图），判定框的 z 下界随之由
 * 10.8 收到 11.2。方块集合、注册名、协议字段都没动，3.1.5 两端仍可互通，
 * 所以下限**不**再抬；3.1.4 及更早照旧拒连。
 */
@Mod(modid = Explainstone.MODID, name = Explainstone.NAME, version = Explainstone.VERSION,
     acceptableRemoteVersions = "[3.1.5,4.0.0)",
     acceptedMinecraftVersions = "[1.12,1.13)")
public class Explainstone {

    public static final String MODID = "explainstone";
    public static final String NAME = "Explainstone and Songmelyn";
    public static final String VERSION = "3.1.6";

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
