package com.rideledger;

import android.content.Context;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Summary;
import com.rideledger.LedgerStore.Trip;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Real database, financial replay, consumption timeline, export and portable backup. */
final class PrepaymentChecks {
    private static final String ZONE = "Asia/Tokyo";

    static void run(Context base) throws Exception {
        PeerProtocolChecks.Ctx context = new PeerProtocolChecks.Ctx(base);
        LedgerStore store = new LedgerStore(context);
        try {
            Trip trip = store.createTeam("Prepayment", Arrays.asList("Anna", "Ben", "Chen"));
            LedgerActions actions = new LedgerActions(store);
            actions.cash(trip, "m1", "CNY", "1000");
            require(!store.hasConsumptionTime(trip.id), "untimed trip requires new clients");
            TeamProtocol.requireDateSupport(store, trip.id, false);
            ByteArrayOutputStream legacy = new ByteArrayOutputStream();
            LedgerBackup.write(legacy, store.snapshot(trip.id));
            require(!legacy.toString("UTF-8").contains("ride-ledger-backup-timed")
                    && LedgerBackup.read(new ByteArrayInputStream(legacy.toByteArray())).events.size() == 1,
                    "ordinary backup format changed");

            // This stay is next January in Tokyo, still December of the prior year in UTC.
            LocalDate day = LocalDate.now().plusYears(2).withDayOfYear(1);
            long stay = day.atTime(0, 30).atZone(ZoneId.of(ZONE)).toInstant().toEpochMilli();
            Event hotel = actions.addExpense(trip, "m1", "CNY", "600", false, null, null, "Hotel", null, stay, ZONE);
            require(hotel.at < stay && ExpenseTime.at(hotel) == stay && store.hasConsumptionTime(trip.id),
                    "payment time, consumption time or capability flag changed");
            require(store.mergeStrict(trip.id, new JSONArray().put(hotel.json())) == 0, "duplicate payment");
            TeamProtocol.requireDateSupport(store, trip.id, true);
            try {
                TeamProtocol.requireDateSupport(store, trip.id, false);
                throw new AssertionError("prepayment sent to a client without date support");
            } catch (TeamProtocol.Admission expected) {
                require(expected.getMessage().contains("更新"), "missing version hint");
            }
            checkBalance(store, trip, hotel, 20000, 20000, 20000);
            store.saveMemberPolicy(trip, null, new JSONObject().put("target", "m3").put("mode", "after_join")
                    .put("effectiveAt", hotel.at + 1));
            store.setMemberPaused(trip, "m2", null, true);
            checkBalance(store, trip, hotel, 30000, 0, 30000);

            LedgerReport report = LedgerReport.from(store.snapshot(trip.id));
            require(report.projected && TripStatistics.load(context, store, trip.id).settlementShareScope()
                    .contains(LedgerReport.PROJECTED_NOTE), "projected settlement omitted its sharing note");
            require(report.records.get(0).id.equals(hotel.id) && report.period.endsWith(day.toString())
                    && report.sections.stream().anyMatch(s -> "每日支出".equals(s.title)
                    && s.entries.stream().anyMatch(entry -> day.toString().equals(entry.label))),
                    "report did not group by local consumption day");
            List<LedgerReport.Entry> details = LedgerReport.recordDetails(report.records.get(0));
            require(details.get(0).value.equals(day + " 00:30 " + ZONE)
                    && details.get(1).value.equals(ExpenseTime.format(hotel.at, "")), "report lost either time");
            StringWriter csv = new StringWriter();
            LedgerCsv.write(csv, store.snapshot(trip.id));
            require(csv.toString().contains("消费时间,消费时区")
                    && csv.toString().contains(",600.00,300.00,0.00,0.00,0.00,300.00," + day + " 00:30," + ZONE),
                    "CSV omitted projected shares or consumption date: " + csv);
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            LedgerBackup.writeArchive(archive, store.snapshot(trip.id), store.receipts);
            Trip restored = store.importBackup(LedgerBackup.readArchive(new ByteArrayInputStream(archive.toByteArray())));
            Event restoredHotel = store.summary(restored.id).visible.stream().filter(e -> "expense".equals(e.kind))
                    .findFirst().orElseThrow(AssertionError::new);
            require(restoredHotel.at == hotel.at && ExpenseTime.at(restoredHotel) == stay
                    && ZONE.equals(ExpenseTime.zone(restoredHotel.data)), "restored time drift");
            checkBalance(store, restored, restoredHotel, 30000, 0, 30000);

            store.setMemberPaused(trip, "m2", store.memberPolicy(trip, "m2"), false);
            checkBalance(store, trip, hotel, 20000, 20000, 20000);
            actions.editExpense(trip, current(store, hotel), "m1", "CNY", "600", 0, null, null, "Note edit");
            require(ExpenseTime.at(current(store, hotel)) == stay, "note edit cleared consumption time");
            actions.editExpense(trip, current(store, hotel), "m1", "CNY", "600", 0, null, null, "Note edit", 0, "");
            Event cleared = current(store, hotel);
            require(!LedgerReport.from(store.snapshot(trip.id)).projected,
                    "ordinary expense retained a projected settlement note");
            require(cleared.at == hotel.at && ExpenseTime.at(cleared) == hotel.at && !ExpenseTime.tagged(cleared),
                    "clearing date must restore original payment timestamp");
            checkBalance(store, trip, cleared, 30000, 30000, 0);
            store.add(trip.id, "delete", new JSONObject().put("target", hotel.id));
            Summary deleted = store.summary(trip.id);
            require(deleted.teamCash.get("m1").get("CNY") == 100000L && deleted.spent.isEmpty()
                    && store.hasConsumptionTime(trip.id), "deletion lost journal guard or left a debit");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            LedgerBackup.write(bytes, store.snapshot(trip.id));
            require(bytes.toString("UTF-8").contains("ride-ledger-backup-timed")
                    && LedgerBackup.read(new ByteArrayInputStream(bytes.toByteArray())).events.size() == store.events(trip.id).size(),
                    "backup of a timed journal did not guard historical revisions");

            checkBoundaries(trip, hotel, stay);
            checkConcurrentEdits(store, actions, trip, stay);
            checkMixedPayments(store, actions, stay);
            checkFutureSeatGuard(context, store, actions, stay);
        } finally {
            store.close();
            KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            keys.deleteEntry("ride-ledger-team-" + PeerIdentity.deviceId(context));
            context.cleanup();
        }
    }

