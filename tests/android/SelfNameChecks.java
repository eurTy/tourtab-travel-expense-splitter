package com.rideledger;

import android.content.Context;

import com.rideledger.TeamChecks.Device;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import static com.rideledger.TeamChecks.exchange;
import static com.rideledger.TeamChecks.record;

/** Only a confirmed local name may become a default on this installation. */
final class SelfNameChecks {
    static void run(Context base, PeerProtocolChecks.Sink sink) {
        sink.check("self name: organizer, guest, rejection, release and read-only replay", () -> openTeams(base));
        sink.check("self name: fixed teams, legacy migration and imported ledgers", () -> fixedTeams(base));
    }

    private static void openTeams(Context base) throws Exception {
        try (Device host = new Device(base); Device local = new Device(base); Device other = new Device(base)) {
            expect(local, "");
            local.trip = local.store.createOpenTeam("往日", "    晴    ", 1);
            local.reopen();
            expect(local, "晴");

            host.trip = host.store.createOpenTeam("同行", "林", 3);
            String invite = host.store.inviteCode(host.trip);
            other.trip = other.store.joinTrip(invite, "海");
            require(exchange(other, host).complete(), "peer enrollment failed");
            expect(other, "海");
            local.trip = local.store.joinTrip(invite, "海");
            local.reopen();
            expect(local, "晴");
            TeamChecks.Pair denied = exchange(local, host);
            require(denied.clientError instanceof TeamProtocol.Admission
                    && ((TeamProtocol.Admission) denied.clientError).reason == TeamProtocol.Admission.Reason.NAME_IN_USE,
                    "duplicate name should require correction");
            expect(local, "晴");
            local.trip = local.store.joinTrip(invite, "星");
            expect(local, "晴");
            require(exchange(local, host).complete(), "corrected enrollment failed");
            local.reopen();
            expect(host, "林");
            expect(local, "星");
            require("m3".equals(local.trip.localPerson), "local name fixture needs the third seat");

            // Simulate the first launch after updating from an app without name preferences.
            forgetDefault(local);
            expect(local, "星");
            record(host, "CNY", 9000, "住宿");
            require(exchange(host, local).complete() && local.count() == 1, "expense not received");
            String seats = local.store.teamSeats(local.trip.id).toString();
            String event = local.store.events(local.trip.id).get(0).json().toString();
            String epoch = host.store.journalWindow(host.trip).epoch;
            LedgerStore.JournalPosition cursor = local.store.journalCursor(local.trip.id, host.id.deviceId, epoch);
            expect(local, "星");
            require(seats.equals(local.store.teamSeats(local.trip.id).toString())
                            && event.equals(local.store.events(local.trip.id).get(0).json().toString())
                            && cursor.seq > 0 && cursor.matches(local.store.journalCursor(local.trip.id, host.id.deviceId, epoch))
                            && local.store.summary(local.trip.id).teamNet.get("m3").get("CNY") == -3000L,
                    "default name changed the roster, event, sync point or split");
            require(host.store.releaseSeat(host.trip, 2), "release failed");
            require(!exchange(local, host).complete() && local.store.seatReleased(local.trip), "release not delivered");
            local.reopen();
            expect(local, "星");
            require(local.store.deleteTrip(local.trip.id), "local deletion failed");
            expect(local, "星");
            local.trip = local.store.createOpenTeam("下一程", "晨", 2);
            expect(local, "晨");
        }
    }

    private static void fixedTeams(Context base) throws Exception {
        try (Device host = new Device(base); Device local = new Device(base); Device blank = new Device(base)) {
            host.trip = host.store.createTeam("固定小队", Arrays.asList("甲", "乙"));
            local.trip = local.store.joinTrip(host.store.inviteCode(host.trip), "m2");
            expect(local, "");
            require(exchange(local, host).complete(), "fixed team enrollment failed");
            local.reopen();
            expect(local, "乙");
            forgetDefault(local);
            expect(local, "乙");
            expect(host, "甲");
            record(host, "CNY", 1000, "餐食");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            LedgerBackup.write(bytes, host.store.snapshot(host.trip.id));
            for (Device device : Arrays.asList(local, blank)) {
                LedgerStore.Trip imported = device.store.importBackup(LedgerBackup.read(
                        new ByteArrayInputStream(bytes.toByteArray())));
                require(device.store.summary(imported.id).spent.get("CNY") == 1000L, "backup replay failed");
            }
            expect(local, "乙");
            expect(blank, "");
            // A placeholder in a legacy fixed-team backup must not turn into a user name.
            host.trip = host.store.createTeam("旧模板", Arrays.asList("席位 2", "队友"));
            forgetDefault(host);
            expect(host, "甲");
            host.trip = host.store.getTrip(local.trip.id);
            local.store.createOpenTeam("新队", "丙", 2);
            require(exchange(local, host).complete() && local.count() == 1, "old team no longer synchronizes");
            expect(local, "丙");
        }
    }

    private static void forgetDefault(Device device) {
        require(device.context.getSharedPreferences("companion_defaults", Context.MODE_PRIVATE)
                .edit().clear().commit(), "could not simulate legacy preferences");
        device.reopen();
    }

    private static void expect(Device device, String expected) {
        require(expected.equals(device.store.lastSelfName()), "incorrect self-name default, expected [" + expected + "]");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
