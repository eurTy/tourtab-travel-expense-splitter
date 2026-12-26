package com.rideledger;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Snapshot;
import com.rideledger.LedgerStore.Summary;
import com.rideledger.LedgerStore.Trip;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.StringWriter;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** All outputs must consume the same immutable expense, revision and participation rule. */
final class PolicyAccountingChecks {
    static void run() throws Exception {
        boundaryAndCorrections();
        multiplePayersAndCurrencies();
        departuresAndReturns();
        lateExpensesWithoutParticipants();
    }

    private static void lateExpensesWithoutParticipants() throws Exception {
        Trip trip = team("Lea", "Noah");
        Event notJoined = policy(trip, "future", "m1", 300, "after_join", 300);
        Event away = policy(trip, "away", "m2", 100, "all_history", 0);
        away.data.put("pauses", new JSONArray().put(100));
        Event original = event(trip, "bus", "expense", 120, money("CNY", 301).put("mode", "personal")
                .put("payer", "m1").put("shares", trip.team.shares(301, "m1", true)));
        Event revised = event(trip, "revision", "edit", 420, new JSONObject().put("kind", "expense")
                .put("target", "bus").put("revision", 1).put("record", shared(trip, 301).put("note", "bus")));
        Event both = event(trip, "both", "expense", 125, money("CNY", 400).put("mode", "shared")
                .put("payments", new JSONObject().put("m1", 110).put("m2", 290))
                .put("shares", trip.team.shares(400, "m1", false)).put("note", "both"));
        Event mixed = event(trip, "mixed", "expense", 140, money("CNY", 501).put("mode", "shared")
                .put("payments", new JSONObject().put("m1", money("CNY", 501)).put("m2", money("JPY", 3)))
                .put("shares", new JSONObject().put("CNY", trip.team.shares(501, "m1", false))
                        .put("JPY", trip.team.shares(3, "m2", false))));
        Snapshot snapshot = new Snapshot(trip, Arrays.asList(revised, mixed, both, original, notJoined, away));
        Summary s = snapshot.totals();
        require(s.visible.size() == 3 && s.spent.get("CNY") == 1202 && s.spent.get("JPY") == 3
                && LedgerTotals.share(trip, s, mixed, 0, "CNY") == 501
                && LedgerTotals.share(trip, s, mixed, 1, "CNY") == 0
                && LedgerTotals.share(trip, s, mixed, 1, "JPY") == 3
                && LedgerTotals.share(trip, s, mixed, 0, "JPY") == 0
                && LedgerReport.from(snapshot).settlement.byCurrency().isEmpty(),
                "late shared expenses created a debt when nobody participated");
        checkRow(csv(snapshot), "bus", ",3.01,3.01,0.00,0.00");
        checkRow(csv(snapshot), "both", ",1.10,1.10,2.90,2.90");
    }

