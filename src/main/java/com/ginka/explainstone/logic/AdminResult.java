package com.ginka.explainstone.logic;

/**
 * 管理动作的结局分类。只用于**分流与审计**，不携带文案：同一个结果在不同动作下要说的话不一样。
 *
 * <p>为什么单独一个枚举而不是 {@code boolean}：拒绝有四种完全不同的原因——没权限、要再确认一次、
 * 参数不对、没有可做的事。日志里全是 {@code ok=false} 的话，事后根本分不清"有人在试管理员命令"
 * 和"管理员把已经空的投放口又清了一次"。
 */
public enum AdminResult {
    /** 做成了。 */
    OK,
    /** 等级不够。 */
    DENIED,
    /** 需要二次确认，已签发短码。 */
    NEED_CONFIRM,
    /** 参数不对或短码不对。 */
    BAD_ARG,
    /** 合法但无事可做（例如清空一个本来就空的投放口）。 */
    NOTHING_TO_DO,
    /** 执行时出错（读写盘失败）。 */
    FAILED,
    /** 动作名认不出来。 */
    UNKNOWN_ACTION;

    /** 这个结果是不是"没做成"；审计据此选日志级别。 */
    public boolean isFailure() {
        return this != OK && this != NEED_CONFIRM && this != NOTHING_TO_DO;
    }
}
