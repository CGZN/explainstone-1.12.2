package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.logic.GainBudget;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.PacketSyncRequest;
import com.ginka.explainstone.net.PacketSyncState;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.playback.SeekPlan;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.math.BlockPos;

/**
 * 客户端播放调度：扫描方块 → 按曲目分组 → 增益预算 → 驱动音频层。
 *
 * <p><b>它不认识 OpenAL</b>。出声这件事全交给 {@link AudioBackend} /
 * {@link AudioTrack}：缓冲区几个、怎么算播到第几毫秒、暂停用哪种手段，这里一概不知道。
 * 反过来，音频层也不认识方块、网络与界面——**两边只通过接口说话**，这样换后端（或者以后再写
 * 一遍播放层）不需要动这个类一行。
 *
 * <p>职责范围（都在这一层，都不该下沉到音频层）：
 * <ul>
 *   <li>哪些方块在响、扫多大半径（{@link #scan}）；</li>
 *   <li>曲目从哪来——**优先服务端快照**，方块实体的 NBT 只作兜底（D.21 / D.28）；</li>
 *   <li>多块叠加的增益预算（{@link GainBudget}）与距离衰减；</li>
 *   <li>Esc 挂起与恢复（决策 AC）、5 秒对账（决策 W）、曲末自愈（决策 N）；</li>
 *   <li>与网络、界面、粒子的所有往来。</li>
 * </ul>
 *
 * <p><b>增益</b>（决策 Z）：
 * <pre>
 *   Aᵢ      = (volᵢ/100)² · clamp(1 − dᵢ/Rᵢ, 0, 1)
 *   Pᵢ      = Aᵢ²（一块算一份，同曲多块各算各的）
 *   gᵢ      = GainBudget(√Pᵢ · RECORDS音量, 各曲峰值)
 * </pre>
 * 方块音量走平方曲线（等响度近似）；距离衰减线性；多块叠加由 {@link GainBudget} 按素材峰值压。
 *
 * <p><b>一块一路流</b>：每块各开一个 {@link AudioTrack}，进度与方位都按自己的方块算。同曲的两块
 * 若共享一路流，任一方的对账都会把另一方的位置一起拽走，表现是"进度反复跳变"。响度仍由
 * {@link GainBudget} 跨组归一（它把各组的功率加起来算总增益）。
 *
 * <p><b>晚到 / 走近 / 重连</b>：建源时直接 seek 到方块实体给出的已播毫秒
 * （{@code tile.elapsedTicks(now) × 50}），所以从正确的位置出声，而不是曲首。
 *
 * <p>线程：全部在客户端主线程调用（{@link #tick()} 挂在客户端 tick 事件上）。
 */
public final class SpeakerPlayback {

    /** 扫描周期（tick）。操作后立即重扫（{@link #requestScan()}），最长等待 5 tick。 */
    private static final int SCAN_INTERVAL = 5;
    /** 扫描半径：不小于可听范围上限（48）。 */
    private static final double SCAN_RADIUS = 48.0D;
    /**
     * 预留余量。A1 时代是 0.6（引擎把增益钳在 1.0）；自建源的兜底上限是 8 倍，
     * 且 {@link GainBudget} 已按素材峰值归一，所以这里回到 1.0，不再白白压低 4dB。
     */
    private static final float HEADROOM = 1.0F;
    /**
     * 曲末自愈的宽限期（tick）。
     *
     * <p>正常情况下服务端 10 tick 内就会换歌；超过 2 秒还"本地已放完、服务端仍在播"，说明
     * 曲目时长对不上（服务端拿不到时长就不会推进），此时从头重来一次，别让方块静音到玩家手动改列表。
     */
    private static final int FINISHED_GRACE_TICKS = 40;
    /** 空组诊断的最小间隔（tick）。 */
    private static final int DIAG_INTERVAL = 40;

    /** 音频后端。由 {@link #install} 注入，之后只读。 */
    private static AudioBackend backend;

    private static int scanCooldown;
    private static final List<BlockPos> SPEAKERS = new ArrayList<BlockPos>();
    /** 在播方块 → 它自己那一路流。**一块一个组**：进度、位置、对账都按方块各走各的。 */
    private static final Map<BlockPos, Group> GROUPS = new LinkedHashMap<BlockPos, Group>();
    private static boolean escSuspended;
    /**
     * Esc 恢复后"等快照"的截止 tick：pos → 截止 tick（决策 AC）。
     *
     * <p>恢复时宁可先不出声（几十毫秒），也不从 0 起播——错位置出声比晚一点出声难查得多。
     * 超过 {@link #RESUME_TIMEOUT_TICKS} 还没等到快照就退回旧行为（从 0 起播），
     * 免得服务端不回包时永久静音。
     */
    private static final Map<BlockPos, Long> RESUME_PENDING = new HashMap<BlockPos, Long>();
    /** 等快照的上限（tick）：60 tick ≈ 3 秒，正常几十毫秒就回来。 */
    private static final int RESUME_TIMEOUT_TICKS = 60;
    /** 对账周期：5 秒（决策 W）。 */
    private static final int SYNC_INTERVAL_TICKS = 100;
    /** 包年龄补偿上限（tick），与状态快照同一口径。 */
    private static final long SYNC_MAX_AGE_TICKS = 20L;
    /** 每个方块最后一次对账请求的序号：只认自己最后发出的那个。 */
    private static final Map<BlockPos, Integer> SYNC_SEQ = new HashMap<BlockPos, Integer>();
    /** 每个方块下一次该发对账的 tick。
     *
     * <p>存的是**世界 tick**，所以它的寿命只能是一个世界实例——换存档 / 换维度必须整体作废，
     * 见 {@link #resetSyncStateIfWorldChanged(WorldClient)}。 */
    private static final Map<BlockPos, Long> SYNC_NEXT_AT = new HashMap<BlockPos, Long>();
    /** 上一 tick 见到的客户端世界。用弱引用：维度切换会换实例，又不会把旧世界拖住不放。 */
    private static WeakReference<WorldClient> lastSyncWorld = new WeakReference<WorldClient>(null);
    private static long lastEmptyDiagTick = Long.MIN_VALUE / 2L;

