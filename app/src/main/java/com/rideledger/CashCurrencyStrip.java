package com.rideledger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.Consumer;

/** Drag the selected capsule to change currency. Swipe the other tabs to browse longer lists. */
final class CashCurrencyStrip extends SelectionTrack.Viewport {
    private static final int MAX_VISIBLE = 5;
    private final LedgerStyle style;
    private final SelectionTrack track;
    private final int minWidth;
    private int selected, highlighted, slots;
    private float slotWidth;
    private boolean touching, edgeSignalled;
    private final Runnable settle = this::snapViewport;

    CashCurrencyStrip(Context context, LedgerStyle style, List<String> codes, Consumer<String> onChange) {
        super(context);
        this.style = style;
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
        if (Build.VERSION.SDK_INT >= 29) setEdgeEffectColor(style.muted);
        if (codes.size() > MAX_VISIBLE) {
            setHorizontalFadingEdgeEnabled(true);
            setFadingEdgeLength(style.dp(24));
        }
        setClipToOutline(true);
        track = style.choiceTrack();
        track.setOnDragPreview(this::highlight, () -> highlight(selected));
        android.graphics.drawable.Drawable pill = track.getBackground();
        track.setBackground(null);
        setBackground(pill);
        int inset = style.dp(3);
        setPadding(inset, 0, inset, 0);
        track.setPadding(0, inset, 0, inset);
        addView(track, new LayoutParams(-2, -2));
        int minimum = style.dp(48);
        for (int i = 0; i < codes.size(); i++) {
            int index = i;
            String code = codes.get(i);
            TextView tab = style.text(code, LedgerStyle.CAPTION, i == 0 ? style.primary : style.muted);
            tab.setTypeface(LedgerStyle.MEDIUM);
            tab.setIncludeFontPadding(false);
            tab.setGravity(Gravity.CENTER);
            tab.setSingleLine();
            tab.setMinHeight(style.dp(48));
            tab.setPadding(style.dp(4), 0, style.dp(4), 0);
            tab.setFocusable(true);
            tab.setSelected(i == 0);
            tab.setOnClickListener(v -> {
                highlight(index);
                track.select(index);
                if (selected == index) return;
                LedgerStyle.hapticTick(v);
                track.getChildAt(selected).setSelected(false);
                selected = index;
                v.setSelected(true);
                onChange.accept(code);
            });
            minimum = Math.max(minimum, LedgerStyle.textWidth(tab));
            track.addView(tab, new LinearLayout.LayoutParams(-2, -2));
        }
        minWidth = minimum;
        track.select(0);
    }

    void selectCode(String code) {
        for (int i = 0; i < track.getChildCount(); i++) {
            TextView tab = (TextView) track.getChildAt(i);
            if (code.equals(tab.getText().toString())) {
                int index = i;
                tab.performClick();
                post(() -> {
                    int target = Math.max(0, Math.round((index - slots / 2f + 0.5f) * slotWidth));
                    if (ValueAnimator.areAnimatorsEnabled()) smoothScrollTo(target, 0);
                    else scrollTo(target, 0);
                });
                return;
            }
        }
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        int count = track.getChildCount();
        if (width > 0) {
            slots = Math.max(1, Math.min(Math.min(MAX_VISIBLE, count), width / minWidth));
            slotWidth = width / (float) slots;
            for (int i = 0; i < count; i++) {
                View tab = track.getChildAt(i);
                int target = Math.round((i + 1) * slotWidth) - Math.round(i * slotWidth);
                if (tab.getLayoutParams().width != target)
                    tab.setLayoutParams(new LinearLayout.LayoutParams(target, -2));
            }
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            removeCallbacks(settle);
            touching = true;
            edgeSignalled = false;
        }
        boolean handled = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            scheduleSnap();
        }
        return handled;
    }

    private void highlight(int index) {
        if (highlighted == index) return;
        ((TextView) track.getChildAt(highlighted)).setTextColor(style.muted);
        ((TextView) track.getChildAt(index)).setTextColor(style.primary);
        highlighted = index;
    }

    private void edgeFeedback() {
        if (edgeSignalled) return;
        edgeSignalled = true;
        LedgerStyle.hapticTick(this);
    }

    @Override protected void onOverScrolled(int x, int y, boolean clampedX, boolean clampedY) {
        super.onOverScrolled(x, y, clampedX, clampedY);
        if (clampedX) edgeFeedback();
    }

    @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        if (!touching) scheduleSnap();
    }

    private void scheduleSnap() {
        removeCallbacks(settle);
        postDelayed(settle, 80);
    }

    private void snapViewport() {
        if (slotWidth <= 0 || touching) return;
        int x = Math.round(Math.round(getScrollX() / slotWidth) * slotWidth);
        if (x == getScrollX()) return;
        if (ValueAnimator.areAnimatorsEnabled()) smoothScrollTo(x, 0);
        else scrollTo(x, 0);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(settle);
        touching = false;
        super.onDetachedFromWindow();
    }
}
