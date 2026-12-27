package com.rideledger;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/** Aggregates all locally visible records immediately, flagging when some are still awaiting peer sync. */
final class TripStatistics {
    final LedgerStore.Trip trip;
    final LedgerReport report;
    TripRates rates; // Updated after a successful save in this report session.
    final boolean pending, canVerifyTeam, hasReceipts;
    private final long lastRecordRow;

    private TripStatistics(LedgerStore.Snapshot snapshot, boolean pending,
                           boolean canVerifyTeam, boolean hasReceipts) {
        trip = snapshot.trip;
        report = LedgerReport.from(snapshot);
        rates = TripRates.current(snapshot.events);
        // Local insertion order also catches older expenses, edits and policies arriving in the
        // background. The current rates are tracked separately because this report can save them.
        long row = 0;
        for (LedgerStore.Event event : snapshot.events)
            if (!TripRates.KIND.equals(event.kind)) row = Math.max(row, event.localRow);
        lastRecordRow = row;
        this.pending = pending;
        this.canVerifyTeam = canVerifyTeam;
        this.hasReceipts = hasReceipts;
    }

    boolean sameSnapshot(TripStatistics other) {
        return other != null && trip.id.equals(other.trip.id) && trip.seatNames.equals(other.trip.seatNames)
                && lastRecordRow == other.lastRecordRow && rates.id.equals(other.rates.id)
                && report.projected == other.report.projected
                && pending == other.pending && canVerifyTeam == other.canVerifyTeam && hasReceipts == other.hasReceipts;
    }

    List<String> settlementShareScope() {
        List<String> scope = new ArrayList<>();
        scope.add(pending ? "含待同步账目 · 以本机当前记录计算"
                : trip.people() == 1 ? "按本机账目计算" : "按已同步账目计算");
        if (report.projected) scope.add(LedgerReport.PROJECTED_NOTE);
        if (report.financialConflict) scope.add("有账目待核对，暂按当前显示版本计算");
        scope.add("报告生成于 " + report.generatedAt);
        return scope;
    }

    static TripStatistics load(Context context, LedgerStore store, String tripId) {
        LedgerStore.Snapshot snapshot = store.snapshotWithReceipts(tripId);
        LedgerStore.Trip trip = snapshot.trip;
        if (trip == null) throw new IllegalArgumentException("旅行不存在");

        boolean solo = trip.people() == 1;
        boolean canVerifyTeam = solo || (trip.team != null && store.teamReady(trip));
        long confirmedThrough = solo ? Long.MAX_VALUE : canVerifyTeam ? SyncEngine.confirmedThrough(context, store, trip) : 0;
        boolean pending = !solo && canVerifyTeam && snapshot.syncPoint.row > confirmedThrough;
        boolean hasReceipts = false;
        for (LedgerReceipts.Entry receipt : snapshot.receipts) {
            if (!receipt.digest.isEmpty()) {
                hasReceipts = true;
                break;
            }
        }
        // Always render the complete local snapshot without waiting for every peer to finish syncing.
        return new TripStatistics(snapshot, pending, canVerifyTeam, hasReceipts);
    }
}
