package com.rideledger;

import android.app.Instrumentation;
import android.content.Context;
import android.content.res.Configuration;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Measure the real currency keyboard independently of the device's display width. */
final class EnglishKeyboardChecks {
    static void run(Instrumentation instrumentation) {
        instrumentation.runOnMainSync(() -> {
            Context context = instrumentation.getTargetContext();
            check(context);
            Configuration large = new Configuration(context.getResources().getConfiguration());
            large.fontScale = 1.6f;
            check(context.createConfigurationContext(large));
        });
    }

    private static void check(Context context) {
        LedgerStyle style = new LedgerStyle(context);
        FrameLayout root = new FrameLayout(context);
        FormInput.CurrencyField code = new FormInput.CurrencyField(context);
        FormInput.AmountField amount = new FormInput.AmountField(context);
        LedgerKeyboard keyboard = new LedgerKeyboard(context, style, root);
        root.addView(code);
        root.addView(amount);
        root.addView(keyboard, -1, -2);
        // A detached test window has no focus event to switch the visible pad.
        keyboard.setVisibility(View.VISIBLE);
        ViewGroup deck = (ViewGroup) keyboard.getChildAt(0);
        deck.getChildAt(0).setVisibility(View.GONE);
        ViewGroup pad = (ViewGroup) deck.getChildAt(1);
        pad.setVisibility(View.VISIBLE);
        for (int width : new int[]{280, 320, 360, 412, 560}) {
            root.measure(View.MeasureSpec.makeMeasureSpec(style.dp(width), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(style.dp(400), View.MeasureSpec.EXACTLY));
            root.layout(0, 0, root.getMeasuredWidth(), root.getMeasuredHeight());
            checkRows(style, pad, width);
        }
        require(code.requestFocus() && !code.getShowSoftInputOnFocus(), "currency field focus or IME");
        code.setText("CNY");
        code.selectAll();
        for (String letter : new String[]{"U", "S", "D", "X"}) key(pad, letter).performClick();
        require("USD".contentEquals(code.getText()), "currency replacement or three-letter limit");
        TextView back = key(pad, "退格，长按清空");
        back.performClick();
        require("US".contentEquals(code.getText()), "currency backspace");
        require(back.performLongClick() && code.length() == 0, "currency long press");
        key(pad, "Z").performClick();
        key(pad, "清空").performClick();
        require(code.length() == 0, "clear currency");
        amount.setText("17.50");
        require(amount.requestFocus(), "amount field focus");
        key(pad, "Q").performClick();
        require("17.50".contentEquals(amount.getText()) && code.length() == 0, "letter leaked into amount");
    }

    private static void checkRows(LedgerStyle style, ViewGroup pad, int width) {
        require(pad.getChildCount() == 4, "expected three letter rows and one action row");
        String[] expected = {"QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM"};
        float pitch = (pad.getWidth() + style.dp(3)) / 10f;
        for (int r = 0; r < expected.length; r++) {
            ViewGroup row = (ViewGroup) pad.getChildAt(r);
            String letters = expected[r];
            int i = 0;
            for (int j = 0; j < row.getChildCount(); j++) {
                if (!(row.getChildAt(j) instanceof TextView key) || key.length() == 0) continue;
                String label = key.getText().toString();
                require(i < letters.length() && label.equals(letters.substring(i, i + 1)), "QWERTY order " + label);
                float x = pad.getWidth() / 2f + (i - (letters.length() - 1) / 2f) * pitch;
                require(Math.abs(key.getLeft() + key.getWidth() / 2f - x) <= 4f, "stagger " + label + " at " + width);
                require(key.getHeight() >= style.dp(44) && key.getPaint().measureText(label) <= key.getWidth(),
                        "key clipped " + label + " at " + width);
                require(!ShapeTouch.contains(key, 0, 0)
                        && ShapeTouch.contains(key, key.getWidth() / 2f, key.getHeight() / 2f), "key hit mask " + label);
                i++;
            }
            require(i == letters.length(), "missing letters in row " + r);
        }
        TextView back = key(pad, "退格，长按清空");
        require(back.getParent() == pad.getChildAt(2) && back.getLeft() > key(pad, "M").getRight()
                && back.getWidth() > key(pad, "M").getWidth() && back.getForeground() != null, "backspace placement");
        require(key(pad, "收起键盘").getForeground() != null && key(pad, "完成").isClickable(), "action row");
    }

    private static TextView key(ViewGroup pad, String label) {
        for (int r = 0; r < pad.getChildCount(); r++) {
            ViewGroup row = (ViewGroup) pad.getChildAt(r);
            for (int j = 0; j < row.getChildCount(); j++) {
                if (row.getChildAt(j) instanceof TextView key
                        && (label.contentEquals(key.getText()) || label.equals(key.getContentDescription()))) return key;
            }
        }
        throw new AssertionError("missing keyboard key " + label);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
