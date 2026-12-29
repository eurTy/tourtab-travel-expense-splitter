package com.rideledger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/** Lightweight low-saturation Canvas charts matching TourTab glass surfaces. */
final class LedgerCharts {
    private LedgerCharts() {}

    /** One display order for expenses and cash. Payment dates, not arrival order or future use
     * dates, decide when a currency first appeared. A tie is resolved by ISO code. */
    static Comparator<String> currencyOrder(List<LedgerReview.Row> records) {
        Map<String, Long> first = new HashMap<>();
        for (LedgerReview.Row row : records) {
            LedgerStore.Event event = row.event;
            if ("exchange".equals(event.kind)) {
                first.merge(event.data.optString("fromCurrency"), event.at, Math::min);
                first.merge(event.data.optString("toCurrency"), event.at, Math::min);
            } else if ("expense".equals(event.kind) && event.data.has("payments")) {
                try {
                    for (String code : ExpensePayments.read(event.data).totalsByCurrency().keySet())
                        first.merge(code, event.at, Math::min);
                } catch (org.json.JSONException | IllegalArgumentException invalid) {
                    // An invalid row has no place in the chart. Leave its warning in the ledger.
                }
            } else {
                first.merge(event.data.optString("currency"), event.at, Math::min);
            }
        }
        return Comparator.comparingInt((String code) -> "CNY".equals(code) ? 0 : 1)
                .thenComparingLong(code -> first.getOrDefault(code, Long.MAX_VALUE))
                .thenComparing(Comparator.naturalOrder());
    }

    static int categoryColor(Context context, ExpenseCategory category) {
        switch (category) {
            case TRANSPORT: return context.getColor(R.color.ledger_cat_transport);
            case LODGING: return context.getColor(R.color.ledger_cat_lodging);
            case MEALS: return context.getColor(R.color.ledger_cat_meals);
            case SUPPLIES: return context.getColor(R.color.ledger_cat_supplies);
            default: return context.getColor(R.color.ledger_cat_other);
        }
    }

    static int recordColor(Context context, String filter, ExpenseCategory category) {
        switch (filter) {
            case LedgerReview.CASH_FILTER: return context.getColor(R.color.ledger_cash_in_fg);
            case "transfer": return context.getColor(R.color.ledger_cash_repay_fg);
            case "exchange": return context.getColor(R.color.ledger_cash_exchange_fg);
            default: return categoryColor(context, category);
        }
    }

    private static final int[] MEMBER_COLORS = {
            R.color.ledger_member_1, R.color.ledger_member_2, R.color.ledger_member_3,
            R.color.ledger_member_4, R.color.ledger_member_5
    };

    static int memberColor(Context context, int seatIndex) {
        // Empty seats and per-currency filtering must never change another member's color.
        return context.getColor(seatIndex >= 0 && seatIndex < MEMBER_COLORS.length
                ? MEMBER_COLORS[seatIndex] : R.color.ledger_muted);
    }

    static int neutralTone(LedgerStyle style, int index) {
        int[] alphas = {220, 94, 156, 55};
        int alpha = alphas[Math.min(Math.abs(index), alphas.length - 1)];
        return Color.argb(alpha, Color.red(style.ink), Color.green(style.ink), Color.blue(style.ink));
    }

    static final class Slice {
        final String label;
        final double value;
        final int color;
        final String valueText, percentText;

        Slice(String label, double value, int color, String valueText) {
            this(label, value, color, valueText, "");
        }

        Slice(String label, double value, int color, String valueText, String percentText) {
            this.label = label;
            this.value = Math.max(0d, value);
            this.color = color;
            this.valueText = valueText;
            this.percentText = percentText;
        }
    }

    // Keep even a single minor unit visible. Only arc geometry is adjusted, never its label.
    // Drawing and hit testing must use the same boundaries.
    static float[] sliceSweeps(List<Slice> slices, double total) {
        float[] angles = new float[slices.size()];
        if (total <= 0d) return angles;
        double sum = 0d;
        for (int i = 0; i < angles.length; i++) {
            double value = slices.get(i).value;
            angles[i] = value > 0d ? (float) Math.max(2.4d, 360d * value / total) : 0f;
            sum += angles[i];
        }
        if (sum > 0d) {
            for (int i = 0; i < angles.length; i++) angles[i] *= 360d / sum;
        }
        return angles;
    }

