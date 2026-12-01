package com.ginka.explainstone.logic;

/**
 * 多声源的增益预算（纯函数，不引用任何 Minecraft 类型，可单测）。
 *
 * <p>单块的振幅由调用方算好（音量 × 线性距离衰减），这里只负责"跨曲目归一"，避免多块叠加削顶：
 * <pre>
 *   P_t     = Σ Aᵢ²                       （同一曲目下所有方块的功率和）
 *   raw_t   = √P_t · category · headroom
 *   k       = 1 / max(1, Σ_t raw_t · peak_t)
 *   g_t     = raw_t · k
 * </pre>
 *
 * <p><b>为什么要按素材峰值算</b>：上限不能硬卡 1.0。素材本身安静（峰值 0.045）时放大 10 倍也
 * 不会削顶；母带级音乐（峰值 0.98）只要超过 1.02 就开始失真。所以归一化看的是
 * {@code raw · peak} 而不是 {@code raw}。
 *
 * <p><b>为什么单独成类</b>：这段公式以前埋在客户端那个"扫描 + 分组 + 引擎驱动"的大类里
 * （3.0.0 拆分前的 {@code AudioManager}，现已不存在；现在的调用方是
 * {@code client/SpeakerPlayback#tickGroups}），改一个系数没有任何回归网。抽出来之后是纯算术，
 * 边界（空集合、category=0、安静素材不归一）都能直接断言。
 */
public final class GainBudget {

    private GainBudget() {
    }

    /**
     * @param powers  各组的功率（Σ Aᵢ²），与 {@code peaks} 一一对应
     * @param peaks   各组素材的峰值（0..1），未知时调用方传 1.0 保守估算
     * @param category 玩家设置里的"唱片机"音量档位（0..1）
     * @param headroom 预留余量，见 AudioManager.HEADROOM
     * @return 各组的最终增益，与入参顺序一致
     */
    public static float[] gains(double[] powers, float[] peaks, float category, float headroom) {
        int count = powers.length;
        float[] gains = new float[count];

        double sumPeak = 0.0D;
        for (int i = 0; i < count; i++) {
            sumPeak += Math.sqrt(powers[i]) * category * headroom * peaks[i];
        }
        // 总峰值不到 1 就不压缩：压缩只会白白压低本来就安静的素材
        float budget = sumPeak <= 1.0D ? 1.0F : (float) (1.0D / sumPeak);

        for (int i = 0; i < count; i++) {
            gains[i] = (float) (Math.sqrt(powers[i]) * category * headroom * budget);
        }
        return gains;
    }
}
