package com.xiaoeyv.chargex;

import java.util.Locale;

/**
 * 全部为纯函数：单位换算、功率计算、符号归一、单位校准。
 * 刻意不引用 android.* 常量，保证可在 JVM 上直接单测。
 */
public final class PowerMath {

    private PowerMath() {
    }

    /* 与 android.os.BatteryManager 的 EXTRA_STATUS 取值保持一致 */
    public static final int STATUS_UNKNOWN = 1;
    public static final int STATUS_CHARGING = 2;
    public static final int STATUS_DISCHARGING = 3;
    public static final int STATUS_NOT_CHARGING = 4;
    public static final int STATUS_FULL = 5;

    /** 官方 API 用它表示"该机型不支持此属性" */
    public static boolean isInvalid(int raw) {
        return raw == Integer.MIN_VALUE;
    }

    public static boolean isCharging(int status) {
        return status == STATUS_CHARGING || status == STATUS_FULL;
    }

    /**
     * sysfs voltage_now -> mV。
     * 绝大多数内核是 µV（4200000），少数是 mV（4200）；
     * 串联双电芯或高压节点可能到 6000–12000mV，不能按单电芯上限一刀切。
     */
    public static long sysfsVoltageToMv(long raw) {
        if (raw <= 0) return -1L;
        if (raw > 50_000L) {
            long mv = Math.round(raw / 1000.0);                     // µV
            return isPlausibleBatteryMv(mv) ? mv : -1L;
        }
        if (raw >= 2_000L && raw <= 12_000L) return raw;            // 已是 mV
        return -1L;
    }

    /**
     * sysfs temp -> 0.1°C（与 EXTRA_TEMPERATURE 单位对齐）。
     * 常见 350 表示 35.0°C；部分内核用 m°C，35000。
     */
    public static long sysfsTempToTenths(long raw) {
        if (raw <= 0) return Long.MIN_VALUE;
        if (raw > 1_500L) return Math.round(raw / 100.0);           // m°C
        return raw;                                                 // 已是 0.1°C
    }

    /**
     * 用官方 CURRENT_NOW(µA) 校准 sysfs 电流单位。
     * @return 1 = sysfs 是 µA；1000 = sysfs 是 mA；0 = 无法判断（保持上一次倍率）
     */
    public static int detectCurrentScale(int officialUa, long sysfsRaw) {
        if (isInvalid(officialUa)) return 0;
        return detectCurrentScale((long) officialUa, sysfsRaw);
    }

    /** 以已知 µA 值为基准，判断 raw 是 µA 还是 mA。 */
    public static int detectCurrentScale(long referenceUa, long raw) {
        if (referenceUa == 0L || referenceUa == Long.MIN_VALUE
                || referenceUa == Integer.MIN_VALUE || raw == 0L) return 0;
        double ratio = Math.abs((double) referenceUa / (double) raw);
        if (ratio > 200 && ratio < 5000) return 1000;
        if (ratio > 0.2 && ratio < 5) return 1;
        return 0;
    }

    /**
     * OPPO / 一加 / realme 的 BatteryManager.CURRENT_NOW 实测返回 mA，
     * 与 AOSP 约定的 µA 不一致；同一品牌不同平台仍可能变化，
     * 所以只在数值落在 mA 量级时先按 mA 解释，后续用电荷计校准。
     */
    public static boolean isOplusFamily(String manufacturer, String brand) {
        return containsIgnoreCase(manufacturer, "oppo")
                || containsIgnoreCase(manufacturer, "oneplus")
                || containsIgnoreCase(manufacturer, "realme")
                || containsIgnoreCase(brand, "oppo")
                || containsIgnoreCase(brand, "oneplus")
                || containsIgnoreCase(brand, "realme");
    }

