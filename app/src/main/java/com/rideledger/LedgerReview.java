package com.rideledger;

import org.json.JSONObject;
import java.math.BigInteger;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Display snapshot derived from one trip and its ledger totals. No Android views or database handles. */
final class LedgerReview {
    static final String CASH_FILTER = "cash", CASH_LABEL = "现金入账";

    static final class Balance {
        final int seatIndex;
        final String name;
        final Map<String, BigInteger> amounts;
        final Map<String, BigInteger> deposits;
        final Map<String, BigInteger> inflows;

        Balance(int seatIndex, String name, Map<String, BigInteger> amounts,
                Map<String, BigInteger> deposits, Map<String, BigInteger> inflows) {
            this.seatIndex = seatIndex;
            this.name = name;
            this.amounts = Collections.unmodifiableMap(amounts);
            this.deposits = Collections.unmodifiableMap(deposits);
            this.inflows = Collections.unmodifiableMap(inflows);
        }
    }

    static final class Row {
        final LedgerStore.Event event;
        final String id, filter, label;
        final String time, consumption, type, people, amount, received, split, note;
        final long localRow;
        final LedgerReceipts.Entry receipt;
        final boolean receiptPending;
        final Map<String, LedgerTotals.MemberPolicy> memberPolicies;

        Row(LedgerStore.Event event, String filter, String time, String type, String people,
            String amount, String received, String split, String note, String exportLine,
            LedgerReceipts.Entry receipt, boolean receiptPending, Map<String, LedgerTotals.MemberPolicy> memberPolicies) {
            this.event = event;
            id = event.id;
            this.filter = filter;
            this.time = time;
            consumption = ExpenseTime.selected(event.data) > 0
                    ? ExpenseTime.format(ExpenseTime.at(event), ExpenseTime.zone(event.data)) : "";
            this.type = type;
            this.people = people;
            this.amount = amount;
            this.received = received;
            this.split = split;
            this.note = note;
            this.receipt = receipt;
            this.receiptPending = receiptPending;
            this.memberPolicies = memberPolicies;
            localRow = event.localRow;
            label = (consumption.isEmpty() ? time : "消费 " + consumption + " · 付款 " + time)
                    + "  " + exportLine + (split.isEmpty() ? "" : "\n分摊：" + split) +
                    (note.isEmpty() ? "" : "\n" + ExpenseCategory.visibleNote(note));
        }

        String recordTime() {
            return consumption.isEmpty() ? time : consumption;
        }

        // A manual edit should start from what people actually owe, including
        // when the selected conflict version has a different consumption time.
        JSONObject manualShares() throws org.json.JSONException {
            JSONObject shares = event.data.optJSONObject("shares");
            return shares == null ? null : LedgerTotals.projectSharesObject(event, shares, false, memberPolicies);
        }
    }

    static boolean projected(List<Row> records) {
        long now = System.currentTimeMillis();
        for (Row row : records) {
            if (!row.consumption.isEmpty() && ExpenseTime.at(row.event) > now
                    && "shared".equals(row.filter) && !"custom".equals(row.event.data.optString("mode"))) return true;
        }
        return false;
    }

    String settlementSummary() {
        boolean estimate = projected(records);
        if (settlement.isEmpty()) return estimate ? " · 预计结清" : " · 已结清";
        return (estimate ? " · 预计 " : " · ") + settlement.size() + " 笔待结算";
    }

    final TripRates rates;
    final LedgerSettlement settlementAmounts;
    final List<LedgerSettlement.Debt> settlement;
    final boolean hasSpending, incomplete, financialConflict;
    final Map<String, BigInteger> spentMinor;
    final Map<ExpenseCategory, Map<String, BigInteger>> categoryTotals;
    final Map<String, BigInteger> cashTotal;
    final Map<String, BigInteger> cashDeposits;
    final Map<String, BigInteger> cashInflows;
    final List<Balance> balances;
    final List<Row> records;
    final boolean hasReceipts;
    final int pendingReceipts;

    LedgerReview(LedgerStore.Trip trip, LedgerStore.Summary summary) {
        this(trip, summary, Collections.emptyList());
    }