    private SpeakerPlayback() {
    }

    /**
     * 装上音频后端。**必须在第一次 {@link #tick()} 之前**（{@code ClientSetup#init}）。
     *
     * <p>用注入而不是在这里 new：这个类不该知道"声音最后由谁放"，测试与换后端也都不需要改它。
     */
    public static void install(AudioBackend audioBackend) {
        if (audioBackend == null) {
            throw new IllegalArgumentException("音频后端不能为空");
        }
        backend = audioBackend;
    }

    /**
     * 音频文件目录换了（初始化或玩家改配置）：清一次解码缓存。
     *
     * <p>路径解析已经统一到 {@link TrackLibrary#fileOf}（缓存优先、本地曲源回落），
     * 引擎这边不再自己保存目录——保存两份的后果是"缓存里下好了，引擎还在看 music/"。
     * 所以这里**不需要目录参数**，只做"旧解码结果作废"这一件事。
     */
    public static void onTrackDirChanged() {
        TrackAnalysisCache.clear();
    }

    /** 玩家在界面上点了按钮之后调一次：立刻重扫，不等 5 tick。 */
    public static void requestScan() {
        scanCooldown = 0;
        // 新文件可能刚落进缓存或目录：那份"名字 → 文件"的记忆必须重算，
        // 否则刚下完的歌要等到下一次目录重扫才被看见（最多 2 秒的空档）
        clearFileMemo();
    }

    /**
     * 立刻对账：把每个在播方块的"下一次对账"清零，下一 tick 就发 {@code PacketSyncRequest}。
     *
     * <p>平时靠 {@link #SYNC_INTERVAL_TICKS} 那个 5 秒周期（决策 W）；这里给「全局同步」一个
     * 不用等的入口。只清排期——**不动流、不动进度**，要不要纠偏仍由 {@link #acceptSync} 按
     * {@code SeekPlan} 判。没有在播的方块时什么也不会发。
     */
    public static void requestSyncNow() {
        SYNC_NEXT_AT.clear();
    }

    // ------------------------------------------------------------------ 对外查询

    /**
     * 方块在本设备不出声的**具体**原因。
     *
     * <p>只回一句"本设备未加入本文件"的话，"站太远""音量为 0""文件不存在""刚起播"会混成一个
     * 无法自查的提示。这里每种给一个值，界面翻译成人话（E.7 的 G14 就是这条）。
     */
    public enum Audible {
        /** 正在出声。 */
        AUDIBLE,
        /** 方块实体不在（区块没加载 / 已被移除）。 */
        NOT_FOUND,
        /** 音频文件不在本设备。 */
        FILE_MISSING,
        /** 这一块的音量为 0。 */
        VOLUME_ZERO,
        /** 玩家不在这一块的可听范围内。 */
        OUT_OF_RANGE,
        /** 刚起播，本设备还没来得及建源（扫描周期内），不是故障。 */
        STARTING,
        /** 本文件已放完，等服务端换歌。 */
        FINISHED,
        /** 玩家开着暂停菜单（Esc），本设备挂起；服务端照播、别人照听。 */
        SUSPENDED_ESC
    }

