package com.rideledger;

import android.app.Dialog;
import android.graphics.Insets;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** Stable window bounds for bottom sheets, including when the IME animation is interrupted. */
final class SheetViewport extends FrameLayout {
    private final int maxWidth;

    private SheetViewport(Dialog dialog, LedgerStyle style, LinearLayout panel, View cancel) {
        super(panel.getContext());
        maxWidth = style.dp(LedgerStyle.FORM_MAX_WIDTH);
        addView(panel, new LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        // Only taps outside the panel cancel, and never while a write is in progress.
        panel.setClickable(true);
        panel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setOnClickListener(v -> { if (cancel.isEnabled()) dialog.cancel(); });
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (Build.VERSION.SDK_INT >= 30) {
            int bottom = panel.getPaddingBottom();
            setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
                // Keep the glass behind the gesture area. An open IME already includes that area.
                setPadding(bars.left, bars.top, bars.right, ime);
                panel.setPadding(panel.getPaddingLeft(), panel.getPaddingTop(), panel.getPaddingRight(),
                        bottom + Math.max(0, bars.bottom - ime));
                return insets;
            });
        }
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        getChildAt(0).getLayoutParams().width = Math.min(maxWidth, Math.max(0, width));
        super.onMeasure(widthSpec, heightSpec);
    }

    static void show(Dialog dialog, LedgerStyle style, LinearLayout panel, View cancel) {
        Window window = dialog.getWindow();
        // Never resize a floating WRAP_CONTENT window and reposition it in the same IME transition.
        // Anchor the panel inside a fixed viewport. Legacy Android resizes the viewport itself.
        int adjust = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            adjust = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN | adjust);
        window.setWindowAnimations(R.style.LedgerSheetMotion);
        style.glassWindow(window, panel);
        dialog.setContentView(new SheetViewport(dialog, style, panel, cancel));
        window.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        dialog.show();
    }

    /** Keep a visible portion of the form above the custom pad even in a short split-screen window. */
    static ScrollView padContainer(LedgerStyle style, View footer) {
        int fieldHeight = style.dp(LedgerStyle.CONTROL_HEIGHT + LedgerStyle.CONTROL_GAP);
        return new ScrollView(footer.getContext()) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = Math.max(0, MeasureSpec.getSize(heightSpec) - footer.getMeasuredHeight());
                int limit = available - Math.min(fieldHeight, available / 2);
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
    }
}
