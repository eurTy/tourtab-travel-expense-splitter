package com.rideledger;

import android.content.Context;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.math.BigInteger;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Native View checks for the same gestures and currency changes used on the main screens. */
final class DisplayChecks {
    private DisplayChecks() {}

    static void typing(Context context) {
        LinearLayout host = new LinearLayout(context);
        host.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        host.setOrientation(LinearLayout.VERTICAL);
        EditText name = FormInput.textField(context);
        host.addView(name);
        host.addView(new FormInput.AmountField(context));
        host.addView(new FormInput.CurrencyField(context));
        int width = new LedgerStyle(context).dp(240);
        for (String part : new String[]{"帕", "米", "尔", " Road 12"}) {
            name.append(part);
            layout(host, width);
            require(name.getLayout().getParagraphDirection(0) == android.text.Layout.DIR_LEFT_TO_RIGHT
                            && name.getLayout().getPrimaryHorizontal(0) == 0
                            && name.getLayout().getPrimaryHorizontal(name.length()) > 0,
                    "name shifted away from the left edge while typing " + part);
        }
        name.setSelection(3, 8);
        name.getText().replace(name.getSelectionStart(), name.getSelectionEnd(), "公路");
        require("帕米尔公路 12".contentEquals(name.getText()), "selection replacement changed text order");
        inputAlignment(host, null);
    }

