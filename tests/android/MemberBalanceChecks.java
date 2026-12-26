package com.rideledger;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Trip;
import com.rideledger.TripReportView.MemberAmounts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Collections;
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
        BigInteger chart = review.chartAmounts("CNY", conversion).get(ExpenseCategory.TRANSPORT);
        LedgerReport.Entry transport = report.sections.stream().filter(section -> "消费分类".equals(section.title))
                .findFirst().get().entries.get(0);
        require("交通".equals(transport.label) && BigInteger.ONE.equals(chart)
                        && chart.equals(conversion.convertColumn(review.spentMinor).get("CNY"))
                        && chart.equals(conversion.convertColumn(transport.amountColumns.get(0).values).get("CNY")),
                "cash fractions were rounded before grouping currencies into a single expense category");
        require(BigInteger.ONE.equals(review.chartAmounts("EUR", null).get(ExpenseCategory.TRANSPORT)) &&
                        BigInteger.ONE.equals(review.chartAmounts("USD", null).get(ExpenseCategory.TRANSPORT)),
                "conversion changed category amounts in their original currencies");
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
