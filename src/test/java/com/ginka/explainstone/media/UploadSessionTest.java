package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Arrays;

import com.ginka.explainstone.net.ChunkPlan;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 上传会话的回归网（b3）。
 *
 * <p>这条链上最贵的错误是"收下了错的字节却登记成对的内容"——之后所有客户端下载都会校验失败，
 * 而失败发生在别人的机器上。所以这里钉住四件事：**顺序、长度、总量、摘要**，一项不符就整体失败；
 * 失败必须**删掉残片**（否则下一次上传会从半截文件开始）。
 */
public class UploadSessionTest {

    /** 比一片多一点，保证最后一片不满。 */
    private static final int SIZE = ChunkPlan.CHUNK_BYTES + 500;

    private File dir;
    private byte[] content;
    private TrackId id;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-upload").toFile();
        content = new byte[SIZE];
        for (int i = 0; i < SIZE; i++) {
            // 不用全 0：全 0 会让"位置写错"这类错误测不出来
            content[i] = (byte) (i * 31 + 7);
        }
        File source = new File(dir, "source.ogg");
        Files.write(source.toPath(), content);
        id = Hasher.sha1Of(source);
    }

    @After
    public void tearDown() {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    private UploadSession session() {
        return new UploadSession(id, "song.ogg", SIZE, new File(dir, id.hex() + ".ogg.part"));
    }

    private static byte[] slice(byte[] source, int index, long total) {
        int start = (int) ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES);
        int length = ChunkPlan.chunkLength(index, total, ChunkPlan.CHUNK_BYTES);
        return Arrays.copyOfRange(source, start, start + length);
    }

    @Test
    public void fullUploadKeepsBytesAndVerifies() throws Exception {
        UploadSession session = session();
        assertTrue(session.begin());
        assertEquals(2, session.chunkCount());
        assertTrue(session.accept(0, slice(content, 0, SIZE)));
        assertFalse(session.isComplete());
        assertTrue(session.accept(1, slice(content, 1, SIZE)));
        assertTrue(session.isComplete());

        assertEquals(UploadSession.Result.OK, session.finish());
        // 收尾成功后临时文件必须还在（调用方要把它改名成 store/<id>.ogg），内容逐字节一致
        assertTrue(session.part().isFile());
        byte[] onDisk = Files.readAllBytes(session.part().toPath());
        assertTrue(Arrays.equals(content, onDisk));
    }

    @Test
    public void outOfOrderChunkIsRejected() {
        UploadSession session = session();
        assertTrue(session.begin());
        assertFalse(session.accept(1, slice(content, 1, SIZE)));
        // 计数字节不能被"失败的片"污染：之后按正确顺序重发仍然能成功
        assertEquals(0L, session.received());
        assertTrue(session.accept(0, slice(content, 0, SIZE)));
        assertTrue(session.accept(1, slice(content, 1, SIZE)));
        assertEquals(UploadSession.Result.OK, session.finish());
    }

    @Test
    public void wrongLengthIsRejected() {
        UploadSession session = session();
        assertTrue(session.begin());
        byte[] shortChunk = new byte[16];
        assertFalse(session.accept(0, shortChunk));
        assertFalse(session.accept(0, new byte[ChunkPlan.CHUNK_BYTES + 1]));
    }

    @Test
    public void finishingEarlyIsShortAndDeletesPart() {
        UploadSession session = session();
        assertTrue(session.begin());
        assertTrue(session.accept(0, slice(content, 0, SIZE)));
        assertEquals(UploadSession.Result.SHORT, session.finish());
        assertFalse(session.part().isFile());
    }

    @Test
    public void hashMismatchDeletesPart() {
        // 声明成"另一个 id"：字节数对得上，摘要对不上
        TrackId wrong = TrackId.parseOrNull("0000000000000000000000000000000000000000");
        assertNotNull(wrong);
        UploadSession session = new UploadSession(wrong, "song.ogg", SIZE,
            new File(dir, wrong.hex() + ".ogg.part"));
        assertTrue(session.begin());
        assertTrue(session.accept(0, slice(content, 0, SIZE)));
        assertTrue(session.accept(1, slice(content, 1, SIZE)));
        assertEquals(UploadSession.Result.HASH_MISMATCH, session.finish());
        assertFalse(session.part().isFile());
    }

    @Test
    public void acceptBeforeBeginAndAfterAbortFails() {
        UploadSession session = session();
        assertFalse(session.accept(0, slice(content, 0, SIZE)));
        assertTrue(session.begin());
        session.abort();
        assertFalse(session.accept(0, slice(content, 0, SIZE)));
        assertEquals(UploadSession.Result.NOT_OPEN, session.finish());
        assertFalse(session.part().isFile());
    }

    @Test(expected = IllegalArgumentException.class)
    public void zeroLengthIsNotASession() {
        new UploadSession(id, "song.ogg", 0L, new File(dir, "x.part"));
    }

    @Test
    public void beginClearsLeftoverPart() throws IOException {
        File part = new File(dir, id.hex() + ".ogg.part");
        RandomAccessFile stale = new RandomAccessFile(part, "rw");
        stale.write(new byte[9999]);
        stale.close();
        UploadSession session = session();
        assertTrue(session.begin());
        assertTrue(session.accept(0, slice(content, 0, SIZE)));
        assertTrue(session.accept(1, slice(content, 1, SIZE)));
        assertEquals(UploadSession.Result.OK, session.finish());
        assertEquals(SIZE, session.part().length());
    }
}