    LedgerReview(LedgerStore.Trip trip, LedgerStore.Summary summary, List<LedgerReceipts.Entry> receipts) {
        rates = summary.rates;
        settlementAmounts = new LedgerSettlement(trip, summary);
        settlement = settlementAmounts.byCurrency();
        incomplete = summary.incomplete;
        Map<String, Map<String, BigInteger>> depositsByMember = new HashMap<>();
        Map<String, BigInteger> depositsByCurrency = new TreeMap<>();
        Map<String, Map<String, BigInteger>> inflowsByMember = new HashMap<>();
        Map<String, BigInteger> inflowsByCurrency = new TreeMap<>();
        List<Row> recordRows = new ArrayList<>();
        Map<String, LedgerReceipts.Entry> byExpense = new HashMap<>();
        for (LedgerReceipts.Entry receipt : receipts)
            if (!receipt.digest.isEmpty()) byExpense.put(receipt.eventId, receipt);
        boolean includesReceipts = false, conflicts = false;
        int pendingImages = 0;
        Map<ExpenseCategory, Map<String, BigInteger>> categories = new EnumMap<>(ExpenseCategory.class);
        Map<String, LedgerTotals.MemberPolicy> policies = Collections.unmodifiableMap(summary.memberPolicies);
        SimpleDateFormat clock = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
        for (LedgerStore.Event event : summary.visible) {
            boolean shared = "expense".equals(event.kind) && !"personal".equals(event.data.optString("mode"));
            String filter = event.kind;
            if (shared) filter = "shared";
            boolean deposit = "opening".equals(filter) || "topup".equals(filter);
            boolean exchange = "exchange".equals(filter), repayment = "transfer".equals(filter);
            if (deposit || exchange || repayment) {
                JSONObject data = event.data;
                String currency = data.optString(exchange ? "toCurrency" : "currency");
                BigInteger amount = BigInteger.valueOf(data.optLong(exchange ? "toAmount" : "amount"));
                String member = repayment ? repaymentRecipient(trip, data) : data.optString("person");
                if (deposit) {
                    // Preserve the narrower opening + top-up definition used by the funding report.
                    filter = CASH_FILTER;
                    depositsByMember.computeIfAbsent(member, key -> new TreeMap<>())
                            .merge(currency, amount, BigInteger::add);
                    depositsByCurrency.merge(currency, amount, BigInteger::add);
                }
                inflowsByMember.computeIfAbsent(member, key -> new TreeMap<>())
                        .merge(currency, amount, BigInteger::add);
                // A repayment credits the recipient but adds no new cash to the team.
                if (!repayment) inflowsByCurrency.merge(currency, amount, BigInteger::add);
            }
            LedgerReceipts.Entry receipt = byExpense.get(event.id);
            boolean pending = receipt != null && (!receipt.available || receipt.confirmed < trip.people() - 1);
            if (pending) pendingImages++;
            recordRows.add(describe(trip, event, filter, clock, receipt, pending, categories, policies));
            includesReceipts |= receipt != null;
            conflicts |= !event.financialOptions.isEmpty();
        }
        // Only sort the display snapshot. The ledger and the sync cursor keep their original order.
        recordRows.sort((a, b) -> ExpenseTime.NEWEST_FIRST.compare(a.event, b.event));
        records = Collections.unmodifiableList(recordRows);
        cashDeposits = Collections.unmodifiableMap(depositsByCurrency);
        cashInflows = Collections.unmodifiableMap(inflowsByCurrency);
        List<Balance> balanceRows = new ArrayList<>();
        Map<String, BigInteger> totalByCurrency = new TreeMap<>();
        for (int i = 0; i < trip.people(); i++) {
            String member = trip.member(i);
            Map<String, Long> cash = trip.team == null ? (i == 0 ? summary.cashA : summary.cashB)
                    : summary.teamCash.getOrDefault(member, Collections.emptyMap());
            if (trip.team != null && !trip.seatNames.containsKey(member) && cash.isEmpty()) continue;
            String name = trip.nameOf(member) + (member.equals(trip.localPerson) ? "（我）" : "");
            Map<String, BigInteger> amounts = new TreeMap<>();
            cash.forEach((code, minor) -> {
                BigInteger value = BigInteger.valueOf(minor);
                amounts.put(code, value);
                totalByCurrency.merge(code, value, BigInteger::add);
            });
            balanceRows.add(new Balance(i, name, amounts,
                    depositsByMember.getOrDefault(member, Collections.emptyMap()),
                    inflowsByMember.getOrDefault(member, Collections.emptyMap())));
        }
        cashTotal = Collections.unmodifiableMap(totalByCurrency);
        balances = Collections.unmodifiableList(balanceRows);

        Map<String, BigInteger> spent = new TreeMap<>();
        for (Map<String, BigInteger> amounts : categories.values())
            amounts.forEach((code, amount) -> spent.merge(code, amount, BigInteger::add));
        spentMinor = Collections.unmodifiableMap(spent);
        hasSpending = !spentMinor.isEmpty();
        categories.replaceAll((category, amounts) -> Collections.unmodifiableMap(amounts));
        categoryTotals = Collections.unmodifiableMap(categories);
        financialConflict = conflicts;
        hasReceipts = includesReceipts;
        pendingReceipts = pendingImages;
    }

    // Only actual payments in this currency belong in its ring, even when quotes exist.
    Map<ExpenseCategory, BigInteger> chartAmounts(String currency) {
        Map<ExpenseCategory, BigInteger> values = new EnumMap<>(ExpenseCategory.class);
        categoryTotals.forEach((category, amounts) -> {
            BigInteger value = amounts.get(currency);
            if (value != null && value.signum() > 0) values.put(category, value);
        });
        return values;
    }

