package com.ginka.explainstone.audio.openal;

/**
 * 直接在字节上走 Ogg 页链，只为回答一个问题：**这条流的最后一页 granulepos 是多少**。
 *
 * <p>为什么不用 jogg：读 granule 只需要页头 27 + n 个 lacing 值，而 jogg 的 {@code SyncState}
 * 要把整份数据复制进自己的缓冲（一首 6MB 的歌再来一份），而我们在 {@link OggFile} 里已经有一份了。
 * 只读页头的那几个字节，代价是零分配。
 *
 * <p><b>只认单条逻辑流</b>：第一个 `OggS` 的 serialno 就是"我们的流"，后面别的 serial 一概不理
 * （chained 文件里后者是另一首歌，混进来会把时长算到天上去）。这与 {@link VorbisPcmSource} /
 * {@link OpusPcmSource} 只喂一条流的做法一致。
 *
 * <p>纯字节运算，能脱离 Minecraft 与 JOrbis 单测。
 */
final class OggPages {

    /** 页头固定部分：capture(4) + version(1) + type(1) + granule(8) + serial(4) + seq(4) + crc(4) + segments(1)。 */
    private static final int HEADER_BYTES = 27;

    private OggPages() {
    }

    /**
     * 末页的 granulepos（样本数，按 48k 计）。这是**总样本数**，不是时长。
     *
     * @return 找不到有效的末页时返回 {@code -1}（末页 granule 常写 -1，那是"还没定"，此时用前一页的）
     */
    static long lastGranule(byte[] data) {
        if (data == null || data.length < HEADER_BYTES) {
            return -1L;
        }
        int position = 0;
        int streamSerial = 0;
        boolean serialKnown = false;
        long granule = -1L;

        while (position + HEADER_BYTES <= data.length) {
            int start = indexOfCapture(data, position);
            if (start < 0 || start + HEADER_BYTES > data.length) {
                break;
            }
            int segments = data[start + 26] & 0xFF;
            int lacingStart = start + HEADER_BYTES;
            int bodyStart = lacingStart + segments;
            if (bodyStart > data.length) {
                break;
            }
            int bodyBytes = 0;
            for (int i = 0; i < segments; i++) {
                bodyBytes += data[lacingStart + i] & 0xFF;
            }
            if (bodyStart + bodyBytes > data.length) {
                // 最后一页被截断：它的 granule 是"解码器声称的总数"，但包里没有对应的音频。
                // 采信它就会把结尾裁早（听感是曲子被截掉一小段），所以宁可不认这一页。
                break;
            }
            int serial = readIntLe(data, start + 14);
            if (!serialKnown) {
                streamSerial = serial;
                serialKnown = true;
            }
            long pageGranule = readLongLe(data, start + 6);
            if (serial == streamSerial && pageGranule >= 0L) {
                granule = pageGranule;
            }
            int next = bodyStart + bodyBytes;
            if (next <= start) {
                // 畸形页（lacing 全是 0 也不会到这一步，但别让游标原地打转）
                break;
            }
            position = next;
        }
        return granule;
    }

    /** 下一个 `OggS` 的位置；没有返回 -1。Ogg 允许流前面有垃圾字节，所以不能假定从 0 开始。 */
    private static int indexOfCapture(byte[] data, int from) {
        for (int i = Math.max(0, from); i + 3 < data.length; i++) {
            if (data[i] == 'O' && data[i + 1] == 'g' && data[i + 2] == 'g' && data[i + 3] == 'S') {
                return i;
            }
        }
        return -1;
    }

    private static int readIntLe(byte[] data, int offset) {
        return (data[offset] & 0xFF)
            | ((data[offset + 1] & 0xFF) << 8)
            | ((data[offset + 2] & 0xFF) << 16)
            | ((data[offset + 3] & 0xFF) << 24);
    }

    private static long readLongLe(byte[] data, int offset) {
        long value = 0L;
        for (int i = 7; i >= 0; i--) {
            value = (value << 8) | (data[offset + i] & 0xFFL);
        }
        return value;
    }
}
