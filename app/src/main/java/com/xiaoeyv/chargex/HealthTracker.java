package com.xiaoeyv.chargex;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 电池健康的运行时 + 持久化层。
 *
 * 只有一个模式：自动。用户不用按任何按钮 —— 充电时后台就在累计电荷，
 * 充够约 20 个百分点就产出一次容量估计，多次估计取均值收敛。
 *
 * 结果与测量现场全部写进 SharedPreferences，实例由应用容器创建，
 * 服务与界面通过同一容器共享，不再使用静态单例。
 */
public final class HealthTracker {

    private static final String PREFS = "health";

    private static final String K_SCHEMA = "schema";
    /**
     * 测量口径版本。每次改算法就 +1。
     *
     * v2：窗口从 10% 提到 20%、锚点限制在 25%~90%、离群值剔除、按真实间隔积分。
     * v3：持久化 source / sohPct，清掉没有来源字段的旧结论。
     * v4：实测容量与循环/温度模型融合，新增 modelMah / blendedMah / confidence。
     * v5：保存完整样本序列与权重；拔线不再推进会话时钟；结果和会话一次写入。
     * v6：保存电荷计基准，允许用它跨采样断档补算、解释电量跳变。
     */
    private static final int SCHEMA = 6;

    private static final String K_SCORE = "score";
    private static final String K_CAP_PCT = "cap_pct";
    private static final String K_MEASURED_MAH = "measured_mah";
    private static final String K_FULL_MAH = "full_mah";
    private static final String K_DESIGN_MAH = "design_mah";
    private static final String K_CYCLES = "cycles";
    private static final String K_STATUS = "status_code";
    private static final String K_CAP_BASED = "cap_based";
    private static final String K_MEASURED_BASED = "measured_based";
    private static final String K_SOURCE = "source";
    private static final String K_SOH_PCT = "soh_pct";
    private static final String K_MODEL_MAH = "model_mah";
    private static final String K_BLENDED_MAH = "blended_mah";
    private static final String K_CONFIDENCE = "confidence";
    private static final String K_UPDATED_TS = "updated_ts";
    private static final String K_PEAK_TEMP = "peak_temp";
    // 未完成测量段的现场
    private static final String K_SESS_ANCHOR = "sess_anchor";
    private static final String K_SESS_ADDED = "sess_added";
    private static final String K_SESS_LAST_TS = "sess_last_ts";
    private static final String K_SESS_CHARGE = "sess_charge";
    private static final String K_SESS_VALUES = "sess_values";
    private static final String K_SESS_WEIGHTS = "sess_weights";

    private static final long SAVE_PROGRESS_INTERVAL_MS = 20_000L;

    private final SharedPreferences prefs;
    private final HealthSession session = new HealthSession();

    private long updatedTs;
    private float peakTemp = Float.NaN;

    /** sysfs / PowerProfile 提供的设备信息 */
    private int designMah = -1;
    private int fullMah = -1;
    private int cycles = -1;
    private int statusCode = -1;
    private int sohPct = -1;

    private HealthEstimator.Result result = new HealthEstimator.Result();
    private long lastProgressSave;