    private static Event current(LedgerStore store, Event source) {
        return store.summary(source.tripId).visible.stream().filter(e -> e.id.equals(source.id))
                .findFirst().orElseThrow(AssertionError::new);
    }

    private static void checkBalance(LedgerStore store, Trip trip, Event hotel, long a, long b, long c) {
        Summary s = store.summary(trip.id);
        require(s.teamCash.get("m1").get("CNY") == 40000L && s.spent.get("CNY") == 60000L
                && s.teamNet.get("m1").get("CNY") == 60000L - a, "payment replay changed cash or settlement");
        long[] shares = {a, b, c};
        for (int i = 0; i < shares.length; i++)
            require(LedgerTotals.share(trip, s, hotel, i, "CNY") == shares[i], "wrong share at " + i);
    }

    private static void checkBoundaries(Trip trip, Event hotel, long stay) throws Exception {
        Event before = new Event("a", trip.id, "expense", 100, hotel.data);
        Event first = new Event("b", trip.id, "expense", 90, hotel.data);
        Event past = new Event("c", trip.id, "expense", 120,
                ExpenseTime.apply(new JSONObject(hotel.data.toString()), 0, ""));
        MidTripJoinSheet.Timeline timeline = new MidTripJoinSheet.Timeline(Arrays.asList(before, past, first), 200);
        require(timeline.nowPosition == 2 && timeline.stop(0) == first && timeline.stop(1) == before
                && timeline.stop(2) == null && timeline.stop(3) == past, "now stop or same-time order");
        LedgerTotals.MemberPolicy boundary = new LedgerTotals.MemberPolicy("rule", "m2", "from_time", stay, 201,
                java.util.Collections.emptySet(), "Ben", first.id);
        require(timeline.positionFor(boundary, 200) == 0 && boundary.participates(first)
                && !boundary.participates(before) && !boundary.participates(past), "inclusive consumption boundary");
        Event policy = new Event("p", trip.id, "member_policy", stay + 100,
                new JSONObject().put("target", "m2").put("mode", "all_history").put("effectiveAt", 0L)
                        .put("pauses", new JSONArray().put(stay).put(stay + 100)));
        LedgerTotals.MemberPolicy rule = LedgerTotals.extractPolicies(Arrays.asList(policy)).get("m2");
        require(!rule.participates(first) && rule.participates(past), "pause must follow use time");
        require(!boundary.activeAt(stay - 1) && boundary.activeAt(stay)
                && rule.activeAt(stay - 1) && !rule.activeAt(stay) && rule.activeAt(stay + 100),
                "seat eligibility ignored future start or pause edges");
        Event resumed = new Event("d", trip.id, "expense", stay,
                ExpenseTime.apply(new JSONObject(hotel.data.toString()), stay + 100, ZONE));
        require(rule.participates(resumed), "return boundary was not inclusive");
        for (Object invalid : new Object[]{"123", -1L, 0L, 1.5, Long.MAX_VALUE}) {
            JSONObject data = new JSONObject(hotel.data.toString()).put("consumptionAt", invalid);
            require(!LedgerRules.validEvent(trip, new Event("bad", trip.id, "expense", hotel.at, data)), "invalid date accepted");
        }
        JSONObject data = new JSONObject(hotel.data.toString()).put("consumptionZone", "Unregistered/Zone");
        require(!LedgerRules.validEvent(trip, new Event("bad", trip.id, "expense", hotel.at, data)), "unknown time zone");
    }

