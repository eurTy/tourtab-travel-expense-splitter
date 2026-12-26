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
            reindex(store);
            rejectLoss(store);
            solo(store);
        } finally {
            store.close();
            KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            keys.deleteEntry("ride-ledger-team-" + PeerIdentity.deviceId(context));
            context.cleanup();
        }
    }

    private static void reindex(LedgerStore store) throws Exception {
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
        int count = store.events(id).size();
        LedgerStore.Trip next = store.removeEmptySeat(trip, 1);
        remapDraft(trip);
        require(store.teamReady(next) && "Chen".equals(next.nameOf("m2")) && "Dan".equals(next.nameOf("m3")),
                "wrong survivors after deleting a middle seat");
        require(!epoch.equals(store.journalWindow(next).epoch), "journal did not rotate");
        require(store.events(id).size() == count - 1 && store.mergeStrict(id, store.eventsJson(id)) == 0,
                "the complete rewritten journal failed strict replay");
        LedgerStore.Summary summary = store.summary(id);
        require(summary.memberPolicies.size() == 1 && summary.memberPolicies.containsKey("m2"),
                "policy now applies to the wrong person");
        LedgerStore.Event edited = find(summary, old.id), split = find(summary, multi.id);
        require("m2".equals(edited.data.getString("payer")) && LedgerTotals.share(next, summary, edited, 0, "CNY") == 27 &&
                LedgerTotals.share(next, summary, edited, 1, "CNY") == 0 &&
                LedgerTotals.share(next, summary, edited, 2, "CNY") == 26, "edit or policy moved to another person");
        require("m3".equals(split.data.getJSONArray("splitOrder").getString(0)) &&
                "m3".equals(find(summary, custom.id).data.getJSONArray("splitOrder").getString(0)) &&
                LedgerTotals.share(next, summary, split, 2, "CNY") == 3 &&
                LedgerTotals.share(next, summary, split, 2, "JPY") == 1 &&
                LedgerTotals.share(next, summary, find(summary, custom.id), 1, "CNY") == 4,
                "rounding order, currency or custom values lost");
        require(summary.visible.size() == 6 && summary.teamCash.get("m3").get("USD") == 90L,
                "deleted records resurrected or exchange moved");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        LedgerBackup.write(bytes, store.snapshot(id));
        LedgerStore.Trip restored = store.importBackup(LedgerBackup.read(new ByteArrayInputStream(bytes.toByteArray())));
        LedgerStore.Summary replayed = store.summary(restored.id);
        require(replayed.teamNet.equals(summary.teamNet) && replayed.teamCash.equals(summary.teamCash) &&
                replayed.visible.size() == summary.visible.size(), "backup changed the shrunken team");
        try {
            store.removeEmptySeat(trip, 1);
            throw new AssertionError("stale team accepted");
        } catch (IllegalArgumentException expected) {
            require(next.team.fingerprint.equals(store.getTrip(id).team.fingerprint), "stale removal altered the team");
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
                "m3".equals(restored.getString("payer")) && "m1".equals(QuickEntryDrafts.remapPayer(trip, 1, "m2"))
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
        store.add(trip.id, "expense", shared(trip, "m1", 101));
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
