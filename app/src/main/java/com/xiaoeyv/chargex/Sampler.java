package com.xiaoeyv.chargex;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

import com.xiaoeyv.chargex.state.DeviceInfoProbe;

/**
 * 双通道采样聚合：sysfs 优先（秒级实时），官方 API 兜底/校准。
 */
public final class Sampler {

    private final Context app;
    private final BatterySource bat;
    private final SysfsSource sysfs;
    private final Reading reading = new Reading();

    /** sysfs 电流单位倍率：1=µA，1000=mA（由官方值或电荷计校准） */
    private int currentScale = 1;
    /**
     * 只有校准成功后才按 currentScale 解释 sysfs 电流。
     * 官方 CURRENT_NOW 不可用、电荷计又校不出来时，宁可显示“无数据”，
     * 也不能默认按 µA 解释 mA 节点（会静默缩小 1000 倍）。
     */
    private boolean currentUnitKnown;
    /** 官方 CURRENT_NOW 的单位倍率：AOSP 是 µA，OPPO 系实测是 mA */
    private int officialCurrentScale = 1;
    private boolean officialUnitCalibrated;
    private final boolean oplusFamily;
    /** 约 20 秒电荷计窗口，过滤单次抖动和拔插瞬态 */
    private static final int CAL_WINDOW = 20;
    private final long[] calChargeUah = new long[CAL_WINDOW];
    private final long[] calMono = new long[CAL_WINDOW];
    private int calSize;
    private int calNext;
    private int calPlugged = Integer.MIN_VALUE;
    private long calSuppressUntil;
    private int officialScaleCandidate;
    private int officialScaleVotes;
    private int sysfsScaleCandidate;
    private int sysfsScaleVotes;
    private int tick;

    /** 电池健康用的静态信息，只在构造时读一次（这些节点不会每秒变化） */
    private int designMah = -1;
    private int fullMah = -1;
    private int cycleCount = -1;

    /**
     * @param initial 已探测好的设备静态信息；由 DeviceProbeCoordinator 提供，Sampler 不再自行探测。
     */
    public Sampler(Context ctx, DeviceInfo initial) {
        this.app = ctx.getApplicationContext();
        this.bat = new BatterySource(app);
        this.sysfs = SysfsSource.detect();
        this.oplusFamily = PowerMath.isOplusFamily(Build.MANUFACTURER, Build.BRAND);
        if (initial != null) {
            designMah = initial.designMah;
            fullMah = initial.fullMah;
            cycleCount = initial.cycles;
        }
    }

    /** 兼容旧调用；真正实现只有 {@link DeviceInfoProbe} 一份。 */
    @Deprecated
    public static DeviceInfo probeDevice(Context ctx, BatterySource bat) {
        return DeviceInfoProbe.probe(ctx, bat).info;
    }

    public int designMah() {
        return designMah;
    }

    public int fullMah() {
        return fullMah;
    }

    public int cycleCount() {
        return cycleCount;
    }

    public void onBatteryIntent(Intent i) {
        bat.set(i);
    }

    public BatterySource battery() {
        return bat;
    }

    public boolean sysfsAvailable() {
        return sysfs != null;
    }

    public String sysfsPath() {
        return sysfs == null ? "-" : sysfs.path();
    }

    /** 官方电荷计换算为 µAh；兼容个别 ROM 以 mAh 上报。 */
    private long officialChargeUah() {
        int raw = bat.chargeCounterUah();
        if (PowerMath.isInvalid(raw)) return -1L;
        return PowerMath.officialChargeCounterToUah(raw, bat.level(), designMah);
    }

    /** 电荷计 µAh：优先 BatteryManager，失败时试 sysfs charge_counter。 */
    private long readChargeUah() {
        long official = officialChargeUah();
        if (official > 0L) return official;
        if (sysfs != null) {
            long maxUah = designMah > 0 ? designMah * 1200L : 0L;
            long uah = PowerMath.sysfsChargeCounterToUah(
                    sysfs.readLong(SysfsSource.NODE_CHARGE_COUNTER), maxUah);
            if (uah > 0L) return uah;
        }
        return Long.MIN_VALUE;
    }

    private void resetChargeCalibration() {
        calSize = 0;
        calNext = 0;
    }

