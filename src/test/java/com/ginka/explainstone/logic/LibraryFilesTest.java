package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * 曲库取文件规则（4.4.12）：{@code cache/<sha1>.ogg} 优先、{@code store/<sha1>.ogg} 其次、
 * 投放口 {@code music/} 不参与。
 *
 * <p>为什么值得单测：这条规则的错法都很安静。缓存优先写反了，多人下会去读单人存档里的实体
 * （内容一样时看不出来，坏件时就"列表里有歌、点下去没声音"）；空文件当成"有"，会让一首没下完
 * 的歌永远占着这个位置——{@code FileFetcher} 看"本机已有"就不再来取，只有手动删文件能救。
 */
public class LibraryFilesTest {

    /** 40 位十六进制：{@link TrackId} 认的形状。 */
    private static final String HEX = "0123456789abcdef0123456789abcdef01234567";

    private static TrackId id() {
        return TrackId.parseOrNull(HEX);
    }

    /** 在目录里造一份 {@code <sha1>.ogg}；{@code bytes} 为 0 时是空文件。 */
    private static File write(File dir, int bytes) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建目录 " + dir);
        }
        Path file = new File(dir, HEX + ".ogg").toPath();
        Files.write(file, new byte[bytes]);
        return file.toFile();
    }

    private static File tempDir() throws IOException {
        return Files.createTempDirectory("explainstone-library").toFile();
    }

    @Test
    public void fileNameIsTheContentHash() throws IOException {
        File dir = tempDir();
        assertEquals(HEX + ".ogg", LibraryFiles.child(dir, id()).getName());
        // 目录或 id 缺失时没有"猜一个名字"的余地
        assertNull(LibraryFiles.child(null, id()));
        assertNull(LibraryFiles.child(dir, null));
    }

    @Test
    public void cacheWinsOverTheEntity() throws IOException {
        File cache = tempDir();
        File store = tempDir();
        File cached = write(cache, 16);
        write(store, 16);
        assertEquals(cached, LibraryFiles.resolve(cache, store, id()));
    }

    @Test
    public void fallsBackToTheEntityWhenThereIsNoCopy() throws IOException {
        File cache = tempDir();
        File store = tempDir();
        File entity = write(store, 16);
        assertEquals(entity, LibraryFiles.resolve(cache, store, id()));
    }

    @Test
    public void emptyCopyDoesNotCount() throws IOException {
        // 0 字节的 cache 文件是"下到一半就断了"的残骸：不能当成已有，否则永远不再取
        File cache = tempDir();
        File store = tempDir();
        write(cache, 0);
        File entity = write(store, 16);
        assertEquals(entity, LibraryFiles.resolve(cache, store, id()));
        // 两处都只有残骸：答案仍是"本机没有"
        write(store, 0);
        assertNull(LibraryFiles.resolve(cache, store, id()));
    }

    @Test
    public void nothingAnywhereMeansAskForIt() throws IOException {
        File cache = tempDir();
        File store = tempDir();
        // 目录存在但里面没有这一首
        assertNull(LibraryFiles.resolve(cache, store, id()));
    }

    @Test
    public void absentOrUnknownDirectoriesAreSkipped() throws IOException {
        File store = tempDir();
        File entity = write(store, 16);
        // 多人下本机没有 store/、单人下 cache/ 为空：这两档各自缺席都不该让答案变成"崩"
        assertEquals(entity, LibraryFiles.resolve(null, store, id()));
        assertNull(LibraryFiles.resolve(null, null, id()));
        assertNull(LibraryFiles.resolve(tempDir(), store, null));
    }

    @Test
    public void directoryThatIsNotThereIsNotAnError() throws IOException {
        File missing = new File(tempDir(), "not-created-yet");
        File store = tempDir();
        File entity = write(store, 16);
        assertTrue(missing.getPath() + " 不该被创建", !missing.exists());
        assertEquals(entity, LibraryFiles.resolve(missing, store, id()));
        assertTrue("取文件不该有写盘的副作用", !missing.exists());
    }
}