    private static void checkConcurrentEdits(LedgerStore store, LedgerActions actions, Trip trip, long stay) throws Exception {
        Event base = actions.addExpense(trip, "m1", "CNY", "90", false, null, null, "Ticket", null);
        JSONArray revisions = new JSONArray();
        for (long time : new long[]{stay, stay + 60000}) {
            JSONObject data = ExpenseTime.apply(new JSONObject(base.data.toString()), time, ZONE);
            JSONObject edit = new JSONObject().put("target", base.id).put("kind", "expense").put("revision", 1)
                    .put("record", data).put("parts", LedgerRevisions.FINANCIAL).put("parents", new JSONArray());
            Event revision = new Event(UUID.randomUUID().toString(), trip.id, "edit", base.at + 1, edit);
            require(ExpenseTime.tagged(revision), "journal guard missed timed edit");
            revisions.put(revision.json());
        }
        require(store.mergeStrict(trip.id, revisions) == 2 && store.mergeStrict(trip.id, revisions) == 0,
                "concurrent changes did not merge idempotently");
        Event conflict = current(store, base);
        require(conflict.at == base.at && conflict.financialOptions.size() == 2, "conflicting times silently merged");
        actions.editExpense(trip, conflict, "m1", "CNY", "90", 0, null, null, "Ticket", stay, ZONE);
        Event finalEvent = current(store, base);
        require(!finalEvent.conflicted() && ExpenseTime.at(finalEvent) == stay
                && store.summary(trip.id).spent.get("CNY") == 9000L, "resolution double-counted or retained a conflict");
    }

