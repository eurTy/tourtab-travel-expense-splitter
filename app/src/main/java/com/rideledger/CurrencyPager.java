package com.rideledger;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Swipes the whole chart. Only the visible currency and its incoming neighbour need views. */
final class CurrencyPager extends FrameLayout {
    private final List<String> codes;
    private final Function<String, View> createPage;
    private final Consumer<String> onSelected;
    private final LedgerStyle style;
    private final int slop;
    private View current, incoming;
    private int index, direction;
    private float startX, startY, offset;
    private boolean dragging, vertical;
    private ValueAnimator settling;

    CurrencyPager(Context context, LedgerStyle style, List<String> currencies, String initialCode,
                  Function<String, View> createPage, Consumer<String> onSelected) {
        super(context);
        this.style = style;
        this.createPage = createPage;
        this.onSelected = onSelected;
        codes = new ArrayList<>(currencies);
        if (codes.remove("CNY")) codes.add(0, "CNY");
        index = Math.max(0, codes.indexOf(initialCode));
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusable(codes.size() > 1);
        setClipToPadding(false);
        current = page(index);
        describe();
    }

    String selectedCode() { return codes.get(index); }

    void selectCode(String code) {
        if (settling != null) settling.end();
        int next = codes.indexOf(code);
        if (next < 0 || next == index) return;
        clearIncoming();
        removeView(current);
        index = next;
        current = page(index);
        changed();
    }

    private View page(int position) {
        View view = createPage.apply(codes.get(position));
        addView(view, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        return view;
    }

    private void describe() {
        if (Build.VERSION.SDK_INT >= 30)
            setStateDescription(selectedCode() + "，" + (index + 1) + "/" + codes.size());
    }

    private void changed() {
        describe();
        onSelected.accept(selectedCode());
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setScrollable(codes.size() > 1);
        if (index > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        if (index + 1 < codes.size()) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
    }

    private boolean move(int step) {
        int next = index + step;
        if (next < 0 || next >= codes.size()) return false;
        selectCode(codes.get(next));
        return true;
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) return move(1);
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) return move(-1);
        return super.performAccessibilityAction(action, args);
    }

    @Override public boolean onKeyDown(int key, KeyEvent event) {
        if (key == KeyEvent.KEYCODE_DPAD_RIGHT && move(1)) return true;
        if (key == KeyEvent.KEYCODE_DPAD_LEFT && move(-1)) return true;
        return super.onKeyDown(key, event);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (codes.size() < 2) return false;
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (settling != null) settling.end();
            startX = event.getX();
            startY = event.getY();
            dragging = vertical = false;
        } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            return startDrag(event);
        }
        return false;
    }

    private boolean startDrag(MotionEvent event) {
        if (vertical || dragging) return dragging;
        float dx = Math.abs(event.getX() - startX), dy = Math.abs(event.getY() - startY);
        vertical = dy > slop && dy >= dx;
        if (dx > slop && dx > dy && !vertical) {
            dragging = true;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        }
        return dragging;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (codes.size() < 2) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE && startDrag(event)) {
            drag(event.getX() - startX);
        } else if (dragging && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
            if (action == MotionEvent.ACTION_UP) drag(event.getX() - startX);
            dragging = false;
            boolean flick = event.getEventTime() - event.getDownTime() < 260 && Math.abs(offset) > style.dp(26);
            settle(action == MotionEvent.ACTION_UP && incoming != null && (flick || Math.abs(offset) > getWidth() * .25f));
        }
        return true;
    }

    private void clearIncoming() {
        if (incoming != null) removeView(incoming);
        incoming = null;
        direction = 0;
        shift(0);
    }

    private void drag(float dx) {
        int step = dx < 0 ? 1 : -1;
        if (step != direction) {
            clearIncoming();
            direction = step;
            int next = index + step;
            if (next >= 0 && next < codes.size()) {
                incoming = page(next);
                incoming.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            } else LedgerStyle.hapticTick(this);
        }
        float edge = style.dp(22);
        shift(incoming == null ? edge * (float) Math.tanh(dx / (3 * edge))
                : Math.max(-getWidth(), Math.min(dx, getWidth())));
    }

    private void shift(float x) {
        offset = x;
        current.setTranslationX(offset);
        if (incoming != null) {
            incoming.setTranslationX(direction * getWidth() + x);
            if (incoming.getMeasuredHeight() != current.getMeasuredHeight()) requestLayout();
        }
        invalidate();
    }

    private void settle(boolean advance) {
        settling = ValueAnimator.ofFloat(offset, advance ? -direction * getWidth() : 0f);
        settling.setDuration(ValueAnimator.areAnimatorsEnabled() ? 210 : 0);
        settling.setInterpolator(LedgerStyle.EASE);
        settling.addUpdateListener(a -> shift((Float) a.getAnimatedValue()));
        settling.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                settling = null;
                if (!advance) {
                    clearIncoming();
                    return;
                }
                removeView(current);
                current = incoming;
                incoming = null;
                current.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                index += direction;
                clearIncoming();
                LedgerStyle.hapticTick(CurrencyPager.this);
                changed();
            }
        });
        settling.start();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        if (incoming == null) return;
        float fraction = Math.abs(offset) / Math.max(1, getMeasuredWidth());
        int height = current.getMeasuredHeight() +
                Math.round((incoming.getMeasuredHeight() - current.getMeasuredHeight()) * fraction);
        setMeasuredDimension(getMeasuredWidth(), resolveSize(height + getPaddingBottom(), heightSpec));
    }

    /** Belongs below the ring rather than the entire legend. Moves with its page. */
    static View indicator(Context context, LedgerStyle style, int total, int selected) {
        return new View(context) {
            private final Paint dots = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                int count = Math.min(total, 5);
                int first = Math.max(0, Math.min(total - count, selected - count / 2));
                float radius = style.dp(5) * .5f, gap = style.dp(5), active = style.dp(14);
                float x = (getWidth() - (count - 1) * (2 * radius + gap) - active) / 2f;
                float y = getHeight() / 2f;
                for (int i = 0; i < count; i++) {
                    boolean marked = first + i == selected;
                    boolean more = i == 0 && first > 0 || i == count - 1 && first + count < total;
                    float w = marked ? active : radius * 2f;
                    dots.setColor(style.muted);
                    dots.setAlpha(marked ? 255 : more ? 56 : 96);
                    canvas.drawRoundRect(x, y - radius, x + w, y + radius, radius, radius, dots);
                    x += w + gap;
                }
            }
        };
    }

    @Override protected void onDetachedFromWindow() {
        if (settling != null) settling.end();
        if (dragging) {
            dragging = false;
            clearIncoming();
        }
        super.onDetachedFromWindow();
    }
}
