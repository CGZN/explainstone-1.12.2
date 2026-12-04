package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.ginka.explainstone.logic.TrackListAssembly;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.PacketSpeakerList;
import com.ginka.explainstone.net.PacketSpeakerState;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;

import com.ginka.explainstone.tile.SpeakerTileEntity;

import net.minecraft.client.Minecraft;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/**
 * 客户端保存的**服务端状态快照**（由 {@link PacketSpeakerState} 推送，不经过方块实体的 NBT 同步）。
 *
 * <p>为什么另起一份：方块实体那条同步链路在某些时序下会把整份状态重置（服务端刚说
 * 列表 73 首，一秒后两端都变成 0 首"），不能当唯一依据。播放是否出声、播哪首、播到哪，
 * 这些**必须可信**，所以由服务端主动推一份到我们自己的缓存里。
 *
 * <p><b>名单单独拉</b>：快照只带 {@code listVersion} + 条数，名单由
 * {@link PacketSpeakerList} 分批送来。版本对不上时这里发一条 {@code REQUEST_LIST}，
 * 同一版本在 {@link #LIST_RETRY_MS} 内不重复请求。
 *
 * <p>时间语义：快照里带的是"服务端发包那一刻的已播毫秒"。客户端拿到后以本设备时钟继续累加
 * （{@link #elapsedMs}），**不拿本设备时间去减服务端的锚点**（踩坑 37）。
 *
 * <p>包还带"发包瞬间的服务端世界时间"（{@code serverTick}）。它与"收到时的本设备 tick"
 * 的差就是**这一包在路上花了多久**，起播时把这一段补上——否则客户端总比服务端晚出发，
 * 曲末永远是服务端先到（实测的"没播完就切"）。补偿**限幅 0..20 tick**：两端世界时间可能差
 * 几百 tick（"晚加入 908 tick"），无限制相减会让进度一次跳几十秒；只采信像正常网络延迟的那一段。
 */
public final class ClientSpeakerCache {

    /** 一条快照。 */
    public static final class Snapshot {
        public final PlaybackState state;
        public final boolean playing;
        public final long elapsedMs;
        public final long durationMs;
        /** 当前曲目在 {@link #tracks} 里的序号（服务端给，已夹在有效范围）。 */
        public final int current;
        /** 音量 / 可听范围 / 播放模式也以快照为准：多人下各端的 TE 副本可能不同步。 */
        public final int volume;
        public final int audibleRange;
        public final PlayMode mode;
        public final List<String> tracks;
        /** 最后一个操作者（玩家名）；空串 = 不知道。**只用于显示**。 */
        public final String operator;
        /** 收到时的本设备 tick，用来累加。 */
        private final long receivedAtTick;
        /** 这一包在路上的时间（tick），限幅 0..{@link #MAX_PACKET_AGE_TICKS}。 */
        private final long packetAgeTicks;
        /** 收到这一刻离起播锚点还有多久（毫秒）；0 = 立刻可以建源（决策 BI ②）。 */
        private final long msUntilStartAtReceive;
        /** 收到时的墙上时间，只用于淘汰。 */
        private final long receivedAtWallClock;

        Snapshot(PlaybackState state, boolean playing, long elapsedMs, long durationMs, int current,
                 int volume, int audibleRange, PlayMode mode, List<String> tracks,
                 long receivedAtTick, long serverTick, long anchorTick, String operator) {
            this.state = state;
            this.playing = playing;
            this.elapsedMs = elapsedMs;
            this.durationMs = durationMs;
            this.volume = volume;
            this.audibleRange = audibleRange;
            this.mode = mode == null ? PlayMode.SEQUENCE : mode;
            this.current = tracks == null || tracks.isEmpty()
                ? 0 : Math.max(0, Math.min(current, tracks.size() - 1));
            this.tracks = Collections.unmodifiableList(tracks);
            this.operator = operator == null ? "" : operator;
            this.receivedAtTick = receivedAtTick;
            long age = serverTick > 0L ? receivedAtTick - serverTick : 0L;
            this.packetAgeTicks = Math.max(0L, Math.min(MAX_PACKET_AGE_TICKS, age));
            // 服务端把锚点放在"发包时刻 + 起播延迟"，减去包在路上那段，就是本设备还要等多久。
            long untilAnchorTicks = anchorTick > 0L && serverTick > 0L ? anchorTick - serverTick : 0L;
            long remainTicks = Math.max(0L,
                Math.min(MAX_START_DELAY_TICKS, untilAnchorTicks - this.packetAgeTicks));
            this.msUntilStartAtReceive = remainTicks * 50L;
            this.receivedAtWallClock = System.currentTimeMillis();
        }

