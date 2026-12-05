package com.ginka.explainstone.client;

import com.ginka.explainstone.net.PacketServerHello;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.util.Log;

import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 客户端手上的"我在这个服里算什么"。
 *
 * <p>只有四样：协议版本、权限等级、会话 id、服务端能力位。**不参与任何权限判断**——界面据此决定
 * "管理员区画不画"，真正的拦截在服务端。把这个类当成一块缓存，别让它长出业务逻辑，
 * 否则迟早有人拿它当"客户端认为自己是 OP 就可以"。
 *
 * <p>生命周期跟着连接走：{@link #reset()} 在离开世界时调用（见 {@code ClientSetup} 的 tick），
 * 不清掉的话换服之后会带着上一个服的身份——单人存档里自己是 OP，进了别人的服还显示是 OP。
 */
@SideOnly(Side.CLIENT)
public final class ClientSession {

    private static int protocolVersion;
    private static int opLevel;
    private static int sessionId = Protocol.SESSION_NONE;
    /** 服务端声明的能力位（老服务端 → 0）。 */
    private static int features;
    /** 收到过 ServerHello 没有。没收到时界面按"什么都不知道"处理（不画管理员区）。 */
    private static boolean known;

    private ClientSession() {
    }

    public static void accept(PacketServerHello message) {
        protocolVersion = message.getProtocolVersion();
        opLevel = message.getOpLevel();
        sessionId = message.getSessionId();
        features = message.getFeatures();
        known = true;
        Log.info("服务端握手 protocol=" + protocolVersion
            + " op=" + opLevel + " session="
            + (Protocol.isSessionGlobal(sessionId) ? "GLOBAL" : String.valueOf(sessionId))
            + " features=" + features);
        // 握手说会这个包，才去要删除账本：老服务端不认识 id 28，发过去 FML 会直接断线
        if (message.hasFeature(Protocol.FEATURE_DELETED_LIST)) {
            DeletedMirror.request(true);
        }
    }

    public static void reset() {
        known = false;
        protocolVersion = 0;
        opLevel = 0;
        sessionId = Protocol.SESSION_NONE;
        features = 0;
    }

    /** 收到过握手包没有。 */
    public static boolean isKnown() {
        return known;
    }

    public static int protocolVersion() {
        return protocolVersion;
    }

    public static int opLevel() {
        return opLevel;
    }

    public static int sessionId() {
        return sessionId;
    }

    /** 服务端说这个玩家是管理员。**不是**"这个玩家能改"，只是"界面该画管理员区"。 */
    public static boolean isOp() {
        return known && opLevel >= 2;
    }

    /** 当前是不是全服会话（目前恒为 false，U14 之后才可能为 true）。 */
    public static boolean isGlobalSession() {
        return known && Protocol.isSessionGlobal(sessionId);
    }

    /**
     * 服务端能不能收/发删除账本那两条包（id 27/28）。
     *
     * <p>老服务端不认识 id 28，发了等于自断连接；所以这里为 false 时客户端**一个包都不发**，
     * 只是没有"删过"提示（服务端仍会在收片前自己拦）。
     */
    public static boolean supportsDeletedList() {
        return known && (features & Protocol.FEATURE_DELETED_LIST) != 0;
    }
}
