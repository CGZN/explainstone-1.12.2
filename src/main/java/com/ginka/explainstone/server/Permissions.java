package com.ginka.explainstone.server;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 服务端的权限判定（R6 批 3 只做骨架）。
 *
 * <p>R6 里它只有一处用途：把"谁是 OP"填进 {@code ServerHello}。**目前没有任何操作靠它拦**
 * ——播放/音量/提交对所有 8 格内的玩家开放（PLAN §4.8）。等到 U14 的默认列表读写与 U9 的
 * 控制台方块落地，第一道判定就从这里开始，别在各处写 {@code canUseCommand} 的副本。
 *
 * <p>口径与命令层一致：{@code canUseCommand(2, …)} 为真即 OP。等级取的是"能满足的最高值"，
 * 不是"恰好等于"——服务器可以用 {@code op-permission-level} 把默认值改成 3 或 4。
 */
public final class Permissions {

    /** PLAN 与命令层用的 OP 门槛：等级 2。 */
    public static final int OP_LEVEL = 2;
    /** 命令名只用来走 {@code canUseCommand} 的分支；没有对应命令也能正确判等级。 */
    private static final String COMMAND_NAME = "explainstone";

    private Permissions() {
    }

    /** 0–4；非 OP 得 0。 */
    public static int level(EntityPlayerMP player) {
        if (player == null) {
            return 0;
        }
        for (int level = 4; level >= 1; level--) {
            if (player.canUseCommand(level, COMMAND_NAME)) {
                return level;
            }
        }
        return 0;
    }

    /** 能不能改"全局的东西"（默认列表、全服会话）。U14 之前没人调它。 */
    public static boolean isOp(EntityPlayerMP player) {
        return level(player) >= OP_LEVEL;
    }
}
