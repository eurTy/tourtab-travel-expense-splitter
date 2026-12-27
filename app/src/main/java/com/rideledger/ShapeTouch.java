package com.rideledger;

import android.content.Context;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.LinearLayout;
import android.widget.ListView;

/** Hit-test the painted face, not the rectangular layout slot around it. */
final class ShapeTouch {
    private final float radius;
    private boolean rejected;

    ShapeTouch() { this(-1); }
    private ShapeTouch(float radius) { this.radius = radius; }

    // Own a rejected DOWN through UP/CANCEL so it cannot click another view underneath.
    // Parents may still intercept scrolling. Once accepted, drags keep their full range.
    boolean reject(View view, MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            float x = event.getX(), y = event.getY();
            rejected = radius < 0 ? !contains(view, x, y) :
                    !inside(view.getWidth(), view.getHeight(), radius, x, y);
        }
        return rejected;
    }

    static boolean contains(View view, float x, float y) {
        Drawable face = view.getBackground();
        if (view.getForeground() instanceof RippleDrawable) face = view.getForeground();
        int width = view.getWidth(), height = view.getHeight();
        if (face instanceof InsetDrawable) {
            Rect inset = new Rect();
            face.getPadding(inset);
            x -= inset.left;
            y -= inset.top;
            width -= inset.left + inset.right;
            height -= inset.top + inset.bottom;
            face = ((InsetDrawable) face).getDrawable();
        }
        if (face instanceof RippleDrawable)
            face = ((RippleDrawable) face).findDrawableByLayerId(android.R.id.mask);
        float radius = face instanceof GradientDrawable ? ((GradientDrawable) face).getCornerRadius()
                : face instanceof LedgerGlass ? ((LedgerGlass) face).radiusPx() : 0;
        return inside(width, height, radius, x, y);
    }

    static boolean inside(float width, float height, float radius, float x, float y) {
        if (x < 0 || y < 0 || x >= width || y >= height) return false;
        float r = Math.min(radius, Math.min(width, height) * .5f);
        float dx = Math.max(0, r - Math.min(x, width - x));
        float dy = Math.max(0, r - Math.min(y, height - y));
        return dx * dx + dy * dy <= r * r;
    }

    /** A compound face can contain independent buttons or an editable field. */
    static class Row extends LinearLayout {
        private final ShapeTouch shape = new ShapeTouch();

        Row(Context context) { super(context); }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            return shape.reject(this, event) || super.dispatchTouchEvent(event);
        }
    }

    static void clipTopCorners(View sheet, float radius) {
        // A round rect extended below the view keeps the lower corners square even on API 26.
        sheet.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight() + Math.round(radius), radius);
            }
        });
        sheet.setClipToOutline(true);
    }

    /** Clip the snapshot, selector, scrollbars and list items to a single inner contour. */
    static void menu(View content) {
        if (content == null) return;
        GradientDrawable frame = (GradientDrawable) content.getContext().getDrawable(R.drawable.ledger_menu_background);
        Rect padding = new Rect();
        frame.getPadding(padding);
        float radius = Math.max(0, frame.getCornerRadius() - padding.left);
        content.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        content.setClipToOutline(true);
        if (content instanceof ListView) {
            ListView list = (ListView) content;
            // The row owns touch feedback. Keep a separate visible keyboard focus indicator.
            GradientDrawable focus = new GradientDrawable();
            focus.setColor(content.getContext().getColor(R.color.ledger_pressed));
            focus.setCornerRadius(radius);
            StateListDrawable selector = new StateListDrawable();
            selector.addState(new int[]{android.R.attr.state_focused, -android.R.attr.state_pressed}, focus);
            list.setSelector(selector);
            list.setOnTouchListener(new ShapeTouch(radius)::reject);
        }
    }
}