    /** Interactive animated donut ring with thin gaps and center readout. */
    static final class DonutChartView extends View {
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint centerTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint centerSubPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private List<Slice> slices = Collections.emptyList();
        private float[] sweeps = new float[0];
        private double total;
        private String currency = "";
        private int selectedIndex = -1;
        private float progress = 1f;
        private ValueAnimator animator;
        private IntConsumer onSelect;

        DonutChartView(Context context, LedgerStyle style) {
            super(context);
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeCap(Paint.Cap.BUTT);
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setColor(style.soft);
            centerTitlePaint.setColor(style.title);
            centerTitlePaint.setTextAlign(Paint.Align.CENTER);
            centerTitlePaint.setTypeface(Typeface.DEFAULT_BOLD);
            centerSubPaint.setColor(style.muted);
            centerSubPaint.setTextAlign(Paint.Align.CENTER);
            centerSubPaint.setTypeface(Typeface.DEFAULT);
            setClickable(true);
            setFocusable(true);
        }

        void setOnSliceSelected(IntConsumer listener) {
            onSelect = listener;
        }

        void setSelectedIndex(int index) {
            int next = index >= 0 && index < slices.size() ? index : -1;
            if (selectedIndex == next) return;
            selectedIndex = next;
            invalidate();
        }

        void setData(List<Slice> data, String currency, boolean animate) {
            List<Slice> copy = new ArrayList<>();
            double sum = 0d;
            for (Slice slice : data) {
                if (slice.value > 0d) {
                    copy.add(slice);
                    sum += slice.value;
                }
            }
            slices = copy;
            total = sum;
            sweeps = sliceSweeps(copy, sum);
            this.currency = currency;
            selectedIndex = -1;
            if (animator != null) animator.cancel();
            if (animate && ValueAnimator.areAnimatorsEnabled() && total > 0d) {
                progress = 0f;
                animator = ValueAnimator.ofFloat(0f, 1f);
                animator.setDuration(420);
                animator.setInterpolator(LedgerStyle.EASE);
                animator.addUpdateListener(anim -> {
                    progress = (float) anim.getAnimatedValue();
                    invalidate();
                });
                animator.start();
            } else {
                progress = 1f;
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float baseStroke = dp(9);
            float activeStroke = dp(12);
            float pad = activeStroke / 2f + dp(2);
            float size = Math.min(getWidth(), getHeight()) - pad * 2f;
            if (size <= 0) return;
            float left = (getWidth() - size) / 2f;
            float top = (getHeight() - size) / 2f;
            bounds.set(left, top, left + size, top + size);

            trackPaint.setStrokeWidth(baseStroke);
            canvas.drawArc(bounds, 0f, 360f, false, trackPaint);

            if (total > 0d && !slices.isEmpty()) {
                float start = -90f;
                float maxSweep = 360f * progress;
                for (int i = 0; i < slices.size(); i++) {
                    Slice s = slices.get(i);
                    float full = sweeps[i];
                    float gap = slices.size() > 1 ? Math.min(3.2f, full * .25f) : 0f;
                    float sweep = Math.max(0f, Math.min(full, maxSweep - (start + 90f)));
                    if (sweep > gap) {
                        arcPaint.setColor(s.color);
                        arcPaint.setAlpha(selectedIndex < 0 || selectedIndex == i ? 255 : 224);
                        arcPaint.setStrokeWidth(selectedIndex == i ? activeStroke : baseStroke);
                        canvas.drawArc(bounds, start + gap / 2f, sweep - gap, false, arcPaint);
                    }
                    start += full;
                }
            }

            // The amount is already above the ring. Keep its unit legible, even for long amounts.
            boolean picked = selectedIndex >= 0 && selectedIndex < slices.size();
            String titleText = picked ? slices.get(selectedIndex).percentText : currency;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float sp = getResources().getDisplayMetrics().scaledDensity;
            centerTitlePaint.setTextSize(Math.min((picked ? 13f : 15f) * sp, dp(18)));
            centerSubPaint.setTextSize(Math.min(10.5f * sp, dp(12)));
            float available = size - activeStroke - dp(8);
            float desired = centerTitlePaint.measureText(titleText);
            if (desired > available && available > 0f)
                centerTitlePaint.setTextSize(centerTitlePaint.getTextSize() * available / desired);
            if (!picked) {
                float offset = (centerTitlePaint.descent() + centerTitlePaint.ascent()) / 2f;
                canvas.drawText(titleText, cx, cy - offset, centerTitlePaint);
            } else {
                canvas.drawText(titleText, cx, cy - dp(1), centerTitlePaint);
                canvas.drawText(currency, cx, cy + dp(12), centerSubPaint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP && total > 0d && !slices.isEmpty()) {
                float dx = event.getX() - getWidth() / 2f;
                float dy = event.getY() - getHeight() / 2f;
                float dist = (float) Math.hypot(dx, dy);
                float radius = Math.min(getWidth(), getHeight()) / 2f;
                if (dist <= radius + dp(6)) {
                    double angle = Math.toDegrees(Math.atan2(dy, dx)) + 90d;
                    if (angle < 0d) angle += 360d;
                    double cursor = 0d;
                    int hit = -1;
                    for (int i = 0; i < slices.size(); i++) {
                        double sweep = sweeps[i];
                        if (angle >= cursor && angle < cursor + sweep) {
                            hit = i;
                            break;
                        }
                        cursor += sweep;
                    }
                    int next = (hit == selectedIndex) ? -1 : hit;
                    selectedIndex = next;
                    LedgerStyle.hapticTick(this);
                    invalidate();
                    if (onSelect != null) onSelect.accept(next);
                    performClick();
                    return true;
                }
            }
            return event.getActionMasked() == MotionEvent.ACTION_DOWN || super.onTouchEvent(event);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDetachedFromWindow() {
            if (animator != null) animator.cancel();
            super.onDetachedFromWindow();
        }

        private float dp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }
    }

    /** One track for the expense types of a single currency, with gaps only at internal boundaries. */
    static final class CompositionBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path outline = new Path();
        private final float[] shares;
        private final int[] colors;
        private final float halfGap;

        CompositionBar(Context context, LedgerStyle style, float[] shares, int[] colors) {
            super(context);
            this.shares = shares;
            this.colors = colors;
            halfGap = style.dp(1);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            outline.rewind();
            outline.addRoundRect(0, 0, width, height, height / 2f, height / 2f, Path.Direction.CW);
        }

        @Override protected void onDraw(Canvas canvas) {
            int state = canvas.save();
            canvas.clipPath(outline);
            float left = 0;
            for (int i = 0; i < shares.length; i++) {
                float right = Math.min(getWidth(), left + shares[i] * getWidth());
                float inset = Math.min(halfGap, (right - left) / 4f);
                paint.setColor(colors[i]);
                canvas.drawRect(left == 0 ? 0 : left + inset, 0,
                        i == shares.length - 1 ? getWidth() : right - inset, getHeight(), paint);
                left = right;
            }
            canvas.restoreToCount(state);
        }
    }

