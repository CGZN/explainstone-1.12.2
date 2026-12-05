package com.ginka.explainstone.logic;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.media.TrackId;

/**
 * 客户端手里的**删除账本简表**：只有内容 sha1，没有名字。
 *
 * <p><b>内容只有 sha</b>：一条记录就是一个 40 位十六进制的内容 id。没有名字、没有时间、没有原因、
 * 没有归属——那些是服务端 `deleted.ndjson` 里给人看的东西，玩家这边用不上；每多一个字段，
 * 就意味着多一处要靠"两边一致"才能判对的地方。这里只回答一个问题：
 * **这份内容服务端删过吗**。
 *
 * <p>答案用来在上传前先问玩家一句（决策 AR / AV），真正的裁决仍在服务端（{@code UploadStore.onQuery}）
 * ——这里是"省一个来回 + 提前提醒"，不是权威。所以：
 * <ul>
 *   <li>**整份替换**，不做合并：服务端每次给的都是"当前完整账本"（只增不减、重新登记时抹一条），
 *       合并会把已经复活的条目永远留下来；</li>
 *   <li>**不落盘**：换服即作废重取——A 服删过不代表 B 服删过（AR 的作用域）；</li>
 *   <li>**只比哈希**：改名不算另一首歌；</li>
 *   <li>**可以局部抹掉一条**（{@link #forget}）：玩家点了「传回去」就乐观更新——不等服务端下一份
 *       账本，先把这一条从手上这份里去掉。抹错了也没关系：真正的裁决在服务端，而服务端下一版账本
 *       会整份把真相换回来。</li>
 * </ul>
 *
 * <p>线程：写入在客户端主线程（包处理 / 点确认），读取也在主线程（哈希收尾的回调）；但集合是
 * 写时复制 + {@code volatile} 引用，任何线程读都安全、读路径无锁——传 32MB 的那几百毫秒里，
 * 不该因为一次 10 秒推送而排队。
 *
 * <p>纯逻辑，不引用任何 Minecraft 类型，单测见 {@code DeletedViewTest}。
 */
public final class DeletedView {

    /** 服务端账本的上限（{@link DeletedTracks#MAX_RECORDS}）；超过这个数的包一律当畸形。 */
    public static final int MAX_IDS = DeletedTracks.MAX_RECORDS;

    /** 当前这一份（写时复制，读不加锁）。 */
    private volatile Set<String> hexes = Collections.emptySet();
    /** 这一份的版本号；-1 = 还没收到过。 */
    private volatile int version = -1;

    /**
     * 收一份新账本（整份替换）。
     *
     * @param newVersion 服务端的账本版本
     * @param ids        这份账本里的全部内容；{@code null} 视为空
     * @return 与手上那份**不一样**才 true（版本变了或内容变了）——调用方据此决定要不要打日志
     */
    public synchronized boolean apply(int newVersion, List<TrackId> ids) {
        Set<String> next = new HashSet<String>();
        if (ids != null) {
            for (TrackId id : ids) {
                if (id != null) {
                    next.add(id.hex());
                }
            }
        }
        boolean changed = newVersion != version || !next.equals(hexes);
        hexes = Collections.unmodifiableSet(next);
        version = newVersion;
        return changed;
    }

    /**
     * 抹掉一条（**乐观更新**：玩家点了「传回去」就立刻生效，不等服务端下一份账本）。
     *
     * <p>只动内容，不动版本：手上这份从此与服务端那一版不再逐字相同，但版本号仍是"这份是从哪一版来的"。
     * 服务端下一版账本到了会整份替换，届时真相自然回来（上传失败、管理员又删了一次等情况）。
     *
     * @return 原来确实有这一条才 true
     */
    public synchronized boolean forget(TrackId id) {
        if (id == null) {
            return false;
        }
        String hex = id.hex();
        if (!hexes.contains(hex)) {
            return false;
        }
        Set<String> next = new HashSet<String>(hexes);
        next.remove(hex);
        hexes = Collections.unmodifiableSet(next);
        return true;
    }

    /** 这份内容在账本里吗。名字不参与判定。 */
    public boolean contains(TrackId id) {
        return id != null && hexes.contains(id.hex());
    }

    public int size() {
        return hexes.size();
    }

    /** 手上的版本；-1 = 还没收到过（"不知道"与"空账本"必须能分开）。 */
    public int version() {
        return version;
    }

    public boolean isKnown() {
        return version >= 0;
    }

    /** 换服 / 断线：整份作废（**不保留**上一台服务器的结论）。 */
    public synchronized void reset() {
        hexes = Collections.emptySet();
        version = -1;
    }
}