    public HealthTracker(Context ctx) {
        prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    /* ---------------- 持久化 ---------------- */

    private void load() {
        // 口径升级：旧版本的实测容量不可信，清掉重测（标称容量、循环次数这些不丢）
        if (prefs.getInt(K_SCHEMA, 1) < SCHEMA) {
            prefs.edit()
                    .remove(K_SCORE).remove(K_CAP_PCT).remove(K_MEASURED_MAH)
                    .remove(K_CAP_BASED).remove(K_MEASURED_BASED)
                    .remove(K_SOURCE).remove(K_SOH_PCT)
                    .remove(K_MODEL_MAH).remove(K_BLENDED_MAH).remove(K_CONFIDENCE)
                    .remove(K_UPDATED_TS).remove(K_PEAK_TEMP)
                    .remove(K_SESS_ANCHOR).remove(K_SESS_ADDED).remove(K_SESS_LAST_TS)
                    .remove(K_SESS_CHARGE).remove(K_SESS_VALUES).remove(K_SESS_WEIGHTS)
                    .remove("sess_count").remove("sess_sum").remove("sess_last_mah")
                    .putInt(K_SCHEMA, SCHEMA)
                    .apply();
        }

        updatedTs = prefs.getLong(K_UPDATED_TS, 0L);
        peakTemp = prefs.getFloat(K_PEAK_TEMP, Float.NaN);

        HealthEstimator.Result r = new HealthEstimator.Result();
        r.score = prefs.getInt(K_SCORE, -1);
        r.capacityPct = prefs.getInt(K_CAP_PCT, -1);
        r.measuredMah = prefs.getInt(K_MEASURED_MAH, -1);
        r.modelMah = prefs.getInt(K_MODEL_MAH, -1);
        r.blendedMah = prefs.getInt(K_BLENDED_MAH, -1);
        r.confidence = prefs.getFloat(K_CONFIDENCE, 0f);
        r.fullMah = prefs.getInt(K_FULL_MAH, -1);
        r.designMah = prefs.getInt(K_DESIGN_MAH, -1);
        r.cycles = prefs.getInt(K_CYCLES, -1);
        r.statusCode = prefs.getInt(K_STATUS, -1);
        r.capacityBased = prefs.getBoolean(K_CAP_BASED, false);
        r.measuredBased = prefs.getBoolean(K_MEASURED_BASED, false);
        r.sohPct = prefs.getInt(K_SOH_PCT, -1);
        String savedSource = prefs.getString(K_SOURCE, null);
        if (savedSource != null) {
            r.source = savedSource;
        } else if (r.capacityBased) {
            // 兼容旧数据：没有 source 时按已有布尔值推断，避免直接退化成“分”。
            r.source = r.measuredBased
                    ? HealthEstimator.SRC_MEASURED
                    : HealthEstimator.SRC_FULL;
        } else {
            r.source = HealthEstimator.SRC_SCORE;
        }
        result = r;

        session.restoreWithSamples(
                prefs.getInt(K_SESS_ANCHOR, -1),
                prefs.getFloat(K_SESS_ADDED, 0f),
                prefs.getLong(K_SESS_LAST_TS, 0L),
                parseIntArray(prefs.getString(K_SESS_VALUES, "")),
                parseDoubleArray(prefs.getString(K_SESS_WEIGHTS, "")),
                prefs.getInt("sess_last_mah", -1),
                prefs.getLong(K_SESS_CHARGE, Long.MIN_VALUE));
    }

    /** 结果与会话写进同一个 Editor，避免两次 apply 之间崩溃导致状态错配。 */
    private synchronized void persist() {
        SharedPreferences.Editor e = prefs.edit();
        e.putInt(K_SCHEMA, SCHEMA)
                .putInt(K_SCORE, result.score)
                .putInt(K_CAP_PCT, result.capacityPct)
                .putInt(K_MEASURED_MAH, result.measuredMah)
                .putInt(K_MODEL_MAH, result.modelMah)
                .putInt(K_BLENDED_MAH, result.blendedMah)
                .putFloat(K_CONFIDENCE, result.confidence)
                .putInt(K_FULL_MAH, result.fullMah)
                .putInt(K_DESIGN_MAH, result.designMah)
                .putInt(K_CYCLES, result.cycles)
                .putInt(K_STATUS, result.statusCode)
                .putBoolean(K_CAP_BASED, result.capacityBased)
                .putBoolean(K_MEASURED_BASED, result.measuredBased)
                .putString(K_SOURCE, result.source)
                .putInt(K_SOH_PCT, result.sohPct)
                .putLong(K_UPDATED_TS, updatedTs)
                .putFloat(K_PEAK_TEMP, peakTemp)
                .putInt(K_SESS_ANCHOR, session.anchorLevel())
                .putFloat(K_SESS_ADDED, (float) session.addedMah())
                .putLong(K_SESS_LAST_TS, session.lastTs())
                .putLong(K_SESS_CHARGE, session.lastChargeUah())
                .putString(K_SESS_VALUES, joinInts(session.historyValues()))
                .putString(K_SESS_WEIGHTS, joinDoubles(session.historyWeights()))
                .putInt("sess_last_mah", session.estimateCount() == 0 ? -1 : session.averageMah());
        e.apply();
    }

    /** 测量现场每 20 秒落一次盘，避免每秒写盘 */
    private void saveProgressIfDue(long now) {
        if (now - lastProgressSave < SAVE_PROGRESS_INTERVAL_MS) return;
        lastProgressSave = now;
        persist();
    }

    private static String joinInts(int[] values) {
        if (values == null || values.length == 0) return "";
        StringBuilder sb = new StringBuilder(values.length * 6);
        for (int i = 0; i < values.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(values[i]);
        }
        return sb.toString();
    }

    private static String joinDoubles(double[] values) {
        if (values == null || values.length == 0) return "";
        StringBuilder sb = new StringBuilder(values.length * 6);
        for (int i = 0; i < values.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.valueOf(values[i]));
        }
        return sb.toString();
    }

