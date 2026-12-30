package com.rideledger;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import java.io.File;
import java.io.FileOutputStream;
import android.os.SystemClock;
import com.rideledger.TeamChecks.Device;
import com.rideledger.TeamChecks.Pair;

import static com.rideledger.TeamChecks.exchange;
import static com.rideledger.TeamChecks.record;

/** Independent databases, installation keys and loopback handshakes through the real team protocol. */
final class GrowthPeerChecks {
    private GrowthPeerChecks() { }

    static void run(Context base) throws Exception {
        soloAndRetry(base);
        offlineOriginal(base);
        concurrentInvitations(base);
        conflict(base, TeamProtocol.Admission.Reason.ROSTER_LIMIT);
        conflict(base, TeamProtocol.Admission.Reason.ROSTER_DUPLICATE);
        conflict(base, TeamProtocol.Admission.Reason.ROSTER_SEAT);
    }

    private static void soloAndRetry(Context base) throws Exception {
        try (Device a = new Device(base); Device b = new Device(base); Device c = new Device(base)) {
            a.trip = a.store.createOpenTeam("独行后会合", "甲", 1);
            record(a, "CNY", 700, "会合前");
            String cancelled = a.store.growthInvite(a.trip);
            require(a.store.getTrip(a.trip.id).people() == 1 && a.store.pendingGrowthInvite(a.trip).equals(cancelled),
                    "showing an invitation changed the solo trip");
            b.trip = b.store.joinTrip(cancelled, "乙");
            a.store.cancelGrowthInvite(a.trip);
            denied(b, a, TeamProtocol.Admission.Reason.GROWTH_EXPIRED);
            require(b.count() == 0 && a.store.teamSeatCount(a.trip.id) == 1, "cancelled admission changed state");

            String ticket = a.store.growthInvite(a.trip);
            checkSavedInvitation(base, ticket);
            require(!ticket.equals(cancelled), "cancelled ticket reissued");
            b.trip = b.store.joinTrip(ticket, "乙");
            require(!exchange(b, a, "", "drop-second-frame").complete() &&
                    a.store.teamSeatCount(a.trip.id) == 2 && !b.store.teamReady(b.trip), "lost decision not exercised");
            a.reopen();
            b.reopen();
            String member = a.trip.team.growthMember(b.id.deviceId);
            Long joinedAt = a.trip.team.joinedAt.get(member);
            require(joinedAt != null && a.trip.people() == 2, "enrollment did not survive receiver restart");
            sync(b, a);
            require(member.equals(b.trip.localPerson) && b.count() == 1, "retry lost the registered identity");
            b.trip = b.store.joinTrip(ticket, "乙");
            sync(b, a);
            require(b.trip.people() == 2 && b.trip.team.joinedAt.get(member).equals(joinedAt) &&
                    a.store.teamSeatCount(a.trip.id) == 2, "same device scan created another seat");
            LedgerStore.Summary summary = b.store.summary(b.trip.id);
            require(LedgerTotals.share(b.trip, summary, summary.visible.get(0), b.trip.indexOf(member), "CNY") == 0,
                    "solo history charged to late arrival");
            c.trip = c.store.joinTrip(ticket, "丙");
            denied(c, a, TeamProtocol.Admission.Reason.GROWTH_EXPIRED);
            require(c.count() == 0 && a.store.teamSeatCount(a.trip.id) == 2, "consumed ticket admitted another phone");
        }
    }