    private static void departuresAndReturns() throws Exception {
        Trip trip = team("Lea", "Noah");
        Event rules = policy(trip, "windows", "m2", 500, "from_time", 100, "manual");
        rules.data.put("pauses", new JSONArray(Arrays.asList(200, 300, 400, 500)));
        require(LedgerRules.validEvent(trip, rules), "repeated departures rejected");
        for (String invalid : new String[]{"[-1]", "[200,200]", "[201,200]", "[100,501]",
                "[200.5]", "[true]", "[null]", "[\"200\"]"}) {
            Event broken = policy(trip, "bad", "m2", 500, "all_history", 0);
            broken.data.put("pauses", new JSONArray(invalid));
            require(!LedgerRules.validEvent(trip, broken), "invalid departure history accepted " + invalid);
        }
        Event gap = event(trip, "gap", "expense", 200, shared(trip, 501));
        Event revision = event(trip, "edit", "edit", 650, new JSONObject()
                .put("target", "gap").put("kind", "expense").put("revision", 1)
                .put("record", shared(trip, 601).put("note", "gap")));
        Event mixed = event(trip, "mixed", "expense", 450, money("CNY", 301).put("mode", "shared")
                .put("note", "mixed").put("payments", new JSONObject()
                        .put("m1", money("CNY", 301)).put("m2", money("JPY", 1)))
                .put("shares", new JSONObject().put("CNY", trip.team.shares(301, "m1", false))
                        .put("JPY", trip.team.shares(1, "m2", false))));
        List<Event> events = new ArrayList<>(Arrays.asList(rules, revision, gap, mixed,
                event(trip, "early", "expense", 10, shared(trip, 1000).put("note", "early")),
                event(trip, "in", "expense", 150, shared(trip, 101).put("note", "in")),
                event(trip, "back", "expense", 300, shared(trip, 103).put("note", "back")),
                event(trip, "manual", "expense", 350, shared(trip, 203).put("note", "manual")),
                event(trip, "gap2", "expense", 400, shared(trip, 105).put("note", "gap2")),
                event(trip, "back2", "expense", 500, shared(trip, 107).put("note", "back2")),
                event(trip, "paid", "transfer", 250, money("CNY", 40).put("from", "m2").put("to", "m1"))));
        Snapshot snapshot = new Snapshot(trip, events);
        Summary s = snapshot.totals();
        LedgerTotals.MemberPolicy rule = s.memberPolicies.get("m2");
        require(!rule.paused() && rule.pauseCount() == 2 && rule.lastPauseAt() == 400
                && !rule.pausedAt(199) && rule.pausedAt(200) && rule.pausedAt(299) && !rule.pausedAt(300)
                && rule.pausedAt(400) && !rule.pausedAt(500), "departure boundaries are not half open");
        require(s.visible.size() == 9 && s.spent.get("CNY") == 2521 && s.spent.get("JPY") == 1
                && s.teamNet.get("m2").get("CNY") == -114 && s.teamNet.get("m2").get("JPY") == 1
                && s.teamCash.get("m2").get("CNY") == -40 && s.teamCash.get("m2").get("JPY") == -1,
                "departure changed payment, repayment, visible count or currency totals");
        String exported = csv(snapshot);
        checkRow(exported, "early", ",10.00,10.00,0.00,0.00");
        checkRow(exported, "gap", ",6.01,6.01,0.00,0.00");
        checkRow(exported, "back", ",1.03,0.52,0.00,0.51");
        checkRow(exported, "manual", ",2.03,2.03,0.00,0.00");
        checkRow(exported, "gap2", ",1.05,1.05,0.00,0.00");
        checkRow(exported, "back2", ",1.07,0.54,0.00,0.53");
        String log = text(LedgerReport.from(snapshot));
        require(log.contains("共同分摊暂停记录") && log.contains("恢复共同分摊") && log.contains("Lea 6.01 CNY"),
                "departure period or effective split missing from report");
        Collections.reverse(events);
        require(csv(new Snapshot(trip, events)).equals(exported), "delivery order changed absent member shares");
        events.add(policy(trip, "legacy", "m2", 700, "all_history", 0));
        LedgerTotals.MemberPolicy edited = LedgerTotals.extractPolicies(events).get("m2");
        require(!edited.participates(gap) && edited.excluded.isEmpty(), "join-rule edit erased past absences");
    }

