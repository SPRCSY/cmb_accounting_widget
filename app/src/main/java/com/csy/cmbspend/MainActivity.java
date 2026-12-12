package com.csy.cmbspend;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 主页面：本月累计 + 明细表格（时间 | 金额 | 详细）+ 合计。
 *  常用操作留在本页，调试与保活类操作移到 AdvancedActivity。 */
public class MainActivity extends Activity {

    private static final int REQ_POST_NOTIFICATIONS = 1001;

    private TextView totalView;
    private TextView subView;
    private LinearLayout headerRow;
    private LinearLayout bodyCol;
    private LinearLayout totalRow;
    /** 「授权监听」按钮兼作「重连」入口：掉线时文案变成醒目的重连提示（见 render） */
    private Button grantBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        totalView = findViewById(R.id.total_text);
        subView = findViewById(R.id.sub_text);
        headerRow = findViewById(R.id.table_header);
        bodyCol = findViewById(R.id.table_body);
        totalRow = findViewById(R.id.table_total);

        grantBtn = findViewById(R.id.grant_btn);
        grantBtn.setOnClickListener(v -> onGrantClicked());
        // 「刷新」= 重扫通知栏补漏 + 重绘。掉线期间漏掉的账只有趁通知还在通知栏里才补得回来，
        // 所以这个按钮不只是重画界面，而是真的去捞漏账。
        findViewById(R.id.refresh_btn).setOnClickListener(v -> onRefreshClicked());
        findViewById(R.id.rules_btn).setOnClickListener(v -> showRulesDialog());
        findViewById(R.id.advanced_btn).setOnClickListener(v ->
                startActivity(new Intent(this, AdvancedActivity.class)));

        Button pendingBtn = findViewById(R.id.pending_btn);
        pendingBtn.setOnClickListener(v ->
                startActivity(new Intent(this, PendingIncomeActivity.class)));

        // 每次开 App 都确保「重启后由系统自动唤醒」的周期任务已排入（幂等）
        WatchdogJobService.schedule(this);

