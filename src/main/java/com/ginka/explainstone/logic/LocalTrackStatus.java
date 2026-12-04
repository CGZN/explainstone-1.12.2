package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 「本机这一首能不能传、传到哪一步了」——纯逻辑，不碰渲染，**也不碰磁盘**。
 *
 * <p>输入是 {@link LocalFile} 快照（由 {@code LocalMusicIndex} 在后台扫好），所以这里只做判断：
 * 不 {@code isFile()}、不 {@code length()}。上传界面每 0.5 秒重建一次，这条路径上不该有任何系统调用。
 *
 * <p>五态就是界面上那五个词：
 * <ul>
 *   <li>{@link State#UPLOADED} 已上传：**服务端目录里已经有这个名字**（服务端权威，不猜内容）；</li>
 *   <li>{@link State#UPLOADING} 上传中：正在传的就是这一首；</li>
 *   <li>{@link State#RETRYING} 重传中：这一首此前失败过，现在又在传；</li>
 *   <li>{@link State#BLOCKED} 不可上传：名字不合规 / 空文件 / 超 32 MiB（服务端必然拒收）；</li>
 *   <li>{@link State#READY} 可上传：其余情况——点一下就开始传。</li>
 * </ul>
 *
 * <p>为什么"已上传"只看名字：服务端的目录是按名字索引的，同名不同内容在服务端是被
 * {@code NAME_TAKEN} 拒掉的另一回事。界面在这里只需要回答"还要不要我传"，多算一层内容哈希
 * 只会让这一页变慢、并且和"服务端权威"的原则打架。
 */
public final class LocalTrackStatus {

    /** 与两端共用的同一个上限（{@link TransferLimits#MAX_TRACK_BYTES}），不再各写一份。 */
    public static final long MAX_BYTES = TransferLimits.MAX_TRACK_BYTES;

    public enum State {
        UPLOADED,
        UPLOADING,
        RETRYING,
        BLOCKED,
        READY
    }

    /** 一行：名字、字节数、状态、状态原因（BLOCKED 时是 {@code not_ogg}/{@code bad_name}/{@code empty}/{@code too_large}）。 */
    public static final class Row {

        public final String name;
        public final long size;
        public final State state;
        public final String reason;

        Row(String name, long size, State state, String reason) {
            this.name = name;
            this.size = size;
            this.state = state;
            this.reason = reason;
        }

        /** 这一行能不能点（只有可上传的能点）。 */
        public boolean actionable() {
            return state == State.READY;
        }
    }

    private LocalTrackStatus() {
    }

    /**
     * 把本机目录的文件快照分成五行状态。
     *
     * @param files        本机 {@code music/} 的文件快照（可含非 .ogg，会被判 BLOCKED）
     * @param serverNames  服务端音频文件列表里的名字（{@code null} 视为"还不知道"，一律不判已上传）
     * @param uploadingName 正在上传的名字，没有就传 {@code null}
     * @param failedNames  本次会话里失败过的名字（用来区分"上传中"与"重传中"）
     */
    public static List<Row> build(List<LocalFile> files, Set<String> serverNames,
                                  String uploadingName, Set<String> failedNames) {
        if (files == null || files.isEmpty()) {
            return Collections.emptyList();
        }
        List<Row> rows = new ArrayList<Row>(files.size());
        for (LocalFile file : files) {
            if (file == null) {
                continue;
            }
            String raw = file.name();
            long size = file.sizeBytes();
            if (raw == null || !raw.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
                rows.add(new Row(raw == null ? "?" : raw, size, State.BLOCKED, "not_ogg"));
                continue;
            }
            String name = TrackNames.sanitize(raw);
            if (name == null) {
                rows.add(new Row(raw, size, State.BLOCKED, "bad_name"));
                continue;
            }
            if (size <= 0L) {
                rows.add(new Row(name, size, State.BLOCKED, "empty"));
                continue;
            }
            if (size > MAX_BYTES) {
                rows.add(new Row(name, size, State.BLOCKED, "too_large"));
                continue;
            }
            if (serverNames != null && serverNames.contains(name)) {
                rows.add(new Row(name, size, State.UPLOADED, null));
                continue;
            }
            if (name.equals(uploadingName)) {
                boolean retry = failedNames != null && failedNames.contains(name);
                rows.add(new Row(name, size, retry ? State.RETRYING : State.UPLOADING, null));
                continue;
            }
            rows.add(new Row(name, size, State.READY, null));
        }
        return rows;
    }
}
