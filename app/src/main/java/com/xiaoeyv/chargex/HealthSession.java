package com.xiaoeyv.chargex;

/**
 * 库仑积分式容量测量（纯 JVM，可单测）。
 *
 * 原理：电池里装了多少电荷，可以直接"灌"出来量。
 * 从电量 45% 充到 65%，这一路累计充入多少 mAh，满容量就是 充入量 ÷ 20%。
 *
 * 但这个方法的误差来源比想象的多，每一条都会把结果往"偏小"的方向拉，必须逐一堵住：
 *
 *   1. 窗口太窄 —— 电量计是整数百分比，±1% 的量化误差在 10% 窗口里被放大 10 倍。
 *      所以要求至少 20 个百分点，宁可晚一点出结果，也不要出一个歪值。
 *   2. SOC 两端非线性 —— 低电量段受电压回弹影响会"虚高"，高电量末段是恒压涓流，
 *      两者都会让 ΔSOC 偏离真实电荷增量。所以只在 25%~90% 之间锚定。
 *   3. 电量计校准跳变 —— 系统偶尔会把 60 直接报成 64（重新校准），
 *      这一段并不是真的充了 4%。检测到单帧跳变就作废重来。
 *   4. 采样断档 —— 服务被杀、锁屏省电都会断，断档期间的电荷算 0 会严重低估。
 *      间隔超过 60 秒就重新锚定。
 *   5. 单次离群值污染 —— 一次异常估计（比如充入 50mAh 却涨了 20%）会把均值拖到沟里，
 *      而且之后再也爬不出来。所以保留最近若干次，用截尾均值，把最大最小剔掉。
 */
public final class HealthSession {

    /** 电量至少要涨这么多百分点才算一次估计 */
    public static final int MIN_LEVEL_DELTA = 20;
    /** 至少要充进这么多电荷 */
    public static final int MIN_ADDED_MAH = 40;
    /** 采样间隔超过这个值就认为断档，锚点重来 */
    public static final long MAX_GAP_MS = 60_000L;
    /** 断档期间能补算的最大电荷量，超过说明电量计跳变而不是真实充电 */
    public static final double MAX_GAP_CHARGE_MAH = 6_000d;
    /** 电荷计在充电期间持续这么久不变化，视为卡死，回退到电流积分 */
    private static final long CHARGE_STUCK_MS = 60_000L;
    /** 低于这个电流视为没在充 */
    public static final double MIN_AMP = 0.05;

    /** 可信锚点区间：两端 SOC 曲线非线性最严重 */
    public static final int ANCHOR_MIN_LEVEL = 25;
    public static final int ANCHOR_MAX_LEVEL = 90;
    /** 单帧电量跳这么多，说明电量计在校准，这段增量不可信 */
    public static final int JUMP_THRESHOLD = 3;

    /** 保留最近若干次估计，用截尾均值抗离群 */
    private static final int WINDOW = 8;

    private final int[] history = new int[WINDOW];
    /** 每次估计的质量权重：充入电荷越多、窗口越完整，权重越高 */
    private final double[] weights = new double[WINDOW];
    private int histCount;
    private int histPos;

    private int anchorLevel = -1;
    private int lastLevel = -1;
    private double addedMah;
    /** 最近一帧充电采样的墙上时钟；拔线期间不更新，重新插电时用 MAX_GAP_MS 判断旧段是否失效 */
    private long lastTs;
    /** 对应的单调时钟；进程内积分优先用它，跨进程恢复时回退到墙上时钟 */
    private long lastElapsedMs = -1L;
    /** 上一帧电荷计 µAh，用于跨断档补算和判断电量跳变 */
    private long lastChargeUah = Long.MIN_VALUE;
    /** 最近一次电荷计变化（或首次采到）的时间；卡死判定用 */
    private long lastChargeChangeTs;
    /** 电荷计卡死期间改用电流积分，直到它重新变化 */
    private boolean chargeStuck;
    private int lastEstimateMah = -1;
    /** 被离群判据丢掉的次数，用于判断"是误判还是电池真的变了" */
    private int rejected;

