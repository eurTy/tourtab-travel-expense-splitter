package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Displays aggregate figures, dates, export action, and unified low-saturation charts from a trip's ledger. */
final class TripReportView {
    private static final String TITLE = "旅行统计报告";
    private static final int FULL = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MEMBER_TITLE_SIZE = 16;
    private static final SimpleDateFormat SHORT_DATE = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);

    private final Activity activity;
    private final LedgerStyle style;
    private Map<String, String> convertedQuotes = Collections.emptyMap();
    private CurrencyConversion conversion;
    private boolean usingReference;
    private boolean showConverted = true;
    private boolean showMemberOriginal;

    private TripReportView(Activity activity) {
        this.activity = activity;
        style = new LedgerStyle(activity);
    }

    static Dialog show(Activity activity, TripStatistics statistics, Executor executor,
                       Consumer<BiConsumer<String, Map<String, String>>> openSettlement) {
        return show(activity, statistics, executor, openSettlement, null);
    }

    static Dialog show(Activity activity, TripStatistics statistics, Executor executor,
                       Consumer<BiConsumer<String, Map<String, String>>> openSettlement,
                       Runnable openExport) {
        return new TripReportView(activity).display(statistics, executor, openSettlement, openExport);
    }

    private Dialog display(TripStatistics statistics, Executor executor,
                           Consumer<BiConsumer<String, Map<String, String>>> openSettlement,
                           Runnable openExport) {
        Set<String> allCurrencies = collectCurrencies(statistics.report);
        LedgerCurrencyRates.Config initial = LedgerCurrencyRates.resolve(
                LedgerCurrencyRates.prefs(activity), statistics.trip.id, allCurrencies);
        conversion = initial.conversion;
        convertedQuotes = initial.quotes;
        usingReference = initial.usingReference;
        showConverted = conversion != null;

        Dialog dialog = new Dialog(activity, R.style.LedgerTheme);
        dialog.setTitle(TITLE);
        LinearLayout root = column();
        root.setBackground(style.pageBackdrop());
        root.getBackground().setAlpha(205);
        if (Build.VERSION.SDK_INT >= 28) root.setAccessibilityPaneTitle(TITLE);
        LinearLayout toolbar = style.topBar(TITLE, dialog::dismiss);
        int inset = style.contentInset(style.windowWidth(), LedgerStyle.PAGE_INSET, LedgerStyle.PAGE_MAX_WIDTH);
        toolbar.setPaddingRelative(inset - style.dp(12), toolbar.getPaddingTop(), inset, toolbar.getPaddingBottom());
        toolbar.setBaselineAligned(false);
        root.addView(toolbar);

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = column();
        body.setPadding(inset, style.dp(LedgerStyle.CONTROL_GAP), inset, style.dp(24));
        body.setClipToPadding(false);
        body.setClipChildren(false);
        scroll.addView(body, new ScrollView.LayoutParams(FULL, WRAP));
        root.addView(scroll, new LinearLayout.LayoutParams(FULL, 0, 1));

        Runnable[] rebuild = new Runnable[1];
        BiConsumer<String, Map<String, String>> onConverted = (currency, quotes) -> {
            LedgerCurrencyRates.saveQuotes(LedgerCurrencyRates.prefs(activity), statistics.trip.id, currency, quotes);
            conversion = new CurrencyConversion(currency, quotes);
            convertedQuotes = Collections.unmodifiableMap(new LinkedHashMap<>(quotes));
            usingReference = false;
            showConverted = true;
            showMemberOriginal = false;
            rebuild[0].run();
        };
        Runnable convert = () -> openSettlement.accept(onConverted);
        Runnable toggleMemberMode = () -> {
            showMemberOriginal = !showMemberOriginal;
            rebuild[0].run();
        };
        rebuild[0] = () -> {
            body.removeAllViews();
            buildReport(body, statistics, executor, convert, openExport, toggleMemberMode);
        };
        rebuild[0].run();

        Window window = dialog.getWindow();
        FormInput.fitActivityWindow(window, root);
        LedgerBlur.fullScreen(activity, window);
        dialog.setContentView(root);
        dialog.show();
        window.setLayout(FULL, FULL);
        return dialog;
    }

    private static Set<String> collectCurrencies(LedgerReport report) {
        Set<String> codes = new LinkedHashSet<>();
        for (LedgerReport.Section section : report.sections) {
            for (LedgerReport.Entry entry : section.entries) {
                for (LedgerReport.AmountColumn col : entry.amountColumns) {
                    codes.addAll(col.values.keySet());
                }
            }
        }
        return codes;
    }

    private void buildReport(LinearLayout body, TripStatistics statistics, Executor executor,
                             Runnable convert, Runnable openExport, Runnable toggleMemberMode) {
        LinearLayout header = column();
        header.setPadding(style.dp(4), style.dp(2), style.dp(4), style.dp(10));
        LinearLayout headRow = new LinearLayout(activity);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout nameCol = column();
        TextView name = style.heading(statistics.trip.name, LedgerStyle.PAGE_TITLE);
        name.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        name.setIncludeFontPadding(false);
        nameCol.addView(name, new LinearLayout.LayoutParams(FULL, WRAP));
        LedgerReport report = statistics.report;
        if (!report.records.isEmpty()) {
            TextView periodView = style.text(report.period, LedgerStyle.CAPTION, style.muted);
            periodView.setFontFeatureSettings("tnum");
            periodView.setPadding(0, style.dp(3), 0, 0);
            nameCol.addView(periodView);
        }
        headRow.addView(nameCol, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (openExport != null && !report.records.isEmpty()) {
            Button exportBtn = style.button("导出数据", LedgerStyle.Action.OUTLINE, openExport);
            exportBtn.setTextSize(LedgerStyle.CAPTION);
            style.floatingAction(exportBtn);
            LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(WRAP, WRAP);
            expLp.setMarginStart(style.dp(LedgerStyle.CONTROL_GAP));
            headRow.addView(exportBtn, expLp);
        }
        header.addView(headRow, new LinearLayout.LayoutParams(FULL, WRAP));
        body.addView(header, new LinearLayout.LayoutParams(FULL, WRAP));

        boolean solo = statistics.trip.people() == 1;
        if (!statistics.canVerifyTeam) {
            caption(header, "暂无法确认同步状态", style.warning);
            return;
        }
        if (report.records.isEmpty()) {
            TextView state = style.text(statistics.pending ? "尚有账目待同步" : solo ? "暂无账目" : "暂无已同步账目",
                    LedgerStyle.BODY, style.muted);
            state.setGravity(Gravity.CENTER);
            state.setPadding(0, style.dp(36), 0, style.dp(36));
            header.addView(state, new LinearLayout.LayoutParams(FULL, WRAP));
            return;
        }

        // Trip metadata row directly on page backdrop (no outer card box).
        LinearLayout metaDivider = column();
        metaDivider.setPadding(0, style.dp(10), 0, style.dp(8));
        style.divider(metaDivider);
        header.addView(metaDivider, new LinearLayout.LayoutParams(FULL, WRAP));
        LinearLayout metaGrid = new LinearLayout(activity);
        metaGrid.setOrientation(LinearLayout.HORIZONTAL);
        metaGrid.setPadding(0, 0, 0, style.dp(6));
        metaGrid.addView(metaCell("成员", report.memberCount + " 人小队"), new LinearLayout.LayoutParams(0, WRAP, 1));
        metaGrid.addView(metaCell("记录", report.records.size() + " 笔"), new LinearLayout.LayoutParams(0, WRAP, 1));
        metaGrid.addView(metaCell("币种", report.currencyCount + " 种"), new LinearLayout.LayoutParams(0, WRAP, 1));
        header.addView(metaGrid, new LinearLayout.LayoutParams(FULL, WRAP));

        String scope = statistics.pending ? "含待同步账目 · 按本机当前记录统计"
                : solo ? "本机账目统计" : "已同步账目统计";
        caption(header, scope, statistics.pending ? style.warning : style.muted);
        if (!report.memberPolicies.isEmpty()) {
            for (LedgerTotals.MemberPolicy policy : report.memberPolicies.values()) {
                String who = statistics.trip.nameOf(policy.target);
                String policyText;
                if ("all_history".equals(policy.mode)) {
                    policyText = policy.excluded.isEmpty() ? "" : who + " 已排除 " + policy.excluded.size() + " 笔共同支出";
                } else {
                    policyText = who + " 自 " + SHORT_DATE.format(new Date(policy.effectiveAt)) + " 起参与共同分摊";
                }
                if (!policyText.isEmpty()) caption(header, policyText, style.muted);
            }
        }

        LinearLayout totalsCard = summaryCard(body);
        LedgerReport.Section totals = section(report, "支出总计");
        if (totals == null || totals.entries.size() <= 1) {
            caption(totalsCard, solo ? "暂无支出" : "暂无已同步支出", style.muted);
        } else {
            addTotals(totalsCard, totals);
            addRatioSection(body, section(report, "消费分类"), true);
            addRatioSection(body, section(report, "支出类型"), false);
            addMemberSection(body, statistics.trip, section(report, "成员付款与承担"), convert, toggleMemberMode);
        }
        addFundsSection(body, statistics.trip, section(report, "资金往来"));
        addSection(body, section(report, "账本提醒"));
        if (report.settlement.isComplete()) addSettlementActions(body, statistics, executor);
    }

    private LinearLayout metaCell(String label, String value) {
        LinearLayout cell = column();
        TextView lbl = style.text(label, 12, style.muted);
        lbl.setIncludeFontPadding(false);
        TextView val = style.text(value, LedgerStyle.LABEL, style.title);
        val.setTypeface(LedgerStyle.MEDIUM);
        val.setFontFeatureSettings("tnum");
        val.setPadding(0, style.dp(2), 0, 0);
        cell.addView(lbl);
        cell.addView(val);
        return cell;
    }

    private void addTotals(LinearLayout summary, LedgerReport.Section totals) {
        SortedMap<String, BigInteger> original = new TreeMap<>();
        String count = "";
        for (LedgerReport.Entry entry : totals.entries) {
            if ("支出笔数".equals(entry.label)) count = entry.value + "支出";
            for (LedgerReport.AmountColumn column : entry.amountColumns)
                column.values.forEach((code, value) -> original.merge(code, value, BigInteger::add));
        }
        TextView tally = style.text(count, LedgerStyle.CAPTION, style.muted);
        tally.setTypeface(LedgerStyle.MEDIUM);
        LinearLayout title = style.fittingRow(style.sectionHeading(totals.title), tally);
        title.setPadding(0, 0, 0, style.dp(4));
        summary.addView(title, new LinearLayout.LayoutParams(FULL, WRAP));

        String base = conversion != null ? conversion.target : "CNY";
        if (showConverted && conversion != null && original.size() > 1) {
            SortedMap<String, BigInteger> converted = conversion.convertColumn(original);
            BigInteger heroVal = converted.get(base);
            if (heroVal != null) {
                String heroStr = formatMinor(heroVal, base) + " " + base;
                TextView hero = style.text(style.styledMoney(heroStr.replace(' ', '\u00a0'), 0.86f, 0.56f),
                        28, style.title);
                hero.setFontFeatureSettings("tnum");
                hero.setTypeface(Typeface.DEFAULT_BOLD);
                hero.setIncludeFontPadding(false);
                hero.setPadding(0, style.dp(2), 0, style.dp(8));
                summary.addView(hero, new LinearLayout.LayoutParams(FULL, WRAP));
                style.divider(summary);

                GridLayout grid = new GridLayout(activity);
                grid.setColumnCount(2);
                grid.setPadding(0, style.dp(6), 0, style.dp(2));
                List<String> codes = new ArrayList<>(original.keySet());
                codes.sort((a, b) -> a.equals(base) ? -1 : b.equals(base) ? 1 : a.compareTo(b));
                for (int i = 0; i < codes.size(); i++) {
                    String code = codes.get(i);
                    LinearLayout cell = new LinearLayout(activity);
                    cell.setOrientation(LinearLayout.HORIZONTAL);
                    cell.setGravity(Gravity.CENTER_VERTICAL);
                    cell.setPadding(i % 2 == 1 ? style.dp(10) : 0, style.dp(3), i % 2 == 0 ? style.dp(10) : 0, style.dp(3));
                    cell.addView(style.text(code, 12, style.muted), new LinearLayout.LayoutParams(WRAP, WRAP));
                    TextView val = style.text(style.styledDecimal(formatMinor(original.get(code), code), 0.88f), 14, style.title);
                    val.setTypeface(LedgerStyle.MEDIUM);
                    val.setFontFeatureSettings("tnum");
                    val.setGravity(Gravity.END);
                    val.setSingleLine(true);
                    cell.addView(val, new LinearLayout.LayoutParams(0, WRAP, 1));
                    GridLayout.LayoutParams glp = new GridLayout.LayoutParams(
                            GridLayout.spec(i / 2), GridLayout.spec(i % 2, 1f));
                    glp.width = 0;
                    grid.addView(cell, glp);
                }
                summary.addView(grid, new LinearLayout.LayoutParams(FULL, WRAP));
                return;
            }
        }
        List<String> values = new ArrayList<>();
        for (String code : original.keySet()) values.add(formatMinor(original.get(code), code) + " " + code);
        style.spendingTotals(summary, values.toArray(new String[0]), base);
    }

    private void addRatioSection(LinearLayout body, LedgerReport.Section section, boolean categoryColors) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        String singleCur = singleCurrencyForSection(rows);
        if (singleCur == null) {
            // Only falls back if an exotic unmapped currency has no reference rate.
            LinearLayout card = style.sectionCard(body, section.title, null);
            for (LedgerReport.Entry entry : rows) {
                LedgerReport.AmountColumn col = convertColumns(entry.amountColumns).get(0);
                LinearLayout labelRow = new LinearLayout(activity);
                labelRow.setOrientation(LinearLayout.HORIZONTAL);
                labelRow.setGravity(Gravity.CENTER_VERTICAL);
                if (categoryColors) {
                    View dot = new View(activity);
                    dot.setBackground(style.rounded(categoryDotColor(entry.label), Color.TRANSPARENT, 4));
                    LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(style.dp(7), style.dp(7));
                    dotLp.setMarginEnd(style.dp(7));
                    labelRow.addView(dot, dotLp);
                }
                labelRow.addView(style.text(entry.label, LedgerStyle.BODY, style.ink));
                LinearLayout values = column();
                for (String code : new TreeSet<>(col.values.keySet())) {
                    TextView value = style.text(style.styledMoney(amount(col, code) + " " + code, .9f, .76f), 15, style.title);
                    value.setTypeface(LedgerStyle.MEDIUM);
                    value.setFontFeatureSettings("tnum");
                    value.setGravity(Gravity.END);
                    values.addView(value, new LinearLayout.LayoutParams(FULL, WRAP));
                }
                LinearLayout row = style.fittingRow(labelRow, values);
                row.setPadding(0, style.dp(7), 0, style.dp(7));
                card.addView(row, new LinearLayout.LayoutParams(FULL, WRAP));
            }
            return;
        }
        BigInteger total = BigInteger.ZERO;
        for (LedgerReport.Entry entry : rows) {
            if (entry.amountColumns.isEmpty()) continue;
            LedgerReport.AmountColumn col = convertColumns(entry.amountColumns).get(0);
            total = total.add(col.values.getOrDefault(singleCur, BigInteger.ZERO));
        }
        TextView rightTotal = style.text("共 " + formatMinor(total, singleCur) + " " + singleCur, 12, style.muted);
        rightTotal.setFontFeatureSettings("tnum");
        LinearLayout card = style.sectionCard(body, section.title, rightTotal);
        double totalDouble = total.doubleValue();
        for (int i = 0; i < rows.size(); i++) {
            LedgerReport.Entry entry = rows.get(i);
            if (entry.amountColumns.isEmpty()) continue;
            LedgerReport.AmountColumn col = convertColumns(entry.amountColumns).get(0);
            BigInteger val = col.values.getOrDefault(singleCur, BigInteger.ZERO);
            float ratio = totalDouble > 0d ? (float) (val.doubleValue() / totalDouble) : 0f;
            int pct = totalDouble > 0d ? (int) Math.round(ratio * 100d) : 0;
            int color = categoryColors ? categoryDotColor(entry.label) : LedgerCharts.neutralTone(style, i);

            LinearLayout block = column();
            block.setPadding(0, style.dp(6), 0, style.dp(6));
            LinearLayout left = new LinearLayout(activity);
            left.setOrientation(LinearLayout.HORIZONTAL);
            left.setGravity(Gravity.CENTER_VERTICAL);
            if (categoryColors) {
                View dot = new View(activity);
                dot.setBackground(style.rounded(color, Color.TRANSPARENT, 4));
                LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(style.dp(7), style.dp(7));
                dotLp.setMarginEnd(style.dp(7));
                left.addView(dot, dotLp);
            }
            left.addView(style.text(entry.label, LedgerStyle.LABEL, style.ink));
            TextView right = style.text(formatMinor(val, singleCur) + "  (" + pct + "%)", LedgerStyle.LABEL, style.title);
            right.setFontFeatureSettings("tnum");
            right.setTypeface(LedgerStyle.MEDIUM);
            right.setGravity(Gravity.END);
            block.addView(style.fittingRow(left, right), new LinearLayout.LayoutParams(FULL, WRAP));

            LedgerCharts.RatioBar bar = new LedgerCharts.RatioBar(activity, style, color, ratio);
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(FULL, style.dp(5));
            barLp.topMargin = style.dp(6);
            block.addView(bar, barLp);
            card.addView(block, new LinearLayout.LayoutParams(FULL, WRAP));
        }
    }

    private void addMemberSection(LinearLayout body, LedgerStore.Trip trip, LedgerReport.Section section,
                                  Runnable convert, Runnable toggleMemberMode) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        View trailing = memberTrailingControls(convert, toggleMemberMode);
        boolean convertedActive = conversion != null && showConverted && !showMemberOriginal;
        String singleCur = convertedActive ? singleCurrencyForSection(rows) : singleCurrencyRaw(rows);
        if (singleCur == null) {
            // Original multi-currency mode: render matching sleek per-currency RatioBars instead of raw table grids.
            String base = conversion != null ? conversion.target : "CNY";
            int sage = activity.getColor(R.color.ledger_cat_lodging);
            int sand = activity.getColor(R.color.ledger_cat_meals);
            LinearLayout card = style.sectionCard(body, section.title, trailing);
            for (int i = 0; i < rows.size(); i++) {
                LedgerReport.Entry entry = rows.get(i);
                if (entry.amountColumns.size() < 2) continue;
                if (i > 0) style.divider(card);
                List<LedgerReport.AmountColumn> cols = showMemberOriginal ? entry.amountColumns : convertColumns(entry.amountColumns);
                TreeSet<String> curs = new TreeSet<>(cols.get(0).values.keySet());
                curs.addAll(cols.get(1).values.keySet());
                List<String> ordered = new ArrayList<>(curs);
                ordered.sort((a, b) -> a.equals(base) ? -1 : b.equals(base) ? 1 : a.compareTo(b));
                int color = LedgerCharts.memberColor(activity, memberSeatIndex(trip, entry.label, i));
                int shareColor = Color.argb(115, Color.red(color), Color.green(color), Color.blue(color));

                LinearLayout block = column();
                block.setPadding(0, style.dp(8), 0, style.dp(8));
                TextView memberName = style.heading(entry.label, MEMBER_TITLE_SIZE);
                block.addView(memberName, new LinearLayout.LayoutParams(FULL, WRAP));
                for (String cur : ordered) {
                    BigInteger paid = cols.get(0).values.getOrDefault(cur, BigInteger.ZERO);
                    BigInteger share = cols.get(1).values.getOrDefault(cur, BigInteger.ZERO);
                    BigInteger diff = paid.subtract(share);
                    BigInteger maxCur = BigInteger.ONE.max(paid).max(share);
                    // Scale bar against max across all members for this currency so comparisons stay honest.
                    for (LedgerReport.Entry other : rows) {
                        if (other.amountColumns.size() < 2) continue;
                        List<LedgerReport.AmountColumn> oCols = showMemberOriginal ? other.amountColumns : convertColumns(other.amountColumns);
                        maxCur = maxCur.max(oCols.get(0).values.getOrDefault(cur, BigInteger.ZERO));
                        maxCur = maxCur.max(oCols.get(1).values.getOrDefault(cur, BigInteger.ZERO));
                    }
                    double maxD = maxCur.doubleValue();

                    LinearLayout curHead = new LinearLayout(activity);
                    curHead.setOrientation(LinearLayout.HORIZONTAL);
                    curHead.setGravity(Gravity.CENTER_VERTICAL);
                    curHead.setPadding(0, style.dp(8), 0, 0);
                    TextView curLbl = style.text(cur, 12, style.muted);
                    curLbl.setTypeface(LedgerStyle.MEDIUM);
                    String diffText = diff.signum() > 0
                            ? "应收 +" + formatMinor(diff, cur) + " " + cur
                            : diff.signum() < 0
                            ? "应付 " + formatMinor(diff, cur) + " " + cur
                            : "已平";
                    int diffColor = diff.signum() > 0 ? sage : diff.signum() < 0 ? sand : style.muted;
                    TextView diffView = style.text(diffText, 12, diffColor);
                    diffView.setFontFeatureSettings("tnum");
                    diffView.setTypeface(LedgerStyle.MEDIUM);
                    diffView.setGravity(Gravity.END);
                    curHead.addView(curLbl, new LinearLayout.LayoutParams(0, WRAP, 1));
                    curHead.addView(diffView, new LinearLayout.LayoutParams(WRAP, WRAP));
                    block.addView(curHead, new LinearLayout.LayoutParams(FULL, WRAP));

                    block.addView(memberBarRow("实付", formatMinor(paid, cur),
                            (float) (paid.doubleValue() / maxD), color, false), new LinearLayout.LayoutParams(FULL, WRAP));
                    block.addView(memberBarRow("承担", formatMinor(share, cur),
                            (float) (share.doubleValue() / maxD), shareColor, true), new LinearLayout.LayoutParams(FULL, WRAP));
                }
                card.addView(block, new LinearLayout.LayoutParams(FULL, WRAP));
            }
            addRateSettingsRow(card, convert);
            return;
        }
        BigInteger maxVal = BigInteger.ONE;
        for (LedgerReport.Entry entry : rows) {
            if (entry.amountColumns.size() < 2) continue;
            List<LedgerReport.AmountColumn> cols = showMemberOriginal ? entry.amountColumns : convertColumns(entry.amountColumns);
            maxVal = maxVal.max(cols.get(0).values.getOrDefault(singleCur, BigInteger.ZERO));
            maxVal = maxVal.max(cols.get(1).values.getOrDefault(singleCur, BigInteger.ZERO));
        }
        double maxDouble = maxVal.doubleValue();
        LinearLayout card = style.sectionCard(body, section.title, trailing);
        int sage = activity.getColor(R.color.ledger_cat_lodging);
        int sand = activity.getColor(R.color.ledger_cat_meals);
        for (int i = 0; i < rows.size(); i++) {
            LedgerReport.Entry entry = rows.get(i);
            if (entry.amountColumns.size() < 2) continue;
            if (i > 0) style.divider(card);
            List<LedgerReport.AmountColumn> cols = showMemberOriginal ? entry.amountColumns : convertColumns(entry.amountColumns);
            BigInteger paid = cols.get(0).values.getOrDefault(singleCur, BigInteger.ZERO);
            BigInteger share = cols.get(1).values.getOrDefault(singleCur, BigInteger.ZERO);
            BigInteger diff = paid.subtract(share);
            int color = LedgerCharts.memberColor(activity, memberSeatIndex(trip, entry.label, i));
            int shareColor = Color.argb(115, Color.red(color), Color.green(color), Color.blue(color));

            LinearLayout block = column();
            block.setPadding(0, style.dp(8), 0, style.dp(8));
            TextView memberName = style.heading(entry.label, MEMBER_TITLE_SIZE);
            String diffText = diff.signum() > 0
                    ? "应收 +" + formatMinor(diff, singleCur) + " " + singleCur
                    : diff.signum() < 0
                    ? "应付 " + formatMinor(diff, singleCur) + " " + singleCur
                    : "已平 " + singleCur;
            int diffColor = diff.signum() > 0 ? sage : diff.signum() < 0 ? sand : style.muted;
            TextView diffView = style.text(diffText, 12, diffColor);
            diffView.setTypeface(LedgerStyle.MEDIUM);
            diffView.setFontFeatureSettings("tnum");
            diffView.setGravity(Gravity.END);
            block.addView(style.fittingRow(memberName, diffView), new LinearLayout.LayoutParams(FULL, WRAP));

            block.addView(memberBarRow("实付", formatMinor(paid, singleCur),
                    (float) (paid.doubleValue() / maxDouble), color, false), new LinearLayout.LayoutParams(FULL, WRAP));
            block.addView(memberBarRow("承担", formatMinor(share, singleCur),
                    (float) (share.doubleValue() / maxDouble), shareColor, true), new LinearLayout.LayoutParams(FULL, WRAP));
            card.addView(block, new LinearLayout.LayoutParams(FULL, WRAP));
        }
        addRateSettingsRow(card, convert);
    }

    private void addRateSettingsRow(LinearLayout card, Runnable convert) {
        if (convert == null) return;
        style.divider(card);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(style.dp(42));
        row.setPadding(0, style.dp(4), 0, style.dp(2));
        String base = conversion != null ? conversion.target : LedgerCurrencyRates.DEFAULT_BASE;
        TextView left = style.text("全局原币 " + base, LedgerStyle.CAPTION, style.muted);
        TextView right = style.text("调整汇率 ›", LedgerStyle.CAPTION, style.primary);
        right.setTypeface(LedgerStyle.MEDIUM);
        row.addView(left, new LinearLayout.LayoutParams(0, WRAP, 1));
        row.addView(right, new LinearLayout.LayoutParams(WRAP, WRAP));
        row.setBackground(style.ripple(null, LedgerStyle.CONTROL_RADIUS));
        row.setFocusable(true);
        row.setClickable(true);
        LedgerStyle.pressFeedback(row);
        row.setOnClickListener(v -> {
            LedgerStyle.hapticTick(v);
            convert.run();
        });
        card.addView(row, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private View memberTrailingControls(Runnable convert, Runnable toggleMemberMode) {
        if (conversion == null) return null;
        LinearLayout toggle = new LinearLayout(activity);
        toggle.setOrientation(LinearLayout.HORIZONTAL);
        toggle.setGravity(Gravity.CENTER_VERTICAL);
        toggle.addView(underlineToggleTab("折算", !showMemberOriginal, () -> {
            if (showMemberOriginal) toggleMemberMode.run();
        }));
        LinearLayout.LayoutParams secondLp = new LinearLayout.LayoutParams(WRAP, WRAP);
        secondLp.setMarginStart(style.dp(12));
        toggle.addView(underlineToggleTab("原币", showMemberOriginal, () -> {
            if (!showMemberOriginal) toggleMemberMode.run();
        }), secondLp);
        return toggle;
    }

    private View underlineToggleTab(String text, boolean active, Runnable onClick) {
        LinearLayout tab = column();
        tab.setGravity(Gravity.CENTER_HORIZONTAL);
        tab.setPadding(style.dp(4), style.dp(6), style.dp(4), style.dp(2));
        TextView label = style.text(text, LedgerStyle.CAPTION, active ? style.primary : style.muted);
        label.setTypeface(active ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
        label.setIncludeFontPadding(false);
        tab.addView(label, new LinearLayout.LayoutParams(WRAP, WRAP));
        View line = new View(activity);
        line.setBackgroundColor(active ? style.primary : Color.TRANSPARENT);
        LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(FULL, style.dp(2));
        lineLp.topMargin = style.dp(3);
        tab.addView(line, lineLp);
        tab.setClickable(true);
        tab.setFocusable(true);
        tab.setOnClickListener(v -> {
            LedgerStyle.hapticTick(v);
            onClick.run();
        });
        return tab;
    }

    private void addFundsSection(LinearLayout body, LedgerStore.Trip trip, LedgerReport.Section section) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        String base = conversion != null ? conversion.target : "CNY";
        String unit = (showConverted && conversion != null) ? base : singleCurrencyRaw(rows);
        if (unit == null) {
            addSection(body, section);
            return;
        }
        LinearLayout card = style.sectionCard(body, section.title, null);

        for (int i = 0; i < rows.size(); i++) {
            LedgerReport.Entry entry = rows.get(i);
            if (i > 0) {
                View gap = new View(activity);
                card.addView(gap, new LinearLayout.LayoutParams(FULL, style.dp(6)));
                style.divider(card);
            }
            if (entry.amountColumns.size() == 2) {
                List<LedgerReport.AmountColumn> cols = convertColumns(entry.amountColumns);
                BigInteger totalOut = cols.get(0).values.getOrDefault(unit, BigInteger.ZERO);
                BigInteger totalIn = cols.get(1).values.getOrDefault(unit, BigInteger.ZERO);
                LinearLayout group = column();
                group.setPadding(0, style.dp(8), 0, style.dp(6));
                group.addView(fundHeaderRow(entry.label, entry.amountNote,
                        "换出 " + formatMinor(totalOut, unit) + " " + unit + " · 换入 " + formatMinor(totalIn, unit), unit));
                BigInteger maxVal = BigInteger.ONE.max(totalOut).max(totalIn);
                for (LedgerReport.Entry member : entry.memberTotals) {
                    if (member.amountColumns.size() < 2) continue;
                    List<LedgerReport.AmountColumn> mCols = convertColumns(member.amountColumns);
                    BigInteger mOut = mCols.get(0).values.getOrDefault(unit, BigInteger.ZERO);
                    BigInteger mIn = mCols.get(1).values.getOrDefault(unit, BigInteger.ZERO);
                    maxVal = maxVal.max(mOut).max(mIn);
                }
                double maxD = maxVal.doubleValue();
                for (int mIdx = 0; mIdx < entry.memberTotals.size(); mIdx++) {
                    LedgerReport.Entry member = entry.memberTotals.get(mIdx);
                    if (member.amountColumns.size() < 2) continue;
                    List<LedgerReport.AmountColumn> mCols = convertColumns(member.amountColumns);
                    BigInteger mOut = mCols.get(0).values.getOrDefault(unit, BigInteger.ZERO);
                    BigInteger mIn = mCols.get(1).values.getOrDefault(unit, BigInteger.ZERO);
                    int mColor = LedgerCharts.memberColor(activity, memberSeatIndex(trip, member.label, mIdx));
                    int mSubColor = Color.argb(115, Color.red(mColor), Color.green(mColor), Color.blue(mColor));
                    LinearLayout mBlock = column();
                    mBlock.setPadding(0, style.dp(8), 0, style.dp(2));
                    LinearLayout mHead = new LinearLayout(activity);
                    mHead.setOrientation(LinearLayout.HORIZONTAL);
                    mHead.setGravity(Gravity.CENTER_VERTICAL);
                    TextView mName = style.text(member.label, LedgerStyle.LABEL, style.ink);
                    mName.setTypeface(LedgerStyle.MEDIUM);
                    mHead.addView(mName, new LinearLayout.LayoutParams(0, WRAP, 1));
                    mHead.addView(style.text(member.amountNote, 12, style.muted));
                    mBlock.addView(mHead, new LinearLayout.LayoutParams(FULL, WRAP));
                    mBlock.addView(memberBarRow("换出", formatMinor(mOut, unit),
                            (float) (mOut.doubleValue() / maxD), mColor, false), new LinearLayout.LayoutParams(FULL, WRAP));
                    mBlock.addView(memberBarRow("换入", formatMinor(mIn, unit),
                            (float) (mIn.doubleValue() / maxD), mSubColor, true), new LinearLayout.LayoutParams(FULL, WRAP));
                    group.addView(mBlock, new LinearLayout.LayoutParams(FULL, WRAP));
                }
                card.addView(group, new LinearLayout.LayoutParams(FULL, WRAP));
            } else if (!entry.amountColumns.isEmpty()) {
                List<LedgerReport.AmountColumn> cols = convertColumns(entry.amountColumns);
                BigInteger total = cols.get(0).values.getOrDefault(unit, BigInteger.ZERO);
                LinearLayout group = column();
                group.setPadding(0, style.dp(8), 0, style.dp(6));
                group.addView(fundHeaderRow(entry.label, entry.amountNote,
                        formatMinor(total, unit), unit));
                if (!entry.memberTotals.isEmpty() && total.signum() > 0) {
                    double totalD = total.doubleValue();
                    for (int mIdx = 0; mIdx < entry.memberTotals.size(); mIdx++) {
                        LedgerReport.Entry member = entry.memberTotals.get(mIdx);
                        if (member.amountColumns.isEmpty()) continue;
                        List<LedgerReport.AmountColumn> mCols = convertColumns(member.amountColumns);
                        BigInteger mVal = mCols.get(0).values.getOrDefault(unit, BigInteger.ZERO);
                        float ratio = (float) (mVal.doubleValue() / totalD);
                        int pct = (int) Math.round(ratio * 100d);
                        int mColor = LedgerCharts.memberColor(activity, memberSeatIndex(trip, member.label, mIdx));
                        LinearLayout mBlock = column();
                        mBlock.setPadding(0, style.dp(6), 0, style.dp(2));
                        LinearLayout left = new LinearLayout(activity);
                        left.setOrientation(LinearLayout.HORIZONTAL);
                        left.setGravity(Gravity.CENTER_VERTICAL);
                        TextView mName = style.text(member.label, LedgerStyle.LABEL, style.ink);
                        mName.setTypeface(LedgerStyle.MEDIUM);
                        left.addView(mName);
                        if (!member.amountNote.isEmpty()) {
                            left.addView(style.text("  " + member.amountNote, 12, style.muted));
                        }
                        TextView right = style.text(formatMinor(mVal, unit) + "  (" + pct + "%)", 12, style.title);
                        right.setFontFeatureSettings("tnum");
                        right.setTypeface(LedgerStyle.MEDIUM);
                        right.setGravity(Gravity.END);
                        mBlock.addView(style.fittingRow(left, right), new LinearLayout.LayoutParams(FULL, WRAP));
                        LedgerCharts.RatioBar bar = new LedgerCharts.RatioBar(activity, style, mColor, ratio);
                        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(FULL, style.dp(4));
                        barLp.topMargin = style.dp(5);
                        mBlock.addView(bar, barLp);
                        group.addView(mBlock, new LinearLayout.LayoutParams(FULL, WRAP));
                    }
                }
                card.addView(group, new LinearLayout.LayoutParams(FULL, WRAP));
            } else {
                stat(card, entry, LedgerStyle.BODY);
            }
        }
    }

    private static int memberSeatIndex(LedgerStore.Trip trip, String displayName, int fallback) {
        if (trip != null && displayName != null) {
            for (int k = 0; k < trip.people(); k++) {
                String seatName = trip.nameOf(trip.member(k));
                if (displayName.equals(seatName) || displayName.equals(seatName + "（我）")) {
                    return k;
                }
            }
        }
        return fallback;
    }

    private LinearLayout fundHeaderRow(String label, String countNote, String valueText, String unit) {
        LinearLayout left = new LinearLayout(activity);
        left.setOrientation(LinearLayout.HORIZONTAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = style.text(label, LedgerStyle.BODY, style.title);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        left.addView(title);
        if (!countNote.isEmpty()) left.addView(style.text("  " + countNote, 12, style.muted));

        TextView right = style.text(valueText + " " + unit, 13, style.title);
        right.setFontFeatureSettings("tnum");
        right.setTypeface(LedgerStyle.MEDIUM);
        right.setGravity(Gravity.END);
        return style.fittingRow(left, right);
    }

    private LinearLayout memberBarRow(String label, String valueText, float ratio, int color, boolean subtle) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, style.dp(5), 0, 0);
        TextView lbl = style.text(label, 12, style.muted);
        lbl.setMinWidth(style.dp(34));
        row.addView(lbl);
        LedgerCharts.RatioBar bar = new LedgerCharts.RatioBar(activity, style, color, ratio);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, style.dp(5), 1);
        barLp.setMargins(style.dp(6), 0, style.dp(8), 0);
        row.addView(bar, barLp);
        TextView val = style.text(valueText, 12, subtle ? style.muted : style.title);
        val.setFontFeatureSettings("tnum");
        val.setTypeface(subtle ? Typeface.DEFAULT : LedgerStyle.MEDIUM);
        val.setGravity(Gravity.END);
        val.setMinWidth(style.dp(62));
        row.addView(val);
        return row;
    }

    private int categoryDotColor(String label) {
        if (ExpenseCategory.TRANSPORT.label.equals(label)) return activity.getColor(R.color.ledger_cat_transport);
        if (ExpenseCategory.LODGING.label.equals(label)) return activity.getColor(R.color.ledger_cat_lodging);
        if (ExpenseCategory.MEALS.label.equals(label)) return activity.getColor(R.color.ledger_cat_meals);
        return activity.getColor(R.color.ledger_cat_other);
    }

    private String singleCurrencyForSection(List<LedgerReport.Entry> rows) {
        TreeSet<String> currencies = new TreeSet<>();
        for (LedgerReport.Entry entry : rows) {
            if (entry.amountColumns.isEmpty()) continue;
            for (LedgerReport.AmountColumn col : convertColumns(entry.amountColumns)) {
                currencies.addAll(col.values.keySet());
            }
        }
        return currencies.size() == 1 ? currencies.first() : null;
    }

    private String singleCurrencyRaw(List<LedgerReport.Entry> rows) {
        TreeSet<String> currencies = new TreeSet<>();
        for (LedgerReport.Entry entry : rows) {
            if (entry.amountColumns.isEmpty()) continue;
            for (LedgerReport.AmountColumn col : entry.amountColumns) {
                currencies.addAll(col.values.keySet());
            }
        }
        return currencies.size() == 1 ? currencies.first() : null;
    }

    private List<LedgerReport.Entry> filterSectionRows(LedgerReport.Section section) {
        List<LedgerReport.Entry> rows = new ArrayList<>();
        for (LedgerReport.Entry entry : section.entries) {
            if ("统计口径".equals(entry.label) || "汇总范围".equals(entry.label) || "0 笔".equals(entry.value))
                continue;
            rows.add(entry);
        }
        return rows;
    }

    private static String formatMinor(BigInteger minor, String code) {
        int scale = Money.scale(code);
        DecimalFormat format = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.US));
        format.setMinimumFractionDigits(scale);
        format.setMaximumFractionDigits(scale);
        return format.format(new BigDecimal(minor, scale));
    }

    private void addSettlementActions(LinearLayout body, TripStatistics statistics, Executor executor) {
        boolean convertedMode = showConverted && conversion != null;
        List<LedgerSettlement.Debt> debts = convertedMode
                ? statistics.report.settlement.convert(conversion.target, convertedQuotes)
                : statistics.report.settlement.byCurrency();
        String shareCurrency = convertedMode ? conversion.target : "";
        Map<String, String> shareQuotes = convertedMode ? convertedQuotes : Collections.emptyMap();
        Button share = style.button("一键分享结算", LedgerStyle.Action.PRIMARY, null);
        body.addView(share, new LinearLayout.LayoutParams(FULL, WRAP));
        share.setOnClickListener(view -> SettlementShare.send(activity, executor, share, statistics.trip.name, shareCurrency,
                debts, shareQuotes, statistics.settlementShareScope()));
    }

    private void addSection(LinearLayout body, LedgerReport.Section section) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        LinearLayout card = style.sectionCard(body, section.title, null);
        for (int i = 0; i < rows.size(); i++) {
            LedgerReport.Entry entry = rows.get(i);
            if (i > 0 && (!entry.amountNote.isEmpty() || entry.amountColumns.size() > 1)) style.divider(card);
            if (entry.amountColumns.isEmpty()) stat(card, entry, LedgerStyle.BODY);
            else amountGroup(card, entry, false);
        }
    }

    private void amountGroup(LinearLayout card, LedgerReport.Entry entry, boolean member) {
        if (!member && entry.amountColumns.size() == 1 && entry.memberTotals.isEmpty()
                && entry.amountNote.isEmpty() && entry.amountColumns.get(0).label.isEmpty()) {
            LedgerReport.AmountColumn column = convertColumns(entry.amountColumns).get(0);
            LinearLayout values = column();
            for (String code : new TreeSet<>(column.values.keySet())) {
                TextView value = style.text(style.styledMoney(amount(column, code) + " " + code, .9f, .76f),
                        16, style.title);
                value.setTypeface(LedgerStyle.MEDIUM);
                value.setFontFeatureSettings("tnum");
                value.setGravity(Gravity.END);
                values.addView(value, new LinearLayout.LayoutParams(FULL, WRAP));
            }
            LinearLayout row = style.fittingRow(style.text(entry.label, LedgerStyle.BODY, style.ink), values);
            row.setPadding(0, style.dp(8), 0, style.dp(8));
            card.addView(row, new LinearLayout.LayoutParams(FULL, WRAP));
            return;
        }
        boolean singleMember = entry.memberTotals.size() == 1;
        addAmountHeading(card, style, entry.label, singleMember ? "" : entry.amountNote, member);
        if (!singleMember) addAmountTable(card, style, convertColumns(entry.amountColumns), LedgerStyle.LABEL, member);
        for (LedgerReport.Entry subtotal : entry.memberTotals) amountGroup(card, subtotal, true);
    }

    private List<LedgerReport.AmountColumn> convertColumns(List<LedgerReport.AmountColumn> columns) {
        if (!showConverted || conversion == null) return columns;
        List<LedgerReport.AmountColumn> converted = new ArrayList<>(columns.size());
        for (LedgerReport.AmountColumn column : columns) {
            converted.add(new LedgerReport.AmountColumn(column.label, conversion.convertColumn(column.values)));
        }
        return converted;
    }

    static void addAmountHeading(LinearLayout card, LedgerStyle style, String label, String detail, boolean member) {
        TextView title = style.heading(label, member ? MEMBER_TITLE_SIZE : LedgerStyle.LABEL);
        title.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        View heading = detail.isEmpty() ? title
                : style.fittingRow(title, style.text(detail, LedgerStyle.CAPTION, style.muted));
        int inset = member ? style.dp(LedgerStyle.CONTROL_GAP) : 0;
        heading.setPaddingRelative(inset, style.dp(member ? 12 : LedgerStyle.CONTROL_GAP), 0, style.dp(LedgerStyle.ITEM_GAP));
        card.addView(heading, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    static void addAmountTable(LinearLayout card, LedgerStyle style, List<LedgerReport.AmountColumn> columns,
                               int valueSize, boolean member) {
        AmountTable amounts = new AmountTable(card.getContext(), style, columns, valueSize);
        int inset = member ? style.dp(LedgerStyle.CONTROL_GAP) : 0;
        amounts.setPaddingRelative(inset, 0, 0, 0);
        card.addView(amounts, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private static final class AmountTable extends LinearLayout {
        private final LedgerStyle style;
        private final List<LedgerReport.AmountColumn> columns;
        private final SortedSet<String> currencies = new TreeSet<>();
        private final int valueSize, tableWidth;
        private final HorizontalScrollView table;
        private Boolean stacked;

        AmountTable(Context context, LedgerStyle style, List<LedgerReport.AmountColumn> columns, int valueSize) {
            super(context);
            setOrientation(VERTICAL);
            this.style = style;
            this.columns = columns;
            this.valueSize = valueSize;
            for (LedgerReport.AmountColumn column : columns) currencies.addAll(column.values.keySet());
            TableLayout grid = grid();
            int natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            grid.measure(natural, natural);
            tableWidth = grid.getMeasuredWidth();
            table = overflow(grid);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
            boolean useStack = columns.size() > 1 && MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
                    && tableWidth > width;
            if (stacked == null || stacked != useStack) {
                stacked = useStack;
                removeAllViews();
                addView(useStack ? stacked() : table, new LinearLayout.LayoutParams(FULL, WRAP));
            }
            super.onMeasure(widthSpec, heightSpec);
        }

        private TableLayout grid() {
            TableLayout grid = new TableLayout(getContext());
            for (int i = 1; i <= columns.size(); i++) grid.setColumnStretchable(i, true);
            List<TableRow> rows = new ArrayList<>();
            if (columns.size() > 1) {
                List<String> headers = new ArrayList<>();
                headers.add("币种");
                for (LedgerReport.AmountColumn column : columns) headers.add(column.label);
                rows.add(amountRow(getContext(), style, headers, true, valueSize));
            }
            for (String code : currencies) {
                List<String> values = new ArrayList<>();
                values.add(code);
                for (LedgerReport.AmountColumn column : columns) values.add(amount(column, code));
                TableRow row = amountRow(getContext(), style, values, false, valueSize);
                describe(row, description(code));
                rows.add(row);
            }
            int metricWidth = 0;
            int natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            for (TableRow row : rows) {
                for (int i = 1; i < row.getChildCount(); i++) {
                    View cell = row.getChildAt(i);
                    cell.measure(natural, natural);
                    metricWidth = Math.max(metricWidth, cell.getMeasuredWidth());
                }
            }
            TextView currency = style.text("WWW", LedgerStyle.LABEL, style.muted);
            int currencyWidth = LedgerStyle.textWidth(currency);
            for (TableRow row : rows) {
                ((TextView) row.getChildAt(0)).setMinWidth(currencyWidth);
                for (int i = 1; i < row.getChildCount(); i++) ((TextView) row.getChildAt(i)).setMinWidth(metricWidth);
                grid.addView(row);
            }
            return grid;
        }

        private LinearLayout stacked() {
            LinearLayout stack = column(getContext());
            for (String code : currencies) {
                LinearLayout group = column(getContext());
                TextView currency = style.heading(code, LedgerStyle.LABEL);
                currency.setTextColor(style.muted);
                currency.setPadding(0, style.dp(LedgerStyle.ITEM_GAP), 0, style.dp(LedgerStyle.ITEM_GAP));
                group.addView(currency);
                TableLayout metrics = new TableLayout(getContext());
                metrics.setColumnStretchable(1, true);
                for (LedgerReport.AmountColumn column : columns) {
                    List<String> values = new ArrayList<>();
                    values.add(column.label);
                    values.add(amount(column, code));
                    metrics.addView(amountRow(getContext(), style, values, false, valueSize));
                }
                group.addView(overflow(metrics), new LinearLayout.LayoutParams(FULL, WRAP));
                describe(group, description(code));
                stack.addView(group, new LinearLayout.LayoutParams(FULL, WRAP));
            }
            return stack;
        }

        private String description(String code) {
            StringBuilder text = new StringBuilder(code);
            for (LedgerReport.AmountColumn column : columns)
                text.append("，").append(column.label.isEmpty() ? "金额" : column.label)
                        .append(' ').append(amount(column, code));
            return text.toString();
        }
    }

    private static TableRow amountRow(Context context, LedgerStyle style, List<String> values, boolean header, int valueSize) {
        TableRow row = new TableRow(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int gap = style.dp(LedgerStyle.ITEM_GAP);
        row.setPadding(0, gap, 0, gap);
        for (int i = 0; i < values.size(); i++) {
            boolean numeric = !header && i > 0;
            TextView cell = style.text(values.get(i), header ? LedgerStyle.CAPTION : numeric ? valueSize : LedgerStyle.LABEL,
                    numeric ? style.title : style.muted);
            cell.setSingleLine(true);
            cell.setIncludeFontPadding(false);
            cell.setGravity(i == 0 ? Gravity.START : Gravity.END);
            if (numeric) {
                cell.setTypeface(LedgerStyle.MEDIUM);
                cell.setFontFeatureSettings("tnum");
                cell.setText(style.styledDecimal(values.get(i), 0.84f));
            }
            TableRow.LayoutParams size = new TableRow.LayoutParams(WRAP, WRAP);
            if (i > 0) size.setMarginStart(style.dp(LedgerStyle.CONTROL_GAP));
            row.addView(cell, size);
        }
        return row;
    }

    private static HorizontalScrollView overflow(TableLayout table) {
        HorizontalScrollView scroll = new HorizontalScrollView(table.getContext());
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(table, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        return scroll;
    }

    private static String amount(LedgerReport.AmountColumn column, String code) {
        return formatMinor(column.values.getOrDefault(code, BigInteger.ZERO), code);
    }

    private static void describe(ViewGroup group, String text) {
        group.setContentDescription(text);
        group.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (Build.VERSION.SDK_INT >= 28) group.setScreenReaderFocusable(true);
        for (int i = 0; i < group.getChildCount(); i++)
            group.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    private static LedgerReport.Section section(LedgerReport report, String title) {
        for (LedgerReport.Section section : report.sections) if (title.equals(section.title)) return section;
        return null;
    }

    private LinearLayout summaryCard(LinearLayout body) {
        LinearLayout card = column();
        int inset = style.dp(LedgerStyle.PAGE_INSET);
        style.panel(card, LedgerStyle.CARD_RADIUS);
        card.setPadding(inset, inset, inset, inset);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(FULL, WRAP);
        size.bottomMargin = style.dp(LedgerStyle.SECTION_GAP);
        body.addView(card, size);
        return card;
    }

    private void caption(LinearLayout section, String text, int color) {
        TextView label = style.text(text, LedgerStyle.CAPTION, color);
        label.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        label.setPadding(0, style.dp(LedgerStyle.ITEM_GAP), 0, 0);
        section.addView(label);
    }

    private void stat(LinearLayout card, LedgerReport.Entry entry, int valueSize) {
        TextView value = style.text(entry.value, valueSize, style.title);
        value.setGravity(entry.label.isEmpty() ? Gravity.START : Gravity.END);
        value.setTypeface(LedgerStyle.MEDIUM);
        View row = entry.label.isEmpty() ? value
                : style.fittingRow(style.text(entry.label, LedgerStyle.LABEL, style.muted), value);
        int gap = style.dp(LedgerStyle.ITEM_GAP);
        row.setPadding(0, gap, 0, gap);
        card.addView(row, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private LinearLayout column() {
        return column(activity);
    }

    private static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }
}
