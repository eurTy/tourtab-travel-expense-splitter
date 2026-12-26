package com.rideledger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntConsumer;

/** Lightweight low-saturation Canvas charts matching TourTab glass surfaces. */
final class LedgerCharts {
    private LedgerCharts() {}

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
        int[] alphas = {196, 108, 72, 52};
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
        private final LedgerStyle style;
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint centerTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint centerSubPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private List<Slice> slices = Collections.emptyList();
        private float[] sweeps = new float[0];
        private double total;
        private String defaultTitle = "";
        private String defaultSub = "";
        private int selectedIndex = -1;
        private float progress = 1f;
        private ValueAnimator animator;
        private IntConsumer onSelect;

        DonutChartView(Context context, LedgerStyle style) {
            super(context);
            this.style = style;
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeCap(Paint.Cap.BUTT);
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setColor(style.soft);
            centerTitlePaint.setColor(style.title);
            centerTitlePaint.setTextAlign(Paint.Align.CENTER);
            centerTitlePaint.setTypeface(LedgerStyle.MEDIUM);
            centerTitlePaint.setTextSize(dp(12) * getResources().getDisplayMetrics().scaledDensity / getResources().getDisplayMetrics().density);
            centerSubPaint.setColor(style.muted);
            centerSubPaint.setTextAlign(Paint.Align.CENTER);
            centerSubPaint.setTypeface(Typeface.DEFAULT);
            centerSubPaint.setTextSize(dp(10) * getResources().getDisplayMetrics().scaledDensity / getResources().getDisplayMetrics().density);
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

        void setData(List<Slice> data, String centerTitle, String centerSub, boolean animate) {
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
            defaultTitle = centerTitle == null ? "" : centerTitle;
            defaultSub = centerSub == null ? "" : centerSub;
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
            float baseStroke = dp(10);
            float activeStroke = dp(13);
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

            String titleText = defaultTitle;
            String subText = defaultSub;
            if (selectedIndex >= 0 && selectedIndex < slices.size() && total > 0d) {
                Slice active = slices.get(selectedIndex);
                // Use the same group allocation as the legend, even on half-point ties.
                titleText = active.percentText.isEmpty() ? active.valueText : active.percentText;
                // The currency must remain visible even while a slice is highlighted.
                subText = defaultSub;
            }
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float sp = getResources().getDisplayMetrics().scaledDensity;
            centerTitlePaint.setTextSize(Math.min(13f * sp, dp(16)));
            centerSubPaint.setTextSize(Math.min(10.5f * sp, dp(12)));
            // Keep the exact total in the header. A long value must never cross the ring.
            float available = size - activeStroke - dp(10);
            if (selectedIndex < 0 && !subText.isEmpty() && centerTitlePaint.measureText(titleText) > available) {
                titleText = subText;
                subText = "";
            }
            if (subText.isEmpty()) {
                float offset = (centerTitlePaint.descent() + centerTitlePaint.ascent()) / 2f;
                canvas.drawText(titleText, cx, cy - offset, centerTitlePaint);
            } else {
                canvas.drawText(titleText, cx, cy - dp(1), centerTitlePaint);
                canvas.drawText(subText, cx, cy + dp(12), centerSubPaint);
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

    /** Thin rounded stacked bar showing proportional shares across teammates. */
    static final class StackedBalanceBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final int trackColor;
        private List<Slice> segments = Collections.emptyList();
        private double total;
        private float progress = 1f;
        private ValueAnimator animator;

        StackedBalanceBar(Context context, LedgerStyle style) {
            super(context);
            trackColor = style.soft;
        }

        void setSegments(List<Slice> data) {
            List<Slice> copy = new ArrayList<>();
            double sum = 0d;
            for (Slice s : data) {
                if (s.value > 0d) {
                    copy.add(s);
                    sum += s.value;
                }
            }
            segments = copy;
            total = sum;
            if (animator != null) animator.cancel();
            if (ValueAnimator.areAnimatorsEnabled() && total > 0d) {
                progress = 0f;
                animator = ValueAnimator.ofFloat(0f, 1f);
                animator.setDuration(360);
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
            float w = getWidth();
            float h = getHeight();
            float r = h / 2f;
            paint.setColor(trackColor);
            rect.set(0f, 0f, w, h);
            canvas.drawRoundRect(rect, r, r, paint);
            if (total <= 0d || segments.isEmpty()) return;
            float density = getResources().getDisplayMetrics().density;
            float minSeg = 3f * density;
            float gap = segments.size() > 1 ? 2f * density : 0f;
            float[] widths = new float[segments.size()];
            float rawTotal = 0f;
            for (int i = 0; i < segments.size(); i++) {
                float seg = (float) (segments.get(i).value / total * w);
                widths[i] = seg > 0f && seg < minSeg ? minSeg : seg;
                rawTotal += widths[i];
            }
            float usable = Math.max(1f, w - gap * (segments.size() - 1));
            float scale = rawTotal > 0f ? usable / rawTotal : 0f;
            float x = 0f;
            float limit = w * progress;
            for (int i = 0; i < segments.size(); i++) {
                float segW = widths[i] * scale;
                if (segW > 0f && x < limit) {
                    float right = Math.min(limit, x + segW);
                    paint.setColor(segments.get(i).color);
                    rect.set(x, 0f, right, h);
                    canvas.drawRoundRect(rect, r, r, paint);
                }
                x += segW + gap;
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (animator != null) animator.cancel();
            super.onDetachedFromWindow();
        }
    }

    /** Thin rounded horizontal proportional bar for categories, member comparisons, and cash mini-bars. */
    static final class RatioBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final int trackColor;
        private int fillColor;
        private float targetRatio;
        private float shownRatio;
        private ValueAnimator animator;

        RatioBar(Context context, LedgerStyle style, int fillColor, float ratio) {
            super(context);
            trackColor = style.soft;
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
                float fillW = Math.max(h * 0.85f, w * shownRatio);
                paint.setColor(fillColor);
                rect.set(0f, 0f, Math.min(w, fillW), h);
                canvas.drawRoundRect(rect, r, r, paint);
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (animator != null) animator.cancel();
            super.onDetachedFromWindow();
        }

        static void unused() { Color.alpha(0); }
    }
}