    /** Thin rounded horizontal proportional bar for categories, member comparisons, and cash mini-bars. */
    static final class RatioBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final int trackColor;
        private final float minFillHeightRatio;
        private int fillColor;
        private float targetRatio;
        private float shownRatio;
        private ValueAnimator animator;

        RatioBar(Context context, LedgerStyle style, int fillColor, float ratio) {
            this(context, style, fillColor, ratio, .85f);
        }

        static RatioBar cashBalance(Context context, LedgerStyle style, int color, float remaining) {
            // Do not round a small remaining balance up to a minimum visible segment.
            return new RatioBar(context, style, color, remaining, 0f);
        }

        private RatioBar(Context context, LedgerStyle style, int fillColor, float ratio, float minFillHeightRatio) {
            super(context);
            trackColor = style.divider;
            this.minFillHeightRatio = minFillHeightRatio;
            this.fillColor = fillColor;
            setRatio(ratio, fillColor, true);
        }

        void setRatio(float ratio, int color, boolean animate) {
            fillColor = color;
            float clamped = Math.max(0f, Math.min(1f, ratio));
            targetRatio = clamped;
            if (animator != null) animator.cancel();
            if (animate && ValueAnimator.areAnimatorsEnabled() && clamped > 0f) {
                shownRatio = 0f;
                animator = ValueAnimator.ofFloat(0f, clamped);
                animator.setDuration(380);
                animator.setInterpolator(LedgerStyle.EASE);
                animator.addUpdateListener(anim -> {
                    shownRatio = (float) anim.getAnimatedValue();
                    invalidate();
                });
                animator.start();
            } else {
                shownRatio = clamped;
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float r = h / 2f;
            paint.setColor(trackColor);
            rect.set(0f, 0f, w, h);
            canvas.drawRoundRect(rect, r, r, paint);
            if (shownRatio > 0f) {
                float fillW = Math.max(h * minFillHeightRatio, w * shownRatio);
                paint.setColor(fillColor);
                rect.set(0f, 0f, Math.min(w, fillW), h);
                canvas.drawRoundRect(rect, r, r, paint);
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (animator != null) animator.cancel();
            super.onDetachedFromWindow();
        }
    }
}
