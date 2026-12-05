package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraftforge.fml.common.network.ByteBufUtils;

import org.junit.Test;

/**
 * 上传询问 / 回执的**关联标识**（4.2.11）：新端之间要对上号，新端与老端之间不能读崩。
 *
 * <p>这里只测"字节层面还认不认得出"，不测客户端那个丢弃判断（那在 {@code Uploader.onReply}，
 * 要 Minecraft 线程）。三条老格式用例是这版真正有风险的地方：**尾字段读不满必须退回 0**，
 * 而不是抛异常把整包解析废掉。
 */
public class UploadPacketTokenTest {

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private static TrackId id() {
        TrackId parsed = TrackId.parseOrNull(SHA1);
        assertTrue("测试用的 sha1 必须能解析", parsed != null);
        return parsed;
    }

    // ------------------------------------------------------------------ 询问

    @Test
    public void queryCarriesTokenAndConfirmed() {
        PacketUploadQuery out = new PacketUploadQuery(id(), "歌.ogg", 1234L, true, 7);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            PacketUploadQuery in = new PacketUploadQuery();
            in.fromBytes(buffer);
            assertEquals(7, in.token());
            assertTrue(in.confirmed());
            assertEquals("歌.ogg", in.trackName());
            assertEquals(1234L, in.totalBytes());
            assertEquals(SHA1, in.rawId());
        } finally {
            buffer.release();
        }
    }

    /** 4.2.10 及更早的客户端：`id / name / totalBytes / confirmed`，包尾没有 int。 */
    @Test
    public void queryFromOldClientReadsAsNoToken() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            ByteBufUtils.writeUTF8String(buffer, SHA1);
            ByteBufUtils.writeUTF8String(buffer, "old.ogg");
            buffer.writeLong(999L);
            buffer.writeBoolean(true);

            PacketUploadQuery in = new PacketUploadQuery();
            in.fromBytes(buffer);
            assertEquals("老客户端没有关联标识", 0, in.token());
            assertTrue("confirmed 之后就没东西了，token 不能影响它", in.confirmed());
            assertEquals(999L, in.totalBytes());
        } finally {
            buffer.release();
        }
    }

    /** 连 `confirmed` 都没有的更老客户端（4.2.1 及更早）：两个追加字段都退回默认。 */
    @Test
    public void queryFromOldestClientReadsAsNoTokenAndNotConfirmed() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            ByteBufUtils.writeUTF8String(buffer, SHA1);
            ByteBufUtils.writeUTF8String(buffer, "older.ogg");
            buffer.writeLong(512L);

            PacketUploadQuery in = new PacketUploadQuery();
            in.fromBytes(buffer);
            assertEquals(0, in.token());
            assertFalse(in.confirmed());
        } finally {
            buffer.release();
        }
    }

    // ------------------------------------------------------------------ 回执

    @Test
    public void replyCarriesToken() {
        PacketUploadReply out = new PacketUploadReply(PacketUploadReply.DONE, "歌.ogg", 2048L, 0L)
            .token(31);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            PacketUploadReply in = new PacketUploadReply();
            in.fromBytes(buffer);
            assertEquals(31, in.token());
            assertEquals(PacketUploadReply.DONE, in.code());
            assertEquals("歌.ogg", in.text());
            assertEquals(2048L, in.a());
        } finally {
            buffer.release();
        }
    }

    /** 4.2.10 及更早的服务端：`code / text / a / b`，包尾没有 int。 */
    @Test
    public void replyFromOldServerReadsAsNoToken() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            buffer.writeByte(PacketUploadReply.NO_SESSION);
            ByteBufUtils.writeUTF8String(buffer, "x.ogg");
            buffer.writeLong(1L);
            buffer.writeLong(2L);

            PacketUploadReply in = new PacketUploadReply();
            in.fromBytes(buffer);
            assertEquals("老服务端不回关联标识", 0, in.token());
            assertEquals(PacketUploadReply.NO_SESSION, in.code());
            assertEquals(2L, in.b());
        } finally {
            buffer.release();
        }
    }

    /**
     * 新询问发到老服务端：老服务端读完 `totalBytes` 与 `confirmed` 就结束，包尾多 4 字节不影响它。
     *
     * <p>这条用"按老代码的顺序读一遍，然后断言读完后还剩 4 字节"来表达——正是老服务端的行为。
     */
    @Test
    public void newQueryLeavesExtraTokenForOldServer() {
        PacketUploadQuery out = new PacketUploadQuery(id(), "n.ogg", 8L, false, 42);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            // 老服务端的 fromBytes：三个字段 + 一个 boolean
            ByteBufUtils.readUTF8String(buffer);
            ByteBufUtils.readUTF8String(buffer);
            buffer.readLong();
            buffer.readBoolean();
            assertEquals("老服务端读完之后正好剩那 4 个字节", 4, buffer.readableBytes());
            assertEquals(42, buffer.readInt());
        } finally {
            buffer.release();
        }
    }
}
