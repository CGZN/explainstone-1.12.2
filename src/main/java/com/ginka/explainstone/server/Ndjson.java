package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * NDJSON（一行一条 JSON）的读写设施：**追加写 + 坏行容错 + 原子替换**。
 *
 * <p><b>为什么不继续整份覆盖</b>：{@code index.ndjson} 在最坏情况下有几千条（几百 KB 到几 MB），
 * 而一次扫描、一次上传通常只改其中**一条**。整份重写的代价与"改了几条"无关，只与库的总规模有关：
 * 5000 首的服上改一首要写 1 MB，20–40 人服一天下来就是几十 GB 的写放大。改成追加之后，
 * 一次变更只写一条（几十到两百字节），与库的规模无关。
 *
 * <p><b>代价是文件会长</b>：同一个 id 被反复改写（补时长、改名、重新上传）会在文件里留下多条记录。
 * 所以必须配"定期压缩"——把当前状态全量写成新文件再原子替换，把历史记录一并扔掉。判据与时机在
 * {@code WriteQueue} 与 {@code CatalogStore.flushDeferred()}，这里只提供两个原语。
 *
 * <p><b>为什么一定要检查末尾换行</b>：上一进程可能在写最后一行时被强杀（或磁盘满），留下一条
 * 没有 {@code \n} 的半行。此时直接追加，新的第一行会**拼到那条半行后面**，把两条一起毁掉——
 * 一条坏行变成两条。所以 {@link #append} 在写之前先看末尾字节，不是 {@code \n} 就先补一个。
 * 补出来的那个换行让"半行"独立成行，读端按坏行跳过，只丢那一条。
 *
 * <p><b>读端不假设文件完整</b>：任何一行解析失败都只丢那一行（{@link #readLines} 只负责切行，
 * 解析在各 Index 类里做，异常各自吞掉并记账）。这是 NDJSON 相对单个大 JSON 的最大好处：
 * 大 JSON 破一个字节整份作废，行式文件破一行只丢一行。
 */
final class Ndjson {

    /** 追加时补的那个换行。单独列出来，免得和业务字节混在一起看不清。 */
    private static final byte[] NEWLINE = new byte[] {'\n'};

    private Ndjson() {
    }

    /**
     * 读全部行：按 {@code \n} 切、去掉行尾 {@code \r}、**跳过空行**。
     *
     * @return 行文本（不含换行符）；文件不存在返回空列表；读取失败返回 {@code null}
     *         （调用方要区分"空文件"与"读不了"：前者是正常状态，后者不该被当成"没有数据"覆盖掉）
     */
    static List<String> readLines(File file) {
        if (file == null || !file.isFile()) {
            return new ArrayList<String>();
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            return null;
        }
        List<String> lines = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i <= bytes.length; i++) {
            if (i < bytes.length && bytes[i] != '\n') {
                continue;
            }
            int end = i;
            // 手工编辑过的文件可能是 CRLF：行尾那个 '\r' 不属于内容
            if (end > start && bytes[end - 1] == '\r') {
                end--;
            }
            if (end > start) {
                String line = new String(bytes, start, end - start, StandardCharsets.UTF_8);
                // 只有空白的行也算空行：手改过的文件常在行尾/行首留空格，
                // 把一行"  "当成一条记录会变成一条必然解析失败的坏行，白白刷日志
                if (!line.trim().isEmpty()) {
                    lines.add(line);
                }
            }
            start = i + 1;
        }
        return lines;
    }

    /**
     * 追加若干行（{@code bytes} 必须以 {@code \n} 结尾）。
     *
     * <p>末尾不是换行就先补一个：理由见类注释（半行 + 新行会一起坏）。
     * 目录不存在会先建——第一次运行时 {@code config/explainstone/} 可能还没被别的路径创建。
     */
    static void append(File file, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        createParent(file);
        byte[] payload = bytes;
        if (!endsWithNewline(file)) {
            payload = new byte[bytes.length + NEWLINE.length];
            System.arraycopy(NEWLINE, 0, payload, 0, NEWLINE.length);
            System.arraycopy(bytes, 0, payload, NEWLINE.length, bytes.length);
        }
        Files.write(file.toPath(), payload, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * 整份替换：先写 {@code .tmp} 再原子改名（网络盘/旧 FAT 上退化成普通覆盖）。
     *
     * <p>压缩走这条路：压缩期间崩掉，旧文件仍然完整，只是这一轮压缩白做。
     */
    static void replace(File file, byte[] bytes) throws IOException {
        createParent(file);
        File tmp = new File(file.getPath() + ".tmp");
        try {
            Files.write(tmp.toPath(), bytes);
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }

    /** 文件当前大小；不存在算 0（排障与压缩判据用）。 */
    static long sizeOf(File file) {
        return file != null && file.isFile() ? file.length() : 0L;
    }

    /**
     * 末尾是不是换行。
     *
     * <p>空文件与不存在都算"是"——空文件直接从第一行开始写，前面不需要空行。
     */
    private static boolean endsWithNewline(File file) throws IOException {
        if (!file.isFile() || file.length() <= 0L) {
            return true;
        }
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            raf.seek(file.length() - 1L);
            return raf.read() == '\n';
        } finally {
            raf.close();
        }
    }

    private static void createParent(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create dir: " + parent);
        }
    }
}
