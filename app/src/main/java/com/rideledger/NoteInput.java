package com.rideledger;

import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.LinearLayout.LayoutParams;
import android.widget.ScrollView;
import android.widget.TextView;

/** Manual expense note, with a separate category row and an explicit time picker. */
final class NoteInput {
    final EditText field;
    final HorizontalScrollView categoryScroll;
    private final LinearLayout categoryChips;
    private final LedgerStyle style;
    private long consumptionAt;
    private String consumptionZone = "";
    private TextView calendar;
    private ConsumptionSheet sheet;
    private ExpenseCategory category;

    NoteInput(EditText field, LedgerStyle style, String rawNote) {
        this.field = field;
        this.style = style;
        category = ExpenseCategory.explicit(rawNote);
        field.setText(category == ExpenseCategory.OTHER ? rawNote : ExpenseCategory.details(rawNote));
        field.setSelection(field.length());

        categoryChips = new LinearLayout(field.getContext());
        categoryChips.setOrientation(LinearLayout.HORIZONTAL);
        categoryChips.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < ExpenseCategory.SHORTCUTS.size(); i++) {
            ExpenseCategory choice = ExpenseCategory.SHORTCUTS.get(i);
            TextView chip = style.text(choice.label, LedgerStyle.CAPTION, style.ink);
            chip.setTypeface(LedgerStyle.MEDIUM);
            chip.setGravity(Gravity.CENTER);
            chip.setIncludeFontPadding(false);
            chip.setSingleLine(true);
            chip.setMinHeight(dp(44));
            chip.setMinWidth(dp(44));
            chip.setCompoundDrawablesRelativeWithIntrinsicBounds(choice.iconRes, 0, 0, 0);
            chip.setCompoundDrawablePadding(dp(5));
            chip.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(
                    LedgerCharts.categoryColor(field.getContext(), choice)));
            GradientDrawable selected = style.rounded(style.soft, 0, LedgerStyle.PILL_RADIUS);
            selected.setStroke(Math.max(dp(1), Math.round(1.5f * field.getResources().getDisplayMetrics().density)), style.ink);
            android.graphics.drawable.StateListDrawable faces = new android.graphics.drawable.StateListDrawable();
            faces.addState(new int[]{android.R.attr.state_selected}, selected);
            faces.addState(new int[0], style.rounded(style.soft, 0, LedgerStyle.PILL_RADIUS));
            chip.setBackground(style.ripple(faces, LedgerStyle.PILL_RADIUS));
            chip.setPadding(dp(11), dp(4), dp(11), dp(4));
            chip.setFocusable(true);
            LedgerStyle.pressFeedback(chip);
            chip.setTag(choice);
            chip.setContentDescription("分类快捷选择，" + choice.label);
            chip.setOnClickListener(v -> {
                LedgerStyle.hapticTick(v);
                category = category == choice ? ExpenseCategory.OTHER : choice;
                updateCategoryChips();
            });
            LayoutParams chipParams = new LayoutParams(-2, -2);
            if (i + 1 < ExpenseCategory.SHORTCUTS.size()) chipParams.setMarginEnd(dp(8));
            categoryChips.addView(chip, chipParams);
        }
        categoryScroll = new HorizontalScrollView(field.getContext());
        categoryScroll.setHorizontalScrollBarEnabled(false);
        categoryScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        categoryScroll.addView(categoryChips, new HorizontalScrollView.LayoutParams(-2, -2));
        updateCategoryChips();
    }

    String value() {
        String text = field.getText().toString();
        return category == ExpenseCategory.OTHER ? text : category.applyTo(text);
    }

    void setEnabled(boolean enabled) {
        field.setEnabled(enabled);
        if (calendar != null) calendar.setEnabled(enabled);
        for (int i = 0; i < categoryChips.getChildCount(); i++) categoryChips.getChildAt(i).setEnabled(enabled);
    }

    void setCategoryTextSize(float size) {
        for (int i = 0; i < categoryChips.getChildCount(); i++)
            ((TextView) categoryChips.getChildAt(i)).setTextSize(size);
    }

    private void updateCategoryChips() {
        for (int i = 0; i < categoryChips.getChildCount(); i++) {
            TextView chip = (TextView) categoryChips.getChildAt(i);
            boolean active = chip.getTag() == category;
            chip.setSelected(active);
            chip.setTextColor(style.ink);
            chip.setTypeface(active ? android.graphics.Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
        }
    }

    void fitCategoryChips(int width) {
        int count = categoryChips.getChildCount();
        if (count == 0 || width <= 0) return;
        // Measure the bold selection too. Switching category must not move the last chip.
        android.text.TextPaint measure = new android.text.TextPaint(((TextView) categoryChips.getChildAt(0)).getPaint());
        measure.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        int label = 0;
        for (ExpenseCategory choice : ExpenseCategory.SHORTCUTS)
            label = Math.max(label, (int) Math.ceil(measure.measureText(choice.label)));
        int gap = dp(width < dp(300) ? 4 : 6);
        int slot = Math.max(dp(44), (width - (count - 1) * gap) / count);
        int iconGap = dp(slot < dp(68) ? 3 : 4);
        int size = Math.min(dp(width < dp(310) ? 18 : 20), slot - label - iconGap - dp(9));
        boolean vertical = size < dp(16);
        if (vertical) size = dp(18);
        // Only the system's largest text settings can exceed a whole slot, even when stacked.
        int chipWidth = Math.max(slot, label + dp(8));
        int side = Math.max(0, (chipWidth - label - size - iconGap) / 2);
        for (int i = 0; i < count; i++) {
            TextView chip = (TextView) categoryChips.getChildAt(i);
            android.graphics.drawable.Drawable[] drawables = chip.getCompoundDrawablesRelative();
            android.graphics.drawable.Drawable icon = drawables[0] != null ? drawables[0] : drawables[1];
            icon.setBounds(0, 0, size, size);
            chip.setCompoundDrawablesRelative(vertical ? null : icon, vertical ? icon : null, null, null);
            chip.setCompoundDrawablePadding(vertical ? dp(2) : iconGap);
            LayoutParams params = (LayoutParams) chip.getLayoutParams();
            int margin = i + 1 < count ? gap : 0;
            if (params.width != chipWidth || params.getMarginEnd() != margin) {
                params.width = chipWidth;
                params.setMarginEnd(margin);
                chip.setLayoutParams(params);
            }
            chip.setPaddingRelative(vertical ? 0 : side, dp(4), 0, dp(4));
            chip.setGravity((vertical ? Gravity.CENTER_HORIZONTAL : Gravity.START) | Gravity.CENTER_VERTICAL);
        }
    }

    void bindTime(long when, String zone) {
        LinearLayout row = (LinearLayout) field.getParent();
        calendar = style.icon(R.drawable.ic_ledger_calendar, "消费时间", this::openTime);
        calendar.setMaxLines(2);
        int textSize = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13,
                field.getResources().getDisplayMetrics()));
        calendar.setAutoSizeTextTypeUniformWithConfiguration(Math.min(style.dp(9), textSize - 1),
                textSize, 1, TypedValue.COMPLEX_UNIT_PX);
        calendar.setTypeface(LedgerStyle.MEDIUM);
        calendar.setFontFeatureSettings("tnum");
        calendar.setIncludeFontPadding(false);
        calendar.setGravity(Gravity.CENTER);
        row.addView(calendar, row.indexOfChild(field) + 1, new LayoutParams(style.dp(48), style.dp(48)));
        View camera = row.getChildAt(row.indexOfChild(calendar) + 1);
        if (camera != null) ((LayoutParams) camera.getLayoutParams()).setMarginStart(0);
        setConsumptionTime(when, zone);
        // Android scrolls to the caret. Keep the full row above the dock when the keyboard opens.
        View.OnLayoutChangeListener reveal = (view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (b - t >= oldB - oldT || !field.hasFocus()) return;
            row.post(() -> {
                if (!field.hasFocus() || !FormInput.keyboardVisible(field)) return;
                int bottom = row.getHeight() + dp(8);
                int withCategories = categoryScroll.getBottom() - row.getTop() + dp(8);
                if (withCategories <= view.getHeight()) bottom = Math.max(bottom, withCategories);
                row.requestRectangleOnScreen(new Rect(0, 0, row.getWidth(), bottom), true);
            });
        };
        field.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            private ScrollView scroll;
            @Override public void onViewAttachedToWindow(View view) {
                for (ViewParent p = row.getParent(); p != null; p = p.getParent()) {
                    if (p instanceof ScrollView) {
                        scroll = (ScrollView) p;
                        scroll.addOnLayoutChangeListener(reveal);
                        break;
                    }
                }
            }
            @Override public void onViewDetachedFromWindow(View view) {
                if (scroll != null) scroll.removeOnLayoutChangeListener(reveal);
                scroll = null;
                if (sheet != null) sheet.dismiss();
            }
        });
    }

    long consumptionAt() { return consumptionAt; }
    String consumptionZone() { return consumptionZone; }

    void fitAccessories(View camera, boolean compact) {
        int size = dp(compact ? 44 : 48);
        for (View button : new View[]{calendar, camera}) {
            LayoutParams params = (LayoutParams) button.getLayoutParams();
            if (params.width == size && params.height == size) continue;
            params.width = params.height = size;
            button.setLayoutParams(params);
        }
    }

    private void setConsumptionTime(long when, String zone) {
        consumptionAt = when;
        consumptionZone = when == 0 ? "" : zone;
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

    private void openTime() {
        FormInput.hideSystemKeyboard(field);
        sheet = new ConsumptionSheet(field.getContext(), style, consumptionAt, consumptionZone, this::setConsumptionTime);
    }

    private int dp(int value) { return style.dp(value); }
}
