package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * {@link Ndjson}：行式文件的读写原语。
 *
 * <p>这里最要紧的一条是 {@link #appendRepairsHalfWrittenLastLine()}：上一进程在写最后一行时
 * 被强杀，留下一条没有换行的半行。此时直接追加，新的第一行会拼到半行后面，**两条一起坏**。
 * 补一个换行就能让坏行独立成行、被读端跳过，只丢那一条。
 */
public class NdjsonTest {

    private static File dir;

    @BeforeClass
    public static void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-ndjson").toFile();
    }

    @AfterClass
    public static void tearDown() {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    private static File temp(String name) {
        return new File(dir, name);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** 空行跳过、CRLF 的行尾 {@code \r} 去掉、末尾没有换行的最后一行也要读出来。 */
    @Test
    public void readLinesSkipsBlankAndStripsCr() throws Exception {
        File file = temp("read-lines.ndjson");
        Files.write(file.toPath(), bytes("a\r\n\nb\n  \nc"));
        List<String> lines = Ndjson.readLines(file);
        assertEquals(3, lines.size());
        assertEquals("a", lines.get(0));
        assertEquals("b", lines.get(1));
        assertEquals("c", lines.get(2));
    }

    /** 文件不存在：返回空列表（调用方按"全新安装"处理），不报错。 */
    @Test
    public void readLinesMissingFileIsEmpty() {
        List<String> lines = Ndjson.readLines(temp("does-not-exist.ndjson"));
        assertTrue(lines.isEmpty());
    }

    /**
     * **半行修复**：文件末尾没有换行时，追加前必须先补一个。
     *
     * <p>不补的话，新行会贴在半行后面：{@code half + new} 变成一条坏行，本来只该丢一条，
     * 结果丢两条。
     */
    @Test
    public void appendRepairsHalfWrittenLastLine() throws Exception {
        File file = temp("half.ndjson");
        // 模拟"上一进程写到一半被强杀"：最后一行没有换行
        Files.write(file.toPath(), bytes("good\nhalf"));
        Ndjson.append(file, bytes("next\n"));
        assertEquals("good\nhalf\nnext\n", read(file));
        List<String> lines = Ndjson.readLines(file);
        assertEquals(3, lines.size());
        assertEquals("half", lines.get(1));
        assertEquals("next", lines.get(2));
    }

    /** 普通追加：接到已有内容后面，不动已有行。 */
    @Test
    public void appendKeepsExistingContent() throws Exception {
        File file = temp("append.ndjson");
        Ndjson.append(file, bytes("one\n"));
        Ndjson.append(file, bytes("two\n"));
        assertEquals("one\ntwo\n", read(file));
    }

    /** 目录不存在时自己建（第一次运行时 `config/explainstone/` 可能还没被创建）。 */
    @Test
    public void appendCreatesParentDirectory() throws Exception {
        File file = new File(new File(dir, "nested"), "x.ndjson");
        Ndjson.append(file, bytes("x\n"));
        assertEquals("x\n", read(file));
    }

    /** 替换：整份覆盖，旧的字节一个都不留。 */
    @Test
    public void replaceOverwritesEverything() throws Exception {
        File file = temp("replace.ndjson");
        Ndjson.append(file, bytes("old-1\nold-2\n"));
        Ndjson.replace(file, bytes("new\n"));
        assertEquals("new\n", read(file));
        // 临时文件不该留下：留下的 `.tmp` 会被下一次替换当成垃圾（而且看起来像文件坏了）
        assertTrue(!new File(file.getPath() + ".tmp").exists());
    }

    /** 空字节的追加是空操作：不该把文件创建出来（否则第一次"没有变更"也会留个空文件）。 */
    @Test
    public void appendEmptyDoesNothing() throws Exception {
        File file = temp("empty.ndjson");
        Ndjson.append(file, new byte[0]);
        assertTrue(!file.exists());
    }
}
