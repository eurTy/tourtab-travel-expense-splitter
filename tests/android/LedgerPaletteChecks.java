package com.rideledger;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Test the packaged day/night resources and the role used by each chart and record icon. */
final class LedgerPaletteChecks {
    static void run(Context context) throws Exception {
        for (int mode : new int[]{Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES}) {
            Configuration config = new Configuration(context.getResources().getConfiguration());
            config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | mode;
            Context themed = context.createConfigurationContext(config);
            for (int glass : new int[]{R.color.ledger_glass, R.color.ledger_glass_end}) {
                int panel = over(themed.getColor(glass), themed.getColor(R.color.ledger_page_glow));
                int track = over(themed.getColor(R.color.ledger_soft), panel);
                Set<Integer> used = new HashSet<>();
                for (ExpenseCategory category : ExpenseCategory.values()) {
                    int color = LedgerCharts.categoryColor(themed, category);
                    require(color == LedgerCharts.recordColor(themed, "shared", category), "category icon and chart disagree");
                    check(used, color, track);
                }
                for (int i = 0; i < Team.MAX_DEVICES; i++) check(used, LedgerCharts.memberColor(themed, i), track);
                String[] kinds = {LedgerReview.CASH_FILTER, "transfer", "exchange"};
                int[] icons = {R.color.ledger_cash_in_fg, R.color.ledger_cash_repay_fg, R.color.ledger_cash_exchange_fg};
                int[] badges = {R.color.ledger_cash_in_bg, R.color.ledger_cash_repay_bg, R.color.ledger_cash_exchange_bg};
                int tile = over(themed.getColor(glass), panel);
                for (int i = 0; i < kinds.length; i++) {
                    int color = LedgerCharts.recordColor(themed, kinds[i], ExpenseCategory.OTHER);
                    require(color == themed.getColor(icons[i]), "cash action and record disagree");
                    check(used, color, over(themed.getColor(badges[i]), tile));
                }
            }
        }

        // A one-cent slice must not disappear into the gap or acquire a rounded 0% label.
        LedgerCharts.Slice tiny = new LedgerCharts.Slice("补给", 1, 0, "0.01", "<1%");
        LedgerCharts.Slice large = new LedgerCharts.Slice("交通", 99999, 0, "999.99", ">99%");
        float[] arcs = LedgerCharts.sliceSweeps(Arrays.asList(tiny, large), 100000);
        require(arcs[0] > 2 && Math.abs(arcs[0] + arcs[1] - 360) < .001, "tiny slice hidden or ring incomplete");
        require("<1%".equals(tiny.percentText) && ">99%".equals(large.percentText), "lost precise percentage labels");

        // Only the second member performed these actions. Filtered rows must keep their seat.
        LedgerStore.Trip trip = new LedgerStore.Trip("colors", "原币", "甲", "乙", "", "a");
        LedgerReport report = LedgerReport.from(new LedgerStore.Snapshot(trip, Arrays.asList(
                new LedgerStore.Event("deposit", trip.id, "topup", 1, new JSONObject().put("person", "b")
                        .put("currency", "CNY").put("amount", 3000)),
                new LedgerStore.Event("exchange", trip.id, "exchange", 2, new JSONObject().put("person", "b")
                        .put("fromCurrency", "CNY").put("fromAmount", 700).put("toCurrency", "USD").put("toAmount", 100)))));
        int seen = 0;
        for (LedgerReport.Section section : report.sections) {
            if (!"资金往来".equals(section.title)) continue;
            for (LedgerReport.Entry entry : section.entries) for (LedgerReport.Entry member : entry.memberTotals) {
                require(member.memberIndex == 1, "member color shifted after filtering");
                seen++;
            }
        }
        require(seen == 2, "missing cash or exchange subtotal");
    }

    private static void check(Set<Integer> used, int color, int background) {
        require(used.add(color), "reused role color " + Integer.toHexString(color));
        float a = Color.luminance(color) + .05f, b = Color.luminance(background) + .05f;
        require(Math.max(a, b) >= 3f * Math.min(a, b), "low contrast icon or bar " + Integer.toHexString(color));
    }

    private static int over(int foreground, int background) {
        int a = Color.alpha(foreground), b = 255 - a;
        return Color.rgb((Color.red(foreground) * a + Color.red(background) * b + 127) / 255,
                (Color.green(foreground) * a + Color.green(background) * b + 127) / 255,
                (Color.blue(foreground) * a + Color.blue(background) * b + 127) / 255);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
