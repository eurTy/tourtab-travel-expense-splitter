package com.rideledger;

import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Consumer;

/** Review UI renders a snapshot and reports actions. It never opens the database. */
final class ReviewPanel extends ListView {
    interface Actions {
        void filter(String key);
        void delete(List<String> ids);
        void edit(LedgerReview.Row row);
        void thumbnail(LedgerReview.Row row, ImageView view);
        void openReceipt(LedgerReview.Row row);
        void openAll();
        void reconnect();
        void showConnectionDetails();
        void openQuickEntry();
    }

    private static final int PREVIEW_SIZE = 5;
    private static final int RECORD_RADIUS = LedgerStyle.CONTROL_RADIUS;
    private static final String[] KEYS = {"all", "expense", LedgerReview.CASH_FILTER, "exchange"};
    private static final String[] LABELS = {"全部", "支出", "入账", "换汇"};

    private final LedgerReview model;
    private final LedgerStyle style;
    private final SimpleDateFormat checkTime = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
    private final Actions actions;
    private final LedgerCurrencyRates.Config rateConfig;
    private final Comparator<String> currencyOrder;
    private String spendingCurrency = "";
    private CurrencyPager spendingPager;
    private String cashCurrency = "";
    private CashCurrencyStrip cashStrip;
    private final LinearLayout cashRows;
    private final TextView count;
    private TextView summaryMeta;
    private final Runnable consumptionTick = this::updateConsumptionLabels;
    private final TextView pullIndicator;
    final TextView syncStatus;
    private final Button syncDetailsButton;
    private final ConnectionBadge connection;
    private final LinearLayout preview;
    private final RecordFilters filters;
    private final List<LedgerReview.Row> filtered = new ArrayList<>();
    private long confirmedThrough;
    private LedgerStore.Trip lastTrip;
    private SyncEngine.Status lastSyncState;
    private RecordsOverlay records;
    private boolean canPullReconnect, pulling, pullArmed;
    private float pullStartY;
    private ValueAnimator pullReset;

    ReviewPanel(Context context, String tripName, LedgerReview model, String initialFilter,
                long confirmedThrough, String preferredCurrency, Actions actions) {
        super(context);
        style = new LedgerStyle(context);
        this.model = model;
        this.actions = actions;
        currencyOrder = LedgerCharts.currencyOrder(model.records);
        this.confirmedThrough = confirmedThrough;
        rateConfig = LedgerCurrencyRates.resolve(model.rates, model.spentMinor.keySet());
        int inset = style.contentInset(style.windowWidth(), LedgerStyle.PAGE_INSET, LedgerStyle.FORM_MAX_WIDTH);
        setDivider(null);
        setVerticalScrollBarEnabled(false);
        setSelector(new ColorDrawable(Color.TRANSPARENT));
        LinearLayout header = column();
        header.setPadding(inset, 0, inset, 0);
        header.setClipToPadding(false);
        header.setClipChildren(false);
        pullIndicator = style.text("", LedgerStyle.CAPTION, style.muted);
        pullIndicator.setTypeface(LedgerStyle.MEDIUM);
        pullIndicator.setGravity(Gravity.CENTER);
        pullIndicator.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(pullIndicator, new LinearLayout.LayoutParams(-1, 0));
        LinearLayout ending = column();
        ending.setPadding(0, 0, 0, dp(44));
        ending.setClipChildren(false);
        connection = new ConnectionBadge(context, actions::reconnect, actions::showConnectionDetails);
        int availableWidth = style.windowWidth() - 2 * inset;
        connection.setMaxWidth(Math.max(dp(60), availableWidth / 2));
        header.addView(style.tripTitleRow(tripName, connection),
                new LinearLayout.LayoutParams(-1, -2));
        if (model.incomplete) text(header, "金额超限，合计不完整", LedgerStyle.LABEL, style.warning);
        if (model.hasSpending) {
            summaryMeta = style.text(model.records.size() + " 笔"
                    + model.settlementSummary(),
                    12, style.muted);
            summaryMeta.setTypeface(LedgerStyle.MEDIUM);
            summaryMeta.setIncludeFontPadding(false);
        }
        LinearLayout spending = style.sectionCard(header, "总支出", summaryMeta);
        if (model.hasSpending) {
            addSpendingDonut(spending, model, preferredCurrency);
        } else {
            TextView total = style.text("暂无支出", LedgerStyle.BODY, style.muted);
            total.setPadding(0, dp(8), 0, dp(2));
            spending.addView(total, new LinearLayout.LayoutParams(-1, -2));
        }
        cashRows = column();
        buildCashBalances(header, cashCurrencies(model));
        count = style.text("", LedgerStyle.CAPTION, style.muted);
        count.setTypeface(LedgerStyle.MEDIUM);
        count.setIncludeFontPadding(false);
        filters = new RecordFilters(key -> {
            actions.filter(key);
            selectFilter(key);
        });
        LinearLayout history = historySection(header, availableWidth - dp(2 * LedgerStyle.CARD_INSET));
        preview = column();
        preview.setClipChildren(false);
        history.addView(preview, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout footer = new LinearLayout(context);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.addView(count, new LinearLayout.LayoutParams(0, -2, 1));
        if (!model.records.isEmpty()) {
            Button all = style.button(model.records.size() > PREVIEW_SIZE ? "显示更多" : "查看全部",
                    LedgerStyle.Action.QUIET, actions::openAll);
            all.setTextSize(LedgerStyle.CAPTION);
            all.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_ledger_next, 0);
            all.setCompoundDrawablePadding(dp(3));
            footer.addView(all);
        }
        history.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        if (model.financialConflict)
            text(ending, "账目待核对，暂按当前版本统计与结算", LedgerStyle.CAPTION, style.warning);
        LinearLayout syncRow = new LinearLayout(context);
        syncRow.setGravity(Gravity.CENTER_VERTICAL);
        syncRow.setBaselineAligned(false);
        syncStatus = style.text("", LedgerStyle.CAPTION, style.muted);
        syncStatus.setPadding(0, dp(8), 0, dp(8));
        syncRow.addView(syncStatus, new LinearLayout.LayoutParams(0, -2, 1));
        syncDetailsButton = style.button("同步详情", LedgerStyle.Action.QUIET, actions::showConnectionDetails);
        syncDetailsButton.setTextSize(LedgerStyle.CAPTION);
        syncDetailsButton.setVisibility(GONE);
        syncRow.addView(syncDetailsButton, new LinearLayout.LayoutParams(-2, -2));
        ending.addView(syncRow, fullMargin());
        header.addView(ending);
        selectFilter(initialFilter);
        addHeaderView(header, null, false);
        setAdapter(new ArrayAdapter<String>(context, android.R.layout.simple_list_item_1));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateConsumptionLabels();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(consumptionTick);
        super.onDetachedFromWindow();
    }

    // Crossing the consumption boundary only changes presentation. Never post a second expense.
    private void updateConsumptionLabels() {
        long now = System.currentTimeMillis(), next = Long.MAX_VALUE;
        for (LedgerReview.Row row : model.records) {
            if (!row.consumption.isEmpty() && ExpenseTime.at(row.event) > now)
                next = Math.min(next, ExpenseTime.at(row.event));
        }
        if (summaryMeta != null) summaryMeta.setText(model.records.size() + " 笔" + model.settlementSummary());
        for (int i = 0; i < preview.getChildCount() && i < filtered.size(); i++) {
            if (preview.getChildAt(i) instanceof RecordCard)
                ((RecordCard) preview.getChildAt(i)).updateConsumption(filtered.get(i));
        }
        if (records != null) records.adapterChanged();
        if (next != Long.MAX_VALUE) postDelayed(consumptionTick, next - now);
    }

