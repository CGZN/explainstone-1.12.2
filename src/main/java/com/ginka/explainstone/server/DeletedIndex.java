package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DeletedTracks;

/**
 * `deleted.json` 的读写：服务端「哪些歌被删过」的账本。
 *
 * <p>为什么单独一个文件、不塞进 `index.json`：`index.json` 是**当前事实**（决策 AF：唯一事实来源），
 * 被删掉的东西不在事实里；这个账本恰恰记的是"已经不存在的那些"。两者混在一起，
 * 一次索引重写/迁移就可能把账本一起丢掉，而它丢了的后果是"提交时不再提示"，属于静默退化。
 *
 * <p>格式故意用**一行一条**（`<sha1 十六进制>\t<名字>`）而不是 JSON：条目少、结构平，
 * 手改一眼能看懂，坏一行也只丢一行（{@link DeletedTracks#fromLines} 会跳过）。写盘仍是
 * `.tmp` + 原子替换，写到一半掉电不会留下半个文件。
 */
final class DeletedIndex {

    private DeletedIndex() {
    }

    static File file() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), "deleted.json");
    }

    /** 读盘：文件不在 = 从来没有删过东西（全新安装或该功能上线前的存档），不报错。 */
    static DeletedTracks load() {
        File file = file();
        if (!file.isFile()) {
            return new DeletedTracks();
        }
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            return DeletedTracks.fromLines(new ArrayList<String>(lines));
        } catch (IOException e) {
            System.err.println("[Explainstone] deleted read failed: " + e.getMessage());
            return new DeletedTracks();
        } catch (RuntimeException e) {
            System.err.println("[Explainstone] deleted corrupt, starting empty: " + e.getMessage());
            return new DeletedTracks();
        }
    }

    static void save(DeletedTracks tracks) {
        if (tracks == null) {
            return;
        }
        File file = file();
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            System.err.println("[Explainstone] cannot create config dir: " + parent);
            return;
        }
        File tmp = new File(file.getAbsoluteFile().getParentFile(), file.getName() + ".tmp");
        try {
            Files.write(tmp.toPath(), tracks.toLines(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                // 某些文件系统（网络盘/旧 FAT）不支持原子移动：退化成普通替换
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[Explainstone] deleted write failed: " + e.getMessage());
        }
    }
}
