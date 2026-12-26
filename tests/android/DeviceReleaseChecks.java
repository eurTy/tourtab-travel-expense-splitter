package com.rideledger;

import android.content.Context;
import com.rideledger.TeamChecks.Device;
import com.rideledger.TeamChecks.Pair;
import org.json.JSONArray;
import org.json.JSONObject;

import static com.rideledger.TeamChecks.exchange;
import static com.rideledger.TeamChecks.record;

/** The organizer, old and replacement phones use distinct stores and device identities. */
final class DeviceReleaseChecks {
    static void run(Context base, PeerProtocolChecks.Sink sink) {
        sink.check("release: old phone notified on reconnect, no rebinding after restart or local deletion", () -> {
            try (Device host = new Device(base); Device old = new Device(base); Device next = new Device(base)) {
                host.trip = host.store.createOpenTeam("换手机", "甲", 2);
                String id = host.trip.id;
                record(host, "CNY", 500, "first");
                join(old, host, "乙");
                require(old.count() == 1 && !old.store.releaseSeat(old.trip, 1), "member released a seat");
                require(!host.store.releaseSeat(host.trip, 0) && host.store.releaseSeat(host.trip, 1) &&
                        !host.store.releaseSeat(host.trip, 1), "unexpected release result");
                host.reopen();
                record(host, "CNY", 600, "after");
                record(old, "CNY", 700, "offline");
                Pair refused = exchange(old, host);
                require(!refused.complete() && refused.clientError instanceof TeamProtocol.Admission &&
                        ((TeamProtocol.Admission) refused.clientError).reason == TeamProtocol.Admission.Reason.RELEASED,
                        "release notification missing: " + refused);
                old.reopen();
                require(!old.store.teamReady(old.trip) && old.store.seatReleased(old.trip) &&
                        host.count() == 2 && old.count() == 2 && host.store.teamSeatCount(id) == 1,
                        "released phone rejoined or exchanged history");
                old.store.deleteTrip(id);
                try {
                    old.store.joinTrip(host.store.inviteCode(host.trip), "乙");
                    throw new AssertionError("local deletion forgot the release");
                } catch (IllegalArgumentException expected) {
                    require(expected.getMessage().contains("已释放"), "wrong release notice");
                }
                join(next, host, "乙");
                require(next.count() == 2 && "m2".equals(next.trip.localPerson) &&
                        next.store.summary(id).spent.get("CNY") == 1100L, "replacement lost history");
            }
        });
        sink.check("release: stale roster ignored and signed change forwarded without organizer", () -> {
            try (Device host = new Device(base); Device old = new Device(base);
                 Device relay = new Device(base); Device next = new Device(base)) {
                host.trip = host.store.createOpenTeam("转发", "甲", 3);
                String id = host.trip.id;
                join(old, host, "乙");
                join(relay, host, "丙");
                JSONArray stale = relay.store.teamSeats(id);
                require(host.store.releaseSeat(host.trip, 1), "release failed");
                JSONObject released = host.store.allocation(host.trip);
                require(exchange(relay, host).complete() && host.store.teamSeatCount(id) == 2 &&
                        relay.store.teamSeatCount(id) == 2, "stale roster restored a seat");
                join(next, host, "乙");
                record(next, "CNY", 301, "new");
                require(exchange(next, relay).complete() && relay.count() == 1, "replacement did not reach relay");
                relay.reopen();
                require(!relay.store.acceptAllocation(relay.trip, released) &&
                        !relay.store.acceptRoster(relay.trip, stale) && relay.store.seat(id, old.id.deviceId) == null &&
                        relay.store.seat(id, next.id.deviceId) != null, "older allocation replaced the new device");
                require(!exchange(relay, old).complete() && old.store.seatReleased(old.trip) && old.count() == 0,
                        "reverse contact missed the release");
            }
        });
        sink.check("release: simultaneous vacancies keep member identity, policy and interrupted replacement", () -> {
            try (Device host = new Device(base); Device b = new Device(base); Device c = new Device(base);
                 Device replacement = new Device(base)) {
                host.trip = host.store.createOpenTeam("多席位", "甲", 3);
                join(b, host, "乙");
                join(c, host, "丙");
                LedgerStore.Event before = record(host, "CNY", 930, "before");
                host.store.saveMemberPolicy(host.trip, null, new JSONObject().put("target", "m3")
                        .put("mode", "after_join").put("effectiveAt", before.at + 1));
                require(host.store.releaseSeat(host.trip, 1) && host.store.releaseSeat(host.trip, 2), "release failed");
                replacement.trip = replacement.store.joinTrip(host.store.inviteCode(host.trip), "丙");
                require(!exchange(replacement, host, "", "drop-second-frame").complete(), "lost reply not exercised");
                host.reopen();
                replacement.reopen();
                require(exchange(replacement, host).complete(), "replacement retry failed");
                replacement.reopen();
                LedgerStore.Summary summary = replacement.store.summary(host.trip.id);
                require("m3".equals(replacement.trip.localPerson) && host.store.teamSeatCount(host.trip.id) == 2 &&
                        LedgerTotals.share(replacement.trip, summary, summary.visible.get(0), 2, "CNY") == 0,
                        "replacement inherited the wrong member's share");
            }
        });
        sink.check("release: only the previous name can reclaim a reserved seat while fresh seats remain open", () -> {
            try (Device host = new Device(base); Device old = new Device(base); Device newcomer = new Device(base);
                 Device replacement = new Device(base)) {
                host.trip = host.store.createOpenTeam("保留原成员", "甲", 3);
                String id = host.trip.id;
                join(old, host, "Taylor");
                record(host, "CNY", 810, "shared");
                require(host.store.releaseSeat(host.trip, 1), "could not reserve the seat");
                host.reopen();
                join(newcomer, host, "丙");
                require("m3".equals(newcomer.trip.localPerson) && "Taylor".equals(host.store.reservedSeatName(host.trip, 1)),
                        "a new member took over an existing member's history");
                replacement.trip = replacement.store.joinTrip(host.store.inviteCode(host.trip), "丁");
                Pair denied = exchange(replacement, host);
                require(denied.clientError instanceof TeamProtocol.Admission &&
                        ((TeamProtocol.Admission) denied.clientError).reason == TeamProtocol.Admission.Reason.ORIGINAL_NAME_REQUIRED &&
                        replacement.count() == 0 && host.store.teamSeatCount(id) == 2, "unrelated name inherited a seat");
                join(replacement, host, "  taylor  ");
                require("m2".equals(replacement.trip.localPerson) && replacement.count() == 1 &&
                        host.store.reservedSeatName(host.trip, 1).isEmpty(), "name correction did not restore the original seat");
            }
        });
        sink.check("release: deleting an earlier empty seat preserves remaining reservations", () -> {
            try (Device host = new Device(base); Device b = new Device(base); Device c = new Device(base);
                 Device replacement = new Device(base)) {
                host.trip = host.store.createOpenTeam("缩减与换机", "甲", 3);
                join(b, host, "乙");
                join(c, host, "丙");
                require(host.store.releaseSeat(host.trip, 1) && host.store.releaseSeat(host.trip, 2), "release failed");
                host.trip = host.store.removeEmptySeat(host.trip, 1);
                require("丙".equals(host.store.reservedSeatName(host.trip, 1)), "surviving reservation lost after shrink");
                join(replacement, host, "丙");
                require("m2".equals(replacement.trip.localPerson), "replacement seat was not reindexed");
            }
        });
        sink.check("release: preassigned seats and old database upgrade preserve existing grants", () -> {
            try (Device host = new Device(base); Device old = new Device(base); Device next = new Device(base)) {
                host.create();
                old.enroll(host, 2);
                host.store.getWritableDatabase().execSQL("DROP TABLE team_releases");
                host.store.getWritableDatabase().execSQL("DROP TABLE team_allocations");
                host.store.getWritableDatabase().setVersion(9);
                host.reopen();
                require(exchange(old, host).complete() && host.store.allocation(host.trip) == null,
                        "upgrade changed an intact roster");
                require(host.store.releaseSeat(host.trip, 2), "release after upgrade failed");
                next.enroll(host, 2);
                require(!exchange(old, next).complete() && old.store.seatReleased(old.trip) &&
                        exchange(host, next).complete(), "fixed-seat replacement failed");
            }
        });
    }

    private static void join(Device guest, Device host, String name) throws Exception {
        guest.trip = guest.store.joinTrip(host.store.inviteCode(host.trip), name);
        Pair result = exchange(guest, host);
        require(result.complete(), "enrollment failed: " + result);
        guest.reopen();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
