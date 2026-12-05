package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;

/**
 * {@link WriteQueue}：真正落盘的那半（线程、追加累积、压缩、停服等写）。
 *
 * <p>{@code WriteSchedule}（什么时候写）有单独的单测；这里守的是它守不到的几件事：
 * <ul>
 *   <li>**追加只增不减**：连着追加两批，两批都要在文件里——4.2.6 的"新内容顶掉旧的"
 *       对增量是致命的，顶一次就是丢一次变更（这是本类最重要的一条）；</li>
 *   <li>**压缩覆盖全量**：压缩写的是当前状态，写完之后文件里不该还有历史行；</li>
 *   <li>**停服等得到**：{@code flushAndWait} 返回时文件已经在盘上——这是"拷完歌立刻 stop"不丢条目的判据；</li>
 *   <li>**线程不会死**：一份内容编码炸了，下一份照样能写（否则整条落盘链从此静默）。</li>
 * </ul>
 */
public class WriteQueueTest {

    private static File root;

    @BeforeClass
    public static void setUp() throws Exception {
        root = Files.createTempDirectory("explainstone-write").toFile();
        // 文件位置是 `configDir/explainstone/<name>`：测试里把 configDir 指到临时目录
        Explainstone.configDir = root;
    }

    @AfterClass
    public static void tearDown() {
        // 只删这个测试自己造的临时目录（configDir 被指到这里），不做任何递归删除
        File modDir = new File(root, Explainstone.MODID);
        File[] files = modDir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        modDir.delete();
        root.delete();
        // 还原成"没配过"：同一 JVM 里后面的测试不该看见一个已经删掉的临时目录
        Explainstone.configDir = null;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(WriteQueue.Kind kind) throws Exception {
        return new String(Files.readAllBytes(WriteQueue.file(kind).toPath()),
            StandardCharsets.UTF_8);
    }

    private static void clear(WriteQueue.Kind kind) throws Exception {
        Files.deleteIfExists(WriteQueue.file(kind).toPath());
    }

    /** 停服路径：追加之后 flushAndWait 回来，盘上就该有这份内容。 */
    @Test
    public void flushWritesPendingContent() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("a\nb\n"), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("a\nb\n", read(WriteQueue.Kind.DELETED));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * **追加不能被覆盖**：同一轮里连着追加两批，两批都要落盘。
     *
     * <p>4.2.6 的槽是"每个文件一个待写内容，新的顶掉旧的"——那对整份快照是对的，
     * 对增量会让前一批变更**永久消失**（它们已经不在内存的待写队列里了）。
     */
    @Test
    public void appendsAccumulateInsteadOfReplacing() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"a\":1}\n"), false);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"b\":2}\n"), false);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"c\":3}\n"), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"a\":1}\n{\"b\":2}\n{\"c\":3}\n", read(WriteQueue.Kind.INDEX));
    }

    /** 跨两次 flush 的追加也要接在后面：第二次不能把第一次的整份盖掉。 */
    @Test
    public void appendAfterFlushKeepsEarlierLines() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("1\n"), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("2\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("1\n2\n", read(WriteQueue.Kind.HISTORY));
    }

    /** 压缩是全量替换：文件里不该同时留着压缩前的内容。 */
    @Test
    public void compactReplacesWholeFile() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("old-a\nold-b\n"), false);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.compact(WriteQueue.Kind.DELETED, new Fixed(bytes("new\n")), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("new\n", read(WriteQueue.Kind.DELETED));
    }

    /** 连着提交三份全量：只写最后一份（中间版本没人需要），中间那两份最多编一次。 */
    @Test
    public void latestCompactWins() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        final AtomicInteger encoded = new AtomicInteger();
        WriteQueue.compact(WriteQueue.Kind.HISTORY, counting(encoded, "first\n"), false);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, counting(encoded, "second\n"), false);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, counting(encoded, "third\n"), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("third\n", read(WriteQueue.Kind.HISTORY));
        // 各写一遍 = 3 次编码，那正是这里要防的
        assertTrue("encoded=" + encoded.get(), encoded.get() < 3);
    }

    /**
     * 压缩优先于追加：压缩写的是"当前全量"，已经把待追加的变更包含在内，
     * 所以那份追加**不该再被写一遍**（重复写 put 行不算错，但会让文件白长）。
     */
    @Test
    public void compactAbsorbsPendingAppends() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"pending\":1}\n"), false);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("{\"base\":0}\n")), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n", read(WriteQueue.Kind.INDEX));
    }

    /**
     * **压缩不能吞掉"提交之后"的追加**：快照是提交那一刻拍的，快照之后的变更是新行，
     * 必须拼在快照后面一起写出去（4.2.8 审计发现的丢变更窗口：压缩任务在队列里等的时候，
     * 主线程又提交了一条 delta，旧实现只写快照、把那条 drain 掉扔了）。
     */
    @Test
    public void compactKeepsLinesAppendedAfterSubmit() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("{\"base\":0}\n")), true);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"late\":1}\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n{\"late\":1}\n", read(WriteQueue.Kind.INDEX));
    }

    /**
     * 行尾没有换行时由 {@link WriteQueue#append} 补一个：否则新行会拼在上一条后面，
     * 一条坏行连带丢两条（NDJSON 的读端只跳过坏行，拼坏的那条会把两条一起吞掉）。
     */
    @Test
    public void appendAddsMissingTrailingNewline() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("{\"a\":1}"), true);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("{\"b\":2}"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"a\":1}\n{\"b\":2}\n", read(WriteQueue.Kind.DELETED));
    }

    /**
     * 压缩编码失败也**不能带走增量行**：坏的是快照（重试同一份仍是坏的），而 `take` 取走的
     * 那批新行是好的——失败路径必须把它们放回累积器，重试时一起写出去。
     */
    @Test
    public void encodeFailureKeepsLinesAppendedAfterSubmit() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        final AtomicInteger attempts = new AtomicInteger();
        WriteQueue.compact(WriteQueue.Kind.INDEX, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("boom");
                }
                return bytes("{\"base\":0}\n");
            }
        }, true);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"late\":1}\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n{\"late\":1}\n", read(WriteQueue.Kind.INDEX));
    }

    /** 三种文件各自的槽：写一个不会把另一个的内容带出来。 */
    @Test
    public void kindsAreIndependent() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("index\n"), true);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("deleted\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("index\n", read(WriteQueue.Kind.INDEX));
        assertEquals("deleted\n", read(WriteQueue.Kind.DELETED));
    }

    /** 编码炸了：这一份丢掉，但线程还活着——下一份必须照写。 */
    @Test
    public void encodeFailureDoesNotKillWriter() throws Exception {
        // 别的用例可能已经写过这一份：先清掉，断言"没被写出来"才有意义
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                throw new IllegalStateException("boom");
            }
        }, true);
        WriteQueue.flushAndWait(5000L);
        assertFalse(WriteQueue.file(WriteQueue.Kind.INDEX).isFile());
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("after\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("after\n", read(WriteQueue.Kind.INDEX));
    }

    /**
     * 增量攒够了就该压缩：只追加不压缩，文件会无限长（同一 id 的每条历史都留着）。
     *
     * <p>这里只守一个方向（"够大了要压"）：{@code shouldCompact} 的下界依赖
     * {@code COMPACT_BYTES}，而它是跨用例的静态值，断言"小增量不压"会被别的用例污染。
     */
    @Test
    public void shouldCompactAfterEnoughAppends() throws Exception {
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("base\n")), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.append(WriteQueue.Kind.INDEX, new byte[64 * 1024 + 1], false);
        assertTrue(WriteQueue.shouldCompact(WriteQueue.Kind.INDEX));
    }

    private static WriteQueue.Snapshot counting(final AtomicInteger counter, final String text) {
        return new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                counter.incrementAndGet();
                return bytes(text);
            }
        };
    }

    /** 固定内容；`encode` 每次给的字节一样（不与可变状态打交道）。 */
    private static final class Fixed implements WriteQueue.Snapshot {
        private final byte[] data;

        Fixed(byte[] data) {
            this.data = data;
        }

        @Override
        public byte[] encode() {
            return data;
        }
    }
}