    /**
     * 用约 20 秒滑动窗口估计电流：
     * ΔµAh × 3_600_000 / Δms = µA。
     *
     * 拔插后 5 秒内不采样，过滤充电器切换的瞬态；单次电荷计跳变超过
     * 设计容量 10% 时直接重建窗口，避免把电量计归零/跳变当成真实电流。
     *
     * @return µA；样本不足、窗口跨度过大或数据跳变时返回 Long.MIN_VALUE
     */
    private long inferCurrentFromChargeCounter(long mono, int plugged) {
        if (plugged != calPlugged) {
            calPlugged = plugged;
            resetChargeCalibration();
            calSuppressUntil = mono + 5_000L;
            officialScaleCandidate = 0;
            officialScaleVotes = 0;
            sysfsScaleCandidate = 0;
            sysfsScaleVotes = 0;
            return Long.MIN_VALUE;
        }
        if (mono < calSuppressUntil) return Long.MIN_VALUE;

        long chargeUah = officialChargeUah();
        if (chargeUah <= 0L) {
            resetChargeCalibration();
            return Long.MIN_VALUE;
        }

        if (calSize > 0) {
            int prev = (calNext - 1 + CAL_WINDOW) % CAL_WINDOW;
            long dq = chargeUah - calChargeUah[prev];
            long maxJump = designMah > 0 ? designMah * 1_000L / 10L : 500_000L;
            if (Math.abs(dq) > maxJump) {
                resetChargeCalibration();
                return Long.MIN_VALUE;
            }
        }

        calChargeUah[calNext] = chargeUah;
        calMono[calNext] = mono;
        calNext = (calNext + 1) % CAL_WINDOW;
        if (calSize < CAL_WINDOW) calSize++;

        if (calSize < 2) return Long.MIN_VALUE;
        int oldest = (calNext - calSize + CAL_WINDOW) % CAL_WINDOW;
        long dt = mono - calMono[oldest];
        if (dt < 10_000L) return Long.MIN_VALUE;
        if (dt > 45_000L) {
            resetChargeCalibration();
            return Long.MIN_VALUE;
        }

        double inferredUa = (chargeUah - calChargeUah[oldest]) * 3_600_000.0 / dt;
        if (Math.abs(inferredUa) < 10_000
                || Math.abs(inferredUa) >= Integer.MAX_VALUE) {
            return Long.MIN_VALUE;
        }
        return Math.round(inferredUa);
    }

    /**
     * 品牌/幅度只在尚未校准时做默认；电荷计共识会覆盖它。
     * 30A 是“单位误判放大成几十万 mA”的防呆上限，不代表正常持续电流。
     */
    private long scaleOfficialCurrent(int raw) {
        if (!officialUnitCalibrated) {
            int scale = PowerMath.inferCurrentScale(raw, oplusFamily);
            if (scale != 0) officialCurrentScale = scale;
        }
        long scaled = raw * (long) officialCurrentScale;
        if (Math.abs(scaled) > 30_000_000L) {
            officialCurrentScale = 1;
            officialUnitCalibrated = true;
            return raw;
        }
        return scaled;
    }

    /** 电荷计窗口连续两次给出同一倍率才生效，单次尖峰不覆盖当前单位。 */
    private void calibrateOfficialCurrent(long inferredUa, int raw) {
        int s = PowerMath.detectCurrentScale(inferredUa, raw);
        if (s == 0) return;
        if (s == officialScaleCandidate) {
            officialScaleVotes++;
        } else {
            officialScaleCandidate = s;
            officialScaleVotes = 1;
        }
        if (officialScaleVotes >= 2) {
            officialCurrentScale = s;
            officialUnitCalibrated = true;
        }
    }

    /** sysfs 电流同样用连续两次共识校准，品牌默认值可被纠正。 */
    private void calibrateSysfsCurrent(long inferredUa, long raw) {
        int s = PowerMath.detectCurrentScale(inferredUa, raw);
        if (s == 0) return;
        if (s == sysfsScaleCandidate) {
            sysfsScaleVotes++;
        } else {
            sysfsScaleCandidate = s;
            sysfsScaleVotes = 1;
        }
        if (sysfsScaleVotes >= 2) {
            currentScale = s;
            currentUnitKnown = true;
        }
    }

