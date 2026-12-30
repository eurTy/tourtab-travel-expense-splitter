package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** A live view of the existing sync state. Opening it doesn't trigger a sync. */
final class SyncDetailsDialog {
    private final Activity activity;
    private final LedgerStyle style;
    private final SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
    private Dialog dialog;
    private LinearLayout body;
    private List<String> rendered = new ArrayList<>();

    SyncDetailsDialog(Activity activity, LedgerStyle style) {
        this.activity = activity;
        this.style = style;
    }

    void show() {
        if (isShowing()) return;
        Dialog shown = new Dialog(activity, R.style.LedgerGlassDialog);
        shown.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(style.dp(19), style.dp(22), style.dp(19), style.dp(18));
        TextView heading = style.heading("同步详情", 22);
        heading.setIncludeFontPadding(false);
        panel.addView(heading);
        ScrollView scroll = new ScrollView(activity);
        body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams region = new LinearLayout.LayoutParams(-1, -2, 1);
        region.topMargin = style.dp(13);
        region.bottomMargin = style.dp(18);
        panel.addView(scroll, region);

        LinearLayout actions = new LinearLayout(activity);
        actions.setBaselineAligned(false);
        Button copy = style.button("复制", LedgerStyle.Action.OUTLINE, this::copyDiagnostics);
        copy.setContentDescription("复制同步诊断");
        Button close = style.button("关闭", LedgerStyle.Action.PRIMARY, shown::dismiss);
        for (Button button : new Button[]{copy, close}) {
            button.setTextSize(16);
            button.setMinHeight(style.dp(51));
            button.setPadding(style.dp(5), style.dp(8), style.dp(5), style.dp(8));
        }
        actions.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 2.2f);
        size.setMarginStart(style.dp(11));
        actions.addView(close, size);
        panel.addView(actions);
        shown.setContentView(panel);
        shown.setCanceledOnTouchOutside(true);
        dialog = shown;
        shown.setOnDismissListener(ignored -> { if (dialog == shown) clear(); });
        Window window = shown.getWindow();
        style.glassWindow(window, null);
        window.setLayout(Math.min(Math.round(style.windowWidth() * .89f), style.dp(LedgerStyle.FORM_MAX_WIDTH)), -2);
        dialog.show();
    }

    private void copyDiagnostics() {
        StringBuilder report = new StringBuilder();
        String title = activity.getString(R.string.tourtab_brand) + " 同步诊断";
        report.append(title).append(" (").append(time.format(new Date())).append(")\n");
        report.append("Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        BluetoothManager btManager = activity.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = btManager == null ? null : btManager.getAdapter();
        report.append("蓝牙: ").append(adapter != null && adapter.isEnabled() ? "已开启" : "未开启")
                .append(" · 权限: ").append(TeamBle.hasPermissions(activity) ? "完整" : "缺失")
                .append(" · 后台扫描: ").append(TeamBle.canScan(activity, true) ? "可用" : "受限").append("\n");
        for (int i = 0; i < rendered.size(); i++) {
            String line = rendered.get(i);
            if (!line.isEmpty()) report.append(line).append("\n");
        }
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(title, report.toString().trim()));
            LedgerStyle.notice(activity, "诊断信息已复制");
        }
    }

    boolean isShowing() { return dialog != null && dialog.isShowing(); }

    void dismiss() {
        if (dialog == null) return;
        dialog.dismiss();
        clear();
    }

    private void clear() {
        dialog = null;
        body = null;
        rendered.clear();
    }

    void update(LedgerStore.Trip trip, List<SyncEngine.PeerDetail> peers, boolean searching, int pendingReceipts) {
        update(trip, peers, searching, pendingReceipts, "");
    }

    void update(LedgerStore.Trip trip, List<SyncEngine.PeerDetail> peers, boolean searching, int pendingReceipts,
                String membershipNotice) {
        if (!isShowing()) return;
        List<String> rows = new ArrayList<>();
        String header = !membershipNotice.isEmpty() ? membershipNotice : searching ? "正在查找队友…" : "";
        if (peers.isEmpty() && header.isEmpty()) header = "暂无同步信息";
        rows.add(header);
        for (SyncEngine.PeerDetail peer : peers) {
            rows.add(peer.name);
            rows.add(describe(peer));
        }
        rows.add(pendingReceipts > 0 ? "小票待补传 " + pendingReceipts + " 张" : "");
        if (rows.equals(rendered)) return;
        rendered = rows;

        body.removeAllViews();
        if (!header.isEmpty()) addCaption(header, !membershipNotice.isEmpty());
        int self = trip.indexOf(trip.localPerson);
        for (int i = 0; i < peers.size(); i++) {
            SyncEngine.PeerDetail peer = peers.get(i);
            int seat = self >= 0 && i >= self ? i + 1 : i;
            LinearLayout row = row(style.memberAvatar(peer.name, seat, 30), peer.name);
            row.setContentDescription(peer.name + "，" + rows.get(2 * i + 2));
            LinearLayout detail = new LinearLayout(activity);
            detail.setOrientation(LinearLayout.VERTICAL);
            detail.setGravity(Gravity.END);
            TextView state = style.text(connection(peer, false), LedgerStyle.BODY, style.title);
            state.setTypeface(LedgerStyle.MEDIUM);
            state.setGravity(Gravity.END);
            state.setIncludeFontPadding(false);
            detail.addView(state);
            if (peer.registered) {
                String text;
                boolean active = peer.link != null && peer.link.active;
                if (peer.pending > 0) text = "待确认 " + peer.pending + " 项";
                else if (peer.checkedAt > 0) {
                    long age = System.currentTimeMillis() - peer.checkedAt;
                    text = active && age >= 0 && age < PeerPresence.RECENT_MILLIS ? "刚刚核对"
                            : "上次核对 " + time.format(new Date(peer.checkedAt)).substring(5).replace('-', '/');
                } else text = active ? "核对中" : "暂无核对记录";
                if (!active && peer.checkedChannel != null && peer.link == null && peer.pending == 0)
                    text += " · " + ConnectionBadge.channelName(peer.checkedChannel);
                if (peer.failure != null) text += "\n" + ConnectionBadge.channelName(peer.failure.channel)
                        + " · " + failureText(peer.failure.stage);
                TextView sub = style.text(text, LedgerStyle.CAPTION, style.muted);
                sub.setPadding(0, style.dp(2), 0, 0);
                sub.setGravity(Gravity.END);
                sub.setIncludeFontPadding(false);
                detail.addView(sub);
            }
            row.addView(detail, new LinearLayout.LayoutParams(0, -2, 1.55f));
        }
        if (pendingReceipts > 0) {
            ImageView icon = new ImageView(activity);
            icon.setImageResource(R.drawable.ic_ledger_camera);
            icon.setColorFilter(style.title);
            icon.setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4));
            LinearLayout row = row(icon, "小票");
            View dot = new View(activity);
            dot.setBackground(style.rounded(style.pendingDot, 0, 3));
            row.addView(dot, style.dp(5), style.dp(5));
            TextView value = style.text("待补传 " + pendingReceipts + " 张", LedgerStyle.BODY, style.muted);
            value.setPaddingRelative(style.dp(7), 0, 0, 0);
            row.addView(value);
        }
    }

    private LinearLayout row(View icon, String label) {
        if (body.getChildCount() > 0) style.divider(body);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.setMinimumHeight(style.dp(64));
        row.setPadding(0, style.dp(7), 0, style.dp(7));
        row.addView(icon, style.dp(30), style.dp(30));
        TextView name = style.text(label, LedgerStyle.BODY, style.ink);
        name.setPaddingRelative(style.dp(9), 0, style.dp(6), 0);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private String connection(SyncEngine.PeerDetail peer, boolean diagnostic) {
        if (!peer.registered) return "尚未登记";
        if (peer.link != null && peer.link.active)
            return ConnectionBadge.channelName(peer.link.channel) + (diagnostic ? " · 核对中" : " · 已连接");
        if (peer.connecting) return "连接中";
        if (peer.link != null) return ConnectionBadge.channelName(peer.link.channel) + " · 刚刚连通";
        return "无连接";
    }

    private void addCaption(String text, boolean warning) {
        TextView caption = style.text(text, warning ? LedgerStyle.LABEL : LedgerStyle.CAPTION,
                warning ? style.warning : style.muted);
        if (warning) caption.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        caption.setPadding(0, style.dp(LedgerStyle.CONTROL_GAP), 0, warning ? style.dp(10) : 0);
        body.addView(caption, new LinearLayout.LayoutParams(-1, -2));
    }

    private String describe(SyncEngine.PeerDetail peer) {
        if (!peer.registered) return "尚未登记";
        StringBuilder detail = new StringBuilder(connection(peer, true));

        if (peer.pending > 0) detail.append("\n待确认 ").append(peer.pending).append(" 项变更");
        else detail.append("\n暂无待确认变更");
        if (peer.checkedAt > 0) {
            detail.append("\n上次核对 ").append(time.format(new Date(peer.checkedAt)));
            if (peer.checkedChannel != null)
                detail.append(" · ").append(ConnectionBadge.channelName(peer.checkedChannel));
        } else detail.append("\n暂无核对记录");
        if (peer.failure != null) {
            detail.append("\n").append(ConnectionBadge.channelName(peer.failure.channel)).append(" · ")
                    .append(failureText(peer.failure.stage));
        }
        return detail.toString();
    }

    private static String failureText(SyncEngine.FailureStage stage) {
        switch (stage) {
            case CONNECT: return "上次连接失败";
            case HANDSHAKE: return "上次握手未完成";
            case LEDGER: return "上次账目核对中断";
            case CONFIRMATION: return "上次保存确认不完整";
            case RECEIPTS: return "上次小票同步中断";
            default: throw new AssertionError(stage);
        }
    }
}
