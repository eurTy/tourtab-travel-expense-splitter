package com.rideledger;

import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import java.util.function.IntConsumer;

/** A sliding background with direct drag, rubber-band edge resistance, and tap-to-jump. */
final class SelectionTrack extends LinearLayout {
    // Normalized critically damped spring, no overshoot into a neighbouring choice.
    private static final TimeInterpolator SETTLE = t ->
            (float) ((1 - (1 + 8 * t) * Math.exp(-8 * t)) / (1 - 9 * Math.exp(-8)));
    private final Drawable highlight;
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ShapeTouch shape = new ShapeTouch();
    private final int slop;
    private int selectedIndex = -1;
    private int highlighted = -1;
    private float position;
    private float pressure, lift;
    private ValueAnimator motion;
    private ValueAnimator release;
    private boolean fitLabels;
    private boolean tracking, dragging, startedOnThumb, edgeSignalled, committing;
    private boolean crossed;
    private float downX, downY, grabOffset;
    private int underlineHeight, underlineInset;
    private IntConsumer dragPreview;
    private Runnable onDragCancel;
    private Runnable beforeDragCommit;

    SelectionTrack(Context context, Drawable highlight) {
        super(context);
        this.highlight = highlight;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setClipToOutline(true);
        setOrientation(HORIZONTAL);
        setBaselineAligned(false);
    }

    void fitLabels() {
        fitLabels = true;
    }

    boolean isCommittingDrag() { return committing; }

    // The dock is rebuilt on a page change. Continue settling from the finger's
    // last position instead of replaying the selection from the previous tab.
    float thumbPosition() { return position; }

    void resumeSelection(int index, float from) {
        selectedIndex = index;
        position = from;
        lift = ValueAnimator.areAnimatorsEnabled() ? 1 : 0;
        liftThumb(false);
        animateTo(index);
    }

    void setOnDragPreview(IntConsumer preview, Runnable cancel) {
        dragPreview = preview;
        onDragCancel = cancel;
    }

    void setBeforeDragCommit(Runnable action) {
        beforeDragCommit = action;
    }

    void underline(int heightPx, int insetPx) {
        underlineHeight = heightPx;
        underlineInset = insetPx;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        if (fitLabels && MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
            int available = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
            int required = 0;
            for (int i = 0; i < getChildCount(); i++) {
                android.widget.TextView label = (android.widget.TextView) getChildAt(i);
                required = Math.max(required, LedgerStyle.textWidth(label));
            }
            boolean stack = required * getChildCount() > available;
            setOrientation(stack ? VERTICAL : HORIZONTAL);
            for (int i = 0; i < getChildCount(); i++) {
                LayoutParams size = (LayoutParams) getChildAt(i).getLayoutParams();
                size.width = stack ? -1 : 0;
                size.weight = stack ? 0 : 1;
            }
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    void select(int index) {
        if (index == selectedIndex && (position == index || motion != null && motion.isRunning())) return;
        if (motion != null) motion.cancel();
        boolean animate = index >= 0 && selectedIndex >= 0 && ValueAnimator.areAnimatorsEnabled();
        selectedIndex = index;
        if (!animate) {
            position = index;
            invalidate();
            return;
        }
        animateTo(index);
    }

    private void animateTo(int index) {
        if (motion != null) motion.cancel();
        if (position == index || !ValueAnimator.areAnimatorsEnabled()) {
            position = index;
            invalidate();
            return;
        }
        motion = ValueAnimator.ofFloat(position, index);
        motion.setDuration(310);
        motion.setInterpolator(SETTLE);
        motion.addUpdateListener(frame -> {
            position = (float) frame.getAnimatedValue();
            invalidate();
        });
        motion.start();
    }

    /** Hand the thumb to the track before HorizontalScrollView can consume the first move.
     * A swipe elsewhere on an overflowing row still scrolls the list of choices. */
    static class Viewport extends HorizontalScrollView {
        private final ShapeTouch shape = new ShapeTouch();
        private boolean delegate;

        Viewport(Context context) { super(context); }

        @Override public final boolean dispatchTouchEvent(MotionEvent event) {
            return shape.reject(this, event) || dispatchTrackTouch(event);
        }

        boolean dispatchTrackTouch(MotionEvent event) {
            // Only the painted rim may extend a tab, never the four transparent corners.
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && getChildCount() == 1) {
                View track = getChildAt(0);
                float x = Math.max(track.getLeft(), Math.min(event.getX() + getScrollX(), track.getRight() - 1)) - getScrollX();
                float y = Math.max(track.getTop(), Math.min(event.getY(), track.getBottom() - 1));
                if (x != event.getX() || y != event.getY()) {
                    MotionEvent copy = MotionEvent.obtain(event);
                    copy.setLocation(x, y);
                    try { return super.dispatchTouchEvent(copy); }
                    finally { copy.recycle(); }
                }
            }
            return super.dispatchTouchEvent(event);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                SelectionTrack track = (SelectionTrack) getChildAt(0);
                delegate = track != null && (track.fitsViewport() ||
                        track.grabThumb(event.getX() + getScrollX() - track.getLeft(),
                                event.getY() - track.getTop()));
            }
            return !delegate && super.onInterceptTouchEvent(event);
        }
    }

