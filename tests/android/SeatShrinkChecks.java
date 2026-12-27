package com.rideledger;

import android.content.Context;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.KeyStore;
import java.util.Arrays;

/** Seat deletion must leave both the visible ledger and the complete replay log usable. */
final class SeatShrinkChecks {
    static void run(Context base) throws Exception {
        PeerProtocolChecks.Ctx context = new PeerProtocolChecks.Ctx(base);
        LedgerStore store = new LedgerStore(context);
        try {
            removeMiddle(store);
            rejectLoss(store);
            solo(store);
            pauseAndRestore(store);
            lateHistoryAndClockSkew(store);
        } finally {
            store.close();
            KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            keys.deleteEntry("ride-ledger-team-" + PeerIdentity.deviceId(context));
            context.cleanup();
        }
    }

    private static void lateHistoryAndClockSkew(LedgerStore store) throws Exception {
        LedgerStore.Trip trip = store.createOpenTeam("Clock", "Anna", 2);
        String id = trip.id;
        long tomorrow = System.currentTimeMillis() + 86_400_000L;
        LedgerStore.Event fastPeer = new LedgerStore.Event(java.util.UUID.randomUUID().toString(), id,
                "expense", tomorrow, shared(trip, "m1", 800));
        store.mergeStrict(id, new JSONArray().put(fastPeer.json()));
        store.setMemberPaused(trip, "m2", null, true);
        LedgerTotals.MemberPolicy away = store.memberPolicy(trip, "m2");
        LedgerStore.Event personal = store.add(id, "expense", json("{'currency':'CNY','amount':301,"
                + "'mode':'personal','payer':'m1','shares':{'m1':301}}"));
        require(away.lastPauseAt() < tomorrow && personal.at < tomorrow && away.pausedAt(personal.at),
                "a future remote expense moved a local departure or expense");
        store.saveMemberPolicy(trip, null, rule("m1", "").put("mode", "after_join")
                .put("effectiveAt", personal.at + 1));
        store.edit(find(store.summary(id), personal.id), shared(trip, "m1", 301));
        LedgerStore.Summary edited = store.summary(id);
        require(LedgerTotals.share(trip, edited, find(edited, personal.id), 1, "CNY") == 0,
                "an edit without participants was assigned to an absent member");
        store.setMemberPaused(trip, "m2", away, false);
        LedgerStore.Event next = store.add(id, "expense", shared(trip, "m1", 200));
        LedgerStore.Summary resumed = store.summary(id);
        require(!store.memberPolicy(trip, "m2").paused() && next.at < tomorrow
                && LedgerTotals.share(trip, resumed, find(resumed, personal.id), 1, "CNY") == 0
                && LedgerTotals.share(trip, resumed, find(resumed, next.id), 1, "CNY") == 100,
                "a zero-participant edit prevented rejoining or backfilled the absence");
    }

