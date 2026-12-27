package com.rideledger;

import android.app.Dialog;
import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.TimeZone;
import java.util.function.BiConsumer;

/** Local calendar values are committed only by confirmation, never by scrolling the wheels. */
final class ConsumptionSheet {
    private final LedgerStyle style;
    private final ZoneId zone;
    private final String zoneName;
    private final Dialog dialog;
    private final ConsumptionWheel month, days, hours, minutes;
    private final TextView error;
    private final Runnable clockTick = this::refreshClock;
    private LocalDate day;
    private LocalTime time;
    private boolean dateEdited, timeEdited;
    private int preferredDay;

    ConsumptionSheet(Context context, LedgerStyle style, long selected, String savedZone,
                     ItinerarySuggestions.Stop stop, BiConsumer<Long, String> apply) {
        this.style = style;
        zoneName = stop != null ? stop.zone : selected > 0 ? savedZone : TimeZone.getDefault().getID();
        zone = TimeZone.getTimeZone(zoneName).toZoneId();
        ZonedDateTime initial = selected == 0 ? ZonedDateTime.now(zone) : Instant.ofEpochMilli(selected).atZone(zone);
        day = stop != null ? stop.day : initial.toLocalDate();
        preferredDay = day.getDayOfMonth();
        dateEdited = stop != null;
        time = initial.toLocalTime().withSecond(0).withNano(0);

        dialog = new Dialog(context, R.style.LedgerSheetHost);
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        int inset = style.dp(LedgerStyle.PAGE_INSET);
        panel.setPadding(inset, style.dp(12), inset, inset);
        ScrollView scroll = new ScrollView(context);
        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));

        View handle = new View(context);
        handle.setBackground(style.rounded(style.divider, 0, 3));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(style.dp(36), style.dp(4));
        size.gravity = Gravity.CENTER_HORIZONTAL;
        body.addView(handle, size);

        TextView title = style.heading(stop == null ? "消费时间" : stop.place + " · 确认日期", 16);
        if (selected > 0 && stop == null) {
            Button clear = style.button("清除", LedgerStyle.Action.QUIET, () -> {
                apply.accept(0L, "");
                dialog.dismiss();
            });
            clear.setContentDescription("清除消费时间，按记账时间计算");
            body.addView(style.fittingRow(title, clear), spacing(4));
        } else body.addView(title, spacing(12));
        if (!zoneName.equals(TimeZone.getDefault().getID()))
            body.addView(style.text(zoneName, LedgerStyle.CAPTION, style.muted));

        error = style.text("", LedgerStyle.CAPTION, style.warning);
        error.setVisibility(View.GONE);
        month = new ConsumptionWheel(context, style, "月", 1, 12, day.getMonthValue(), this::changeMonth);
        days = new ConsumptionWheel(context, style, "日", 1, day.lengthOfMonth(), preferredDay, n -> changeDay());
        hours = new ConsumptionWheel(context, style, "时", 0, 23, time.getHour(), n -> changeClock());
        minutes = new ConsumptionWheel(context, style, "分", 0, 59, time.getMinute(), n -> changeClock());

        FrameLayout picker = new FrameLayout(context);
        View band = new View(context);
        int rowHeight = month.rowHeight();
        band.setBackground(style.rounded(style.soft, 0, 10));
        picker.addView(band, new FrameLayout.LayoutParams(-1, rowHeight, Gravity.CENTER));
        LinearLayout row = new LinearLayout(context);
        row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        row.setPadding(style.dp(6), 0, style.dp(6), 0);
        row.setGravity(Gravity.CENTER);
        row.addView(month, new LinearLayout.LayoutParams(0, -1, 1.15f));
        row.addView(days, new LinearLayout.LayoutParams(0, -1, 1.15f));
        LinearLayout.LayoutParams clockStart = new LinearLayout.LayoutParams(0, -1, .86f);
        clockStart.setMarginStart(style.dp(12));
        row.addView(hours, clockStart);
        TextView colon = style.text(":", 16, style.title);
        colon.setTypeface(LedgerStyle.MEDIUM);
        colon.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.min(colon.getTextSize(), rowHeight * .60f));
        colon.setSingleLine();
        colon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        colon.setGravity(Gravity.CENTER);
        colon.setIncludeFontPadding(false);
        row.addView(colon, new LinearLayout.LayoutParams(style.dp(12), -1));
        row.addView(minutes, new LinearLayout.LayoutParams(0, -1, .86f));
        picker.addView(row, new FrameLayout.LayoutParams(-1, Math.round(rowHeight * ConsumptionWheel.VISIBLE_ROWS)));
        body.addView(picker, spacing(6));
        body.addView(error);

        LinearLayout actions = new LinearLayout(context);
        Button cancel = style.button("取消", LedgerStyle.Action.QUIET, dialog::dismiss);
        Button done = style.button("确定", LedgerStyle.Action.PRIMARY, () -> {
            month.settle();
            days.settle();
            hours.settle();
            minutes.settle();
            long millis = resolve(day, time, timeEdited, zone, selected, System.currentTimeMillis());
            if (millis == Long.MIN_VALUE) {
                error.setText("该时刻不存在，请调整时间");
                error.setVisibility(View.VISIBLE);
                return;
            }
            if (millis <= 0 || millis > 253402300799999L) {
                error.setText("日期超出范围");
                error.setVisibility(View.VISIBLE);
                return;
            }
            apply.accept(millis, zoneName);
            dialog.dismiss();
        });
        actions.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams confirm = new LinearLayout.LayoutParams(0, -2, 2.2f);
        confirm.setMarginStart(style.dp(8));
        actions.addView(done, confirm);
        panel.addView(actions, spacing(12));
        SheetViewport.show(dialog, style, panel, cancel);
        if (selected == 0) {
            dialog.setOnDismissListener(d -> minutes.removeCallbacks(clockTick));
            refreshClock();
        }
    }

    void dismiss() { dialog.dismiss(); }

    // Only the month wheel carries into the next or preceding year.
    static LocalDate shiftMonth(LocalDate day, int steps) {
        return day.plusMonths(steps);
    }

    private void changeMonth(int steps) {
        dateEdited = true;
        day = shiftMonth(day, steps);
        // Keep the user's intended day when scrolling past a shorter month.
        day = day.withDayOfMonth(Math.min(preferredDay, day.lengthOfMonth()));
        days.setRange(1, day.lengthOfMonth(), day.getDayOfMonth());
        error.setVisibility(View.GONE);
    }

    private void changeDay() {
        dateEdited = true;
        preferredDay = days.value();
        day = day.withDayOfMonth(preferredDay);
        error.setVisibility(View.GONE);
    }

    private void changeClock() {
        timeEdited = true;
        time = LocalTime.of(hours.value(), minutes.value());
        minutes.removeCallbacks(clockTick);
        error.setVisibility(View.GONE);
    }

    // Untouched time follows the device clock, including a minute change while the sheet is open.
    private void refreshClock() {
        if (timeEdited || !dialog.isShowing()) return;
        long now = System.currentTimeMillis();
        ZonedDateTime local = Instant.ofEpochMilli(now).atZone(zone);
        if (!dateEdited && !day.equals(local.toLocalDate())) {
            day = local.toLocalDate();
            preferredDay = day.getDayOfMonth();
            month.setRange(1, 12, day.getMonthValue());
            days.setRange(1, day.lengthOfMonth(), preferredDay);
        }
        time = local.toLocalTime().withSecond(0).withNano(0);
        hours.setRange(0, 23, time.getHour());
        minutes.setRange(0, 59, time.getMinute());
        minutes.postDelayed(clockTick, 60_000 - now % 60_000 + 25);
    }

    // A new "today" choice must not round back across a join/return earlier in this minute.
    // When editing an existing selection, keep its exact instant, including DST overlap offset.
    static long resolve(LocalDate day, LocalTime time, boolean timeEdited, ZoneId zone, long selected, long now) {
        ZonedDateTime base = Instant.ofEpochMilli(selected > 0 ? selected : now).atZone(zone);
        if (!timeEdited && day.equals(base.toLocalDate())) return selected > 0 ? selected : now;
        LocalDateTime requested = day.atTime(timeEdited ? time : base.toLocalTime());
        if (zone.getRules().getValidOffsets(requested).isEmpty()) return Long.MIN_VALUE;
        return ZonedDateTime.ofLocal(requested, zone, base.getOffset()).toInstant().toEpochMilli();
    }

    private LinearLayout.LayoutParams spacing(int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = style.dp(top);
        return params;
    }
}
