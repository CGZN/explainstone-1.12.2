package com.ginka.explainstone.client.gui;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.client.ClientCatalog;
import com.ginka.explainstone.client.ClientSetup;
import com.ginka.explainstone.client.ClientSpeakerCache;
import com.ginka.explainstone.client.OpenFolder;
import com.ginka.explainstone.client.TrackLibrary;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * **简单界面**：一页到底，服务端权威。
 *
 * <p>三条规则撑起整页：
 * <ol>
 *   <li>**列表只显示服务端目录里的曲目**（{@link ClientCatalog#names()}）。本机独有的文件不占这里的行，
 *       它们只在上传界面里出现——所以"提交后列表没变""这一页该不该跟目录同步"这类问题不存在；</li>
 *   <li>**勾选就是草稿**，关界面即丢；没有草稿文件、没有钉子、没有暂停同步；</li>
 *   <li>**提交后以回执为准**：收到 {@code PlaylistCommitted} 就把勾选换成回执那一份，不做乐观更新。</li>
 * </ol>
 *
 * <p>不做的事：分页（Edit / Latest / NowPlaying 三合一）、本地独有曲目进列表、「应用更改」/「加载当前播放列表」/
 * 「全部缓存」、冲突子页面、删除记录提示。完整界面见 PLAN 的 U13。
 */
@SideOnly(Side.CLIENT)
public class SpeakerScreen extends GuiScreen {

    private static final int BTN_PLAY = 1;
    private static final int BTN_PAUSE = 2;
    private static final int BTN_STOP = 3;
    private static final int BTN_SEND = 4;
    private static final int BTN_UPLOAD = 5;
    /**
     * 底部那个按钮：{@code gui.explainstone.ui.add_local}（「添加音乐」），打开本机
     * {@code music/} 目录，**不关闭界面**——关闭交给 ESC，界面里不再有第二个出口。
     *
     * <p>id 留 6：按钮 id 是身份，不复用成别的键。
     */
    private static final int BTN_ADD_LOCAL = 6;
    /** 右上角的播放模式切换（顺序 / 单曲循环）。 */
    private static final int BTN_MODE = 7;
    /** 「提交并播放」：一次动作完成"替换列表 + 从第一首开头"（U21）。 */
    private static final int BTN_SEND_PLAY = 8;

    private static final int LEFT_W = 86;
    private static final int ROW_H = 12;
    private static final int PAD = 6;
    private static final int FIELD_W = 44;
    /** 左侧按钮列：按钮高、常规步进、"停止"之后的加宽间隔（顶边见 {@link StatusLayout#BUTTON_TOP}）。 */
    private static final int BTN_H = 20;
    private static final int BTN_STEP = 24;
    private static final int BTN_GAP = 32;
    /** 折行后行与行的间距（状态行折成多行时用；单行时行距与既有布局一致）。 */
    private static final int LINE_H = StatusLayout.LINE_H;
    /** 模式按钮宽（右上角）。 */
    private static final int MODE_W = 78;
    /** 提交等回执的时限（tick）：5 秒。 */
    private static final int SUBMIT_TIMEOUT_TICKS = 100;
    /** 重建列表行的间隔（tick）：20 = 1 秒。 */
    private static final int REFRESH_TICKS = 20;
    /** 快照超过这么久没更新，打开界面时才补问一次状态（tick）：2 秒。 */
    private static final int STATE_REFRESH_AGE_TICKS = 40;
    /**
     * 低于这个尺寸不再排版，只画一句「窗口太小」。
     *
     * <p>下限取 222 高度：左侧按钮列到 196，音量输入框从 {@code height-26} 起，
     * 高度再小两者就开始叠（§2.3 记的就是这件事）。这里的口径是**停止显示**——
     * 与 {@code UploadScreen} 同一口径：放不下就只留提示，不往外挤。
     */
    private static final int MIN_W = 190;
    private static final int MIN_H = 222;

    /** 当前打开着的那个界面（回执要找到它）。同一时刻最多一个。 */
    private static SpeakerScreen opened;

    private final BlockPos pos;
    /** 服务端目录里的名字（这一页的全部行）。 */
    private final List<String> rows = new ArrayList<String>();
    /** 勾选：就是草稿，保序。 */
    private final Set<String> checked = new LinkedHashSet<String>();
    /**
     * "勾着、但服务端目录里已经没有"的名字。
     *
     * <p>{@link #rows} 里会给它们留一行并标出来：**不静默丢掉**——那样一次刷新就把玩家的勾选
     * 悄悄改了，和服务端 {@code /es add} 保留缺失项的口径正好相反。玩家看得见、点一下就能取消；
     * 提交时仍原样带上（服务端只校验名字合不合法，不要求目录里有）。
     */
    private final Set<String> missing = new LinkedHashSet<String>();
    /**
     * 勾选是否已经用方块快照上的列表填过。
     *
     * <p>为什么必须有：这一页的勾选代表"提交后会变成什么"。打开界面时若一个都不勾，
     * 玩家什么都不改直接点「提交」，发出去的就是**空列表**——等于把方块的列表清空。
     * 所以快照一到就按 {@code tracks} 填一次；只在玩家**还没动过**勾选时填
     * （{@link #checked} 为空），免得把玩家刚点的勾选覆盖掉。
     */
    private boolean seeded;
    /** 右上角的模式按钮：文案随快照变，所以要留引用。 */
    private GuiButton modeButton;
    /**
     * 「提交并播放」按钮：勾选为空时要置灰，得留引用。
     *
     * <p>为什么灰而不是"点了没反应"：空勾选点它等于"清空列表并播放"，
     * 这是那种"手滑一次就要收拾半天"的动作，必须在按下去之前就拦住。
     */
    private GuiButton sendPlayButton;
    private int scroll;
    private String status;
    /** 折行缓存（键 = 界面宽度 + 原文）：{@link #listBottom()} 每帧会被调多次，不该每帧重折。 */
    private String statusKey;
    private List<String> statusLines = java.util.Collections.emptyList();
    /** 状态行是否让到了按钮列右侧那一栏（见 {@link StatusLayout#hitsButtons}）。 */
    private boolean statusRight;
    private boolean submitting;
    /**
     * 这次等待回执的是不是「提交并播放」。
     *
     * <p>两种动作的回执是同一个包（{@code PlaylistCommitted}，PLAN 4.7：只认回执），
     * 服务端不区分也不该为一句文案加字段，所以由客户端记住自己刚点了哪个。
     */
    private boolean submitPlays;
    private long submitDeadline;
    private long nextRefresh;
    private List<String> lastServerNames = new ArrayList<String>();

    private GuiTextField volumeField;
    private GuiTextField rangeField;
    /**
     * 这两个框**被玩家改过**没有。
     *
     * <p>为什么必须记：打开界面时框里的值来自快照，快照没到就填的是默认值（100 / 16）。
     * 若关闭时无条件把框里的值发回去，**等于用默认值覆盖玩家在服务端设好的音量**。
     * 所以只有"玩家真的敲过"才发包。
     */
    private boolean volumeEdited;
    private boolean rangeEdited;

    public SpeakerScreen(BlockPos pos) {
        this.pos = pos;
    }

    public BlockPos pos() {
        return pos;
    }

    @Override
    public void initGui() {
        opened = this;
        buttonList.clear();
        if (!fits()) {
            // 太小：按钮与输入框都不建（看不见的按钮最容易被误点），字段置空让其余入口统一短路
            volumeField = null;
            rangeField = null;
            return;
        }
        int left = PAD;
        // 按钮列的竖直步进：24 / 24 / 24 / 32 / 24 / 24 / 24，7 个按钮的下沿 = 196。
        // 这个 196 在 StatusLayout.BUTTON_COLUMN_BOTTOM 里也写着（状态行要靠它决定是否让位），
        // 两处必须同步：改这里的步进就得改那里，否则状态行会压到按钮上。
        int y = StatusLayout.BUTTON_TOP;
        buttonList.add(new GuiButton(BTN_PLAY, left, y, LEFT_W, BTN_H, I18n.format("gui.explainstone.play")));
        y += BTN_STEP;
        buttonList.add(new GuiButton(BTN_PAUSE, left, y, LEFT_W, BTN_H, I18n.format("gui.explainstone.pause")));
        y += BTN_STEP;
        buttonList.add(new GuiButton(BTN_STOP, left, y, LEFT_W, BTN_H, I18n.format("gui.explainstone.stop")));
        y += BTN_GAP;
        buttonList.add(new GuiButton(BTN_SEND, left, y, LEFT_W, BTN_H, I18n.format("gui.explainstone.send")));
        y += BTN_STEP;
        // 「提交并播放」紧贴「提交」下方（U21）：两者只差"要不要真的替换掉现有列表"，
        // 放一列相邻才好对比。它不改下面三个播放键的含义，所以任何方块都能用。
        sendPlayButton = new GuiButton(BTN_SEND_PLAY, left, y, LEFT_W, BTN_H,
            I18n.format("gui.explainstone.send_play"));
        buttonList.add(sendPlayButton);
        y += BTN_STEP;
        buttonList.add(new GuiButton(BTN_UPLOAD, left, y, LEFT_W, BTN_H, I18n.format("gui.explainstone.ui.upload")));
        y += BTN_STEP;
        buttonList.add(new GuiButton(BTN_ADD_LOCAL, left, y, LEFT_W, BTN_H,
            I18n.format("gui.explainstone.ui.add_local")));

        // 播放模式：右上角，点一下在"顺序 → 单曲循环"之间切（决策 BK）
        // 高度必须 ≥20：GuiButton 的贴图是 20px，之前传 16 会把底边裁掉（实测"最下面一部分显示不出来"）
        modeButton = new GuiButton(BTN_MODE, width - PAD - MODE_W, 2, MODE_W, 20, modeLabel());
        buttonList.add(modeButton);

        // 打开界面时补一份状态：服务端只在"状态变化"时推快照，方块静止时永远不推，于是刚进服、
        // 或者一块停着的方块，界面会一直写着"还没收到方块的状态"。
        //
        // **只在手上没有、或者太旧时才问**：刚播过的快照（2 秒内）进度本来就靠本机时钟累加，
        // 再问一次只是多一次往返。界面打开这一下不该让服务端白干一遍。
        ClientSpeakerCache.Snapshot existing = ClientSpeakerCache.get(pos);
        if (existing == null || existing.ageTicks(currentTick()) > STATE_REFRESH_AGE_TICKS) {
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }

        int fieldY = height - 26;
        volumeField = new GuiTextField(0, fontRenderer, left + 30, fieldY, FIELD_W, 16);
        volumeField.setMaxStringLength(3);
        rangeField = new GuiTextField(1, fontRenderer, left + 30 + FIELD_W + 34, fieldY, FIELD_W, 16);
        rangeField.setMaxStringLength(2);
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        volumeField.setText(String.valueOf(snapshot == null ? 100 : snapshot.volume));
        rangeField.setText(String.valueOf(snapshot == null ? 16 : snapshot.audibleRange));

        seedCheckedFromSnapshot();
        refreshRows(true);
        // 首帧就可能被画出来（updateScreen 晚一帧），所以这里先算一次；
        // 之后每 tick 由 updateScreen 跟着勾选刷新
        sendPlayButton.enabled = !checked.isEmpty();
        // 目录：服务端变化会主动 ANNOUNCE，这里只在"未知 / 答案太旧"时兜底问一次
        ClientCatalog.requestRefreshIfStale();
        // 行尾状态交给后台线程算（界面只读内存，见 TrackLibrary#playableStatus）
        TrackLibrary.requestPlayable(rows);
    }

    /**
     * 当前尺寸放得下吗（见 {@link #MIN_W} / {@link #MIN_H}）。
     *
     * <p>除了固定下限，还要求状态行折完之后列表至少剩一行：服务端拒收的文案可以很长，
     * 窄窗口里折成好几行会一路向上长，长到吃掉整个列表时就该停手。
     */
    private boolean fits() {
        if (width < MIN_W || height < MIN_H) {
            return false;
        }
        int status = Math.max(1, statusLines().size());
        return listTop() + ROW_H <= height - 44 - (status - 1) * LINE_H;
    }

    /** 快照到了就把勾选填成方块的当前列表（只填一次，且只在玩家没动过时）。 */
    private void seedCheckedFromSnapshot() {
        if (seeded || !checked.isEmpty()) {
            return;
        }
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            return;
        }
        checked.addAll(snapshot.tracks);
        seeded = true;
        // 勾选刚有内容：缺失项要立刻补进列表，否则玩家看不到"这一首已经不在目录里"
        refreshRows(true);
    }

    @Override
    public void onGuiClosed() {
        commitFields();
        if (opened == this) {
            opened = null;
        }
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    /** 服务端回执：以它为准换掉勾选（不做乐观更新，所以这里才是"成功"的唯一证据）。 */
    public static void onCommitted(BlockPos pos, List<String> tracks) {
        SpeakerScreen screen = opened;
        if (screen != null && screen.pos.equals(pos)) {
            screen.applyCommitted(tracks);
        }
    }

    /**
     * 服务端**整包拒收**了这次操作：把"提交中"停掉，状态行直接写原因。
     *
     * <p>聊天栏已经有一条同样的提示，这里再落到状态行是因为玩家的视线在界面上：
     * 只弹聊天的话，界面会停在"提交中…"直到超时，看起来像"服务端没反应"。
     */
    public static void onRejected(String message) {
        SpeakerScreen screen = opened;
        if (screen != null) {
            screen.submitting = false;
            screen.submitPlays = false;
            screen.setStatus(message);
        }
    }

    private void applyCommitted(List<String> tracks) {
        checked.clear();
        checked.addAll(tracks);
        seeded = true;
        submitting = false;
        // 回执可能带回目录里没有的名字（服务端保留的缺失项）：重排一次，免得它们看不见
        refreshRows(true);
        // 两种动作的回执是同一个包，文案按本地记住的不是哪一个动作来选
        // （服务端"勾选与列表一致→按普通播放处理"时也回这份回执，所以文案只说"已请求播放"）
        setStatus(I18n.format(submitPlays
            ? "gui.explainstone.simple.committed_play"
            : "gui.explainstone.simple.committed", String.valueOf(tracks.size())));
        submitPlays = false;
    }

    private void refreshRows(boolean force) {
        List<String> names = ClientCatalog.names();
        if (!force && names.equals(lastServerNames)) {
            return;
        }
        lastServerNames = new ArrayList<String>(names);
        rows.clear();
        rows.addAll(names);
        // 勾选里"服务端目录已没有"的**不删**（用 checked.retainAll(rows) 会静默丢掉），
        // 而是补在末尾、标成"已不在目录"——玩家看得见、点一下能取消，提交时仍原样带上。
        // 与 /es add 保留缺失项同一口径。
        missing.clear();
        Set<String> known = new HashSet<String>(names);
        for (String name : checked) {
            if (!known.contains(name)) {
                rows.add(name);
                missing.add(name);
            }
        }
        int maxScroll = Math.max(0, rows.size() - visibleRows());
        if (scroll > maxScroll) {
            scroll = maxScroll;
        }
        // 目录变了，行尾状态跟着作废（新曲目可能刚下好/刚被删）。
        // 作废是 TrackLibrary 那边做的（后台），这里只把新名单排进去查一遍。
        TrackLibrary.requestPlayable(rows);
    }

    private int listTop() {
        return 24;
    }

    /**
     * 行右端那个"已缓存 / 未下载 / 检查中"（每帧每行一次）。
     *
     * <p><b>不落盘</b>：每帧调 {@code TrackLibrary.hasPlayable} 的话，一帧十几行就是几十次
     * {@code stat}，机械盘 / 杀软下能把主线程按几十毫秒，听感就是"卡一下"。这里只读
     * {@link TrackLibrary#playableStatus} 的内存快照，没有就让后台去查、这一帧显示"检查中"。
     *
     * @return {@code null} = 还没查出来（界面显示"检查中"）
     */
    private Boolean playable(String name) {
        return TrackLibrary.playableStatus(name);
    }

    private int listLeft() {
        return PAD + LEFT_W + PAD;
    }

    private int listWidth() {
        return width - listLeft() - PAD;
    }

    /**
     * 列表下沿：状态行占 {@code height-38} 起的一行、输入框在 {@code height-26}、按钮在 {@code height-10}。
     *
     * <p>状态行折成多行时**整体向上长**（最后一行位置不变），列表跟着让出对应的行高——
     * 不这么做的话，长文案（"找不到相应音频文件：xxx（先 /es list 看编号）"）在窄窗口里会压到列表上。
     */
    private int listBottom() {
        return height - 44 - (Math.max(1, statusLines().size()) - 1) * LINE_H;
    }

    private int visibleRows() {
        return Math.max(1, (listBottom() - listTop()) / ROW_H);
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        if (volumeField == null || rangeField == null) {
            return;
        }
        volumeField.updateCursorCounter();
        rangeField.updateCursorCounter();
        long now = currentTick();
        if (!seeded) {
            // 快照可能比界面晚到一瞬：到了就补种，不然点提交会发空列表
            seedCheckedFromSnapshot();
        }
        if (now >= nextRefresh) {
            nextRefresh = now + REFRESH_TICKS;
            refreshRows(false);
        }
        if (modeButton != null) {
            String label = modeLabel();
            if (!label.equals(modeButton.displayString)) {
                modeButton.displayString = label;
            }
        }
        if (sendPlayButton != null) {
            // 勾选是"点一行就变"的，所以每 tick 同步一次（initGui 里算一次不够）。
            // 服务端也会拒收空列表（PacketRejected.EMPTY_TRACKS）——这里是第一道，
            // 目的只是别让人按下去之后才看到一句"不行"。
            sendPlayButton.enabled = !checked.isEmpty();
        }
        if (submitting && now > submitDeadline) {
            submitting = false;
            submitPlays = false;
            setStatus(I18n.format("gui.explainstone.simple.submit_timeout"));
        }
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        switch (button.id) {
            case BTN_PLAY:
                send(PacketSpeakerAction.play(pos));
                setStatus(I18n.format("gui.explainstone.status.playing"));
                break;
            case BTN_PAUSE:
                send(PacketSpeakerAction.pause(pos));
                setStatus(I18n.format("gui.explainstone.status.paused"));
                break;
            case BTN_STOP:
                send(PacketSpeakerAction.stop(pos));
                setStatus(I18n.format("gui.explainstone.status.stopped"));
                break;
            case BTN_SEND:
                submit();
                break;
            case BTN_SEND_PLAY:
                submitAndPlay();
                break;
            case BTN_UPLOAD:
                commitFields();
                mc.displayGuiScreen(new UploadScreen(this, pos));
                break;
            case BTN_MODE: {
                PlayMode next = displayMode().nextActive();
                send(PacketSpeakerAction.mode(pos, next));
                // 不做乐观更新：按钮文案由快照刷新，这里只在状态行说一句"已切到哪"
                setStatus(I18n.format("gui.explainstone.mode", I18n.format(next.getTranslationKey())));
                break;
            }
            case BTN_ADD_LOCAL:
                openLocalMusic();
                break;
            default:
                break;
        }
    }

    /**
     * 「添加音乐」：调起系统的文件管理器，直接停在 {@code config/explainstone/music}。
     *
     * <p>**界面不关**（这个按钮不当"关闭"用，退出只有 ESC）：玩家拖完文件回来，
     * 点「上传…」页看列表即可——那一页每次打开都会重扫，而 {@code TrackLibrary.maybeRescan}
     * 本来就按目录 mtime 自动重扫，所以这里只顺手补一次、不为它加任何轮询。
     */
    private void openLocalMusic() {
        java.io.File dir = ClientSetup.musicDir;
        if (OpenFolder.open(dir)) {
            TrackLibrary.rescan();
            setStatus(I18n.format("gui.explainstone.simple.local_opened"));
        } else {
            setStatus(I18n.format("gui.explainstone.simple.local_failed",
                dir == null ? "?" : dir.getAbsolutePath()));
        }
    }

    /** 方块当前的播放模式；快照还没到就先按顺序显示（与方块实体的默认值一致）。 */
    private PlayMode displayMode() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        return snapshot == null ? PlayMode.SEQUENCE : snapshot.mode;
    }

    /** 按钮上的短文案（"顺序播放" / "单曲循环"）：长文案在 78 像素里放不下。 */
    private String modeLabel() {
        return I18n.format("gui.explainstone.mode.short." + displayMode().getId());
    }

    private void send(net.minecraftforge.fml.common.network.simpleimpl.IMessage message) {
        com.ginka.explainstone.net.ModNetwork.sendToServer(message);
    }

    /** 提交：没改动就不发（决策 AS 的第一条），否则发整份勾选并等回执。 */
    private void submit() {
        if (submitting) {
            return;
        }
        List<String> wanted = new ArrayList<String>(checked);
        List<String> current = currentTracks();
        if (wanted.equals(current)) {
            setStatus(I18n.format("gui.explainstone.send.nochange"));
            return;
        }
        send(PacketSpeakerAction.tracks(pos, wanted));
        submitting = true;
        submitPlays = false;
        submitDeadline = currentTick() + SUBMIT_TIMEOUT_TICKS;
        setStatus(I18n.format("gui.explainstone.simple.submitting"));
    }

    /**
     * 「提交并播放」（U21）：把当前勾选发上去，让服务端一次做完"替换列表 + 从第一首开头"。
     *
     * <p><b>为什么不在本地判断"草稿与列表一致就改发普通播放"</b>：客户端手里的列表是快照，
     * 可能滞后（方块实体的 NBT 同步会整份重置，D.21），拿它比会出现"该覆盖时没覆盖"——
     * 玩家明明改了勾选，服务端却按普通播放置之不理。一致性判断在服务端做
     * （{@code logic/SubmitAndPlay}），这里照发整份勾选。
     */
    private void submitAndPlay() {
        if (submitting) {
            return;
        }
        if (checked.isEmpty()) {
            // 按钮此时是灰的，走不到；留着是因为"灰"只是视觉，键盘/鼠标事件仍可能进来
            setStatus(I18n.format("gui.explainstone.simple.need_one"));
            return;
        }
        send(PacketSpeakerAction.tracksAndPlay(pos, new ArrayList<String>(checked)));
        submitting = true;
        submitPlays = true;
        submitDeadline = currentTick() + SUBMIT_TIMEOUT_TICKS;
        setStatus(I18n.format("gui.explainstone.simple.submitting_play"));
    }

    private List<String> currentTracks() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        return snapshot == null ? new ArrayList<String>() : new ArrayList<String>(snapshot.tracks);
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws java.io.IOException {
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (volumeField == null || rangeField == null) {
            return;
        }
        if (volumeField.mouseClicked(mouseX, mouseY, mouseButton)) {
            rangeField.setFocused(false);
            return;
        }
        if (rangeField.mouseClicked(mouseX, mouseY, mouseButton)) {
            volumeField.setFocused(false);
            return;
        }
        commitFields();
        if (mouseButton != 0) {
            return;
        }
        int left = listLeft();
        if (mouseX < left || mouseX > left + listWidth()) {
            return;
        }
        if (mouseY < listTop() || mouseY > listBottom()) {
            return;
        }
        int index = scroll + (mouseY - listTop()) / ROW_H;
        if (index < 0 || index >= rows.size()) {
            return;
        }
        String name = rows.get(index);
        if (!checked.remove(name)) {
            checked.add(name);
        } else if (missing.contains(name)) {
            // 取消勾选了一个"已不在目录"的条目：它现在既不在目录也不在勾选里，
            // 没有理由继续占一行（重建一次就会消失）
            refreshRows(true);
        }
    }

    @Override
    public void handleMouseInput() throws java.io.IOException {
        super.handleMouseInput();
        int wheel = org.lwjgl.input.Mouse.getEventDWheel();
        if (wheel == 0) {
            return;
        }
        int maxScroll = Math.max(0, rows.size() - visibleRows());
        scroll = Math.max(0, Math.min(maxScroll, scroll + (wheel > 0 ? -1 : 1)));
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws java.io.IOException {
        if (keyCode == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
            mc.displayGuiScreen(null);
            return;
        }
        if (keyCode == org.lwjgl.input.Keyboard.KEY_RETURN) {
            commitFields();
            return;
        }
        if (volumeField == null || rangeField == null) {
            super.keyTyped(typedChar, keyCode);
            return;
        }
        // 只收数字：音量 0–100、范围 1–64，多打的字符直接丢
        if (typedChar >= '0' && typedChar <= '9') {
            if (volumeField.isFocused()) {
                volumeField.textboxKeyTyped(typedChar, keyCode);
                volumeEdited = true;
                return;
            }
            if (rangeField.isFocused()) {
                rangeField.textboxKeyTyped(typedChar, keyCode);
                rangeEdited = true;
                return;
            }
        }
        // 删除键也算"改过"：否则把 100 删成 1 之后离开，界面显示 1、方块还是 100
        if (keyCode == org.lwjgl.input.Keyboard.KEY_BACK || keyCode == org.lwjgl.input.Keyboard.KEY_DELETE) {
            if (volumeField.isFocused()) {
                volumeField.textboxKeyTyped(typedChar, keyCode);
                volumeEdited = true;
                return;
            }
            if (rangeField.isFocused()) {
                rangeField.textboxKeyTyped(typedChar, keyCode);
                rangeEdited = true;
                return;
            }
        }
        super.keyTyped(typedChar, keyCode);
    }

    /**
     * 把编辑过的输入框夹到合法区间并发出；**没编辑过就什么都不做**。
     *
     * <p>这一条不是优化而是正确性：界面打开时若快照还没到，框里是默认值，
     * 无条件发出去会把玩家在服务端设好的音量/范围改掉。
     */
    private void commitFields() {
        if (volumeField == null || rangeField == null) {
            return;
        }
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (volumeEdited) {
            volumeEdited = false;
            int volume = parse(volumeField, snapshot == null ? 100 : snapshot.volume, 0, 100);
            volumeField.setText(String.valueOf(volume));
            send(PacketSpeakerAction.volume(pos, volume));
        }
        if (rangeEdited) {
            rangeEdited = false;
            int range = parse(rangeField, snapshot == null ? 16 : snapshot.audibleRange, 1, 64);
            rangeField.setText(String.valueOf(range));
            send(PacketSpeakerAction.range(pos, range));
        }
    }

    private int parse(GuiTextField field, int fallback, int min, int max) {
        if (field == null) {
            return fallback;
        }
        String text = field.getText();
        int value;
        try {
            value = Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    private void setStatus(String text) {
        status = text;
    }

    private TextWrap.Measure measure() {
        return new TextWrap.Measure() {
            @Override
            public int of(String text) {
                return fontRenderer == null ? text.length() * 6 : fontRenderer.getStringWidth(text);
            }
        };
    }

    /**
     * 底部状态行：按宽度折行，宽度或文案变了就重算。
     *
     * <p>**折行，不截断**：{@code trimStringToWidth} 会把"找不到相应音频文件：999（先 /es list
     * 看编号）"在窄窗口里砍成半句，玩家看不到括号里的补救办法，也没有任何别的途径能看到。
     */
    private List<String> statusLines() {
        String text = status != null ? status : currentLine();
        String key = width + "|" + height + "|" + text;
        if (!key.equals(statusKey)) {
            statusKey = key;
            List<String> lines = TextWrap.wrap(text, width - 2 * PAD, measure());
            statusRight = false;
            // 折行会让状态行往上长，长到进入左侧按钮列的高度区间时就压住按钮
            // （GUI 高 222 时单行状态行的 y 是 184，而最下面那个按钮占 176–196）。
            // 处理办法是**换栏**而不是砍字：挪到按钮列右侧那一栏（与列表同宽同左边界），从列表下方起画。
            if (StatusLayout.hitsButtons(height, lines.size())) {
                int rightWidth = listWidth() - 3;
                if (rightWidth >= 40) {
                    List<String> alt = TextWrap.wrap(text, rightWidth, measure());
                    // 换到窄栏后行数会变多，得确认列表还留得下一行；否则宁可让文字压在按钮上
                    // （读得到总比整页变成"窗口太小"强），这一档只在极窄极矮时才会走到。
                    if (listTop() + ROW_H <= height - 44 - (Math.max(1, alt.size()) - 1) * LINE_H) {
                        lines = alt;
                        statusRight = true;
                    }
                }
            }
            statusLines = lines;
        }
        return statusLines;
    }

    /** 列表里的整段提示（空列表 / 还没收到目录）：按列表宽度折行，不截断。 */
    private void drawWrapped(String text, int x, int y, int color) {
        List<String> lines = TextWrap.wrap(text, listWidth() - 3, measure());
        for (int i = 0; i < lines.size(); i++) {
            fontRenderer.drawString(lines.get(i), x, y + i * LINE_H, color);
        }
    }

    private long currentTick() {
        return mc.world == null ? 0L : mc.world.getTotalWorldTime();
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        if (!fits()) {
            drawCenteredString(fontRenderer, I18n.format("gui.explainstone.window_too_small"),
                width / 2, height / 2 - 4, 0xD0D0D0);
            return;
        }
        drawCenteredString(fontRenderer, blockTitle(), width / 2, 8, 0xFFFFFF);

        super.drawScreen(mouseX, mouseY, partialTicks);

        drawRect(listLeft() - 1, listTop() - 1,
            listLeft() + listWidth() + 1, listBottom() + 1, 0x66000000);
        if (rows.isEmpty()) {
            drawWrapped(I18n.format(ClientCatalog.isKnown()
                    ? "gui.explainstone.simple.empty" : "gui.explainstone.waiting_catalog"),
                listLeft() + 3, listTop() + 3, 0xA0A0A0);
        }
        int top = listTop();
        int visible = visibleRows();
        for (int i = 0; i < visible; i++) {
            int index = scroll + i;
            if (index >= rows.size()) {
                break;
            }
            String name = rows.get(index);
            int y = top + i * ROW_H;
            boolean on = checked.contains(name);
            drawRect(listLeft(), y, listLeft() + 10, y + 10, on ? 0xFF3A7D3A : 0xFF303030);
            if (on) {
                drawRect(listLeft() + 2, y + 2, listLeft() + 8, y + 8, 0xFF7BE07B);
            }
            boolean gone = missing.contains(name);
            Boolean cached = gone ? Boolean.TRUE : playable(name);
            String state = I18n.format(gone
                ? "gui.explainstone.status.gone"
                : cached == null ? "gui.explainstone.status.checking"
                : cached.booleanValue() ? "gui.explainstone.status.cached"
                : "gui.explainstone.status.pending");
            int stateW = fontRenderer.getStringWidth(state);
            // 名字放不下就省略号收尾：行高固定 12，折行会顶掉下一行；硬画则会盖住右边的状态字
            int nameMaxW = listWidth() - 14 - stateW - 3;
            String shown = nameMaxW > 8 ? TextWrap.ellipsize(name, nameMaxW, measure()) : name;
            // 缺失项用暗红：与"未下载"区分开，一眼能看出这一首不是本机没下、而是服务端目录里没了
            fontRenderer.drawString(shown, listLeft() + 14, y + 2,
                gone ? 0xB07A7A : (on ? 0xFFFFFF : 0xC0C0C0));
            fontRenderer.drawString(state, listLeft() + listWidth() - stateW - 3,
                y + 2, gone ? 0xB07A7A : 0x808080);
        }

        // 底部：音量 / 范围（输入框）＋ 状态行
        //
        // **状态行必须画在输入框上方**，不能画在 height-12：输入框占 [height-26, height-10]，
        // 状态行画在 height-12 会整行压在框里（实测"正在播放…"与「音量」「范围」叠在一起）。
        // 这里与 UploadScreen 用同一套口径：状态行 height-38（占 9px 到 height-29），
        // 输入框仍在 height-26，两者留 3px，列表下沿 height-44 在状态行之上 6px。
        int fieldY = height - 26;
        fontRenderer.drawString(I18n.format("gui.explainstone.volume"), PAD, fieldY + 4, 0xC0C0C0);
        volumeField.drawTextBox();
        fontRenderer.drawString(I18n.format("gui.explainstone.range"), PAD + 30 + FIELD_W + 4, fieldY + 4, 0xC0C0C0);
        rangeField.drawTextBox();

        List<String> lines = statusLines();
        // 撞上按钮列时已换到右栏（与列表同左边界），否则仍是那条横跨底部的单栏
        int statusX = statusRight ? listLeft() : PAD;
        for (int i = 0; i < lines.size(); i++) {
            int y = height - 38 - (lines.size() - 1 - i) * LINE_H;
            fontRenderer.drawString(lines.get(i), statusX, y, 0xD0D0D0);
        }
    }

    /**
     * 标题：用方块自己的名字（颂美铃 / 讲解石），拿不到才用通用标题。
     *
     * <p>标题不能固定写 {@code gui.explainstone.title}（"讲解石"）：两种方块共用一个界面，
     * 右键颂美铃也显示"讲解石"就错了，标题必须跟着方块走。
     */
    private String blockTitle() {
        if (mc != null && mc.world != null) {
            net.minecraft.block.state.IBlockState state = mc.world.getBlockState(pos);
            net.minecraft.block.Block block = state.getBlock();
            if (block instanceof com.ginka.explainstone.block.SpeakerBlock) {
                String name = block.getLocalizedName();
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
        }
        return I18n.format("gui.explainstone.title");
    }

    /** 没有临时文案时显示：正在播什么 / 勾了几首（暂停时补一句是谁按的）。 */
    private String currentLine() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            return I18n.format("gui.explainstone.simple.no_snapshot");
        }
        String track = snapshot.current >= 0 && snapshot.current < snapshot.tracks.size()
            ? snapshot.tracks.get(snapshot.current) : "—";
        String line = I18n.format("gui.explainstone.simple.line", track, String.valueOf(checked.size()));
        // 「由 X 暂停」：只在真的暂停且知道是谁的时候加。播放中/停止时没有归属可谈
        if (snapshot.state == PlaybackState.PAUSED && !snapshot.operator.isEmpty()) {
            line = line + " " + I18n.format("gui.explainstone.simple.by", snapshot.operator);
        }
        return line;
    }

    /** 上传界面关闭时回来，列表可能已经有新曲目了。 */
    void onUploadScreenClosed() {
        // 刚传完文件：目录确实变了，这里值得强制问一次（与"打开界面"的按需刷新不同）
        ClientCatalog.requestRefresh();
        nextRefresh = 0L;
        refreshRows(true);
    }
}