    private static void pauseAndRestore(LedgerStore store) throws Exception {
        LedgerStore.Trip trip = store.createTeam("Absences", Arrays.asList("Anna", "Ben", "Chen"));
        String id = trip.id;
        try {
            store.setMemberPaused(trip, "m1", null, true);
            throw new AssertionError("an unregistered slot was treated as an active device");
        } catch (IllegalArgumentException expected) {
            require(store.events(id).isEmpty(), "rejected departure wrote a policy");
        }
        LedgerStore.Event skipped = new LedgerStore.Event(java.util.UUID.randomUUID().toString(), id,
                "expense", 100, shared(trip, "m1", 101));
        store.mergeStrict(id, new JSONArray().put(skipped.json()));
        LedgerStore.Event before = store.add(id, "expense", shared(trip, "m1", 103));
        JSONObject join = rule("m3", skipped.id).put("mode", "from_time")
                .put("effectiveAt", skipped.at).put("firstId", skipped.id);
        store.saveMemberPolicy(trip, null, join);
        LedgerTotals.MemberPolicy initial = store.memberPolicy(trip, "m3");
        store.setMemberPaused(trip, "m3", initial, true);
        LedgerStore.Event away = store.add(id, "expense", shared(trip, "m1", 105));
        try {
            store.setMemberPaused(trip, "m3", initial, false);
            throw new AssertionError("stale return accepted");
        } catch (IllegalStateException expected) {
            require(store.memberPolicy(trip, "m3").paused(), "stale return cleared pause");
        }
        store.setMemberPaused(trip, "m3", store.memberPolicy(trip, "m3"), false);
        LedgerStore.Event back = store.add(id, "expense", shared(trip, "m1", 107));
        store.saveMemberPolicy(trip, store.memberPolicy(trip, "m3"), join);
        store.setMemberPaused(trip, "m3", store.memberPolicy(trip, "m3"), true);
        LedgerStore.Event awayAgain = store.add(id, "expense", shared(trip, "m1", 109));
        LedgerStore.Trip smaller = store.removeEmptySeat(trip, 1);
        LedgerStore.Summary s = store.summary(id);
        LedgerTotals.MemberPolicy rule = s.memberPolicies.get("m3");
        require(s.memberPolicies.size() == 1 && rule.paused() && rule.pauseCount() == 2
                && rule.firstId.equals(skipped.id) && rule.excluded.contains(skipped.id)
                && LedgerTotals.share(smaller, s, find(s, before.id), 1, "CNY") == 51
                && LedgerTotals.share(smaller, s, find(s, away.id), 1, "CNY") == 0
                && LedgerTotals.share(smaller, s, find(s, back.id), 1, "CNY") == 53
                && LedgerTotals.share(smaller, s, find(s, awayAgain.id), 1, "CNY") == 0,
                "shrink or repeated departure changed seat, start, exceptions or split");
        require(store.mergeStrict(id, store.eventsJson(id)) == 0, "pause failed strict replay");

        LedgerStore.Trip asChen = new LedgerStore.Trip(id, smaller.name, "", "", smaller.secret, "m3",
                smaller.team, smaller.joinName, smaller.seatNames, smaller.removed);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LedgerBackup.write(out, new LedgerStore.Snapshot(asChen, store.snapshot(id).events));
        LedgerStore.Trip restored = store.importBackup(LedgerBackup.read(new ByteArrayInputStream(out.toByteArray())));
        LedgerTotals.MemberPolicy owner = store.memberPolicy(restored, "m1");
        require(owner.paused() && owner.pauses.equals(rule.pauses) && !owner.firstId.equals(skipped.id)
                && owner.excluded.contains(owner.firstId)
                && store.summary(restored.id).teamNet.get("m1").get("CNY") == -104,
                "restoring as the absent member moved charges or lost absence history");
        store.setMemberPaused(restored, "m1", owner, false);
        require(!store.memberPolicy(restored, "m1").paused()
                && store.summary(restored.id).teamNet.get("m1").get("CNY") == -104,
                "restored organizer could not return without repaying old expenses");
    }

