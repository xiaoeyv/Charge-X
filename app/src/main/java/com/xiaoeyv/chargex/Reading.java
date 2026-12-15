package com.xiaoeyv.chargex;

/** 一次采样结果（可变对象，采样循环中复用，避免每秒产生垃圾） */
public final class Reading {

    public long timeMs;
    /** 单调时钟 ms（elapsedRealtime），用于健康度积分；无效时为 -1 */
    public long elapsedMs = -1L;
    /** 电压 V；首帧前为 NaN，绝不编造 0 */
    public double volt = Double.NaN;
    /** 电流 A，约定：充电为正、放电为负；无效时 NaN */
    public double amp = Double.NaN;
    /** 温度 °C，无效时 NaN */
    public double tempC = Double.NaN;

    public int status = PowerMath.STATUS_UNKNOWN;
    public int plugged;
    public int health;
    public int level = -1;

    /** 本帧是否用到了 sysfs 直读 */
    public boolean sysfs;
    /** 电荷计 µAh；无效 Long.MIN_VALUE。用于跨断档补算健康度积分 */
    public long chargeUah = Long.MIN_VALUE;
    /** 原始电流 µA（未做符号归一，便于核对硬件约定） */
    public long rawCurUa = Integer.MIN_VALUE;
    public long rawVoltMv = -1;
    public long rawTempTenths = Long.MIN_VALUE;

    public double powerW() {
        if (Double.isNaN(volt) || Double.isNaN(amp)) return Double.NaN;
        return volt * amp;
    }

    public void copyFrom(Reading o) {
        timeMs = o.timeMs;
        elapsedMs = o.elapsedMs;
        volt = o.volt;
        amp = o.amp;
        tempC = o.tempC;
        status = o.status;
        plugged = o.plugged;
        health = o.health;
        level = o.level;
        sysfs = o.sysfs;
        chargeUah = o.chargeUah;
        rawCurUa = o.rawCurUa;
        rawVoltMv = o.rawVoltMv;
        rawTempTenths = o.rawTempTenths;
    }
}
