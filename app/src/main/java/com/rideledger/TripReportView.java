package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    private CurrencyPager ratioPager;
    private Comparator<String> currencyOrder;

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
        currencyOrder = LedgerCharts.currencyOrder(statistics.report.records);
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
        root.getBackground().setAlpha(229);
        if (Build.VERSION.SDK_INT >= 28) root.setAccessibilityPaneTitle(TITLE);
        LinearLayout toolbar = style.topBar(TITLE, dialog::dismiss);
        TextView tripLabel = style.text(statistics.trip.name, LedgerStyle.CAPTION, style.muted);
        tripLabel.setSingleLine(true);
        tripLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tripLabel.setVisibility(View.INVISIBLE);
        toolbar.addView(tripLabel);
        int inset = style.contentInset(style.windowWidth(), LedgerStyle.PAGE_INSET, LedgerStyle.PAGE_MAX_WIDTH);
        tripLabel.setMaxWidth((style.windowWidth() - 2 * inset) / 2);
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
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) ->
                tripLabel.setVisibility(y > style.dp(60) ? View.VISIBLE : View.INVISIBLE));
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
        TextView name = style.heading(statistics.trip.name, LedgerStyle.TRIP_TITLE);
        name.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        name.setIncludeFontPadding(false);
        nameCol.addView(name, new LinearLayout.LayoutParams(FULL, WRAP));
        LedgerReport report = statistics.report;
        if (!report.records.isEmpty()) {
            TextView periodView = style.text(compactPeriod(report.period), LedgerStyle.CAPTION, style.muted);
            periodView.setFontFeatureSettings("tnum");
            periodView.setPadding(0, style.dp(3), 0, 0);
            nameCol.addView(periodView);
        }
        headRow.addView(nameCol, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (!report.records.isEmpty() && (openExport != null || statistics.pending)) {
            LinearLayout actions = column();
            actions.setGravity(Gravity.END);
            if (openExport != null) {
                Button exportBtn = style.button("导出", LedgerStyle.Action.OUTLINE, openExport);
                exportBtn.setTextSize(LedgerStyle.LABEL);
                exportBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_ledger_share, 0, 0, 0);
                exportBtn.setCompoundDrawablePadding(style.dp(6));
                style.floatingAction(exportBtn);
                actions.addView(exportBtn, new LinearLayout.LayoutParams(WRAP, WRAP));
            }
            if (statistics.pending) {
                TextView pending = style.text("含待同步账目", 11, style.muted);
                Drawable dot = style.rounded(style.pendingDot, Color.TRANSPARENT, 4);
                dot.setBounds(0, 0, style.dp(6), style.dp(6));
                pending.setCompoundDrawablesRelative(dot, null, null, null);
                pending.setCompoundDrawablePadding(style.dp(6));
                pending.setPadding(0, style.dp(4), 0, 0);
                actions.addView(pending, new LinearLayout.LayoutParams(WRAP, WRAP));
            }
            LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(WRAP, WRAP);
            expLp.setMarginStart(style.dp(LedgerStyle.CONTROL_GAP));
            headRow.addView(actions, expLp);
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
        LinearLayout metaGrid = new LinearLayout(activity);
        metaGrid.setOrientation(LinearLayout.HORIZONTAL);
        metaGrid.setPadding(0, style.dp(17), 0, style.dp(10));
        metaGrid.addView(metaCell("成员", report.memberCount + " 人"), new LinearLayout.LayoutParams(0, WRAP, 1));
        metaRule(metaGrid);
        metaGrid.addView(metaCell("记录", report.records.size() + " 笔"), new LinearLayout.LayoutParams(0, WRAP, 1));
        metaRule(metaGrid);
        metaGrid.addView(metaCell("币种", report.currencyCount + " 种"), new LinearLayout.LayoutParams(0, WRAP, 1));
        header.addView(metaGrid, new LinearLayout.LayoutParams(FULL, WRAP));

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

        LinearLayout totalsCard = column();
        totalsCard.setPadding(style.dp(4), style.dp(6), style.dp(4), style.dp(14));
        body.addView(totalsCard, new LinearLayout.LayoutParams(FULL, WRAP));
        LedgerReport.Section totals = section(report, "支出总计");
        if (totals == null || totals.entries.size() <= 1) {
            caption(totalsCard, "暂无支出", style.muted);
        } else {
            addTotals(totalsCard, totals);
            addSpendingRatios(totalsCard, body, report);
        }
        Button share = report.settlement.isComplete()
                ? style.button("分享结算", LedgerStyle.Action.PRIMARY, null) : null;
        LinearLayout result = column();
        Runnable refreshShare = () -> {
            if (share != null) bindSettlementAction(result, share, statistics, executor);
        };
        addMemberSection(body, totalsCard, report, convert, refreshShare);
        if (share != null) body.addView(result, new LinearLayout.LayoutParams(FULL, WRAP));
        addFundsSection(body, statistics);
        addSection(body, section(report, "账本提醒"));
        if (share != null) {
            addShareIcon(share);
            refreshShare.run();
            body.addView(share, new LinearLayout.LayoutParams(FULL, WRAP));
        }
    }

    private static String compactPeriod(String period) {
        String[] dates = period.replace('-', '/').split(" 至 ", 2);
        if (dates.length < 2) return dates[0];
        boolean oneYear = dates[0].regionMatches(0, dates[1], 0, 5);
        return dates[0] + " – " + (oneYear ? dates[1].substring(5) : dates[1]);
    }

    private void metaRule(LinearLayout grid) {
        View rule = new View(activity);
        rule.setBackgroundColor(style.divider);
        grid.addView(rule, new LinearLayout.LayoutParams(style.hairline(), FULL));
    }

    private LinearLayout metaCell(String label, String value) {
        LinearLayout cell = column();
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView lbl = style.text(label, 11, style.muted);
        lbl.setIncludeFontPadding(false);
        lbl.setGravity(Gravity.CENTER);
        TextView val = style.text(value, LedgerStyle.LABEL, style.title);
        val.setIncludeFontPadding(false);
        val.setGravity(Gravity.CENTER);
        val.setTypeface(LedgerStyle.MEDIUM);
        val.setFontFeatureSettings("tnum");
        val.setPadding(0, style.dp(2), 0, 0);
        cell.addView(lbl);
        cell.addView(val);
        return cell;
    }

    private void addTotals(LinearLayout summary, LedgerReport.Section totals) {
        String count = "";
        for (LedgerReport.Entry entry : totals.entries)
            if ("支出笔数".equals(entry.label)) count = entry.value + "支出";
        TextView tally = style.text(count, LedgerStyle.CAPTION, style.muted);
        tally.setTypeface(LedgerStyle.MEDIUM);
        LinearLayout title = style.fittingRow(style.sectionHeading("总支出"), tally);
        title.setPadding(0, 0, 0, style.dp(4));
        summary.addView(title, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private void addSpendingRatios(LinearLayout summary, LinearLayout body, LedgerReport report) {
        Map<String, BigInteger> originals = new TreeMap<>(currencyOrder);
        originals.putAll(report.spentMinor);
        List<String> currencies = new ArrayList<>(originals.keySet());
        if (currencies.isEmpty()) return;
        if (!currencies.contains(ratioCurrency)) ratioCurrency = currencies.get(0);
        Consumer<String> showAmount = style.spendingSummary(summary, originals, baseCurrency,
                spendingConversion, ratioCurrency, style.windowWidth() >= style.dp(360) ? 34 : 28,
                code -> ratioPager.selectCode(code));
        LinearLayout card = summaryCard(body);
        CashCurrencyStrip strip = new CashCurrencyStrip(activity, style, currencies, code -> ratioPager.selectCode(code));
        if (currencies.size() > 1) {
            card.addView(strip.withOverflow(currencies), new LinearLayout.LayoutParams(FULL, WRAP));
            strip.reflectCode(ratioCurrency);
        }
        ratioPager = new CurrencyPager(activity, style, currencies, ratioCurrency,
                currency -> ratioPage(report, currency), code -> {
                    ratioCurrency = code;
                    strip.reflectCode(code);
                    showAmount.accept(code);
                });
        ratioPager.setContentDescription("支出统计币种");
        card.addView(ratioPager, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private View ratioPage(LedgerReport report, String currency) {
        LinearLayout ratios = column();
        ratios.setContentDescription(currency + " 支出占比");
        boolean multiple = report.spentMinor.size() > 1;
        addRatioSection(ratios, section(report, "消费分类"), currency, true, multiple);
        addRatioSection(ratios, section(report, "支出类型"), currency, false, multiple);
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
                                 String currency, boolean categoryColors, boolean multiple) {
        Map<String, BigInteger> amounts = ratioAmounts(section, currency);
        if (amounts.isEmpty()) return;
        BigInteger total = BigInteger.ZERO;
        for (BigInteger amount : amounts.values()) total = total.add(amount);
        Map<String, String> percentages = LedgerPercentages.labels(amounts, total);
        String denominator = formatMinor(total, currency) + " " + currency;
        TextView rightTotal = style.text(categoryColors ? denominator : currency, 12, style.muted);
        rightTotal.setContentDescription(section.title + "，共 " + denominator);
        rightTotal.setTypeface(LedgerStyle.MEDIUM);
        rightTotal.setGravity(Gravity.END);
        LinearLayout header = style.fittingRow(style.heading(section.title, 16), rightTotal);
        boolean first = categoryColors && body.getChildCount() == 0;
        header.setPadding(0, style.dp(first && !multiple ? 0 : 16), 0, style.dp(9));
        body.addView(header, new LinearLayout.LayoutParams(FULL, WRAP));

        List<Map.Entry<String, BigInteger>> parts = new ArrayList<>(amounts.entrySet());
        if (categoryColors) parts.sort((a, b) -> b.getValue().compareTo(a.getValue()));
        int count = parts.size();
        float[] shares = new float[count];
        int[] colors = new int[count];
        int nameWidth = style.dp(44), amountWidth = style.dp(72);
        TextView measure = style.text("", 14, style.title);
        measure.setTypeface(LedgerStyle.MEDIUM);
        for (int i = 0; i < count; i++) {
            Map.Entry<String, BigInteger> entry = parts.get(i);
            shares[i] = (float) (entry.getValue().doubleValue() / total.doubleValue());
            colors[i] = categoryColors ? categoryDotColor(entry.getKey()) : LedgerCharts.neutralTone(style, i);
            nameWidth = Math.max(nameWidth, LedgerStyle.textWidth(measure, entry.getKey()));
            amountWidth = Math.max(amountWidth, LedgerStyle.textWidth(measure, formatMinor(entry.getValue(), currency)));
        }
        if (!categoryColors) {
            LedgerCharts.CompositionBar bar = new LedgerCharts.CompositionBar(activity, style, shares, colors);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(FULL, style.dp(8));
            size.topMargin = style.dp(2);
            size.bottomMargin = style.dp(7);
            body.addView(bar, size);
        }
        for (int i = 0; i < count; i++) {
            Map.Entry<String, BigInteger> entry = parts.get(i);
            String amount = formatMinor(entry.getValue(), currency);
            LinearLayout line = new LinearLayout(activity);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setBaselineAligned(false);
            TextView name = dottedName(entry.getKey(), colors[i]);
            TextView percent = style.text(percentages.get(entry.getKey()), 12, style.muted);
            TextView value = style.text(categoryColors ? amount : style.styledMoney(amount + " " + currency, .96f, .78f),
                    14, style.title);
            value.setGravity(Gravity.END);
            value.setTypeface(categoryColors ? LedgerStyle.MEDIUM : Typeface.DEFAULT_BOLD);
            if (categoryColors) {
                name.setMinWidth(nameWidth + style.dp(14));
                value.setMinWidth(amountWidth);
            }
            int needed = Math.max(name.getMinWidth(), LedgerStyle.textWidth(name)) + LedgerStyle.textWidth(percent)
                    + Math.max(value.getMinWidth(), LedgerStyle.textWidth(value)) + style.dp(24);
            boolean stacked = needed + (categoryColors ? style.dp(32) : 0) > cardWidth();
            if (stacked) {
                LinearLayout copy = new LinearLayout(activity);
                copy.addView(name);
                percent.setPaddingRelative(style.dp(8), 0, 0, 0);
                copy.addView(percent);
                value.setMinWidth(0);
                line = style.fittingRow(copy, value);
            } else {
                line.addView(name);
                if (categoryColors) {
                    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, style.dp(5), 1);
                    size.setMargins(style.dp(10), 0, style.dp(9), 0);
                    line.addView(new LedgerCharts.RatioBar(activity, style, colors[i], shares[i]), size);
                    line.addView(percent);
                    value.setPaddingRelative(style.dp(5), 0, 0, 0);
                } else {
                    percent.setPaddingRelative(style.dp(8), 0, 0, 0);
                    line.addView(percent, new LinearLayout.LayoutParams(0, WRAP, 1));
                }
                line.addView(value);
            }
            line.setMinimumHeight(style.dp(32));
            line.setPadding(0, style.dp(3), 0, style.dp(3));
            describe(line, entry.getKey() + " " + percentages.get(entry.getKey()) + "，" + amount + " " + currency);
            body.addView(line, new LinearLayout.LayoutParams(FULL, WRAP));
            if (stacked && categoryColors) {
                body.addView(new LedgerCharts.RatioBar(activity, style, colors[i], shares[i]),
                        new LinearLayout.LayoutParams(FULL, style.dp(5)));
            }
        }
    }

    private int cardWidth() {
        return Math.min(style.windowWidth() - style.dp(2 * LedgerStyle.PAGE_INSET),
                style.dp(LedgerStyle.PAGE_MAX_WIDTH)) - style.dp(2 * LedgerStyle.CARD_INSET);
    }

    private TextView dottedName(String name, int color) {
        TextView label = style.text(name, 14, style.ink);
        label.setIncludeFontPadding(false);
        if (color != Color.TRANSPARENT) {
            Drawable dot = style.rounded(color, Color.TRANSPARENT, 4);
            dot.setBounds(0, 0, style.dp(7), style.dp(7));
            label.setCompoundDrawablesRelative(dot, null, null, null);
            label.setCompoundDrawablePadding(style.dp(7));
        }
        return label;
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
        addRateSettingsRow(card, convert);
        if (report.projected) caption(card, "含预付，按消费时的成员预计分摊", style.muted);
        populateMemberRows(amounts, report, rows);
        card.addView(amounts, new LinearLayout.LayoutParams(FULL, WRAP));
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

        // Reserve a common value column per currency; otherwise long amounts shorten only
        // their own tracks and visually understate the payment relative to its peers.
        Map<String, Integer> amountWidths = new TreeMap<>();
        TextView measure = style.text("", 12, style.title);
        measure.setTypeface(LedgerStyle.MEDIUM);
        maxima.forEach((code, max) -> amountWidths.put(code, Math.max(style.dp(62),
                LedgerStyle.textWidth(measure, formatMinor(max, code)) + style.dp(3))));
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
            ordered.sort(currencyOrder);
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
                int valueWidth = amountWidths.get(code);
                block.addView(memberBarRow("实付", formatMinor(paid, code),
                        (float) (paid.doubleValue() / max), color, false, valueWidth), new LinearLayout.LayoutParams(FULL, WRAP));
                block.addView(memberBarRow("承担", formatMinor(share, code),
                        (float) (share.doubleValue() / max), color, true, valueWidth), new LinearLayout.LayoutParams(FULL, WRAP));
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
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(style.dp(48));
        row.setPadding(0, style.dp(4), 0, style.dp(2));
        TextView left = style.text("结算币种 " + baseCurrency + rateHint, LedgerStyle.CAPTION, style.muted);
        android.text.SpannableString action = new android.text.SpannableString("调整汇率 ›");
        Drawable arrow = activity.getDrawable(R.drawable.ic_ledger_next).mutate();
        arrow.setTint(style.muted);
        arrow.setBounds(0, 0, style.dp(14), style.dp(14));
        android.text.style.ImageSpan chevron = new android.text.style.ImageSpan(arrow, Build.VERSION.SDK_INT >= 29
                ? android.text.style.DynamicDrawableSpan.ALIGN_CENTER : android.text.style.DynamicDrawableSpan.ALIGN_BOTTOM);
        action.setSpan(chevron, action.length() - 1, action.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView right = style.text(action, LedgerStyle.CAPTION, style.primary);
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
        style.divider(card);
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
            tab.setMinHeight(style.dp(38));
            tab.setMinWidth(style.dp(62));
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
        for (int i = 0; i < tabs.length; i++) {
            tabs[i].setTextColor(i == selected ? style.primary : style.muted);
            tabs[i].setTypeface(i == selected ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
        }
    }

    private void addFundsSection(LinearLayout body, TripStatistics statistics) {
        LedgerReport.Section section = section(statistics.report, "资金往来");
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        // Keep cash funding, currency exchange, and repayments in their own groups.
        rows.sort((a, b) -> Boolean.compare("还款".equals(a.label), "还款".equals(b.label)));
        LinearLayout amounts = column();
        View mode = baseCurrency.equals(singleCurrencyRaw(rows)) ? null : currencyModeControls(showFundsOriginal, original -> {
            showFundsOriginal = original;
            amounts.removeAllViews();
            populateFundsRows(amounts, rows, statistics);
        });
        LinearLayout card = style.sectionCard(body, section.title, mode);
        populateFundsRows(amounts, rows, statistics);
        card.addView(amounts, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private void populateFundsRows(LinearLayout card, List<LedgerReport.Entry> rows, TripStatistics statistics) {
        for (int i = 0; i < rows.size(); i++) {
            LedgerReport.Entry entry = rows.get(i);
            if (i > 0) style.divider(card);
            LinearLayout group = column();
            group.setPadding(0, style.dp(9), 0, style.dp(10));
            card.addView(group, new LinearLayout.LayoutParams(FULL, WRAP));
            boolean deposit = LedgerReview.CASH_LABEL.equals(entry.label);
            String title = deposit ? "入账" : entry.label;
            boolean showTotal = deposit || !"1 笔".equals(entry.amountNote);
            String total = fundAmounts(entry.amountColumns);
            addFundLine(group, title, -1, showTotal ? total : "", entry.amountNote, true);
            if ("还款".equals(entry.label)) {
                addRepayments(group, statistics);
            } else {
                for (LedgerReport.Entry member : entry.memberTotals) {
                    String amount = fundAmounts(member.amountColumns);
                    addFundLine(group, member.label, member.memberIndex, amount, member.amountNote, false);
                }
            }
        }
    }

    // Group by physical seats, not display names. Preserve direction and original minor units
    // until conversion, including for legacy transfers whose recipient is implicit.
    private void addRepayments(LinearLayout group, TripStatistics statistics) {
        Map<android.util.Pair<String, String>, List<LedgerReview.Row>> pairs = new LinkedHashMap<>();
        for (LedgerReview.Row row : statistics.report.records) {
            if (!"transfer".equals(row.event.kind)) continue;
            android.util.Pair<String, String> seats = android.util.Pair.create(
                    row.event.data.optString("from"), row.event.data.optString("to"));
            pairs.computeIfAbsent(seats, pair -> new ArrayList<>()).add(row);
        }
        for (List<LedgerReview.Row> transfers : pairs.values()) {
            Map<String, BigInteger> raw = new TreeMap<>();
            for (LedgerReview.Row row : transfers) {
                String currency = row.event.data.optString("currency");
                raw.merge(currency, BigInteger.valueOf(row.event.data.optLong("amount")), BigInteger::add);
            }
            Map<String, BigInteger> amounts = showFundsOriginal || conversion == null ? raw : conversion.convertColumn(raw);
            LedgerReview.Row first = transfers.get(0);
            int payer = statistics.trip.indexOf(first.event.data.optString("from"));
            addFundLine(group, first.people, payer, fundsText(amounts, ""), transfers.size() + " 笔", false);
        }
    }

    private String fundAmounts(List<LedgerReport.AmountColumn> original) {
        if (showFundsOriginal || conversion == null) return fundColumns(original);
        List<LedgerReport.AmountColumn> converted = convertColumns(original);
        if (converted.size() < 2) return fundColumns(converted);
        // Preserve the actual currencies of an exchange. Equal converted sides
        // express a single equivalent amount, never a transfer of CNY into CNY.
        String equivalent = converted.get(0).values.equals(converted.get(1).values)
                ? fundsText(converted.get(0).values, "") : fundColumns(converted);
        return fundColumns(original) + "\n折合 " + equivalent;
    }

    private String fundColumns(List<LedgerReport.AmountColumn> columns) {
        if (columns.isEmpty()) return "";
        Map<String, BigInteger> out = columns.get(0).values;
        if (columns.size() == 1) return fundsText(out, "");
        Map<String, BigInteger> in = columns.get(1).values;
        if (out.size() == 1 && in.size() == 1) return fundsText(out, "") + "  →  " + fundsText(in, "");
        // Aggregated multi-pair exchanges have no one-to-one correspondence between their columns.
        return fundsText(out, "换出 ") + "\n" + fundsText(in, "换入 ");
    }

    private String fundsText(Map<String, BigInteger> amounts, String prefix) {
        List<String> lines = new ArrayList<>();
        List<String> codes = new ArrayList<>(amounts.keySet());
        codes.sort(currencyOrder);
        for (String code : codes) lines.add(prefix + formatMinor(amounts.get(code), code) + " " + code);
        return String.join("\n", lines);
    }

    private TextView amountLabel(String value, int size, boolean bold) {
        TextView amount = style.text(style.styledMoney(value, .95f, .8f), size, style.title);
        amount.setGravity(Gravity.END);
        amount.setIncludeFontPadding(false);
        amount.setTypeface(bold ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
        amount.setLineSpacing(style.dp(4), 1f);
        return amount;
    }

    private void addFundLine(LinearLayout group, String name, int member, String value, String count, boolean heading) {
        int color = member < 0 ? Color.TRANSPARENT : LedgerCharts.memberColor(activity, member);
        TextView label = dottedName(name, color);
        if (heading) label.setTypeface(Typeface.DEFAULT_BOLD);
        View line = value.isEmpty() ? label : style.fittingRow(label, amountLabel(value, heading ? 15 : 14, heading));
        line.setContentDescription(name + "，" + count + (value.isEmpty() ? "" : "，" + value));
        line.setPadding(0, style.dp(6), 0, style.dp(6));
        group.addView(line, new LinearLayout.LayoutParams(FULL, WRAP));
    }

    private LinearLayout memberBarRow(String label, String valueText, float ratio, int color, boolean subtle, int valueWidth) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, style.dp(5), 0, 0);
        TextView lbl = style.text(label, 12, style.muted);
        lbl.setMinWidth(style.dp(34));
        LedgerCharts.RatioBar bar = new LedgerCharts.RatioBar(activity, style, color, ratio);
        TextView val = style.text(valueText, 12, subtle ? style.muted : style.title);
        val.setFontFeatureSettings("tnum");
        val.setTypeface(subtle ? Typeface.DEFAULT : LedgerStyle.MEDIUM);
        val.setGravity(Gravity.END);
        int height = style.dp(subtle ? 3 : 5);
        if (valueWidth + Math.max(lbl.getMinWidth(), LedgerStyle.textWidth(lbl)) + style.dp(60) > cardWidth()) {
            row.setOrientation(LinearLayout.VERTICAL);
            row.addView(style.fittingRow(lbl, val), new LinearLayout.LayoutParams(FULL, WRAP));
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(FULL, height);
            size.topMargin = style.dp(4);
            row.addView(bar, size);
            return row;
        }
        row.addView(lbl);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, height, 1);
        barLp.setMargins(style.dp(6), 0, style.dp(8), 0);
        row.addView(bar, barLp);
        val.setMinWidth(valueWidth);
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

    private void addShareIcon(Button button) {
        Drawable icon = activity.getDrawable(R.drawable.ic_ledger_share).mutate();
        icon.setTint(style.onPrimary);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null);
        button.setCompoundDrawablePadding(style.dp(6));
        button.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            int width = (int) Math.ceil(android.text.Layout.getDesiredWidth(button.getText(), button.getPaint()));
            int inset = Math.max(style.dp(8), (right - left - width - icon.getIntrinsicWidth()
                    - button.getCompoundDrawablePadding()) / 2 - 1);
            if (button.getPaddingStart() != inset)
                button.setPaddingRelative(inset, button.getPaddingTop(), inset, button.getPaddingBottom());
        });
    }

    private void bindSettlementAction(LinearLayout result, Button share, TripStatistics statistics, Executor executor) {
        boolean convertedMode = !showMemberOriginal && conversion != null;
        List<LedgerSettlement.Debt> debts = convertedMode
                ? statistics.report.settlement.convert(conversion.target, convertedQuotes)
                : statistics.report.settlement.byCurrency();
        String shareCurrency = convertedMode ? conversion.target : "";
        Map<String, String> shareQuotes = convertedMode ? convertedQuotes : Collections.emptyMap();
        // Render the same matched debts and quote mode handed to the system share sheet.
        result.removeAllViews();
        if (!debts.isEmpty()) {
            LinearLayout card = style.sectionCard(result, "结算结果", null);
            for (int i = 0; i < debts.size(); i++) {
                if (i > 0) style.divider(card);
                LedgerSettlement.Debt debt = debts.get(i);
                TextView who = style.text(debt.payer + "  →  " + debt.recipient, 14, style.ink);
                LinearLayout row = style.fittingRow(who, amountLabel(String.join("\n", debt.amounts), 18, true));
                row.setMinimumHeight(style.dp(51));
                row.setPadding(0, style.dp(8), 0, style.dp(8));
                card.addView(row, new LinearLayout.LayoutParams(FULL, WRAP));
            }
        }
        share.setContentDescription(convertedMode ? "分享结算 · 折算 " + shareCurrency : "分享结算 · 原币");
        share.setOnClickListener(view -> SettlementShare.send(activity, executor, share, statistics.trip.name, shareCurrency,
                debts, shareQuotes, statistics.settlementShareScope()));
    }

    private void addSection(LinearLayout body, LedgerReport.Section section) {
        if (section == null) return;
        List<LedgerReport.Entry> rows = filterSectionRows(section);
        if (rows.isEmpty()) return;
        LinearLayout card = style.sectionCard(body, section.title, null);
        for (LedgerReport.Entry row : rows) stat(card, row, LedgerStyle.BODY);
    }

    private List<LedgerReport.AmountColumn> convertColumns(List<LedgerReport.AmountColumn> columns) {
        List<LedgerReport.AmountColumn> converted = new ArrayList<>(columns.size());
        for (LedgerReport.AmountColumn column : columns) {
            converted.add(new LedgerReport.AmountColumn(column.label, conversion.convertColumn(column.values)));
        }
        return converted;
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