    private static void removeMiddle(LedgerStore store) throws Exception {
        LedgerStore.Trip trip = store.createTeam("Reindex", Arrays.asList("Anna", "Ben", "Chen", "Dan"));
        String id = trip.id;
        LedgerStore.Event old = store.add(id, "expense", shared(trip, "m4", 49));
        store.edit(store.summary(id).visible.get(0), shared(trip, "m3", 53));
        LedgerStore.Event deleted = store.add(id, "expense", shared(trip, "m4", 17));
        store.add(id, "delete", new JSONObject().put("target", deleted.id));
        store.add(id, "opening", json("{'person':'m3','currency':'CNY','amount':800}"));
        store.add(id, "exchange", json("{'person':'m4','fromCurrency':'CNY','fromAmount':600,'toCurrency':'USD','toAmount':90}"));
        store.add(id, "transfer", json("{'from':'m3','to':'m4','currency':'CNY','amount':21}"));
        LedgerStore.Event custom = store.add(id, "expense", json("{'currency':'CNY','amount':8,'mode':'custom'," +
                "'splitOrder':['m4','m1','m2','m3']," +
                "'payer':'m4','shares':{'m1':3,'m2':0,'m3':4,'m4':1}}"));
        LedgerStore.Event multi = store.add(id, "expense", json("{'currency':'CNY','amount':5,'mode':'shared'," +
                "'splitOrder':['m4','m1','m2','m3'],'payments':{'m3':{'currency':'CNY','amount':5}," +
                "'m4':{'currency':'JPY','amount':1}},'shares':{'CNY':{'m4':2,'m1':1,'m2':1,'m3':1}," +
                "'JPY':{'m4':1,'m1':0,'m2':0,'m3':0}}}"));
        store.add(id, "member_policy", rule("m2", old.id));
        store.add(id, "member_policy", rule("m3", old.id).put("excluded", new JSONArray().put(old.id).put(multi.id)));
        String epoch = store.journalWindow(trip).epoch;
        String raw = store.eventsJson(id).toString();
        int count = store.events(id).size();
        LedgerStore.Trip next = store.removeEmptySeat(trip, 1);
        remapDraft(trip);
        require(store.teamReady(next) && next.people() == 3 && next.indexOf("m2") < 0
                        && "Chen".equals(next.nameOf("m3")) && "Dan".equals(next.nameOf("m4")),
                "wrong survivors after deleting a middle seat");
        require(epoch.equals(store.journalWindow(next).epoch) && trip.team.fingerprint.equals(next.team.fingerprint),
                "removing a vacancy rotated the journal or invalidated invitations");
        require(raw.equals(store.eventsJson(id).toString()) && store.snapshot(id).events.size() == count - 1
                        && store.mergeStrict(id, new JSONArray(raw)) == 0,
                "seat removal changed the wire log, retained a removed policy or prevented strict replay");
        LedgerStore.Summary summary = store.summary(id);
        require(summary.memberPolicies.size() == 1 && summary.memberPolicies.containsKey("m3"),
                "policy now applies to the wrong person");
        LedgerStore.Event edited = find(summary, old.id), split = find(summary, multi.id);
        require("m3".equals(edited.data.getString("payer")) && LedgerTotals.share(next, summary, edited, 0, "CNY") == 27 &&
                LedgerTotals.share(next, summary, edited, 1, "CNY") == 0 &&
                LedgerTotals.share(next, summary, edited, 2, "CNY") == 26, "edit or policy moved to another person");
        require("m4".equals(split.data.getJSONArray("splitOrder").getString(0)) &&
                "m4".equals(find(summary, custom.id).data.getJSONArray("splitOrder").getString(0)) &&
                LedgerTotals.share(next, summary, split, 2, "CNY") == 3 &&
                LedgerTotals.share(next, summary, split, 2, "JPY") == 1 &&
                LedgerTotals.share(next, summary, find(summary, custom.id), 1, "CNY") == 4,
                "rounding order, currency or custom values lost");
        require(summary.visible.size() == 6 && summary.teamCash.get("m4").get("USD") == 90L,
                "deleted records resurrected or exchange moved");
        store.edit(split, new JSONObject(split.data.toString()).put("note", "edited after removal"));
        summary = store.summary(id);
        LedgerStore.Event revised = find(summary, multi.id);
        require("m4".equals(revised.data.getJSONArray("splitOrder").getString(0)) &&
                LedgerTotals.share(next, summary, revised, 2, "JPY") == 1,
                "editing a sparse split changed the rounding order");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        LedgerBackup.write(bytes, store.snapshot(id));
        LedgerStore.Trip restored = store.importBackup(LedgerBackup.read(new ByteArrayInputStream(bytes.toByteArray())));
        LedgerStore.Summary replayed = store.summary(restored.id);
        require(replayed.visible.size() == summary.visible.size() && restored.people() == next.people()
                        && replayed.teamNet.size() == summary.teamNet.size()
                        && replayed.teamCash.size() == summary.teamCash.size(),
                "backup changed the shrunken team");
        for (int i = 0; i < next.people(); i++) {
            String member = next.member(i);
            String copy = restored.member(restored.team.names.indexOf(next.nameOf(member)));
            require(java.util.Objects.equals(replayed.teamNet.get(copy), summary.teamNet.get(member))
                            && java.util.Objects.equals(replayed.teamCash.get(copy), summary.teamCash.get(member)),
                    "backup reassigned a surviving member's debt or cash");
        }
        try {
            store.removeEmptySeat(trip, 1);
            throw new AssertionError("stale team accepted");
        } catch (IllegalArgumentException expected) {
            require(next.team.fingerprint.equals(store.getTrip(id).team.fingerprint)
                    && next.removed == store.getTrip(id).removed, "stale removal altered the team");
        }
    }

