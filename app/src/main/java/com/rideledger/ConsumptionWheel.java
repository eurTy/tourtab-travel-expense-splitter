package com.rideledger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;

import java.util.function.IntConsumer;

/** One cyclic dial. Its listener receives signed steps, including across the December boundary. */
final class ConsumptionWheel extends View {
    static final float VISIBLE_ROWS = 4.65f;
    private final LedgerStyle style;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final IntConsumer changed;
    private final String unit;
    private final boolean clock;
    private final int slop;
    private final float textSize;
    private String[] labels;
    private int min, value;
    private float pitch, offset, down, last;
    private boolean dragging, stoppedFling;
    private VelocityTracker velocity;
    private ValueAnimator animation;

    ConsumptionWheel(Context context, LedgerStyle style, String unit, int min, int max,
                     int initial, IntConsumer onSteps) {
        super(context);
        this.style = style;
        this.unit = unit;
        changed = onSteps;
        clock = unit.equals("时") || unit.equals("分");
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 17, getResources().getDisplayMetrics());
        pitch = rowHeight();
        paint.setTypeface(LedgerStyle.MEDIUM);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setFontFeatureSettings("tnum");
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setRange(min, max, initial);
    }

    int value() { return value; }

    int rowHeight() {
        int minimum = getResources().getConfiguration().screenHeightDp < 700 ? 38 : 44;
        return Math.max(style.dp(minimum), Math.min(style.dp(48), Math.round(textSize * 1.7f)));
    }

    void setRange(int first, int lastValue, int initial) {
        settle();
        if (labels == null || first != min || labels.length != lastValue - first + 1) {
            min = first;
            labels = new String[lastValue - first + 1];
            for (int i = first; i <= lastValue; i++)
                labels[i - first] = clock ? (i < 10 ? "0" : "") + i : i + unit;
        }
        value = Math.max(min, Math.min(lastValue, initial));
        setContentDescription(value + unit);
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
        pitch = h / VISIBLE_ROWS;
        paint.setTypeface(LedgerStyle.MEDIUM);
        paint.setTextSize(Math.min(textSize, pitch * .64f));
        float widest = paint.measureText(clock ? "00" : "00" + unit);
        if (widest > w * .90f) paint.setTextSize(paint.getTextSize() * w * .90f / widest);
    }

    @Override protected void onDraw(Canvas canvas) {
        float x = getWidth() / 2f, center = getHeight() / 2f;
        float middle = (paint.ascent() + paint.descent()) / 2f;
        for (int i = -3; i <= 3; i++) {
            float distance = i - offset;
            float angle = distance * .49f;
            if (Math.abs(angle) >= 1.54f) continue;
            float depth = (float) Math.cos(angle);
            float y = center + (float) Math.sin(angle) * pitch / .49f;
            boolean focused = Math.abs(distance) < .5f;
            paint.setTypeface(focused ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
            paint.setColor(focused ? style.title : style.muted);
            paint.setAlpha(Math.round(255 * depth * depth));
            int count = canvas.save();
            canvas.translate(x, y);
            canvas.scale(.86f + .14f * depth, depth);
            canvas.drawText(labels[Math.floorMod(value - min + i, labels.length)], 0, -middle, paint);
            canvas.restoreToCount(count);
        }
    }

    private void step(int steps) {
        if (steps == 0) return;
        value = min + Math.floorMod(value - min + steps, labels.length);
        changed.accept(steps);
        setContentDescription(value + unit);
        LedgerStyle.hapticTick(this);
    }

    private void roll(float delta) {
        offset += delta;
        int steps = Math.round(offset);
        offset -= steps;
        step(steps);
        invalidate();
    }

    private void glide(float travel, boolean snapOnly) {
        if (animation != null) animation.cancel();
        if (Math.abs(travel) < .001f || !ValueAnimator.areAnimatorsEnabled()) {
            if (!snapOnly) roll(travel);
            settle();
            return;
        }
        float start = offset;
        ValueAnimator animator = ValueAnimator.ofFloat(0f, travel);
        animator.setDuration(170L + Math.min(420L, Math.round(Math.abs(travel) * 58)));
        animator.setInterpolator(new DecelerateInterpolator(1.65f));
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            float previous;
            @Override public void onAnimationUpdate(ValueAnimator a) {
                float current = (float) a.getAnimatedValue();
                if (snapOnly) {
                    offset = start + current;
                    invalidate();
                } else roll(current - previous);
                previous = current;
            }
        });
        animation = animator;
        animator.start();
    }

    /** Confirm the row visible in the selection band, even while inertia is active. */
    void settle() {
        if (animation != null) animation.cancel();
        animation = null;
        offset = 0;
        invalidate();
    }

    private void nudge(int steps) {
        settle();
        step(steps);
        offset = -steps;
        glide(steps, true);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) return false;
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            stoppedFling = animation != null && animation.isRunning();
            if (stoppedFling) settle();
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            down = last = e.getY();
            dragging = false;
            if (velocity != null) velocity.recycle();
            velocity = VelocityTracker.obtain();
        }
        if (velocity == null) return false;
        velocity.addMovement(e);
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            if (Math.abs(e.getY() - down) > slop) dragging = true;
            if (dragging) {
                roll((last - e.getY()) / pitch);
                last = e.getY();
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            if (action == MotionEvent.ACTION_CANCEL) {
                glide(-offset, true);
            } else if (dragging) {
                velocity.computeCurrentVelocity(1000);
                float limit = clock ? 10 : 5;
                float coast = Math.max(-limit, Math.min(limit, -velocity.getYVelocity() * .105f / pitch));
                glide(Math.round(offset + coast) - offset, false);
            } else if (!stoppedFling) {
                nudge(Math.round((e.getY() - getHeight() / 2f) / pitch));
                performClick();
            }
            velocity.recycle();
            velocity = null;
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override public boolean onKeyDown(int key, KeyEvent event) {
        if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
            nudge(key == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1);
            return true;
        }
        return super.onKeyDown(key, event);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo node) {
        super.onInitializeAccessibilityNodeInfo(node);
        node.setClassName(android.widget.NumberPicker.class.getName());
        node.setScrollable(true);
        node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (isEnabled() && (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            nudge(action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 1 : -1);
            return true;
        }
        return super.performAccessibilityAction(action, args);
    }

    @Override protected void onDetachedFromWindow() {
        settle();
        if (velocity != null) velocity.recycle();
        velocity = null;
        super.onDetachedFromWindow();
    }
}