    /** 兼容旧调用：没有单调时钟、电荷计时退化为墙上时钟 + 电流积分。 */
    public int onSample(long ts, double ampA, int level, boolean charging) {
        return onSample(ts, -1L, ampA, level, charging, Long.MIN_VALUE);
    }

    /** 兼容旧调用：没有单调时钟，但有电荷计。 */
    public int onSample(long ts, double ampA, int level, boolean charging, long chargeUah) {
        return onSample(ts, -1L, ampA, level, charging, chargeUah);
    }

    /** 兼容旧调用：没有电荷计时按电流积分。 */
    public int onSample(long ts, long elapsedMs, double ampA, int level, boolean charging) {
        return onSample(ts, elapsedMs, ampA, level, charging, Long.MIN_VALUE);
    }

    /**
     * 喂一帧采样。
     *
     * @param ts        墙上时钟 ms（仅用于 Gap 检测与持久化恢复）
     * @param elapsedMs 单调时钟 ms；-1 表示不可用，此时退化为墙上时钟积分
     * @param charging  本帧是否处于充电态
     * @param chargeUah 电荷计 µAh；无效传 Long.MIN_VALUE。用于跨断档补算和解释电量跳变
     * @return 本次新产出的容量估计 mAh；没有则 -1
     */
    public int onSample(long ts, long elapsedMs, double ampA, int level, boolean charging,
                        long chargeUah) {
        if (level < 0 || level > 100 || !charging
                || Double.isNaN(ampA) || ampA <= MIN_AMP) {
            // 充电中断：不累计、也不推进 lastTs / lastChargeUah。这样拔线再充会按 Gap 判断旧段是否过期。
            lastLevel = level;
            return -1;
        }

        int levelDeltaFromLast = lastLevel >= 0 ? level - lastLevel : 0;
        // 电量计校准跳变：这一帧的电量增量不是充出来的，锚点整段作废
        boolean jumped = lastLevel >= 0 && Math.abs(levelDeltaFromLast) > JUMP_THRESHOLD;
        lastLevel = level;

        // 电荷计优先：它能跨过采样断档，也能判断电量跳变是否真的由充电造成。
        double chargeDeltaMah = Double.NaN;
        if (chargeUah > 0L && lastChargeUah > 0L) {
            if (chargeUah > lastChargeUah) {
                double delta = (chargeUah - lastChargeUah) / 1000.0;
                if (!chargeStuck && delta <= MAX_GAP_CHARGE_MAH) chargeDeltaMah = delta;
                chargeStuck = false;
                lastChargeChangeTs = ts;
            } else if (chargeUah == lastChargeUah) {
                if (lastChargeChangeTs <= 0L) lastChargeChangeTs = ts;
                if (chargeStuck || ts - lastChargeChangeTs > CHARGE_STUCK_MS) {
                    chargeStuck = true;
                } else {
                    chargeDeltaMah = 0d;
                }
            } else {
                // 电量计重置/回落：本帧按电流积分，并重建基准
                chargeStuck = false;
                lastChargeChangeTs = ts;
            }
        } else if (chargeUah > 0L) {
            lastChargeChangeTs = ts;
            chargeStuck = false;
        }
        lastChargeUah = chargeUah > 0L ? chargeUah : Long.MIN_VALUE;

        boolean chargeExplainsJump = jumped && levelDeltaFromLast > 0
                && chargeDeltaExplainsLevelDelta(chargeDeltaMah, levelDeltaFromLast);
        boolean largeGap = lastTs <= 0L || ts < lastTs || ts - lastTs > MAX_GAP_MS;
        boolean chargeCoversGap = !Double.isNaN(chargeDeltaMah) && chargeDeltaMah > 0d;

        if ((jumped && !chargeExplainsJump) || (largeGap && !chargeCoversGap)) {
            anchorLevel = -1;
            addedMah = 0;
            lastTs = ts;
            lastElapsedMs = elapsedMs > 0 ? elapsedMs : -1L;
        }

        // 锚点只建立在可信区间内：低于 25% 会因为电压回弹虚高，高于 90% 是恒压涓流
        if (anchorLevel < 0) {
            lastTs = ts;
            lastElapsedMs = elapsedMs > 0 ? elapsedMs : -1L;
            if (level < ANCHOR_MIN_LEVEL || level > ANCHOR_MAX_LEVEL) return -1;
            anchorLevel = level;
            addedMah = 0;
            return -1;
        }

        // 按真实时间间隔积分：进程内优先用单调时钟，重启恢复后回退到墙上时钟。
        long dt;
        long prevElapsed = lastElapsedMs;
        if (elapsedMs > 0 && prevElapsed > 0 && elapsedMs < prevElapsed) {
            prevElapsed = -1L; // 设备重启后 elapsedRealtime 归零，不能拿它算负间隔
        }
        if (elapsedMs > 0 && prevElapsed > 0) {
            dt = elapsedMs - prevElapsed;
        } else {
            dt = ts - lastTs;
        }
        // 有电荷计就直接用 ΔQ；否则退化为 I(A) × t(ms) ÷ 3600 = mAh
        addedMah += Double.isNaN(chargeDeltaMah)
                ? ampA * dt / 3600.0
                : chargeDeltaMah;
        lastTs = ts;
        lastElapsedMs = elapsedMs > 0 ? elapsedMs : -1L;

        int delta = level - anchorLevel;
        if (delta < 0) {
            // 电量掉了：之前的区间不再可信。只有仍处于可信 SOC 区间才允许立即重锚，
            // 否则会把 25% 以下的非线性段带进容量估计。
            anchorLevel = (level >= ANCHOR_MIN_LEVEL && level <= ANCHOR_MAX_LEVEL)
                    ? level
                    : -1;
            addedMah = 0;
            return -1;
        }
        if (delta < MIN_LEVEL_DELTA || addedMah < MIN_ADDED_MAH) return -1;

        int cap = HealthEstimator.capacityFromCharge(addedMah, delta);
        // 质量权重必须在清零前算：充入电荷越多、电量窗口越完整，这次估计越可信
        double quality = qualityWeight(delta, addedMah);
        // 无论估计值是否可用，区间都重开，避免同一段电量被反复计入
        anchorLevel = level;
        addedMah = 0;
        if (cap < 0) return -1;

        if (!accept(cap, quality)) return -1;
        lastEstimateMah = cap;
        return cap;
    }

