package com.ginka.explainstone.logic;

import java.util.Set;

/**
 * **自动上传的入选判定**（0.10.12，纯逻辑、可单测）。
 *
 * <p>客户端投放口（`config/explainstone/music/`）出现新文件时，是否要自动传给服务端？判据只有四条，
 * 与 `/es upload` 手工上传时那道校验**同一套规则**（别让自动通道比手动通道宽松）：
 * <ol>
 *   <li>名字能过 {@link TrackNames#sanitize}（单层文件名、`.ogg` 结尾、不超过 128 字）；</li>
 *   <li>大小在 `(0, maxBytes]`（0 字节是"正在拷贝"，传上去只会被拒）；</li>
 *   <li>服务端音频文件目录里**还没有这个名字**——已经有就不必传，传了也会被 `DUPLICATE`/`NAME_TAKEN` 拒。</li>
 * </ol>
 *
 * <p>判定里**不含**"内容哈希是否在删除账本里"：那一步要读文件算 sha1，只能在后台线程做，
 * 由 {@code client.AutoUploader} 接手。
 */
public final class AutoUploadFilter {

    private AutoUploadFilter() {
    }

    /**
     * @param name        文件名（不带路径）
     * @param size        字节数
     * @param maxBytes    服务端单文件上限
     * @param serverNames 服务端目录里现有的名字（{@code null} 表示"还不知道"，此时一律不放行）
     * @return 要不要为它发起一次上传
     */
    public static boolean shouldConsider(String name, long size, long maxBytes,
                                         Set<String> serverNames) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        // 列表还没到就什么都别传：不知道服务端有什么，等于盲目重传
        if (serverNames == null) {
            return false;
        }
        if (serverNames.contains(name)) {
            return false;
        }
        if (size <= 0L || size > maxBytes) {
            return false;
        }
        return TrackNames.sanitize(name) != null;
    }
}
