package com.ginka.explainstone;

import java.util.Arrays;
import java.util.List;

/**
 * 讲解石的材质变体。
 *
 * <p><b>四个变体共用同一套几何</b>（母版 {@code models/block/speaker_base.json}），
 * 差别只在贴图：圆石 / 花岗岩 / 闪长岩 / 安山岩各三张明暗档（{@code _light} / {@code _mid} /
 * {@code _dark}）加一张共用的栅格 {@code speaker_grille_panel}。
 *
 * <p><b>3.1.5 去掉了不带前缀的基础款 {@code explainstone:stone_speaker_block}</b>（连同它的
 * 模型 / 物品 / blockstate / 配方 / 三张贴图与语言条目）——四个带石头前缀的变体已经覆盖了
 * "贴什么石头"的全部用途，基础款只是多一份重复的模板。
 *
 * <p><b>扩展方式</b>：把需要的枚举项加进 {@link #ACTIVE}，再补四件事即可：
 * <ol>
 *   <li>{@code assets/explainstone/blockstates/<registryName>.json}</li>
 *   <li>{@code assets/explainstone/models/block/<registryName>.json}
 *       （{@code parent} 指 {@code explainstone:block/speaker_base}，只覆写 textures）</li>
 *   <li>{@code assets/explainstone/models/item/<registryName>.json}</li>
 *   <li>{@code assets/explainstone/recipes/<registryName>.json}（2.0.0 起变体都带配方）</li>
 *   <li>{@code assets/explainstone/lang/*.lang} 里补 {@code tile.explainstone.<registryName>.name}</li>
 * </ol>
 * Java 侧不需要任何改动：几何共用，判定自然也共用。
 */
public enum SpeakerVariant {

    COBBLESTONE("cobblestone_speaker_block"),
    GRANITE("granite_speaker_block"),
    DIORITE("diorite_speaker_block"),
    ANDESITE("andesite_speaker_block");

    /** 已启用的变体。3.1.5 起是四个（去掉了基础款 {@code STONE}）。 */
    public static final List<SpeakerVariant> ACTIVE = Arrays.asList(
        COBBLESTONE, GRANITE, DIORITE, ANDESITE);

    public final String registryName;

    SpeakerVariant(String registryName) {
        this.registryName = registryName;
    }
}
