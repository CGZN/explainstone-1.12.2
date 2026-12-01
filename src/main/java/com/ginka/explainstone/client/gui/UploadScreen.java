package com.ginka.explainstone.client.gui;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.client.ClientCatalog;
import com.ginka.explainstone.client.ClientSetup;
import com.ginka.explainstone.client.Uploader;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * **上传界面（0.12.0）**：本机 {@code music/} 里每一首的去向，一行一个状态。
 *
 * <p>五个状态（判定全在 {@link LocalTrackStatus}，这里只画）：
 * <b>已上传</b>（服务端目录里已有这个名字）/ <b>上传中</b> / <b>重传中</b> / <b>不可上传</b>（附原因）/
 * <b>可上传</b>。点「可上传」那一行就开始传；**除它以外一律不发包**，只在状态行说原因。
 *
 * <p><b>「已上传」在界面上是禁止项</b>：这一行点了不会重传，也不会发出任何包。判定看服务端目录
 * （服务端权威），所以**目录还没到的那一瞬也不许点**——那时候每行都只能算"不知道"，
 * 放行等于让刚传完的歌被再传一遍。两道闸：目录未知 → 一律不传；目录已知但这一首已在
 * 目录里 → 也不传（防止 10 tick 的刷新间隔里点中刚传完的那一行）。
 *
 * <p>它单独成一页（而不是塞进主界面），因为主界面只该出现"服务端有的曲目"——两个列表混在一页里，
 * 又回到了 0.10.x「一页承担两种事实」的老路。
 */
@SideOnly(Side.CLIENT)
public class UploadScreen extends GuiScreen {

    private static final int BTN_BACK = 1;
    private static final int BTN_RESCAN = 2;
    private static final int ROW_H = 12;
    private static final int PAD = 6;
    private static final int REFRESH_TICKS = 10;
    /** 顶部提示文字的第一行基线（标题在 8）。 */
    private static final int HINT_TOP = 20;
    /** 折行后行与行的间距：与原来"hint 20 / 进度行 31"一致，所以单行时布局分毫不动。 */
    private static final int LINE_H = 11;
    /**
     * 低于这个尺寸就不再排版，只画一句「窗口太小」。
     *
     * <p>1.1.6 只解决了"一行放不下就截断"，没解决"窗口小到什么都放不下"：GUI 窄下去时
     * 折出来的行**更多**，高度又不够，于是提示直接画到标题与按钮上（实测 227×105 整页叠字）。
     * 这里的口径是**停止显示**，不是继续挤：宽度不足两颗按钮、或 hint + 进度 + 至少一行列表 +
     * 状态行装不下，就只留一句提示。判定用当帧的文案（英文比中文长，可能同尺寸下中文放得下、英文放不下）。
     */
    private static final int MIN_W = 180;
    private static final int MIN_H = 140;

    private final SpeakerScreen parent;
    private final BlockPos pos;
    private final List<LocalTrackStatus.Row> rows = new ArrayList<LocalTrackStatus.Row>();
    /** 名字 → 编码：列表刷新时读一次页头（8KB），不在每帧渲染里读盘。 */
    private final java.util.Map<String, Codec> codecs = new java.util.HashMap<String, Codec>();
    /**
     * 页头判定结果的跨刷新缓存（3.0.6）：名字 → 上次的（体积 + 修改时间 + 编码）。
     *
     * <p>{@link #reload()} 每 0.5 秒跑一次，以前每次都把所有 .ogg 的页头重读一遍——
     * 一页几十首就是几十次开文件。只有体积或修改时间变了的才重读；玩家拖进新文件、
     * 或替换同名文件都会改这两项，所以判定不会滞后。
     */
    private final java.util.Map<String, CodecInfo> codecCache =
        new java.util.HashMap<String, CodecInfo>();
    private final Set<String> failed = new HashSet<String>();
    private int scroll;
    private String status;
    private long nextRefresh;
    private String lastUploading;
    private boolean wasBusy;
    /**
     * 折行结果的缓存：键是"界面宽度 + 原文"。
     *
     * <p>为什么要缓存：{@link #listTop()} 在 mouseClicked、visibleRows 里都会被调到，每帧还会被列表循环调，
     * 每帧重新折一遍纯属浪费；而宽度或语言一变（键变了）就必须重算——切中英文时同一条文案的宽度差很多，
     * 拿旧行数排版会把列表上沿算错。
     */
    private String hintKey;
    private List<String> hintLines = Collections.emptyList();
    private String statusKey;
    private List<String> statusLines = Collections.emptyList();

    public UploadScreen(SpeakerScreen parent, BlockPos pos) {
        this.parent = parent;
        this.pos = pos;
    }

