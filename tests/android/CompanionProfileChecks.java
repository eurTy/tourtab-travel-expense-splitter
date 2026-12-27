package com.rideledger;

import android.content.Context;
import android.content.SharedPreferences;

import com.rideledger.CompanionProfiles.Profile;
import com.rideledger.TeamChecks.Device;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.rideledger.TeamChecks.exchange;
import static com.rideledger.TeamChecks.record;

/** Isolated installations, real enrollment, journal exchange and SQLite replay. */
final class CompanionProfileChecks {
    static void run(Context base, PeerProtocolChecks.Sink sink) {
        sink.check("companions: namesakes, aliases, rejoining and deleted trips", () -> namesakes(base));
        sink.check("companions: reinstall, merge, removal and split preserve seats, balances and sync",
                () -> replacement(base));
    }

    private static void namesakes(Context base) throws Exception {
        try (Device host = new Device(base); Device first = new Device(base); Device other = new Device(base)) {
            try {
                CompanionProfiles contacts = profiles(host);
                host.trip = host.store.createOpenTeam("海岸", "Lea", 2);
                first.trip = first.store.joinTrip(host.store.inviteCode(host.trip), "Noah");
                require(profiles(first).list(false).isEmpty(), "pending join counted as a trip");
                enroll(host, first);
                String firstTrip = host.trip.id;
                host.trip = host.store.createOpenTeam("雪山", "Lea", 2);
                join(host, other, "Noah");
                List<Profile> names = contacts.list(false);
                Profile a = find(names, first), b = find(names, other);
                require(names.size() == 2 && !a.id.equals(b.id) && a.name.equals("Noah") && b.name.equals("Noah")
                        && a.lastTrip.equals("海岸") && b.lastTrip.equals("雪山"), "namesakes auto-merged or mislabeled");
                try {
                    contacts.merge(Arrays.asList(a.id, a.id));
                    throw new AssertionError("same identity merged twice");
                } catch (IllegalArgumentException expected) {
                    require(contacts.list(false).size() == 2, "failed merge changed the profiles");
                }
                contacts.setAlias(a.id, "老友");
                host.reopen();
                contacts = profiles(host);
                require(find(contacts.list(false), first).name.equals("老友")
                        && find(contacts.list(false), other).name.equals("Noah"), "alias leaked to a namesake");

                // Same installation under another nickname is still one companion.
                host.trip = host.store.createOpenTeam("湖畔", "Lea", 2);
                join(host, first, "Noah Chen");
                names = contacts.list(false);
                a = find(names, first);
                require(names.size() == 2 && a.tripCount == 2 && a.name.equals("老友")
                        && a.originalName.equals("Noah Chen") && a.lastTrip.equals("湖畔")
                        && names.get(0).id.equals(a.id), "repeat trip lost the alias, latest name or ordering");
                contacts.setAlias(a.id, "");
                require(find(contacts.list(false), first).name.equals("Noah Chen"), "clearing alias hid latest name");
                require(host.store.deleteTrip(firstTrip) && host.store.teamSeatCount(firstTrip) > 0,
                        "fixture missing retained seat after deletion");
                require(find(contacts.list(false), first).tripCount == 1, "deleted trip counted via retained seat");
                require(host.store.deleteTrip(host.trip.id) && contacts.list(false).size() == 1
                        && find(contacts.list(false), other).tripCount == 1, "orphaned identity still selectable");
            } finally { clearProfiles(host, first, other); }
        }
    }