    private static void remapDraft(LedgerStore.Trip trip) {
        QuickEntryDrafts drafts = new QuickEntryDrafts(null);
        Bundle form = new Bundle();
        form.putString("amount", "23.46");
        form.putString("currency", "CNY");
        form.putString("note", "train");
        form.putString("payer", "m4");
        form.putStringArray("shares", new String[]{"1", "2", "3", "17.46"});
        form.putStringArray("payments", new String[]{"3", "2", "1", "17.46"});
        drafts.remember(trip.id, form);
        drafts.putPhoto(trip.id, "receipt");
        drafts.removeSeat(trip, 1);
        Bundle restored = drafts.form(trip.id);
        require("23.46".equals(restored.getString("amount")) && "train".equals(restored.getString("note")) &&
                "CNY".equals(restored.getString("currency")) && "receipt".equals(drafts.photo(trip.id)) &&
                "m4".equals(restored.getString("payer")) && "m1".equals(QuickEntryDrafts.remapPayer(trip, 1, "m2"))
                && !restored.containsKey("shares") && !restored.containsKey("payments"), "stale seat in draft");
    }

    private static void rejectLoss(LedgerStore store) throws Exception {
        for (String kind : Arrays.asList("deleted", "edited", "custom", "transfer")) {
            LedgerStore.Trip trip = store.createTeam(kind, Arrays.asList("A", "B", "C"));
            String id = trip.id;
            store.add(id, "member_policy", rule("m2", ""));
            if ("custom".equals(kind)) {
                store.add(id, "expense", json("{'currency':'CNY','amount':8,'mode':'custom','payer':'m1','shares':{'m2':8}}"));
            } else if ("transfer".equals(kind)) {
                store.add(id, "transfer", json("{'from':'m3','to':'m2','currency':'CNY','amount':1}"));
            } else {
                LedgerStore.Event paid = store.add(id, "expense", shared(trip, "m2", 300));
                if ("deleted".equals(kind)) store.add(id, "delete", new JSONObject().put("target", paid.id));
                else store.edit(store.summary(id).visible.get(0), shared(trip, "m3", 301));
            }
            String before = store.eventsJson(id).toString(), epoch = store.journalWindow(trip).epoch;
            try {
                store.removeEmptySeat(trip, 1);
                throw new AssertionError("accepted unsafe removal: " + kind);
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("关联历史流水") && before.equals(store.eventsJson(id).toString())
                        && epoch.equals(store.journalWindow(trip).epoch), "failed removal was not atomic: " + kind);
            }
        }
    }

    private static void solo(LedgerStore store) throws Exception {
        LedgerStore.Trip trip = store.createOpenTeam("Solo", "Anna", 2);
        LedgerStore.Event bill = store.add(trip.id, "expense", shared(trip, "m1", 101));
        store.saveMemberPolicy(trip, null, rule("m1", bill.id));
        LedgerStore.Trip solo = store.removeEmptySeat(trip, 1);
        LedgerStore.Summary summary = store.summary(solo.id);
        require(solo.people() == 1 && "personal".equals(summary.visible.get(0).data.getString("mode")) &&
                summary.visible.get(0).data.getJSONObject("shares").getLong("m1") == 101, "solo share changed");
    }

    private static LedgerStore.Event find(LedgerStore.Summary summary, String id) {
        for (LedgerStore.Event e : summary.visible) if (id.equals(e.id)) return e;
        throw new AssertionError("event missing " + id);
    }

    private static JSONObject shared(LedgerStore.Trip trip, String payer, long amount) throws Exception {
        return new JSONObject().put("payer", payer).put("mode", "shared").put("currency", "CNY")
                .put("amount", amount).put("shares", trip.team.shares(amount, payer, false));
    }

    private static JSONObject rule(String member, String exclude) throws Exception {
        JSONArray excluded = new JSONArray();
        if (!exclude.isEmpty()) excluded.put(exclude);
        return new JSONObject().put("target", member).put("mode", "all_history").put("effectiveAt", 0)
                .put("excluded", excluded);
    }

    private static JSONObject json(String raw) throws Exception { return new JSONObject(raw.replace((char) 39, '"')); }
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
