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