    private static String repaymentRecipient(LedgerStore.Trip trip, JSONObject data) {
        if (trip.team == null) return "a".equals(data.optString("from")) ? "b" : "a";
        return data.optString("to");
    }

    /** Fraction of this account's same-currency inflows still on hand, or -1 when undefined. */
    static float cashRemainingRatio(BigInteger inflows, BigInteger balance) {
        if (inflows.signum() <= 0 || balance.signum() < 0 || balance.compareTo(inflows) > 0) return -1f;
        return (float) (balance.doubleValue() / inflows.doubleValue());
    }

    static Row withFields(LedgerStore.Trip trip, Row source, JSONObject fields) {
        LedgerStore.Event event = source.event;
        return describe(trip, new LedgerStore.Event(event.id, event.tripId, event.kind, event.at, fields, event.localRow),
                source.filter, new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA), source.receipt, source.receiptPending,
                null, source.memberPolicies);
    }

    private static Row describe(LedgerStore.Trip trip, LedgerStore.Event event, String filter, SimpleDateFormat clock,
                                LedgerReceipts.Entry receipt, boolean receiptPending,
                                Map<ExpenseCategory, Map<String, BigInteger>> categories,
                                Map<String, LedgerTotals.MemberPolicy> policies) {
        JSONObject d = event.data;
        String time = clock.format(new Date(event.at));
        String note = d.optString("note", "");
        String type, people = "", amount = "", received = "", split = "", export;
        try {
            switch (event.kind) {
                case "opening": case "topup":
                    type = CASH_LABEL;
                    people = trip.nameOf(d.getString("person"));
                    amount = "+" + Money.format(d.getLong("amount"), d.getString("currency"));
                    export = people + " " + type + " " + amount;
                    break;
                case "expense": {
                    String mode = d.optString("mode");
                    String code = d.getString("currency");
                    ExpensePayments payments = ExpensePayments.read(d);
                    if (categories != null) {
                        Map<String, BigInteger> amounts = categories.computeIfAbsent(
                                ExpenseCategory.fromNote(note), ignored -> new TreeMap<>());
                        payments.totalsByCurrency().forEach((currency, minor) ->
                                amounts.merge(currency, BigInteger.valueOf(minor), BigInteger::add));
                    }
                    type = expenseType(mode, payments.isMultiple());
                    amount = payments.isMultiCurrency() ? payments.formattedTotal() : Money.format(d.getLong("amount"), code);
                    if (payments.isMultiple()) {
                        List<String> paid = new ArrayList<>();
                        for (int i = 0; i < trip.people(); i++) {
                            String member = trip.member(i);
                            long value = payments.minor(member);
                            if (value > 0) {
                                String mCur = payments.currencyOf(member, code);
                                String txt = Money.amountText(value, mCur) + (payments.isMultiCurrency() ? " " + mCur : "");
                                paid.add(trip.nameOf(member) + " " + txt);
                            }
                        }
                        people = "实付 " + String.join(" · ", paid);
                        export = type + " " + amount + " · " + people;
                    } else {
                        String payer = trip.nameOf(d.getString("payer"));
                        people = payer + " 付款";
                        export = payer + " 支付 " + amount +
                                ("personal".equals(mode) ? " · 个人" : "custom".equals(mode) ? " · 自定义分摊" : " · 共同");
                    }
                    if ("custom".equals(mode)) {
                        JSONObject shares = d.getJSONObject("shares");
                        List<String> parts = new ArrayList<>();
                        for (int i = 0; i < trip.people(); i++) {
                            String member = trip.member(i);
                            parts.add(trip.nameOf(member) + " " + Money.amountText(shares.optLong(member), code));
                        }
                        split = String.join(" · ", parts);
                    }
                    break;
                }
                case "transfer": {
                    String from = trip.nameOf(d.getString("from"));
                    String to = trip.nameOf(d.getString("to"));
                    type = "还款";
                    people = from + " → " + to;
                    amount = Money.format(d.getLong("amount"), d.getString("currency"));
                    export = from + " 还款 给 " + to + " " + amount;
                    break;
                }
                case "exchange":
                    type = "换汇";
                    people = trip.nameOf(d.getString("person"));
                    amount = Money.format(d.getLong("fromAmount"), d.getString("fromCurrency"));
                    received = Money.format(d.getLong("toAmount"), d.getString("toCurrency"));
                    export = people + " " + type + " " + amount + " → " + received;
                    break;
                default: type = export = "未知记录";
            }
        } catch (Exception e) {
            type = export = "记录有误";
            people = amount = received = split = "";
        }
        return new Row(event, filter, time, type, people, amount, received, split, note, export, receipt, receiptPending, policies);
    }

    static String expenseType(String mode, boolean multiple) {
        if ("personal".equals(mode)) return multiple ? "各自承担" : "个人支出";
        return "custom".equals(mode) ? "自定义分摊" : "共同支出";
    }

}
