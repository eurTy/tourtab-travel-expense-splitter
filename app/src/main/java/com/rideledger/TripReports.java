package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/** Loads travel statistics off the UI thread and presents the result for the selected card. */
final class TripReports {
    private final Activity activity;
    private final LedgerStore store;
    private final Executor reader;
    private final LedgerForms forms;
    private final BiConsumer<LedgerStore.Trip, Boolean> openExport;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean foreground;
    private int reportRequest;
    private Dialog reportDialog;
    private String openTripId;
    private String pendingTripId;
    private TripStatistics presented;

    TripReports(Activity activity, LedgerStore store, Executor reader, LedgerForms forms) {
        this(activity, store, reader, forms, null);
    }

    TripReports(Activity activity, LedgerStore store, Executor reader, LedgerForms forms,
                BiConsumer<LedgerStore.Trip, Boolean> openExport) {
        this.activity = activity;
        this.store = store;
        this.reader = reader;
        this.forms = forms;
        this.openExport = openExport;
    }

    void start() {
        foreground = true;
        // A background exchange can finish while the activity listener is disconnected.
        if (reportDialog != null && reportDialog.isShowing()) show(openTripId);
    }

    void stop() {
        foreground = false;
        invalidatePendingReport();
    }

    void close() {
        stop();
        if (reportDialog != null) reportDialog.dismiss();
        main.removeCallbacksAndMessages(null);
    }

    void invalidatePendingReport() {
        reportRequest++;
        pendingTripId = null;
    }

    String pendingTripId() { return pendingTripId; }

    String openTripId() { return openTripId; }

    void changed(String tripId) {
        if (tripId != null && foreground && (tripId.equals(pendingTripId)
                || (tripId.equals(openTripId) && reportDialog != null))) {
            forms.invalidateReportSettlement(tripId);
            show(tripId);
        }
    }

    void show(String tripId) {
        int request = ++reportRequest;
        pendingTripId = tripId;
        String initialRates = presented == null ? null : presented.rates.id;
        reader.execute(() -> {
            try {
                TripStatistics statistics = TripStatistics.load(activity, store, tripId);
                main.post(() -> {
                    if (!canShow(request)) return;
                    pendingTripId = null;
                    if (statistics.sameSnapshot(presented)) return;
                    if (initialRates != null && presented != null && !initialRates.equals(presented.rates.id)) {
                        // A local rate write completed while the reader was building an older report.
                        show(tripId);
                        return;
                    }
                    if (tripId.equals(openTripId)) forms.invalidateReportSettlement(tripId);
                    showResult(statistics);
                });
            } catch (RuntimeException error) {
                main.post(() -> {
                    if (canShow(request)) {
                        pendingTripId = null;
                        LedgerStyle.notice(activity, "报告读取失败，请重试");
                    }
                });
            }
        });
    }

    private void showResult(TripStatistics statistics) {
        if (reportDialog != null) reportDialog.dismiss();
        Dialog dialog = TripReportView.show(activity, statistics, reader,
                onConverted -> forms.showReportSettlement(statistics, onConverted),
                openExport == null ? null : () -> openExport.accept(statistics.trip, statistics.hasReceipts));
        reportDialog = dialog;
        presented = statistics;
        openTripId = statistics.trip.id;
        dialog.setOnDismissListener(ignored -> {
            if (reportDialog == dialog) {
                invalidatePendingReport();
                reportDialog = null;
                presented = null;
                openTripId = null;
            }
        });
    }

    private boolean canShow(int request) {
        return foreground && request == reportRequest && !activity.isFinishing() && !activity.isDestroyed();
    }
}