    private static int[] parseIntArray(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String[] parts = raw.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static double[] parseDoubleArray(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String[] parts = raw.split(",");
        double[] out = new double[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Double.parseDouble(parts[i].trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    /* ---------------- 采样输入 ---------------- */

    /** sysfs / 官方 API / PowerProfile 提供的静态设备信息，拿到就立刻重算一次 */
    public synchronized void setDeviceInfo(int designMah, int fullMah, int cycles, int statusCode) {
        setDeviceInfo(designMah, fullMah, cycles, statusCode, -1);
    }

    public synchronized void setDeviceInfo(int designMah, int fullMah, int cycles,
                                           int statusCode, int sohPct) {
        boolean changed = this.designMah != designMah || this.fullMah != fullMah
                || this.cycles != cycles || this.sohPct != sohPct;
        this.designMah = designMah;
        this.fullMah = fullMah;
        this.cycles = cycles;
        this.sohPct = sohPct;
        if (statusCode >= 0 && statusCode != this.statusCode) {
            this.statusCode = statusCode;
            changed = true;
        }
        if (changed) {
            boolean hadCapacity = result.capacityBased;
            recompute(System.currentTimeMillis(), hadCapacity);
        }
    }

    /** 兼容旧调用：没有单调时钟时由会话退化为墙上时钟积分。 */
    public void onSample(long ts, double ampA, int level, boolean charging,
                         int healthStatusCode, double tempC) {
        onSample(ts, -1L, ampA, level, charging, healthStatusCode, tempC);
    }

    /** 兼容旧调用：没有电荷计时按电流积分。 */
    public synchronized void onSample(long ts, long elapsedMs, double ampA, int level,
                                      boolean charging, int healthStatusCode, double tempC) {
        onSample(ts, elapsedMs, ampA, level, charging, healthStatusCode, tempC, Long.MIN_VALUE);
    }

    public synchronized void onSample(long ts, long elapsedMs, double ampA, int level,
                                      boolean charging, int healthStatusCode, double tempC,
                                      long chargeUah) {
        if (healthStatusCode > 0 && healthStatusCode != statusCode) {
            statusCode = healthStatusCode;
            recompute(ts, false);
        }
        // 只有"充电时的高温"才计入劣化（打游戏发热不该算电池账）
        if (charging && !Double.isNaN(tempC)) {
            if (Float.isNaN(peakTemp) || tempC > peakTemp) {
                peakTemp = (float) tempC;
                if (peakTemp > 40f) recompute(ts, false);
            }
        }

        int est = session.onSample(ts, elapsedMs, ampA, level, charging, chargeUah);
        if (est > 0) {
            int avg = session.averageMah();
            result.measuredMah = avg > 0 ? avg : est;
            recompute(ts, false);
            updatedTs = ts;
            persist();
            return;
        }
        saveProgressIfDue(ts);
    }

    private void recompute(long ts, boolean wasCapacityBased) {
        HealthEstimator.Result r = HealthEstimator.evaluate(
                designMah, fullMah, effectiveMeasured(), cycles, statusCode, peakTemp,
                sohPct, session.confidence());
        result = r;
        if (r.capacityBased && !wasCapacityBased) {
            updatedTs = ts; // 首次拿到容量口径的结果，记一次"测量时间"
        }
        persist();
    }

    /** 实测值可能来自历史持久化，重算时不能丢 */
    private int effectiveMeasured() {
        if (result.measuredMah > 0) return result.measuredMah;
        return session.averageMah();
    }

    /* ---------------- 对外读取 ---------------- */

    public HealthEstimator.Result result() {
        return result.copy();
    }

    public long updatedTs() {
        return updatedTs;
    }

    public int designMah() {
        return designMah;
    }

    public int fullMah() {
        return fullMah;
    }

    public float peakTemp() {
        return peakTemp;
    }

    /* ---- 实时进度（界面每 500ms 读一次） ---- */

    /** 当前锚点之后电量涨了几个百分点 */
    public int progressLevelDelta(int currentLevel) {
        return session.progressLevelDelta(currentLevel);
    }

    public int progressMah() {
        return session.progressMah();
    }

    /** 一次测量需要充入的百分点，界面用来算进度 */
    public int progressTargetPct() {
        return HealthSession.MIN_LEVEL_DELTA;
    }

    /** 一次测量需要充入的电荷量 mAh，界面用来算进度 */
    public int progressTargetMah() {
        int designTarget = designMah > 0
                ? Math.round(designMah * HealthSession.MIN_LEVEL_DELTA / 100f)
                : 0;
        int measured = session.averageMah();
        int measuredTarget = measured > 0
                && HealthEstimator.isPlausibleMeasured(designMah, measured)
                ? Math.round(measured * HealthSession.MIN_LEVEL_DELTA / 100f)
                : 0;
        int target;
        if (designTarget > 0 && measuredTarget > 0) {
            // 电池衰减时，按实际容量算目标，进度条不会在结果出现前卡在 68%
            target = Math.min(designTarget, measuredTarget);
        } else {
            target = Math.max(designTarget, measuredTarget);
        }
        return Math.max(HealthSession.MIN_ADDED_MAH, target);
    }

    /**
     * 测量进度 0..1。
     *
     * 出结果需要同时满足"电量涨够"和"电荷充够"，所以取两者的较小值 ——
     * 用最大值会让用户看着条走满了却迟迟没结果，体感更差。
     */
    public float progressFraction(int currentLevel) {
        float lv = session.progressLevelDelta(currentLevel)
                / (float) HealthSession.MIN_LEVEL_DELTA;
        float mh = session.progressMah() / (float) progressTargetMah();
        float f = Math.min(lv, mh);
        if (f < 0f) return 0f;
        return f > 1f ? 1f : f;
    }

    /** sysfs 直读的健康度，-1 表示该机型没暴露 */
    public int sohPct() {
        return sohPct;
    }
}
