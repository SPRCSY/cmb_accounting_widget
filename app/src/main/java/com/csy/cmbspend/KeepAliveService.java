package com.csy.cmbspend;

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
import android.os.IBinder;
import android.util.Log;

/** 常驻保活前台服务：把本进程提升为前台进程，让通知监听服务尽量不被系统后台清理杀掉。
 *  通知设为低优先级、静默、常驻（不可滑动消除），点通知回到引导页。
 *
 *  另兼两件事：
 *  1. **掉线巡检**（2026-09-19）：系统可能把监听器从 NMS 摘掉却不杀进程、不解绑 ServiceRecord，
 *     此后监听器收不到任何回调、也不会收到断开通知。这里定时检查并强绑（见 CmbNotificationListener.forceRebind）。
 *  2. **如实上报状态**：这个常驻通知是用户判断「还在不在监听」的主要入口，
 *     **绝不能在监听器已死时还显示「正在监听」**——「服务在、监听不在」是最坑人的伪装态
 *     （2026-09-19 用户反馈：消费前会瞄一眼服务在不在，而服务活着不代表监听活着）。
 *     故通知文案与桌面小组件都由真实的监听器连接状态驱动，状态一变就重刷。 */
public class KeepAliveService extends Service {

    private static final String CHANNEL_ID = "keepalive";
    private static final int NOTIF_ID = 1001;
    private static final String TAG = "CmbSpend";
    /** 巡检间隔：监听器掉线不会主动通知，只能靠轮询发现；间隔太大会漏掉被划掉的通知 */
    private static final long WATCHDOG_INTERVAL_MS = 60_000L;
    private static final int MSG_WATCHDOG = 1;
    /** 进程内运行标志：onStartCommand 置位，onDestroy 清除，供 UI 检测 */
    private static final java.util.concurrent.atomic.AtomicBoolean RUNNING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 当前存活的 Service 实例，供静态同步状态用（未运行时为 null） */
    private static volatile KeepAliveService sInstance;
    /** 上次通知里呈现的监听状态，用于「只在状态变化时」重发通知 */
    private boolean lastListened;

    /** 巡检：监听器不在线就重绑，在线就补扫通知栏。静态回调，Service 销毁即停止发布。 */
    private final android.os.Handler watchdog = new android.os.Handler(
            android.os.Looper.getMainLooper(), msg -> handleWatchdog());

    /** 亮屏/解锁即补扫的动态接收器。
     *  清单式接收器收不到 SCREEN_ON / USER_PRESENT（非豁免的隐式广播，2026-09-19 实测被系统丢弃），
     *  但**动态注册**不受该限制，而本服务是常驻前台服务、进程通常活着，正好可以动态注册。
     *  为什么值得单独做这一条：漏掉的通知一旦被划掉就永远补不回来，人解锁看手机那一刻是最该抢救的时机，
     *  比等 60 秒巡检（甚至更慢的 JobScheduler）及时得多。 */
    private BroadcastReceiver screenReceiver;
    private boolean screenReceiverRegistered;

    /** 是否正在运行（前台服务是否已启动） */
    public static boolean isRunning() {
        return RUNNING.get();
    }

    /** 启动保活服务（幂等：已在运行则无副作用） */
    public static void ensureRunning(Context ctx) {
        try {
            Intent i = new Intent(ctx, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            // 后台启动限制等情况下静默失败，不崩溃
        }
    }

    /** 供监听器在连上/断开时调用：立刻把通知与小组件的状态刷成当前真实情况。
     *  没有实例时静默忽略（服务没起，通知本就不存在）。 */
    public static void syncStatus() {
        KeepAliveService s = sInstance;
        if (s != null) s.syncNotificationAndWidget();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        registerScreenReceiver();
    }

    /** 动态注册亮屏/解锁接收（只注册一次；onStartCommand 会被反复调用，不能放那里）。 */
    private void registerScreenReceiver() {
        if (screenReceiverRegistered) return;
        try {
            screenReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    Log.d(TAG, "亮屏/解锁，补扫通知栏");
                    CmbNotificationListener.rescanNow(KeepAliveService.this);
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenReceiver, f);
            screenReceiverRegistered = true;
        } catch (Exception e) {
            Log.w(TAG, "注册亮屏接收器失败", e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        RUNNING.set(true);
        scheduleWatchdog();
        // 顺带把系统级周期任务排进去：任何一次唤醒（开机、小组件刷新、用户开 App）都会
        // 确保它存在，之后即使我们被厂商拦在自启动之外，系统也会定时把我们叫醒。
        WatchdogJobService.schedule(this);
        return START_STICKY;
    }

    /** 启动（或重置）巡检计时。重复调用不会叠加多个循环。 */
    private void scheduleWatchdog() {
        watchdog.removeMessages(MSG_WATCHDOG);
        watchdog.sendEmptyMessageDelayed(MSG_WATCHDOG, WATCHDOG_INTERVAL_MS);
    }

    private boolean handleWatchdog() {
        try {
            if (!CmbNotificationListener.isConnected()) {
                Log.w(TAG, "监听器不在线，强绑");
                CmbNotificationListener.forceRebind();
            }
            CmbNotificationListener.rescanNow(this);
            syncNotificationAndWidget();   // 状态若有变化，通知与小组件随之纠正
        } catch (Exception e) {
            Log.w(TAG, "巡检异常", e);
        }
        scheduleWatchdog();
        return true;
    }

    /** 监听状态与上次呈现的不一致时，重发通知并重绘小组件。
     *  只在变化时动手，避免每 60 秒无谓重绘。 */
    private void syncNotificationAndWidget() {
        boolean listening = CmbNotificationListener.isConnected();
        if (listening == lastListened) return;
        lastListened = listening;
        Log.d(TAG, "监听状态变化 → " + (listening ? "在线（通知/小组件改为正常）" : "掉线（通知/小组件改为告警）"));
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(listening));
        } catch (Exception e) {
            Log.w(TAG, "更新保活通知失败", e);
        }
        SpendWidgetProvider.refresh(this);
    }

    @Override
    public void onDestroy() {
        watchdog.removeMessages(MSG_WATCHDOG);
        if (screenReceiverRegistered && screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (Exception ignored) {
            }
            screenReceiverRegistered = false;
        }
        if (sInstance == this) sInstance = null;
        RUNNING.set(false);
        super.onDestroy();
    }

    /** 保活通知：文案随真实的监听器状态变。
     *  ⚠️ 掉线时必须显式喊出来——用户是靠这条通知判断「还在不在监听」的，
     *  服务活着并不等于监听活着，这一点最容易被伪装成正常。 */
    private Notification buildNotification(boolean listening) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(listening ? "当月消费：监听中" : "⚠️ 当月消费：监听已中断")
                .setContentText(listening
                        ? "正在监听招行动账，桌面小组件实时更新"
                        : "消费可能漏记！正在自动重连，打开 App 可立即恢复")
                .setOngoing(true)
                .setDefaults(0)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    private void startForegroundCompat() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "常驻保活",
                    NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
        lastListened = CmbNotificationListener.isConnected();
        startForeground(NOTIF_ID, buildNotification(lastListened));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
