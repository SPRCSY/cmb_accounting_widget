package com.csy.cmbspend;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/** 系统级周期唤醒（JobScheduler，非厂商自启动）。
 *
 *  ⚠️ 为什么需要它（2026-09-19 用户反馈）：系统更新重启后忘记手动开 App，App 就没被唤醒过。
 *  原本指望的 SCREEN_ON/USER_PRESENT 接收器在 Android 8+ 收不到隐式广播（不生效），
 *  只剩清单式 BOOT_COMPLETED 一条，而 ColorOS 还可能把它压在「自启动」白名单之后。
 *  这里用 setPersisted(true) 的 JobScheduler 任务兜底：**它由系统在重启后自行重新调度**，
 *  不依赖本 App 的自启动权限，也不需要用户手动打开——只要曾经开过一次 App 把任务排进去。
 *
 *  周期最短 15 分钟（系统限制）。所谓周期只是「最快多久检查一次」，实际触发会被 Doze
 *  推迟，属正常，不影响正确性：真收到动账的通知监听是实时的，这里只管掉线后的补救。 */
public class WatchdogJobService extends JobService {

    private static final String TAG = "CmbSpend";
    private static final int JOB_ID = 20260919;
    /** 系统允许的最小周期；比这更短会被系统取整到 15 分钟 */
    private static final long INTERVAL_MS = 15 * 60 * 1000L;

    /** 排入（或确保已排入）周期巡检任务。已在排队则不重复添加。幂等。 */
    public static void schedule(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js == null) return;
            if (js.getPendingJob(JOB_ID) != null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx, WatchdogJobService.class))
                    .setPersisted(true)          // ★ 重启后由系统重新调度，脱离厂商自启动限制
                    .setPeriodic(INTERVAL_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)  // 不依赖网络
                    .build();
            js.schedule(job);
        } catch (Exception e) {
            // 部分 ROM 限制持久化任务；失败不致命，其它唤醒路径仍在
            Log.w(TAG, "排入巡检任务失败", e);
        }
    }

    /** 任务是否已排入（供界面显示状态）。 */
    public static boolean isScheduled(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            return js != null && js.getPendingJob(JOB_ID) != null;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Log.d(TAG, "巡检任务被系统唤醒");
        KeepAliveService.ensureRunning(this);
        // 在线则重扫通知栏补漏；掉线则用 unbind+rebind 配对强绑（单一 requestRebind 无效）
        CmbNotificationListener.rescanNow(this);
        // rescanNow 是同步的（含文件备份写盘），回来即完成，无需再持有唤醒锁
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        // 被系统打断：要求尽快重排，别等到下个周期
        return true;
    }
}