        applyWindowInsets();
    }

    /** targetSdk 35 在 Android 15 上强制 edge-to-edge，标题会顶到状态栏里。
     *  给根布局加系统栏内边距，保证内容避开状态栏/导航栏。 */
    private void applyWindowInsets() {
        final View root = findViewById(R.id.root);
        if (root == null) return;
        final int baseL = root.getPaddingLeft(), baseT = root.getPaddingTop();
        final int baseR = root.getPaddingRight(), baseB = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars());
            v.setPadding(baseL + bars.left, baseT + bars.top, baseR + bars.right, baseB + bars.bottom);
            return insets;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 每次进 App 都确保保活服务在跑（幂等，已在运行则无副作用）
        KeepAliveService.ensureRunning(this);
        // 回到 App 时先补扫通知栏：监听器掉线期间漏掉的账，只有通知还在时才捞得回来
        CmbNotificationListener.rescanNow(this);
        render();
        // 掉线才强绑（在线时不该打扰）。原先无条件 requestRebind，实测对「binding died」是空操作，
        // 真正的恢复靠 unbind+rebind 配对，见 CmbNotificationListener.forceRebind 的说明。
        if (isListenerEnabled() && !CmbNotificationListener.isConnected()) {
            CmbNotificationListener.forceRebind();
        }
        // 服务启动是异步的，延迟刷新一次状态显示
        totalView.postDelayed(this::render, 800);
        // 页面可见期间定时重绘：掉线可能发生在用户正看着屏幕的时候（系统静默摘除、无回调），
        // 只在进页面时渲染一次会让界面一直显示过期的「在线」——那正是最误导人的。
        totalView.removeCallbacks(statusTick);
        totalView.post(statusTick);
        // Android 13+ 请求通知权限（App 自己的测试通知需要）
        if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, "android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_POST_NOTIFICATIONS);
        }
    }

    /** 页面可见期间的状态轮询（每 3 秒）。onPause 时停掉，避免后台空转。 */
    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            renderStatus();
            totalView.postDelayed(this, 3000);
        }
    };

    @Override
    protected void onPause() {
        totalView.removeCallbacks(statusTick);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST_NOTIFICATIONS && grantResults.length > 0) {
            render();
        }
    }

    private void onGrantClicked() {
        if (isListenerEnabled()) {
            // 已授权 → 这个按钮就是「重连监听」：走 unbind+rebind 强制系统重新挂上
            CmbNotificationListener.forceRebind();
            Toast.makeText(this, "正在重新挂载通知监听…", Toast.LENGTH_SHORT).show();
            render();
            // 重连是异步的，稍后回读真实状态（成功则按钮变回「监听正常」）
            totalView.postDelayed(this::render, 1200);
            totalView.postDelayed(this::render, 3000);
        } else {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        }
    }

    /** 刷新：重扫通知栏补漏账，再重绘（服务刚重绑时重扫可能还没就绪，延迟再试一次）。 */
    private void onRefreshClicked() {
        int added = CmbNotificationListener.rescanNow(this);
        render();
        if (added > 0) {
            Toast.makeText(this, "补入 " + added + " 笔漏掉的动账", Toast.LENGTH_SHORT).show();
        } else if (added < 0) {
            Toast.makeText(this, "监听器不在线，正在重新连接…", Toast.LENGTH_SHORT).show();
            totalView.postDelayed(this::render, 1500);
        }
    }

    private void render() {
        renderStatus();
        renderTable();
    }

    /** 只刷新顶部大数 + 状态行 + 按钮（轻量，供 3 秒轮询用）。
     *  表格不在这里重建，否则会把用户正在看的滚动位置冲掉。 */
    private void renderStatus() {
        long cents = SpendStore.getCurrentMonthCents(this);
        boolean enabled = isListenerEnabled();
        boolean online = CmbNotificationListener.isConnected();
        String keep = isKeepAliveRunning() ? "运行中" : "未开启";
        int ruleCount = Rules.getExcludeWords(this).size();
        int pending = SpendStore.getPendingIncomeCount(this);
        totalView.setText("本月消费 " + SpendWidgetProvider.formatYuan(cents));

        // 状态行：掉线必须一眼看出来（服务活着不代表监听活着）
        StringBuilder sub = new StringBuilder();
        sub.append("通知监听：").append(enabled ? "已授权" : "未授权")
                .append("（").append(online ? "在线" : "掉线").append("）")
                .append("　保活：").append(keep);
        if (enabled && !online) sub.append("\n⚠️ 监听已断开，点下面「重连监听」立刻挂上");
        if (ruleCount > 0) sub.append("\n排除规则：").append(ruleCount).append(" 个关键词");
        if (pending > 0) sub.append("\n待决收入：").append(pending).append(" 笔待你定性");
        subView.setText(sub.toString());
        subView.setTextColor((enabled && !online) ? 0xFFD32F2F : 0xFF666666);

        // 按钮兼作手动重连入口：掉线时把文案换掉，避免用户找不到地方点。
        // 注意**永远保持可点**——状态探测本身可能滞后，把按钮置灰会让人在最需要重连时点不动。
        grantBtn.setText(!enabled ? "授权监听" : (online ? "监听正常" : "⚠️ 重连监听"));
    }

    /** 渲染明细表格：表头 + 逐行 + 合计页脚；时间/金额列宽按内容智能配置。 */
    private void renderTable() {
        if (headerRow == null || bodyCol == null || totalRow == null) return;

        List<SpendStore.Item> items = SpendStore.getItems(this);
        SimpleDateFormat dayFmt = new SimpleDateFormat("MM-dd", Locale.getDefault());
        SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());

        // 第一遍：准备每行要显示的文本，并测最宽的「时间」「金额」两列
        String[] timeTexts = new String[items.size()];
        String[] amtTexts = new String[items.size()];
        String[] detailTexts = new String[items.size()];
        int[] amountColors = new int[items.size()];
        Paint measure = new Paint();
        measure.setTextSize(spToPx(12));
        measure.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        float maxTime = measure.measureText("时间");
        float maxAmt = measure.measureText("金额");

        for (int i = 0; i < items.size(); i++) {
            SpendStore.Item it = items.get(i);
            String time = dayFmt.format(new Date(it.timeMs)) + "\n" + timeFmt.format(new Date(it.timeMs));
            String amt;
            long signed;
            if (it.isSpend()) { signed = it.cents; amt = "+" + SpendWidgetProvider.formatYuan(it.cents); }
            else if (it.isRefund()) { signed = -it.cents; amt = "-" + SpendWidgetProvider.formatYuan(it.cents); }
            else { signed = 0; amt = "收入 " + SpendWidgetProvider.formatYuan(it.cents); }

            String detail = buildDetail(it);
            timeTexts[i] = time;
            amtTexts[i] = amt;
            detailTexts[i] = detail;
            amountColors[i] = it.isSpend() ? 0xFF222222
                    : it.isRefund() ? 0xFF1B7F3B : 0xFF1F5FBF;

            // 时间列是两行文本，取较宽的一行
            float w1 = Math.max(measure.measureText(dayFmt.format(new Date(it.timeMs))),
                    measure.measureText(timeFmt.format(new Date(it.timeMs))));
            maxTime = Math.max(maxTime, w1);
            maxAmt = Math.max(maxAmt, measure.measureText(amt));
        }

        int timeW = Math.round(maxTime) + dpToPx(14);
        int amtW = Math.round(maxAmt) + dpToPx(14);
        int cellGap = dpToPx(8);

        // 表头
        headerRow.removeAllViews();
        headerRow.addView(makeCell("时间", timeW, cellGap, true, Gravity.START, 0xFF333333));
        headerRow.addView(makeCell("金额", amtW, cellGap, true, Gravity.END, 0xFF333333));
        headerRow.addView(makeFlexCell("详细", cellGap, true, Gravity.START, 0xFF333333));

        // 明细行
        bodyCol.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("（暂无明细）");
            empty.setTextSize(12);
            empty.setPadding(cellGap, dpToPx(10), cellGap, dpToPx(10));
            empty.setTextColor(0xFF888888);
            bodyCol.addView(empty);
        }
        for (int i = 0; i < items.size(); i++) {
            View row = inflater.inflate(R.layout.table_row, bodyCol, false);
            TextView cTime = row.findViewById(R.id.cell_time);
            TextView cAmt = row.findViewById(R.id.cell_amount);
            TextView cDetail = row.findViewById(R.id.cell_detail);

            cTime.setLayoutParams(fixedParams(timeW, cellGap));
            cTime.setText(timeTexts[i]);
            cAmt.setLayoutParams(fixedParams(amtW, cellGap));
            cAmt.setText(amtTexts[i]);
            cAmt.setTextColor(amountColors[i]);
            cDetail.setText(detailTexts[i]);

            // 隔行底色，便于横向对账
            int bg = (i % 2 == 0) ? 0x00FFFFFF : 0x14000000;
            row.setBackgroundColor(bg);
            bodyCol.addView(row);
        }

        // 合计页脚：与顶部大数同源，保证「支出 − 退款 − 收入抵扣 = 净额」能对上
        SpendStore.Summary sum = SpendStore.getSummary(this);
        long net = Math.max(0, sum.netCents());
        totalRow.removeAllViews();
        totalRow.addView(makeCell("合计", timeW, cellGap, true, Gravity.START, 0xFF222222));
        totalRow.addView(makeCell(SpendWidgetProvider.formatYuan(net), amtW, cellGap, true,
                Gravity.END, 0xFF222222));
        StringBuilder sumDetail = new StringBuilder();
        sumDetail.append("支出 ").append(SpendWidgetProvider.formatYuan(sum.spendCents))
                .append(" − 退款 ").append(SpendWidgetProvider.formatYuan(sum.refundCents));
        if (sum.deductCents > 0) {
            sumDetail.append(" − 收入抵扣 ").append(SpendWidgetProvider.formatYuan(sum.deductCents));
        }
        sumDetail.append(" = 净 ").append(SpendWidgetProvider.formatYuan(net));
        totalRow.addView(makeFlexCell(sumDetail.toString(), cellGap, true, Gravity.START, 0xFF222222));
    }

    /** 详情：商户名 + 原文关键内容（收入标出待决/已定性）。 */
    private String buildDetail(SpendStore.Item it) {
        StringBuilder sb = new StringBuilder();
        if (it.merchant != null && !it.merchant.isEmpty()) {
            sb.append(it.merchant);
        } else {
            sb.append(it.isIncome() ? "（未识别商户）" : "—");
        }
        if (it.isIncome()) sb.append("　[收入]");
        String d = it.detail == null ? "" : it.detail.trim();
        if (!d.isEmpty()) {
            sb.append("\n").append(d);
        }
        return sb.toString();
    }

    private TextView makeCell(String text, int width, int gap, boolean bold, int gravity, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(null, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setGravity(gravity);
        tv.setTextColor(color);
        tv.setLayoutParams(fixedParams(width, gap));
        return tv;
    }

    private TextView makeFlexCell(String text, int gap, boolean bold, int gravity, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(null, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setGravity(gravity);
        tv.setTextColor(color);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(gap);
        tv.setLayoutParams(lp);
        return tv;
    }

    private LinearLayout.LayoutParams fixedParams(int width, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                width, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(gap);
        return lp;
    }

    private int dpToPx(int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp,
                getResources().getDisplayMetrics()));
    }

    private float spToPx(int sp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp,
                getResources().getDisplayMetrics());
    }

    /** 检测常驻保活前台服务是否在运行。
     *  OPPO 上 getActiveNotifications/getRunningServices 均不可靠，用进程内标志；
     *  标志未置位但服务确实被 onResume 拉起过时，兜底按运行中处理。 */
    private boolean isKeepAliveRunning() {
        if (KeepAliveService.isRunning()) return true;
        try {
            android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
            if (am != null) {
                for (android.app.ActivityManager.RunningServiceInfo info : am.getRunningServices(200)) {
                    if (KeepAliveService.class.getName().equals(info.service.getClassName())) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 规则设置对话框：增删「排除关键词」。命中任一排除词的动账不计入消费。 */
    private void showRulesDialog() {
        final java.util.Set<String> words = new java.util.LinkedHashSet<>(Rules.getExcludeWords(this));
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("输入要排除的关键词，多个用顿号或换行分隔");
        input.setText(TextUtils.join("、", words));

        new android.app.AlertDialog.Builder(this)
                .setTitle("排除关键词")
                .setMessage("正文或商户名包含下列任一关键词的动账将不计入消费（用顿号或换行分隔多个词）")
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    java.util.Set<String> saved = new java.util.LinkedHashSet<>();
                    String raw = input.getText().toString();
                    for (String part : raw.split("[、，,;；\\s]+")) {
                        String kw = part.trim();
                        if (!kw.isEmpty()) saved.add(kw);
                    }
                    Rules.saveExcludeWords(this, saved);
                    render();
                    Toast.makeText(this, "规则已保存：" + saved.size() + " 个排除词", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 检测「通知使用权」是否已授权（系统开关，只能引导用户去设置页打开） */
    private boolean isListenerEnabled() {
        String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        if (TextUtils.isEmpty(flat)) return false;
        ComponentName cn = new ComponentName(this, CmbNotificationListener.class);
        for (String s : flat.split(":")) {
            if (s.equalsIgnoreCase(cn.flattenToString())) return true;
        }
        return false;
    }
}