    private static void boundaryAndCorrections() throws Exception {
        Trip trip = team("Lea", "Noah");
        Event old = event(trip, "bus", "expense", 100, shared(trip, 10000));
        Event edit = event(trip, "rev", "edit", 500, new JSONObject()
                .put("target", "bus").put("kind", "expense").put("revision", 1)
                .put("record", shared(trip, 12000).put("note", "bus")));
        Event onBoundary = event(trip, "room", "expense", 200,
                shared(trip, 301).put("note", "room"));
        Event omit = event(trip, "omit", "expense", 200,
                shared(trip, 100).put("note", "omit"));
        Event custom = event(trip, "custom", "expense", 120, shared(trip, 500)
                .put("note", "custom").put("mode", "custom")
                .put("shares", new JSONObject().put("m1", 100).put("m2", 400)));
        Event personal = event(trip, "me", "expense", 110, money("CNY", 600)
                .put("mode", "personal").put("note", "me").put("payer", "m2")
                .put("shares", trip.team.shares(600, "m2", true)));
        Event transfer = event(trip, "paid", "transfer", 400, money("CNY", 250)
                .put("from", "m2").put("to", "m1"));
        Event stale = policy(trip, "a", "m2", 300, "all_history", 0);
        Event rule = policy(trip, "z", "m2", 300, "from_time", 200, "omit");
        List<Event> rows = new ArrayList<>(Arrays.asList(edit, rule, custom, transfer, stale,
                event(trip, "del", "delete", 315, new JSONObject().put("target", "deleted")),
                event(trip, "deleted", "expense", 25, shared(trip, 333)),
                onBoundary, omit, personal, old));
        Snapshot s = new Snapshot(trip, rows);
        String before = edit.data.toString();
        Summary summary = s.totals();
        require(summary.visible.size() == 6 && summary.spent.get("CNY") == 13501, "policy counted as spending");
        require(summary.teamNet.get("m1").get("CNY") == 300 && summary.teamNet.get("m2").get("CNY") == -300,
                "effective AA, custom split or repayment not respected");
        String csv = csv(s);
        require(csv.split("\r\n").length == 7, "rule, deleted or original row leaked");
        checkRow(csv, "bus", ",120.00,120.00,0.00,0.00");
        checkRow(csv, "room", ",3.01,1.51,0.00,1.50");
        checkRow(csv, "omit", ",1.00,1.00,0.00,0.00");
        checkRow(csv, "custom", ",5.00,1.00,0.00,4.00");
        checkRow(csv, "me", ",0.00,0.00,6.00,6.00");
        LedgerReport report = LedgerReport.from(s);
        require(report.records.stream().anyMatch(row -> "bus".equals(row.id) && row.event.at == 100
                && "Lea 120.00 CNY".equals(row.split)), "edited expense moved past the participation boundary");
        String log = text(report);
        require(log.contains("分摊：Lea 120.00 CNY") && log.contains("Noah → Lea：3.00 CNY"),
                "text report omitted effective allocation or repayment");
        require(before.equals(edit.data.toString()), "projection mutated signed history");
        Collections.reverse(rows);
        require(csv.equals(csv(new Snapshot(trip, rows))), "different delivery order changed output");
        rows.add(policy(trip, "restore", "m2", 600, "all_history", 0));
        Snapshot reset = new Snapshot(trip, rows);
        checkRow(csv(reset), "bus", ",120.00,60.00,0.00,60.00");
        checkRow(csv(reset), "omit", ",1.00,0.50,0.00,0.50");
        require(summary.teamCash.equals(reset.totals().teamCash), "reset modified cash");
    }