        /** 现在播到哪（毫秒）：播放态在本设备时钟上继续走，其余状态冻结。 */
        public long elapsedMs(long nowTick) {
            if (state != PlaybackState.PLAYING) {
                return elapsedMs;
            }
            long deltaTicks = Math.max(0L, nowTick - receivedAtTick) + packetAgeTicks;
            long value = elapsedMs + deltaTicks * 50L;
            return durationMs > 0L ? Math.min(value, durationMs) : value;
        }

        /**
         * 还要等多久才该出声（毫秒）；0 = 现在就能建源。
         *
         * <p>服务端起播会留 1 秒准备时间（决策 BI ②）。各客户端解码/填缓冲的快慢不同，
         * 谁先建好谁就先出声——所以统一按锚点排队，而不是"收到快照就播"。
         */
        public long msUntilStart(long nowTick) {
            if (msUntilStartAtReceive <= 0L) {
                return 0L;
            }
            long passed = Math.max(0L, nowTick - receivedAtTick) * 50L;
            return Math.max(0L, msUntilStartAtReceive - passed);
        }

        /**
         * 这份快照是多久以前收到的（tick）。
         *
         * <p>界面打开时用它决定"要不要再问一次"：几十 tick 内的快照足够新，进度本来就是本机时钟
         * 累加出来的，再问一次只是多一次往返。
         */
        public long ageTicks(long nowTick) {
            return Math.max(0L, nowTick - receivedAtTick);
        }

        /** 服务端正在播的那首；列表为空返回 null。 */
        public String currentTrack() {
            return tracks.isEmpty() ? null : tracks.get(current);
        }

        /**
         * 名单后到时用它换掉列表，**其余字段（尤其是收到时刻）原样保留**。
         *
         * <p>不能重新走一遍构造函数：那会把 {@code receivedAtTick} 刷成"现在"，
         * 于是已经走过的时间被抹掉、进度会往回跳一下。
         */
        Snapshot withTracks(List<String> names) {
            return new Snapshot(this, names);
        }

        /** 拷贝构造：只换列表与夹过的 current，时间字段逐项保留。 */
        private Snapshot(Snapshot base, List<String> names) {
            List<String> safe = names == null ? Collections.<String>emptyList() : names;
            this.state = base.state;
            this.playing = base.playing;
            this.elapsedMs = base.elapsedMs;
            this.durationMs = base.durationMs;
            this.volume = base.volume;
            this.audibleRange = base.audibleRange;
            this.mode = base.mode;
            this.tracks = Collections.unmodifiableList(new ArrayList<String>(safe));
            this.current = safe.isEmpty()
                ? 0 : Math.max(0, Math.min(base.current, safe.size() - 1));
            this.operator = base.operator;
            this.receivedAtTick = base.receivedAtTick;
            this.packetAgeTicks = base.packetAgeTicks;
            this.msUntilStartAtReceive = base.msUntilStartAtReceive;
            this.receivedAtWallClock = base.receivedAtWallClock;
        }
    }

    /** 一个方块的名单缓存：版本 + 已收到的部分。 */
    private static final class TrackList {
        int version;
        /** 服务端说一共有几首；-1 = 还没收到任何一批（此时不算"完整"，也就不会挡住请求）。 */
        int total = -1;
        final List<String> names = new ArrayList<String>();
        /** 已经为哪个版本发过请求；{@code -1} = 没发过。 */
        int requestedVersion = -1;
        long requestedAtMs;

