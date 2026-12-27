package com.rideledger;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Outline;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.Arrays;

/** Detached Android views exercise the same event dispatch as the actual controls. */
final class ShapeTouchChecks {
    static void run(Instrumentation instrumentation) {
        instrumentation.runOnMainSync(() -> check(instrumentation.getTargetContext()));
    }

    private static void check(Context context) {
        LedgerStyle style = new LedgerStyle(context);
        int w = style.dp(104), h = style.dp(48), inset = (h - style.dp(44)) / 2;
        Probe lower = new Probe(context);
        Probe chip = new Probe(context);
        LedgerStyle.pressFeedback(chip);
        chip.setBackground(style.compactPill(style.rounded(style.soft, 0, LedgerStyle.PILL_RADIUS)));
        FrameLayout layers = new FrameLayout(context);
        layers.addView(lower, -1, -1);
        layers.addView(chip, -1, -1);
        layout(layers, w, h);
        for (float x : new float[]{1, w - 1}) {
            for (float y : new float[]{inset + 1, h - inset - 1}) tap(layers, x, y);
        }
        tap(layers, w / 2f, inset / 2f);
        tap(layers, w / 2f, h - inset / 2f);
        require(chip.downs == 0 && lower.downs == 0, "chip corners or insets activated a control");
        tap(layers, 1, h / 2f);
        tap(layers, w / 2f, inset + 1);
        require(chip.downs == 2 && lower.downs == 0, "visible chip edges were blocked");

        int[] clicks = {0};
        Button action = style.button("保存", LedgerStyle.Action.PRIMARY, () -> clicks[0]++);
        layout(action, w, h);
        require(!ShapeTouch.contains(action, 1, 1) && ShapeTouch.contains(action, w / 2f, h / 2f),
                "primary action does not follow its ripple mask");
        tap(action, 1, 1);
        action.performClick();
        require(clicks[0] == 1, "rejected pointer blocked programmatic or accessible activation");
        style.floatingAction(action);
        require(!ShapeTouch.contains(action, w / 2f, 0), "changed action kept its old hit area");

        ShapeTouch.Row currency = new ShapeTouch.Row(context);
        currency.setBackground(style.glass(LedgerStyle.PILL_RADIUS));
        Probe editor = new Probe(context);
        currency.addView(editor, -1, -1);
        layout(currency, w, h);
        tap(currency, w - 1, h - 1);
        tap(currency, w / 2f, h / 2f);
        require(editor.downs == 1, "child bypassed the currency outline or lost a valid tap");

        int[] listDowns = {0};
        ListView suggestions = new ListView(context) {
            @Override public boolean onTouchEvent(MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) listDowns[0]++;
                return true;
            }
        };
        layout(suggestions, w, h * 2);
        LedgerBlur.popup(suggestions, editor);
        Outline outline = new Outline();
        suggestions.getOutlineProvider().getOutline(suggestions, outline);
        require(suggestions.getClipToOutline() && outline.getRadius() > 0, "history overlay has square corners");
        tap(suggestions, 1, 1);
        tap(suggestions, w - 1, h * 2 - 1);
        tap(suggestions, w / 2f, h / 2f);
        require(listDowns[0] == 1, "history list hit area differs from its clip");

        int[] changes = {0};
        CashCurrencyStrip strip = new CashCurrencyStrip(context, style, Arrays.asList("CNY", "USD"),
                code -> changes[0]++);
        int width = style.dp(260);
        layout(strip, width, style.dp(54));
        drag(strip, 1, 1, width * .75f);
        require(changes[0] == 0, "transparent viewport corner turned into a drag");
        drag(strip, width * .25f, strip.getHeight() * .5f, width * 1.2f);
        require(changes[0] == 1, "accepted drag cannot travel beyond the visible track");
    }

    private static final class Probe extends TextView {
        int downs;
        Probe(Context context) { super(context); setClickable(true); }
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) downs++;
            return true;
        }
    }

    private static void layout(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private static void tap(View view, float x, float y) {
        long down = SystemClock.uptimeMillis();
        send(view, down, MotionEvent.ACTION_DOWN, x, y);
        send(view, down, MotionEvent.ACTION_UP, x, y);
    }

    private static void drag(View view, float x, float y, float end) {
        long down = SystemClock.uptimeMillis();
        send(view, down, MotionEvent.ACTION_DOWN, x, y);
        send(view, down, MotionEvent.ACTION_MOVE, end, view.getHeight() * .5f);
        send(view, down, MotionEvent.ACTION_UP, end, view.getHeight() * .5f);
    }

    private static void send(View view, long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        try { view.dispatchTouchEvent(event); }
        finally { event.recycle(); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
