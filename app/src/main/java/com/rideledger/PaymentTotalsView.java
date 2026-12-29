package com.rideledger;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;

/** Displays amounts in their original currencies without using an editable amount field. */
final class PaymentTotalsView extends LinearLayout {
    private static final String LABEL = "实付合计";
    private final LedgerStyle style;
    private final boolean compact;
    private final TextView caption;
    private final LinearLayout values;

    PaymentTotalsView(Context context, LedgerStyle style, boolean compact) {
        super(context);
        this.style = style;
        this.compact = compact;
        setOrientation(VERTICAL);
        setBaselineAligned(false);
        setGravity(Gravity.CENTER_VERTICAL);
        caption = totalLine(style);
        addView(caption, new LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        values = new LinearLayout(context);
        values.setOrientation(VERTICAL);
        addView(values, new LayoutParams(MATCH_PARENT, WRAP_CONTENT));
    }

    // A scaled space can change width during font shaping and push the currency
    // off the line. Reserve an exact pixel gap without changing the spoken text.
    private static final class AmountGap extends ReplacementSpan {
        private final int pixels;

        AmountGap(int pixels) { this.pixels = pixels; }

        @Override public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            return pixels;
        }

        @Override public void draw(Canvas canvas, CharSequence text, int start, int end, float x,
                                   int top, int y, int bottom, Paint paint) { }
    }

    static TextView totalLine(LedgerStyle style) {
        TextView line = style.text("", 19, style.title);
        line.setTypeface(LedgerStyle.MEDIUM);
        line.setFontFeatureSettings("tnum");
        line.setIncludeFontPadding(false);
        line.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (r - l == oldR - oldL) return;
            String raw = line.getText().toString();
            int separator = raw.indexOf(' ');
            if (raw.startsWith(LABEL + " ") || raw.startsWith("分摊合计 "))
                setTotal(line, style, raw.substring(0, separator), raw.substring(separator + 1));
        });
        return line;
    }

    static void setTotal(TextView line, LedgerStyle style, String label, String amount) {
        line.setTextSize(19);
        line.setTextColor(style.title);
        int n = label.length();
        SpannableStringBuilder text = style.styledMoney(label + " " + amount, 1f, .73f);
        text.setSpan(new RelativeSizeSpan(.74f), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(style.muted), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int available = line.getWidth() - line.getCompoundPaddingLeft() - line.getCompoundPaddingRight();
        if (available > 0) {
            int labelWidth = (int) Math.ceil(Layout.getDesiredWidth(text, 0, n, line.getPaint()));
            int amountWidth = (int) Math.ceil(Layout.getDesiredWidth(text, n + 1, text.length(), line.getPaint()));
            int gap = available - labelWidth - amountWidth - style.dp(2);
            if (gap >= style.dp(6))
                text.setSpan(new AmountGap(gap), n, n + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        line.setText(text);
    }

    void show(Map<String, Long> totals, String fallbackCurrency) {
        clearRows();
        if (compact && totals.size() <= 1) {
            Map.Entry<String, Long> value = totals.isEmpty() ? null : totals.entrySet().iterator().next();
            String amount = value == null ? Money.format(0, fallbackCurrency) : Money.format(value.getValue(), value.getKey());
            setTotal(caption, style, LABEL, amount);
            return;
        }
        caption.setText(LABEL);
        values.setVisibility(VISIBLE);
        for (Map.Entry<String, Long> value : totals.entrySet()) {
            LinearLayout row = new LinearLayout(getContext());
            row.setGravity(Gravity.CENTER_VERTICAL);
            int maxTextSize = compact ? 19 : LedgerStyle.PAGE_TITLE;
            TextView amount = style.text(Money.amountText(value.getValue(), value.getKey()), maxTextSize, style.title);
            amount.setGravity(Gravity.END);
            amount.setTypeface(LedgerStyle.MEDIUM);
            amount.setFontFeatureSettings("tnum");
            amount.setIncludeFontPadding(false);
            amount.setMaxLines(1);
            amount.setAutoSizeTextTypeUniformWithConfiguration(LedgerStyle.CAPTION, maxTextSize, 1, TypedValue.COMPLEX_UNIT_SP);
            row.addView(amount, new LayoutParams(0, WRAP_CONTENT, 1));

            TextView code = style.text(value.getKey(), LedgerStyle.LABEL, style.title);
            code.setGravity(Gravity.END);
            code.setIncludeFontPadding(false);
            LayoutParams codeSize = new LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
            codeSize.setMarginStart(style.dp(5));
            row.addView(code, codeSize);

            LayoutParams rowSize = new LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            rowSize.topMargin = values.getChildCount() > 0 ? style.dp(8) : 0;
            values.addView(row, rowSize);
        }
    }

    void showError(String message) {
        clearRows();
        caption.setGravity(Gravity.START);
        caption.setText(message);
    }

    private void clearRows() {
        values.removeAllViews();
        values.setVisibility(GONE);
        caption.setTextSize(LedgerStyle.LABEL);
        caption.setTextColor(style.muted);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        boolean inline = values.getVisibility() == VISIBLE && width >= style.dp(248)
                && width - LedgerStyle.textWidth(caption) >= style.dp(180);
        int direction = inline ? HORIZONTAL : VERTICAL;
        if (getOrientation() != direction) {
            setOrientation(direction);
            caption.setLayoutParams(new LayoutParams(inline ? WRAP_CONTENT : MATCH_PARENT, WRAP_CONTENT));
            LayoutParams params = new LayoutParams(inline ? 0 : MATCH_PARENT, WRAP_CONTENT, inline ? 1 : 0);
            if (inline) params.setMarginStart(style.dp(8));
            values.setLayoutParams(params);
        }
        super.onMeasure(widthSpec, heightSpec);
    }
}