        boolean complete() {
            return total >= 0 && names.size() >= total;
        }
    }

    /** 同版本请求的最小间隔：丢包/畸形批次之后靠它重试，又不至于每收到一份快照就发一条。 */
    private static final long LIST_RETRY_MS = 2000L;

    /** 上限：一个存档玩久了会路过大几百个方块，不封顶就是慢性泄漏（每条几百字节，但只增不减）。 */
    private static final int MAX_ENTRIES = 512;
    /** 包年龄补偿的上限（tick）：1 秒。超过就当"两端时钟不同步"，不采信。 */
    private static final long MAX_PACKET_AGE_TICKS = 20L;
    /** 起播延迟的上限（tick）：2 秒。超过就当坏包/时钟错乱，按"立刻起播"处理。 */
    private static final long MAX_START_DELAY_TICKS = 40L;
    /** 超过这个时间的条目视为"不会再看的"，优先淘汰。 */
    private static final long STALE_MS = 5L * 60L * 1000L;

    private static final Map<BlockPos, Snapshot> CACHE = new ConcurrentHashMap<BlockPos, Snapshot>();
    /** 每个方块的名单缓存（按 {@code listVersion} 拼装）。与快照分开淘汰：名单大、但复用率高。 */
    private static final Map<BlockPos, TrackList> LISTS = new ConcurrentHashMap<BlockPos, TrackList>();

    private ClientSpeakerCache() {
    }

    /**
     * 由**客户端主线程**调用（各 {@code Packet*Handler} 都先 {@code addScheduledTask}）。
     *
     * <p>这里读 {@code world.getTotalWorldTime()} 就是因为已经在主线程——早前注释写"网络线程调用、
     * 不碰世界"，与 {@code PacketSpeakerState.Handler} 的实现正好相反。map 用
     * {@code ConcurrentHashMap} 不是为跨线程写，而是为：主线程每帧读、tick 里淘汰，不想到处加锁。
     */
    public static void accept(PacketSpeakerState message) {
        BlockPos key = message.getPos().toImmutable();
        long now = Minecraft.getMinecraft().world == null
            ? 0L
            : Minecraft.getMinecraft().world.getTotalWorldTime();
        CACHE.put(key, new Snapshot(message.getState(), message.isPlaying(),
            message.getElapsedMs(), message.getDurationMs(), message.getCurrent(),
            message.getVolume(), message.getAudibleRange(), PlayMode.byOrdinal(message.getMode()),
            namesFor(key), now, message.getServerTick(),
            message.getAnchorTick(), message.getOperator()));
        requestListIfStale(key, message.getListVersion());
        evictIfNeeded();
    }

    /**
     * 接收到一批名单（{@link PacketSpeakerList}）。
     *
     * <p>拼接规则：{@code offset} 必须正好接在已收到的尾部。对不上（丢批 / 版本换了 / 乱序）
     * 就把这份作废、清空重来，并立刻重拉一次——否则会一直停在"半个名单"。
     */
    public static void acceptList(PacketSpeakerList message) {
        if (message == null || message.getPos() == null) {
            return;
        }
        BlockPos key = message.getPos().toImmutable();
        TrackList list = LISTS.get(key);
        if (list == null || list.version != message.version()) {
            list = new TrackList();
            list.version = message.version();
            list.total = message.total();
            LISTS.put(key, list);
        }
        // 拼装规则在 TrackListAssembly（纯逻辑 + 单测）：offset 必须接在尾部，否则整份作废
        TrackListAssembly.Result result =
            TrackListAssembly.accept(message.total(), message.offset(), message.names(), list.names);
        if (!result.accepted()) {
            // 拼接不上：整份作废，从头再要。留半个名单比没有更难查
            list.names.clear();
            list.total = Math.max(0, message.total());
            list.requestedVersion = -1;
            requestListIfStale(key, list.version);
            return;
        }
        list.names.clear();
        list.names.addAll(result.names());
        if (result.complete()) {
            Snapshot current = CACHE.get(key);
            if (current != null) {
                CACHE.put(key, current.withTracks(list.names));
            }
        }
    }

