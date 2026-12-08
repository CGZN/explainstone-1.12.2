package com.ginka.explainstone.client;

import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;

import net.minecraft.util.math.BlockPos;

/**
 * **「全局同步」的后端**：把客户端手上那些"可能已经旧了"的东西全重新要一遍。
 *
 * <p>六件事：① **播放列表**——重问服务端目录，并让这块方块回一份状态快照；② **在播对账**——
 * 把 5 秒周期清零，在播的方块下一 tick 就发 {@code PacketSyncRequest}；③ **删除账本**——
 * 重取 {@link DeletedMirror}；④ **本地目录**——重扫 {@link TrackLibrary}；⑤ **记忆**——
 * 清掉"服务端没有 / 失败冷却"、解码缓存与校验结果，让播放引擎按新名单重扫；⑥ **投放口与实体区**——
 * 单人存档里请服务端重扫 {@code music/} 并审计 {@code store/}（U29，多人服不发）。
 *
 * <p>**草稿（界面上的勾选）不在这里丢**：那是界面状态，动作层不该认识 {@code TrackSelection}；
 * 主界面调完这里之后自己 {@code selection.clear()}（见 {@code SpeakerScreen#forceRefresh}）。
 *
 * <p>为什么单独一个类：这条动作被命令与界面按钮共用，不能只写在 {@code /es reload} 里（命令类直接调七个静态方法）。
 * 左栏也有一个同名按钮，两处各写一遍就迟早不一致——界面里再抄一份 `rescan + refresh`
 * 的话，"刷新"到底是重扫本地还是重取目录，两个入口会给出不同答案。§4.12 的分工本来就是
 * **界面只调动作层**，这里就是那个动作层。
 *
 * <p>线程：全部在客户端主线程（与命令同一条路径）。
 */
public final class ClientRefresh {

    private ClientRefresh() {
    }

    /**
     * 全部重来一遍：清缓存记忆 → 重扫本地 → 重问服务端目录 → 重取删除账本 → 引擎重扫 →
     * 在播内容立即对账。
     *
     * <p>顺序有意义：先让本地索引作废再重扫，然后才让播放引擎按新的名单重扫一次；
     * 反过来的话引擎会拿旧名单扫完，再等下一轮才发现变化。对账放最后：它读的是
     * "引擎此刻播到哪"，得等重扫把该建的源建出来才有意义。
     */
    public static void forceAll() {
        TrackAnalysisCache.clear();
        // 也清掉"服务端没有 / 失败冷却"这类记忆：服务端补了歌之后要能立刻重试
        FileFetcher.clearState();
        // 玩家可能刚手工换过缓存里的文件，允许再校验一遍（决策 AQ）
        CacheVerifier.reset();
        TrackLibrary.rescan();
        // 也重新问一次服务端列表：管理员刚补的歌要能立刻看见
        ClientCatalog.requestRefresh();
        // 删除账本也重取一份：换过存档、管理员刚删过，这份镜像都可能过期
        DeletedMirror.request(true);
        SpeakerPlayback.requestScan();
        // 在播的方块不等 5 秒周期，下一 tick 就带着本机进度去对账（决策 W 的那条腿）
        SpeakerPlayback.requestSyncNow();
        rescanLocalServer();
    }

    /**
     * 「全局同步」的附带动作（U29）：单人存档里投放口与实体区都在本机，顺手重扫一遍并审计 `store/`。
     *
     * <p>**多人服不发**：那是别人的机器，重扫会读目录、审计会把失效条目下架，属于管理动作
     * （服务端收到也会再判一次，见 {@code PacketSpeakerAction.RESCAN}）。
     *
     * <p>放在 {@link #forceAll} 里而不是各个入口各写一遍：{@code /es reload} 与界面按钮语义相同，
     * 分开写迟早有一边漏掉。**上传页的刷新按钮**也走这里，单人里同样会重扫——
     * 那正是"现在看到的与磁盘一致"的意思，且与另外两个入口口径一致。
     */
    private static void rescanLocalServer() {
        if (GuiText.isSingleplayer()) {
            ModNetwork.sendToServer(PacketSpeakerAction.rescan());
        }
    }

    /**
     * 只重问这一块方块的状态。
     *
     * <p>服务端**只在状态变化时**推快照，方块静止时永远不推——所以"刷新"这个动作在方块那侧
     * 只能靠主动问（与打开界面时的按需补问同一条路，只是这里不问"旧不旧"，一律问）。
     */
    public static void forceBlockState(BlockPos pos) {
        if (pos != null) {
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }
    }
}