    private static void multiplePayersAndCurrencies() throws Exception {
        Trip trip = team("A", "B", "C", "D");
        JSONObject payments = new JSONObject().put("m1", money("CNY", 10001)).put("m4", money("JPY", 1));
        // JSON object order differs from the seat order. A single yen originally belonged to m1 only.
        JSONObject cny = new JSONObject().put("m4", 2500).put("m2", 2500).put("m3", 2500).put("m1", 2501);
        JSONObject jpy = new JSONObject().put("m4", 0).put("m2", 0).put("m1", 1).put("m3", 0);
        JSONObject mixed = money("CNY", 10001).put("payments", payments).put("mode", "shared")
                .put("note", "mixed").put("shares", new JSONObject().put("CNY", cny).put("JPY", jpy));
        JSONObject same = money("CNY", 2000).put("mode", "shared").put("note", "same")
                .put("payments", new JSONObject().put("m1", 1500).put("m2", 500))
                .put("shares", trip.team.shares(2000, "m1", false));
        Event a = policy(trip, "p1", "m1", 700, "after_join", 700);
        Event c = policy(trip, "p3", "m3", 600, "all_history", 0, "fx", "both");
        Event fx = event(trip, "fx", "expense", 100, mixed);
        Event both = event(trip, "both", "expense", 200, same);
        require(LedgerRules.validEvent(trip, fx) && LedgerRules.validEvent(trip, both), "invalid multi-payer fixture");
        Snapshot s = new Snapshot(trip, Arrays.asList(fx, both, a, c));
        String csv = csv(s);
        checkRow(csv, "mixed", ",100.01 CNY,,,50.01 CNY + 1 JPY,,,1 JPY,50.00 CNY");
        checkRow(csv, "same", ",15.00,0.00,5.00,10.00,0.00,0.00,0.00,10.00");
        Summary summary = s.totals();
        require(summary.teamNet.get("m2").get("JPY") == -1 && summary.teamNet.get("m4").get("JPY") == 1,
                "seat with zero original share not included");
        require(summary.teamNet.get("m2").get("CNY") == -5501 && summary.teamNet.get("m4").get("CNY") == -6000,
                "member remainder depended on JSON order");
        String log = text(LedgerReport.from(s));
        require(log.contains("B 50.01 · D 50.00 CNY / B 1 JPY"), "mixed-currency text split diverged");
        for (String order : new String[]{"m4,m1,m2,m3", "m4,m4,m2,m3", "m4,m1,m2", "m4,m1,m2,m7"}) {
            JSONObject restored = new JSONObject(mixed.toString())
                    .put("splitOrder", new JSONArray(Arrays.asList(order.split(","))));
            Event replacement = event(trip, "fx", "expense", 100, restored);
            Summary projected = new Snapshot(trip, Arrays.asList(replacement, a, c)).totals();
            boolean valid = order.equals("m4,m1,m2,m3");
            require(LedgerTotals.share(trip, projected, replacement, 3, "CNY") == (valid ? 5001 : 5000)
                            && LedgerTotals.share(trip, projected, replacement, 3, "JPY") == (valid ? 1 : 0),
                    "restored order or fallback incorrect");
        }
    }

    private static JSONObject shared(Trip trip, long amount) throws Exception {
        return money("CNY", amount).put("mode", "shared").put("payer", "m1")
                .put("shares", trip.team.shares(amount, "m1", false));
    }

    private static Event policy(Trip trip, String id, String member, long at, String mode, long from, String... exclude)
            throws Exception {
        return event(trip, id, "member_policy", at, new JSONObject().put("mode", mode).put("target", member)
                .put("effectiveAt", from).put("excluded", new JSONArray(Arrays.asList(exclude))));
    }

    private static Event event(Trip trip, String id, String kind, long at, JSONObject data) {
        return new Event(id, trip.id, kind, at, data);
    }

    private static JSONObject money(String code, long amount) throws Exception {
        return new JSONObject().put("currency", code).put("amount", amount);
    }

    private static Trip team(String... names) throws Exception {
        String id = UUID.randomUUID().toString();
        String key = Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        Team team = new Team(id, UUID.randomUUID().toString(), key, Arrays.asList(names));
        return new Trip(id, "Policy", "", "", "", "m1", team);
    }

    private static String csv(Snapshot snapshot) throws Exception {
        StringWriter buffer = new StringWriter();
        LedgerCsv.write(buffer, snapshot);
        return buffer.toString();
    }

    private static String text(LedgerReport report) throws Exception {
        StringWriter buffer = new StringWriter();
        try (BufferedWriter writer = new BufferedWriter(buffer)) { report.write(writer); }
        return buffer.toString();
    }

    private static void checkRow(String csv, String note, String ending) {
        for (String row : csv.split("\r\n")) {
            if (row.contains("," + note + ",")) {
                require(row.endsWith(ending), "wrong allocation for " + note + " in " + row);
                return;
            }
        }
        throw new AssertionError("missing " + note);
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
