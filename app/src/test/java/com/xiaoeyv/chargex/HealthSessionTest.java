package com.xiaoeyv.chargex;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HealthSessionTest {

    private static final long T0 = 1_700_000_000_000L;

    /**
     * 2A 恒流、每分钟涨 1%：1% 对应 2A×60s = 33.33mAh，满容量约 3333mAh。
     * 从 40% 充到 65%，跨 25 个百分点，只产出一次估计（够 20% 就重置锚点）。
     */
    @Test
    public void measuresCapacityFromContinuousCharge() {
        HealthSession s = new HealthSession();
        int last = -1;
        for (int i = 0; i <= 1500; i++) {
            int level = 40 + i / 60;
            int est = s.onSample(T0 + i * 1000L, 2.0, level, true);
            if (est > 0) last = est;
        }
        assertTrue("应算出约 3333mAh，实际 " + last, last > 3200 && last < 3450);
        assertEquals(1, s.estimateCount());
    }

    @Test
    public void doesNotDoubleCountSameSegment() {
        HealthSession s = new HealthSession();
        int calls = 0;
        for (int i = 0; i <= 1680; i++) {
            int level = 40 + i / 60;   // 40% → 68%
            if (s.onSample(T0 + i * 1000L, 2.0, level, true) > 0) calls++;
        }
        // 40→60 产出一次；60→68 不够 20 个点，不会再算
        assertEquals(1, calls);
        assertTrue(s.averageMah() > 3200 && s.averageMah() < 3450);
    }

    @Test
    public void restartAfterLongGap() {
        HealthSession s = new HealthSession();
        s.onSample(T0, 2.0, 50, true);
        for (int i = 1; i <= 100; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 51, true);
        }
        // 断档 5 分钟后继续：累计必须清零重来，否则会把断档期间的电算成 0
        int est = s.onSample(T0 + 100_000L + 300_000L, 2.0, 51, true);
        assertEquals(-1, est);
        assertEquals(0, s.progressMah());
    }

    @Test
    public void chargeCounterCoversLongGap() {
        HealthSession s = new HealthSession();
        // 50% 锚定，电荷计 2500mAh
        s.onSample(T0, 2.0, 50, true, 2_500_000L);
        // 5 分钟断档：按 2A 补进 166.7mAh，电量涨到 53%
        s.onSample(T0 + 300_000L, 2.0, 53, true, 2_666_667L);
        assertTrue("断档应由电荷计补算，不能清零", s.progressMah() > 150);

        // 后续继续充到 70%，应能产出一次估计
        int last = -1;
        for (int i = 1; i <= 17; i++) {
            long charge = 2_666_667L + i * 33_333L;
            int est = s.onSample(T0 + 300_000L + i * 60_000L, 2.0, 53 + i, true, charge);
            if (est > 0) last = est;
        }
        assertTrue("跨断档后应算出容量，实际 " + last, last > 0);
    }

    @Test
    public void chargeCounterCoversGapWithFourPercentRise() {
        HealthSession s = new HealthSession();
        s.onSample(T0, 2.0, 50, true, 2_500_000L);
        // 断档 5 分钟电量涨 4 个点（超过 JUMP_THRESHOLD），电荷计证明是真实充电，不能清空
        s.onSample(T0 + 300_000L, 2.0, 54, true, 2_666_667L);
        assertTrue("涨超 3 个点的断档也应由电荷计补算", s.progressMah() > 150);
    }

    @Test
    public void chargeCounterExplainsSmallLevelJump() {
        HealthSession s = new HealthSession();
        s.onSample(T0, 2.0, 50, true, 2_500_000L);
        // 单帧电量跳 4 个点，电荷计显示充入 166.7mAh（约 4167mAh 满容量），应视为真实充电
        int est = s.onSample(T0 + 1_000L, 2.0, 54, true, 2_666_667L);
        assertEquals(-1, est);
        assertTrue("4 个点的真实跳变不应清掉累计", s.progressMah() > 150);
    }

    @Test
    public void chargeCounterExplainsLevelJump() {
        HealthSession s = new HealthSession();
        s.onSample(T0, 2.0, 50, true, 2_500_000L);
        // 电量跳到 67%，但电荷计显示确实充进 1833mAh，应视为真实快充而非校准跳变
        int est = s.onSample(T0 + 1_000L, 2.0, 67, true, 4_333_333L);
        assertEquals(-1, est);
        assertTrue("合理跳变不应清掉累计", s.progressMah() > 1500);

        // 再涨 3 个点即可凑够 20% 窗口
        int last = -1;
        for (int i = 1; i <= 3; i++) {
            long charge = 4_333_333L + i * 100_000L;
            int r = s.onSample(T0 + 1_000L + i * 60_000L, 2.0, 67 + i, true, charge);
            if (r > 0) last = r;
        }
        assertTrue("跳变后应继续出结果，实际 " + last, last > 0);
    }

    @Test
    public void dischargeResetsAnchor() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 300; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 60, true);
        }
        assertTrue(s.addedMah() > 0);
        // 拔线放电：电量掉了，之前的累计不再可信
        s.onSample(T0 + 301_000L, -1.5, 58, false);
        assertEquals(-1, s.onSample(T0 + 302_000L, 2.0, 58, true));
        assertEquals(0, s.progressMah());
    }

    @Test
    public void shortCurrentDipKeepsSession() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 60; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 50, true);
        }
        double before = s.addedMah();
        // 5 秒钟电流掉到 0（充电器协商中），不应该作废
        for (int i = 61; i <= 66; i++) {
            assertEquals(-1, s.onSample(T0 + i * 1000L, 0.0, 50, true));
        }
        s.onSample(T0 + 67_000L, 2.0, 50, true);
        assertTrue(s.addedMah() > before);
    }

    @Test
    public void levelDropRestartsAccumulation() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 120; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 70, true);
        }
        assertTrue(s.addedMah() > 0);
        s.onSample(T0 + 121_000L, 2.0, 69, true); // 电量计回跳 1%
        assertEquals(0, s.progressMah());
        assertEquals(69, s.anchorLevel());
    }

    @Test
    public void levelDropBelowTrustedRangeClearsAnchor() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 120; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 50, true);
        }
        assertTrue(s.addedMah() > 0);
        s.onSample(T0 + 121_000L, 2.0, 10, true); // 低 SOC 非线性区，不能重锚
        assertEquals(-1, s.anchorLevel());
        assertEquals(0, s.progressMah());
    }

    /**
     * 电量计校准跳变：系统偶尔把 50 直接报成 55（重新校准），
     * 这 5 个百分点不是充出来的，必须整段作废，否则容量直接被低估。
     */
    @Test
    public void levelJumpDiscardsAccumulation() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 300; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 50, true);
        }
        assertTrue(s.addedMah() > 0);
        s.onSample(T0 + 301_000L, 2.0, 55, true);
        assertEquals(0, s.progressMah());
        assertEquals(55, s.anchorLevel());
    }

    /** 低电量段 SOC 受电压回弹影响会虚高，不能拿来当锚点 */
    @Test
    public void anchorSkippedOutsideTrustedRange() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 600; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 10, true);
        }
        assertEquals(-1, s.anchorLevel());
        assertEquals(0, s.progressMah());
    }

    /**
     * 一次离谱的估计不能污染整体结论 —— 这正是之前从 64% 掉到 41% 的机制：
     * 电量计跳变算出一个 1/3 的值，简单平均直接把它固化进去了。
     */
    @Test
    public void outlierEstimateIsTrimmed() {
        HealthSession s = new HealthSession();
        long ts = T0;
        for (int c = 0; c < 5; c++) {
            for (int i = 0; i <= 1200; i++) {
                s.onSample(ts + i * 1000L, 2.0, 25 + i / 60, true);
            }
            ts += 1_200_000L;
            s.onSample(ts, -1.0, 25, false);   // 模拟放回 25%
            ts += 1000L;
        }
        assertEquals(5, s.estimateCount());
        int before = s.averageMah();
        assertTrue("均值应约 3333，实际 " + before, before > 3200 && before < 3450);

        // 第 6 次：电流只有 0.2A 却同样涨了 20%，会算出 333mAh 的离谱值
        for (int i = 0; i <= 1200; i++) {
            s.onSample(ts + i * 1000L, 0.2, 25 + i / 60, true);
        }
        assertEquals("离群值必须被剔除，均值不能动", before, s.averageMah());
        assertEquals(5, s.estimateCount());
    }

    @Test
    public void ignoresInvalidLevelAndNanCurrent() {
        HealthSession s = new HealthSession();
        assertEquals(-1, s.onSample(T0, 2.0, -1, true));
        assertEquals(-1, s.onSample(T0 + 1000L, Double.NaN, 50, true));
        assertEquals(-1, s.onSample(T0 + 2000L, 1.0, 50, false));
    }

    @Test
    public void resetClearsEverything() {
        HealthSession s = new HealthSession();
        for (int i = 0; i <= 120; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 50, true);
        }
        s.reset();
        assertEquals(0, s.progressMah());
        assertEquals(-1, s.anchorLevel());
        assertEquals(-1, s.averageMah());
    }

    @Test
    public void restoreKeepsSessionState() {
        HealthSession s = new HealthSession();
        s.restore(64, 120.0, T0, 0, 0.0, -1);
        assertEquals(64, s.anchorLevel());
        assertEquals(120, s.progressMah());
        assertTrue(s.progressLevelDelta(70) == 6);
    }

    /** 升级前存的是"次数 + 总和"，要能反推成一个可用样本，别让老用户从零开始 */
    @Test
    public void restoreRebuildsEstimateFromLegacyAverage() {
        HealthSession s = new HealthSession();
        s.restore(64, 0.0, T0, 3, 9600.0, -1);
        assertEquals(1, s.estimateCount());
        assertEquals(3200, s.averageMah());
    }

    @Test
    public void confidenceStartsAtZeroAndGrowsWithStableSamples() {
        HealthSession s = new HealthSession();
        assertEquals(0f, s.confidence(), 0.0001f);

        long ts = T0;
        for (int c = 0; c < 5; c++) {
            for (int i = 0; i <= 1200; i++) {
                s.onSample(ts + i * 1000L, 2.0, 30 + i / 60, true);
            }
            ts += 1_200_000L;
            s.onSample(ts, -1.0, 30, false); // 放电回 30%，准备下一段
            ts += 1000L;
        }

        assertEquals(5, s.estimateCount());
        assertTrue("稳定样本的置信度应明显高于单样本", s.confidence() > 0.7f);
        assertTrue(s.averageMah() > 3200 && s.averageMah() < 3450);
    }

    @Test
    public void lowQualityEstimateHasLessInfluence() {
        HealthSession s = new HealthSession();
        long ts = T0;

        // 高质量：2A 充 20 分钟，充入约 667mAh，估计约 3333mAh
        for (int i = 0; i <= 1200; i++) {
            s.onSample(ts + i * 1000L, 2.0, 30 + i / 60, true);
        }
        ts += 1_200_000L;

        // 低质量：0.2A 充 20 分钟，只充入约 67mAh，单次估计约 334mAh
        for (int i = 0; i <= 1200; i++) {
            s.onSample(ts + i * 1000L, 0.2, 50 + i / 60, true);
        }

        assertEquals(2, s.estimateCount());
        // 简单平均会被拉到约 1834；质量加权后仍应明显靠近高质量样本
        assertTrue("低质量样本不应把均值拖到简单平均附近",
                s.averageMah() > 2500 && s.averageMah() < 3000);
    }

    @Test
    public void longUnplugResetsSessionEvenWhenSamplingContinues() {
        HealthSession s = new HealthSession();
        s.onSample(T0, 2.0, 50, true);
        for (int i = 1; i <= 100; i++) {
            s.onSample(T0 + i * 1000L, 2.0, 51, true);
        }
        assertTrue(s.addedMah() > 0);

        // 拔线 5 分钟，期间服务仍在采样放电，但会话时钟不能被非充电帧推进
        for (int i = 1; i <= 300; i++) {
            s.onSample(T0 + 100_000L + i * 1000L, -1.0, 50, false);
        }
        assertEquals(-1, s.onSample(T0 + 401_000L, 2.0, 50, true));
        assertEquals(0, s.progressMah());
    }

    @Test
    public void longUnplugResetsSessionEvenWithChargeCounter() {
        HealthSession s = new HealthSession();
        s.onSample(T0, 2.0, 50, true, 2_500_000L);
        long charge = 2_500_000L;
        for (int i = 1; i <= 100; i++) {
            charge += 556L;
            s.onSample(T0 + i * 1000L, 2.0, 51, true, charge);
        }
        assertTrue(s.addedMah() > 0);

        // 拔线 5 分钟，电荷计随放电下降
        long t = T0 + 100_000L;
        for (int i = 1; i <= 300; i++) {
            charge -= 556L;
            s.onSample(t + i * 1000L, -1.0, 50, false, charge);
        }
        assertEquals(-1, s.onSample(t + 301_000L, 2.0, 50, true, charge + 1000L));
        assertEquals(0, s.progressMah());
        assertEquals(50, s.anchorLevel());
    }

    @Test
    public void stuckChargeCounterFallsBackToCurrentIntegration() {
        HealthSession s = new HealthSession();
        int last = -1;
        // 电荷计卡在 2500mAh 不动，但 2A 恒流把电量从 50% 充到 70%
        for (int i = 0; i <= 1200; i++) {
            int est = s.onSample(T0 + i * 1000L, 2.0, 50 + i / 60, true, 2_500_000L);
            if (est > 0) last = est;
        }
        assertTrue("卡死电荷计应回退电流积分，实际 " + last, last > 3000 && last < 3400);
    }

    @Test
    public void restoreWithSamplesKeepsWeightsAndConfidence() {
        HealthSession s = new HealthSession();
        s.restoreWithSamples(64, 100.0, T0,
                new int[]{3200, 3400, 3600}, new double[]{1.0, 0.8, 0.6}, 3600);
        assertEquals(3, s.estimateCount());
        assertEquals(3367, s.averageMah());
        assertTrue(s.confidence() > 0.3f);
        assertEquals(100, s.progressMah());
    }
}
