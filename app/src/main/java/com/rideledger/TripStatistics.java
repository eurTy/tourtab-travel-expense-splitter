package com.rideledger;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/** Aggregates all locally visible records immediately, flagging when some are still awaiting peer sync. */
final class TripStatistics {
    final LedgerStore.Trip trip;
    final LedgerReport report;
    final boolean pending, canVerifyTeam, hasReceipts;

    private TripStatistics(LedgerStore.Trip trip, LedgerReport report, boolean pending,
                           boolean canVerifyTeam, boolean hasReceipts) {
        this.trip = trip;
        this.report = report;
        this.pending = pending;
        this.canVerifyTeam = canVerifyTeam;
        this.hasReceipts = hasReceipts;
    }

    List<String> settlementShareScope() {
        List<String> scope = new ArrayList<>();
        scope.add(pending ? "含待同步账目 · 以本机当前记录计算"
                : trip.people() == 1 ? "按本机账目计算" : "按已同步账目计算");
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
        return new TripStatistics(trip, LedgerReport.from(snapshot), pending, canVerifyTeam, hasReceipts);
    }
}