    private boolean fitsViewport() {
        if (!(getParent() instanceof HorizontalScrollView)) return true;
        HorizontalScrollView host = (HorizontalScrollView) getParent();
        return !host.canScrollHorizontally(-1) && !host.canScrollHorizontally(1);
    }

    // On a rapid re-grab during snap-back, the committed tab and the animated
    // thumb are both valid targets, even inside an overflowing viewport.
    private boolean grabThumb(float x, float y) {
        if (hitThumb(x, y)) return true;
        View selected = getChildAt(selectedIndex);
        if (selected == null || motion == null || !motion.isRunning()
                || !overTab(selected.getLeft(), selected.getRight(), x, y)) return false;
        motion.end();
        return true;
    }

    private boolean hitThumb(float x, float y) {
        if (selectedIndex < 0 || selectedIndex >= getChildCount()) return false;
        int start = Math.max(0, Math.min((int) position, getChildCount() - 1));
        View a = getChildAt(start), b = getChildAt(Math.min(start + 1, getChildCount() - 1));
        float fraction = position - start;
        float left = a.getLeft() + fraction * (b.getLeft() - a.getLeft());
        float right = a.getRight() + fraction * (b.getRight() - a.getRight());
        return overTab(left, right, x, y);
    }

    private boolean overTab(float left, float right, float x, float y) {
        // Include the track's inner rim at the ends, but not the adjacent tab's area.
        if (left <= getPaddingLeft()) left = 0;
        if (right >= getWidth() - getPaddingRight()) right = getWidth();
        float radius = underlineHeight > 0 ? 0 : getHeight() * .5f;
        return ShapeTouch.inside(right - left, getHeight(), radius, x - left, y);
    }

