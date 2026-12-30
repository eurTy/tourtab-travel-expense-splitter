package com.rideledger;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Snapshot;
import com.rideledger.LedgerStore.Summary;
import com.rideledger.LedgerStore.Trip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.StringWriter;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Bills written by a genuinely full pair, including a peer that has not seen the new seat yet. */
final class GrowthSplitChecks {
    private static final String C = "xcccccccc-0000-4000-8000-000000000001";
    private static final String D = "xaaaaaaaa-0000-4000-8000-000000000002";

    static void run() throws Exception {
        String id = UUID.randomUUID().toString();
        String key = Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        Team pair = Team.open(id, UUID.randomUUID().toString(), key, "Anna", 2);
        Trip trip = trip(pair.expanded(Collections.singletonMap(C, 200L)));
        require(trip.people() == 3 && C.equals(trip.member(2)), "growth seat identity");
        settledMealAndPrepayment(pair, trip);
        offlineAndMixed(pair, trip);
        restoredOrderAfterRemoval(Team.open(id, pair.issuer, key, "Anna", 3));
    }

    private static void settledMealAndPrepayment(Team pair, Trip trip) throws Exception {
        Event meal = new Event("meal", trip.id, "expense", 100, shared(pair, 10000));
        Event repaid = new Event("paid", trip.id, "transfer", 120,
                money("CNY", 5000).put("from", "m2").put("to", "m1"));
        Event hotel = new Event("stay", trip.id, "expense", 150,
                ExpenseTime.apply(shared(pair, 30000), 200, "Asia/Shanghai"));
        Event join = join(trip, C);
        List<Event> rows = new ArrayList<>(Arrays.asList(meal, repaid, hotel, join));
        String original = hotel.json().toString();
        Snapshot snapshot = projected(trip, rows);
        Summary s = snapshot.totals();
        shares(snapshot, "meal", "CNY", 5000, 5000, 0);
        shares(snapshot, "stay", "CNY", 10000, 10000, 10000);
        require(s.teamNet.get("m1").get("CNY") == 20000 && s.teamNet.get("m2").get("CNY") == -10000
                && s.teamNet.get(C).get("CNY") == -10000, "repayment lost or charged twice");
        require(s.teamCash.get("m1").get("CNY") == -35000 && s.teamCash.get("m2").get("CNY") == -5000
                && !s.teamCash.containsKey(C), "growth changed actual cash");
        require(original.equals(hotel.json().toString()) && !hotel.data.getJSONObject("shares").has(C),
                "wire record changed");
        require(LedgerReport.from(snapshot).settlement.byCurrency().size() == 2, "wrong settlement plan");
        StringWriter csv = new StringWriter();
        LedgerCsv.write(csv, snapshot);
        require(csv.toString().contains(",300.00,100.00,0.00,100.00,0.00,100.00,"),
                "CSV lost the new seat's share");
        // The same candidate map powers the join preview, even for a bill before the default start.
        require(snapshot.events.get(0).data.getJSONObject("shares").getLong(C) == 3333,
                "missing history preview");
        LedgerReview.Row edit = new LedgerReview(trip, s).records.stream()
                .filter(row -> row.id.equals("meal")).findFirst().orElseThrow(AssertionError::new);
        JSONObject fields = edit.manualShares();
        require(fields.getLong("m1") == 5000 && fields.getLong("m2") == 5000 && fields.optLong(C) == 0,
                "manual editor prefilled a newcomer on an old bill");
        JSONObject later = ExpenseTime.apply(new JSONObject(edit.event.data.toString()), 250, "UTC");
        require(LedgerReview.withFields(trip, edit, later).manualShares().getLong(C) == 3333,
                "manual editor ignored the chosen revision's consumption time");
        Event revise = new Event("change", trip.id, "member_policy", 400, new JSONObject().put("target", C)
                .put("mode", "all_history").put("effectiveAt", 0).put("excluded", new JSONArray().put("stay")));
        rows.add(revise);
        Collections.reverse(rows);
        Snapshot changed = projected(trip, rows);
        shares(changed, "meal", "CNY", 3334, 3333, 3333);
        shares(changed, "stay", "CNY", 15000, 15000, 0);
        require(s.teamCash.equals(changed.totals().teamCash), "changing growth start mutated cash");
    }

