package com.rideledger;

import android.app.Instrumentation;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;

import java.time.LocalDate;

/** Exercise calendar boundaries and deterministic, single-step wheel input on the UI thread. */
final class ConsumptionWheelChecks {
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
        LocalDate[] date = {LocalDate.of(2027, 12, 31)};
        int[] daySteps = {0}, hourSteps = {0}, minuteSteps = {0};
        ConsumptionWheel day = new ConsumptionWheel(context, style, "日", 1, 31, 31, n -> daySteps[0] += n);
        ConsumptionWheel month = new ConsumptionWheel(context, style, "月", 1, 12, 12, n -> {
            date[0] = ConsumptionSheet.shiftMonth(date[0], n);
            day.setRange(1, date[0].lengthOfMonth(), day.value());
        });
        ConsumptionWheel hour = new ConsumptionWheel(context, style, "时", 0, 23, 23, n -> hourSteps[0] += n);
        ConsumptionWheel minute = new ConsumptionWheel(context, style, "分", 0, 59, 59, n -> minuteSteps[0] += n);
        LinearLayout row = new LinearLayout(context);
        for (ConsumptionWheel wheel : new ConsumptionWheel[]{month, day, hour, minute}) {
            row.addView(wheel, new LinearLayout.LayoutParams(0, -1, 1));
        }
        drawNarrow(row, style);
        step(month, true, 1);
        require(date[0].equals(LocalDate.of(2028, 1, 31)), "December to January lost the year");
        step(month, false, 12);
        require(date[0].equals(LocalDate.of(2027, 12, 31)), "January to December lost the year");
        step(month, true, 1);
        step(month, true, 2);
        require(date[0].equals(LocalDate.of(2028, 2, 29)) && day.value() == 29, "leap month end");
        day.setRange(1, 28, 31);
        require(day.value() == 28 && daySteps[0] == 0, "range clamp emitted a user step");
        step(day, true, 1);
        require(daySteps[0] == 1, "short month forward direction");
        step(day, false, 28);
        require(daySteps[0] == 0, "short month reverse direction");
        day.setRange(1, 31, 30);
        step(day, true, 31);
        require(ConsumptionSheet.shiftMonth(LocalDate.of(2027, 3, 31), -1).equals(LocalDate.of(2027, 2, 28)),
                "non-leap February");
        require(ConsumptionSheet.shiftMonth(LocalDate.of(2027, 12, 31), 2).equals(LocalDate.of(2028, 2, 29)),
                "multi-step month movement");
        step(hour, true, 0);
        require(hourSteps[0] == 1 && minute.value() == 59, "hour wrap or minute interference");
        step(minute, true, 0);
        require(minuteSteps[0] == 1 && hour.value() == 0, "minute wrap or hour interference");
        step(minute, false, 59);
        step(hour, false, 23);
        require(hourSteps[0] == 0 && minuteSteps[0] == 0, "reverse time steps");
        drawNarrow(row, style);
    }

    private static void step(ConsumptionWheel wheel, boolean forward, int expected) {
        int action = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        require(wheel.performAccessibilityAction(action, null), "wheel rejected accessibility scroll");
        require(wheel.value() == expected, "expected immediate step to " + expected + ", got " + wheel.value());
        wheel.settle();
        require(wheel.value() == expected, "settling repeated a step");
    }

    private static void drawNarrow(LinearLayout row, LedgerStyle style) {
        int width = style.dp(232), height = style.dp(180);
        row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        row.layout(0, 0, width, height);
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            require(child.getWidth() >= style.dp(44) && child.getLeft() >= 0 && child.getRight() <= width,
                    "narrow wheel escaped its column");
        }
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try { row.draw(new Canvas(image)); }
        finally { image.recycle(); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
