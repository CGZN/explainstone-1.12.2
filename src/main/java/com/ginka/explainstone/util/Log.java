package com.ginka.explainstone.util;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 本模组唯一的日志出口。
 *
 * <p>为什么不再用 {@code System.err.println}：往 stderr 里写等于**绕过日志框架**——没有级别、
 * 不受 log4j2 配置与日志轮转管理、行首没有线程与时间戳，服主既没法按级别过滤（排查时被几百行
 * 常态输出埋掉），也没法把 info 关掉只留 warn/error。现在统一走 log4j2，控制台/文件/级别全由
 * 使用者配置决定。
 *
 * <p><b>级别怎么选</b>（改动日志时按这个口径，别按"看起来像不像错误"猜）：
 * <ul>
 *   <li>{@link #error} —— **我们要的东西没做成，且不修就不会自己好**：读写盘失败、建目录失败、
 *       索引损坏、复制/改名失败。玩家侧通常伴随一次功能不可用；</li>
 *   <li>{@link #warn} —— **拒绝了谁的请求，或某条路走不通但会自动重试/降级**：距离/权限/配额/
 *       名字/内容校验不通过、协议版本不一致、下载退回重试、缓存校验失败重下；</li>
 *   <li>{@link #info} —— **状态变更，一局游戏里发生次数有限**：加载完列表、登记/删除曲目、
 *       上传完成、取回完成、握手、播放开始；</li>
 *   <li>{@link #debug} —— **高频或纯诊断**：每 5 秒一次的对账、每首歌一次建源、逐包的动作流水、
 *       扫描入队。默认不开，排查时开 {@code -Dforge.logging.console.level=debug} 就能看全。</li>
 * </ul>
 *
 * <p><b>级别开到哪、写进哪个文件</b>：Forge 1.12.2 的 `log4j2.xml` 里 Root 是 `all`，但每个 appender
 * 各自带阈值——控制台与 `logs/latest.log` 默认 info，`logs/debug.log` 默认 trace。所以 debug 级
 * **默认只进 `debug.log`**；要让 `latest.log` 也带上，启动参数加 `-Dforge.logging.file.level=debug`
 * （只看控制台则用 `-Dforge.logging.console.level=debug`）。
 *
 * <p><b>编码没有变化</b>：Forge 的 `log4j2.xml` 没给 PatternLayout 指定 charset，log4j2 就用平台默认
 * （中文 Windows = GBK），与改造前 `System.err` 一致。所以"字段名用 ASCII"那条纪律继续有效，
 * 不要因为"换了日志框架"就以为可以拿中文当字段名。
 *
 * <p><b>字段名保持 ASCII</b>（{@code name=} / {@code id=} / {@code pos=}）：控制台与
 * {@code latest.log} 的编码随平台走（中文 Windows = GBK），中文只写给人看，不要写进可 grep 的字段名。
 *
 * <p>logger 名固定为 {@code Explainstone}：日志行首的 {@code [Explainstone]} 就是它，
 * 与改造前 {@code System.err} 时代的行首标识一致，老的排查习惯与 grep 命令都不用改。
 */
public final class Log {

    private static final Logger LOGGER = LogManager.getLogger("Explainstone");

    private Log() {
    }

    /** 纯诊断与高频流水；默认不输出。 */
    public static void debug(String message) {
        LOGGER.debug(message);
    }

    /** 状态变更；一局游戏里次数有限。 */
    public static void info(String message) {
        LOGGER.info(message);
    }

    /** 拒绝了谁、或某条路走不通但会自动重试/降级。 */
    public static void warn(String message) {
        LOGGER.warn(message);
    }

    /** 同上，但带上异常（降级路径也要能看出是哪一行抛的）。 */
    public static void warn(String message, Throwable error) {
        LOGGER.warn(message, error);
    }

    /** 读写盘/建目录/解析失败：不修就不会自己好。 */
    public static void error(String message) {
        LOGGER.error(message);
    }

    /** 同上，但带上异常（log4j2 会把堆栈打出来；只拼 {@code e.toString()} 会丢掉调用链）。 */
    public static void error(String message, Throwable error) {
        LOGGER.error(message, error);
    }
}
