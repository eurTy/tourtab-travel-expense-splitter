package com.rideledger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.OvershootInterpolator;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import java.util.function.IntConsumer;

/** A sliding background with direct drag, rubber-band edge resistance, and tap-to-jump. */
final class SelectionTrack extends LinearLayout {
    private static final OvershootInterpolator SNAP_BACK = new OvershootInterpolator(1.05f);
    private final Drawable highlight;
    private final int slop;
    private int selectedIndex = -1;
    private int highlighted = -1;
    private float position;
    private float overscrollPx;
    private ValueAnimator motion;
    private ValueAnimator bounceReset;
    private boolean fitLabels;
    private boolean draggable = true;
    private boolean dragging, startedOnThumb, edgeSignalled;
    private float downX, downY, grabOffset;
    private int underlineHeight, underlineInset;
    private IntConsumer dragPreview;
    private Runnable onDragCancel;
    private Runnable beforeDragCommit;

    SelectionTrack(Context context, Drawable highlight) {
        super(context);
        this.highlight = highlight;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOrientation(HORIZONTAL);
        setBaselineAligned(false);
    }

    void fitLabels() {
        fitLabels = true;
    }

    void setDraggable(boolean value) {
        draggable = value;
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

    /** Follow a pointer without committing a choice or starting a new animation on every move. */
    void preview(float index) {
        if (motion != null) {
            motion.cancel();
            motion = null;
        }
        position = Math.max(0f, Math.min(index, getChildCount() - 1));
        invalidate();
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
        if (!ValueAnimator.areAnimatorsEnabled()) {
            position = index;
            invalidate();
            return;
        }
        motion = ValueAnimator.ofFloat(position, index);
        motion.setDuration(240);
        motion.setInterpolator(LedgerStyle.EASE);
        motion.addUpdateListener(frame -> {
            position = (float) frame.getAnimatedValue();
            invalidate();
        });
        motion.start();
    }

    private boolean isParentScrollableHorizontal() {
        if (getOrientation() != HORIZONTAL || !(getParent() instanceof HorizontalScrollView)) return false;
        HorizontalScrollView scroller = (HorizontalScrollView) getParent();
        return scroller.canScrollHorizontally(-1) || scroller.canScrollHorizontally(1);
    }

    private boolean hitThumb(float x, float y) {
        if (selectedIndex < 0 || selectedIndex >= getChildCount()) return false;
        int start = Math.max(0, Math.min((int) position, getChildCount() - 1));
        View a = getChildAt(start), b = getChildAt(Math.min(start + 1, getChildCount() - 1));
        float fraction = position - start;
        int left = Math.round(a.getLeft() + fraction * (b.getLeft() - a.getLeft()));
        int right = Math.round(a.getRight() + fraction * (b.getRight() - a.getRight()));
        int pad = dp(4);
        if (getOrientation() == VERTICAL) {
            int top = Math.round(a.getTop() + fraction * (b.getTop() - a.getTop()));
            int bottom = Math.round(a.getBottom() + fraction * (b.getBottom() - a.getBottom()));
            return y >= top - pad && y <= bottom + pad;
        }
        return x >= left - pad && x <= right + pad;
    }

    private float childCenter(float index) {
        int count = getChildCount();
        float clamped = Math.max(0f, Math.min(index, count - 1));
        int aIdx = (int) clamped;
        int bIdx = Math.min(aIdx + 1, count - 1);
        float frac = clamped - aIdx;
        View a = getChildAt(aIdx), b = getChildAt(bIdx);
        float ca = getOrientation() == VERTICAL ? (a.getTop() + a.getBottom()) / 2f : (a.getLeft() + a.getRight()) / 2f;
        float cb = getOrientation() == VERTICAL ? (b.getTop() + b.getBottom()) / 2f : (b.getLeft() + b.getRight()) / 2f;
        return ca + frac * (cb - ca);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (!draggable || getChildCount() <= 1 || selectedIndex < 0 || !isEnabled()) {
            return super.onInterceptTouchEvent(event);
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            edgeSignalled = false;
            startedOnThumb = hitThumb(downX, downY);
            if (startedOnThumb) {
                float coord = getOrientation() == VERTICAL ? downY : downX;
                grabOffset = coord - childCenter(position);
            } else {
                grabOffset = 0f;
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            boolean vertical = getOrientation() == VERTICAL;
            float primary = vertical ? event.getY() - downY : event.getX() - downX;
            float cross = vertical ? event.getX() - downX : event.getY() - downY;
            if (Math.abs(primary) > slop && Math.abs(primary) > Math.abs(cross)) {
                if (isParentScrollableHorizontal() && !startedOnThumb) return false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                if (motion != null) motion.cancel();
                if (bounceReset != null) bounceReset.cancel();
                dragging = true;
                highlighted = selectedIndex;
                updateDrag(event);
                return true;
            }
        }
        return super.onInterceptTouchEvent(event);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!draggable || getChildCount() <= 1 || selectedIndex < 0 || !isEnabled()) {
            return super.onTouchEvent(event);
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
            edgeSignalled = false;
            startedOnThumb = hitThumb(downX, downY);
            grabOffset = startedOnThumb ? ((getOrientation() == VERTICAL ? downY : downX) - childCenter(position)) : 0f;
            return true;
        }
        if (dragging) {
            if (action == MotionEvent.ACTION_MOVE) updateDrag(event);
            else if (action == MotionEvent.ACTION_UP) finishDrag(false);
            else if (action == MotionEvent.ACTION_CANCEL) finishDrag(true);
            return true;
        }
        return super.onTouchEvent(event);
    }

    private void updateDrag(MotionEvent event) {
        int count = getChildCount();
        if (count <= 1) return;
        boolean vertical = getOrientation() == VERTICAL;
        float startCenter = childCenter(0);
        float endCenter = childCenter(count - 1);
        float span = endCenter - startCenter;
        if (span <= 0f) return;
        float step = span / (count - 1);
        float coord = (vertical ? event.getY() : event.getX()) - grabOffset;
        float raw = (coord - startCenter) / step;
        float clamped = Math.max(0f, Math.min(raw, count - 1));
        float excess = raw - clamped;
        position = clamped;

        float trackPull = dp(6) * (float) Math.tanh(excess * 1.4f);
        overscrollPx = dp(6) * (float) Math.tanh(excess * 1.6f);
        if (vertical) setTranslationY(trackPull);
        else setTranslationX(trackPull);

        if (Math.abs(excess) > 0.08f) {
            if (!edgeSignalled) {
                edgeSignalled = true;
                LedgerStyle.hapticTick(this);
            }
        } else {
            edgeSignalled = false;
        }

        int nearest = Math.round(clamped);
        if (nearest != highlighted) {
            highlighted = nearest;
            LedgerStyle.hapticTick(this);
            if (dragPreview != null) dragPreview.accept(highlighted);
        }
        invalidate();
    }

    private void finishDrag(boolean cancelled) {
        dragging = false;
        if (ValueAnimator.areAnimatorsEnabled()) {
            if (getTranslationX() != 0f || getTranslationY() != 0f) {
                animate().translationX(0f).translationY(0f)
                        .setDuration(220).setInterpolator(SNAP_BACK).start();
            }
            if (overscrollPx != 0f) {
                if (bounceReset != null) bounceReset.cancel();
                bounceReset = ValueAnimator.ofFloat(overscrollPx, 0f);
                bounceReset.setDuration(220);
                bounceReset.setInterpolator(SNAP_BACK);
                bounceReset.addUpdateListener(frame -> {
                    overscrollPx = (float) frame.getAnimatedValue();
                    invalidate();
                });
                bounceReset.start();
            }
        } else {
            setTranslationX(0f);
            setTranslationY(0f);
            overscrollPx = 0f;
            invalidate();
        }
        if (cancelled || highlighted < 0 || highlighted == selectedIndex) {
            if (onDragCancel != null) onDragCancel.run();
            animateTo(selectedIndex);
        } else {
            if (beforeDragCommit != null) beforeDragCommit.run();
            View target = getChildAt(highlighted);
            if (target != null && target.isEnabled()) target.performClick();
            else {
                if (onDragCancel != null) onDragCancel.run();
                animateTo(selectedIndex);
            }
        }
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
            if (overscrollPx != 0f) {
                float squash = Math.min(0.06f, Math.abs(overscrollPx) / Math.max(1f, dp(80)));
                int push = Math.round(overscrollPx * 0.4f);
                if (getOrientation() == VERTICAL) {
                    int delta = Math.round((bottom - top) * squash);
                    if (overscrollPx > 0f) { top += delta + push; bottom += push; }
                    else { top += push; bottom -= delta - push; }
                } else {
                    int delta = Math.round((right - left) * squash);
                    if (overscrollPx > 0f) { left += delta + push; right += push; }
                    else { left += push; right -= delta - push; }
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
            highlight.draw(canvas);
        }
        super.dispatchDraw(canvas);
    }

    @Override protected void onDetachedFromWindow() {
        if (motion != null) motion.cancel();
        if (bounceReset != null) bounceReset.cancel();
        setTranslationX(0f);
        setTranslationY(0f);
        overscrollPx = 0f;
        position = Math.max(0, selectedIndex);
        super.onDetachedFromWindow();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
