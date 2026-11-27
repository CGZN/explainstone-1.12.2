package com.ginka.explainstone.logic;

import java.util.Locale;

/**
 * 音频文件名的校验与归一化。
 *
 * <p><b>为什么单独成一个类</b>：这是唯一一处"外部输入直接参与拼路径"的地方，写错就是路径穿越；
 * 同时它又是纯函数，可以脱离 Minecraft 单测（见 {@code src/test}）。
 *
 * <p><b>为什么不再用 ASCII 白名单</b>：0.7.0 只放行 {@code a-z A-Z 0-9 space . _ - ( ) [ ] ' + , &}，
 * 于是中文、日文、带重音的曲名会被 {@code sanitize} 静默返回 null——玩家勾了这首，服务端把它
 * 丢掉，表现为"勾了不播、也不报错"。这里改成黑名单：只挡真正危险的东西。
 *
 * <p>被挡的三类，各自对应一种真实风险：
 * <ul>
 *   <li>路径分隔符与 {@code ..}：逃出 {@code config/explainstone/music/}</li>
 *   <li>冒号：Windows 下 {@code a:b.ogg} 会被解释成 NTFS 备用数据流</li>
 *   <li>控制字符：曲目名以 {@code \n} 分隔打包上传，控制字符会破坏协议</li>
 * </ul>
 * 另外 Windows 文件名本身不允许的 {@code * ? " < > |} 也一并挡掉，免得"能存进去却建不出文件"。
 */
public final class TrackNames {

    /** 文件名长度上限，同时兜住 NBT 与网络包。 */
    public static final int MAX_LENGTH = 128;

    private static final String FORBIDDEN = "/\\:*?\"<>|";
    private static final String OGG = ".ogg";

    private TrackNames() {
    }

    /**
     * 校验并归一化：只允许单层文件名，必须 {@code .ogg} 结尾。
     *
     * @return 合法的文件名（已 trim）；不合法返回 null，调用方按"不存在"处理
     */
    public static String sanitize(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_LENGTH) {
            return null;
        }
        // 只允许单层文件名：分隔符与 .. 一律拒绝，避免被拼成目录外的路径
        if (trimmed.contains("..")) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || FORBIDDEN.indexOf(c) >= 0) {
                return null;
            }
        }
        if (!trimmed.toLowerCase(Locale.ROOT).endsWith(OGG)) {
            return null;
        }
        return trimmed;
    }
}
