package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * {@link DeletedView}：客户端那份删除账本镜像的语义。
 *
 * <p>四条规则值得单独钉住：①**整份替换**（不是合并——合并会让已经复活的条目永远留下）；
 * ②**版本与内容分开判**（"删一首、回来一首"条数不变，但版本变了，界面得知道）；
 * ③**不知道 ≠ 空账本**（-1 vs 0）；④**乐观抹除只动内容、不动版本**（玩家点「传回去」后，
 * 手上这份不再是那一版的原样，但"它是从哪一版来的"没变）。
 */
public class DeletedViewTest {

    private static TrackId id(String seed) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(md.digest(seed.getBytes("UTF-8")));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<TrackId> ids(String... seeds) {
        List<TrackId> list = new ArrayList<TrackId>(seeds.length);
        for (String seed : seeds) {
            list.add(id(seed));
        }
        return list;
    }

    @Test
    public void unknownIsNotAnEmptyLedger() {
        DeletedView view = new DeletedView();
        assertFalse(view.isKnown());
        assertEquals(-1, view.version());
        assertEquals(0, view.size());
        // 不知道的时候"查不到"是对的：不能凭一个空壳就说"这首没删过"——但服务端还会再拦一次
        assertFalse(view.contains(id("a")));
    }

    @Test
    public void applyReplacesTheWholeList() {
        DeletedView view = new DeletedView();
        assertTrue(view.apply(3, ids("a", "b")));
        assertTrue(view.isKnown());
        assertEquals(3, view.version());
        assertEquals(2, view.size());
        assertTrue(view.contains(id("a")));
        assertTrue(view.contains(id("b")));

        // 下一版只剩 b：a 被复活了，必须从镜子里消失（整份替换，不是合并）
        assertTrue(view.apply(4, ids("b")));
        assertFalse("整份替换：a 不该还留着", view.contains(id("a")));
        assertTrue(view.contains(id("b")));
        assertEquals(1, view.size());
    }

    /** 内容不变、版本变了也算变化：否则"删一首 + 回来一首"永远推不出去。 */
    @Test
    public void versionChangeAloneIsAChange() {
        DeletedView view = new DeletedView();
        view.apply(1, ids("a"));
        assertTrue("版本变了就是变了", view.apply(2, ids("a")));
        assertFalse("同版本同内容：没什么可做的", view.apply(2, ids("a")));
    }

    @Test
    public void nameDoesNotMatter() {
        // 身份只有哈希：改名不算另一首歌
        DeletedView view = new DeletedView();
        view.apply(1, ids("same-content"));
        assertTrue(view.contains(id("same-content")));
        assertFalse(view.contains(id("other-content")));
    }

    @Test
    public void nullAndEmptyAreSafe() {
        DeletedView view = new DeletedView();
        assertTrue(view.apply(0, null));
        assertTrue(view.isKnown());
        assertEquals(0, view.size());
        assertFalse(view.contains(null));
        // 空账本也要整份替换掉旧内容
        view.apply(1, ids("a"));
        assertTrue(view.apply(2, Arrays.<TrackId>asList()));
        assertFalse(view.contains(id("a")));
    }

    /**
     * 乐观抹除：玩家点了「传回去」，这一条立刻消失；版本不动；下一份整份账本会把它**照原样换回来**
     * （上传失败 / 管理员又删了一次时，真相由服务端负责）。
     */
    @Test
    public void forgetRemovesOneEntryWithoutTouchingVersion() {
        DeletedView view = new DeletedView();
        view.apply(7, ids("a", "b"));

        assertTrue(view.forget(id("a")));
        assertFalse("抹掉的那条不该还在", view.contains(id("a")));
        assertTrue("别的条目不动", view.contains(id("b")));
        assertEquals(1, view.size());
        assertEquals("版本仍是「从哪一版来的」，不因为局部抹除而前进", 7, view.version());

        assertFalse("再抹一次：本来就没有", view.forget(id("a")));
        assertFalse(view.forget(null));
        assertEquals(1, view.size());

        // 服务端下一版整份账本（假设上传失败、记录还在）：整份替换把线索换回来
        view.apply(8, ids("a", "b"));
        assertTrue("服务端说还在，就该还在", view.contains(id("a")));
    }

    @Test
    public void resetForgetsEverything() {
        DeletedView view = new DeletedView();
        view.apply(7, ids("a"));
        view.reset();
        assertFalse(view.isKnown());
        assertEquals(-1, view.version());
        assertEquals(0, view.size());
        assertFalse(view.contains(id("a")));
    }

    /** 包里的条数上限与服务端账本一致：两边不一致时多出来的那几条会被静默丢掉。 */
    @Test
    public void limitMatchesServerLedger() {
        assertEquals(DeletedTracks.MAX_RECORDS, DeletedView.MAX_IDS);
    }
}
