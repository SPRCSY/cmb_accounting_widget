package com.csy.cmbspend;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 监听招行 App（cmb.pb）的动账通知，解析出消费金额累加到本月总额，随后刷新桌面小组件。
 *  收入类动账（退款之外的转入/到账等）不直接计入，而是登记到「待决收入」由用户定性。
 *
 *  ——— 掉线后的补账（2026-09-19）———
 *  实测：系统可能在不杀进程、不解绑 ServiceRecord 的情况下把本监听器从 NMS 里摘掉
 *  （`dumpsys notification` 的 Live listeners 里没有本组件，此后收不到任何回调，
 *  连 `onListenerDisconnected` 都不一定触发）。这时唯一能找回的途径是重扫通知栏——
 *  **通知一旦被划掉/点掉就无从补回**，所以要趁早扫：
 *    · 监听器连上时（含系统重新绑定后）
 *    · 解锁 / 亮屏时（AutoStartReceiver，人「回来」的时刻）
 *    · 回到 App 时（MainActivity.onResume）
 *    · 保活服务定时巡检（KeepAliveService）
 *  补回来的账以通知的 postTime 为时间戳，保证落在它真正发生的月份（跨月补扫不会算进本月）。
 */
public class CmbNotificationListener extends NotificationListenerService {

    private static final String CMB_PACKAGE = "cmb.pb";
    private static final String TAG = "CmbSpend";
    private static final ComponentName SELF = new ComponentName(
            "com.csy.cmbspend", "com.csy.cmbspend.CmbNotificationListener");

    /** 当前在线的监听器实例；掉线/销毁时为 null。同进程内所有组件共用这一份状态。 */
    private static volatile CmbNotificationListener sInstance;
    /** forceRebind 正在执行（unbind 与 rebind 之间），用于抑制中途的 onListenerDisconnected */
    private static volatile boolean sUnbinding;
    /** 上次 forceRebind 时间，做节流，避免各个触发点（亮屏/进 App/巡检）短时间重复重绑 */
    private static final long REBIND_MIN_INTERVAL_MS = 5_000L;
    private static volatile long sLastRebindMs;

    /** 监听器是否**真的**在线。
     *
     *  ⚠️ 不能只信 sInstance 这个内存标记（2026-09-19 实测）：系统把监听器从 NMS 摘掉时，
     *  在某些路径下**不会回调 onListenerDisconnected**，sInstance 就一直留着过期值，
     *  于是界面显示「在线」、`forceRebind()` 也因「看起来已连接」而直接 return——
     *  「重连」按钮于是空转（Toast 照弹、系统侧毫无动作），恰好死在最需要它的场景。
     *  这里用一次真实系统调用做校验：掉了就顺手清掉过期标记。
     */
    public static boolean isConnected() {
        CmbNotificationListener l = sInstance;
        if (l == null) return false;
        try {
            StatusBarNotification[] all = l.getActiveNotifications();
            if (all == null) {          // 未连接时 AOSP 返回 null（空通知栏返回空数组）
                Log.w(TAG, "探测发现监听器已被系统摘除（返回 null）");
                if (sInstance == l) sInstance = null;
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "探测发现监听器已被系统摘除（调用异常）", e);
            if (sInstance == l) sInstance = null;
            return false;
        }
    }

    @Override
    public void onListenerConnected() {
        sInstance = this;
        int added = rescanActiveNotifications();
        Log.d(TAG, "监听服务已连接，补扫通知栏" + (added > 0 ? "补入 " + added + " 笔" : "无漏账"));
        SpendWidgetProvider.refresh(this);
        KeepAliveService.syncStatus();   // 通知/小组件的状态立刻从「告警」翻回「正常」
    }