    /**
     * 手上这份名单能不能用。
     *
     * <p>版本对上用新的；版本没对上但手上有旧的，**先沿用旧的**——换成空表会让
     * {@code Snapshot.currentTrack()} 立刻变成 null，播放引擎会当成"没有可播曲目"而中断。
     * 旧名单最多错一个网络来回（下一次 {@link PacketSpeakerList} 就到）。
     */
    private static List<String> namesFor(BlockPos pos) {
        TrackList list = LISTS.get(pos);
        // 版本对不上也先沿用旧名单（见上面的说明）：宁可显示错一个名字，也不让播放中断
        return list == null ? Collections.<String>emptyList() : list.names;
    }

    /** 版本不对就发一条 {@code REQUEST_LIST}；同一版本 2 秒内不重复发。 */
    private static void requestListIfStale(BlockPos pos, int version) {
        if (version <= 0) {
            return;
        }
        TrackList list = LISTS.get(pos);
        if (list != null && list.version == version && list.complete()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (list != null && list.requestedVersion == version
            && nowMs - list.requestedAtMs < LIST_RETRY_MS) {
            return;
        }
        TrackList target = list == null ? new TrackList() : list;
        target.requestedVersion = version;
        target.requestedAtMs = nowMs;
        LISTS.put(pos, target);
        ModNetwork.sendToServer(PacketSpeakerAction.requestList(pos));
    }

    public static Snapshot get(BlockPos pos) {
        return pos == null ? null : CACHE.get(pos.toImmutable());
    }

    /**
     * 丢掉这一块的快照（Esc 恢复时用）：旧位置的快照不可信，必须等一份新的回来。
     *
     * <p>只删条目、不发请求——请求由 {@code SpeakerPlayback} 统一发，避免两处各发一次。
     */
    public static void invalidate(BlockPos pos) {
        if (pos != null) {
            CACHE.remove(pos.toImmutable());
        }
    }

    /**
     * 丢掉"这个坐标上已经不是讲解石"的快照。
     *
     * <p>为什么必须有：快照是按坐标存的，打掉方块后那份记录不会自己消失。原地再放一块新的，
     * 新方块是空的，但客户端还在拿旧快照显示"上一块的曲目和进度"，进度还照走（因为快照是 PLAYING）。
     * 表现就是「状态没清零、没声音、没粒子」。
     */
    public static void forgetMissing(World world) {
        if (world == null) {
            return;
        }
        for (BlockPos pos : CACHE.keySet()) {
            if (!world.isBlockLoaded(pos)) {
                continue;
            }
            TileEntity raw = world.getTileEntity(pos);
            if (!(raw instanceof SpeakerTileEntity)) {
                CACHE.remove(pos);
                LISTS.remove(pos);
            }
        }
    }

    public static void clear() {
        CACHE.clear();
        LISTS.clear();
    }

    /**
     * 只在超限时动手，不每包都扫。
     *
     * <p>先按"收到时间"清掉 5 分钟没再更新过的；如果还是超限，就整表清空——
     * 快照随时会被下一次 `sync()` 重新推来，清空的代价只是短暂回到"没有快照"，
     * 比无界增长好得多。
     */
    private static void evictIfNeeded() {
        if (CACHE.size() <= MAX_ENTRIES) {
            return;
        }
        long cutoff = System.currentTimeMillis() - STALE_MS;
        Iterator<Map.Entry<BlockPos, Snapshot>> iterator = CACHE.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue().receivedAtWallClock < cutoff) {
                iterator.remove();
            }
        }
        if (CACHE.size() > MAX_ENTRIES) {
            CACHE.clear();
            LISTS.clear();
        }
    }
}