    private static void offlineAndMixed(Team pair, Trip trip) throws Exception {
        Event late = new Event("late", trip.id, "expense", 350,
                ExpenseTime.apply(shared(pair, 501), 199, "UTC"));
        Event base = new Event("base", trip.id, "expense", 120, shared(pair, 300));
        Event edit = new Event("edit", trip.id, "edit", 500, new JSONObject().put("target", "base")
                .put("kind", "expense").put("revision", 1)
                .put("record", ExpenseTime.apply(shared(pair, 301), 225, "UTC")));
        Event mixed = new Event("train", trip.id, "expense", 300, money("CNY", 10000).put("mode", "shared")
                .put("payments", new JSONObject().put("m1", money("CNY", 10000)).put("m2", money("JPY", 1)))
                .put("shares", new JSONObject().put("CNY", pair.shares(10000, "m1", false))
                        .put("JPY", pair.shares(1, "m2", false)))
                .put("splitOrder", new JSONArray().put("m2").put("m1")));
        Event own = new Event("own", trip.id, "expense", 310, shared(pair, 400).put("mode", "personal")
                .put("shares", pair.shares(400, "m1", true)));
        Event custom = new Event("manual", trip.id, "expense", 315, shared(pair, 600).put("mode", "custom")
                .put("shares", new JSONObject().put("m1", 100).put("m2", 500)));
        List<Event> rows = new ArrayList<>(Arrays.asList(late, edit, base, mixed, own, custom, join(trip, C)));
        Snapshot snapshot = projected(trip, rows);
        shares(snapshot, "late", "CNY", 251, 250, 0);
        shares(snapshot, "base", "CNY", 101, 100, 100);
        shares(snapshot, "train", "CNY", 3333, 3334, 3333);
        shares(snapshot, "train", "JPY", 0, 1, 0);
        shares(snapshot, "own", "CNY", 400, 0, 0);
        shares(snapshot, "manual", "CNY", 100, 500, 0);
        rows.add(new Event("pause", trip.id, "member_policy", 450, new JSONObject().put("target", "m2")
                .put("mode", "all_history").put("effectiveAt", 0).put("pauses", new JSONArray().put(250).put(350))));
        Snapshot paused = projected(trip, rows);
        shares(paused, "train", "CNY", 5000, 0, 5000);
        shares(paused, "train", "JPY", 1, 0, 0);
        shares(paused, "manual", "CNY", 100, 500, 0);
        require(paused.totals().teamCash.get("m2").get("JPY") == -1, "paused payer lost payment");
    }

    private static void restoredOrderAfterRemoval(Team initial) throws Exception {
        Map<String, Long> joins = new LinkedHashMap<>();
        joins.put(C, 200L);
        joins.put(D, 300L);
        Trip trip = trip(initial.expanded(joins)).withRemoved(1 << 1);
        Event bill = new Event("reordered", trip.id, "expense", 400, shared(initial, 103)
                .put("splitOrder", new JSONArray().put("m3").put("m1").put("m2")));
        Snapshot snapshot = projected(trip, Arrays.asList(bill, join(trip, D), join(trip, C)));
        require(D.equals(trip.member(2)) && C.equals(trip.member(3)), "new seats depend on arrival order");
        shares(snapshot, "reordered", "CNY", 26, 26, 26, 25);
        JSONArray order = snapshot.events.get(0).data.getJSONArray("splitOrder");
        require(order.length() == 4 && "m3".equals(order.getString(0)) && D.equals(order.getString(2)),
                "saved order lost or removed seat came back");
    }

    private static Trip trip(Team team) {
        return new Trip(team.tripId, "Growth", "", "", "", team.member(0), team);
    }

    private static Event join(Trip trip, String seat) throws Exception {
        long at = trip.team.joinedAt.get(seat);
        return new Event("join" + seat, trip.id, "member_policy", at, new JSONObject()
                .put("target", seat).put("mode", "after_join").put("effectiveAt", at));
    }

    private static JSONObject shared(Team team, long amount) throws Exception {
        return money("CNY", amount).put("mode", "shared").put("payer", "m1")
                .put("shares", team.shares(amount, "m1", false));
    }

    private static JSONObject money(String code, long amount) throws Exception {
        return new JSONObject().put("currency", code).put("amount", amount);
    }

    private static Snapshot projected(Trip trip, List<Event> rows) throws Exception {
        List<Event> copy = new ArrayList<>();
        for (Event row : rows) copy.add(Event.from(new JSONObject(row.json().toString())));
        LedgerTotals.projectGrowth(trip, copy);
        return new Snapshot(trip, copy);
    }

    private static void shares(Snapshot snapshot, String id, String code, long... expected) {
        Summary s = snapshot.totals();
        Event row = s.visible.stream().filter(e -> id.equals(e.id)).findFirst().orElseThrow(AssertionError::new);
        for (int i = 0; i < expected.length; i++)
            require(LedgerTotals.share(snapshot.trip, s, row, i, code) == expected[i], id + " " + code + " seat " + i);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
