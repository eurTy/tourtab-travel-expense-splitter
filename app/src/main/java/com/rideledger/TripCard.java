package com.rideledger;

import android.animation.ValueAnimator;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/** Swipe the report slot open; the trip name never slides out of view. */
final class TripCard extends FrameLayout {
    private final LinearLayout face;
    private final View report, remove;
    private final int slop, travel;
    private final LayoutParams faceParams;
    private final LinearLayout.LayoutParams reportParams;
    private ValueAnimator motion;
    private float startX, startY;
    private int origin, offset;
    private boolean dragging, opened;

    TripCard(LinearLayout face, View report, View remove, LedgerStyle style) {
        super(face.getContext());
        this.face = face;
        this.report = report;
        this.remove = remove;
        slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        travel = Math.max(style.dp(64), report.getMinimumWidth() + style.dp(4));
        setClipChildren(false);
        addView(remove, new LayoutParams(travel - style.dp(10), -1, Gravity.END));
        faceParams = new LayoutParams(-1, -2);
        reportParams = (LinearLayout.LayoutParams) report.getLayoutParams();
        addView(face, faceParams);
        position(0);
    }

    private void position(int distance) {
        offset = Math.max(0, Math.min(travel, distance));
        float fraction = (float) offset / travel;
        // Relative margins are resolved only on a layout-direction pass. Update the physical
        // end every frame so the face actually uncovers the action even with a fixed locale.
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        faceParams.rightMargin = rtl ? 0 : offset;
        faceParams.leftMargin = rtl ? offset : 0;
        reportParams.rightMargin = -faceParams.rightMargin;
        reportParams.leftMargin = -faceParams.leftMargin;
        report.setAlpha(Math.max(0, 1 - 3 * fraction));
        report.setVisibility(fraction >= .34f ? INVISIBLE : VISIBLE);
        remove.setVisibility(offset == 0 ? INVISIBLE : VISIBLE);
        remove.setAlpha(fraction);
        remove.setEnabled(offset == travel);
        report.requestLayout();
        face.requestLayout();
    }

    private void settle(boolean open) {
        if (motion != null) motion.cancel();
        opened = open;
        int target = open ? travel : 0;
        if (offset == target || !ValueAnimator.areAnimatorsEnabled()) {
            position(target);
            return;
        }
        motion = ValueAnimator.ofInt(offset, target);
        motion.setInterpolator(LedgerStyle.EASE);
        motion.setDuration(175);
        motion.addUpdateListener(a -> position((int) a.getAnimatedValue()));
        motion.start();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = false;
                startX = e.getX();
                startY = e.getY();
                origin = offset;
                if (opened && startX >= face.getLeft() && startX < face.getRight()) return true;
                break;
            case MotionEvent.ACTION_MOVE:
                float dx = e.getX() - startX;
                if (Math.abs(dx) > slop && Math.abs(dx) > 1.3f * Math.abs(e.getY() - startY)) {
                    if (motion != null) motion.cancel();
                    dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                break;
        }
        return false;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float distance = (startX - e.getX()) * (getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -1 : 1);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(distance) > slop) {
                    dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                if (dragging) position(origin + Math.round(distance));
                break;
            case MotionEvent.ACTION_UP:
                boolean reveal = dragging && origin + distance > travel * .45f;
                if (reveal && !opened) {
                    ViewGroup list = (ViewGroup) getParent();
                    for (int i = 0; i < list.getChildCount(); i++) {
                        View sibling = list.getChildAt(i);
                        if (sibling instanceof TripCard && sibling != this && ((TripCard) sibling).opened)
                            ((TripCard) sibling).settle(false);
                    }
                    LedgerStyle.hapticTick(this);
                }
                settle(reveal);
                break;
            case MotionEvent.ACTION_CANCEL:
                settle(opened);
                break;
        }
        return true;
    }

    @Override protected void onDetachedFromWindow() {
        if (motion != null) motion.cancel();
        super.onDetachedFromWindow();
    }
}