    /** 实时处理新通知，避免通知在下次补扫前被清除。 */
    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        handleNotification(sbn);
    }

    /** 被系统摘掉/解绑：请求重新绑定。即使这次失败也没关系，保活巡检会继续重试。
     *  注意这是「系统主动断开」与「我们自己 requestUnbind」共用的回调，后者由 forceRebind 抑制。 */
    @Override
    public void onListenerDisconnected() {
        sInstance = null;
        if (sUnbinding) {
            // 是 forceRebind 自己触发的解绑，别在这里再调一次，否则 unbind/rebind 无限循环
            Log.d(TAG, "监听服务已断开（forceRebind 的中间态）");
            return;
        }
        Log.w(TAG, "监听服务已断开，请求重新绑定");
        KeepAliveService.syncStatus();   // 立刻把通知/小组件翻成告警，别等下一次巡检
        forceRebind();
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    /** 供界面 / 保活服务 / 亮屏解锁广播调用：立刻重扫通知栏补漏。
     *  返回补入笔数；-1 表示监听器不在线（此时已顺手请求重新绑定）。 */
    public static int rescanNow(Context ctx) {
        CmbNotificationListener l = sInstance;
        if (l == null) {
            forceRebind();
            return -1;
        }
        int added = l.rescanActiveNotifications();
        if (added < 0) return -1;
        if (added > 0) {
            SpendWidgetProvider.refresh(ctx);
            Log.d(TAG, "重扫通知栏补入 " + added + " 笔");
        }
        return added;
    }

    /** 扫描当前通知栏，逐条处理（已处理过的靠持久化去重集合跳过）。
     *  返回补入笔数；-1 表示查询失败——监听器已被系统摘除，已顺手请求重绑。 */
    private int rescanActiveNotifications() {
        StatusBarNotification[] all;
        try {
            all = getActiveNotifications();
        } catch (Exception e) {
            Log.w(TAG, "重扫通知栏失败，监听器可能已被系统摘除", e);
            dropConnection();
            return -1;
        }
        if (all == null) {
            // 未连接时 AOSP 返回 null（空通知栏返回的是空数组，不是 null）
            Log.w(TAG, "重扫通知栏返回 null，按掉线处理");
            dropConnection();
            return -1;
        }
        int added = 0;
        for (StatusBarNotification sbn : all) {
            if (handleNotification(sbn)) added++;
        }
        return added;
    }

    /** 标记掉线并请求重新绑定（系统摘掉监听器后不会回调，只能靠自己发现）。 */
    private void dropConnection() {
        if (sInstance == this) sInstance = null;
        forceRebind();
    }

    /**
     * 把监听器从「已死」状态真正救回来。
     *
     * ⚠️ 为什么不能只调 {@link #requestRebind}（2026-09-19 实测 + 读 NMS 源码）：
     * `requestRebind(ComponentName)` → NMS `requestBindListener` → `ManagedServices.setComponentState(component, uid, true)`
     * → `if (previous == enabled) return;`。也就是说**只有组件正处在「被 requestUnbind 搁置」状态时它才做事**，
     * 其余情况直接 return。而进程被杀导致的 `binding died` 并不属于这个状态，所以 `requestRebind` 是空操作——
     * 设备实测：连续调用多分钟，NMS 日志连一行 binding 都不打，监听器始终不回来。
     * 对照实验：`cmd notification disallow_listener` + `allow_listener`（即用户级「关掉再打开通知使用权」）
     * 能立刻恢复，说明系统有能力绑，只是没人把它推到该走的那条分支。
     *
     * 修复：**先 requestUnbind 再 requestRebind**（SDK 里这对 API 本就是配套用的，见其 Javadoc
     * 「Request that the listener be rebound, after a previous call to requestUnbind」）。
     * unbind 把组件推进 snoozing 状态，rebind 再把它取出来，setComponentState 才会走到
     * `registerServiceLocked` 真正重绑。这是 App 内可用的、与用户手动开关等价的恢复路径。
     */
    public static void forceRebind() {
        // 用真实探测判断是否已在线（不能只信 sInstance，见 isConnected 说明）
        if (isConnected()) return;
        long now = System.currentTimeMillis();
        if (now - sLastRebindMs < REBIND_MIN_INTERVAL_MS) return;  // 节流：多个触发点会同时调
        sLastRebindMs = now;
        Log.w(TAG, "执行强绑：requestUnbind + requestRebind");
        sUnbinding = true;
        try {
            requestUnbind(SELF);
        } catch (Exception e) {
            Log.w(TAG, "requestUnbind 失败", e);
        } finally {
            // 立刻复位：requestUnbind 是同步 Binder 调用，onListenerDisconnected 若同步回调
            // 已在上面被 sUnbinding 拦住；此后系统若真断开（掉线），会走正常的重绑分支。
            sUnbinding = false;
        }
        try {
            requestRebind(SELF);
        } catch (Exception e) {
            Log.w(TAG, "requestRebind 失败", e);
        }
    }

    /** 处理一条通知：只认 cmb.pb，解析类型后分流（支出累加 / 退款扣减 / 收入进待决表）。
     *  返回 true 表示这一笔是本次新记入的（非本行、解析失败、已去重都返回 false）。 */
    private boolean handleNotification(StatusBarNotification sbn) {
        if (sbn == null || !CMB_PACKAGE.equals(sbn.getPackageName())) return false;
        try {
            Notification n = sbn.getNotification();
            if (n == null) return false;

            CharSequence textCs = n.extras.getCharSequence(Notification.EXTRA_TEXT);
            CharSequence titleCs = n.extras.getCharSequence(Notification.EXTRA_TITLE);
            String title = titleCs == null ? "" : titleCs.toString();
            String text = textCs == null ? "" : textCs.toString();
            String full = title + " " + text;

            CmbNotificationParser.Result r = CmbNotificationParser.parse(
                    full, Rules.getExcludeWords(this));
            if (!r.isValid()) return false;

            // 去重：按通知 id（pkg|id），同一笔动账的更新/重发不会重复累加；集合按月保存，跨月清空
            String key = sbn.getPackageName() + "|" + sbn.getId();
            if (SpendStore.isDuplicate(this, key)) return false;

            // 时间戳取通知的投递时间，而不是「处理时刻」：补扫出来的账才会落在它真正发生的
            // 月份，跨月补扫不会把上月的账算进本月。
            long t = sbn.getPostTime();
            if (t <= 0) t = System.currentTimeMillis();

            String kind;
            if (CmbNotificationParser.Result.TYPE_SPEND.equals(r.type)) {
                kind = SpendStore.KIND_SPEND;
            } else if (CmbNotificationParser.Result.TYPE_REFUND.equals(r.type)) {
                kind = SpendStore.KIND_REFUND;
            } else if (CmbNotificationParser.Result.TYPE_INCOME.equals(r.type)) {
                kind = SpendStore.KIND_INCOME;
            } else {
                return false;
            }

            // 补扫护栏：去重集合跨月会清空，若上月遗留的通知还挂在通知栏里，次月补扫会把它
            // 当成新账再记一遍。只在「这笔不属于本月」时才回台账核对原文，不影响当月实时记账。
            if (!SpendStore.isInCurrentMonth(t)
                    && SpendStore.hasIdenticalItem(this, t, r.cents, kind, text)) {
                Log.d(TAG, "补扫跳过已入账的上月通知 " + sbn.getId());
                return false;
            }

            String merchant = CmbNotificationParser.extractMerchant(text);
            // 取现没有商户名，用「现金取款」作为来源标签，便于对账时区分
            String label = merchant.isEmpty() ? r.label() : merchant;
            SpendStore.addItem(this, t, r.cents, label, kind, text);
            if (SpendStore.KIND_INCOME.equals(kind)) {
                // 收入不直接抵扣消费，登记进待决台账，等用户在「待决收入」里定性
                SpendStore.addIncome(this, key, t, r.cents, merchant, text);
            }
            SpendWidgetProvider.refresh(this);
            Log.d(TAG, "处理 " + kind + " " + r.cents + " 分 @" + fmt(t) + "，本月累计 "
                    + SpendStore.getCurrentMonthCents(this));
            return true;
        } catch (Exception e) {
            Log.w(TAG, "处理通知异常", e);
            return false;
        }
    }

    private static String fmt(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ms));
    }
}
