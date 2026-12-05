package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * {@link PacketServerHello} 的**追加字段**：能力位。
 *
 * <p>为什么要单独钉住：这一段决定客户端敢不敢发 id 28。老服务端的包里没有这 4 个字节，
 * 读成 0 才算"它还不会"；读错成"会"的话，客户端会发一个对面没注册的判别器，
 * 而 FML 对那种包的处理是 `rejectHandshake`——玩家看到的是直接掉线。
 */
public class PacketServerHelloTest {

    /** 新服务端 ↔ 新客户端：四项都原样过去。 */
    @Test
    public void roundTripKeepsFeatures() {
        PacketServerHello out = new PacketServerHello(Protocol.PROTOCOL_VERSION, 3,
            Protocol.SESSION_NONE);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            PacketServerHello in = new PacketServerHello();
            in.fromBytes(buffer);
            assertEquals(Protocol.PROTOCOL_VERSION, in.getProtocolVersion());
            assertEquals(3, in.getOpLevel());
            assertEquals(Protocol.SESSION_NONE, in.getSessionId());
            assertEquals(Protocol.SERVER_FEATURES, in.getFeatures());
            assertTrue(in.hasFeature(Protocol.FEATURE_DELETED_LIST));
        } finally {
            buffer.release();
        }
    }

    /** 老服务端只有三个 int：读出来必须是"什么都不支持"，客户端才会闭嘴。 */
    @Test
    public void oldServerPacketMeansNoFeatures() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            buffer.writeInt(Protocol.PROTOCOL_VERSION);
            buffer.writeInt(2);
            buffer.writeInt(Protocol.SESSION_NONE);
            PacketServerHello in = new PacketServerHello();
            in.fromBytes(buffer);
            assertEquals(0, in.getFeatures());
            assertFalse(in.hasFeature(Protocol.FEATURE_DELETED_LIST));
        } finally {
            buffer.release();
        }
    }

    /** 只认自己会的那一位：服务端将来多报一位，旧客户端不该跟着乱认。 */
    @Test
    public void unknownFeatureBitsAreNotReported() {
        // 服务端只报了一位我们不认识的（bit 1）：不该因此认为"删除账本可用"
        PacketServerHello hello = new PacketServerHello(Protocol.PROTOCOL_VERSION, 0,
            Protocol.SESSION_NONE, 2);
        assertFalse(hello.hasFeature(Protocol.FEATURE_DELETED_LIST));
        assertFalse(hello.hasFeature(4));
    }
}