    /**
     * 电荷计能否解释这次电量跳变：按 ΔQ/ΔSOC 反推的容量落在可信区间即可。
     * 不能复用 capacityFromCharge 的 8% 窗口门槛，否则 4~7 个点的真实跳变永远解释不了。
     */
    private static boolean chargeDeltaExplainsLevelDelta(double chargeDeltaMah, int levelDelta) {
        if (Double.isNaN(chargeDeltaMah) || chargeDeltaMah <= 0d || levelDelta <= 0) return false;
        double cap = chargeDeltaMah * 100.0 / levelDelta;
        return cap >= HealthEstimator.MIN_CAPACITY_MAH
                && cap <= HealthEstimator.MAX_CAPACITY_MAH;
    }

    /**
     * 单次估计的可信度权重。
     *
     * 不是所有 20% 窗口都一样可靠：同样涨 20%，充进 80mAh 和充进 800mAh
     * 对电量计量化误差的敏感度差一个数量级。这里用「窗口完整度 × 电荷量」
     * 做一个保守权重，权重只影响融合时的占比，不改变单次估计值。
     */
    private static double qualityWeight(int delta, double addedMah) {
        double levelFactor = Math.min(1.0, delta / (double) MIN_LEVEL_DELTA);
        double chargeFactor = Math.min(1.0, addedMah / 300.0);
        return Math.max(0.25, Math.min(1.0, levelFactor * chargeFactor));
    }

    /**
     * 离群值剔除。
     *
     * 已有 ≥3 次估计时，新值若偏离中位数 30% 以上，先判为污染并丢弃；
     * 但如果连续丢弃 3 次，说明电池状态真的变了（换电池、电量计重置），
     * 此时清空历史接受新值 —— 否则会永远卡在旧值上。
     */
    private boolean accept(int cap, double weight) {
        if (histCount >= 3) {
            int med = median();
            if (med > 0 && Math.abs(cap - med) > med * 0.30) {
                if (++rejected < 3) return false;
                clearHistory();
            }
        }
        rejected = 0;
        history[histPos] = cap;
        weights[histPos] = Math.max(0.25, Math.min(1.0, weight));
        histPos = (histPos + 1) % WINDOW;
        if (histCount < WINDOW) histCount++;
        return true;
    }