    private static void checkMixedPayments(LedgerStore store, LedgerActions actions, long stay) throws Exception {
        Trip trip = store.createTeam("Mixed prepayment", Arrays.asList("Anna", "Ben", "Chen"));
        ExpensePayments paid = LedgerActions.payments(trip, new String[]{"USD", "JPY", "USD"},
                new String[]{"1.01", "101", "0"});
        Event mixed = actions.addExpense(trip, "m1", "USD", "", false, null, paid, "Train", null, stay, ZONE);
        store.setMemberPaused(trip, "m2", null, true);
        JSONObject join = new JSONObject().put("target", "m3").put("mode", "after_join")
                .put("effectiveAt", mixed.at + 1);
        store.saveMemberPolicy(trip, null, join);
        Summary s = store.summary(trip.id);
        require(s.teamCash.get("m1").get("USD") == -101L && s.teamCash.get("m2").get("JPY") == -101L,
                "absence changed the payer or currency");
        for (String code : new String[]{"USD", "JPY"}) {
            require(LedgerTotals.share(trip, s, mixed, 0, code) == 51 &&
                    LedgerTotals.share(trip, s, mixed, 1, code) == 0 &&
                    LedgerTotals.share(trip, s, mixed, 2, code) == 50, "mixed-currency split: " + code);
        }
        store.saveMemberPolicy(trip, store.memberPolicy(trip, "m3"), join.put("excluded", new JSONArray().put(mixed.id)));
        Event custom = actions.addExpense(trip, "m1", "CNY", "", false,
                LedgerActions.customSplit(trip, "CNY", new String[]{"0", "10", "0"}), null, "Taxi", null, stay, ZONE);
        Event own = actions.addExpense(trip, "m2", "CNY", "5", true, null, null, "Meal", null, stay, ZONE);
        s = store.summary(trip.id);
        require(LedgerTotals.share(trip, s, mixed, 0, "JPY") == 101 &&
                LedgerTotals.share(trip, s, mixed, 2, "USD") == 0, "per-event exclusion was ignored");
        require(LedgerTotals.share(trip, s, custom, 1, "CNY") == 1000 &&
                LedgerTotals.share(trip, s, own, 1, "CNY") == 500, "automatic policy changed explicit shares");
    }

    private static void checkFutureSeatGuard(Context context, LedgerStore store, LedgerActions actions, long stay)
            throws Exception {
        Trip trip = store.createOpenTeam("Future start", "Anna", 2);
        Event hotel = actions.addExpense(trip, "m1", "CNY", "60", false, null, null, "Hotel", null, stay, ZONE);
        require(LedgerTotals.share(trip, store.summary(trip.id), hotel, 1, "CNY") == 3000,
                "unconfigured seat lost its default share");
        JSONObject deferred = new JSONObject().put("target", "m2").put("mode", "from_time")
                .put("effectiveAt", stay).put("firstId", hotel.id);
        store.saveMemberPolicy(trip, null, deferred);
        String key = Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        store.enroll(trip, Team.Identity.load(context), UUID.randomUUID().toString(), key, "", "Ben");
        require(store.teamSeatCount(trip.id) == 2, "second device not enrolled");
        int initial = store.events(trip.id).size();
        try {
            store.setMemberPaused(trip, "m1", null, true);
            throw new AssertionError("a member starting tomorrow enabled the last active device to pause");
        } catch (IllegalArgumentException expected) {
            require(store.memberPolicy(trip, "m1") == null && store.events(trip.id).size() == initial,
                    "rejected departure changed the journal");
        }
        try {
            store.saveMemberPolicy(trip, null, new JSONObject(deferred.toString()).put("target", "m1"));
            throw new AssertionError("both members could defer their starts");
        } catch (IllegalArgumentException expected) {
            require(store.memberPolicy(trip, "m1") == null && store.events(trip.id).size() == initial,
                    "rejected start changed the journal");
        }
        Event today = actions.addExpense(trip, "m1", "CNY", "20", false, null, null, "Today", null);
        Summary s = store.summary(trip.id);
        require(LedgerTotals.share(trip, s, today, 0, "CNY") == 2000
                && LedgerTotals.share(trip, s, hotel, 1, "CNY") == 3000, "mixed start eligibility changed");
        store.saveMemberPolicy(trip, store.memberPolicy(trip, "m2"), new JSONObject()
                .put("target", "m2").put("mode", "all_history").put("effectiveAt", 0L)
                .put("excluded", new JSONArray().put(today.id)));
        store.setMemberPaused(trip, "m1", null, true);
        require(store.memberPolicy(trip, "m1").paused(), "one exclusion incorrectly disabled a registered member");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
