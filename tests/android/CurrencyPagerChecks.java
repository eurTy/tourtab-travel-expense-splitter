package com.rideledger;

import android.content.Context;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/** Runs on the UI thread. Pages are real views, with different heights for different charts. */
final class CurrencyPagerChecks {
    private CurrencyPagerChecks() {}

    static void run(Context context) {
        LedgerStyle style = new LedgerStyle(context);
        List<String> changes = new ArrayList<>();
        Function<String, View> create = code -> {
            View page = new View(context);
            page.setTag("chart-" + code);
            page.setMinimumHeight(style.dp("USD".equals(code) ? 172 : 88));
            return page;
        };
        List<String> codes = Collections.unmodifiableList(Arrays.asList("USD", "JPY", "CNY", "KWD"));
        CurrencyPager pager = new CurrencyPager(context, style, codes, "", create, changes::add);
        checkPage(pager, "CNY", style.dp(256));
        require(changes.isEmpty() && codes.get(0).equals("USD"), "initial CNY ordering mutated the source or fired a callback");
        pager.selectCode("USD");
        checkPage(pager, "USD", style.dp(256));
        checkPage(pager, "USD", style.dp(420));
        pager.selectCode("USD");
        pager.selectCode("KWD");
        checkPage(pager, "KWD", style.dp(240));
        require(changes.equals(Arrays.asList("USD", "KWD")), "selection changes must notify exactly once");

        changes.clear();
        CurrencyPager restored = new CurrencyPager(context, style, codes, "JPY", create, changes::add);
        checkPage(restored, "JPY", style.dp(256));
        CurrencyPager foreign = new CurrencyPager(context, style, Arrays.asList("USD", "JPY"), "CNY", create, changes::add);
        checkPage(foreign, "USD", style.dp(256));
        require(changes.isEmpty(), "restoring a currency or falling back to the first page notified a change");

        int forward = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        int back = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        foreign.performAccessibilityAction(back, null);
        require("USD".equals(foreign.selectedCode()) && changes.isEmpty(), "backward scroll wrapped past the first page");
        require(foreign.performAccessibilityAction(forward, null) && "JPY".equals(foreign.selectedCode()),
                "accessible forward scroll did not select JPY");
        foreign.performAccessibilityAction(forward, null);
        require("JPY".equals(foreign.selectedCode()) && changes.equals(Collections.singletonList("JPY")),
                "forward scroll wrapped past the last page");
        require(foreign.performAccessibilityAction(back, null) && "USD".equals(foreign.selectedCode())
                        && changes.equals(Arrays.asList("JPY", "USD")), "accessible backward scroll did not return to USD");

        changes.clear();
        CurrencyPager single = new CurrencyPager(context, style, Collections.singletonList("KWD"), "", create, changes::add);
        checkPage(single, "KWD", style.dp(256));
        single.selectCode("KWD");
        single.performAccessibilityAction(forward, null);
        single.performAccessibilityAction(back, null);
        require("KWD".equals(single.selectedCode()) && changes.isEmpty(), "single currency generated a spurious change");
    }

    private static void checkPage(CurrencyPager pager, String code, int width) {
        pager.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
        pager.layout(0, 0, width, pager.getMeasuredHeight());
        View page = pager.findViewWithTag("chart-" + code);
        require(code.equals(pager.selectedCode()) && pager.getWidth() == width && page != null
                        && page.getVisibility() == View.VISIBLE && page.getWidth() > 0 && page.getWidth() <= width
                        && page.getHeight() >= page.getMinimumHeight() && pager.getHeight() >= page.getHeight(),
                "wrong currency or clipped chart after layout at " + width + "px: " + code);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