    @Override
    public void initGui() {
        buttonList.clear();
        if (!fits()) {
            // 太小：连按钮都不放。看不见却点得到，比"不显示"更像坏了
            return;
        }
        buttonList.add(new GuiButton(BTN_RESCAN, PAD, height - 26, 80, 20,
            I18n.format("gui.explainstone.ui.rescan")));
        buttonList.add(new GuiButton(BTN_BACK, width - PAD - 80, height - 26, 80, 20,
            I18n.format("gui.explainstone.ui.back")));
        reload();
    }

    /**
     * 当前尺寸放得下吗（见 {@link #MIN_W} 的说明）。
     *
     * <p>用的是**折行之后**的行数，所以同一尺寸下中英文结论可能不同——这正是想要的：
     * 英文那句 hint 更长，它放不下时不该硬画。
     */
    private boolean fits() {
        if (width < MIN_W || height < MIN_H) {
            return false;
        }
        int hint = Math.max(1, hintLines().size());
        int status = Math.max(1, statusLines().size());
        int top = HINT_TOP + hint * LINE_H + 13;
        int bottom = height - 46 - (status - 1) * LINE_H;
        return bottom - top >= ROW_H;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    /** Esc / 关闭都回主界面（不是回到游戏）。 */
    @Override
    public void onGuiClosed() {
        if (parent != null) {
            parent.onUploadScreenClosed();
        }
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button.id == BTN_BACK) {
            mc.displayGuiScreen(parent);
        } else if (button.id == BTN_RESCAN) {
            reload();
            setStatus(I18n.format("gui.explainstone.upload.rescanned",
                String.valueOf(rows.size())));
        }
    }

