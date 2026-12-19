package com.xiaoeyv.chargex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PowerMathTest {

    private static final double EPS = 1e-6;

    @Test
    public void wattIsVoltTimesAmp() {
        // 4.2V × 2A = 8.4W
        assertEquals(8.4, PowerMath.watt(4200, 2_000_000), EPS);
        // 4.35V × 0.45A ≈ 1.9575W
        assertEquals(1.9575, PowerMath.watt(4350, 450_000), EPS);
        // 放电 4.0V × -0.5A = -2W
        assertEquals(-2.0, PowerMath.watt(4000, -500_000), EPS);
    }

    @Test
    public void chargeSpeedOnlyCoversChargingSegments() {
        // 充电 4.2V × 2A：8.4W
        assertEquals(8.4f, PowerMath.chargeSpeedW(4.2f, 2.0f), 1e-4f);
        // 放电 4.0V × -0.5A：不给值，曲线在这里断开
        // （既不能画负值，也不能画成一条贴底的假 0 线）
        assertTrue(Float.isNaN(PowerMath.chargeSpeedW(4.0f, -0.5f)));
        // 静置 0 安培：同样断开
        assertTrue(Float.isNaN(PowerMath.chargeSpeedW(4.1f, 0f)));
        // 无数据：仍然是 NaN
        assertTrue(Float.isNaN(PowerMath.chargeSpeedW(Float.NaN, 1f)));
        assertTrue(Float.isNaN(PowerMath.chargeSpeedW(4.2f, Float.NaN)));
    }

    @Test
    public void unpluggedCurrentIsForcedToDischarge() {
        // 拔掉电源、status 又是 UNKNOWN：正号必须拉回负号
        assertEquals(-500_000L, PowerMath.forceDischargeWhenUnplugged(500_000L, 0,
                PowerMath.STATUS_UNKNOWN));
        // 系统明确报放电：本来就是负的，不动
        assertEquals(-500_000L, PowerMath.forceDischargeWhenUnplugged(-500_000L, 0,
                PowerMath.STATUS_DISCHARGING));
        // 插着电：不能乱改符号
        assertEquals(2_000_000L, PowerMath.forceDischargeWhenUnplugged(2_000_000L, 1,
                PowerMath.STATUS_CHARGING));
        // 插着电但状态未知：也不猜，保留原值
        assertEquals(300_000L, PowerMath.forceDischargeWhenUnplugged(300_000L, 2,
                PowerMath.STATUS_UNKNOWN));
        // 无数据不能变成 0
        assertEquals(Long.MIN_VALUE, PowerMath.forceDischargeWhenUnplugged(Long.MIN_VALUE, 0,
                PowerMath.STATUS_UNKNOWN));
    }

    @Test
    public void unitConversion() {
        assertEquals(4.2, PowerMath.mvToVolt(4200), EPS);
        assertEquals(1.5, PowerMath.uaToAmp(1_500_000), EPS);
        assertEquals(35.0, PowerMath.tenthsToCelsius(350), EPS);
    }

    @Test
    public void sysfsVoltageUnitHeuristics() {
        assertEquals(4200, PowerMath.sysfsVoltageToMv(4_200_000L)); // µV
        assertEquals(4200, PowerMath.sysfsVoltageToMv(4200L));      // mV
        assertEquals(2800, PowerMath.sysfsVoltageToMv(2800L));      // 低压边缘
        assertEquals(7400, PowerMath.sysfsVoltageToMv(7400L));      // 串联双电芯 mV
        assertEquals(9000, PowerMath.sysfsVoltageToMv(9_000_000L)); // 串联双电芯 µV
        assertEquals(-1, PowerMath.sysfsVoltageToMv(0));
        assertEquals(-1, PowerMath.sysfsVoltageToMv(999L));
        assertEquals(-1, PowerMath.sysfsVoltageToMv(-5L));
        assertEquals(-1, PowerMath.sysfsVoltageToMv(12_500L));
    }

    @Test
    public void sysfsTempUnitHeuristics() {
        assertEquals(350, PowerMath.sysfsTempToTenths(350));      // 0.1°C
        assertEquals(350, PowerMath.sysfsTempToTenths(35_000L));  // m°C
        assertEquals(410, PowerMath.sysfsTempToTenths(410));      // 41.0°C
        assertEquals(Long.MIN_VALUE, PowerMath.sysfsTempToTenths(0));
        assertEquals(Long.MIN_VALUE, PowerMath.sysfsTempToTenths(-10));
    }

    @Test
    public void currentScaleCalibration() {
        // sysfs 用 mA 写入，官方值 µA → 差 1000 倍
        assertEquals(1000, PowerMath.detectCurrentScale(-1_500_000, -450));
        // 两边都是 µA
        assertEquals(1, PowerMath.detectCurrentScale(-1_500_000, -1_480_000));
        // 官方无数据时不下结论
        assertEquals(0, PowerMath.detectCurrentScale(Integer.MIN_VALUE, -450));
        assertEquals(0, PowerMath.detectCurrentScale(0, -450));
        assertEquals(0, PowerMath.detectCurrentScale(-1_500_000, 0));
    }

    @Test
    public void oplusCurrentIsRecognizedAsMilliamp() {
        assertTrue(PowerMath.isOplusFamily("OnePlus", "OnePlus"));
        assertTrue(PowerMath.isOplusFamily("OPPO", "OPPO"));
        assertTrue(PowerMath.isOplusFamily("realme", "realme"));
        assertFalse(PowerMath.isOplusFamily("Xiaomi", "Redmi"));

        // ColorOS 实测 CURRENT_NOW=-1318，表示充电 1.318A
        assertEquals(1000, PowerMath.inferCurrentScale(-1318, true));
        // 已经是 µA 的大数值不能再乘 1000
        assertEquals(1, PowerMath.inferCurrentScale(-1_318_000, true));
        assertEquals(1, PowerMath.inferCurrentScale(1_500_000, true));
        // 非 OPPO 系保持 AOSP 的 µA 约定
        assertEquals(1, PowerMath.inferCurrentScale(-1318, false));
        assertEquals(0, PowerMath.inferCurrentScale(0, true));
    }

    @Test
    public void currentScaleFromLongReference() {
        assertEquals(1000, PowerMath.detectCurrentScale(1_318_000L, 1318L));
        assertEquals(1, PowerMath.detectCurrentScale(1_318_000L, 1_318_000L));
        // 电荷计和电流符号可能相反，单位判断只看绝对值
        assertEquals(1000, PowerMath.detectCurrentScale(-1_318_000L, 1318L));
        assertEquals(1000, PowerMath.detectCurrentScale(1_318_000L, -1318L));
        assertEquals(0, PowerMath.detectCurrentScale(Long.MIN_VALUE, 1318L));
    }

    @Test
    public void batteryVoltageMustBePlausible() {
        assertTrue(PowerMath.isPlausibleBatteryMv(2_800));  // 低压边缘
        assertTrue(PowerMath.isPlausibleBatteryMv(4_200));  // 单电芯
        assertTrue(PowerMath.isPlausibleBatteryMv(7_400));  // 串联双电芯
        assertTrue(PowerMath.isPlausibleBatteryMv(12_000)); // 高压上限
        assertFalse(PowerMath.isPlausibleBatteryMv(4));     // 区间校验不做单位换算
        assertFalse(PowerMath.isPlausibleBatteryMv(0));
        assertFalse(PowerMath.isPlausibleBatteryMv(12_500));
    }

    @Test
    public void sanitizeVoltageFixesVoltsAndRejectsGarbage() {
        // 正常 mV 直接通过
        PowerMath.VoltageSample mv = PowerMath.sanitizeVoltage(4_200L);
        assertTrue(mv.isValid());
        assertEquals(4_200L, mv.mv);
        assertFalse(mv.convertedFromVolts);

        // ColorOS 返回的 4 实际是 4V，必须转成 4000mV
        PowerMath.VoltageSample volts = PowerMath.sanitizeVoltage(4L);
        assertTrue(volts.isValid());
        assertEquals(4_000L, volts.mv);
        assertTrue(volts.convertedFromVolts);

        // 0 / 负数 / 无效占位符直接拦截
        assertFalse(PowerMath.sanitizeVoltage(0L).isValid());
        assertFalse(PowerMath.sanitizeVoltage(-1L).isValid());
        assertEquals(-1L, PowerMath.sanitizeVoltage(-1L).mv);

        // 换算后仍越界：1V=1000mV、49V=49000mV、超大值
        assertFalse(PowerMath.sanitizeVoltage(1L).isValid());
        assertFalse(PowerMath.sanitizeVoltage(49L).isValid());
        assertFalse(PowerMath.sanitizeVoltage(999_999L).isValid());

        // 边界值
        assertTrue(PowerMath.sanitizeVoltage(2_000L).isValid());
        assertTrue(PowerMath.sanitizeVoltage(12_000L).isValid());
        assertFalse(PowerMath.sanitizeVoltage(12_001L).isValid());
    }

    @Test
    public void powerRequiresBothVoltageAndCurrent() {
        PowerMath.VoltageSample valid = PowerMath.sanitizeVoltage(4_200L);
        PowerMath.PowerSample power = PowerMath.computePower(valid, 2_000_000L);
        assertTrue(power.isValid());
        assertEquals(8.4, power.watt, EPS);

        // 电压无效时绝不能输出 0W
        PowerMath.PowerSample noVoltage =
                PowerMath.computePower(PowerMath.sanitizeVoltage(0L), 2_000_000L);
        assertFalse(noVoltage.isValid());
        assertTrue(Double.isNaN(noVoltage.watt));

        // 电流无效时同样不能输出 0W
        PowerMath.PowerSample noCurrent =
                PowerMath.computePower(valid, Long.MIN_VALUE);
        assertFalse(noCurrent.isValid());
        assertTrue(Double.isNaN(noCurrent.watt));

        // 电压有效、电流为 0 是真实读数，允许输出 0W
        PowerMath.PowerSample zeroCurrent = PowerMath.computePower(valid, 0L);
        assertTrue(zeroCurrent.isValid());
        assertEquals(0.0, zeroCurrent.watt, EPS);
    }

    @Test
    public void currentSignNormalization() {
        // 约定：充电为正
        assertEquals(1_800_000, PowerMath.normalizeCurrentUa(-1_800_000, PowerMath.STATUS_CHARGING, false));
        assertEquals(1_800_000, PowerMath.normalizeCurrentUa(1_800_000, PowerMath.STATUS_CHARGING, false));
        // 放电为负
        assertEquals(-500_000, PowerMath.normalizeCurrentUa(500_000, PowerMath.STATUS_DISCHARGING, false));
        assertEquals(-500_000, PowerMath.normalizeCurrentUa(-500_000, PowerMath.STATUS_DISCHARGING, false));
        // 手动反号（仅影响状态未知的读数；已知充放电状态一律按约定归正）
        assertEquals(123, PowerMath.normalizeCurrentUa(-123, PowerMath.STATUS_UNKNOWN, true));
        // 状态未知时保持原样
        assertEquals(-123, PowerMath.normalizeCurrentUa(-123, PowerMath.STATUS_UNKNOWN, false));
    }

    @Test
    public void sysfsStringParsing() {
        assertEquals(4_200_000L, SysfsSource.parseLeadingLong("4200000\n"));
        assertEquals(-450L, SysfsSource.parseLeadingLong("-450 mA"));
        assertEquals(350L, SysfsSource.parseLeadingLong(" 350 "));
        assertEquals(Long.MIN_VALUE, SysfsSource.parseLeadingLong("Charging"));
        assertEquals(Long.MIN_VALUE, SysfsSource.parseLeadingLong(""));
    }

    @Test
    public void ringKeepsOrderAndOverflows() {
        SampleRing ring = new SampleRing();
        for (int i = 0; i < 10; i++) {
            ring.add(1000L + i, 4.0 + i * 0.01, 1.0 + i, 30.0 + i,
                    i % 2 == 0 ? PowerMath.STATUS_CHARGING : PowerMath.STATUS_DISCHARGING,
                    50 + i);
        }
        assertEquals(10, ring.size());

        long[] ts = new long[8];
        float[] v = new float[8];
        float[] a = new float[8];
        float[] t = new float[8];
        int n = ring.copyRecent(ts, v, a, t);
        assertEquals(8, n);
        // 最近 8 条，时间正序：i = 2..9
        assertEquals(1002L, ts[0]);
        assertEquals(1009L, ts[7]);
        assertEquals(4.02, v[0], 1e-4);
        assertEquals(10.0, a[7], 1e-4);

        ring.clear();
        assertEquals(0, ring.size());
        assertTrue(ring.isEmpty());
    }

    @Test
    public void ringWrapsAroundAtCapacity() {
        SampleRing ring = new SampleRing();
        int total = SampleRing.CAPACITY + 5;
        for (int i = 0; i < total; i++) {
            ring.add(i, 4.0, 1.0, 30.0, PowerMath.STATUS_CHARGING, 60);
        }
        assertEquals(SampleRing.CAPACITY, ring.size());

        long[] ts = new long[SampleRing.CAPACITY];
        float[] v = new float[SampleRing.CAPACITY];
        float[] a = new float[SampleRing.CAPACITY];
        float[] t = new float[SampleRing.CAPACITY];
        int n = ring.copyRecent(ts, v, a, t);
        assertEquals(SampleRing.CAPACITY, n);
        assertEquals(5L, ts[0]);                       // 最旧的被覆盖
        assertEquals(total - 1, ts[SampleRing.CAPACITY - 1]);
        assertEquals(5L, ring.firstTs());
        assertEquals(total - 1, ring.lastTs());
    }

    @Test
    public void copyWindowDecimatesAndKeepsLatest() {
        SampleRing ring = new SampleRing();
        long base = 1_700_000_000_000L;
        for (int i = 0; i < 600; i++) {
            ring.add(base + i * 1000L, 4.0, 1.0, 30.0,
                    PowerMath.STATUS_CHARGING, 50);
        }

        long cutoff = base + 500_000L;
        long[] ts = new long[50];
        float[] v = new float[50];
        float[] a = new float[50];
        float[] t = new float[50];
        int n = ring.copyWindow(cutoff, ts, v, a, t);

        assertEquals(50, n);
        assertTrue(ts[0] >= cutoff);
        assertEquals(base + 599_000L, ts[49]);
        for (int i = 1; i < n; i++) {
            assertTrue(ts[i] > ts[i - 1]);
        }
    }

    @Test
    public void switchingWindowDoesNotConsumeRingData() {
        SampleRing ring = new SampleRing();
        long base = 1_700_000_000_000L;
        for (int i = 0; i < 700; i++) {
            ring.add(base + i * 1000L, 4.0, 1.0, 30.0,
                    PowerMath.STATUS_CHARGING, 50);
        }
        int before = ring.size();

        long[] shortTs = new long[40];
        float[] shortV = new float[40];
        float[] shortA = new float[40];
        float[] shortT = new float[40];
        ring.copyWindow(base + 500_000L, shortTs, shortV, shortA, shortT);

        // 时间窗只是“读”，不能把 Ring 里的旧数据删掉
        assertEquals(before, ring.size());

        long[] allTs = new long[700];
        float[] allV = new float[700];
        float[] allA = new float[700];
        float[] allT = new float[700];
        assertEquals(700, ring.copyWindow(0L, allTs, allV, allA, allT));
    }

    @Test
    public void officialChargeCounterDetectsMillaAmpHourUnit() {
        // 规范 µAh：设计 4600mAh、56% 时约 2500mAh
        assertEquals(2_581_000L,
                PowerMath.officialChargeCounterToUah(2_581_000, 56, 4600));
        // 个别 ROM 返回 mAh：同场景为 2581
        assertEquals(2_581_000L,
                PowerMath.officialChargeCounterToUah(2581, 56, 4600));
        // 缺少设计容量参照时按量级兜底
        assertEquals(4_400_000L,
                PowerMath.officialChargeCounterToUah(4_400_000, 50, -1));
        assertEquals(4_400_000L,
                PowerMath.officialChargeCounterToUah(4400, 50, -1));
        // 无效值
        assertEquals(-1L, PowerMath.officialChargeCounterToUah(0, 50, 4600));
        assertEquals(-1L, PowerMath.officialChargeCounterToUah(-1, 50, 4600));
        // 两种解释都与剩余电量不符时拒绝，避免猜错 1000 倍
        assertEquals(-1L, PowerMath.officialChargeCounterToUah(500, 1, 4600));
    }

    @Test
    public void officialChargeCounterRejectsZeroLevelFallback() {
        // 0% 时不能走量级兜底，否则 µAh 小值会被误乘 1000
        assertEquals(-1L, PowerMath.officialChargeCounterToUah(5_000, 0, 4600));
        assertEquals(-1L, PowerMath.officialChargeCounterToUah(15_000, 0, 4600));
    }

    @Test
    public void sysfsChargeCounterKeepsUahPrecision() {
        // µAh 原样返回，不经过 mAh 取整
        assertEquals(4_399_600L, PowerMath.sysfsChargeCounterToUah(4_399_600L, 5_400_000L));
        // mAh 机型放大 1000 倍
        assertEquals(4_400_000L, PowerMath.sysfsChargeCounterToUah(4400L, 5_400_000L));
        // 低电量 µAh 被误按 mAh 解释时，超出合理上限应拒绝
        assertEquals(-1L, PowerMath.sysfsChargeCounterToUah(15_000L, 5_400_000L));
        assertEquals(-1L, PowerMath.sysfsChargeCounterToUah(0L, 5_400_000L));
        assertEquals(-1L, PowerMath.sysfsChargeCounterToUah(-1L, 5_400_000L));
    }

    @Test
    public void chargeNodeUnitIsSniffed() {
        // 内核多数给 µAh
        assertEquals(4400, PowerMath.chargeToMah(4_400_000L));
        assertEquals(3800, PowerMath.chargeToMah(3_800_000L));
        // 少数机型直接给 mAh
        assertEquals(4400, PowerMath.chargeToMah(4400L));
        // 无效值
        assertEquals(-1, PowerMath.chargeToMah(-1L));
        assertEquals(-1, PowerMath.chargeToMah(0L));
        assertEquals(-1, PowerMath.chargeToMah(50L));
    }
}