    // Run against the completed forms, where a page-specific style could override the default.
    static void inputAlignment(View view, EditText mainAmount) {
        if (view instanceof EditText) {
            EditText field = (EditText) view;
            boolean pad = field instanceof FormInput.AmountField || field instanceof FormInput.CurrencyField;
            int expected = pad && field != mainAmount ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT;
            int gravity = Gravity.getAbsoluteGravity(field.getGravity(), field.getLayoutDirection());
            require(field.getLayoutDirection() == View.LAYOUT_DIRECTION_LTR
                            && field.getTextAlignment() == View.TEXT_ALIGNMENT_GRAVITY
                            && (gravity & Gravity.HORIZONTAL_GRAVITY_MASK) == expected,
                    "wrong alignment for " + field.getContentDescription() + " / " + field.getHint()
                            + " dir=" + field.getTextDirection() + " layout=" + field.getLayoutDirection()
                            + " align=" + field.getTextAlignment() + " gravity=" + gravity + " expected=" + expected);
            if (field instanceof FormInput.CurrencyField && field.getParent() instanceof ShapeTouch.Row) {
                ViewGroup capsule = (ViewGroup) field.getParent();
                require(capsule.getChildCount() == 1 && capsule.isClickable()
                                && field.getCompoundPaddingLeft() == field.getCompoundPaddingRight()
                                && field.getWidth() == capsule.getWidth(),
                        "currency capsule has a trailing control or off-center text");
            }
        } else if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) inputAlignment(group.getChildAt(i), mainAmount);
        }
    }

    static void tripActions(Context context) {
        LedgerStyle style = new LedgerStyle(context);
        LinearLayout list = new LinearLayout(context);
        LinearLayout face = new ShapeTouch.Row(context);
        face.setMinimumHeight(style.dp(76));
        int[] actions = new int[3];
        face.setOnClickListener(v -> actions[0]++);
        TextView title = style.text("旅行名称", 16, style.ink);
        face.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        View report = style.button("报告", LedgerStyle.Action.QUIET, () -> actions[1]++);
        face.addView(report, new LinearLayout.LayoutParams(style.dp(80), -2));
        View remove = style.button("删除", LedgerStyle.Action.QUIET, () -> actions[2]++);
        TripCard card = new TripCard(face, report, remove, style);
        list.addView(card, new LinearLayout.LayoutParams(-1, -2));
        layout(list, style.dp(290));
        int before = title.getWidth();
        require(remove.getVisibility() != View.VISIBLE && report.getVisibility() == View.VISIBLE,
                "destructive action initially exposed");
        swipe(card, style.dp(228), style.dp(28), false);
        layout(list, style.dp(290));
        require(actions[0] + actions[1] + actions[2] == 0 && title.getWidth() == before
                        && remove.getVisibility() == View.VISIBLE && report.getVisibility() == View.INVISIBLE
                        && remove.isEnabled() && face.getRight() < remove.getLeft(),
                "swipe must expose just the action and keep the title in place");
        swipe(card, style.dp(28), style.dp(220), false);
        layout(list, style.dp(290));
        require(remove.getVisibility() != View.VISIBLE && report.getVisibility() == View.VISIBLE
                        && face.getWidth() == card.getWidth() && actions[0] == 0,
                "closing the action selected the trip or left controls hidden");
        swipe(card, style.dp(170), style.dp(163), true);
        require(actions[0] + actions[1] + actions[2] == 0, "cancellation triggered an action");
    }

    private static void layout(View view, int width) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
    }

    private static void swipe(View target, int start, int end, boolean cancel) {
        long now = SystemClock.uptimeMillis();
        int[] actions = {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_MOVE,
                cancel ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP};
        for (int i = 0; i < actions.length; i++) {
            float x = i == 0 ? start : i == 1 ? (start + end) / 2f : end;
            MotionEvent event = MotionEvent.obtain(now, now + 40L * i, actions[i], x, target.getHeight() / 2f, 0);
            try { target.dispatchTouchEvent(event); } finally { event.recycle(); }
        }
    }

    static void shortcuts(Context context) {
        for (float scale : new float[]{1f, 1.15f, 1.3f, 1.6f}) {
            android.content.res.Configuration config = new android.content.res.Configuration(context.getResources().getConfiguration());
            config.fontScale = scale;
            Context ui = context.createConfigurationContext(config);
            LedgerStyle style = new LedgerStyle(ui);
            NoteInput note = new NoteInput(new android.widget.EditText(ui), style, "Xiamen");
            LinearLayout chips = (LinearLayout) note.categoryScroll.getChildAt(0);
            require(chips.getChildCount() == ExpenseCategory.SHORTCUTS.size(), "missing expense category");
            for (int dp : new int[]{260, 324, 256, 352}) {
                int width = style.dp(dp);
                note.setCategoryTextSize(dp < 300 ? 13 : 14);
                note.fitCategoryChips(width);
                layout(note.categoryScroll, width);
                require(chips.getWidth() <= width, "last category offscreen at " + dp + "dp × " + scale);
                for (int i = 0; i < chips.getChildCount(); i++) {
                    TextView chip = (TextView) chips.getChildAt(i);
                    int start = chip.getLeft();
                    chip.performClick();
                    layout(note.categoryScroll, width);
                    require(chip.isSelected() && chip.getLeft() == start && chip.getWidth() >= style.dp(44)
                                    && chip.getHeight() >= style.dp(44) && chip.getRight() <= width
                                    && LedgerStyle.textWidth(chip) <= chip.getWidth() + 1
                                    && ExpenseCategory.SHORTCUTS.get(i).applyTo("Xiamen").equals(note.value()),
                            "clipped or unstable shortcut " + chip.getText() + " at " + dp + "dp × " + scale);
                }
            }
        }
    }

    static void paymentCurrency(Context context) {
        for (float scale : new float[]{1f, 1.15f, 1.3f}) {
            android.content.res.Configuration config = new android.content.res.Configuration(context.getResources().getConfiguration());
            config.fontScale = scale;
            LedgerStyle style = new LedgerStyle(context.createConfigurationContext(config));
            TextView line = PaymentTotalsView.totalLine(style);
            LinearLayout container = new LinearLayout(line.getContext());
            container.addView(line, new LinearLayout.LayoutParams(-1, -2));
            for (int dp : new int[]{350, 280, 320}) {
                int width = style.dp(dp);
                for (String money : new String[]{"300.00 CNY", "42.00 USD", "15,000 JPY", "46.200 KWD"}) {
                    String label = money.endsWith("USD") ? "实付合计" : "分摊合计";
                    PaymentTotalsView.setTotal(line, style, label, money);
                    layout(container, width);
                    layout(container, width); // first layout recomputes the gap for this width
                    String visible = label + " " + money;
                    require(visible.equals(line.getText().toString()), "total text changed");
                    android.text.Layout drawing = line.getLayout();
                    String at = " at " + dp + "dp × " + scale + " " + money;
                    require(drawing != null && drawing.getLineCount() == 1 && drawing.getEllipsisCount(0) == 0,
                            "amount or code wrapped" + at);
                    int currencyX = (int) drawing.getPrimaryHorizontal(visible.length() - 3);
                    int end = (int) drawing.getPrimaryHorizontal(visible.length());
                    require(currencyX > 0 && end > currencyX && end <= width && end >= width - style.dp(8),
                            "currency not right aligned" + at + " " + end + "/" + width);
                    android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(width, line.getHeight(),
                            android.graphics.Bitmap.Config.ARGB_8888);
                    try {
                        line.draw(new android.graphics.Canvas(bitmap));
                        int ink = 0;
                        for (int y = 0; y < bitmap.getHeight(); y++)
                            for (int x = currencyX; x < end; x++)
                                if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) > 80) ink++;
                        require(ink > 8, "currency glyphs not drawn" + at);
                    } finally {
                        bitmap.recycle();
                    }
                }
            }
        }
    }

    static void spending(Context context) {
        LedgerStyle style = new LedgerStyle(context);
        Map<String, BigInteger> original = new LinkedHashMap<>();
        original.put("CNY", BigInteger.valueOf(75000));
        original.put("USD", BigInteger.valueOf(4200));
        CurrencyConversion rates = new CurrencyConversion("CNY", Collections.singletonMap("USD", "0.14"));
        LinearLayout parent = new LinearLayout(context);
        Consumer<String> select = style.spendingSummary(parent, original, "CNY", rates, "CNY", LedgerStyle.TRIP_TITLE, code -> {});
        LinearLayout row = (LinearLayout) parent.getChildAt(0);
        TextView main = (TextView) row.getChildAt(0);
        TextView raw = (TextView) row.getChildAt(1);
        select.accept("USD");
        require("折合 1,050.00 CNY".equals(plain(main)) && "750.00 CNY\n42.00 USD".equals(plain(raw))
                && raw.getContentDescription().toString().endsWith("42.00 USD"), "lost the original USD total");
        parent.removeAllViews();
        original.put("JPY", BigInteger.valueOf(30000));
        select = style.spendingSummary(parent, original, "CNY", rates, "CNY", LedgerStyle.TRIP_TITLE, code -> {});
        main = (TextView) ((LinearLayout) parent.getChildAt(0)).getChildAt(0);
        require("750.00 CNY".equals(plain(main)), "partial conversion was presented as the full trip total");
        select.accept("JPY");
        require("30,000 JPY".equals(plain(main)), "missing JPY quote changed the amount or precision");
        select.accept("USD");
        require("42.00 USD".equals(plain(main)), "native summary did not follow the selected currency");
    }

    private static String plain(TextView text) { return text.getText().toString().replace('\u00a0', ' '); }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
