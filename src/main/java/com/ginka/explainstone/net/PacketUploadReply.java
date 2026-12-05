package com.ginka.explainstone.net;

import com.ginka.explainstone.client.Uploader;

import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端 → 客户端：对上传的**唯一一句回话**（id 14，b3）。
 *
 * <p>为什么要有这个方向：{@code UploadQuery} 之后客户端的每一个动作都取决于服务端的裁决
 * （收 / 已有 / 名字被占 / 超配额）。用聊天栏回话做不到"让客户端停止等待并把状态清干净"，
 * 用包才是一问一答。9/10/11 三个号按规划全是 C→S，所以另开 14。
 *
 * <p>{@link #code} 是机器判定的部分，{@link #text()} 与 {@link #a()}/{@link #b()} 只是给
 * 提示语填参数的自由文本与数字——**判定逻辑不许读 text**，否则两个端会被一句文案绑死。
 */
public class PacketUploadReply implements IMessage {

    /** 可以开始传片了。 */
    public static final byte ACCEPT = 0;
    /** 收尾成功，列表里已经有这条。 */
    public static final byte DONE = 1;
    /** 服务端已经有同样内容、同样名字：不重复收。 */
    public static final byte DUPLICATE = 2;
    /** 服务端已有同样内容、但名字是 text：**不自动改名**（改名会让别人引用它的方块变缺失）。 */
    public static final byte DUPLICATE_OTHER_NAME = 3;
    /** 名字已被另一份内容占用（text = 那个条目的 id 前 8 位）。 */
    public static final byte NAME_TAKEN = 4;
    /** 单文件超过上限（a = 上限字节）。 */
    public static final byte TOO_LARGE = 5;
    /** 空文件。 */
    public static final byte EMPTY = 6;
    /** 个人总量超配额（a = 已用 + 本次，b = 上限）。 */
    public static final byte QUOTA_BYTES = 7;
    /** 个人曲目数到顶（a = 已有数量，b = 上限）。 */
    public static final byte QUOTA_TRACKS = 8;
    /** 名字不合法（含路径分隔符、不是 .ogg）。 */
    public static final byte BAD_NAME = 9;
    /** 收齐了但摘要对不上（内容被改过 / 传输错位）。 */
    public static final byte HASH_MISMATCH = 10;
    /** 客户端说收尾，但服务端收到的字节数不够（a = 已收，b = 应有）。 */
    public static final byte SHORT = 11;
    /** 没有这个会话（超时、被新上传顶掉、服务端没收到 Query）。 */
    public static final byte NO_SESSION = 12;
    /** 服务端写盘失败。 */
    public static final byte IO_ERROR = 13;
    /** 其它中止（text = 原因，只进日志与提示）。 */
    public static final byte ABORTED = 14;
    /**
     * 名字像 `.ogg`、内容不像：收齐后看头 4 字节不是 `OggS`。
     *
     * <p>为什么要这一道：服务端不解码音频（专用服不一定有 JOrbis），但**头 4 字节是免费的**。
     * 少了它，把一个 `.mp3` 改成 `.ogg` 就能进列表，之后每个客户端都在解码时失败——
     * 而失败发生在别人机器上，且永远自愈不了（文件名与 sha1 都是"对的"）。
     */
    public static final byte NOT_OGG = 15;
    /**
     * 这份内容在**删除账本**里，客户端还没确认（text = 服务端记的名字）。
     *
     * <p>不是拒绝：客户端问过玩家之后，带着 {@code confirmed} 重发同一条 Query 就会被受理
     * （那时服务端会把它当作"重新登记"，抹掉账本那一条并记一条 {@code reregistered}）。
     *
     * <p>**老客户端**收到这个码会落到 {@code default} 分支，读成 {@code ABORTED} 并显示
     * "服务端中止了上传：&lt;名字&gt;"——语义偏了，但不会崩、也不会悄悄复活。
     */
    public static final byte NEED_CONFIRM = 16;

    private byte code;
    private String text = "";
    private long a;
    private long b;
    /**
     * 关联标识：**原样搬回**{@link PacketUploadQuery#token()}（询问阶段）或这次会话的标识（收片之后）。
     *
     * <p><b>0 的含义</b>：不认这个字段的对端。老服务端回的包没有它 → 0，客户端退回旧行为
     * （只认当前任务）；老客户端读到 0 也无所谓，它根本不读这个字段。
     *
     * <p>为什么要一路带到**收片之后**：会话是按玩家开的、超时 30 秒，而客户端自己 10 秒就判超时
     * 并接上下一首——`DONE` / `SHORT` / `NAME_TAKEN` 这类迟到的回话必须能分清"说的是哪一次上传"。
     */
    private int token;

    public PacketUploadReply() {
    }

    public PacketUploadReply(byte code) {
        this.code = code;
    }

    public PacketUploadReply(byte code, String text) {
        this.code = code;
        this.text = text == null ? "" : text;
    }

    public PacketUploadReply(byte code, long a, long b) {
        this.code = code;
        this.a = a;
        this.b = b;
    }

    public PacketUploadReply(byte code, String text, long a, long b) {
        this.code = code;
        this.text = text == null ? "" : text;
        this.a = a;
        this.b = b;
    }

    public byte code() {
        return code;
    }

    public String text() {
        return text;
    }

    public long a() {
        return a;
    }

    public long b() {
        return b;
    }

    /** 关联标识（见字段注释）；0 = 服务端不认这个字段（4.2.10 及更早）。 */
    public int token() {
        return token;
    }

    /**
     * 发送前由服务端填上，把这个回执绑到某一次上传上。
     *
     * <p>留在 setter 而不是构造函数里：22 个回执各有自己的构造参数，把 token 塞进每个构造函数
     * 只会让"这句回话属于谁"更难一眼看出（调用点就在 {@code UploadStore.send} 一处）。
     */
    public PacketUploadReply token(int token) {
        this.token = token;
        return this;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        code = buffer.readByte();
        text = ByteBufUtils.readUTF8String(buffer);
        a = buffer.readLong();
        b = buffer.readLong();
        // 追加字段：**读不满 4 字节就当 0**（4.2.10 及更早的服务端只写到这里）
        token = buffer.isReadable(4) ? buffer.readInt() : 0;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeByte(code);
        ByteBufUtils.writeUTF8String(buffer, text);
        buffer.writeLong(a);
        buffer.writeLong(b);
        buffer.writeInt(token);
    }

    public static class Handler implements IMessageHandler<PacketUploadReply, IMessage> {

        @Override
        public IMessage onMessage(final PacketUploadReply message, MessageContext context) {
            // 上传任务的状态只在客户端线程改（与 FileFetcher 同一套约定）
            Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    Uploader.onReply(message);
                }
            });
            return null;
        }
    }
}
