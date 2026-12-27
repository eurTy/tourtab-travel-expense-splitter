package com.rideledger;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.function.Supplier;

/** Keeps the category control and note text within one underlined field. */
final class NoteInput {
    final EditText field;
    final FrameLayout input;
    private final LedgerStyle style;
    private final Button categoryMenu;
    private final int fieldEndPadding;
    private final Supplier<List<String>> history;
    private long consumptionAt;
    private String consumptionZone = "";
    private TextView calendar;
    private ItineraryStrip strip;
    private ConsumptionSheet sheet;
    private ExpenseCategory category = ExpenseCategory.OTHER;
    private Runnable onCategoryChanged;
    private boolean categoryMenuVisible = true;

    NoteInput(EditText field, LedgerStyle style, String rawNote, Supplier<List<String>> history) {
        this.field = field;
        this.style = style;
        this.history = history;
        fieldEndPadding = field.getPaddingEnd();
        categoryMenu = style.button("", LedgerStyle.Action.QUIET, this::showCategories);
        categoryMenu.setTextSize(LedgerStyle.CAPTION);
        categoryMenu.setTypeface(Typeface.DEFAULT);
        categoryMenu.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{style.hint, style.muted}));
        int touch = style.dp(LedgerStyle.COMPACT_HEIGHT);
        categoryMenu.setMinWidth(touch);
        categoryMenu.setMinimumWidth(touch);
        int inset = style.dp(LedgerStyle.ITEM_GAP);
        categoryMenu.setPadding(inset, 0, inset, 0);
        categoryMenu.setSingleLine(true);
        input = new FrameLayout(field.getContext());
        input.addView(field, new FrameLayout.LayoutParams(-1, -2));
        input.addView(categoryMenu, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL));
        restore(rawNote);
    }

    String value() {
        String text = field.getText().toString();
        return category == ExpenseCategory.OTHER ? text : category.applyTo(text);
    }

    void setEnabled(boolean enabled) {
        field.setEnabled(enabled);
        categoryMenu.setEnabled(enabled);
        if (calendar != null) calendar.setEnabled(enabled);
    }

    void setOnCategoryChanged(Runnable listener) { onCategoryChanged = listener; }
    ExpenseCategory category() { return category; }

    void toggleCategory(ExpenseCategory chosen) {
        category = category == chosen ? ExpenseCategory.OTHER : chosen;
        updateCategory();
    }

    void hideCategoryMenu() {
        categoryMenuVisible = false;
        categoryMenu.setVisibility(View.GONE);
        field.setPaddingRelative(field.getPaddingStart(), field.getPaddingTop(),
                fieldEndPadding, field.getPaddingBottom());
    }

    private void restore(String note) {
        category = ExpenseCategory.explicit(note);
        field.setText(category == ExpenseCategory.OTHER ? note : ExpenseCategory.details(note));
        field.setSelection(field.getText().length());
        updateCategory();
    }

    private void updateCategory() {
        boolean selected = category != ExpenseCategory.OTHER;
        categoryMenu.setText(selected ? category.label + " ⌄" : "分类 ⌄");
        categoryMenu.setContentDescription(selected ? "备注分类，" + category.label : "选择备注分类");
        categoryMenu.setSelected(selected);
        int extraEnd = 0;
        if (categoryMenuVisible) {
            categoryMenu.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            extraEnd = categoryMenu.getMeasuredWidth();
        }
        field.setPaddingRelative(field.getPaddingStart(), field.getPaddingTop(),
                fieldEndPadding + extraEnd, field.getPaddingBottom());
        if (onCategoryChanged != null) onCategoryChanged.run();
    }

    private void showCategories() {
        List<String> choices = new ArrayList<>();
        for (ExpenseCategory choice : ExpenseCategory.SHORTCUTS) choices.add(choice.label);
        int selected = ExpenseCategory.SHORTCUTS.indexOf(category);
        style.showChoices(categoryMenu, choices, selected, index -> {
            category = index == selected ? ExpenseCategory.OTHER : ExpenseCategory.SHORTCUTS.get(index);
            updateCategory();
        });
    }

    void bindItinerary(LedgerStore store, LedgerStore.Trip trip, long when, String zone) {
        LinearLayout row = (LinearLayout) input.getParent();
        calendar = style.icon(R.drawable.ic_ledger_calendar, "消费时间", () -> openTime(null));
        calendar.setMaxLines(2);
        int textSize = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12,
                field.getResources().getDisplayMetrics()));
        calendar.setAutoSizeTextTypeUniformWithConfiguration(Math.min(style.dp(9), textSize - 1),
                textSize, 1, TypedValue.COMPLEX_UNIT_PX);
        calendar.setTypeface(LedgerStyle.MEDIUM);
        calendar.setFontFeatureSettings("tnum");
        calendar.setIncludeFontPadding(false);
        calendar.setGravity(Gravity.CENTER);
        row.addView(calendar, row.indexOfChild(input) + 1, new LinearLayout.LayoutParams(style.dp(48), style.dp(48)));
        View camera = row.getChildAt(row.indexOfChild(calendar) + 1);
        if (camera != null) ((LinearLayout.LayoutParams) camera.getLayoutParams()).setMarginStart(0);
        setConsumptionTime(when, zone);
        strip = new ItineraryStrip(this, style, store, trip.id, history);
        input.addView(strip, new FrameLayout.LayoutParams(-1, style.dp(44), Gravity.CENTER_VERTICAL));
        field.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                if (sheet != null) sheet.dismiss();
            }
        });
    }

    long consumptionAt() { return consumptionAt; }
    void showWithSuggestions(View categories) { strip.categories = categories; }
    String consumptionZone() { return consumptionZone; }

    void setConsumptionTime(long when, String zone) {
        consumptionAt = when;
        consumptionZone = when == 0 ? "" : zone;
        if (calendar == null) return;
        if (when == 0) {
            calendar.setForeground(field.getContext().getDrawable(R.drawable.ic_ledger_calendar));
            calendar.setText("");
            calendar.setContentDescription("消费时间");
            calendar.setTooltipText("消费时间");
        } else {
            String date = ExpenseTime.format(when, zone);
            calendar.setForeground(null);
            calendar.setText(date.substring(5, 10).replace('-', '/') + "\n" + date.substring(11));
            calendar.setContentDescription("消费时间 " + date + " " + zone);
            calendar.setTooltipText("消费时间 " + date.substring(5));
        }
    }

    private void openTime(ItinerarySuggestions.Stop pending) {
        FormInput.hideSystemKeyboard(field);
        sheet = new ConsumptionSheet(field.getContext(), style, consumptionAt, consumptionZone, pending,
                (when, zone) -> {
                    setConsumptionTime(when, zone);
                    if (pending != null) fill(pending.place);
                });
    }

    void chooseStop(ItinerarySuggestions.Stop stop) {
        if (stop.confirmDate) {
            openTime(stop);
            return;
        }
        ZoneId zone = TimeZone.getTimeZone(stop.zone).toZoneId();
        long now = System.currentTimeMillis();
        LocalTime time = Instant.ofEpochMilli(now).atZone(zone).toLocalTime().withSecond(0).withNano(0);
        long millis = ConsumptionSheet.resolve(stop.day, time, false, zone, consumptionAt, now);
        if (millis <= 0 || millis > 253402300799999L) {
            openTime(stop);
            return;
        }
        setConsumptionTime(millis, stop.zone);
        fill(stop.place);
    }

    void chooseNote(String raw) {
        if (category == ExpenseCategory.OTHER) restore(raw);
        else fill(ExpenseCategory.details(raw));
    }

    private void fill(String text) {
        field.setText(text);
        field.setSelection(field.length());
    }
}