    private static void checkSavedInvitation(Context base, String invite) throws Exception {
        File file = File.createTempFile("growth-qr-", ".png", base.getCacheDir());
        Bitmap screen = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888);
        Bitmap qr = InviteQr.image(invite, 651);
        try {
            screen.eraseColor(0xffeef2f5);
            new Canvas(screen).drawBitmap(qr, 215, 741, null);
            try (FileOutputStream stream = new FileOutputStream(file)) {
                require(screen.compress(Bitmap.CompressFormat.PNG, 100, stream), "screenshot encoding");
            }
            require(invite.equals(InviteQr.readImage(base.getContentResolver(), Uri.fromFile(file))),
                    "full-height saved invitation could not be read");
        } finally {
            screen.recycle();
            qr.recycle();
            file.delete();
        }
    }

    private static void offlineOriginal(Context base) throws Exception {
        try (Device a = new Device(base); Device b = new Device(base); Device c = new Device(base)) {
            a.trip = a.store.createOpenTeam("旅行中会合", "甲", 2);
            String ordinary = a.store.inviteCode(a.trip);
            record(a, "CNY", 600, "两人午餐");
            b.trip = b.store.joinTrip(ordinary, "乙");
            sync(b, a);
            c.trip = c.store.joinTrip(ordinary, "丙");
            denied(c, a, TeamProtocol.Admission.Reason.TEAM_FULL);
            require(a.trip.people() == 2 && c.count() == 0, "ordinary invitation expanded a full trip");
            c.trip = c.store.joinTrip(b.store.growthInvite(b.trip), "丙");
            sync(c, b);
            String member = c.trip.localPerson;
            require(a.trip.people() == 2 && c.trip.people() == 3 && member.startsWith("x"),
                    "non-creator admission did not isolate the offline creator");
            // Both records follow the join. A's local copy still contains just m1 and m2.
            record(a, "CNY", 600, "离线打车");
            record(c, "CNY", 900, "三人晚餐");
            sync(a, c);
            sync(b, a);
            for (Device phone : new Device[]{a, b, c}) {
                require(phone.trip.people() == 3 && phone.count() == 3 && phone.trip.nameOf(member).equals("丙"),
                        "direct contact did not propagate the new membership");
                LedgerStore.Summary summary = phone.store.summary(phone.trip.id);
                require(summary.spent.get("CNY") == 2100L && summary.teamNet.get("m1").get("CNY") == 400L &&
                        summary.teamNet.get("m2").get("CNY") == -800L && summary.teamNet.get(member).get("CNY") == 400L,
                        "the offline bill or the original two-person bill was split incorrectly");
            }
            try (Device replacement = new Device(base)) {
                Long joinedAt = c.trip.team.joinedAt.get(member);
                require(b.store.releaseSeat(b.trip, b.trip.indexOf(member)), "could not release the added member");
                b.reopen();
                sync(b, a);
                require("丙".equals(a.store.reservedSeatName(a.trip, a.trip.indexOf(member))),
                        "released member not reserved on the other phone");
                replacement.trip = replacement.store.joinTrip(a.store.inviteCode(a.trip), "丙");
                sync(replacement, a);
                require(member.equals(replacement.trip.localPerson) && joinedAt.equals(replacement.trip.team.joinedAt.get(member))
                        && replacement.store.summary(a.trip.id).teamNet.get(member).get("CNY") == 400L,
                        "replacement changed an added member's identity or balance");
                denied(c, replacement, TeamProtocol.Admission.Reason.RELEASED);
            }
        }
    }

    private static void concurrentInvitations(Context base) throws Exception {
        try (Device a = new Device(base); Device b = new Device(base);
             Device c = new Device(base); Device d = new Device(base)) {
            a.trip = a.store.createOpenTeam("分路会合", "甲", 2);
            b.trip = b.store.joinTrip(a.store.inviteCode(a.trip), "乙");
            sync(b, a);
            c.trip = c.store.joinTrip(a.store.growthInvite(a.trip), "丙");
            d.trip = d.store.joinTrip(b.store.growthInvite(b.trip), "丁");
            sync(c, a);
            sync(d, b);
            String cId = c.trip.localPerson, dId = d.trip.localPerson;
            require(!cId.equals(dId) && a.trip.people() == 3 && b.trip.people() == 3, "concurrent ID collision");
            Device[] phones = {a, b, c, d};
            String[] members = {"m1", "m2", cId, dId};
            long[] paid = {1200, 800, 400, 2000};
            for (int i = 0; i < phones.length; i++) record(phones[i], "CNY", paid[i], "各自离线付款");
            // The newcomers first encounter each other while both original phones are offline.
            sync(c, d);
            sync(a, c);
            sync(b, d);
            sync(a, b);
            sync(d, a);
            sync(b, c);
            String fingerprint = PeerWire.hash(a.store.allocation(a.trip));
            for (Device phone : phones) {
                phone.reopen();
                require(phone.count() == 4 && phone.trip.people() == 4 && phone.store.teamSeatCount(phone.trip.id) == 4 &&
                        fingerprint.equals(PeerWire.hash(phone.store.allocation(phone.trip))), "roster or journal diverged");
                LedgerStore.Summary summary = phone.store.summary(phone.trip.id);
                require(summary.spent.get("CNY") == 4400L, "incorrect trip total");
                for (int i = 0; i < phones.length; i++) {
                    String member = members[i];
                    require(member.equals(phone.store.seat(phone.trip.id, phones[i].id.deviceId).getString("member")) &&
                            summary.teamCash.get(member).get("CNY") == -paid[i] &&
                            summary.teamNet.get(member).get("CNY") == paid[i] - 1100L, "misattributed payment");
                }
                for (LedgerStore.Event raw : phone.store.events(phone.trip.id))
                    require(raw.data.getJSONObject("shares").length() == 3, "synchronization rewrote the original bill");
            }
        }
    }

    private static void conflict(Context base, TeamProtocol.Admission.Reason reason) throws Exception {
        boolean full = reason == TeamProtocol.Admission.Reason.ROSTER_LIMIT;
        boolean vacancy = reason == TeamProtocol.Admission.Reason.ROSTER_SEAT;
        try (Device a = new Device(base); Device b = new Device(base)) {
            a.trip = a.store.createOpenTeam("分路登记", "甲", full ? 4 : vacancy ? 3 : 2);
            b.trip = b.store.joinTrip(a.store.inviteCode(a.trip), "乙");
            sync(b, a);
            if (full) {
                try (Device x = new Device(base); Device y = new Device(base)) {
                    x.trip = x.store.joinTrip(a.store.inviteCode(a.trip), "戊");
                    sync(x, a);
                    y.trip = y.store.joinTrip(a.store.inviteCode(a.trip), "己");
                    sync(y, a);
                }
                sync(b, a);
            }
            try (Device c = new Device(base); Device d = new Device(base)) {
                if (vacancy) a.trip = a.store.removeEmptySeat(a.trip, 2);
                c.trip = c.store.joinTrip(a.store.growthInvite(a.trip), "丙");
                d.trip = d.store.joinTrip(vacancy ? b.store.inviteCode(b.trip) : b.store.growthInvite(b.trip),
                        reason == TeamProtocol.Admission.Reason.ROSTER_DUPLICATE ? "丙" : "丁");
                sync(c, a);
                sync(d, b);
                record(d, "CNY", 600, "分路后付款");
                String beforeC = PeerWire.hash(c.store.allocation(c.trip));
                String beforeD = PeerWire.hash(d.store.allocation(d.trip));
                denied(c, d, reason);
                denied(d, c, reason);
                require(c.count() == 0 && d.count() == 1 && c.store.teamReady(c.trip) && d.store.teamReady(d.trip) &&
                        beforeC.equals(PeerWire.hash(c.store.allocation(c.trip))) &&
                        beforeD.equals(PeerWire.hash(d.store.allocation(d.trip))), "conflict altered a local ledger");
                if (full) {
                    // A failed handshake between two newcomers must be visible even if
                    // neither knows the other's slot. D must still be able to sync with B.
                    b.openCoordinator();
                    c.openCoordinator();
                    d.openCoordinator();
                    d.link(c, PeerRoutePolicy.Channel.WIFI, null, false);
                    d.link(b, PeerRoutePolicy.Channel.WIFI, null, false);
                    long until = SystemClock.elapsedRealtime() + 10000;
                    while (SystemClock.elapsedRealtime() < until && (b.count() != 1 ||
                            c.sync.syncState().membershipNotice.isEmpty() || d.sync.syncState().membershipNotice.isEmpty()))
                        SystemClock.sleep(30);
                    require(b.count() == 1 && reason.message.equals(c.sync.syncState().membershipNotice) &&
                            reason.message.equals(d.sync.syncState().membershipNotice), "notice or healthy peer sync lost");
                }
            }
        }
    }

    private static void denied(Device from, Device to, TeamProtocol.Admission.Reason reason) throws Exception {
        Pair pair = exchange(from, to);
        require(!pair.complete() && pair.clientError instanceof TeamProtocol.Admission &&
                ((TeamProtocol.Admission) pair.clientError).reason == reason, "unexpected admission outcome " + pair);
    }

    private static void sync(Device from, Device to) throws Exception {
        Pair pair = exchange(from, to);
        require(pair.complete(), "incomplete membership exchange " + pair);
        from.trip = from.store.getTrip(from.trip.id);
        to.trip = to.store.getTrip(to.trip.id);
        require(from.store.teamReady(from.trip) && to.store.teamReady(to.trip), "registration incomplete");
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
    }
}
