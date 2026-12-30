package com.rideledger;

import android.content.Context;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Snapshot;
import com.rideledger.LedgerStore.Summary;
import com.rideledger.LedgerStore.Trip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.util.List;
import java.util.UUID;

/** Real SQLite and backup paths for a full pair admitting one new member offline. */
final class GrowthAccountingChecks {
    static void run(Context base) throws Exception {
        PeerProtocolChecks.Ctx context = new PeerProtocolChecks.Ctx(base);
        LedgerStore store = new LedgerStore(context);
        try {
            checkGrowth(store, Team.Identity.load(context));
        } finally {
            store.close();
            KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            keys.deleteEntry("ride-ledger-team-" + PeerIdentity.deviceId(context));
            context.cleanup();
        }
    }

    private static void checkGrowth(LedgerStore store, Team.Identity host) throws Exception {
        Trip initial = store.createOpenTeam("Growth", "Anna", 2);
        String id = initial.id;
        store.enroll(initial, host, UUID.randomUUID().toString(), publicKey(), "", "Ben");
        Trip pair = store.getTrip(id);
        require(pair.people() == 2 && store.teamSeatCount(id) == 2, "expected a full pair");

        LedgerActions actions = new LedgerActions(store);
        actions.cash(pair, "m1", "CNY", "1000");
        actions.cash(pair, "m2", "CNY", "100");
        actions.cash(pair, "m2", "JPY", "100");
        long yesterday = System.currentTimeMillis() - 86_400_000L;
        long tomorrow = yesterday + 2 * 86_400_000L;
        Event meal = actions.addExpense(pair, "m1", "CNY", "100", false, null, null, "Meal", null,
                yesterday, "Asia/Shanghai");
        actions.transfer(pair, "m2", "m1", "CNY", "50");
        require(new LedgerSettlement(pair, store.summary(id)).byCurrency().isEmpty(), "meal not settled");
        Event hotel = actions.addExpense(pair, "m1", "CNY", "300", false, null, null, "Hotel", null,
                tomorrow, "Asia/Shanghai");
        Event train = actions.addExpense(pair, "m2", "JPY", "5", false, null, null, "Train", null,
                tomorrow, "Asia/Shanghai");
        String[] portions = {"6", "4"};
        Event manual = actions.addExpense(pair, "m1", "CNY", "", false,
                LedgerActions.customSplit(pair, "CNY", portions), LedgerActions.payments(pair, "CNY", portions),
                "Manual", null);
        JSONArray wire = store.eventsJson(id);
        Summary before = store.summary(id);
        String invitation = store.growthInvite(pair);
        String token = invitation.substring(Team.invitePrefix(invitation).length());
        String ticket = new JSONObject(new String(Team.decode(token), StandardCharsets.UTF_8)).getString("growth");
        require(store.getTrip(id).people() == 2 && store.summary(id).teamNet.equals(before.teamNet)
                && share(pair, before, hotel, 1) == 15000, "displaying an invite changed the split");
        JSONObject grant = store.enroll(pair, host, UUID.randomUUID().toString(), publicKey(), "", "Chen", ticket);
        Trip trip = store.getTrip(id);
        String newcomer = grant.getString("member");
        require(trip.people() == 3 && newcomer.equals(trip.member(2)) && "Chen".equals(trip.nameOf(newcomer)),
                "newcomer not registered");
        LedgerTotals.MemberPolicy rule = store.memberPolicy(trip, newcomer);
        require(rule != null && "after_join".equals(rule.mode) && rule.effectiveAt == trip.team.joinedAt.get(newcomer),
                "missing default growth boundary");
        Summary joined = store.snapshot(id).totals();
        require(before.teamCash.equals(joined.teamCash) && before.spent.equals(joined.spent)
                && share(trip, joined, meal, 2) == 0 && share(trip, joined, hotel, 2) == 10000
                && share(trip, joined, train, 2) == 1, "payment date used instead of consumption date");
        require(LedgerTotals.share(trip, joined, hotel, 2, "CNY") == 10000
                && LedgerTotals.share(trip, joined, hotel, 1, "CNY") == 10000,
                "stale receipt still displayed the original split");
        require(store.mergeStrict(id, wire) == 0, "original two-seat records changed during growth");

        Event oldManual = joined.visible.stream().filter(e -> e.id.equals(manual.id))
                .findFirst().orElseThrow(AssertionError::new);
        String[] expanded = {"6", "4", ""};
        actions.editExpense(trip, oldManual, "m1", "CNY", "", 2, expanded,
                LedgerActions.payments(trip, "CNY", expanded), "Manual note");
        Event note = store.events(id).stream().filter(e -> "edit".equals(e.kind)
                && manual.id.equals(e.data.optString("target"))).findFirst().orElseThrow(AssertionError::new);
        require(note.data.getInt("parts") == LedgerRevisions.NOTE
                && !note.data.getJSONObject("record").getJSONObject("shares").has(newcomer)
                && joined.teamNet.equals(store.summary(id).teamNet),
                "a note on a two-seat manual split created a financial revision");

        // A late two-person bill and a payment by the new seat move cash independently of allocation.
        actions.addExpense(trip, "m2", "CNY", "2", false, null, null, "Late", null, yesterday, "Asia/Shanghai");
        actions.addExpense(trip, newcomer, "CNY", "30", false, null, null, "Taxi", null,
                rule.effectiveAt, "Asia/Shanghai");
        Snapshot snapshot = store.snapshot(id);
        Summary s = snapshot.totals();
        require(s.spent.get("CNY") == 44200 && s.spent.get("JPY") == 5
                && s.teamCash.get("m1").get("CNY") == 64400 && s.teamCash.get("m2").get("CNY") == 4400
                && s.teamCash.get("m2").get("JPY") == 95 && s.teamCash.get(newcomer).get("CNY") == -3000,
                "cumulative cash or spending mismatch");
        checkSettlement(trip, s);
        StringWriter csv = new StringWriter();
        LedgerCsv.write(csv, snapshot);
        require(csv.toString().contains("实付 · Chen,分摊 · Chen")
                && csv.toString().contains(",100.00,50.00,0.00,50.00,0.00,0.00,")
                && csv.toString().contains(",300.00,100.00,0.00,100.00,0.00,100.00,")
                && csv.toString().contains(",0.00,10.00,0.00,10.00,30.00,10.00,"),
                "CSV diverged from shared bills or the newcomer payment");

        // Restoring as the newcomer moves them to the first seat. The five yen
        // must still be split in the original order, with only one yen for Chen.
        Trip asChen = new Trip(id, trip.name, "", "", trip.secret, newcomer, trip.team,
                trip.joinName, trip.seatNames, trip.removed);
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        LedgerBackup.writeArchive(archive, new Snapshot(asChen, snapshot.events), store.receipts);
        Trip restored = store.importBackup(LedgerBackup.readArchive(new ByteArrayInputStream(archive.toByteArray())));
        Summary replayed = store.snapshot(restored.id).totals();
        require("Chen".equals(restored.nameOf(restored.localPerson)) && restored.people() == 3
                && store.memberPolicy(restored, restored.localPerson).effectiveAt == rule.effectiveAt
                && s.spent.equals(replayed.spent) && replayed.visible.size() == s.visible.size(),
                "growth backup lost the participant, start date or spending");
        for (int i = 0; i < trip.people(); i++) {
            String member = trip.member(i);
            String mapped = restored.member(restored.team.names.indexOf(trip.nameOf(member)));
            require(s.teamCash.get(member).equals(replayed.teamCash.get(mapped))
                    && s.teamNet.get(member).equals(replayed.teamNet.get(mapped)), "backup reassigned " + member);
        }
        checkSettlement(restored, replayed);

        store.setMemberPaused(trip, newcomer, rule, true);
        require(share(trip, store.summary(id), hotel, 2) == 0, "new seat could not pause");
        store.setMemberPaused(trip, newcomer, store.memberPolicy(trip, newcomer), false);
        require(share(trip, store.summary(id), hotel, 2) == 10000, "new seat did not return");
        store.saveMemberPolicy(trip, store.memberPolicy(trip, newcomer), new JSONObject().put("target", newcomer)
                .put("mode", "all_history").put("effectiveAt", 0));
        Summary history = store.summary(id);
        require(share(trip, history, meal, 2) == 3333 && s.teamCash.equals(history.teamCash),
                "changing the start failed or rewrote cash");
    }

    private static void checkSettlement(Trip trip, Summary summary) {
        List<LedgerSettlement.Debt> payments = new LedgerSettlement(trip, summary).byCurrency();
        require(payments.size() == 4, "expected four original-currency repayments");
        payment(payments, "Ben", "Anna", "109.00 CNY");
        payment(payments, "Chen", "Anna", "80.00 CNY");
        payment(payments, "Anna", "Ben", "2 JPY");
        payment(payments, "Chen", "Ben", "1 JPY");
    }

    private static void payment(List<LedgerSettlement.Debt> payments, String from, String to, String amount) {
        require(payments.stream().anyMatch(d -> from.equals(d.payer) && to.equals(d.recipient)
                && d.amounts.size() == 1 && d.amounts.contains(amount)), from + " to " + to + " " + amount);
    }

    private static long share(Trip trip, Summary s, Event original, int index) {
        Event row = s.visible.stream().filter(e -> e.id.equals(original.id)).findFirst().orElseThrow(AssertionError::new);
        return LedgerTotals.share(trip, s, row, index, row.data.optString("currency"));
    }

    private static String publicKey() throws Exception {
        return Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