    private List<String> cashCurrencies(LedgerReview model) {
        java.util.LinkedHashSet<String> currencySet = new java.util.LinkedHashSet<>(model.cashTotal.keySet());
        for (LedgerReview.Balance b : model.balances) currencySet.addAll(b.amounts.keySet());
        List<String> codes = new ArrayList<>(currencySet);
        codes.sort(currencyOrder);
        return codes;
    }

    private void buildCashBalances(LinearLayout parent, List<String> currencies) {
        cashStrip = currencies.size() < 2 ? null : new CashCurrencyStrip(getContext(), style,
                currencies, this::populateBalanceCurrency);
        int innerWidth = parentWidth() - dp(2 * LedgerStyle.CARD_INSET);
        int inlineWidth = dp(148);
        boolean inline = currencies.size() == 2 &&
                LedgerStyle.textWidth(style.sectionHeading("现金余额")) + inlineWidth + dp(12) <= innerWidth;
        LinearLayout card = style.sectionCard(parent, "现金余额", inline ? cashStrip : null);
        if (currencies.isEmpty()) {
            text(card, "暂无现金记录", LedgerStyle.LABEL, style.muted);
            return;
        }
        if (inline) {
            cashStrip.getLayoutParams().width = inlineWidth;
        } else if (cashStrip != null) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
            size.bottomMargin = dp(6);
            card.addView(cashStrip.withOverflow(currencies), size);
        }
        card.addView(cashRows, new LinearLayout.LayoutParams(-1, -2));
        populateBalanceCurrency(currencies.get(0));
    }

    /** A same-trip sync can reorder the tabs. Restore by currency code without simulating a tap. */
    void restoreCashCurrency(ReviewPanel previous) {
        if (previous == null || cashStrip == null || cashCurrency.equals(previous.cashCurrency)
                || !model.cashTotal.containsKey(previous.cashCurrency)
                || previous.model.records.isEmpty() || model.records.isEmpty()
                || !model.records.get(0).event.tripId.equals(previous.model.records.get(0).event.tripId)) return;
        cashStrip.reflectCode(previous.cashCurrency);
        populateBalanceCurrency(previous.cashCurrency);
    }

    private int parentWidth() {
        return Math.min(style.windowWidth() - dp(2 * LedgerStyle.PAGE_INSET), dp(LedgerStyle.FORM_MAX_WIDTH));
    }

    private LinearLayout historySection(LinearLayout parent, int innerWidth) {
        LinearLayout card = column();
        style.panel(card, LedgerStyle.CARD_RADIUS);
        int inset = dp(LedgerStyle.CARD_INSET);
        card.setPadding(inset, dp(5), inset, dp(8));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.bottomMargin = dp(LedgerStyle.SECTION_GAP);
        parent.addView(card, size);
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        TextView heading = style.sectionHeading("旅行记录");
        boolean canOpen = !model.records.isEmpty();
        int freeWidth = innerWidth - LedgerStyle.textWidth(heading) - dp(canOpen ? 48 : 4);
        boolean inline = freeWidth >= filters.minimumWidth();
        row.addView(heading, inline ? new LinearLayout.LayoutParams(-2, -2)
                : new LinearLayout.LayoutParams(0, -2, 1));
        if (inline) {
            LinearLayout.LayoutParams tabs = new LinearLayout.LayoutParams(0, -2, 1);
            tabs.setMarginStart(dp(4));
            row.addView(filters, tabs);
        }
        if (canOpen) {
            TextView open = style.icon(R.drawable.ic_ledger_next, "全部记录", actions::openAll);
            open.setForegroundGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            row.addView(open, new LinearLayout.LayoutParams(dp(44), dp(44)));
        }
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        if (!inline) {
            card.addView(filters, new LinearLayout.LayoutParams(-1, -2));
        } else {
            filters.setWillNotDraw(true);
            style.divider(card);
        }
        return card;
    }

    String spendingCurrency() { return spendingCurrency; }

    private void addSpendingDonut(LinearLayout spending, LedgerReview model, String preferredCurrency) {
        Map<String, BigInteger> originals = new TreeMap<>(currencyOrder);
        originals.putAll(model.spentMinor);
        List<String> codes = new ArrayList<>(originals.keySet());
        if (codes.isEmpty()) return;
        String selected = codes.contains(preferredCurrency) ? preferredCurrency : codes.get(0);
        Consumer<String> showAmount = style.spendingSummary(spending, originals,
                rateConfig.baseCurrency, rateConfig.conversion, selected, LedgerStyle.TRIP_TITLE, code -> {
                    if (spendingPager != null) spendingPager.selectCode(code);
                });
        spendingPager = new CurrencyPager(getContext(), style, codes, selected,
                code -> spendingChart(model, code, codes.indexOf(code)), code -> {
                    spendingCurrency = code;
                    showAmount.accept(code);
                });
        spendingCurrency = spendingPager.selectedCode();
        spendingPager.setContentDescription("支出统计币种");
        spending.addView(spendingPager, new LinearLayout.LayoutParams(-1, -2));
    }

    private View spendingChart(LedgerReview model, String chartCur, int index) {
        BigInteger totalMinor = model.spentMinor.get(chartCur);
        if (totalMinor.signum() <= 0) return column();
        List<LedgerCharts.Slice> slices = new ArrayList<>();
        int scale = Money.scale(chartCur);
        java.text.DecimalFormat legendFmt = currencyNumberFormat(scale);
        Map<ExpenseCategory, BigInteger> amounts = model.chartAmounts(chartCur);
        Map<ExpenseCategory, String> labels = LedgerPercentages.labels(amounts, totalMinor);
        if (labels.isEmpty()) return column();
        List<Map.Entry<ExpenseCategory, BigInteger>> parts = new ArrayList<>(amounts.entrySet());
        parts.sort((a, b) -> b.getValue().compareTo(a.getValue()));
        for (Map.Entry<ExpenseCategory, BigInteger> entry : parts) {
            ExpenseCategory cat = entry.getKey();
            BigInteger value = entry.getValue();
            String valText = legendFmt.format(new BigDecimal(value, scale));
            slices.add(new LedgerCharts.Slice(cat.label, value.doubleValue(), LedgerCharts.categoryColor(getContext(), cat),
                    valText, labels.get(cat)));
        }

        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(2));
        LedgerCharts.DonutChartView donut = new LedgerCharts.DonutChartView(getContext(), style);
        int ringSize = dp(86);
        LinearLayout legend = column();
        legend.setGravity(Gravity.CENTER_VERTICAL);
        final LinearLayout[] legendRows = new LinearLayout[slices.size()];
        Runnable[] highlight = new Runnable[1];
        final int[] activeIdx = {-1};
        int legendWidth = 0;
        for (int i = 0; i < slices.size(); i++) {
            int idx = i;
            LedgerCharts.Slice slice = slices.get(i);
            LinearLayout item = new LinearLayout(getContext());
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            int padding = dp(slices.size() > 3 ? 3 : 6);
            item.setPadding(dp(2), padding, 0, padding);
            View dot = new View(getContext());
            dot.setBackground(style.rounded(slice.color, Color.TRANSPARENT, 4));
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
            dotLp.setMarginEnd(dp(6));
            item.addView(dot, dotLp);
            SpannableStringBuilder label = new SpannableStringBuilder(slice.label).append("  ").append(slice.percentText);
            int percent = label.length() - slice.percentText.length();
            label.setSpan(new ForegroundColorSpan(style.muted), percent, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            label.setSpan(new RelativeSizeSpan(.91f), percent, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            TextView lbl = style.text(label, 13, style.ink);
            lbl.setIncludeFontPadding(false);
            TextView amt = style.text(slice.valueText, 13, style.title);
            amt.setTypeface(LedgerStyle.MEDIUM);
            amt.setFontFeatureSettings("tnum");
            amt.setIncludeFontPadding(false);
            amt.setGravity(Gravity.END);
            legendWidth = Math.max(legendWidth, dp(29) + LedgerStyle.textWidth(lbl) + LedgerStyle.textWidth(amt));
            item.addView(style.fittingRow(lbl, amt), new LinearLayout.LayoutParams(0, -2, 1));
            item.setContentDescription(slice.label + " " + slice.percentText + "，" + slice.valueText + " " + chartCur);
            item.setOnClickListener(v -> {
                LedgerStyle.hapticTick(v);
                activeIdx[0] = activeIdx[0] == idx ? -1 : idx;
                donut.setSelectedIndex(activeIdx[0]);
                highlight[0].run();
            });
            legendRows[i] = item;
            legend.addView(item, new LinearLayout.LayoutParams(-1, -2));
        }
        highlight[0] = () -> {
            for (int i = 0; i < legendRows.length; i++) {
                boolean selected = activeIdx[0] == i;
                legendRows[i].setBackground(selected ? style.rounded(style.soft, Color.TRANSPARENT, 8) : null);
                legendRows[i].setAlpha(activeIdx[0] < 0 || selected ? 1f : .82f);
            }
        };
        donut.setOnSliceSelected(idx -> {
            activeIdx[0] = idx;
            highlight[0].run();
        });
        String centerVal = legendFmt.format(new BigDecimal(totalMinor, scale));
        // A neighbouring page must already be fully drawn as it follows the finger.
        donut.setData(slices, chartCur, spendingCurrency.isEmpty());
        donut.setContentDescription(chartCur + " 分类分布，合计 " + centerVal + " " + chartCur);
        int width = parentWidth() - 2 * dp(LedgerStyle.CARD_INSET);
        boolean stacked = ringSize + dp(18) + legendWidth > width;
        row.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        LinearLayout ring = column();
        ring.addView(donut, new LinearLayout.LayoutParams(ringSize, ringSize));
        if (model.spentMinor.size() > 1) {
            View dots = CurrencyPager.indicator(getContext(), style, model.spentMinor.size(), index);
            ring.addView(dots, new LinearLayout.LayoutParams(-1, dp(13)));
        }
        LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(ringSize, -2);
        if (stacked) {
            ringLp.gravity = Gravity.CENTER_HORIZONTAL;
            ringLp.bottomMargin = dp(8);
        } else ringLp.setMarginEnd(dp(18));
        row.addView(ring, ringLp);
        row.addView(legend, stacked ? fullMargin() : new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    private void populateBalanceCurrency(String cur) {
        cashCurrency = cur;
        cashRows.removeAllViews();
        int scale = Money.scale(cur);
        java.text.DecimalFormat format = currencyNumberFormat(scale);
        appendCashRow(cashRows, null, cur, format, model.cashTotal.getOrDefault(cur, BigInteger.ZERO),
                model.cashInflows.getOrDefault(cur, BigInteger.ZERO));
        for (LedgerReview.Balance member : model.balances) {
            appendCashRow(cashRows, member, cur, format, member.amounts.getOrDefault(cur, BigInteger.ZERO),
                    member.inflows.getOrDefault(cur, BigInteger.ZERO));
        }
    }

    private static java.text.DecimalFormat currencyNumberFormat(int scale) {
        java.text.DecimalFormat format = new java.text.DecimalFormat("#,##0",
                java.text.DecimalFormatSymbols.getInstance(Locale.US));
        format.setMinimumFractionDigits(scale);
        format.setMaximumFractionDigits(scale);
        return format;
    }

    private void appendCashRow(LinearLayout content, LedgerReview.Balance member, String code,
                               java.text.DecimalFormat format, BigInteger balance, BigInteger inflows) {
        boolean team = member == null;
        int color = team ? getContext().getColor(R.color.ledger_cash_usage)
                : LedgerCharts.memberColor(getContext(), member.seatIndex);
        LinearLayout block = column();
        block.setPadding(0, dp(team ? 5 : 2), 0, 0);
        LinearLayout leading = new LinearLayout(getContext());
        leading.setGravity(Gravity.CENTER_VERTICAL);
        if (!team) {
            View dot = new View(getContext());
            dot.setBackground(style.rounded(color, Color.TRANSPARENT, 4));
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(7), dp(7));
            size.setMarginEnd(dp(7));
            leading.addView(dot, size);
        }
        TextView name = style.text(team ? "全队总计" : member.name, team ? 15 : 13, style.ink);
        name.setTypeface(team ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
        name.setIncludeFontPadding(false);
        leading.addView(name);

        int scale = format.getMaximumFractionDigits();
        String amount = format.format(new BigDecimal(balance, scale)) + " " + code;
        CharSequence value = style.styledMoney(amount, .92f, team ? .68f : .78f);
        TextView total = style.text(value, team ? 19 : 15, style.title);
        total.setTypeface(Typeface.DEFAULT_BOLD);
        total.setFontFeatureSettings("tnum");
        total.setContentDescription("余额 " + Money.format(balance, code));
        total.setIncludeFontPadding(false);
        total.setGravity(Gravity.END);
        LinearLayout header = style.fittingRow(leading, total);
        header.setMinimumHeight(dp(team ? 23 : 19));
        block.addView(header, new LinearLayout.LayoutParams(-1, -2));

        float remaining = model.incomplete ? 0f : Math.max(0f, LedgerReview.cashRemainingRatio(inflows, balance));
        LinearLayout.LayoutParams track = new LinearLayout.LayoutParams(-1, dp(team ? 7 : 4));
        track.topMargin = dp(3);
        block.addView(LedgerCharts.RatioBar.cashBalance(getContext(), style, color, remaining), track);

        TextView figure = style.text(inflows.signum() == 0 ? "—" : format.format(new BigDecimal(inflows, scale)),
                11, style.muted);
        figure.setFontFeatureSettings("tnum");
        figure.setContentDescription("累计流入 " + Money.format(inflows, code));
        figure.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        figure.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        figure.setIncludeFontPadding(false);
        figure.setMinimumHeight(dp(14));
        LinearLayout.LayoutParams caption = new LinearLayout.LayoutParams(-1, -2);
        caption.topMargin = dp(1);
        block.addView(figure, caption);
        content.addView(block, new LinearLayout.LayoutParams(-1, -2));
    }

    void updateSync(LedgerStore.Trip trip, SyncEngine.Status state, long lastCheckedAt) {
        lastTrip = trip;
        lastSyncState = state;
        connection.update(trip, state);
        if (records != null) records.updateSync(trip, state);
        StringBuilder status = new StringBuilder("本机已保存");
        boolean teamTrip = trip.people() > 1;
        if (teamTrip) {
            if (state.phase == SyncEngine.Phase.SYNCING) status.append("\n核对中");
            if (state.pending > 0) status.append("\n").append("待确认 ").append(state.pending).append(" 条");
        }
        if (model.pendingReceipts > 0) status.append("\n小票待补传 ").append(model.pendingReceipts).append(" 张");
        if (teamTrip) {
            if (lastCheckedAt > 0) status.append("\n上次核对  ").append(checkTime.format(new Date(lastCheckedAt)));
            else status.append("\n尚未核对");
        }
        if (!status.toString().contentEquals(syncStatus.getText())) syncStatus.setText(status.toString());
        canPullReconnect = teamTrip;
        syncDetailsButton.setVisibility(teamTrip ? VISIBLE : GONE);
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        boolean atTop = getFirstVisiblePosition() == 0
                && (getChildCount() == 0 || getChildAt(0).getTop() >= getPaddingTop());
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            pulling = false;
            pullArmed = false;
            pullStartY = ev.getY();
        } else if (action == MotionEvent.ACTION_MOVE && canPullReconnect && atTop) {
            if (!pulling && ev.getY() - pullStartY > dp(10)) {
                pulling = true;
                pullStartY = ev.getY();
                if (pullReset != null) pullReset.cancel();
            }
            if (pulling) {
                float dy = Math.max(0, ev.getY() - pullStartY);
                int height = Math.min(dp(64), Math.round(dy * 0.45f));
                setPullHeight(height);
                int trigger = dp(44);
                if (height >= trigger && !pullArmed) {
                    pullArmed = true;
                    LedgerStyle.hapticTick(this);
                    pullIndicator.setText("松开查找队友");
                } else if (height < trigger && (pullArmed || height > 0)) {
                    pullArmed = false;
                    pullIndicator.setText("下拉查找队友");
                }
                if (height > 0) return true;
            }
        } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && pulling) {
            boolean fire = action == MotionEvent.ACTION_UP && pullArmed;
            pulling = false;
            pullArmed = false;
            if (fire) {
                pullIndicator.setText("查找队友…");
                actions.reconnect();
            }
            collapsePullIndicator();
            return true;
        }
        return super.onTouchEvent(ev);
    }

    private void setPullHeight(int height) {
        ViewGroup.LayoutParams params = pullIndicator.getLayoutParams();
        if (params.height != height) {
            params.height = height;
            pullIndicator.setLayoutParams(params);
        }
    }

    private void collapsePullIndicator() {
        int current = pullIndicator.getLayoutParams().height;
        if (current <= 0) return;
        if (!ValueAnimator.areAnimatorsEnabled()) {
            setPullHeight(0);
            return;
        }
        pullReset = ValueAnimator.ofInt(current, 0);
        pullReset.setDuration(180);
        pullReset.addUpdateListener(anim -> setPullHeight((int) anim.getAnimatedValue()));
        pullReset.start();
    }

    int pendingReceipts() { return model.pendingReceipts; }

    /** Reuse the same four choices in the summary and the searchable list. */
    private final class RecordFilters extends SelectionTrack.Viewport {
        private final android.graphics.Paint linePaint = new android.graphics.Paint();
        private final TextView[] buttons = new TextView[KEYS.length];
        private final SelectionTrack track = style.underlineTrack();

        RecordFilters(java.util.function.Consumer<String> choose) {
            super(ReviewPanel.this.getContext());
            linePaint.setColor(style.divider);
            setWillNotDraw(false);
            setHorizontalScrollBarEnabled(false);
            setFillViewport(true);
            setOverScrollMode(OVER_SCROLL_NEVER);
            setPadding(0, dp(2), 0, 0);
            addView(track, new LayoutParams(-2, -2));
            for (int i = 0; i < KEYS.length; i++) {
                String key = KEYS[i];
                TextView button = style.text(LABELS[i], LedgerStyle.CAPTION, style.muted);
                button.setGravity(Gravity.CENTER);
                button.setTypeface(LedgerStyle.MEDIUM);
                button.setSingleLine();
                button.setMinHeight(dp(44));
                button.setMinWidth(dp(44));
                button.setPadding(dp(7), dp(4), dp(7), dp(6));
                button.setFocusable(true);
                button.setBackground(style.ripple(null, LedgerStyle.CONTROL_RADIUS));
                LedgerStyle.pressFeedback(button);
                button.setOnClickListener(v -> {
                    LedgerStyle.hapticTick(v);
                    choose.accept(key);
                });
                track.addView(button, new LinearLayout.LayoutParams(-2, -2, 1));
                buttons[i] = button;
            }
            track.setOnDragPreview(index -> {
                for (int i = 0; i < buttons.length; i++) {
                    boolean active = i == index;
                    buttons[i].setTextColor(active ? style.primary : style.muted);
                    buttons[i].setTypeface(active ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
                }
            }, () -> {
                for (int i = 0; i < buttons.length; i++) {
                    boolean active = buttons[i].isSelected();
                    buttons[i].setTextColor(active ? style.primary : style.muted);
                    buttons[i].setTypeface(active ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
                }
            });
        }

        int minimumWidth() {
            int width = 0;
            for (TextView button : buttons)
                width += Math.max(button.getMinWidth(), LedgerStyle.textWidth(button) + dp(1));
            return width;
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawRect(getScrollX(), getHeight() - style.hairline(),
                    getScrollX() + getWidth(), getHeight(), linePaint);
        }

        String select(String key) {
            int index = -1;
            for (int i = 0; i < buttons.length; i++) {
                boolean active = KEYS[i].equals(key);
                if (active) index = i;
                buttons[i].setTextColor(active ? style.primary : style.muted);
                buttons[i].setTypeface(active ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
                buttons[i].setSelected(active);
            }
            track.select(index);
            if (index < 0) return "";
            TextView chosen = buttons[index];
            post(() -> {
                int offset = (chosen.getLeft() + chosen.getRight() - getWidth()) / 2;
                if (ValueAnimator.areAnimatorsEnabled()) smoothScrollTo(offset, 0);
                else scrollTo(offset, 0);
            });
            return LABELS[index];
        }
    }

    private void selectFilter(String key) {
        if ("shared".equals(key)) key = "expense";
        boolean all = "all".equals(key);
        String label = filters.select(key);
        filtered.clear();
        for (LedgerReview.Row record : model.records) if (matchesFilter(record, key)) filtered.add(record);
        preview.removeAllViews();
        count.setText(all ? filtered.size() + " 笔" : filtered.size() + " / " + model.records.size() + " 笔");
        if (filtered.isEmpty()) {
            if (all && model.records.isEmpty()) {
                preview.addView(style.emptyState(R.drawable.ic_ledger_receipt, "暂无记录",
                        null, "新增支出", actions::openQuickEntry), fullMargin());
            } else {
                preview.addView(style.emptyState(R.drawable.ic_ledger_book,
                        "暂无" + label, null, null, null), fullMargin());
            }
        } else {
            int end = Math.min(PREVIEW_SIZE, filtered.size());
            for (int i = 0; i < end; i++) {
                RecordCard card = new RecordCard(false);
                preview.addView(card, new LinearLayout.LayoutParams(-1, -2));
                bindRecord(card, filtered.get(i), true);
            }
        }
    }

    private static boolean matchesFilter(LedgerReview.Row record, String key) {
        if ("all".equals(key)) return true;
        if ("expense".equals(key)) return "expense".equals(record.event.kind);
        return key.equals(record.filter);
    }

    View allRecords(Runnable close, Runnable export) {
        records = new RecordsOverlay(close, export);
        return records;
    }

    boolean cancelRecordSelection() {
        return records != null && records.cancelSelection();
    }

    void recordsClosed() { records = null; }

    void restoreRecordsPosition(ReviewPanel previous) {
        if (records != null && previous.records != null) records.restore(previous.records);
    }

    private final class RecordsOverlay extends LinearLayout {
        private final ListView list;
        private final android.graphics.drawable.Drawable surface = style.glass(LedgerStyle.CARD_RADIUS);
        private final TextView title, syncPill, totalCount, clearSearch;
        private final EditText searchInput;
        private final TextView more;
        private final Button exportButton, cancel, delete;
        private final BaseAdapter adapter;
        private final List<LedgerReview.Row> visibleRecords = new ArrayList<>();
        private final RecordFilters overlayFilters;
        private final Set<String> selected = new LinkedHashSet<>();
        private String overlayFilter = "all";
        private boolean crossYear;
        private boolean selecting;
        private AlertDialog confirmation;

        RecordsOverlay(Runnable close, Runnable export) {
            super(ReviewPanel.this.getContext());
            setOrientation(VERTICAL);
            setBackground(LedgerBlur.page(ReviewPanel.this, style.pageBackdrop()));
            int inset = style.contentInset(style.windowWidth(), LedgerStyle.PAGE_INSET, LedgerStyle.PAGE_MAX_WIDTH);
            setPadding(inset, dp(LedgerStyle.ITEM_GAP), inset, 0);
            setClipToPadding(false);
            setClickable(true);
            if (android.os.Build.VERSION.SDK_INT >= 28) setAccessibilityPaneTitle("全部记录");

            LinearLayout toolbar = style.topBar("全部记录", () -> {
                if (!cancelSelection()) close.run();
            });
            toolbar.setPadding(0, 0, 0, dp(6));
            title = (TextView) toolbar.getChildAt(1);
            title.setAutoSizeTextTypeUniformWithConfiguration(14, 19, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            title.setMaxLines(2);
            more = style.icon(R.drawable.ic_ledger_more, "更多操作", null);
            more.setOnClickListener(view -> style.showChoices(view, Collections.singletonList("批量删除"), -1, ignored -> {
                selecting = true;
                updateToolbar();
                adapterChanged();
            }));
            exportButton = recordAction("导出", LedgerStyle.Action.QUIET, export);
            cancel = recordAction("取消", LedgerStyle.Action.QUIET, this::cancelSelection);
            delete = recordAction("删除", LedgerStyle.Action.QUIET, this::confirmSelection);
            toolbar.addView(exportButton);
            toolbar.addView(more);
            toolbar.addView(cancel);
            toolbar.addView(delete);
            addView(toolbar, new LinearLayout.LayoutParams(-1, -2));
            totalCount = style.text(model.records.size() + " 笔", 12, style.muted);
            totalCount.setTypeface(LedgerStyle.MEDIUM);
            totalCount.setPaddingRelative(dp(4), 0, dp(12), 0);
            syncPill = style.text("", LedgerStyle.CAPTION, style.muted);
            syncPill.setTypeface(LedgerStyle.MEDIUM);
            syncPill.setIncludeFontPadding(false);
            syncPill.setPaddingRelative(dp(8), dp(4), dp(4), dp(4));
            syncPill.setMinHeight(dp(LedgerStyle.CONTROL_HEIGHT));
            syncPill.setGravity(Gravity.CENTER);
            syncPill.setSingleLine(true);
            syncPill.setFocusable(true);
            syncPill.setContentDescription("查看同步详情");
            LedgerStyle.pressFeedback(syncPill);
            syncPill.setVisibility(GONE);
            syncPill.setOnClickListener(v -> {
                LedgerStyle.hapticTick(v);
                actions.showConnectionDetails();
            });
            if (lastTrip != null && lastSyncState != null) updateSync(lastTrip, lastSyncState);

            LinearLayout searchRow = new ShapeTouch.Row(getContext());
            searchRow.setOrientation(HORIZONTAL);
            searchRow.setGravity(Gravity.CENTER_VERTICAL);
            searchRow.setBackground(style.rounded(style.soft, 0, LedgerStyle.PILL_RADIUS));
            searchRow.setPaddingRelative(dp(LedgerStyle.CARD_INSET), 0, dp(4), 0);
            searchInput = FormInput.textField(getContext());
            searchInput.setSingleLine(true);
            searchInput.setHint("搜索备注、成员或金额");
            searchInput.setTextColor(style.ink);
            searchInput.setHintTextColor(style.muted);
            searchInput.setTextSize(LedgerStyle.LABEL);
            searchInput.setBackground(null);
            searchInput.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_ledger_search, 0, 0, 0);
            searchInput.setCompoundDrawablePadding(dp(LedgerStyle.CONTROL_GAP));
            searchInput.setMinHeight(dp(LedgerStyle.CONTROL_HEIGHT));
            searchInput.setPaddingRelative(0, dp(4), dp(4), dp(4));
            searchRow.addView(searchInput, new LinearLayout.LayoutParams(0, -2, 1));
            clearSearch = style.text("×", 18, style.muted);
            clearSearch.setGravity(Gravity.CENTER);
            clearSearch.setContentDescription("清空搜索");
            clearSearch.setBackground(style.ripple(null, LedgerStyle.CONTROL_RADIUS));
            LedgerStyle.pressFeedback(clearSearch);
            clearSearch.setVisibility(GONE);
            int clearTarget = dp(LedgerStyle.CONTROL_HEIGHT);
            searchRow.addView(clearSearch, new LinearLayout.LayoutParams(clearTarget, clearTarget));
            searchRow.addView(totalCount, new LinearLayout.LayoutParams(-2, -2));
            LinearLayout searchLine = new LinearLayout(getContext());
            searchLine.setBaselineAligned(false);
            searchLine.setGravity(Gravity.CENTER_VERTICAL);
            searchLine.addView(searchRow, new LinearLayout.LayoutParams(0, -2, 1));
            searchLine.addView(syncPill, new LinearLayout.LayoutParams(-2, -2));
            addView(searchLine, new LinearLayout.LayoutParams(-1, -2));

            overlayFilters = new RecordFilters(key -> {
                overlayFilter = key;
                applyOverlayFilter();
            });
            LinearLayout.LayoutParams filterParams = new LinearLayout.LayoutParams(-1, -2);
            int contentInset = dp(LedgerStyle.CARD_INSET);
            filterParams.topMargin = dp(22);
            filterParams.setMarginStart(contentInset);
            filterParams.setMarginEnd(contentInset);
            filterParams.bottomMargin = dp(2);
            addView(overlayFilters, filterParams);

            list = new ListView(getContext());
            list.setSelector(new ColorDrawable(Color.TRANSPARENT));
            list.setBackground(style.rounded(Color.TRANSPARENT, 0, LedgerStyle.CARD_RADIUS));
            list.setClipToOutline(true);
            list.setPadding(contentInset, 0, contentInset, 0);
            list.setDivider(null);
            list.setVerticalScrollBarEnabled(false);
            list.setItemsCanFocus(true);
            adapter = new BaseAdapter() {
                @Override public int getCount() { return visibleRecords.size(); }
                @Override public LedgerReview.Row getItem(int position) { return visibleRecords.get(position); }
                @Override public long getItemId(int position) { return position; }
                // The card and checkbox own their touch targets.
                @Override public boolean areAllItemsEnabled() { return false; }
                @Override public boolean isEnabled(int position) { return false; }
                @Override public View getView(int position, View convertView, ViewGroup parent) {
                    SelectableRecord row = convertView == null ? new SelectableRecord() : (SelectableRecord) convertView;
                    LedgerReview.Row record = getItem(position);
                    boolean startsDay = position == 0 || !sameDay(getItem(position - 1), record);
                    boolean endsDay = position + 1 == getCount() || !sameDay(record, getItem(position + 1));
                    row.date.setVisibility(startsDay ? VISIBLE : GONE);
                    if (startsDay) row.date.setText(dayLabel(record.recordTime(), crossYear));
                    row.card.showRule = !endsDay;
                    bindRecord(row.card, record, !selecting);
                    CheckBox box = row.check;
                    box.setOnCheckedChangeListener(null);
                    box.setChecked(selected.contains(record.id));
                    box.setVisibility(selecting ? VISIBLE : GONE);
                    box.setContentDescription("选择记录：" + record.label);
                    box.setOnCheckedChangeListener((view, checked) -> {
                        if (checked) selected.add(record.id);
                        else selected.remove(record.id);
                        updateToolbar();
                    });
                    return row;
                }
            };
            list.setAdapter(adapter);
            LinearLayout.LayoutParams listSize = new LinearLayout.LayoutParams(-1, 0, 1);
            listSize.bottomMargin = dp(LedgerStyle.CONTROL_GAP);
            addView(list, listSize);
            clearSearch.setOnClickListener(v -> searchInput.setText(""));
            searchInput.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable s) {
                    clearSearch.setVisibility(s.length() > 0 ? VISIBLE : GONE);
                    applyOverlayFilter();
                }
            });
            applyOverlayFilter();
            updateToolbar();
        }

        // Filters and the virtualised ListView share one continuous glass surface.
        @Override protected void dispatchDraw(android.graphics.Canvas canvas) {
            surface.setBounds(list.getLeft(), overlayFilters.getTop() - dp(9), list.getRight(), list.getBottom());
            surface.draw(canvas);
            super.dispatchDraw(canvas);
        }

        private void applyOverlayFilter() {
            String query = searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            boolean all = "all".equals(overlayFilter);
            overlayFilters.select(overlayFilter);
            visibleRecords.clear();
            crossYear = false;
            for (LedgerReview.Row row : model.records) {
                if (!matchesFilter(row, overlayFilter)) continue;
                if (!query.isEmpty() && !matchesRow(row, query)) continue;
                if (!visibleRecords.isEmpty() && !crossYear)
                    crossYear = !visibleRecords.get(0).recordTime().regionMatches(0, row.recordTime(), 0, 4);
                visibleRecords.add(row);
            }
            totalCount.setText(all && query.isEmpty() ? visibleRecords.size() + " 笔"
                    : visibleRecords.size() + " / " + model.records.size() + " 笔");
            totalCount.setVisibility(query.isEmpty() || syncPill.getVisibility() != VISIBLE ? VISIBLE : GONE);
            if (adapter != null) adapter.notifyDataSetChanged();
        }

        private boolean matchesRow(LedgerReview.Row row, String query) {
            return containsLower(row.type, query) || containsLower(row.amount, query)
                    || containsLower(row.received, query) || containsLower(row.people, query)
                    || containsLower(row.split, query) || containsLower(row.note, query)
                    || containsLower(ExpenseCategory.visibleNote(row.note), query);
        }

        private boolean containsLower(String value, String query) {
            return value != null && !value.isEmpty() && value.toLowerCase(Locale.ROOT).contains(query);
        }

        private Button recordAction(String label, LedgerStyle.Action action, Runnable click) {
            Button button = style.button(label, action, click);
            int target = dp(LedgerStyle.COMPACT_HEIGHT);
            button.setTextSize(LedgerStyle.CAPTION);
            button.setMinWidth(target);
            button.setMinHeight(target);
            button.setMinimumHeight(target);
            button.setPadding(dp(6), dp(4), dp(6), dp(4));
            return button;
        }

        private void updateSync(LedgerStore.Trip trip, SyncEngine.Status state) {
            if (trip.people() <= 1 || state == null) {
                syncPill.setVisibility(GONE);
                return;
            }
            boolean syncing = state.phase == SyncEngine.Phase.SYNCING;
            boolean pending = !syncing && state.pending > 0;
            String label = syncing ? "同步中" : pending ? "待确认 " + state.pending :
                    !state.links.isEmpty() ? "附近队友" : state.searching ? "搜索中" : "";
            syncPill.setText(label);
            syncPill.setContentDescription(label + "，查看同步详情");
            android.graphics.drawable.Drawable dot = style.rounded(pending ? style.pendingDot : style.muted, 0, 4);
            dot.setBounds(0, 0, dp(5), dp(5));
            syncPill.setCompoundDrawablesRelative(dot, null, null, null);
            syncPill.setCompoundDrawablePadding(dp(5));
            syncPill.setBackground(style.ripple(null, LedgerStyle.PILL_RADIUS));
            syncPill.setVisibility(label.isEmpty() ? GONE : VISIBLE);
            totalCount.setVisibility(label.isEmpty() || clearSearch == null || clearSearch.getVisibility() != VISIBLE
                    ? VISIBLE : GONE);
        }

        private void updateToolbar() {
            title.setText(selecting ? "已选 " + selected.size() + " 笔" : "全部记录");
            more.setVisibility(!selecting && !model.records.isEmpty() ? VISIBLE : GONE);
            exportButton.setVisibility(selecting ? GONE : VISIBLE);
            cancel.setVisibility(selecting ? VISIBLE : GONE);
            delete.setVisibility(selecting ? VISIBLE : GONE);
            delete.setEnabled(!selected.isEmpty());
        }

        private void adapterChanged() { adapter.notifyDataSetChanged(); }

        boolean cancelSelection() {
            if (!selecting) return false;
            selecting = false;
            selected.clear();
            updateToolbar();
            adapterChanged();
            return true;
        }

        private void confirmSelection() {
            if (selected.isEmpty()) return;
            List<String> ids = new ArrayList<>(selected);
            confirmation = new AlertDialog.Builder(getContext()).setTitle("删除所选记录？")
                    .setMessage("将删除 " + ids.size() + " 笔记录，删除操作将同步至队友账本。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除", (dialog, which) -> actions.delete(ids)).show();
            style.alertActions(confirmation, LedgerStyle.Action.DANGER);
        }

        void restore(RecordsOverlay previous) {
            overlayFilter = previous.overlayFilter;
            CharSequence prevQuery = previous.searchInput.getText();
            if (prevQuery.length() > 0) searchInput.setText(prevQuery);
            else applyOverlayFilter();
            if (previous.selecting && !model.records.isEmpty()) {
                selecting = true;
                for (LedgerReview.Row record : model.records)
                    if (previous.selected.contains(record.id)) selected.add(record.id);
                updateToolbar();
                adapterChanged();
            }
            int position = previous.list.getFirstVisiblePosition();
            View first = previous.list.getChildAt(0);
            if (position == 0 || first == null || position >= previous.list.getCount()) return;
            LedgerReview.Row anchor = (LedgerReview.Row) previous.list.getItemAtPosition(position);
            for (int i = 0; i < visibleRecords.size(); i++) {
                if (visibleRecords.get(i).id.equals(anchor.id)) {
                    list.setSelectionFromTop(i, first.getTop());
                    return;
                }
            }
            if (!visibleRecords.isEmpty()) list.setSelectionFromTop(Math.min(position, visibleRecords.size() - 1), first.getTop());
        }

        @Override protected void onDetachedFromWindow() {
            if (confirmation != null) confirmation.dismiss();
            super.onDetachedFromWindow();
        }
    }

    void confirmThrough(long row) {
        if (row <= confirmedThrough) return;
        long previous = confirmedThrough;
        confirmedThrough = row;
        if (records != null) records.list.invalidateViews();
        for (int i = 0; i < preview.getChildCount(); i++) {
            View view = preview.getChildAt(i);
            if (view != null && view.getTag() instanceof LedgerReview.Row) {
                LedgerReview.Row record = (LedgerReview.Row) view.getTag();
                if (record.localRow > previous && record.localRow <= row) styleRecord(view, record);
            }
        }
    }

    private void styleRecord(View item, LedgerReview.Row record) {
        boolean pending = record.localRow > confirmedThrough;
        boolean attention = pending || record.event.conflicted();
        RecordCard card = (RecordCard) item;
        card.statusDot.setVisibility(attention ? VISIBLE : INVISIBLE);
        card.statusDot.setContentDescription(record.event.conflicted() ? "待核对" : "待同步");
        item.setContentDescription(record.label + (record.event.conflicted() ? "，有并发修改" : "") +
                (pending ? "，待同步" : ""));
    }

    // LedgerReview formats the payment and the optional local consumption time as yyyy-MM-dd HH:mm.
    private static String dayLabel(String time, boolean year) {
        int end = time.indexOf(' ');
        if (end < 0) return time;
        int start = year ? 0 : time.indexOf('-') + 1;
        return time.substring(start, end).replace('-', '/');
    }

    private static String clockLabel(String time) {
        return time.substring(time.indexOf(' ') + 1);
    }

    private static boolean sameDay(LedgerReview.Row a, LedgerReview.Row b) {
        return a.recordTime().regionMatches(0, b.recordTime(), 0, 10);
    }

    /** A date heading belongs to the first visible record of the day, never to a separate adapter item. */
    private final class SelectableRecord extends LinearLayout {
        final TextView date = style.text("", 12, style.muted);
        final CheckBox check = new CheckBox(getContext());
        final RecordCard card = new RecordCard(true);

        SelectableRecord() {
            super(ReviewPanel.this.getContext());
            setOrientation(VERTICAL);
            date.setTypeface(LedgerStyle.MEDIUM);
            date.setIncludeFontPadding(false);
            date.setGravity(Gravity.CENTER_VERTICAL);
            date.setMinimumHeight(dp(27));
            date.setBackground(style.rounded(style.soft, 0, 9));
            date.setPaddingRelative(dp(10), dp(4), dp(10), dp(4));
            if (android.os.Build.VERSION.SDK_INT >= 28) date.setAccessibilityHeading(true);
            LinearLayout.LayoutParams dateSize = new LinearLayout.LayoutParams(-1, -2);
            dateSize.topMargin = dp(9);
            addView(date, dateSize);
            LinearLayout line = new LinearLayout(getContext());
            line.setGravity(Gravity.CENTER_VERTICAL);
            check.setGravity(Gravity.CENTER);
            int target = dp(LedgerStyle.CONTROL_HEIGHT);
            line.addView(check, new LinearLayout.LayoutParams(target, target));
            line.addView(card, new LinearLayout.LayoutParams(0, -2, 1));
            addView(line, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    /** Keep ordinary rows in two columns. Move wide values below the metadata before either can clip. */
    private final class RecordCard extends FrameLayout {
        private final android.graphics.Paint linePaint = new android.graphics.Paint();
        final View statusDot;
        final TextView type, time, details, money, clock, receiptStatus;
        final LinearLayout receipt, columns, lead, right;
        final ImageView categoryIcon, thumbnail;
        final boolean grouped;
        boolean showRule = true;

        RecordCard(boolean grouped) {
            super(ReviewPanel.this.getContext());
            this.grouped = grouped;
            linePaint.setColor(style.divider);
            columns = new LinearLayout(getContext());
            columns.setBaselineAligned(false);
            columns.setGravity(Gravity.CENTER_VERTICAL);
            int gap = dp(grouped ? 12 : 10);
            columns.setPadding(0, gap, 0, gap);
            addView(columns, new FrameLayout.LayoutParams(-1, -2));
            lead = new LinearLayout(getContext());
            lead.setBaselineAligned(false);
            lead.setGravity(Gravity.CENTER_VERTICAL);
            // Bare line glyphs, without a second background inside the record list.
            categoryIcon = new ImageView(getContext());
            categoryIcon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            categoryIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams glyph = new LinearLayout.LayoutParams(dp(21), dp(21));
            glyph.setMarginEnd(dp(9));
            lead.addView(categoryIcon, glyph);
            LinearLayout left = column();
            type = style.text("", 14, style.ink);
            type.setTypeface(Typeface.DEFAULT_BOLD);
            type.setIncludeFontPadding(false);
            details = style.text("", 12, style.muted);
            details.setIncludeFontPadding(false);
            details.setPadding(0, dp(4), 0, 0);
            time = style.text("", 12, style.muted);
            time.setPadding(0, dp(3), 0, 0);
            time.setIncludeFontPadding(false);
            left.addView(type);
            left.addView(details);
            left.addView(time);
            left.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            lead.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
            columns.addView(lead, new LinearLayout.LayoutParams(0, -2, 1));

            right = new LinearLayout(getContext());
            right.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            right.setBaselineAligned(false);
            receipt = column();
            receipt.setGravity(Gravity.CENTER);
            receipt.setMinimumHeight(dp(44));
            receipt.setMinimumWidth(dp(44));
            LedgerStyle.pressFeedback(receipt);
            LinearLayout.LayoutParams receiptSize = new LinearLayout.LayoutParams(-2, -2);
            receiptSize.setMarginEnd(dp(5));
            right.addView(receipt, receiptSize);
            thumbnail = new ImageView(getContext());
            thumbnail.setBackground(style.rounded(style.stroke, 0, 8));
            thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumbnail.setClipToOutline(true);
            thumbnail.setForeground(style.rounded(Color.TRANSPARENT, style.stroke, 8));
            receipt.addView(thumbnail, new LinearLayout.LayoutParams(dp(36), dp(39)));
            receiptStatus = style.text("待同步", 11, style.muted);
            receiptStatus.setGravity(Gravity.CENTER);
            receipt.addView(receiptStatus, new LinearLayout.LayoutParams(-2, -2));

            LinearLayout values = column();
            money = style.text("", 15, style.title);
            money.setGravity(Gravity.END);
            money.setTypeface(Typeface.DEFAULT_BOLD);
            money.setIncludeFontPadding(false);
            money.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            values.addView(money, new LinearLayout.LayoutParams(-1, -2));
            clock = style.text("", 12, style.muted);
            clock.setGravity(Gravity.END);
            clock.setIncludeFontPadding(false);
            clock.setPadding(0, dp(4), 0, 0);
            clock.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            clock.setVisibility(grouped ? VISIBLE : GONE);
            values.addView(clock, new LinearLayout.LayoutParams(-1, -2));
            right.addView(values, new LinearLayout.LayoutParams(-2, -2));
            columns.addView(right, new LinearLayout.LayoutParams(-2, -2));
            statusDot = new View(getContext());
            statusDot.setId(R.id.ledger_pending_dot);
            statusDot.setBackground(style.rounded(style.pendingDot, 0, 4));
            statusDot.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout.LayoutParams dotSize = new FrameLayout.LayoutParams(dp(5), dp(5), Gravity.TOP | Gravity.END);
            dotSize.topMargin = dp(4);
            dotSize.setMarginEnd(dp(2));
            addView(statusDot, dotSize);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            LedgerStyle.pressFeedback(this);
        }

        void updateConsumption(LedgerReview.Row record) {
            time.setVisibility(record.consumption.isEmpty() ? GONE : VISIBLE);
            if (record.consumption.isEmpty()) return;
            boolean includeYear = !record.time.regionMatches(0, record.consumption, 0, 4);
            String state = ExpenseTime.at(record.event) > System.currentTimeMillis() ? "预付 " : "付款 ";
            time.setText(state + dayLabel(record.time, includeYear) + " " + clockLabel(record.time));
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            int desired = Math.max(dp(60), LedgerStyle.textWidth(money) + dp(3));
            if (receipt.getVisibility() == VISIBLE)
                desired += Math.max(dp(44), LedgerStyle.textWidth(receiptStatus)) + dp(5);
            int gap = dp(LedgerStyle.CONTROL_GAP);
            int minCopy = Math.max(dp(100), LedgerStyle.textWidth(type));
            boolean stacked = width < dp(30) + minCopy + gap + desired;
            columns.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams description = (LinearLayout.LayoutParams) lead.getLayoutParams();
            description.width = stacked ? -1 : 0;
            description.weight = stacked ? 0 : 1;
            description.setMarginEnd(stacked ? 0 : gap);
            LinearLayout.LayoutParams amount = (LinearLayout.LayoutParams) right.getLayoutParams();
            amount.width = stacked ? -1 : desired;
            amount.topMargin = stacked ? dp(3) : 0;
            super.onMeasure(widthSpec, heightSpec);
        }

        @Override protected void dispatchDraw(android.graphics.Canvas canvas) {
            super.dispatchDraw(canvas);
            if (showRule) canvas.drawRect(0, getHeight() - style.hairline(), getWidth(), getHeight(), linePaint);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                int radius = dp(RECORD_RADIUS);
                float dx = Math.max(0, radius - Math.min(event.getX(), getWidth() - event.getX()));
                float dy = Math.max(0, radius - Math.min(event.getY(), getHeight() - event.getY()));
                if (dx * dx + dy * dy > radius * radius) return false;
            }
            return super.onTouchEvent(event);
        }
    }

    private void bindRecord(RecordCard card, LedgerReview.Row record, boolean actionsEnabled) {
        ExpenseCategory category = "expense".equals(record.event.kind)
                ? ExpenseCategory.fromNote(record.note) : ExpenseCategory.OTHER;
        int iconRes;
        if (LedgerReview.CASH_FILTER.equals(record.filter)) iconRes = R.drawable.ic_ledger_cash_in;
        else if ("exchange".equals(record.filter)) iconRes = R.drawable.ic_ledger_cash_exchange;
        else if ("transfer".equals(record.filter)) iconRes = R.drawable.ic_ledger_cash_repayment;
        else iconRes = category.iconRes != 0 ? category.iconRes : R.drawable.ic_ledger_receipt;
        card.categoryIcon.setImageResource(iconRes);
        card.categoryIcon.setColorFilter(LedgerCharts.recordColor(getContext(), record.filter, category));
        card.type.setText(record.type + (category == ExpenseCategory.OTHER ? "" : " · " + category.label));
        card.updateConsumption(record);
        String recordTime = record.recordTime();
        card.clock.setText(clockLabel(recordTime));
        String amount = record.amount.replace(" + ", "\n+ ");
        if (!record.received.isEmpty()) amount += "\n→ " + record.received;
        card.money.setText(style.styledMoney(amount.replace(' ', '\u00a0'), .94f, .75f));
        String details = record.people;
        if ("expense".equals(record.event.kind) && details.endsWith(" 付款"))
            details = details.substring(0, details.length() - " 付款".length());
        String note = category == ExpenseCategory.OTHER ? record.note : ExpenseCategory.details(record.note);
        if (!note.isEmpty()) details += (details.isEmpty() ? "" : " · ") + note;
        if (!card.grouped)
            details += (details.isEmpty() ? "" : " · ") + dayLabel(recordTime, false) + " " + clockLabel(recordTime);
        if (!record.split.isEmpty()) details += "\n分摊 " + record.split;
        if (record.event.conflicted()) details += "\n修改冲突 · 待核对";
        card.details.setText(details);
        card.details.setVisibility(details.isEmpty() ? GONE : VISIBLE);
        card.receipt.setVisibility(record.receipt == null ? GONE : VISIBLE);
        card.thumbnail.setTag(null);
        boolean canViewReceipt = actionsEnabled && record.receipt != null;
        card.receipt.setOnClickListener(canViewReceipt ? view -> actions.openReceipt(record) : null);
        card.receipt.setClickable(canViewReceipt);
        card.receipt.setFocusable(canViewReceipt);
        if (record.receipt != null) {
            card.receiptStatus.setVisibility(record.receiptPending ? VISIBLE : GONE);
            card.receipt.setContentDescription(record.receipt.available ? "查看小票" : "小票待同步");
            actions.thumbnail(record, card.thumbnail);
        }
        card.setTag(record);
        boolean canEdit = actionsEnabled && LedgerRules.editable(record.event.kind);
        card.setOnClickListener(canEdit ? view -> actions.edit(record) : null);
        card.setClickable(canEdit);
        card.setFocusable(canEdit);
        card.setForeground(canEdit ? style.ripple(null, RECORD_RADIUS) : null);
        styleRecord(card, record);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView text(LinearLayout parent, String label, int size, int color) {
        TextView view = style.text(label, size, color);
        view.setPadding(0, dp(8), 0, dp(8));
        parent.addView(view, fullMargin());
        return view;
    }

    private LinearLayout.LayoutParams fullMargin() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(LedgerStyle.ITEM_GAP);
        return params;
    }

    private int dp(int value) { return style.dp(value); }
}
