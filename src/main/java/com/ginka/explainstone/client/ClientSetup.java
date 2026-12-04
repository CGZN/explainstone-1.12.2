package com.ginka.explainstone.client;

import java.io.File;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.audio.openal.OpenAlBackend;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketClientHello;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 客户端初始化：注册调试命令与 tick 回调。
 *
 * <p>整个类标 {@code @SideOnly(CLIENT)}，服务端不会加载。
 *
 * <p>没有"运行时资源包"这一步：曲目由 {@link TrackLibrary} 扫目录得到，
 * 播放由 {@link SpeakerPlayback} 直接读文件流。</p>
 */
@SideOnly(Side.CLIENT)
public final class ClientSetup {

    /** 与原模组一致的音频文件目录：config/explainstone/music */
    public static File musicDir;
    /**
     * 下载缓存：config/explainstone/cache/{@code <sha1>.ogg}（b2）。
     *
     * <p>为什么不再下进 {@code music/}：那里是"玩家自己的歌"，混进别人服里下发的东西之后
     * 就分不清哪些是本地曲源、哪些是缓存，`/es reload` 与上传源也会互相污染。
     */
    public static File cacheDir;
    /**
     * 这次连接上报过 {@code ClientHello} 没有。
     *
     * <p>不用登录事件而用 tick 里的"第一次看到玩家"：1.12.2 的登录事件在单人/多人两条路径上
     * 触发时机不一样，而 {@code player != null} 是所有路径的共同点。离开世界时清掉。
     */
    private static boolean helloSent;

    private ClientSetup() {
    }

    public static void init(File configDir) {
        musicDir = new File(new File(configDir, "explainstone"), "music");
        if (!musicDir.exists() && !musicDir.mkdirs()) {
            Log.error("无法创建音频文件目录: " + musicDir.getAbsolutePath());
        }
        cacheDir = new File(new File(configDir, "explainstone"), "cache");
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            Log.error("无法创建下载缓存目录: " + cacheDir.getAbsolutePath());
        }
        discardPartialDownloads();
        // 音频层与播放调度只在这里装一次：解码/出声归 audio 包，扫描/对账/粒子归 SpeakerPlayback。
        // 顺序有讲究——onTrackDirChanged() 清的是解码缓存，必须在分析器装好之后才有意义。
        OpenAlBackend backend = new OpenAlBackend();
        TrackAnalysisCache.install(backend);
        SpeakerPlayback.install(backend);
        // 方块播放（扫描驱动）与命令行播放都要从这里找曲目
        SpeakerPlayback.onTrackDirChanged();
        // 界面列表的数据源（扫目录，不再生成资源包）；缓存目录给它，用来按 id 找已下载的文件
        TrackLibrary.setMusicDir(musicDir);
        TrackLibrary.setCacheDir(cacheDir);
        // 本机目录索引（上传界面 / 自动上传共用的后台扫描）
        LocalMusicIndex.setDir(musicDir);
        ClientCommandHandler.instance.registerCommand(new CommandExplainstone(musicDir));
        MinecraftForge.EVENT_BUS.register(new Ticker());
    }

    /**
     * 清掉上次进程留下的半成品（决策 AP）：续传要靠内存里的摘要器，退出游戏之后就接不上了。
     *
     * <p>留着它们只会占盘（一首 32MB 的半成品很显眼），而且下次下载会先删再建。
     * 只删 {@code *.ogg.part}，不动已完成的 {@code <sha1>.ogg}。
     */
    private static void discardPartialDownloads() {
        if (cacheDir == null) {
            return;
        }
        File[] files = cacheDir.listFiles();
        if (files == null) {
            return;
        }
        int removed = 0;
        for (File file : files) {
            if (file.isFile() && file.getName().endsWith(".ogg.part") && file.delete()) {
                removed++;
            }
        }
        if (removed > 0) {
            Log.info("清掉 " + removed + " 个上次没下完的临时文件");
        }
    }

    private static final class Ticker {
        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase == TickEvent.Phase.END) {
                // 先同步服务端列表（可能触发重扫），再让引擎按最新列表建源
                ClientCatalog.tick(Minecraft.getMinecraft());
                SpeakerPlayback.tick();
                // 上传任务：换世界/断线时作废，其余时候推进分片（b3）
                if (Minecraft.getMinecraft().world == null || Minecraft.getMinecraft().player == null) {
                    Uploader.reset();
                    // 换服/回主菜单时把上一个服的身份清掉，否则单人里的 OP 会带进别人的服
                    if (helloSent || ClientSession.isKnown()) {
                        helloSent = false;
                        ClientSession.reset();
                    }
                } else {
                    // 每次连接报一次协议版本。服务端据此提醒"两侧版本不一致"
                    if (!helloSent) {
                        helloSent = true;
                        ModNetwork.sendToServer(
                            new PacketClientHello(Protocol.PROTOCOL_VERSION, Explainstone.VERSION));
                    }
                    Uploader.tick();
                    // 投放口新文件自动上传（0.10.12）：一趟只处理一个，与手工上传共用同一条通道
                    AutoUploader.tick();
                }
                // 「全部缓存」：下载 / 体检各一步，断线时它自己会静默收摊
                CacheAll.tick();
            }
        }
    }
}
