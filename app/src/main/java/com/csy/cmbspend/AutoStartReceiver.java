package com.csy.cmbspend;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机 / 更新后的自启动：把保活服务拉起来，并立刻补扫通知栏。
 *
 *  ⚠️ 2026-09-19 实测纠正：本接收器原先监听 SCREEN_ON / USER_PRESENT，**从来没生效过**——
 *  Android 8.0 起清单式接收器收不到非豁免的隐式广播，SCREEN_ON / USER_PRESENT 都不在豁免
 *  清单里，设备日志明确记录被丢：
 *  `skipped by policy at enqueue: Background execution not allowed: receiving Intent
 *   { act=android.intent.action.USER_PRESENT } to com.csy.cmbspend/.AutoStartReceiver`。
 *  真正的后果：系统更新重启后若没人手动打开 App，它就一直聋着，而且招行通知早被清掉、
 *  漏掉的账**无法补回**（重启会清空通知栏）。所以这里改用真正会投递的动作：
 *    · BOOT_COMPLETED     —— 在隐式广播豁免清单内，开机必达
 *    · MY_PACKAGE_REPLACED —— 定向发给自己包，覆盖安装后也能重新武装
 *  另有一层与自启动权限无关的兜底：小组件每 30 分钟被系统唤醒一次（见 appwidget_info.xml
 *  的 updatePeriodMillis），那条路径同样会拉起保活并补扫。 */
public class AutoStartReceiver extends BroadcastReceiver {

    private static final String TAG = "CmbSpend";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        Log.d(TAG, "AutoStartReceiver 收到: " + action);
        // 只要进程被系统拉起，onReceive 就会执行；这里顺手确保保活服务在跑
        // （KeepAliveService.ensureRunning 是幂等的，已在运行则无副作用）
        KeepAliveService.ensureRunning(context);
        // 监听器在线就立刻补扫通知栏；不在线则请求系统重新绑定，连上后会自动补扫
        CmbNotificationListener.rescanNow(context);
    }
}
