package com.rideledger;

import android.content.Context;
import com.rideledger.TeamChecks.Device;
import com.rideledger.TeamChecks.Pair;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Collections;

import static com.rideledger.TeamChecks.exchange;
import static com.rideledger.TeamChecks.record;

/** Each phone has an independent store. Membership changes must propagate through ordinary peers. */
final class DeviceReleaseChecks {
    static void run(Context base, PeerProtocolChecks.Sink sink) {
        sink.check("team: a single remaining member has the same vacancy controls as the starter", () -> {
            originalInvitation(base, false);
            originalInvitation(base, true);
            try (Device first = new Device(base); Device member = new Device(base)) {
                first.trip = first.store.createOpenTeam("最后一席", "甲", 2);
                join(member, first, "乙");
                record(member, "CNY", 503, "出行");
                require(member.store.releaseSeat(member.trip, 0), "release unavailable");
                member.trip = member.store.removeEmptySeat(member.trip, 0);
                member.reopen();
                require(member.trip.people() == 1 && "m2".equals(member.trip.member(0))
                        && member.store.teamReady(member.trip)
                        && member.store.summary(member.trip.id).teamCash.get("m2").get("CNY") == -503L,
                        "sole remaining member lost identity or payment");
            }
        });
        sink.check("team: teammate registers a peer and replaces the first phone via a relay", () -> replaceCreator(base));
        sink.check("team: fixed-seat peers remove a middle vacancy without renumbering or losing sync", () -> removeMiddle(base));
        sink.check("team: independent offline removals converge, sparse seats survive backup and re-split",
                () -> concurrentRemovals(base));
        sink.check("release: old phone notified on reconnect, no rebinding after restart or local deletion", () -> {
            try (Device host = new Device(base); Device old = new Device(base); Device next = new Device(base)) {
                host.trip = host.store.createOpenTeam("换手机", "甲", 2);
                String id = host.trip.id;
                record(host, "CNY", 500, "first");
                join(old, host, "乙");
                require(old.count() == 1 && !old.store.releaseSeat(old.trip, 1), "member released its own device");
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
                for (LedgerStore.CompanionVisit visit : host.store.companionVisits())
                    require(!visit.device.equals(b.id.deviceId), "removed reservation returned in companion history");
                join(replacement, host, "丙");
                require("m3".equals(replacement.trip.localPerson) && replacement.trip.people() == 2,
                        "replacement moved from its original seat");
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

    private static void originalInvitation(Context base, boolean open) throws Exception {
        try (Device host = new Device(base); Device guest = new Device(base)) {
            host.trip = open ? host.store.createOpenTeam("开放", "甲", 3)
                    : host.store.createTeam("固定", Arrays.asList("甲", "乙", "丙"));
            String invite = host.store.inviteCode(host.trip);
            LedgerStore.Event paid = record(host, "CNY", 101, "删位前");
            host.trip = host.store.removeEmptySeat(host.trip, 1);
            host.reopen();
            if (!open) {
                try (Device removed = new Device(base)) {
                    removed.trip = removed.store.joinTrip(invite, "m2");
                    require(!exchange(removed, host).complete() && !removed.store.teamReady(removed.trip)
                            && removed.count() == 0, "old invitation resurrected a removed seat");
                }
            }
            guest.trip = guest.store.joinTrip(invite, open ? "丙" : "m3");
            Pair first = exchange(guest, host);
            require(first.complete(), "original invitation failed after removing a vacancy: " + first);
            guest.reopen();
            LedgerStore.Summary summary = guest.store.summary(host.trip.id);
            require(guest.store.teamReady(guest.trip) && guest.trip.people() == 2 && "m3".equals(guest.trip.localPerson)
                            && guest.trip.indexOf("m2") < 0 && summary.visible.size() == 1
                            && paid.id.equals(summary.visible.get(0).id) && summary.teamNet.get("m3").get("CNY") == -50L,
                    "old invitation moved a member or lost the original bill");
            new LedgerActions(guest.store).expense(guest.trip, "m3", "USD", "1.01", false, "删位后");
            require(exchange(guest, host).complete() && host.count() == 2 &&
                            host.store.summary(host.trip.id).teamNet.equals(guest.store.summary(guest.trip.id).teamNet),
                    "old invitation could not sync the new expense");
        }
    }

    private static void replaceCreator(Context base) throws Exception {
        try (Device first = new Device(base); Device member = new Device(base);
             Device relay = new Device(base); Device fresh = new Device(base)) {
            first.trip = first.store.createOpenTeam("原名接管", "A-Lin", 4);
            String id = first.trip.id;
            LedgerStore.Event original = record(first, "CNY", 1001, "旧账");
            join(member, first, "Noah");
            relay.trip = relay.store.joinTrip(member.store.inviteCode(member.trip), "星");
            require(!relay.store.teamReady(relay.trip) && !relay.store.releaseSeat(relay.trip, 0),
                    "pending phone managed the team");
            Pair registered = exchange(relay, member);
            require(registered.complete() && relay.count() == 1, "teammate enrollment failed: " + registered);
            relay.reopen();
            member.reopen();
            require(exchange(relay, first).complete() && first.store.teamSeatCount(id) == 3,
                    "original phone did not learn the third grant");
            require(fresh.store.previewInvite(member.store.inviteCode(member.trip)).seatNames.isEmpty(),
                    "occupied or unused seats offered for takeover");

            member.store.setMemberPaused(member.trip, "m3", null, true);
            require(member.store.releaseSeat(member.trip, 0), "teammate could not release creator");
            require(exchange(relay, member).complete(), "replacement eligibility did not propagate");
            relay.reopen();
            String invite = relay.store.inviteCode(relay.trip);
            LedgerStore.Trip preview = fresh.store.previewInvite(invite);
            require(id.equals(preview.id) && preview.seatNames.equals(Collections.singletonMap("m1", "A-Lin"))
                            && relay.store.memberPolicy(relay.trip, "m3").paused(),
                    "invitation did not isolate the original name or relay lost the pause");
            require(!exchange(first, relay).complete(), "released creator still synchronized");
            first.reopen();
            require(first.store.seatReleased(first.trip) && !first.store.teamReady(first.trip)
                            && !first.store.releaseSeat(first.trip, 1),
                    "released creator retained roster authority");
            reject(() -> first.store.removeEmptySeat(first.trip, 3), "released creator removed a vacancy");
            reject(() -> first.store.setMemberPaused(first.trip, "m2", null, true), "released creator paused a peer");

            // A fresh vacancy also exists. A name match must reclaim m1, not allocate m4.
            fresh.trip = fresh.store.joinTrip(invite, "  A Lin  ");
            require(!fresh.store.teamReady(fresh.trip) && fresh.count() == 0, "preview bypassed registration");
            Pair accepted = exchange(fresh, relay);
            require(accepted.complete(), "original name was not recognized: " + accepted);
            fresh.reopen();
            require("m1".equals(fresh.trip.localPerson) && "A-Lin".equals(fresh.trip.nameOf("m1"))
                            && fresh.count() == 2 && original.id.equals(fresh.store.summary(id).visible.get(0).id)
                            && fresh.store.summary(id).teamCash.get("m1").get("CNY") == -1001L,
                    "replacement lost the original seat, canonical name, payment or policy");
            require(exchange(fresh, member).complete() && member.store.seat(id, first.id.deviceId) == null
                            && member.store.seat(id, fresh.id.deviceId).getInt("seat") == 0
                            && member.store.previewInvite(member.store.inviteCode(member.trip)).seatNames.isEmpty(),
                    "replacement did not propagate or old name is still offered");
            record(fresh, "USD", 127, "新账");
            require(exchange(fresh, member).complete() && member.count() == fresh.count()
                            && !exchange(first, fresh).complete() && first.count() == 1,
                    "old phone regained access or replacement cannot sync");
        }
    }

    static void removeMiddle(Context base) throws Exception {
        try (Device first = new Device(base); Device member = new Device(base); Device last = new Device(base)) {
            first.trip = first.store.createTeam("固定成员", Arrays.asList("甲", "乙", "丙", "丁"));
            String id = first.trip.id;
            member.enroll(first, 2);
            member.reopen();
            LedgerStore.Event old = record(member, "CNY", 101, "原始平摊");
            last.enroll(member, 3);
            Pair enrolled = exchange(last, first);
            require(enrolled.complete() && first.store.teamSeatCount(id) == 3,
                    "fixed-team enrollment was not accepted by the creator: " + enrolled
                            + ", seats=" + first.store.teamSeatCount(id));
            member.reopen();
            require(LedgerTotals.share(member.trip, member.store.summary(id), old, 1, "CNY") == 25,
                    "fixture did not include the unregistered middle seat");
            reject(() -> member.store.removeEmptySeat(member.trip, 3), "removed an occupied seat");
            member.trip = member.store.removeEmptySeat(member.trip, 1);
            require(exchange(member, last).complete() && exchange(last, first).complete(),
                    "vacancy removal did not reach the original phone through a peer");
            for (Device device : Arrays.asList(first, member, last)) {
                device.reopen();
                LedgerStore.Trip trip = device.trip;
                require(id.equals(trip.id) && trip.people() == 3 && "m1".equals(trip.member(0))
                                && "m3".equals(trip.member(1)) && "m4".equals(trip.member(2))
                                && trip.indexOf("m2") < 0 && "丁".equals(trip.nameOf("m4"))
                                && device.store.seat(id, member.id.deviceId).getInt("seat") == 2
                                && device.store.seat(id, last.id.deviceId).getInt("seat") == 3,
                        "shrinking changed the team, physical seats or visible order");
                LedgerStore.Summary summary = device.store.summary(id);
                LedgerStore.Event expense = summary.visible.get(0);
                require(summary.visible.size() == 1 && expense.id.equals(old.id) && old.at == expense.at
                                && "m3".equals(expense.data.getString("payer"))
                                && summary.teamCash.get("m3").get("CNY") == -101L
                                && LedgerTotals.share(trip, summary, expense, 0, "CNY") == 34
                                && LedgerTotals.share(trip, summary, expense, 1, "CNY") == 34
                                && LedgerTotals.share(trip, summary, expense, 2, "CNY") == 33,
                        "original payment, split remainder or event identity changed");
            }
            require("m3".equals(member.trip.localPerson) && "m4".equals(last.trip.localPerson),
                    "surviving device identity changed");
            new LedgerActions(last.store).expense(last.trip, "m4", "USD", "1.01", false, "缩编后");
            require(exchange(last, member).complete() && exchange(member, first).complete()
                            && first.store.summary(id).visible.size() == 2
                            && first.store.summary(id).teamNet.equals(last.store.summary(id).teamNet)
                            && first.store.summary(id).teamNet.get("m4").get("USD") == 68L,
                    "subsequent expense resurrected a vacancy or stopped synchronizing");
            require(member.store.releaseSeat(member.trip, 2) && member.store.seat(id, last.id.deviceId) == null
                            && member.store.teamReady(member.trip) && !exchange(last, member).complete()
                            && last.store.seatReleased(last.trip),
                    "visible release index did not refer to the surviving physical seat");
        }
    }

    private static void concurrentRemovals(Context base) throws Exception {
        try (Device a = new Device(base); Device b = new Device(base); Device c = new Device(base)) {
            a.trip = a.store.createTeam("离线调整", Arrays.asList("甲", "乙", "丙", "丁", "戊"));
            String id = a.trip.id;
            LedgerStore.Event old = record(a, "CNY", 101, "原账");
            b.enroll(a, 2);
            c.enroll(a, 4);
            require(exchange(b, c).complete() && exchange(b, a).complete(), "initial roster did not converge");
            for (Device phone : Arrays.asList(a, b, c)) {
                phone.reopen();
                require(phone.store.teamSeatCount(id) == 3 && phone.trip.people() == 5 && phone.count() == 1,
                        "phones must start from the same five-seat journal");
            }

            // Neither writer has seen the other removal. The third phone retains the old roster.
            a.trip = a.store.removeEmptySeat(a.trip, 1);
            b.trip = b.store.removeEmptySeat(b.trip, 3);
            require(a.trip.indexOf("m2") < 0 && a.trip.indexOf("m4") >= 0
                            && b.trip.indexOf("m4") < 0 && b.trip.indexOf("m2") >= 0 && c.trip.people() == 5,
                    "concurrent fixture changed the wrong vacancy");
            require(exchange(a, b).complete() && exchange(b, a).complete(), "concurrent removals did not exchange");
            checkSurvivors(a, id, old.id);
            checkSurvivors(b, id, old.id);
            for (int pass = 0; pass < 2; pass++) {
                require(exchange(c, b).complete() && exchange(a, c).complete() && exchange(b, a).complete(),
                        "three-way replay failed");
                for (Device phone : Arrays.asList(a, b, c)) checkSurvivors(phone, id, old.id);
            }

            new LedgerActions(c.store).expense(c.trip, "m5", "USD", "1.03", false, "新账");
            require(exchange(c, a).complete() && exchange(a, b).complete() && exchange(b, c).complete(),
                    "post-removal expense did not propagate");
            LedgerStore.Summary original = c.store.summary(id);
            for (Device phone : Arrays.asList(a, b, c)) {
                LedgerStore.Summary totals = phone.store.summary(id);
                require(totals.visible.size() == 2 && totals.teamNet.equals(original.teamNet)
                                && totals.teamCash.get("m5").get("USD") == -103L
                                && totals.teamNet.get("m1").get("USD") == -35L,
                        "new payment changed member, lost the extra cent or duplicated");
            }

            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            LedgerBackup.write(bytes, c.store.snapshot(id));
            LedgerBackup.ParsedBackup backup = LedgerBackup.read(new ByteArrayInputStream(bytes.toByteArray()));
            require(backup.memberIds.equals(Arrays.asList("m1", "m3", "m5")) && "m5".equals(backup.localMember),
                    "backup confused physical IDs with visible indices");
            LedgerStore.Trip copy = c.store.importBackup(backup);
            LedgerStore.Summary restored = c.store.summary(copy.id);
            require(!id.equals(copy.id) && copy.team.names.equals(Arrays.asList("戊", "甲", "丙"))
                            && restored.visible.size() == 2 && original.spent.equals(restored.spent)
                            && restored.teamCash.get("m2").get("CNY") == -101L
                            && restored.teamCash.get("m1").get("USD") == -103L,
                    "backup changed surviving members, payers or transaction count");
            for (int i = 0; i < c.trip.people(); i++) {
                String member = c.trip.member(i);
                String mapped = copy.member(copy.team.names.indexOf(c.trip.nameOf(member)));
                require(original.teamNet.get(member).equals(restored.teamNet.get(mapped)),
                        "backup moved a rounding remainder to a different person: " + member);
            }
            // A second split must still award the extra cent to 甲, even though 戊 now occupies m1.
            LedgerStore.Event prior = restored.visible.stream().filter(e -> "原账".equals(e.data.optString("note")))
                    .findFirst().orElseThrow(AssertionError::new);
            c.store.saveMemberPolicy(copy, null, new JSONObject().put("target", "m3").put("mode", "all_history")
                    .put("effectiveAt", 0L).put("excluded", new JSONArray().put(prior.id)));
            LedgerStore.Summary adjusted = c.store.summary(copy.id);
            require(LedgerTotals.share(copy, adjusted, prior, 1, "CNY") == 51
                            && LedgerTotals.share(copy, adjusted, prior, 0, "CNY") == 50
                            && LedgerTotals.share(copy, adjusted, prior, 2, "CNY") == 0
                            && c.store.summary(id).teamNet.equals(original.teamNet),
                    "re-split forgot original member order or changed the source trip");
        }
    }

    private static void checkSurvivors(Device phone, String id, String eventId) {
        phone.reopen();
        LedgerStore.Trip trip = phone.trip;
        LedgerStore.Summary summary = phone.store.summary(id);
        LedgerStore.Event old = summary.visible.get(0);
        require(id.equals(trip.id) && trip.people() == 3 && "m1".equals(trip.member(0))
                        && "m3".equals(trip.member(1)) && "m5".equals(trip.member(2))
                        && phone.store.teamReady(trip) && phone.store.teamSeatCount(id) == 3
                        && summary.visible.size() == 1 && eventId.equals(old.id)
                        && LedgerTotals.share(trip, summary, old, 0, "CNY") == 34
                        && LedgerTotals.share(trip, summary, old, 1, "CNY") == 34
                        && LedgerTotals.share(trip, summary, old, 2, "CNY") == 33,
                "a concurrent vacancy returned, a surviving ID moved or the old remainder changed");
    }

    private static void reject(LedgerActions.Write action, String message) throws Exception {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException expected) { return; }
        throw new AssertionError(message);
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