    private void reload() {
        File dir = ClientSetup.musicDir;
        File[] files = dir == null ? null : dir.listFiles();
        List<File> list = new ArrayList<File>();
        if (files != null) {
            list.addAll(Arrays.asList(files));
            Collections.sort(list, new Comparator<File>() {
                @Override
                public int compare(File left, File right) {
                    return left.getName().compareTo(right.getName());
                }
            });
        }
        codecs.clear();
        for (File file : list) {
            // 只认 .ogg：判编码要读文件头，没必要为 .mp3 这类（注定被判 BLOCKED）也读一遍
            String name = file.getName();
            if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
                codecs.put(name, codecOf(file));
            }
        }
        // 已经不在目录里的名字别一直占着缓存（玩家删歌/改名会把条目留下来）
        codecCache.keySet().retainAll(codecs.keySet());
        rows.clear();
        rows.addAll(LocalTrackStatus.build(list,
            ClientCatalog.isKnown() ? new HashSet<String>(ClientCatalog.names()) : null,
            Uploader.currentName(), failed));
        int maxScroll = Math.max(0, rows.size() - visibleRows());
        if (scroll > maxScroll) {
            scroll = maxScroll;
        }
    }

    /**
     * 读这一首的编码，带缓存（见 {@link #codecCache}）。
     *
     * <p>键里带体积与修改时间：同名文件被替换时这两项一定变，判定跟着更新；
     * 内容没变的文件不必每 0.5 秒重开一次。
     */
    private Codec codecOf(File file) {
        String name = file.getName();
        long size = file.length();
        long modified = file.lastModified();
        CodecInfo cached = codecCache.get(name);
        if (cached != null && cached.size == size && cached.modified == modified) {
            return cached.codec;
        }
        Codec detected = OggCodec.detect(file);
        codecCache.put(name, new CodecInfo(size, modified, detected));
        return detected;
    }

    /** 页头判定的一条缓存记录。 */
    private static final class CodecInfo {
        final long size;
        final long modified;
        final Codec codec;

        CodecInfo(long size, long modified, Codec codec) {
            this.size = size;
            this.modified = modified;
            this.codec = codec;
        }
    }

    /**
     * 列表上沿：标题(8) + 折行后的 hint + 进度/排队行，再留 13 像素。
     *
     * <p>**跟着 hint 的行数走**：hint 一行时是 44（与原布局逐像素相同），两行时是 55，三行 66。
     * 以前这里是写死的 44，hint 被截断就是因为"只肯给它一行"——宽度不够时只能砍字。
     */
    private int listTop() {
        return progressY() + 13;
    }

    /** 进度 / 排队行：紧接在 hint 最后一行下面（hint 一行时正好是 31，与旧布局一致）。 */
    private int progressY() {
        int lines = Math.max(1, hintLines().size());
        return HINT_TOP + lines * LINE_H;
    }

    /**
     * 列表下沿：状态行在 {@code height-38}（占 9 像素）、按钮在 {@code height-26}，所以列表必须停在
     * {@code height-46} 之前；状态行折成多行时**整体向上长**，列表再让出对应的行高。
     *
     * <p>以前列表一直画到 {@code height-34}、状态行画在 {@code height-12}——正好压在底部两个按钮上，
     * 提示文字和按钮字叠在一起，谁也看不清（实测 H6 时就卡在这：点了不知道有没有生效）。
     */
    private int listBottom() {
        int lines = Math.max(1, statusLines().size());
        return height - 46 - (lines - 1) * LINE_H;
    }

    private TextWrap.Measure measure() {
        return new TextWrap.Measure() {
            @Override
            public int of(String text) {
                return fontRenderer == null ? text.length() * 6 : fontRenderer.getStringWidth(text);
            }
        };
    }

    /** 顶部提示：按当前宽度折行，宽度或文案变了就重算。 */
    private List<String> hintLines() {
        String text = I18n.format("gui.explainstone.upload.hint");
        String key = width + "|" + text;
        if (!key.equals(hintKey)) {
            hintKey = key;
            hintLines = TextWrap.wrap(text, width - 2 * PAD, measure());
        }
        return hintLines;
    }

    /** 底部状态行：同上。状态是随时变的，所以键里既有文案也有宽度。 */
    private List<String> statusLines() {
        String text = status != null ? status : I18n.format("gui.explainstone.upload.idle");
        String key = width + "|" + text;
        if (!key.equals(statusKey)) {
            statusKey = key;
            statusLines = TextWrap.wrap(text, width - 2 * PAD, measure());
        }
        return statusLines;
    }

    private int visibleRows() {
        return Math.max(1, (listBottom() - listTop()) / ROW_H);
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        if (!fits()) {
            return;
        }
        // 上一次传完（不论成败）就把名字记进"失败过"，下次再传显示「重传中」
        String uploading = Uploader.currentName();
        if (wasBusy && uploading == null && lastUploading != null) {
            failed.add(lastUploading);
        }
        wasBusy = uploading != null;
        lastUploading = uploading;

        long now = mc.world == null ? 0L : mc.world.getTotalWorldTime();
        if (now >= nextRefresh) {
            nextRefresh = now + REFRESH_TICKS;
            reload();
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws java.io.IOException {
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (!fits() || mouseButton != 0 || mouseY < listTop() || mouseY > listBottom()) {
            return;
        }
        int index = scroll + (mouseY - listTop()) / ROW_H;
        if (index < 0 || index >= rows.size()) {
            return;
        }
        LocalTrackStatus.Row row = rows.get(index);
        if (!row.actionable()) {
            explain(row);
            return;
        }
        // 目录还没到：不知道服务端有没有这一首，放行就可能把「已上传」再传一遍
        if (!ClientCatalog.isKnown()) {
            setStatus(I18n.format("gui.explainstone.upload.catalog_pending"));
            return;
        }
        // 目录已知但这一首已经在里面（行是 10 tick 前建的）：同样不发包
        if (ClientCatalog.contains(row.name)) {
            setStatus(I18n.format("gui.explainstone.upload.already", row.name));
            reload();
            return;
        }
        File dir = ClientSetup.musicDir;
        File file = dir == null ? null : new File(dir, row.name);
        Uploader.start(file, row.name);
        failed.remove(row.name);
        setStatus(I18n.format("msg.explainstone.upload.started", row.name));
    }

    /** 点了不能传的行：只说一句原因，不发包、不改任何状态。 */
    private void explain(LocalTrackStatus.Row row) {
        switch (row.state) {
            case UPLOADED:
                setStatus(I18n.format("gui.explainstone.upload.already", row.name));
                break;
            case UPLOADING:
            case RETRYING:
                setStatus(I18n.format("gui.explainstone.upload.in_progress", row.name));
                break;
            case BLOCKED:
                setStatus(I18n.format("gui.explainstone.upload.blocked." + row.reason, row.name));
                break;
            default:
                break;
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
            mc.displayGuiScreen(parent);
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    private void setStatus(String text) {
        status = text;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        if (!fits()) {
            // 只留一句提示：这个尺寸下再多画一行都会压到别的东西上
            drawCenteredString(fontRenderer, I18n.format("gui.explainstone.window_too_small"),
                width / 2, height / 2 - 4, 0xD0D0D0);
            return;
        }
        drawCenteredString(fontRenderer, I18n.format("gui.explainstone.upload.title"), width / 2, 8, 0xFFFFFF);
        // 提示文字按宽度折行，**不再截断**：窄窗口下以前后半句直接消失（"已上传的行不重传"那半段），
        // 玩家既看不到也没有别的途径知道。左边距与宽度都留 PAD，和状态行同一套口径
        List<String> hint = hintLines();
        for (int i = 0; i < hint.size(); i++) {
            fontRenderer.drawString(hint.get(i), PAD, HINT_TOP + i * LINE_H, 0x909090);
        }

        super.drawScreen(mouseX, mouseY, partialTicks);

        drawRect(PAD - 1, listTop() - 1, width - PAD + 1, listBottom() + 1, 0x66000000);
        // 目录没到：五行一个都判不出来（每行都只能算"不知道"），干脆一条都不画——
        // 画成「可上传」再拒绝，比不画更像坏了。等服务端答复（通常一两秒）自然就出来
        if (!ClientCatalog.isKnown()) {
            drawWrapped(I18n.format("gui.explainstone.upload.catalog_pending"),
                PAD + 3, listTop() + 3, 0xFF5555);
        } else if (rows.isEmpty()) {
            drawWrapped(I18n.format("gui.explainstone.upload.empty"), PAD + 3, listTop() + 3, 0xA0A0A0);
        } else {
            drawRows();
        }

        // 顶部进度 / 底部状态行
        int progressY = progressY();
        if (Uploader.isBusy()) {
            int percent = Uploader.progressPercent();
            String line = percent >= 0
                ? I18n.format("gui.explainstone.upload.progress", Uploader.currentName(), String.valueOf(percent))
                : I18n.format("gui.explainstone.upload.progress_unknown", Uploader.currentName());
            fontRenderer.drawString(TextWrap.ellipsize(line, width - 2 * PAD, measure()),
                PAD, progressY, 0xFFFF55);
        } else if (Uploader.pendingName() != null) {
            fontRenderer.drawString(TextWrap.ellipsize(
                    I18n.format("gui.explainstone.upload.queued_line", Uploader.pendingName()), width - 2 * PAD, measure()),
                PAD, progressY, 0xFFAA00);
        }
        // 状态行单独占一块，位置在列表与底部按钮之间（不与按钮重叠）；折行时向上长，最后一行仍在 height-38
        List<String> lines = statusLines();
        int baseline = height - 38;
        for (int i = 0; i < lines.size(); i++) {
            int y = baseline - (lines.size() - 1 - i) * LINE_H;
            fontRenderer.drawString(lines.get(i), PAD, y, 0xD0D0D0);
        }
    }

    /** 列表里的整段提示（目录未到 / 空目录）：按列表宽度折行，不截断。 */
    private void drawWrapped(String text, int x, int y, int color) {
        List<String> lines = TextWrap.wrap(text, width - 2 * PAD - 3, measure());
        for (int i = 0; i < lines.size(); i++) {
            fontRenderer.drawString(lines.get(i), x, y + i * LINE_H, color);
        }
    }

    /** 画列表里的行（目录已知时才调）。 */
    private void drawRows() {
        int visible = visibleRows();
        for (int i = 0; i < visible; i++) {
            int index = scroll + i;
            if (index >= rows.size()) {
                break;
            }
            LocalTrackStatus.Row row = rows.get(index);
            int y = listTop() + i * ROW_H;
            fontRenderer.drawString(stateText(row), PAD + 2, y + 2, stateColor(row.state));
            String size = mib(row.size);
            // 3.0.2：标出 Opus——2.1.2 及更早的客户端看不到这类曲目，上传者有权知道
            if (codecs.get(row.name) == Codec.OPUS) {
                size = size + " · Opus";
            }
            int sizeW = fontRenderer.getStringWidth(size);
            int sizeX = width - PAD - sizeW - 3;
            // 名字放不下就省略号收尾（行高固定 12，折行会把下面一行顶掉），至少不让它盖住右边大小
            int nameX = PAD + 56;
            if (sizeX - nameX > 8) {
                fontRenderer.drawString(TextWrap.ellipsize(row.name, sizeX - nameX - 3, measure()),
                    nameX, y + 2, 0xE0E0E0);
            }
            fontRenderer.drawString(size, sizeX, y + 2, 0x808080);
        }
    }

    private String stateText(LocalTrackStatus.Row row) {
        switch (row.state) {
            case UPLOADED:
                return I18n.format("gui.explainstone.upload.state.uploaded");
            case UPLOADING:
                return I18n.format("gui.explainstone.upload.state.uploading");
            case RETRYING:
                return I18n.format("gui.explainstone.upload.state.retrying");
            case BLOCKED:
                return I18n.format("gui.explainstone.upload.state.blocked");
            default:
                return I18n.format("gui.explainstone.upload.state.ready");
        }
    }

    private int stateColor(LocalTrackStatus.State state) {
        switch (state) {
            case UPLOADED:
                return 0x55FF55;
            case UPLOADING:
            case RETRYING:
                return 0xFFFF55;
            case BLOCKED:
                return 0xFF5555;
            default:
                return 0xFFFFFF;
        }
    }

    private static String mib(long bytes) {
        if (bytes < 1024L * 1024L) {
            return (bytes / 1024L) + " KiB";
        }
        return (bytes / (1024L * 1024L)) + " MiB";
    }
}