    /**
     * 这一块"现在该播哪一首"：**优先服务端快照**（D.28），没有快照才退回方块实体。
     *
     * <p>为什么要统一走这里：{@link #tickGroups} 建源用的是快照里的曲目，查询类接口若直接读
     * 方块实体，两处就会对不上——TE 的 NBT 同步会整份重置 / 晚到（D.21），表现为"引擎明明在响、
     * 状态行却说正在起播"，而且 {@link #positionMsOf} 拿不到声源。取曲目只留这一个入口。
     */
    private static String currentTrackOf(BlockPos pos, SpeakerTileEntity tile) {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot != null && snapshot.currentTrack() != null) {
            return snapshot.currentTrack();
        }
        return tile == null ? null : tile.currentTrack();
    }

    public static Audible audibleReason(BlockPos pos, SpeakerTileEntity tile) {
        if (tile == null) {
            return Audible.NOT_FOUND;
        }
        if (ClientSuspension.isSuspended(pos)) {
            return Audible.SUSPENDED_ESC;
        }
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        int volume = snapshot != null ? snapshot.volume : tile.getVolume();
        double range = snapshot != null ? snapshot.audibleRange : tile.getAudibleRange();
        String track = currentTrackOf(pos, tile);
        Group group = GROUPS.get(pos);
        if (group != null && track != null && group.track.equals(track) && group.audio != null) {
            return Audible.AUDIBLE;
        }
        if (group != null && group.isFinished()) {
            return Audible.FINISHED;
        }
        if (volume <= 0) {
            return Audible.VOLUME_ZERO;
        }
        EntityPlayer player = Minecraft.getMinecraft().player;
        if (player != null && player.getDistanceSq(pos) > range * range) {
            return Audible.OUT_OF_RANGE;
        }
        if (track != null && trackFile(track) == null) {
            return Audible.FILE_MISSING;
        }
        return Audible.STARTING;
    }

    /** 某个方块正在播的曲目在本设备播到第几毫秒；没有在播返回 -1。界面进度条读它。 */
    public static long positionMsOf(BlockPos pos) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null) {
            return -1L;
        }
        TileEntity tile = minecraft.world.getTileEntity(pos);
        if (!(tile instanceof SpeakerTileEntity)) {
            return -1L;
        }
        // 曲目同样以快照为准：用 TE 的副本会在换歌瞬间查不到组，进度条就"消失"一次
        Group group = GROUPS.get(pos);
        if (group == null || group.audio == null) {
            return -1L;
        }
        return group.track.equals(currentTrackOf(pos, (SpeakerTileEntity) tile))
            ? group.audio.positionMs() : -1L;
    }

    public static int activeCount() {
        int count = 0;
        for (Group group : GROUPS.values()) {
            if (group.audio != null) {
                count++;
            }
        }
        return count;
    }

    public static void stopAll() {
        for (Group group : GROUPS.values()) {
            group.dispose();
        }
        GROUPS.clear();
        SPEAKERS.clear();
        ClientSpeakerCache.clear();
        ClientSuspension.clear();
        STATE_REQUESTED_AT.clear();
        RESUME_PENDING.clear();
        SYNC_SEQ.clear();
        SYNC_NEXT_AT.clear();
        // 断开/换服：曲目列表与缓存目录都可能换一套，"名字 → 文件"的记忆没有跨会话的意义
        clearFileMemo();
        lastSyncWorld = new WeakReference<WorldClient>(null);
    }

    /**
     * 换世界 / 换维度 / 重进存档时，把"以世界 tick 记截止时刻"的状态整体作废。
     *
     * <p><b>为什么必须做</b>：{@code SYNC_NEXT_AT}、{@code RESUME_PENDING}、{@code STATE_REQUESTED_AT}
     * 存的都是**世界 tick**，而两个存档（以及同一存档的两个维度）的 `totalTime` 毫不相干
     * （新维度从 0 起）。不清的话：
     * <ul>
     *   <li>同一坐标上的方块要等新世界的 tick 追上旧值才会重新对账——玩到 5 万 tick 再换新存档，
     *       就是四十多分钟一条 {@code 对账} 日志都没有，看起来像"一直在播却从不纠偏"（附录 C 踩坑 38）；</li>
     *   <li>等快照的截止时刻留在未来，{@link #waitingForSnapshot} 会一直判"还在等"，
     *       那块方块在新世界里长时间不出声（只有坐标恰好相同才会撞上，但撞上就查不出原因）；</li>
     *   <li>{@code now - last} 在时钟后退后是负数，{@link #requestStateThrottled} 的节流会一直拦着，
     *       新快照永远要不回来——正好和上一条叠加成"永久静音"。</li>
     * </ul>
     *
     * <p>用世界实例比较而不是"时间倒退就清"：{@code /time set} 不动 `totalTime`，
     * 而客户端时钟会因为晚到的时间同步包往回跳最多 20 tick——拿时间当判据会误清。
     */
    private static void resetSyncStateIfWorldChanged(WorldClient world) {
        if (lastSyncWorld.get() == world) {
            return;
        }
        lastSyncWorld = new WeakReference<WorldClient>(world);
        SYNC_SEQ.clear();
        SYNC_NEXT_AT.clear();
        RESUME_PENDING.clear();
        STATE_REQUESTED_AT.clear();
    }

    // ------------------------------------------------------------------ tick

    public static void tick() {
        if (backend == null) {
            return; // 初始化还没走到（理论上不会发生）
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null || minecraft.player == null) {
            stopAll();
            escSuspended = false;
            return;
        }
        resetSyncStateIfWorldChanged(minecraft.world);

        // 挂起只从"暂停菜单"开始；**恢复必须等真的回到游戏（没有界面）**。
        // 否则在暂停菜单里点"选项/统计信息"，currentScreen 从 GuiIngameMenu 换成别的界面，
        // 会被误判成"回来了"，声音就在菜单里自己响起来。
        if (!escSuspended) {
            if (minecraft.currentScreen instanceof GuiIngameMenu) {
                escSuspended = true;
                suspendSources();
            }
        } else if (minecraft.currentScreen == null) {
            escSuspended = false;
            beginResume(minecraft);
        }
        // 挂起期间**整段跳过**：多人下世界不暂停，不在这里挡住的话，
        // 扫描会把刚挂起的源重新建出来，Esc 就等于没按（决策 AC）
        if (escSuspended) {
            return;
        }

        FileFetcher.tick();

        if (--scanCooldown <= 0) {
            scanCooldown = SCAN_INTERVAL;
            scan(minecraft);
        }

        float category = minecraft.gameSettings.getSoundLevel(SoundCategory.RECORDS);
        tickGroups(minecraft, category);
    }

    /** Esc：所有自建源一起暂停（保留位置），并把"本来在响"的方块记进挂起集合。 */
    private static void suspendSources() {
        for (Group group : GROUPS.values()) {
            if (group.audio != null) {
                group.audio.pause();
                ClientSuspension.suspend(group.pos);
            }
        }
    }

    /**
     * 关掉菜单回到游戏（决策 AC）：不直接继续播，而是**先要快照**。
     *
     * <p>Esc 期间服务端照播，别人还可能换歌、暂停——本设备那份旧快照（和旧位置）已经不可信。
     * 这里把涉及方块的快照作废、逐个请求一份新的，并记下截止 tick；快照到达后
     * {@link #tickGroups} 才会按它建源。调试源不依赖服务端，直接继续。
     */
    private static void beginResume(Minecraft minecraft) {
        long now = minecraft.world.getTotalWorldTime();
        // 已建好的源都停在 Esc 那一刻的位置上，继续 play 就会与服务端差出整段 Esc 时间。
        // 一律丢掉、下一 tick 按快照的 elapsed 重建（open() 会 seek），这也是"按服务端进度起播"的落点。
        for (Group group : GROUPS.values()) {
            group.dispose();
        }
        GROUPS.clear();
        for (BlockPos pos : ClientSuspension.drain()) {
            ClientSpeakerCache.invalidate(pos);
            RESUME_PENDING.put(pos, now + RESUME_TIMEOUT_TICKS);
            STATE_REQUESTED_AT.put(pos, now);
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }
    }

    private static void scan(Minecraft minecraft) {
        ClientSpeakerCache.forgetMissing(minecraft.world);
        SPEAKERS.clear();
        BlockPos center = minecraft.player.getPosition();
        double radiusSq = SCAN_RADIUS * SCAN_RADIUS;
        // 只遍历已加载的方块实体，不做三维坐标遍历——48 格半径下那是几十万次查询
        @SuppressWarnings("unchecked")
        List<TileEntity> snapshot = new ArrayList<TileEntity>(minecraft.world.loadedTileEntityList);
        for (TileEntity tile : snapshot) {
            if (!(tile instanceof SpeakerTileEntity)) {
                continue;
            }
            BlockPos pos = tile.getPos();
            if (center.distanceSq(pos) > radiusSq) {
                continue;
            }
            SPEAKERS.add(pos);
        }
    }

    private static void tickGroups(Minecraft minecraft, float category) {
        Map<BlockPos, Group> fresh = new HashMap<BlockPos, Group>();
        EntityPlayer player = minecraft.player;
        long now = minecraft.world.getTotalWorldTime();
        int playingSeen = 0;
        int skippedNoTrack = 0;
        int skippedSilent = 0;
        int skippedSuspended = 0;
        int skippedStarting = 0;

        for (BlockPos pos : SPEAKERS) {
            if (!minecraft.world.isBlockLoaded(pos)) {
                continue;
            }
            IBlockState state = minecraft.world.getBlockState(pos);
            if (!(state.getBlock() instanceof SpeakerBlock)) {
                continue;
            }
            TileEntity raw = minecraft.world.getTileEntity(pos);
            if (!(raw instanceof SpeakerTileEntity)) {
                continue;
            }
            SpeakerTileEntity speaker = (SpeakerTileEntity) raw;
            if (!state.getValue(SpeakerBlock.PLAYING).booleanValue()) {
                continue;
            }
            // Esc 挂起：本设备不出声，但服务端照播、别人照听（决策 AC）
            if (ClientSuspension.isSuspended(pos)) {
                skippedSuspended++;
                continue;
            }
            // 曲目**优先取服务端快照**（PacketSpeakerState）：方块实体的 NBT 同步出现过
            // "整份状态被重置"，不能拿它当播放依据。TE 只作为快照还没到时的兜底。
            ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
            if (snapshot != null) {
                RESUME_PENDING.remove(pos);
            } else if (waitingForSnapshot(pos, now)) {
                // Esc 刚恢复：还没拿到新快照。这一段宁可不出声，也不从 0 起播（决策 AC）
                skippedSuspended++;
                continue;
            } else {
                // 刚进服 / 中途走进来 / 从存档重进：手上没有快照，**先不出声**，等它（最多 60 tick）。
                //
                // 若先按方块实体的列表从 0 起播、指望快照晚到再纠正，结果没人纠正：建源之后只按
                // 本地时钟往前跑，快照晚到也不会 seek，于是有几率从 0 一直放到曲末，暂停再播才对齐。
                // 宁可晚 1 秒出声，也不要错位一整首。
                armSnapshotWait(pos, now);
                requestStateThrottled(pos, now);
                if (waitingForSnapshot(pos, now)) {
                    skippedSuspended++;
                    continue;
                }
            }
            String track = currentTrackOf(pos, speaker);
            if (track == null) {
                // 名字一时查不到（名单正在重拉、方块实体那份被重置）**不等于歌没了**：
                // 这一块还在播，就把手上这一路留着。拆掉的话要等下一份名单回来才能重建，
                // 中间那一段就是可听的空档。
                Group playing = GROUPS.get(pos);
                if (playing == null) {
                    // 本来就没有声源，也确实没有可播的东西：明确计数后跳过
                    skippedNoTrack++;
                    continue;
                }
                track = playing.track;
            }
            if (trackFile(track) == null) {
                // 本设备没有这首：向服务端要一份（多人下这首可能是别人放的）
                FileFetcher.request(track);
            }
            float amplitude = amplitude(player, pos, speaker, snapshot);
            if (amplitude <= 0f) {
                skippedSilent++;
                continue;
            }
            playingSeen++;
            // 起播/换歌有 1.7 秒准备时间（决策 BI ②）：锚点还没到的方块，这一 tick 不建源。
            // 不这样做的话，解码快的那台先出声，服务端一判曲末就把慢的那台切掉。
            if (snapshot != null && snapshot.msUntilStart(now) > 0L) {
                skippedStarting++;
                continue;
            }
            // 已播位置：**只认快照**（快照 + 本设备时钟累加）。没有快照就从 0 起，等它到达再纠正。
            long elapsedMs = snapshot != null ? snapshot.elapsedMs(now) : 0L;
            long serverDurationMs = snapshot != null ? snapshot.durationMs : 0L;
            PlayMode mode = snapshot != null ? snapshot.mode : speaker.getMode();
            Group group = GROUPS.get(pos);
            if (group != null && !group.track.equals(track)) {
                // 方块换歌了：旧的流与旧的位置都不再有意义
                group.dispose();
                group = null;
            }
            if (group == null) {
                group = new Group(pos, track);
                GROUPS.put(pos, group);
            }
            group.elapsedMs = elapsedMs;
            group.serverDurationMs = serverDurationMs;
            group.repeatOne = mode == PlayMode.REPEAT_ONE;
            group.amplitude = amplitude;
            fresh.put(pos, group);
            requestSync(pos, now);
            spawnNotes(minecraft, pos);
        }

        List<Group> live = new ArrayList<Group>(fresh.values());
        double[] powers = new double[live.size()];
        float[] peaks = new float[live.size()];
        for (int i = 0; i < live.size(); i++) {
            ensurePeak(live.get(i));
            powers[i] = (double) live.get(i).amplitude * live.get(i).amplitude;
            peaks[i] = live.get(i).peak();
        }
        float[] gains = GainBudget.gains(powers, peaks, category, HEADROOM);
        for (int i = 0; i < live.size(); i++) {
            drive(live.get(i), gains[i]);
        }

        Iterator<Map.Entry<BlockPos, Group>> iterator = GROUPS.entrySet().iterator();
        while (iterator.hasNext()) {
            Group stale = iterator.next().getValue();
            if (!fresh.containsKey(stale.pos)) {
                stale.dispose();
                iterator.remove();
            }
        }

        // 诊断：有方块在播、却一个组都没建起来——这是"点了播放没声音且日志空白"的唯一形态，
        // 每 40 tick 最多一行，避免刷屏
        // 起播等待期内没有源是**正常现象**，不能报成故障
        if (playingSeen > 0 && GROUPS.isEmpty() && skippedStarting == 0
            && now - lastEmptyDiagTick >= DIAG_INTERVAL) {
            lastEmptyDiagTick = now;
            Log.warn("有 " + playingSeen + " 块在播但没有建声源："
                + "无曲目名 " + skippedNoTrack + " 块、振幅为 0 " + skippedSilent + " 块、Esc 挂起/等快照 "
                + skippedSuspended + " 块；"
                + "扫描到方块 " + SPEAKERS.size() + " 块");
        }
    }

    // ------------------------------------------------------------------ 5 秒对账

    /** 这个方块自己那一路流；不在播返回 null。 */
    private static Group groupAt(BlockPos pos) {
        return GROUPS.get(pos);
    }

    /** 每 5 秒问一次服务端"这首该在播到哪"（决策 W 的兜底那条腿）。 */
    private static void requestSync(BlockPos pos, long now) {
        Long next = SYNC_NEXT_AT.get(pos);
        if (next != null && now < next.longValue()) {
            return;
        }
        Group group = groupAt(pos);
        if (group == null || group.audio == null) {
            return;
        }
        SYNC_NEXT_AT.put(pos, now + SYNC_INTERVAL_TICKS);
        Integer previous = SYNC_SEQ.get(pos);
        int seq = (previous == null ? 0 : previous.intValue()) + 1;
        SYNC_SEQ.put(pos, seq);
        ModNetwork.sendToServer(new PacketSyncRequest(pos, seq, group.enginePositionMs()));
    }

    /**
     * 收到权威进度：**只在这里决定要不要动声源**。
     *
     * <p>分级交给 {@link SeekPlan}：偏差 ≤750ms 只改界面数字；往前追用解码丢弃；
     * 往回退只能重开文件（声源没有"倒退"）。三种都由决策 W 定，这里只负责执行。
     */
    public static void acceptSync(PacketSyncState message) {
        BlockPos pos = message.getPos();
        Integer seq = SYNC_SEQ.get(pos);
        if (seq == null || seq.intValue() != message.getSeq()) {
            return; // 过期回包：网络抖动时前一次可能比后一次晚到
        }
        Group group = groupAt(pos);
        if (group == null || group.audio == null) {
            return; // 还没建源：起播等待期里不要乱动
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        long now = minecraft.world == null ? 0L : minecraft.world.getTotalWorldTime();
        long age = message.getServerTick() > 0L ? now - message.getServerTick() : 0L;
        age = Math.max(0L, Math.min(SYNC_MAX_AGE_TICKS, age));
        long target = message.getState() == PlaybackState.PLAYING
            ? message.getElapsedMs() + age * 50L
            : message.getElapsedMs();
        if (message.getDurationMs() > 0L) {
            target = Math.min(target, message.getDurationMs());
        }
        long enginePos = group.enginePositionMs();
        SeekPlan plan = SeekPlan.decide(enginePos, target);
        if (plan.action() == SeekPlan.Action.NONE) {
            group.elapsedMs = target;
            return;
        }
        Log.debug("对账 曲目「" + group.track + "」本机 " + enginePos
            + "ms 服务端 " + target + "ms 差 " + (target - enginePos) + "ms → " + plan.action());
        if (plan.action() == SeekPlan.Action.SKIP_FORWARD) {
            group.pendingSkipMs += plan.skipMs();
            return;
        }
        group.dispose();
        group.elapsedMs = target;
        group.pendingSkipMs = 0L;
    }

    /** 让这个方块的那一路流在音频层里跑起来，并跟上当前增益与位置。 */
    private static void drive(Group group, float gain) {
        reportDurationIfNeeded(group);
        group.gain = gain;

        // 对账判定"落后太多"时先解码丢弃差额，而不是重建声源（决策 W）。
        // 丢不掉的部分（解码跟不上）留在 pendingSkipMs 里，下个 tick 继续。
        if (group.pendingSkipMs > 0L && group.audio != null) {
            group.pendingSkipMs = group.audio.skipForward(group.pendingSkipMs);
        }

        // 文件可能是**后到的**（多人下这首刚从服务端下载下来）：每 tick 重查一次，
        // 下载完成就能直接出声，不必等换曲或重进世界。
        if (group.file == null) {
            group.file = trackFile(group.track);
        }
        if (group.file == null) {
            blocked(group, "本设备没有当前音频文件");
            return;
        }

        if (group.audio == null) {
            if (gain <= 0f) {
                // 音量为 0 就不建源：建了也只是白占 AL 资源
                blocked(group, "增益为 0（方块音量或唱片机分类音量为 0）");
                return;
            }
            if (!open(group)) {
                return;
            }
        }

        group.audio.pump();
        group.audio.setGain(gain);
        group.audio.setPosition(group.pos.getX() + 0.5D, group.pos.getY() + 0.5D,
            group.pos.getZ() + 0.5D);
        if (!escSuspended) {
            group.audio.play();
        }

        // 曲末：单曲循环就从头再来，否则等服务器换歌（决策 N）
        if (group.audio.isFinished()) {
            if (group.repeatOne) {
                group.restart();
                group.finishedTicks = 0;
                return;
            }
            group.finishedTicks++;
            if (group.finishedTicks > FINISHED_GRACE_TICKS && !group.restartedOnce) {
                // 服务端还在播、本设备却已经放完：多半是时长对不上。从头重来一次兜住，
                // 否则这里会一直静音到玩家去列表里点一下
                group.restartedOnce = true;
                group.finishedTicks = 0;
                Log.warn("曲目「" + group.track
                    + "」本设备已放完但服务端仍在播，从头重来一次");
                group.restart();
                return;
            }
            blocked(group, "本文件已播完，等待服务器换歌");
            return;
        }
        group.finishedTicks = 0;
    }

    /** 开一路播放流，并 seek 到"这一组已经播了多少"。 */
    private static boolean open(Group group) {
        long durationMs = durationMsOf(group);
        // 起播点落在曲末附近就从 0 开始（见 SeekPlan.restartTarget 的说明）。
        // 没有这条，一次算错的 elapsed 会让"建源即播完"，表现正好是"点了播放没声音"。
        long startMs = SeekPlan.restartTarget(group.elapsedMs, durationMs);
        if (startMs != group.elapsedMs) {
            Log.debug("曲目「" + group.track + "」起播点 "
                + group.elapsedMs + "ms 落在曲末（时长 " + durationMs + "ms），改从头播");
        }
        group.startOffsetMs = startMs;
        try {
            group.audio = backend.openTrack(group.file, startMs);
            group.audio.pump();
            Log.debug("建源 曲目「" + group.track + "」from=" + startMs
                + "ms pos=" + group.pos);
            return true;
        } catch (IOException e) {
            blocked(group, "打不开音频文件：" + describe(e));
            // 打不开的若是缓存文件，说明盘上那份已不是它该有的内容（决策 AQ）。
            // 只有"内容解不开"才去怀疑文件；"这一版不支持"或读盘失败都不能删玩家的歌。
            if (e instanceof AudioException && ((AudioException) e).isCorrupt()) {
                CacheVerifier.suspect(group.track, group.file);
            }
            group.dispose();
            return false;
        } catch (RuntimeException e) {
            // 声卡一侧彻底崩了时不要把客户端拖崩
            blocked(group, "创建音频源失败：" + e);
            group.dispose();
            return false;
        }
    }

    private static String describe(Exception e) {
        if (e instanceof AudioException) {
            return e.getMessage();
        }
        return e.toString();
    }

    /**
     * 记录并打印"这一组为什么不出声"。
     *
     * <p>只在原因**变化**时打一行。所以 reason 里**不要带随 tick 变化的数字**——
     * 把"晚加入 908 tick"写进原因文本，一首歌就能刷几百行。
     */
    private static void blocked(Group group, String reason) {
        if (reason.equals(group.blockedReason)) {
            return;
        }
        group.blockedReason = reason;
        Log.warn("曲目「" + group.track + "」本设备不出声：" + reason
            + "（gain=" + group.gain + " elapsed=" + group.elapsedMs
            + " pos=" + group.pos + "）");
    }

    /** 时长上报：服务端手上没有文件，曲末推进需要它（现由 index.ndjson 提供）。 */
    private static void reportDurationIfNeeded(Group group) {
        if (group.reported || group.analysis == null) {
            return;
        }
        int ticks = Math.round(group.analysis.seconds() * 20.0F);
        if (ticks <= 0) {
            return;
        }
        group.reported = true;
        ModNetwork.sendToServer(PacketSpeakerAction.duration(group.pos, ticks));
    }

    private static void ensurePeak(Group group) {
        if (group.analysis != null) {
            return;
        }
        group.analysis = TrackAnalysisCache.get(group.track);
        if (group.analysis == null && !TrackAnalysisCache.hasFailed(group.track)) {
            File file = trackFile(group.track);
            if (file != null) {
                TrackAnalysisCache.request(group.track, file);
            }
        }
    }

    /**
     * 单块对玩家的振幅：音量（平方曲线）× 线性距离衰减。
     *
     * <p>平方的理由（决策 Z）：线性曲线下 50% 的音量听起来只比 100% 小一点点，
     * 玩家会以为滑块坏了；平方后更接近等响度，也避免"多块叠加时低频先顶满"。
     */
    private static float amplitude(EntityPlayer player, BlockPos pos, SpeakerTileEntity tile,
                                   ClientSpeakerCache.Snapshot snapshot) {
        if (player == null) {
            return 1.0F;
        }
        // 音量/范围以快照为准：方块实体的 NBT 同步不可靠，多人下各端可能各读各的
        float volume = (snapshot != null ? snapshot.volume : tile.getVolume()) / 100.0F;
        float range = snapshot != null ? snapshot.audibleRange : tile.getAudibleRange();
        if (volume <= 0f || range <= 0f) {
            return 0f;
        }
        double distance = Math.sqrt(player.getDistanceSq(pos));
        float attenuation = 1.0F - (float) distance / range;
        if (attenuation <= 0f) {
            return 0f;
        }
        return volume * volume * attenuation;
    }

    /** 每块方块的"上次请求快照"的 tick，避免每 tick 都发。 */
    private static final Map<BlockPos, Long> STATE_REQUESTED_AT =
        new ConcurrentHashMap<BlockPos, Long>();

    private static void requestStateThrottled(BlockPos pos, long now) {
        Long last = STATE_REQUESTED_AT.get(pos);
        if (last != null && now - last < 40L) {
            return;
        }
        STATE_REQUESTED_AT.put(pos, now);
        ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
    }

    /**
     * 开始等这块的快照（已经有截止时间就不动它）。
     *
     * <p>Esc 恢复（{@code RESUME_PENDING.put(…)}）与"没有快照"共用同一张表：两者的意思都是
     * "暂时不知道播到哪，别急着建源"。
     */
    private static void armSnapshotWait(BlockPos pos, long now) {
        if (!RESUME_PENDING.containsKey(pos)) {
            RESUME_PENDING.put(pos, now + RESUME_TIMEOUT_TICKS);
        }
    }

    /**
     * 还在等这块的快照吗。
     *
     * <p>截止 tick 之前返回 true（这一轮不建源、不出声）；超时后返回 false 并**把标记置成 -1**
     * （别再 arm）——否则每 tick 都会重新开始等，组会从 {@code fresh} 里消失被回收，
     * 变成"永远不出声"。服务端一直不回包时退回"从 0 起播"，不能永久静音。
     */
    private static boolean waitingForSnapshot(BlockPos pos, long now) {
        Long until = RESUME_PENDING.get(pos);
        if (until == null || until.longValue() <= 0L) {
            return false;
        }
        if (now < until.longValue()) {
            return true;
        }
        RESUME_PENDING.put(pos, Long.valueOf(-1L));
        return false;
    }

    /** 这一组的曲目时长（毫秒）；还没扫到峰值/时长时返回 0（未知）。 */
    private static long durationMsOf(Group group) {
        // 服务端先知道（它收过上报），本地可能还没扫完；两者都只用来做"起播点是否落在曲末"的判断
        return group.serverDurationMs > 0L ? group.serverDurationMs : group.durationMs();
    }

    /**
     * 曲目名 → 本设备文件；文件不存在返回 null。
     *
     * <p>解析统一走 {@link TrackLibrary#fileOf}：按**内容 id** 找
     * {@code cache/<sha1>.ogg} 或 {@code store/<sha1>.ogg}，**投放口 {@code music/} 不参与**。
     * 引擎不再自己拼 {@code music/<name>}——按名字拼路径正是"同名换了内容就播错"
     * 的来源，也是"原件删了、库里明明还有却要重新取一遍"的来源。
     *
     * <p><b>结果按曲目名记忆</b>：这条路径每 5 tick 对每块在播方块都要问一次，而
     * {@code fileOf} 一次最多做四次 {@code isFile/length}。几十块方块一起播时那是每秒上百次
     * stat，全压在客户端主线程上——机械盘或杀软扫描下足以变成听得到的顿挫。文件在哪不会
     * 在一秒内变来变去，所以按 {@link TrackLibrary#resolution()} 作废：目录重扫、下载完成、
     * {@code /es reload} 都会让它 +1，答案变了记忆自然重算。
     */
    private static File trackFile(String track) {
        if (track == null) {
            return null;
        }
        long resolution = TrackLibrary.resolution();
        if (resolution != fileMemoResolution) {
            clearFileMemo();
            fileMemoResolution = resolution;
        }
        if (FILE_MEMO_MISSING.contains(track)) {
            return null;
        }
        if (FILE_MEMO.containsKey(track)) {
            return FILE_MEMO.get(track);
        }
        File file = TrackLibrary.fileOf(track);
        File resolved = file != null && file.isFile() ? file : null;
        if (resolved == null) {
            FILE_MEMO_MISSING.add(track);
        } else {
            FILE_MEMO.put(track, resolved);
        }
        return resolved;
    }

    /** 曲目名 → 文件 的记忆（只放"确认存在"的；不存在的另记一张集合，免得用 null 当值）。 */
    private static final Map<String, File> FILE_MEMO = new HashMap<String, File>();
    private static final Set<String> FILE_MEMO_MISSING = new HashSet<String>();
    /** 建表时 {@link TrackLibrary#resolution()} 的值。 */
    private static long fileMemoResolution = Long.MIN_VALUE;

    private static void clearFileMemo() {
        FILE_MEMO.clear();
        FILE_MEMO_MISSING.clear();
        fileMemoResolution = Long.MIN_VALUE;
    }

    // ------------------------------------------------------------------ 粒子

    /** 与上游一致：每 5 tick 一次，每次 2 个音符粒子。 */
    private static void spawnNotes(Minecraft minecraft, BlockPos pos) {
        if (minecraft.world.rand.nextInt(5) != 0) {
            return;
        }
        double x = pos.getX() + 0.5D;
        double y = pos.getY() + 1.05D;
        double z = pos.getZ() + 0.5D;
        for (int i = 0; i < 2; i++) {
            double note = minecraft.world.rand.nextInt(24) / 24.0D;
            minecraft.world.spawnParticle(EnumParticleTypes.NOTE,
                x + (minecraft.world.rand.nextDouble() - 0.5D) * 0.6D, y,
                z + (minecraft.world.rand.nextDouble() - 0.5D) * 0.6D,
                note, 0.0D, 0.0D);
        }
    }

    // ------------------------------------------------------------------ 内部类型

    /** 一个在播方块自己那一路流：位置、进度、对账都只归它。 */
    private static final class Group {
        final BlockPos pos;
        final String track;
        /** 音频文件；**可以为 null（后到）**：多人下这首是刚下载回来的，组可能比文件先存在。 */
        File file;
        /** 本块的振幅（音量² × 距离衰减），算跨组增益预算用。 */
        float amplitude;

        long elapsedMs;
        /** 建源时的起播点（毫秒）：真实位置 = startOffsetMs + 音频流的已播位置。 */
        long startOffsetMs;
        /** 还差多少毫秒要从流里解码丢弃（对账判定"落后太多"时用，决策 W 要求不重建声源）。 */
        long pendingSkipMs;
        /** 服务端给的曲目时长（0 = 还不知道）。起播的结尾保护区优先用它，本地还没扫出来也能兜住。 */
        long serverDurationMs;
        boolean repeatOne;
        float gain;
        String blockedReason;
        boolean reported;
        /** 已经"放完但服务端还在播"的连续 tick 数。 */
        int finishedTicks;
        /** 本组是否已经因为"放完却还在播"重来过一次（防死循环）。 */
        boolean restartedOnce;

        TrackAnalysis analysis;
        AudioTrack audio;

        Group(BlockPos pos, String track) {
            this.pos = pos;
            this.track = track;
            this.file = trackFile(track);
        }

        /** 真实播放位置（毫秒）：起播点 + 音频流自己走过多远（含跳过的部分）。 */
        long enginePositionMs() {
            long inTrack = audio == null ? 0L : audio.positionMs();
            return startOffsetMs + Math.max(0L, inTrack);
        }

        boolean isFinished() {
            return audio != null && audio.isFinished();
        }

        /** 单曲循环：整路流重建，比自己 seek 更干净（缓冲区里不会有旧数据）。 */
        void restart() {
            dispose();
            elapsedMs = 0L;
        }

        float peak() {
            return analysis == null ? 1.0F : analysis.peak;
        }

        long durationMs() {
            return analysis == null ? 0L : analysis.durationMs;
        }

        void dispose() {
            if (audio != null) {
                audio.close();
                audio = null;
            }
            blockedReason = null;
        }
    }
}