    /**
     * 没有基准值时，用幅度做保守判断：正常手机电流不会到 100A，
     * 因此 100000 以下按 mA 解释只对 OPPO 系启用；其他品牌保持 µA。
     * @return 1 = µA；1000 = mA；0 = 原始值无效
     */
    public static int inferCurrentScale(int raw, boolean oplusFamily) {
        if (raw == 0 || raw == Integer.MIN_VALUE) return 0;
        long abs = Math.abs((long) raw);
        if (abs >= 100_000L) return 1;
        return oplusFamily ? 1000 : 1;
    }

    /**
     * 电池电压合理范围。下限留到 2V，覆盖低压保护/关机边缘；
     * 上限留到 12V，覆盖串联双电芯和高压直充节点，而不是只按单电芯 5V 封顶。
     * 这里只做区间校验，单位换算由 {@link #sanitizeVoltage(long)} 负责。
     */
    public static boolean isPlausibleBatteryMv(long mv) {
        return mv >= 2_000L && mv <= 12_000L;
    }

    public enum SignalState {
        VALID,
        INVALID
    }

    /** 电压清洗结果：mv 为 -1 表示无效，convertedFromVolts 说明是否做了 V→mV 换算。 */
    public static final class VoltageSample {
        public final SignalState state;
        public final long mv;
        public final boolean convertedFromVolts;

        private VoltageSample(SignalState state, long mv, boolean convertedFromVolts) {
            this.state = state;
            this.mv = mv;
            this.convertedFromVolts = convertedFromVolts;
        }

        public boolean isValid() {
            return state == SignalState.VALID;
        }
    }

    /** 功率联合判定结果：watt 为 NaN 表示无效，绝不能当成 0W 输出。 */
    public static final class PowerSample {
        public final SignalState state;
        public final double watt;

        private PowerSample(SignalState state, double watt) {
            this.state = state;
            this.watt = watt;
        }

        public boolean isValid() {
            return state == SignalState.VALID;
        }
    }

    private static final VoltageSample INVALID_VOLTAGE =
            new VoltageSample(SignalState.INVALID, -1L, false);
    private static final PowerSample INVALID_POWER =
            new PowerSample(SignalState.INVALID, Double.NaN);

    /**
     * 清洗厂商广播里的原始电压值。
     *
     * 顺序必须固定：
     * 1) <=0 直接无效，避免 -1/0 占位符进入计算；
     * 2) 0<raw<50 视为“伏特”上报，乘 1000 转 mV；
     * 3) 最后再过 [2000,12000] mV 物理区间硬校验。
     */
    public static VoltageSample sanitizeVoltage(long raw) {
        if (raw <= 0L) return INVALID_VOLTAGE;

        long mv = raw;
        boolean converted = false;
        if (raw < 50L) {
            mv = raw * 1000L;
            converted = true;
        }

        if (!isPlausibleBatteryMv(mv)) return INVALID_VOLTAGE;
        return new VoltageSample(SignalState.VALID, mv, converted);
    }

    /**
     * 功率联合判定：只有电压和电流都有效时才计算。
     *
     * @param currentUa 电流 µA；无效用 Long.MIN_VALUE 表示
     */
    public static PowerSample computePower(VoltageSample voltage, long currentUa) {
        if (voltage == null || !voltage.isValid() || currentUa == Long.MIN_VALUE) {
            return INVALID_POWER;
        }
        return new PowerSample(SignalState.VALID, watt(voltage.mv, currentUa));
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && value.toLowerCase(Locale.US).contains(needle);
    }

    /**
     * 符号归一：统一约定 —— 充电为正、放电为负。
     * 不同机型 current_now 符号相反，统一后曲线才不会正负乱跳。
     */
    public static long normalizeCurrentUa(long rawUa, int status, boolean invert) {
        long v = invert ? -rawUa : rawUa;
        if (status == STATUS_CHARGING || status == STATUS_FULL) {
            return Math.abs(v);
        }
        if (status == STATUS_DISCHARGING) {
            return -Math.abs(v);
        }
        return v;
    }

