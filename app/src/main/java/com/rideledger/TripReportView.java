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
import java.util.ArrayList;
import java.util.Collections;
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
    private static final String TITLE = "旅行报告";
    private static final int FULL = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MEMBER_TITLE_SIZE = 16;

    private final Activity activity;
    private final LedgerStyle style;
    private Map<String, String> convertedQuotes = Collections.emptyMap();
    private CurrencyConversion conversion;
    private CurrencyConversion spendingConversion;
    private String baseCurrency;
    private String rateHint;
    private boolean showMemberOriginal;
    private boolean showFundsOriginal = true;
    private String ratioCurrency = "";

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
                statistics.rates, allCurrencies);
        baseCurrency = initial.baseCurrency;
        conversion = completeConversion(initial.conversion, allCurrencies);
        // A missing quote for a cash-only currency must not disable the expense total.
        Set<String> spendingCurrencies = statistics.report.spentMinor.keySet();
        spendingConversion = LedgerCurrencyRates.resolve(statistics.rates, spendingCurrencies).conversion;
        convertedQuotes = initial.quotes;
        boolean missing = conversion == null && allCurrencies.stream().anyMatch(code -> !code.equals(baseCurrency));
        rateHint = missing ? " · 汇率未齐" : initial.usingReference ? " · 参考汇率" : "";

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
            baseCurrency = currency;
            CurrencyConversion updated = new CurrencyConversion(currency, quotes);
            conversion = completeConversion(updated, allCurrencies);
            spendingConversion = completeConversion(updated, spendingCurrencies);
            convertedQuotes = Collections.unmodifiableMap(new LinkedHashMap<>(quotes));
            rateHint = conversion == null ? " · 汇率未齐" : "";
            showMemberOriginal = false;
            rebuild[0].run();
        };
        Runnable convert = openSettlement == null ? null : () -> openSettlement.accept(onConverted);
        rebuild[0] = () -> {
            body.removeAllViews();
            buildReport(body, statistics, executor, convert, openExport);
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

    // Never drop an unquoted currency from totals or try to share partially converted balances.
    static CurrencyConversion completeConversion(CurrencyConversion rates, Set<String> required) {
        if (rates == null) return null;
        for (String code : required) if (rates.factor(code) == null) return null;
        return rates;
    }

    static Set<String> collectCurrencies(LedgerReport report) {
        Set<String> codes = new LinkedHashSet<>(report.settlement.currencies());
        for (LedgerReport.Section section : report.sections) {
            for (LedgerReport.Entry entry : section.entries) {
                for (LedgerReport.AmountColumn col : entry.amountColumns) {
                    codes.addAll(col.values.keySet());
                }
            }
        }
        return codes;
    }

    static int activeExclusions(LedgerReport report, LedgerTotals.MemberPolicy policy) {
        if (policy.excluded.isEmpty()) return 0;
        int count = 0;
        for (LedgerReview.Row row : report.records) {
            LedgerStore.Event event = row.event;
            if (policy.excluded.contains(event.id) && "expense".equals(event.kind) &&
                    "shared".equals(event.data.optString("mode")) &&
                    !policy.pausedAt(ExpenseTime.at(event)) &&
                    LedgerTotals.MemberPolicy.inRange(event, policy.mode, policy.effectiveAt, policy.firstId)) count++;
        }
        return count;
    }

    private void buildReport(LinearLayout body, TripStatistics statistics, Executor executor,
                             Runnable convert, Runnable openExport) {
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
            Button exportBtn = style.button("导出", LedgerStyle.Action.OUTLINE, openExport);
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
            caption(header, "同步状态未知", style.warning);
            return;
        }
        if (report.records.isEmpty()) {
            TextView state = style.text(statistics.pending ? "账目待同步" : solo ? "暂无账目" : "暂无已同步账目",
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
        metaGrid.addView(metaCell("成员", report.memberCount + " 人"), new LinearLayout.LayoutParams(0, WRAP, 1));
        metaGrid.addView(metaCell("记录", report.records.size() + " 笔"), new LinearLayout.LayoutParams(0, WRAP, 1));
        metaGrid.addView(metaCell("币种", report.currencyCount + " 种"), new LinearLayout.LayoutParams(0, WRAP, 1));
        header.addView(metaGrid, new LinearLayout.LayoutParams(FULL, WRAP));

        if (statistics.pending) caption(header, "含待同步账目", style.warning);
        if (!report.memberPolicies.isEmpty()) {
            for (LedgerTotals.MemberPolicy policy : report.memberPolicies.values()) {
                String who = statistics.trip.nameOf(policy.target);
                int excluded = activeExclusions(report, policy);
                String policyText;
                if ("all_history".equals(policy.mode)) {
                    policyText = excluded == 0 ? "" : who + " 已排除 " + excluded + " 笔共同支出";
                } else {
                    String zone = "";
                    for (LedgerReview.Row row : report.records) {
                        if (row.id.equals(policy.firstId) && ExpenseTime.at(row.event) == policy.effectiveAt) {
                            zone = ExpenseTime.zone(row.event.data);
                            break;
                        }
                    }
                    policyText = who + " 自 " + ExpenseTime.format(policy.effectiveAt, zone) + " 起参与分摊";
                    if (excluded > 0) policyText += "，另排除 " + excluded + " 笔";
                }
                if (!policyText.isEmpty()) caption(header, policyText, style.muted);
                if (policy.pauseCount() > 0) caption(header, who + " " + policy.pauseSummary(), style.muted);
            }
        }

        LinearLayout totalsCard = summaryCard(body);
        LedgerReport.Section totals = section(report, "支出总计");
        if (totals == null || totals.entries.size() <= 1) {
            caption(totalsCard, "暂无支出", style.muted);
        } else {
            addTotals(totalsCard, totals, report);
            addSpendingRatios(body, report);
        }
        Button share = report.settlement.isComplete()
                ? style.button("分享结算", LedgerStyle.Action.PRIMARY, null) : null;
        Runnable refreshShare = () -> {
            if (share != null) bindSettlementAction(share, statistics, executor);
        };
        addMemberSection(body, totalsCard, report, convert, refreshShare);
        addFundsSection(body, section(report, "资金往来"));
        addSection(body, section(report, "账本提醒"));
        if (share != null) {
            refreshShare.run();
            body.addView(share, new LinearLayout.LayoutParams(FULL, WRAP));
        }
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

    private void addTotals(LinearLayout summary, LedgerReport.Section totals, LedgerReport report) {
        String count = "";
        for (LedgerReport.Entry entry : totals.entries)
            if ("支出笔数".equals(entry.label)) count = entry.value + "支出";
        TextView tally = style.text(count, LedgerStyle.CAPTION, style.muted);
        tally.setTypeface(LedgerStyle.MEDIUM);
        LinearLayout title = style.fittingRow(style.sectionHeading(totals.title), tally);
        title.setPadding(0, 0, 0, style.dp(4));
        summary.addView(title, new LinearLayout.LayoutParams(FULL, WRAP));

        style.spendingSummary(summary, report.spentMinor, baseCurrency, spendingConversion);
    }

    private void addSpendingRatios(LinearLayout body, LedgerReport report) {
        List<String> currencies = new ArrayList<>(report.spentMinor.keySet());
        if (currencies.isEmpty()) return;
        if (currencies.size() == 1) {
            body.addView(ratioPage(report, currencies.get(0)), new LinearLayout.LayoutParams(FULL, WRAP));
            return;
        }
        CurrencyPager pager = new CurrencyPager(activity, style, currencies, ratioCurrency,
                currency -> ratioPage(report, currency), currency -> ratioCurrency = currency);
        pager.setContentDescription("支出统计币种");
        body.addView(pager, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private View ratioPage(LedgerReport report, String currency) {
        LinearLayout ratios = column();
        ratios.setContentDescription(currency + " 支出占比");
        addRatioSection(ratios, section(report, "消费分类"), currency, true);
        addRatioSection(ratios, section(report, "支出类型"), currency, false);
        return ratios;
    }

    // Ratios compare original minor units in exactly one currency, never rounded equivalents.
    static Map<String, BigInteger> ratioAmounts(LedgerReport.Section section, String currency) {
        Map<String, BigInteger> amounts = new LinkedHashMap<>();
        if (section != null) for (LedgerReport.Entry entry : section.entries) {
            if (entry.amountColumns.size() != 1) continue;
            BigInteger value = entry.amountColumns.get(0).values.get(currency);
            if (value != null && value.signum() > 0) amounts.put(entry.label, value);
        }
        return amounts;
    }

    private void addRatioSection(LinearLayout body, LedgerReport.Section section,
                                 String currency, boolean categoryColors) {
        Map<String, BigInteger> amounts = ratioAmounts(section, currency);
        if (amounts.isEmpty()) return;
        BigInteger total = BigInteger.ZERO;
        for (BigInteger amount : amounts.values()) total = total.add(amount);
        Map<String, String> percentages = LedgerPercentages.labels(amounts, total);
        TextView rightTotal = style.text("共 " + formatMinor(total, currency) + " " + currency, 12, style.muted);
        rightTotal.setFontFeatureSettings("tnum");
        LinearLayout card = style.sectionCard(body, section.title, rightTotal);
        int index = 0;
        for (Map.Entry<String, BigInteger> entry : amounts.entrySet()) {
            BigInteger val = entry.getValue();
            float ratio = (float) (val.doubleValue() / total.doubleValue());
            int color = categoryColors ? categoryDotColor(entry.getKey()) : LedgerCharts.neutralTone(style, index++);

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
            left.addView(style.text(entry.getKey(), LedgerStyle.LABEL, style.ink));
            TextView right = style.text(formatMinor(val, currency) + "  (" + percentages.get(entry.getKey()) + ")",
                    LedgerStyle.LABEL, style.title);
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

    /** The chart compares expenses only. Net labels also include repayments and the settlement's rounding. */
    static final class MemberAmounts {
        final LedgerReport.Entry entry;
        final Map<String, BigInteger> paid, share;
        final Map<String, BigInteger> net = new TreeMap<>();
        final Set<String> currencies = new TreeSet<>();

        MemberAmounts(LedgerReport.Entry entry, CurrencyConversion rates, Map<String, BigInteger[]> balances) {
            this.entry = entry;
            Map<String, BigInteger> payments = entry.amountColumns.get(0).values;
            Map<String, BigInteger> shares = entry.amountColumns.get(1).values;
            paid = rates == null ? payments : rates.convertColumn(payments);
            share = rates == null ? shares : rates.convertColumn(shares);
            currencies.addAll(paid.keySet());
            currencies.addAll(share.keySet());
            balances.forEach((code, amounts) -> {
                BigInteger amount = amounts[entry.memberIndex];
                if (amount.signum() != 0 || rates != null) {
                    net.put(code, amount);
                    currencies.add(code);
                }
            });
        }
    }

    static List<MemberAmounts> memberAmounts(LedgerReport report, CurrencyConversion rates) {
        LedgerReport.Section section = section(report, "成员付款与承担");
        if (section == null) return Collections.emptyList();
        Map<String, BigInteger[]> balances = report.settlement.isComplete()
                ? report.settlement.memberBalances(rates) : Collections.emptyMap();
        List<MemberAmounts> rows = new ArrayList<>();
        for (LedgerReport.Entry entry : section.entries) {
            if (entry.memberIndex < 0 || entry.amountColumns.size() < 2) continue;
            rows.add(new MemberAmounts(entry, rates, balances));
        }
        return rows;
    }

    private void addMemberSection(LinearLayout body, LinearLayout totalsCard, LedgerReport report,
                                  Runnable convert, Runnable refreshShare) {
        CurrencyConversion rates = showMemberOriginal ? null : conversion;
        List<MemberAmounts> rows = memberAmounts(report, rates);
        if (rows.isEmpty()) {
            if (!collectCurrencies(report).isEmpty()) addRateSettingsRow(totalsCard, convert);
            return;
        }

        LinearLayout amounts = column();
        View mode = currencyModeControls(showMemberOriginal, original -> {
            showMemberOriginal = original;
            amounts.removeAllViews();
            populateMemberRows(amounts, report, memberAmounts(report, original ? null : conversion));
            refreshShare.run();
        });
        LinearLayout card = style.sectionCard(body, "成员结算", mode);
        if (report.projected) caption(card, "含预付，按消费时的成员预计分摊", style.muted);
        populateMemberRows(amounts, report, rows);
        card.addView(amounts, new LinearLayout.LayoutParams(FULL, WRAP));
        addRateSettingsRow(card, convert);
    }

    private void populateMemberRows(LinearLayout card, LedgerReport report, List<MemberAmounts> rows) {
        Map<String, BigInteger> maxima = new TreeMap<>();
        for (MemberAmounts row : rows) {
            for (String code : row.currencies) {
                BigInteger value = row.paid.getOrDefault(code, BigInteger.ZERO)
                        .max(row.share.getOrDefault(code, BigInteger.ZERO));
                maxima.merge(code, value.max(BigInteger.ONE), BigInteger::max);
            }
        }

        boolean single = maxima.size() == 1;
        for (int i = 0; i < rows.size(); i++) {
            MemberAmounts row = rows.get(i);
            if (i > 0) style.divider(card);
            int color = LedgerCharts.memberColor(activity, row.entry.memberIndex);
            LinearLayout block = column();
            block.setPadding(0, style.dp(8), 0, style.dp(8));
            TextView memberName = style.heading(row.entry.label, MEMBER_TITLE_SIZE);
            if (!single) block.addView(memberName, new LinearLayout.LayoutParams(FULL, WRAP));

            List<String> ordered = new ArrayList<>(row.currencies);
            if (ordered.remove(baseCurrency)) ordered.add(0, baseCurrency);
            for (String code : ordered) {
                TextView left = single ? memberName : style.text(code, 12, style.muted);
                if (!single) left.setTypeface(LedgerStyle.MEDIUM);
                BigInteger balance = report.settlement.isComplete() ? row.net.getOrDefault(code, BigInteger.ZERO) : null;
                LinearLayout heading = style.fittingRow(left, balanceLabel(balance, code, single));
                if (!single) heading.setPadding(0, style.dp(8), 0, 0);
                block.addView(heading, new LinearLayout.LayoutParams(FULL, WRAP));

                // A repayment can be made by a non-spender or in a currency not used for expenses.
                if (!row.paid.containsKey(code) && !row.share.containsKey(code)) continue;
                BigInteger paid = row.paid.getOrDefault(code, BigInteger.ZERO);
                BigInteger share = row.share.getOrDefault(code, BigInteger.ZERO);
                double max = maxima.get(code).doubleValue();
                block.addView(memberBarRow("实付", formatMinor(paid, code),
                        (float) (paid.doubleValue() / max), color, false), new LinearLayout.LayoutParams(FULL, WRAP));
                block.addView(memberBarRow("承担", formatMinor(share, code),
                        (float) (share.doubleValue() / max), color, true), new LinearLayout.LayoutParams(FULL, WRAP));
            }
            card.addView(block, new LinearLayout.LayoutParams(FULL, WRAP));
        }
    }

    private TextView balanceLabel(BigInteger balance, String code, boolean single) {
        int sign = balance == null ? 0 : balance.signum();
        String label;
        if (balance == null) label = "结算受限";
        else if (sign == 0) label = single ? "已结清 " + code : "已结清";
        else label = (sign > 0 ? "应收 +" : "应付 ") + formatMinor(balance, code) + " " + code;
        TextView view = style.text(label, 12, sign == 0 ? style.muted : style.ink);
        view.setFontFeatureSettings("tnum");
        view.setTypeface(LedgerStyle.MEDIUM);
        view.setGravity(Gravity.END);
        return view;
    }

    private void addRateSettingsRow(LinearLayout card, Runnable convert) {
        if (convert == null) return;
        style.divider(card);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(style.dp(44));
        row.setPadding(0, style.dp(4), 0, style.dp(2));
        TextView left = style.text("结算币种 " + baseCurrency + rateHint, LedgerStyle.CAPTION, style.muted);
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

    // Keep the header attached during a mode change so the thumb can finish its glide.
    private SelectionTrack currencyModeControls(boolean original, Consumer<Boolean> onChanged) {
        if (conversion == null) return null;
        SelectionTrack track = style.choiceTrack();
        String[] labels = {"折算", "原币"};
        TextView[] tabs = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            TextView tab = style.text(labels[i], LedgerStyle.CAPTION, style.muted);
            tabs[i] = tab;
            tab.setGravity(Gravity.CENTER);
            tab.setSingleLine();
            tab.setIncludeFontPadding(false);
            tab.setTypeface(LedgerStyle.MEDIUM);
            tab.setMinHeight(style.dp(44));
            tab.setMinWidth(style.dp(44));
            tab.setPadding(style.dp(7), style.dp(4), style.dp(7), style.dp(4));
            tab.setFocusable(true);
            tab.setOnClickListener(v -> {
                track.select(index);
                if (tab.isSelected()) return;
                LedgerStyle.hapticTick(v);
                selectCurrencyMode(tabs, index);
                onChanged.accept(index == 1);
            });
            track.addView(tab, new LinearLayout.LayoutParams(WRAP, WRAP));
        }
        track.setOnDragPreview(index -> tintCurrencyMode(tabs, index),
                () -> tintCurrencyMode(tabs, tabs[1].isSelected() ? 1 : 0));
        int selected = original ? 1 : 0;
        selectCurrencyMode(tabs, selected);
        track.select(selected);
        return track;
    }

    private void selectCurrencyMode(TextView[] tabs, int selected) {
        for (int i = 0; i < tabs.length; i++) tabs[i].setSelected(i == selected);
        tintCurrencyMode(tabs, selected);
    }

    private void tintCurrencyMode(TextView[] tabs, int selected) {
        for (int i = 0; i < tabs.length; i++)
            tabs[i].setTextColor(i == selected ? style.primary : style.muted);
    }

    private void addFundsSection(LinearLayout body, LedgerReport.Section section) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        String originalUnit = singleCurrencyRaw(rows);
        LinearLayout amounts = column();
        View mode = baseCurrency.equals(originalUnit) ? null : currencyModeControls(showFundsOriginal, original -> {
            showFundsOriginal = original;
            amounts.removeAllViews();
            populateFundsRows(amounts, rows, originalUnit);
        });
        LinearLayout card = style.sectionCard(body, section.title, mode);
        populateFundsRows(amounts, rows, originalUnit);
        card.addView(amounts, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private void populateFundsRows(LinearLayout card, List<LedgerReport.Entry> rows, String originalUnit) {
        String unit = !showFundsOriginal && conversion != null ? conversion.target : originalUnit;
        if (unit == null) {
            populateEntries(card, rows);
            return;
        }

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
                for (LedgerReport.Entry member : entry.memberTotals) {
                    if (member.amountColumns.size() < 2) continue;
                    List<LedgerReport.AmountColumn> mCols = convertColumns(member.amountColumns);
                    BigInteger mOut = mCols.get(0).values.getOrDefault(unit, BigInteger.ZERO);
                    BigInteger mIn = mCols.get(1).values.getOrDefault(unit, BigInteger.ZERO);
                    int mColor = LedgerCharts.memberColor(activity, member.memberIndex);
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
                            (float) (mIn.doubleValue() / maxD), mColor, true), new LinearLayout.LayoutParams(FULL, WRAP));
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
                if (!entry.memberTotals.isEmpty()) {
                    Map<LedgerReport.Entry, BigInteger> memberValues = new LinkedHashMap<>();
                    for (LedgerReport.Entry member : entry.memberTotals) {
                        if (member.amountColumns.isEmpty()) continue;
                        List<LedgerReport.AmountColumn> mCols = convertColumns(member.amountColumns);
                        memberValues.put(member, mCols.get(0).values.getOrDefault(unit, BigInteger.ZERO));
                    }
                    Map<LedgerReport.Entry, String> percentages = LedgerPercentages.labels(memberValues, total);
                    for (Map.Entry<LedgerReport.Entry, BigInteger> item : memberValues.entrySet()) {
                        LedgerReport.Entry member = item.getKey();
                        BigInteger mVal = item.getValue();
                        int mColor = LedgerCharts.memberColor(activity, member.memberIndex);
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
                        String amount = formatMinor(mVal, unit);
                        if (!percentages.isEmpty()) amount += "  (" + percentages.get(member) + ")";
                        TextView right = style.text(amount, 12, style.title);
                        right.setFontFeatureSettings("tnum");
                        right.setTypeface(LedgerStyle.MEDIUM);
                        right.setGravity(Gravity.END);
                        mBlock.addView(style.fittingRow(left, right), new LinearLayout.LayoutParams(FULL, WRAP));
                        if (!percentages.isEmpty()) {
                            float ratio = (float) (mVal.doubleValue() / total.doubleValue());
                            LedgerCharts.RatioBar bar = new LedgerCharts.RatioBar(activity, style, mColor, ratio);
                            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(FULL, style.dp(4));
                            barLp.topMargin = style.dp(5);
                            mBlock.addView(bar, barLp);
                        }
                        group.addView(mBlock, new LinearLayout.LayoutParams(FULL, WRAP));
                    }
                }
                card.addView(group, new LinearLayout.LayoutParams(FULL, WRAP));
            } else {
                stat(card, entry, LedgerStyle.BODY);
            }
        }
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
        // Keep the member's hue and contrast on both bars, with a finer secondary stroke.
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, style.dp(subtle ? 3 : 5), 1);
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
        for (ExpenseCategory category : ExpenseCategory.SHORTCUTS) {
            if (category.label.equals(label)) return LedgerCharts.categoryColor(activity, category);
        }
        return LedgerCharts.categoryColor(activity, ExpenseCategory.OTHER);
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

    private void bindSettlementAction(Button share, TripStatistics statistics, Executor executor) {
        boolean convertedMode = !showMemberOriginal && conversion != null;
        List<LedgerSettlement.Debt> debts = convertedMode
                ? statistics.report.settlement.convert(conversion.target, convertedQuotes)
                : statistics.report.settlement.byCurrency();
        String shareCurrency = convertedMode ? conversion.target : "";
        Map<String, String> shareQuotes = convertedMode ? convertedQuotes : Collections.emptyMap();
        share.setContentDescription(convertedMode ? "分享结算 · 折算 " + shareCurrency : "分享结算 · 原币");
        share.setOnClickListener(view -> SettlementShare.send(activity, executor, share, statistics.trip.name, shareCurrency,
                debts, shareQuotes, statistics.settlementShareScope()));
    }

    private void addSection(LinearLayout body, LedgerReport.Section section) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        populateEntries(style.sectionCard(body, section.title, null), rows);
    }

    private void populateEntries(LinearLayout card, List<LedgerReport.Entry> rows) {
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
            LedgerReport.AmountColumn column = entry.amountColumns.get(0);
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
        if (!singleMember) addAmountTable(card, style, entry.amountColumns, LedgerStyle.LABEL, member);
        for (LedgerReport.Entry subtotal : entry.memberTotals) amountGroup(card, subtotal, true);
    }

    private List<LedgerReport.AmountColumn> convertColumns(List<LedgerReport.AmountColumn> columns) {
        if (showFundsOriginal || conversion == null) return columns;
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
