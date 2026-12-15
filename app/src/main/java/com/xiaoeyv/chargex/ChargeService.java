package com.xiaoeyv.chargex;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import com.xiaoeyv.chargex.navigation.AppNavigator;
import com.xiaoeyv.chargex.policy.ChargeStatePolicy;
import com.xiaoeyv.chargex.state.AppContainer;
import com.xiaoeyv.chargex.state.ChargeRepository;
import com.xiaoeyv.chargex.state.DeviceInfoProbe;
import com.xiaoeyv.chargex.widget.ChargeWidgetUpdater;

/**
 * 前台服务：1 秒一次采样，锁屏/切后台不断。通知栏同步显示实时读数。
 */
public class ChargeService extends Service {

    public static final String ACTION_STOP = "com.xiaoeyv.chargex.action.STOP";

    private static final String TAG = "ChargeService";
    private static final String CHANNEL_ID = "charge_monitor";
    private static final int NOTIF_ID = 0x1001;
    private static final long SAMPLE_INTERVAL_MS = 1000L;
    /** 采样在跑就续期；服务异常退出时最多多耗 10 分钟电 */
    private static final long WAKELOCK_TIMEOUT_MS = 10 * 60 * 1000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private AppContainer container;
    private ChargeRepository repository;
    private volatile HandlerThread sampleThread;
    private volatile Handler sampleHandler;
    private volatile Sampler sampler;
    private volatile PowerManager.WakeLock wakeLock;
    private BroadcastReceiver batteryReceiver;

    /**
     * 采样线程：sysfs 是文件 IO，不能放在主线程。
     * 这里只负责读，读到的快照 post 回主线程发布。
     */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            try {
                if (sampler == null) return;
                PowerManager.WakeLock lock = wakeLock;
                if (lock != null && !lock.isHeld()) {
                    try {
                        lock.acquire(WAKELOCK_TIMEOUT_MS);
                    } catch (Exception ignored) {
                    }
                }
                Reading r = sampler.sample();
                Reading snap = new Reading();
                snap.copyFrom(r);
                mainHandler.post(() -> publish(snap));
            } catch (RuntimeException e) {
                Log.w(TAG, "sampling failed", e);
            } finally {
                Handler h = sampleHandler;
                if (h != null) h.postDelayed(this, SAMPLE_INTERVAL_MS);
            }
        }
    };

    /** 主线程发布：更新仓库、健康度与通知，避免 UI 读到半帧数据 */
    private void publish(Reading snap) {
        repository.publish(snap);
        container.health().onSample(snap.timeMs, snap.elapsedMs, snap.amp, snap.level,
                ChargeStatePolicy.isCharging(snap.status), snap.health, snap.tempC,
                snap.chargeUah);
        updateNotification(snap);
        ChargeWidgetUpdater.onSample(this, snap, repository.isRunning());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        container = ChargeXApp.from(this).container();
        repository = container.repository();
        createChannel();

        // 设备探测涉及 sysfs / PowerProfile，放在采样线程，不能拖主线程。
        sampleThread = new HandlerThread("charge-sampler");
        sampleThread.start();
        sampleHandler = new Handler(sampleThread.getLooper());
        sampleHandler.post(this::initSampler);

        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Sampler s = sampler;
                if (s != null) s.onBatteryIntent(intent);
            }
        };
        registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "charge:sampling");
            wakeLock.setReferenceCounted(false);
            try {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            } catch (Exception ignored) {
            }
        }
    }

    /** 在采样线程复用已缓存的设备探测结果，避免 Activity 与 Service 重复探测。 */
    private void initSampler() {
        if (sampleThread == null || container == null) return;
        Sampler s;
        try {
            DeviceInfoProbe.Result dev = container.deviceProbe().ensure();
            s = new Sampler(this, dev.info);
        } catch (RuntimeException e) {
            Log.e(TAG, "sampler init failed", e);
            return;
        }
        sampler = s;
        mainHandler.post(() -> {
            if (sampleThread == null) return;
            repository.setSourcePath(s.sysfsPath());
            if (repository.isRunning() && sampleHandler != null) {
                sampleHandler.removeCallbacks(tick);
                sampleHandler.post(tick);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 首帧还没有读数，先给个"等待"文案，避免通知栏闪现 0.000V
        startForeground(NOTIF_ID, buildNotification(null));
        repository.setRunning(true);
        ChargeWidgetUpdater.onRunning(this, repository.latest(), true);
        Sampler s = sampler;
        if (s != null) {
            repository.setSource(s.sysfsAvailable() ? "sysfs" : "BatteryManager");
            if (sampleHandler != null) {
                sampleHandler.removeCallbacks(tick);
                sampleHandler.post(tick);
            }
        }
        // sampler 还没初始化时，initSampler() 完成后会负责启动第一次 tick
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (sampleHandler != null) {
            sampleHandler.removeCallbacksAndMessages(null);
            sampleHandler = null;
        }
        if (sampleThread != null) {
            sampleThread.quitSafely();
            sampleThread = null;
        }
        repository.setRunning(false);
        ChargeWidgetUpdater.onRunning(this, repository.latest(), false);
        if (batteryReceiver != null) {
            try {
                unregisterReceiver(batteryReceiver);
            } catch (Exception ignored) {
            }
            batteryReceiver = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(getString(R.string.channel_desc));
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(Reading r) {
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_charge)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(summary(r))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openAppIntent());

        // 通知栏不显示进度条：|功率|/150W 的刻度既不是电量也不是充满进度，
        // 容易被误读成“电池快没电了”。实时读数交给 contentText 表达。
        return b.build();
    }

    private void updateNotification(Reading r) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.notify(NOTIF_ID, buildNotification(r));
        } catch (Exception ignored) {
        }
    }

    private String summary(Reading r) {
        if (r == null) return getString(R.string.notif_waiting);
        StringBuilder sb = new StringBuilder();
        // 通知栏保留符号：充电为正、放电为负
        sb.append(fmtOrDash(r.volt, 3)).append("V  ")
                .append(fmtOrDash(r.amp, 3)).append("A  ")
                .append(fmtOrDash(r.powerW(), 2)).append("W");
        if (!Double.isNaN(r.tempC)) {
            sb.append("  ").append(PowerMath.fmt(r.tempC, 1)).append("°C");
        }
        return sb.toString();
    }

    private static String fmtOrDash(double value, int digits) {
        return Double.isNaN(value) ? "--" : PowerMath.fmt(value, digits);
    }

    private PendingIntent openAppIntent() {
        return AppNavigator.openApp(this);
    }

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, ChargeService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, ChargeService.class));
    }
}
