package com.ginka.explainstone.audio;

import java.io.IOException;

/**
 * 音频层唯一对外的检查异常。
 *
 * <p>为什么要带 {@link Kind}：上层对"这个文件坏了"和"这个文件我还不支持"的处置完全不同——
 * 前者要作废缓存、重新下载（决策 AQ），后者必须**安静地跳过**，绝不能因为不认识一种编码
 * 就把玩家的文件删掉。让异常自己带上类别，比在上层用字符串匹配靠谱。
 *
 * <p>继承 {@link IOException} 是为了让调用方沿用老写法（{@code catch (IOException)}），
 * 不需要认识这个类型也能正常工作。
 */
public class AudioException extends IOException {

    private static final long serialVersionUID = 1L;

    /** 失败的种类。上层只按这个分支，不要去看 message。 */
    public enum Kind {
        /** 容器或流里的数据不成立：文件被截断、不是 Ogg、解码到一半撞到垃圾。可以怀疑缓存已损坏。 */
        CORRUPT,
        /** 认得出编码，但这一版还不会解（例如多声道 Opus）。**不要**据此删文件。 */
        UNSUPPORTED,
        /** 声卡 / OpenAL 一侧起不来（没有设备、context 已销毁）。与文件无关。 */
        UNAVAILABLE,
        /** 读盘失败、文件不在了。与"内容坏了"不同，交给下载与校验那条线处理。 */
        IO
    }

    private final Kind kind;

    public AudioException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public AudioException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    /** 只有这一类才该让缓存校验去怀疑盘上那份文件。 */
    public boolean isCorrupt() {
        return kind == Kind.CORRUPT;
    }
}
