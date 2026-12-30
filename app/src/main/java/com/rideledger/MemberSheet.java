package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Select a member and edit their participation without stacking choice dialogs. */
abstract class MemberSheet {
    private final Activity host;
    private final LedgerStyle style;
    private final LedgerStore store;
    private final LedgerStore.Trip trip;
    private final Dialog dialog;
    private final SelectionTrack names;
    private final LinearLayout content;
    private final LinearLayout footer;
    private final String[] labels;
    private int selected = -1;

    MemberSheet(Activity host, LedgerStyle style, LedgerStore store, LedgerStore.Trip trip) {
        this.host = host;
        this.style = style;
        this.store = store;
        if (trip == null || trip.team == null || !store.teamReady(trip)) throw new IllegalStateException("成员已变更");
        this.trip = trip;
        labels = new String[trip.people()];
        dialog = new Dialog(host, R.style.LedgerSheetHost);
        names = style.choiceTrack();
        content = column();
        footer = new LinearLayout(host);
    }

    abstract void changed();
    abstract void edit(LedgerStore.Trip current, String member);
    abstract void release(LedgerStore.Trip current, int slot, String name, boolean occupied);
    abstract void failed(Exception failure);

    private int dp(int n) { return style.dp(n); }
    private LinearLayout column() {
        LinearLayout view = new LinearLayout(host);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    /** Reuse the native range, keyboard and accessibility behaviour for both team sliders. */
    static void styleSlider(SeekBar bar, LedgerStyle style, boolean timeline) {
        GradientDrawable rest = style.rounded(style.divider, 0, 4);
        GradientDrawable filled = style.rounded(style.primary, 0, 4);
        LayerDrawable track = new LayerDrawable(new Drawable[]{
                rest, new ClipDrawable(filled, Gravity.START, ClipDrawable.HORIZONTAL)});
        track.setId(0, android.R.id.background);
        track.setId(1, android.R.id.progress);
        for (int i = 0; i < 2; i++) {
            track.setLayerHeight(i, style.dp(timeline ? 4 : 6));
            track.setLayerGravity(i, Gravity.FILL_HORIZONTAL | Gravity.CENTER_VERTICAL);
        }
        bar.setProgressTintList(null);
        bar.setProgressBackgroundTintList(null);
        bar.setProgressDrawable(track);
        bar.setSplitTrack(false);
        bar.setThumbTintList(null);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(style.primary);
        int diameter = style.dp(timeline ? 24 : 25);
        thumb.setSize(diameter, diameter);
        if (timeline) thumb.setStroke(style.dp(3), style.surface);
        bar.setThumb(thumb);
        bar.setThumbOffset(diameter / 2);
        bar.setTickMark(null);
        if (timeline && bar.getMax() <= 16) {
            GradientDrawable stop = new GradientDrawable();
            stop.setShape(GradientDrawable.OVAL);
            int size = style.dp(bar.getMax() <= 9 ? 10 : 7);
            stop.setSize(size, size);
            stop.setColor(style.muted);
            bar.setTickMarkTintList(null);
            bar.setTickMark(stop);
        }
        int inset = style.dp(timeline ? 26 : 14);
        bar.setPadding(inset, 0, inset, 0);
        bar.setMinimumHeight(style.dp(48));
    }

    void show() {
        LinearLayout panel = column();
        panel.setPadding(dp(19), dp(12), dp(19), dp(18));
        View handle = new View(host);
        handle.setBackground(style.rounded(style.divider, Color.TRANSPARENT, 2));
        LinearLayout.LayoutParams grip = new LinearLayout.LayoutParams(dp(36), dp(4));
        grip.gravity = Gravity.CENTER_HORIZONTAL;
        panel.addView(handle, grip);
        TextView header = style.heading("管理席位", 22);
        header.setPadding(0, dp(15), 0, dp(15));
        header.setIncludeFontPadding(false);
        panel.addView(header);

        ScrollView scroll = new ScrollView(host);
        LinearLayout body = column();
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        SelectionTrack.Viewport rail = new SelectionTrack.Viewport(host);
        rail.setHorizontalScrollBarEnabled(false);
        rail.setFillViewport(true);
        rail.setBackground(names.getBackground());
        rail.setClipToOutline(true);
        names.setBackground(null);
        rail.addView(names, new ScrollView.LayoutParams(-2, -2));
        body.addView(rail, new LinearLayout.LayoutParams(-1, -2));
        int initial = 0;
        for (int i = 0; i < labels.length; i++) {
            int slot = i;
            String member = trip.member(i);
            String reserved = store.reservedSeatName(trip, i);
            boolean self = member.equals(trip.localPerson);
            labels[i] = reserved.isEmpty() ? trip.nameOf(member) : reserved;
            if (self && i == 0 && labels.length > 1) initial = 1;
            String title = labels[i] + (self ? "（我）" : "");
            TextView tab = style.text(title, LedgerStyle.LABEL, style.muted);
            tab.setContentDescription(reserved.isEmpty() ? title : title + "，待接管");
            tab.setGravity(Gravity.CENTER);
            tab.setIncludeFontPadding(false);
            tab.setPadding(dp(12), dp(6), dp(12), dp(6));
            tab.setSingleLine();
            tab.setEllipsize(TextUtils.TruncateAt.END);
            tab.setMinimumHeight(dp(44));
            int available = Math.min(dp(LedgerStyle.FORM_MAX_WIDTH), style.windowWidth()) - dp(44);
            tab.setMinimumWidth(Math.max(dp(64), available / labels.length));
            tab.setMaxWidth(Math.max(dp(104), available - dp(70)));
            tab.setTypeface(LedgerStyle.MEDIUM);
            tab.setFocusable(true);
            tab.setOnClickListener(v -> {
                if (selected == slot) return;
                LedgerStyle.hapticTick(v);
                select(slot);
                rail.smoothScrollTo(v.getLeft() - (rail.getWidth() - v.getWidth()) / 2, 0);
            });
            names.addView(tab, new LinearLayout.LayoutParams(-2, -2, 1));
        }
        body.addView(content, new LinearLayout.LayoutParams(-1, -2));
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setBaselineAligned(false);
        footer.setPadding(0, dp(24), 0, 0);
        Button done = style.button("完成", LedgerStyle.Action.PRIMARY, dialog::dismiss);
        done.setTextSize(16);
        done.setMinHeight(dp(51));
        footer.addView(done, new LinearLayout.LayoutParams(0, -2, 2.2f));
        panel.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        select(initial);
        SheetViewport.show(dialog, style, panel, done);
        int index = initial;
        rail.post(() -> {
            View tab = names.getChildAt(index);
            rail.scrollTo(tab.getLeft() - (rail.getWidth() - tab.getWidth()) / 2, 0);
        });
    }

    private LedgerStore.Trip current() {
        LedgerStore.Trip latest = store.getTrip(trip.id);
        if (latest == null || latest.team == null || !trip.team.fingerprint.equals(latest.team.fingerprint)
                || !latest.team.joinedAt.equals(trip.team.joinedAt) || latest.removed != trip.removed
                || !latest.seatNames.equals(trip.seatNames) || !store.teamReady(latest))
            throw new IllegalStateException("成员已变更，请重新选择");
        return latest;
    }

    private void select(int slot) {
        String member = trip.member(slot);
        LedgerTotals.MemberPolicy rule;
        try { rule = store.memberPolicy(trip, member); }
        catch (Exception error) { failed(error); return; }
        boolean animate = selected >= 0;
        selected = slot;
        names.select(slot);
        for (int i = 0; i < labels.length; i++) {
            TextView tab = (TextView) names.getChildAt(i);
            tab.setSelected(i == slot);
            tab.setTextColor(i == slot ? style.primary : style.muted);
            tab.setTypeface(i == slot ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
        }
        content.removeAllViews();
        LinearLayout group = column();
        group.setBackground(style.rounded(style.nested, 0, 17));
        LinearLayout.LayoutParams block = new LinearLayout.LayoutParams(-1, -2);
        block.topMargin = dp(14);
        content.addView(group, block);

        LinearLayout start = row("分摊起点", R.drawable.ic_ledger_calendar);
        String from = "全部历史";
        if (rule != null && !"all_history".equals(rule.mode))
            from = DateTimeFormatter.ofPattern("MM/dd HH:mm", Locale.ROOT)
                    .format(Instant.ofEpochMilli(rule.effectiveAt).atZone(ZoneId.systemDefault()));
        if (rule != null && !rule.excluded.isEmpty()) from = "自定义";
        TextView value = style.text(from, LedgerStyle.LABEL, style.muted);
        value.setGravity(Gravity.END);
        value.setPadding(dp(4), 0, dp(4), 0);
        start.addView(value);
        start.addView(image(R.drawable.ic_ledger_next, style.muted), dp(17), dp(17));
        start.setOnClickListener(v -> {
            dialog.dismiss();
            try { edit(current(), member); } catch (Exception error) { failed(error); }
        });
        group.addView(start);
        LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, style.hairline());
        line.setMarginStart(dp(15));
        line.setMarginEnd(dp(15));
        View divider = new View(host);
        divider.setBackgroundColor(style.divider);
        group.addView(divider, line);

        LinearLayout share = row("参与平摊", R.drawable.ic_ledger_seats);
        Switch toggle = new Switch(host);
        toggle.setShowText(false);
        toggle.setSplitTrack(false);
        GradientDrawable track = style.rounded(style.primary, 0, 16);
        track.setSize(dp(51), dp(29));
        toggle.setTrackDrawable(track);
        int[][] states = {{android.R.attr.state_checked}, {}};
        ColorStateList trackColors = new ColorStateList(states, new int[]{style.primary, style.muted});
        GradientDrawable thumb = style.rounded(style.onPrimary, 0, 15);
        thumb.setSize(dp(29), dp(29));
        thumb.setColor(new ColorStateList(states, new int[]{style.onPrimary, style.page}));
        thumb.setStroke(dp(3), trackColors);
        toggle.setThumbTintList(null);
        toggle.setThumbDrawable(thumb);
        toggle.setChecked(rule == null || !rule.paused());
        toggle.setContentDescription(labels[slot] + "，参与平摊");
        toggle.setSwitchMinWidth(dp(51));
        toggle.setMinimumHeight(dp(48));
        toggle.setTrackTintList(trackColors);
        share.addView(toggle);
        share.setOnClickListener(v -> toggle.performClick());
        LedgerTotals.MemberPolicy[] latest = {rule};
        toggle.setOnCheckedChangeListener((button, enabled) -> {
            try {
                store.setMemberPaused(current(), member, latest[0], !enabled);
                latest[0] = store.memberPolicy(trip, member);
                LedgerStyle.hapticTick(button);
                changed();
            } catch (Exception error) {
                button.setOnCheckedChangeListener(null);
                button.setChecked(!enabled);
                dialog.dismiss();
                failed(error);
            }
        });
        group.addView(share);
        if (footer.getChildCount() > 1) footer.removeViewAt(0);
        boolean occupied = trip.seatNames.containsKey(member);
        boolean removable = !occupied && !trip.team.joinedAt.containsKey(member)
                && (store.reservedSeatName(trip, slot).isEmpty() || store.teamSeatCount(trip.id) == 1);
        if (!member.equals(trip.localPerson) && (occupied || removable)) {
            Button action = style.button(occupied ? "释放席位" : "删除空位", LedgerStyle.Action.OUTLINE, () -> {
                dialog.dismiss();
                try { release(current(), slot, labels[slot], occupied); } catch (Exception error) { failed(error); }
            });
            action.setTextSize(LedgerStyle.BODY);
            action.setMinHeight(dp(51));
            action.setPadding(dp(4), dp(8), dp(4), dp(8));
            int needed = LedgerStyle.textWidth(action) + dp(8);
            int available = Math.min(dp(LedgerStyle.FORM_MAX_WIDTH), style.windowWidth()) - dp(49);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Math.min(available / 2, Math.max(needed, Math.round(available / 3.2f))), -2);
            lp.setMarginEnd(dp(11));
            footer.addView(action, 0, lp);
        }
        if (animate) LedgerStyle.appear(content);
    }

    private ImageView image(int drawable, int color) {
        ImageView image = new ImageView(host);
        image.setImageResource(drawable);
        image.setColorFilter(color);
        return image;
    }

    private LinearLayout row(String text, int drawable) {
        LinearLayout row = new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(style.ripple(null, 14));
        row.setMinimumHeight(dp(59));
        row.setPadding(dp(15), dp(4), dp(15), dp(4));
        row.addView(image(drawable, style.primary), dp(22), dp(22));
        TextView label = style.text(text, 16, style.ink);
        label.setPaddingRelative(dp(10), 0, 0, 0);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }
}