    /**
     * 稳健容量 = 截尾加权均值。
     *
     * 不用中位数：样本只有 3~5 个时中位数太粗糙（会退化成"取中间那一个"）。
     * 也不用算术平均：一个离群值就足以把结果拖偏。
     * ≥5 个样本时去掉最大最小再平均，两头都堵住；剩下的按充电质量加权。
     */
    public int averageMah() {
        if (histCount == 0) return -1;

        int[] caps = new int[histCount];
        double[] ws = new double[histCount];
        for (int i = 0; i < histCount; i++) {
            caps[i] = history[i];
            ws[i] = weights[i];
        }
        // 样本最多 8 个，插入排序足够，且能把权重一起搬走
        for (int i = 1; i < histCount; i++) {
            int cap = caps[i];
            double w = ws[i];
            int j = i - 1;
            while (j >= 0 && caps[j] > cap) {
                caps[j + 1] = caps[j];
                ws[j + 1] = ws[j];
                j--;
            }
            caps[j + 1] = cap;
            ws[j + 1] = w;
        }

        // 仍然保留截尾：>=5 个样本去掉最大最小，只是均值改为按质量加权
        int from = histCount >= 5 ? 1 : 0;
        int to = histCount >= 5 ? histCount - 1 : histCount;
        double weightedSum = 0;
        double weightSum = 0;
        for (int i = from; i < to; i++) {
            weightedSum += caps[i] * ws[i];
            weightSum += ws[i];
        }
        if (weightSum <= 0) return -1;
        return (int) Math.round(weightedSum / weightSum);
    }

    /**
     * 当前实测容量的可信度 0..1。
     *
     * 样本数越多、样本间越集中，置信度越高；HealthTracker 用它决定
     * 实测容量和循环/温度模型各占多少权重，避免只有一个样本时把模型完全挤掉。
     */
    public float confidence() {
        if (histCount == 0) return 0f;
        float countFactor = Math.min(1f, histCount / 6f);
        float spread = relativeSpread();
        float stability;
        if (spread <= 0.10f) {
            stability = 1f;
        } else if (spread >= 0.30f) {
            stability = 0.30f;
        } else {
            stability = 1f - (spread - 0.10f) / 0.20f * 0.70f;
        }
        return Math.max(0f, Math.min(1f, countFactor * stability));
    }

    /** 加权变异系数（标准差 / 均值），用于衡量多次估计是否稳定 */
    private float relativeSpread() {
        if (histCount < 2) return 0f;
        double weightSum = 0;
        double mean = 0;
        for (int i = 0; i < histCount; i++) {
            weightSum += weights[i];
            mean += weights[i] * history[i];
        }
        if (weightSum <= 0) return 1f;
        mean /= weightSum;
        if (mean <= 0) return 1f;

        double variance = 0;
        for (int i = 0; i < histCount; i++) {
            double d = history[i] - mean;
            variance += weights[i] * d * d;
        }
        variance /= weightSum;
        return (float) (Math.sqrt(variance) / mean);
    }

    private int median() {
        if (histCount == 0) return -1;
        int[] sorted = new int[histCount];
        System.arraycopy(history, 0, sorted, 0, histCount);
        java.util.Arrays.sort(sorted);
        return sorted[histCount / 2];
    }

    private void clearHistory() {
        histCount = 0;
        histPos = 0;
        rejected = 0;
        java.util.Arrays.fill(history, 0);
        java.util.Arrays.fill(weights, 0);
    }

    public int lastEstimateMah() {
        return lastEstimateMah;
    }

    public int estimateCount() {
        return histCount;
    }

    /** 当前锚点之后已充的电量增量（百分点），用于界面进度 */
    public int progressLevelDelta(int currentLevel) {
        if (anchorLevel < 0 || currentLevel < anchorLevel) return 0;
        return currentLevel - anchorLevel;
    }

    public int progressMah() {
        return (int) Math.round(addedMah);
    }

