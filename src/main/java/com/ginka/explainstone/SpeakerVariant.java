package com.ginka.explainstone;

import java.util.Arrays;
import java.util.List;

/**
 * 讲解石的材质变体。
 *
 * <p>外壳全部复用原版贴图——模组本身就是"伪装成石头的音响"，不需要额外的 PNG。
 *
 * <p><b>扩展方式</b>：把需要的枚举项加进 {@link #ACTIVE}，再补四件事即可：
 * <ol>
 *   <li>{@code assets/explainstone/blockstates/<registryName>.json}</li>
 *   <li>{@code assets/explainstone/models/block/<registryName>.json}（textures 指向该变体的原版贴图）</li>
 *   <li>{@code assets/explainstone/models/item/<registryName>.json}</li>
 *   <li>{@code assets/explainstone/recipes/<registryName>.json}（2.0.0 起变体都带配方）</li>
 *   <li>{@code assets/explainstone/lang/*.lang} 里补 {@code tile.explainstone.<registryName>.name}</li>
 * </ol>
 * Java 侧不需要任何改动。
 */
public enum SpeakerVariant {

    ROCK("speaker_block"),
    STONE("stone_speaker_block"),
    COBBLESTONE("cobblestone_speaker_block"),
    GRANITE("granite_speaker_block"),
    DIORITE("diorite_speaker_block"),
    ANDESITE("andesite_speaker_block");

    /** 已启用的变体。2.0.0 起六种一次性全开（PLAN 决策 C）。 */
    public static final List<SpeakerVariant> ACTIVE = Arrays.asList(
        ROCK, STONE, COBBLESTONE, GRANITE, DIORITE, ANDESITE);

    public final String registryName;

    SpeakerVariant(String registryName) {
        this.registryName = registryName;
    }
}
