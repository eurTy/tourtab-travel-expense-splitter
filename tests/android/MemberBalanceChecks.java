package com.rideledger;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Trip;
import com.rideledger.TripReportView.MemberAmounts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class MemberBalanceChecks {
    private static final Map<String, String> QUOTES = Collections.singletonMap("USD", "0.125");

    static void run() throws Exception {
        Trip trip = trip("Lea", "Noah");
        Event first = shared(trip, 1, "CNY", 12000);
        Event repay = repayment(trip, "m2", "CNY", 1000);
        List<MemberAmounts> one = TripReportView.memberAmounts(report(trip, first, repay), null);
        net(one, "CNY", 5000, -5000);
        require(one.get(0).paid.get("CNY").intValueExact() == 12000
                && one.get(0).share.get("CNY").intValueExact() == 6000, "repayment changed expense bars");
        net(TripReportView.memberAmounts(report(trip, first, repayment(trip, "m2", "CNY", 6000)), null),
                "CNY", 0, 0);
        net(TripReportView.memberAmounts(report(trip, first, repayment(trip, "m2", "CNY", 7000)), null),
                "CNY", -1000, 1000);

        // Pamir 221: expenses cancel in CNY, leaving six dollars owed less ten yuan already paid.
        Event second = shared(trip, 2, "USD", 1200);
        Event personal = new Event("meal", trip.id, "expense", 3, money("CNY", 10700).put("payer", "m2")
                .put("mode", "personal").put("shares", trip.team.shares(10700, "m2", true)));
        Event custom = new Event("custom", trip.id, "expense", 4, money("CNY", 9000).put("payer", "m2")
                .put("mode", "custom").put("shares", new JSONObject().put("m1", 6000).put("m2", 3000)));
        LedgerReport both = report(trip, first, second, personal, custom, repay);
        List<MemberAmounts> raw = TripReportView.memberAmounts(both, null);
        net(raw, "CNY", -1000, 1000);
        net(raw, "USD", 600, -600);
        CurrencyConversion fx = new CurrencyConversion("CNY", QUOTES);
        net(TripReportView.memberAmounts(both, fx), "CNY", 3800, -3800);
        debt(both, QUOTES, "Noah", "Lea", "38.00 CNY");
        require(TripReportView.completeConversion(new CurrencyConversion("CNY", Collections.emptyMap()),
                TripReportView.collectCurrencies(both)) == null, "partial conversion accepted");

        Event join = new Event("later", trip.id, "member_policy", 6,
                new JSONObject().put("target", "m2").put("mode", "from_time").put("effectiveAt", second.at));
        LedgerReport late = report(trip, first, second, personal, custom, repay, join);
        net(TripReportView.memberAmounts(late, null), "CNY", -7000, 7000);
        net(TripReportView.memberAmounts(late, fx), "CNY", -2200, 2200);
        debt(late, QUOTES, "Lea", "Noah", "22.00 CNY");

        // The report should count only visible shared rows inside the selected interval.
        Event selective = new Event("skip", trip.id, "member_policy", 7,
                new JSONObject().put("target", "m2").put("mode", "from_time").put("effectiveAt", second.at)
                        .put("firstId", second.id).put("excluded", new JSONArray()
                                .put(first.id).put(second.id).put(personal.id).put(custom.id).put("deleted")));
        LedgerReport excluded = report(trip, first, second, personal, custom, repay, join, selective);
        require(TripReportView.activeExclusions(excluded, excluded.memberPolicies.get("m2")) == 1,
                "report counted ineligible or missing expenses in the exclusion caption");
        net(TripReportView.memberAmounts(excluded, fx), "CNY", -7000, 7000);
        debt(excluded, QUOTES, "Lea", "Noah", "70.00 CNY");

        Trip three = trip("Lea", "Noah", "Iris");
        LedgerReport transfer = report(three, repayment(three, "m3", "USD", 100));
        List<MemberAmounts> only = TripReportView.memberAmounts(transfer, null);
        require(only.size() == 2 && only.get(1).entry.memberIndex == 2, "transfer-only member omitted or reindexed");
        net(only, "USD", -100, 100);
        net(TripReportView.memberAmounts(transfer, fx), "CNY", -800, 800);
        List<MemberAmounts> mixed = TripReportView.memberAmounts(
                report(three, shared(three, 1, "CNY", 300), repayment(three, "m3", "USD", 100)), null);
        net(mixed, "CNY", 200, -100, -100);
        require(mixed.get(2).currencies.contains("USD"), "repayment in a separate currency hidden");

        // Two half-cent debtors must not both pay a whole cent. Tie breaks by seat order.
        LedgerReport cents = report(three, shared(three, 1, "USD", 3));
        Map<String, String> half = Collections.singletonMap("USD", "2");
        net(TripReportView.memberAmounts(cents, new CurrencyConversion("CNY", half)), "CNY", 1, -1, 0);
        debt(cents, half, "Noah", "Lea", "0.01 CNY");
        net(TripReportView.memberAmounts(cents, null), "USD", 2, -1, -1);
        checkCategoryRounding(trip);
        checkLegacyRepayment();
    }

    private static void checkLegacyRepayment() throws Exception {
        Trip trip = new Trip("old", "旧账本", "甲", "乙", "", "a");
        Event expense = new Event("old-shared", trip.id, "expense", 1,
                money("USD", 1200).put("payer", "a").put("shareA", 5000));
        Event transfer = new Event("old-transfer", trip.id, "transfer", 2,
                money("USD", 250).put("from", "b"));
        LedgerReport report = report(trip, expense, transfer);
        net(TripReportView.memberAmounts(report, null), "USD", 350, -350);
        debt(report, QUOTES, "乙", "甲", "28.00 CNY");
        List<LedgerReport.Entry> entries = report.sections.stream().filter(section -> "当前结算".equals(section.title))
                .findFirst().get().entries;
        require(entries.size() == 1 && "乙 → 甲".equals(entries.get(0).label) &&
                "3.50 USD".equals(entries.get(0).value), "legacy report duplicated or reversed the remaining debt");
    }

    private static void checkCategoryRounding(Trip trip) throws Exception {
        Event bus = shared(trip, 10, "USD", 1);
        Event train = shared(trip, 11, "EUR", 1);
        bus.data.put("note", "【交通】 巴士");
        train.data.put("note", "【交通】 火车");
        LedgerStore.Snapshot snapshot = new LedgerStore.Snapshot(trip, Arrays.asList(bus, train));
        LedgerReview review = new LedgerReview(trip, snapshot.totals());
        LedgerReport report = LedgerReport.from(snapshot);
        Map<String, String> rates = new java.util.HashMap<>();
        rates.put("USD", "2");
        rates.put("EUR", "2");
        CurrencyConversion conversion = new CurrencyConversion("CNY", rates);
        LedgerReport.Entry transport = report.sections.stream().filter(section -> "消费分类".equals(section.title))
                .findFirst().get().entries.get(0);
        require("交通".equals(transport.label)
                        && BigInteger.ONE.equals(conversion.convertColumn(review.spentMinor).get("CNY"))
                        && BigInteger.ONE.equals(conversion.convertColumn(transport.amountColumns.get(0).values).get("CNY")),
                "cash fractions were rounded before grouping currencies into a single expense category");
        require(review.chartAmounts("CNY").isEmpty()
                        && BigInteger.ONE.equals(review.chartAmounts("EUR").get(ExpenseCategory.TRANSPORT))
                        && BigInteger.ONE.equals(review.chartAmounts("USD").get(ExpenseCategory.TRANSPORT)),
                "conversion changed category amounts in their original currencies");
    }

    static void checkOriginalCurrencyCharts() throws Exception {
        Trip trip = trip("Lea", "Noah");
        Event bus = shared(trip, 1, "CNY", 7400);
        Event stay = shared(trip, 2, "CNY", 69400);
        Event meal = shared(trip, 3, "CNY", 6900);
        Event dollars = shared(trip, 4, "USD", 1000);
        bus.data.put("note", "【交通】 大巴");
        stay.data.put("note", "【住宿】");
        meal.data.put("note", "【餐食】");
        Event cash = new Event("cash", trip.id, "topup", 5, money("KWD", 5000).put("person", "m1"));
        LedgerReview review = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Arrays.asList(bus, stay, meal, dollars, cash)).totals());
        Map<ExpenseCategory, BigInteger> yuan = review.chartAmounts("CNY");
        require(yuan.size() == 3 && !yuan.containsKey(ExpenseCategory.OTHER)
                        && "9%".equals(LedgerPercentages.labels(yuan, review.spentMinor.get("CNY")).get(ExpenseCategory.TRANSPORT))
                        && BigInteger.valueOf(83700).equals(review.spentMinor.get("CNY"))
                        && review.chartAmounts("USD").equals(Collections.singletonMap(ExpenseCategory.OTHER, BigInteger.valueOf(1000)))
                        && review.chartAmounts("KWD").isEmpty(), "foreign payment or cash entered the CNY chart");
        LedgerCurrencyRates.Config config = LedgerCurrencyRates.resolve(review.rates, review.spentMinor.keySet());
        require(config.conversion != null && config.conversion.convertColumn(review.spentMinor).size() == 1,
                "cash-only currency disabled the spending equivalent");

        JSONObject payments = new JSONObject().put("m1", money("JPY", 452)).put("m2", money("KWD", 1250));
        JSONObject shares = new JSONObject().put("JPY", trip.team.shares(452, "m1", false))
                .put("KWD", trip.team.shares(1250, "m1", false));
        Event water = new Event("water", trip.id, "expense", 6, money("JPY", 452).put("mode", "shared")
                .put("payments", payments).put("shares", shares).put("note", "【补给】 饮用水"));
        LedgerReview mixed = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Arrays.asList(water, dollars, repayment(trip, "m2", "USD", 100))).totals());
        require("452 JPY".equals(Money.format(mixed.chartAmounts("JPY").get(ExpenseCategory.SUPPLIES), "JPY"))
                        && "1.250 KWD".equals(Money.format(mixed.chartAmounts("KWD").get(ExpenseCategory.SUPPLIES), "KWD"))
                        && mixed.chartAmounts("USD").equals(review.chartAmounts("USD"))
                        && LedgerCurrencyRates.resolve(mixed.rates, mixed.spentMinor.keySet()).conversion == null,
                "mixed-payer supplies lost precision or were partially converted without a quote");
        checkCashRemainingRatio(trip);
        checkCashInflows(trip);
        checkPercentages(trip);
    }

    private static void checkCashRemainingRatio(Trip trip) throws Exception {
        Event funds = new Event("funds", trip.id, "topup", 1, money("CNY", 13200).put("person", "m1"));
        Event debit = new Event("debit", trip.id, "expense", 2, money("CNY", 3200).put("payer", "m2")
                .put("mode", "personal").put("shares", trip.team.shares(3200, "m2", true)));
        Event first = new Event("one", trip.id, "topup", 3, money("USD", 120000).put("person", "m1"));
        Event second = new Event("two", trip.id, "topup", 4, money("USD", 600).put("person", "m2"));
        Event edit = new Event("edit", trip.id, "edit", 5, new JSONObject().put("target", first.id).put("kind", "topup")
                .put("revision", 1).put("parts", LedgerRevisions.FINANCIAL).put("parents", new JSONArray())
                .put("record", money("USD", 100000).put("person", "m1")));
        Event delete = new Event("delete", trip.id, "delete", 6, new JSONObject().put("target", second.id));
        LedgerReview cash = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Arrays.asList(funds, debit, first, second, edit, delete, shared(trip, 7, "USD", 50000))).totals());
        require(cash.cashTotal.get("CNY").equals(BigInteger.valueOf(10000))
                        && "-32.00 CNY".equals(Money.format(cash.balances.get(1).amounts.get("CNY"), "CNY"))
                        && BigInteger.valueOf(13200).equals(cash.cashDeposits.get("CNY")), "negative member cash lost");
        LedgerReview.Balance lea = cash.balances.get(0);
        require(BigInteger.valueOf(100000).equals(cash.cashDeposits.get("USD"))
                        && BigInteger.valueOf(100000).equals(lea.deposits.get("USD"))
                        && cash.balances.get(1).deposits.getOrDefault("USD", BigInteger.ZERO).signum() == 0
                        && cash.cashInflows.equals(cash.cashDeposits) && lea.inflows.equals(lea.deposits)
                        && LedgerReview.cashRemainingRatio(lea.inflows.get("USD"), lea.amounts.get("USD")) == .5f,
                "edited or deleted deposit skewed the per-currency remaining balance");
        Event opening = new Event("opening", trip.id, "opening", 1, money("CNY", 500000).put("person", "m1"));
        LedgerReview remaining = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Arrays.asList(opening, shared(trip, 2, "CNY", 101100))).totals());
        LedgerReview.Balance member = remaining.balances.get(0);
        require(BigInteger.valueOf(398900).equals(remaining.cashTotal.get("CNY"))
                        && LedgerReview.cashRemainingRatio(remaining.cashInflows.get("CNY"), remaining.cashTotal.get("CNY")) == .7978f
                        && LedgerReview.cashRemainingRatio(member.inflows.get("CNY"), member.amounts.get("CNY")) == .7978f
                        && LedgerReview.cashRemainingRatio(BigInteger.valueOf(500000), BigInteger.valueOf(101100)) == .2022f,
                "team and member bars must fill for 3989 remaining out of 5000, not the 1011 spent");
        LedgerReview deficit = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Collections.singletonList(debit)).totals());
        require("-32.00 CNY".equals(Money.format(deficit.cashTotal.get("CNY"), "CNY"))
                        && LedgerReview.cashRemainingRatio(BigInteger.ZERO, deficit.cashTotal.get("CNY")) == -1f,
                "team deficit was lost");
        require(LedgerReview.cashRemainingRatio(BigInteger.TEN, BigInteger.TEN) == 1f
                        && LedgerReview.cashRemainingRatio(BigInteger.TEN, BigInteger.ONE) == .1f
                        && LedgerReview.cashRemainingRatio(BigInteger.TEN, BigInteger.ZERO) == 0f
                        && LedgerReview.cashRemainingRatio(BigInteger.ZERO, BigInteger.ZERO) == -1f
                        && LedgerReview.cashRemainingRatio(BigInteger.ONE, BigInteger.TEN) == -1f
                        && LedgerReview.cashRemainingRatio(BigInteger.ONE, BigInteger.ONE.negate()) == -1f,
                "cash bars must show the remaining fraction and reject incomparable balances");
    }

    private static void checkCashInflows(Trip trip) throws Exception {
        Event opening = new Event("open", trip.id, "opening", 1, money("CNY", 500000).put("person", "m1"));
        Event exchange = new Event("fx", trip.id, "exchange", 2, new JSONObject().put("person", "m1")
                .put("fromCurrency", "CNY").put("fromAmount", 70000).put("toCurrency", "USD").put("toAmount", 10000));
        Event expense = shared(trip, 3, "USD", 2500);
        Event repayment = new Event("paid", trip.id, "transfer", 4, money("USD", 2500)
                .put("from", "m1").put("to", "m2"));
        LedgerReview cash = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Arrays.asList(opening, exchange, expense, repayment)).totals());
        LedgerReview.Balance payer = cash.balances.get(0), recipient = cash.balances.get(1);
        require(!cash.cashDeposits.containsKey("USD") && !payer.deposits.containsKey("USD")
                        && !recipient.deposits.containsKey("USD")
                        && BigInteger.valueOf(10000).equals(cash.cashInflows.get("USD"))
                        && LedgerReview.cashRemainingRatio(cash.cashInflows.get("USD"), cash.cashTotal.get("USD")) == .75f
                        && LedgerReview.cashRemainingRatio(cash.cashInflows.get("CNY"), cash.cashTotal.get("CNY")) == .86f,
                "exchange must credit the acquired currency and debit the original currency without counting repayments twice");
        require(LedgerReview.cashRemainingRatio(payer.inflows.get("USD"), payer.amounts.get("USD")) == .5f
                        && BigInteger.valueOf(2500).equals(recipient.inflows.get("USD"))
                        && LedgerReview.cashRemainingRatio(recipient.inflows.get("USD"), recipient.amounts.get("USD")) == 1f,
                "cash bars must credit only the repayment recipient");

        Event topup = new Event("add", trip.id, "topup", 5, money("USD", 2500).put("person", "m2"));
        Event deleted = new Event("undo", trip.id, "delete", 6, new JSONObject().put("target", repayment.id));
        LedgerReview mixed = new LedgerReview(trip, new LedgerStore.Snapshot(trip,
                Arrays.asList(opening, exchange, expense, repayment, topup, deleted)).totals());
        require(BigInteger.valueOf(2500).equals(mixed.cashDeposits.get("USD"))
                        && BigInteger.valueOf(2500).equals(mixed.balances.get(1).inflows.get("USD"))
                        && LedgerReview.cashRemainingRatio(mixed.cashInflows.get("USD"), mixed.cashTotal.get("USD")) == .8f,
                "mixed exchange and deposit inflows retained a deleted repayment");

        Trip legacy = new Trip("legacy", "旧旅行", "甲", "乙", "", "a");
        Event returned = new Event("returned", legacy.id, "transfer", 1, money("JPY", 300).put("from", "b"));
        LedgerReview old = new LedgerReview(legacy, new LedgerStore.Snapshot(legacy,
                Collections.singletonList(returned)).totals());
        require(old.cashInflows.isEmpty() && old.balances.get(1).inflows.isEmpty()
                        && BigInteger.valueOf(300).equals(old.balances.get(0).inflows.get("JPY")),
                "legacy two-person repayments must credit the other person only");
    }

    private static void checkPercentages(Trip trip) throws Exception {
        Map<Integer, BigInteger> parts = new LinkedHashMap<>();
        parts.put(0, BigInteger.ZERO);
        parts.put(1, BigInteger.ZERO);
        require(LedgerPercentages.labels(parts, BigInteger.ZERO).isEmpty(), "undefined zero total");
        parts.put(1, BigInteger.ONE);
        require(new ArrayList<>(LedgerPercentages.labels(parts, BigInteger.ONE).values())
                .equals(Arrays.asList("0%", "100%")), "zero seat received a share");
        parts.put(0, BigInteger.ONE);
        require(LedgerPercentages.labels(parts, BigInteger.ONE).isEmpty(), "FX member rounding inflated shares");
        parts.put(1, BigInteger.valueOf(999));
        require(new ArrayList<>(LedgerPercentages.labels(parts, BigInteger.valueOf(1000)).values())
                .equals(Arrays.asList("<1%", ">99%")), "minor categories should not read as 0% or 100%");
        BigInteger unit = BigInteger.TEN.pow(40);
        parts.put(0, unit.multiply(BigInteger.valueOf(5)).subtract(BigInteger.ONE));
        parts.put(1, unit.multiply(BigInteger.valueOf(3)).add(BigInteger.ONE));
        require(new ArrayList<>(LedgerPercentages.labels(parts, unit.multiply(BigInteger.valueOf(8))).values())
                .equals(Arrays.asList("62%", "38%")), "lost the one-unit difference in a large remainder");

        Event bus = shared(trip, 5, "JPY", 1);
        Event room = shared(trip, 6, "JPY", 1);
        Event meal = shared(trip, 7, "JPY", 1);
        bus.data.put("note", "【交通】");
        room.data.put("note", "【住宿】");
        meal.data.put("note", "【餐食】");
        LedgerStore.Snapshot snapshot = new LedgerStore.Snapshot(trip, Arrays.asList(bus, room, meal));
        LedgerReview review = new LedgerReview(trip, snapshot.totals());
        BigInteger total = review.spentMinor.get("JPY");
        Map<ExpenseCategory, String> ring = LedgerPercentages.labels(review.chartAmounts("JPY"), total);
        require(new ArrayList<>(ring.values()).equals(Arrays.asList("34%", "33%", "33%")), "thirds rounded to 99%");
        LedgerReport.Section categories = LedgerReport.from(snapshot).sections.stream()
                .filter(s -> "消费分类".equals(s.title)).findFirst().get();
        Map<String, String> report = LedgerPercentages.labels(TripReportView.ratioAmounts(categories, "JPY"), total);
        ring.forEach((category, value) -> require(value.equals(report.get(category.label)), "ring and report differ"));
    }

    private static Trip trip(String... names) throws Exception {
        String id = UUID.randomUUID().toString();
        String key = Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        Team team = new Team(id, UUID.randomUUID().toString(), key, Arrays.asList(names));
        return new Trip(id, "Pamir 221", "", "", "", "m1", team);
    }

    private static Event shared(Trip trip, int at, String currency, long cents) throws Exception {
        return new Event("expense" + at, trip.id, "expense", at, money(currency, cents).put("payer", "m1")
                .put("mode", "shared").put("shares", trip.team.shares(cents, "m1", false)));
    }

    private static Event repayment(Trip trip, String from, String currency, long cents) throws Exception {
        return new Event("repayment", trip.id, "transfer", 5, money(currency, cents).put("from", from).put("to", "m1"));
    }

    private static JSONObject money(String currency, long cents) throws Exception {
        return new JSONObject().put("currency", currency).put("amount", cents);
    }

    private static LedgerReport report(Trip trip, Event... events) {
        return LedgerReport.from(new LedgerStore.Snapshot(trip, Arrays.asList(events)));
    }

    private static void net(List<MemberAmounts> members, String currency, long... expected) {
        require(members.size() == expected.length, "wrong member count");
        for (int i = 0; i < expected.length; i++) {
            MemberAmounts row = members.get(i);
            require(row.currencies.contains(currency)
                    && row.net.getOrDefault(currency, BigInteger.ZERO).equals(BigInteger.valueOf(expected[i])),
                    row.entry.label + " expected " + expected[i] + " " + currency + " minor units, got " + row.net);
        }
    }

    private static void debt(LedgerReport report, Map<String, String> quotes, String payer, String recipient, String amount) {
        List<LedgerSettlement.Debt> debts = report.settlement.convert("CNY", quotes);
        require(debts.size() == 1 && debts.get(0).payer.equals(payer) && debts.get(0).recipient.equals(recipient)
                        && debts.get(0).amounts.equals(Collections.singletonList(amount)), "transfer plan differs from badges");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