    public void reset() {
        anchorLevel = -1;
        lastLevel = -1;
        addedMah = 0;
        lastTs = 0L;
        lastElapsedMs = -1L;
        lastChargeUah = Long.MIN_VALUE;
        lastChargeChangeTs = 0L;
        chargeStuck = false;
        clearHistory();
        lastEstimateMah = -1;
    }

    /* ---- 持久化用：跨进程重启恢复未完成的测量段 ---- */

    public int anchorLevel() {
        return anchorLevel;
    }

    public long lastTs() {
        return lastTs;
    }

    /** 持久化用：上一帧电荷计 µAh。 */
    public long lastChargeUah() {
        return lastChargeUah;
    }

    /** 单调时钟不跨进程恢复，重启后始终从 -1 开始，内部自动回退到墙上时钟。 */
    public long lastElapsedMs() {
        return lastElapsedMs;
    }

    public double addedMah() {
        return addedMah;
    }

    public int historyCount() {
        return histCount;
    }

    /** 按写入顺序返回容量样本副本，供持久化。 */
    public int[] historyValues() {
        int[] out = new int[histCount];
        System.arraycopy(history, 0, out, 0, histCount);
        return out;
    }

    /** 与 {@link #historyValues()} 一一对应的质量权重副本。 */
    public double[] historyWeights() {
        double[] out = new double[histCount];
        System.arraycopy(weights, 0, out, 0, histCount);
        return out;
    }

    /** 兼容旧调用：没有电荷计快照时按无基准恢复。 */
    public void restoreWithSamples(int anchorLevel, double addedMah, long lastTs,
                                   int[] values, double[] weights, int lastEstimateMah) {
        restoreWithSamples(anchorLevel, addedMah, lastTs, values, weights,
                lastEstimateMah, Long.MIN_VALUE);
    }

    /** 新格式：保存完整样本序列、权重与电荷计基准，重启后不丢测量现场。 */
    public void restoreWithSamples(int anchorLevel, double addedMah, long lastTs,
                                   int[] values, double[] weights, int lastEstimateMah,
                                   long lastChargeUah) {
        this.anchorLevel = (anchorLevel >= ANCHOR_MIN_LEVEL && anchorLevel <= ANCHOR_MAX_LEVEL)
                ? anchorLevel
                : -1;
        this.addedMah = addedMah;
        this.lastTs = lastTs;
        this.lastElapsedMs = -1L;
        this.lastChargeUah = lastChargeUah > 0L ? lastChargeUah : Long.MIN_VALUE;
        this.lastChargeChangeTs = 0L;
        this.chargeStuck = false;
        this.lastEstimateMah = lastEstimateMah;
        clearHistory();
        if (values == null || weights == null) return;
        int n = Math.min(Math.min(values.length, weights.length), WINDOW);
        for (int i = 0; i < n; i++) {
            int v = values[i];
            double w = weights[i];
            if (v < HealthEstimator.MIN_CAPACITY_MAH || v > HealthEstimator.MAX_CAPACITY_MAH) continue;
            if (!(w > 0d)) continue;
            history[histCount] = v;
            this.weights[histCount] = Math.max(0.25d, Math.min(1d, w));
            histCount++;
        }
        histPos = histCount % WINDOW;
    }

    /** 兼容旧格式：只有“次数 + 总和”时反推出一个合成样本。 */
    public void restore(int anchorLevel, double addedMah, long lastTs,
                        int estimateCount, double estimateSum, int lastEstimateMah) {
        int[] values = null;
        double[] weights = null;
        if (estimateCount > 0 && estimateSum > 0) {
            int avg = (int) Math.round(estimateSum / estimateCount);
            if (avg >= HealthEstimator.MIN_CAPACITY_MAH
                    && avg <= HealthEstimator.MAX_CAPACITY_MAH) {
                values = new int[]{avg};
                weights = new double[]{1.0};
            }
        }
        restoreWithSamples(anchorLevel, addedMah, lastTs, values, weights, lastEstimateMah);
    }

    /** 兼容旧接口：现在没有"总和"，返回 均值 × 样本数 */
    public double estimateSum() {
        int avg = averageMah();
        return avg <= 0 ? 0 : (double) avg * histCount;
    }
}