    public Reading sample() {
        long now = System.currentTimeMillis();
        long mono = SystemClock.elapsedRealtime();
        // 粘性广播由系统广播驱动；这里兜底定期刷新，防止个别机型不回调
        if ((tick++ % 5) == 0) bat.refresh(app);

        int plugged = bat.plugged();
        int status = bat.status();
        PowerMath.VoltageSample officialVoltage =
                PowerMath.sanitizeVoltage(bat.voltageMv());
        long mv = officialVoltage.isValid() ? officialVoltage.mv : -1L;
        long tenths = bat.tempTenths();
        int curRaw = bat.currentNowUa();
        if (PowerMath.isInvalid(curRaw) || curRaw == 0) {
            int avg = bat.currentAverageUa();
            if (!PowerMath.isInvalid(avg)) curRaw = avg;
        }
        boolean officialValid = !PowerMath.isInvalid(curRaw) && curRaw != 0;
        long inferredUa = inferCurrentFromChargeCounter(mono, plugged);
        if (officialValid && inferredUa != Long.MIN_VALUE) {
            calibrateOfficialCurrent(inferredUa, curRaw);
        }
        long officialUa = officialValid ? scaleOfficialCurrent(curRaw) : Long.MIN_VALUE;
        long curUa = officialUa;
        boolean usedSysfs = false;

        if (sysfs != null) {
            long v = PowerMath.sysfsVoltageToMv(sysfs.readLong(SysfsSource.NODE_VOLTAGE));
            if (v > 0) {
                mv = v;
                usedSysfs = true;
            }
            long t = PowerMath.sysfsTempToTenths(sysfs.readLong(SysfsSource.NODE_TEMP));
            if (t != Long.MIN_VALUE) {
                tenths = t;
                usedSysfs = true;
            }
            long c = sysfs.readLong(SysfsSource.NODE_CURRENT);
            if (c == 0L || c == Long.MIN_VALUE) {
                long avg = sysfs.readLong(SysfsSource.NODE_CURRENT_AVG);
                if (avg != 0L && avg != Long.MIN_VALUE) c = avg;
            }
            if (c != Long.MIN_VALUE) {
                usedSysfs = true;
                if (c != 0) {
                    if (inferredUa != Long.MIN_VALUE) {
                        calibrateSysfsCurrent(inferredUa, c);
                    }
                    int s = PowerMath.detectCurrentScale(officialUa, c);
                    if (s != 0) {
                        currentScale = s;
                        currentUnitKnown = true;
                    }
                    if (currentUnitKnown) {
                        curUa = c * currentScale;
                    } else if (!officialValid) {
                        // 单位未知且没有官方值：不猜，交给 UI 显示“无数据”
                        curUa = Long.MIN_VALUE;
                    }
                    // officialValid 且单位未知时保留官方电流，避免把唯一可用值丢掉
                }
            }
        }

        // 官方和 sysfs 都不可用时，充电状态下用电荷计窗口兜底
        if (curUa == Long.MIN_VALUE && inferredUa != Long.MIN_VALUE
                && status == PowerMath.STATUS_CHARGING) {
            curUa = Math.abs(inferredUa);
        }

        // 合理性校验：手机任何时刻功率都不会超过 300W，超了说明 sysfs 单位是 mA
        if (curUa != Long.MIN_VALUE && mv > 0 && currentScale == 1 && currentUnitKnown) {
            double w = Math.abs(PowerMath.watt(mv, curUa));
            if (w > 300) {
                currentScale = 1000;
                curUa = Math.round(curUa / 1000.0);
            }
        }

        long normUa = curUa == Long.MIN_VALUE
                ? Long.MIN_VALUE
                : PowerMath.normalizeCurrentUa(curUa, status, false);
        // 拔掉充电器后一律按放电处理：部分 ROM 的 current_now 是绝对值，符号不可信
        normUa = PowerMath.forceDischargeWhenUnplugged(normUa, plugged, status);

        reading.timeMs = now;
        reading.elapsedMs = mono;
        reading.volt = mv > 0 ? PowerMath.mvToVolt(mv) : Double.NaN;
        reading.amp = normUa == Long.MIN_VALUE ? Double.NaN : PowerMath.uaToAmp(normUa);
        reading.tempC = tenths == Long.MIN_VALUE ? Double.NaN : PowerMath.tenthsToCelsius(tenths);
        reading.status = status;
        reading.plugged = plugged;
        reading.health = bat.health();
        reading.level = bat.level();
        reading.sysfs = usedSysfs;
        reading.chargeUah = readChargeUah();
        reading.rawCurUa = curUa;
        reading.rawVoltMv = mv;
        reading.rawTempTenths = tenths;

        return reading;
    }

}