    /** P(W) = V(v) × I(A) = mv × µA / 1e9 */
    public static double watt(long mv, long ua) {
        return mv * (double) ua / 1e9;
    }

    /**
     * 未插电、系统也没报在充电时，电池只可能放电，把正号强行拉回负号。
     *
     * 部分机型 current_now 给的是绝对值，STATUS 又常年 UNKNOWN，
     * 只按 status 归一的话，拔掉充电器后读数仍是正的，看着像还在充电。
     */
    public static long forceDischargeWhenUnplugged(long ua, int plugged, int status) {
        if (ua == Long.MIN_VALUE || ua <= 0) return ua;
        if (plugged != 0) return ua;
        if (status == STATUS_CHARGING || status == STATUS_FULL) return ua;
        return -ua;
    }

    /**
     * 图表用的充电速度 W：只在充电时给值，其余时段返回 NaN。
     *
     * 刻意返回 NaN 而不是 0：图表把 NaN 当作断点，未充电的时段是「留空」，
     * 既不会画出一条贴底的假 0 线，也不会出现 0 以下的面积。
     */
    public static float chargeSpeedW(float volt, float amp) {
        float w = volt * amp;
        if (Float.isNaN(w)) return Float.NaN;
        return w > 0f ? w : Float.NaN;
    }

    public static double mvToVolt(long mv) {
        return mv / 1000.0;
    }

    public static double uaToAmp(long ua) {
        return ua / 1_000_000.0;
    }

    public static double tenthsToCelsius(long tenths) {
        return tenths / 10.0;
    }

    /**
     * sysfs 容量 -> mAh。
     * 内核约定是 µAh（4400000），但个别机型直接给 mAh（4400）。
     * 分界取 20000：低于它的不可能是 µAh 的电池容量，也不可能是 mAh 的笔记本电池。
     * @return mAh；无效返回 -1
     */
    public static int chargeToMah(long raw) {
        if (raw <= 0) return -1;
        long mah = raw > 20_000L ? Math.round(raw / 1000.0) : raw;
        if (mah < 100 || mah > 100_000) return -1;
        return (int) mah;
    }

    /**
     * 官方 BATTERY_PROPERTY_CHARGE_COUNTER -> µAh。
     * 规范是 µAh，但个别 ROM 实际返回 mAh；有设计容量与电量百分比时按剩余电荷量反推单位。
     * @return µAh；无效或无法判断返回 -1
     */
    public static long officialChargeCounterToUah(int raw, int level, int designMah) {
        if (raw <= 0) return -1L;
        if (designMah > 0 && level >= 0 && level <= 100) {
            double expectedMah = designMah * level / 100.0;
            double asMah = raw;
            double asUahMah = raw / 1000.0;
            boolean mahFits = asMah >= expectedMah * 0.25 && asMah <= expectedMah * 4.0;
            boolean uahFits = asUahMah >= expectedMah * 0.25 && asUahMah <= expectedMah * 4.0;
            if (mahFits) return raw * 1000L;
            if (uahFits) return raw;
            return -1L;
        }
        // 缺少设计容量/电量参照时按量级兜底
        return raw > 20_000 ? raw : raw * 1000L;
    }

    /**
     * sysfs charge_counter -> µAh（保留原始精度，不经过 mAh 取整）。
     * 内核约定是 µAh，个别机型直接给 mAh，分界 20000 与 chargeToMah 一致。
     * maxReasonableUah > 0 时用于排除把低电量的 µAh 误判成 mAh 的 1000 倍异常值。
     * @return µAh；无效返回 -1
     */
    public static long sysfsChargeCounterToUah(long raw, long maxReasonableUah) {
        if (raw <= 0L) return -1L;
        long uah = raw > 20_000L ? raw : raw * 1000L;
        if (maxReasonableUah > 0L && uah > maxReasonableUah) return -1L;
        return uah;
    }

    public static String fmt(double v, int digits) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "";
        return String.format(Locale.US, "%." + digits + "f", v);
    }
}
