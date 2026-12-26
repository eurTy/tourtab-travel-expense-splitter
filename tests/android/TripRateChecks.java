package com.rideledger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

final class TripRateChecks {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void run(LedgerStore store) throws Exception {
        LedgerStore.Trip trip = store.createTeam("同行", Arrays.asList("Lea", "Noah", "Mina"));
        new LedgerActions(store).expense(trip, "m1", "CNY", "120.01", false, "late arrival");
        LedgerStore.Event first = LedgerRevisions.visibleRecords(store.events(trip.id)).get(0);
        JSONObject policy = new JSONObject().put("target", "m2").put("mode", "from_time")
                .put("effectiveAt", first.at).put("firstId", first.id)
                .put("excluded", new JSONArray().put(first.id));
        store.saveMemberPolicy(trip, null, policy);
        try {
            store.saveMemberPolicy(trip, null, policy);
            throw new AssertionError("stale policy overwritten");
        } catch (IllegalStateException expected) { require(expected.getMessage().contains("更新"), "wrong guard"); }
        require(!LedgerTotals.MemberPolicy.inRange(first, "from_time", first.at, first.id + "1")
                && LedgerTotals.MemberPolicy.inRange(first, "from_time", first.at, first.id),
                "timeline tie dropped the chosen receipt or included the previous one");

        TripRates saved = store.saveRates(trip.id, TripRates.EMPTY, "CNY", Collections.singletonMap("USD", "0.125"));
        TripRates again = store.saveRates(trip.id, saved, "CNY", Collections.singletonMap("USD", "0.1250"));
        require(again.id.equals(saved.id) && store.events(trip.id).size() == 3, "same rate generated duplicate");
        try {
            store.saveRates(trip.id, TripRates.EMPTY, "CNY", Collections.singletonMap("USD", "0.1"));
            throw new AssertionError("stale rate overwritten");
        } catch (IllegalStateException expected) { require(expected.getMessage().contains("汇率"), "wrong guard"); }
        require(LedgerCurrencyRates.resolve(saved, Arrays.asList("CNY", "USD", "TJS")).conversion == null,
                "incomplete conversion lost an unsupported currency");
        LedgerStore.Event peer = new LedgerStore.Event(UUID.randomUUID().toString(), trip.id, TripRates.KIND,
                first.at, TripRates.payload("CNY", Collections.singletonMap("USD", "0.15"), saved.revision));
        List<LedgerStore.Event> merged = new java.util.ArrayList<>(store.events(trip.id));
        merged.add(peer);
        String winner = TripRates.current(merged).id;
        Collections.reverse(merged);
        require(winner.equals(TripRates.current(merged).id) && LedgerRevisions.visibleRecords(merged).size() == 1,
                "out of order replicas disagree or counted metadata");

        LedgerStore.Trip member = new LedgerStore.Trip(trip.id, trip.name, "", "", trip.secret, "m2", trip.team);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LedgerBackup.write(out, new LedgerStore.Snapshot(member, store.events(trip.id)));
        LedgerStore.Trip restored = store.importBackup(LedgerBackup.read(new ByteArrayInputStream(out.toByteArray())));
        List<LedgerStore.Event> events = store.events(restored.id);
        LedgerStore.Summary summary = LedgerTotals.calculate(true, events);
        LedgerStore.Event expense = LedgerRevisions.visibleRecords(events).get(0);
        LedgerTotals.MemberPolicy remapped = LedgerTotals.extractPolicies(events).get("m1");
        require(store.hasOwnPolicy(restored) && remapped.firstId.equals(expense.id)
                && remapped.excluded.contains(expense.id) && !remapped.participates(expense)
                && expense.at == first.at && !expense.id.equals(first.id), "member restore lost exclusion or timestamp");
        require(LedgerTotals.share(restored, summary, expense, 0, "CNY") == 0
                && LedgerTotals.share(restored, summary, expense, 1, "CNY") == 6001
                && LedgerTotals.share(restored, summary, expense, 2, "CNY") == 6000,
                "restored share remainder moved to another member");
        require(summary.rates.quotes.equals(saved.quotes) && summary.rates.base.equals("CNY"), "backup lost rates");
        policy.put("mode", "all_history").put("effectiveAt", 0L)
                .put("excluded", new JSONArray().put(expense.id)).remove("firstId");
        store.saveMemberPolicy(restored, null, policy);
        try {
            store.saveMemberPolicy(restored, null, policy.put("target", "m3"));
            throw new AssertionError("excluded every payer");
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains("无人承担"), "wrong participation guard");
        }
        require(!LedgerTotals.extractPolicies(store.events(restored.id)).containsKey("m3"), "failed save leaked");
    }
}