    private static void replacement(Context base) throws Exception {
        try (Device host = new Device(base); Device old = new Device(base); Device fresh = new Device(base)) {
            try {
                host.trip = host.store.createOpenTeam("环岛", "Lea", 2);
                String trip = host.trip.id;
                join(host, old, "Noah");
                record(host, "CNY", 12000, "住宿");
                require(exchange(host, old).complete(), "pre-reinstall sync failed");
                require(host.store.releaseSeat(host.trip, 1), "old seat not released");
                host.reopen();
                join(host, fresh, "Noah");
                require(fresh.count() == 1 && !fresh.id.deviceId.equals(old.id.deviceId), "replacement not isolated");
                record(fresh, "CNY", 2000, "交通");
                require(exchange(fresh, host).complete() && host.count() == 2, "replacement did not sync");

                // TeamChecks.exchange runs below the coordinator. Seed its UI checkpoint from the real journal tip.
                LedgerStore.SyncPoint tip = host.store.snapshot(trip).syncPoint;
                SharedPreferences checks = host.context.getSharedPreferences("peer_checkpoints", Context.MODE_PRIVATE);
                String key = trip + "/" + host.trip.team.fingerprint + "/" + host.id.deviceId + "/" + fresh.id.deviceId;
                long now = System.currentTimeMillis();
                require(checks.edit().putLong(key, tip.row).putString(key + "/event", tip.event)
                        .putLong(key + "/checked_at", now).commit(), "checkpoint fixture failed");
                Map<String, ?> checkpoints = checks.getAll();
                String seats = host.store.teamSeats(trip).toString();
                String allocation = host.store.allocation(host.trip).toString();
                String events = journal(host, trip);
                String epoch = fresh.store.journalWindow(fresh.trip).epoch;
                LedgerStore.JournalPosition cursor = host.store.journalCursor(trip, fresh.id.deviceId, epoch);
                require(cursor.seq > 0 && tip.row > 0 && SyncEngine.confirmedThrough(host.context, host.store, host.trip)
                        == tip.row, "fixture needs a real cursor and confirmed events");
                checkTotals(host, trip);

                CompanionProfiles contacts = profiles(host);
                List<Profile> separate = contacts.list(false);
                Profile before = find(separate, old), after = find(separate, fresh);
                require(separate.size() == 2 && before.name.equals("Noah") && after.name.equals("Noah")
                        && after.lastCheckedAt == now, "lost the historical or current binding");
                contacts.setAlias(before.id, "旧机");
                contacts.setAlias(after.id, "新机");
                List<String> ids = Arrays.asList(before.id, after.id);
                require(contacts.combinedTripCount(ids) == 1, "replacement double-counted in preview");
                String merged = contacts.merge(ids);
                contacts.setAlias(merged, "同行者");
                host.reopen();
                contacts = profiles(host);
                List<Profile> joined = contacts.list(false);
                Profile combined = find(joined, fresh);
                require(joined.size() == 1 && combined.id.equals(merged) && combined.deviceCount == 2
                        && combined.deviceIds.contains(old.id.deviceId) && combined.tripCount == 1
                        && combined.name.equals("同行者"), "merged identity did not survive reopening");
                require(find(profiles(fresh).list(false), host).name.equals("Lea")
                        && fresh.store.getTrip(trip).nameOf("m2").equals("Noah"),
                        "local alias changed the remote ledger or guest's address book");
                try {
                    contacts.setRemoved(before.id, true);
                    throw new AssertionError("stale single-device action accepted");
                } catch (IllegalArgumentException expected) {
                    require(contacts.list(true).isEmpty(), "stale action hid the merged profile");
                }
                contacts.setRemoved(merged, true);
                contacts = profiles(host);
                require(contacts.list(false).isEmpty() && contacts.list(true).size() == 1
                        && find(contacts.list(true), old).id.equals(merged), "removal lost the group");
                contacts.setRemoved(merged, false);
                require(contacts.list(true).isEmpty() && find(contacts.list(false), fresh).name.equals("同行者"),
                        "restore lost the group alias");
                require(seats.equals(host.store.teamSeats(trip).toString())
                        && allocation.equals(host.store.allocation(host.trip).toString())
                        && events.equals(journal(host, trip)) && checkpoints.equals(checks.getAll())
                        && cursor.matches(host.store.journalCursor(trip, fresh.id.deviceId, epoch))
                        && tip.row == SyncEngine.confirmedThrough(host.context, host.store, host.trip),
                        "local profile edit changed roster, accounting or sync state");
                checkTotals(host, trip);
                TeamChecks.Pair denied = exchange(old, host);
                require(!denied.complete() && denied.clientError instanceof TeamProtocol.Admission
                        && ((TeamProtocol.Admission) denied.clientError).reason == TeamProtocol.Admission.Reason.RELEASED,
                        "profile merge revived a released device");
                require(exchange(host, fresh).complete() && host.count() == 2 && fresh.count() == 2,
                        "profile merge interrupted ordinary synchronization or duplicated events");
                checkTotals(fresh, trip);

                host.trip = host.store.createOpenTeam("再出发", "Lea", 2);
                join(host, fresh, "Noah");
                require(contacts.list(false).size() == 1 && find(contacts.list(false), fresh).tripCount == 2,
                        "a new trip bypassed the merged profile");
                contacts.split(merged);
                List<Profile> split = profiles(host).list(false);
                require(split.size() == 2 && find(split, old).name.equals("旧机") && find(split, old).tripCount == 1
                        && find(split, fresh).name.equals("新机") && find(split, fresh).tripCount == 2,
                        "split did not restore per-device aliases or counts");
                checkTotals(host, trip);
                require(events.equals(journal(host, trip)) && seats.equals(host.store.teamSeats(trip).toString())
                        && host.store.deleteTrip(trip) && contacts.list(false).size() == 1
                        && find(contacts.list(false), fresh).tripCount == 1, "deleted release counted or old trip changed");
            } finally { clearProfiles(host, old, fresh); }
        }
    }

    private static void checkTotals(Device device, String trip) {
        LedgerStore.Summary summary = device.store.summary(trip);
        require(summary.spent.get("CNY") == 14000L && summary.teamNet.get("m1").get("CNY") == 5000L
                && summary.teamNet.get("m2").get("CNY") == -5000L
                && summary.teamCash.get("m1").get("CNY") == -12000L
                && summary.teamCash.get("m2").get("CNY") == -2000L, "actual payments or split changed");
    }

    private static String journal(Device device, String trip) throws Exception {
        StringBuilder log = new StringBuilder();
        for (LedgerStore.Event event : device.store.events(trip)) log.append(event.json()).append('\n');
        return log.toString();
    }

    private static void join(Device host, Device peer, String name) throws Exception {
        peer.trip = peer.store.joinTrip(host.store.inviteCode(host.trip), name);
        enroll(host, peer);
    }

    private static void enroll(Device host, Device peer) throws Exception {
        require(exchange(peer, host).complete(), "enrollment failed");
        peer.reopen();
        require(peer.store.teamReady(peer.trip), "guest seat not persisted");
    }

    private static CompanionProfiles profiles(Device device) {
        return new CompanionProfiles(device.context, device.store);
    }

    private static Profile find(List<Profile> profiles, Device device) {
        for (Profile profile : profiles) if (profile.deviceIds.contains(device.id.deviceId)) return profile;
        throw new AssertionError("missing companion");
    }

    private static void clearProfiles(Device... devices) {
        for (Device device : devices)
            device.context.getSharedPreferences("companion_profiles", Context.MODE_PRIVATE).edit().clear().commit();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