    private float center(int i) {
        View v = getChildAt(i);
        return (v.getLeft() + v.getRight()) * .5f;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (shape.reject(this, event)) return true;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            startedOnThumb = grabThumb(downX, downY);
            tracking = getOrientation() == HORIZONTAL && getChildCount() > 1 && selectedIndex >= 0
                    && isEnabled() && (startedOnThumb || fitsViewport());
            if (tracking) {
                edgeSignalled = crossed = false;
                highlighted = selectedIndex;
                int a = Math.max(0, Math.min((int) position, getChildCount() - 1));
                float middle = center(a) + (position - a) * (center(Math.min(a + 1, getChildCount() - 1)) - center(a));
                grabOffset = startedOnThumb ? downX - middle : 0f;
                if (startedOnThumb) liftThumb(true);
            }
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            tracking = false;
            if (dragging) finishDrag(true);
            liftThumb(false);
        }
        boolean handled = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            tracking = false;
            if (dragging) finishDrag(true);
            liftThumb(false);
        }
        return handled;
    }

    private boolean startDrag(MotionEvent event) {
        if (dragging) return true;
        if (!tracking) return false;
        float dx = Math.abs(event.getX() - downX), dy = Math.abs(event.getY() - downY);
        if (dy > slop && dy >= dx) tracking = false;
        if (!tracking || dx <= slop || dx <= dy) return false;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        if (motion != null) motion.cancel();
        dragging = true;
        if (!startedOnThumb) liftThumb(true);
        updateDrag(event.getX());
        return true;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        return event.getActionMasked() == MotionEvent.ACTION_MOVE && startDrag(event);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        // A down in the padding has no child touch target, so it skips onInterceptTouchEvent on move.
        if (!tracking && !dragging) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (dragging) updateDrag(event.getX());
                else startDrag(event);
                break;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    updateDrag(event.getX());
                    float dx = event.getX() - downX;
                    if (startedOnThumb && !crossed && event.getEventTime() - event.getDownTime() < 240
                            && Math.abs(dx) > dp(30) && Math.abs(position - selectedIndex) > .14f) {
                        preview(selectedIndex + Math.signum(position - selectedIndex));
                    }
                    finishDrag(false);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) finishDrag(true);
                break;
        }
        return true;
    }

    private float pointerX;
    private long lastFrame;
    private final Runnable edgeScroll = this::advanceAtEdge;

    private void updateDrag(float x) {
        previewAt(x - grabOffset);
        if (!(getParent() instanceof Viewport) || fitsViewport()) return;
        Viewport host = (Viewport) getParent();
        pointerX = x - grabOffset + getLeft() - host.getScrollX();
        removeCallbacks(edgeScroll);
        lastFrame = getDrawingTime();
        postOnAnimation(edgeScroll);
    }

    // Holding a thumb at the edge reveals choices beyond the first screen.
    private void advanceAtEdge() {
        if (!dragging || !(getParent() instanceof Viewport)) return;
        Viewport host = (Viewport) getParent();
        float width = Math.max(1, getWidth() / (float) getChildCount());
        float zone = Math.min(width * .65f, host.getWidth() * .35f);
        float overshoot = Math.min(0, pointerX - zone) + Math.max(0, pointerX - host.getWidth() + zone);
        if (overshoot == 0 || !host.canScrollHorizontally(overshoot < 0 ? -1 : 1)) return;
        long now = getDrawingTime();
        float speed = Math.max(-width, Math.min(width, overshoot));
        host.scrollBy(Math.round(Math.min(32, now - lastFrame) * speed / 180f), 0);
        lastFrame = now;
        previewAt(pointerX + host.getScrollX() - getLeft());
        postOnAnimation(edgeScroll);
    }

    private void previewAt(float x) {
        int i = 0;
        while (i < getChildCount() - 2 && x > center(i + 1)) i++;
        preview(i + (x - center(i)) / Math.max(1f, center(i + 1) - center(i)));
    }

    private void preview(float raw) {
        position = Math.max(0f, Math.min(raw, getChildCount() - 1));
        float excess = raw - position;
        pressure = ValueAnimator.areAnimatorsEnabled() ? (float) Math.tanh(excess * 2.2f) : 0;
        int nearest = Math.round(position);
        boolean tick = nearest != highlighted;
        if (tick) {
            crossed = true;
            highlighted = nearest;
            if (dragPreview != null) dragPreview.accept(nearest);
        }
        if (Math.abs(excess) > .08f && !edgeSignalled) {
            edgeSignalled = true;
            tick = true;
        } else if (excess == 0) edgeSignalled = false;
        if (tick) LedgerStyle.hapticTick(this);
        invalidate();
    }

    private void finishDrag(boolean cancelled) {
        removeCallbacks(edgeScroll);
        dragging = false;
        View target = getChildAt(highlighted);
        if (!cancelled && selectedIndex != highlighted && target != null && target.isEnabled()
                && target.isClickable() && target.getVisibility() == VISIBLE) {
            if (beforeDragCommit != null) beforeDragCommit.run();
            committing = true;
            try {
                if (target.performClick()) return;
            } finally {
                committing = false;
            }
        }
        if (onDragCancel != null) onDragCancel.run();
        animateTo(selectedIndex);
    }

    private void liftThumb(boolean pressed) {
        if (release != null) release.cancel();
        if (!pressed && pressure == 0 && lift == 0) return;
        if (!ValueAnimator.areAnimatorsEnabled()) {
            pressure = lift = 0;
            invalidate();
            return;
        }
        float from = lift, pull = pressure;
        release = ValueAnimator.ofFloat(0, 1);
        release.setDuration(pressed ? 140 : 285);
        release.setInterpolator(pressed ? LedgerStyle.EASE : SETTLE);
        release.addUpdateListener(frame -> {
            float t = (float) frame.getAnimatedValue();
            lift = from + ((pressed ? 1f : 0f) - from) * t;
            if (!pressed) pressure = pull * (1f - t);
            invalidate();
        });
        if (pressed) pressure = 0;
        release.start();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        sheen.setShader(new LinearGradient(0, 0, 0, Math.max(1, h),
                new int[]{0x52ffffff, 0x0cffffff, 0x0b61738b, 0x26ffffff},
                new float[]{0, .35f, .68f, 1}, Shader.TileMode.CLAMP));
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1f, getResources().getDisplayMetrics().density * .75f));
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (selectedIndex >= 0 && selectedIndex < getChildCount()) {
            int start = Math.max(0, Math.min((int) position, getChildCount() - 1));
            View a = getChildAt(start), b = getChildAt(Math.min(start + 1, getChildCount() - 1));
            float fraction = position - start;
            int left = Math.round(a.getLeft() + fraction * (b.getLeft() - a.getLeft()));
            int right = Math.round(a.getRight() + fraction * (b.getRight() - a.getRight()));
            int top = getPaddingTop(), bottom = getHeight() - getPaddingBottom();
            if (getOrientation() == VERTICAL) {
                top = Math.round(a.getTop() + fraction * (b.getTop() - a.getTop()));
                bottom = Math.round(a.getBottom() + fraction * (b.getBottom() - a.getBottom()));
            }
            // Deform only the selection, never the labels or the track itself.
            if (getOrientation() == HORIZONTAL) {
                int spread = Math.round(dp(3) * lift);
                int squeeze = Math.round(Math.min(dp(16), .12f * (right - left)) * pressure);
                left = Math.max(0, left - spread + Math.max(0, squeeze));
                right = Math.min(getWidth(), right + spread + Math.min(0, squeeze));
                if (underlineHeight == 0) {
                    int rise = Math.round(dp(2) * lift);
                    top = Math.max(0, top - rise);
                    bottom = Math.min(getHeight(), bottom + rise);
                }
            }
            if (underlineHeight > 0 && getOrientation() == HORIZONTAL) {
                int barLeft = left + underlineInset;
                int barRight = right - underlineInset;
                if (barRight <= barLeft) {
                    barLeft = left;
                    barRight = right;
                }
                highlight.setBounds(barLeft, bottom - underlineHeight, barRight, bottom);
            } else {
                highlight.setBounds(left, top, right, bottom);
            }
            if (underlineHeight == 0) highlight.setAlpha(255 - Math.round(58 * lift));
            highlight.draw(canvas);
            if (underlineHeight == 0 && lift > 0) {
                float inset = rim.getStrokeWidth() / 2f;
                float radius = (bottom - top) * .5f;
                sheen.setAlpha(Math.round(255 * lift));
                rim.setColor(0x00ffffff);
                rim.setAlpha(Math.round((130 + 92 * Math.abs(pressure)) * lift));
                canvas.drawRoundRect(left, top, right, bottom, radius, radius, sheen);
                canvas.drawRoundRect(left + inset, top + inset, right - inset, bottom - inset,
                        radius - inset, radius - inset, rim);
            }
        }
        super.dispatchDraw(canvas);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(edgeScroll);
        if (motion != null) motion.cancel();
        if (release != null) release.cancel();
        tracking = dragging = false;
        pressure = lift = 0;
        position = Math.max(0, selectedIndex);
        super.onDetachedFromWindow();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
