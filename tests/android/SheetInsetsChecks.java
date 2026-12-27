package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;

import java.util.concurrent.atomic.AtomicBoolean;

/** Replays interrupted IME transitions on a real sheet without depending on the installed IME. */
final class SheetInsetsChecks {
    static void run(Instrumentation instrumentation) {
        Context context = instrumentation.getTargetContext();
        require("com.rideledger.synctest".equals(context.getPackageName()), "sheet test must be isolated");
        Activity activity = instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Dialog[] dialog = new Dialog[1];
        try {
            instrumentation.runOnMainSync(() -> {
                LedgerStyle style = new LedgerStyle(activity);
                LedgerForms forms = new LedgerForms(activity, null, null, null, null, null, null, null, null);
                LinearLayout form = new LinearLayout(activity);
                form.setOrientation(LinearLayout.VERTICAL);
                FormInput.AmountField amount = new FormInput.AmountField(activity);
                form.addView(amount, new LinearLayout.LayoutParams(-1, style.dp(48)));
                form.addView(new View(activity), new LinearLayout.LayoutParams(-1, style.dp(360)));
                EditText note = new EditText(activity);
                note.setShowSoftInputOnFocus(false);
                form.addView(note, new LinearLayout.LayoutParams(-1, style.dp(48)));
                dialog[0] = forms.showSheet("编辑记录", null, form, "保存修改",
                        (sheet, confirm, cancel, error) -> { throw new AssertionError("unexpected write"); });
                require(dialog[0].getWindow().getAttributes().height == WindowManager.LayoutParams.MATCH_PARENT,
                        "IME can reposition a wrapping dialog");
                ViewGroup content = dialog[0].findViewById(android.R.id.content);
                ViewGroup host = (ViewGroup) content.getChildAt(0);
                require(host instanceof SheetViewport, "missing fixed sheet host");
                if (Build.VERSION.SDK_INT >= 30) {
                    note.requestFocus();
                    note.setText("Bistro221");
                    for (int ime : new int[]{0, 275, 178, 275, 0, 275, 0})
                        checkBounds(host, style, 360, 640, ime);
                    checkBounds(host, style, 320, 480, 245);
                    checkBounds(host, style, 640, 360, 0);
                    require("Bistro221".contentEquals(note.getText()), "keyboard transition lost the draft");
                }
                amount.requestFocus();
            });
            long deadline = SystemClock.elapsedRealtime() + 4500;
            AtomicBoolean ready = new AtomicBoolean();
            do {
                instrumentation.runOnMainSync(() -> ready.set(padVisible(dialog[0].getWindow().getDecorView())));
                if (ready.get()) break;
                SystemClock.sleep(30);
            } while (SystemClock.elapsedRealtime() < deadline);
            instrumentation.waitForIdleSync();
            instrumentation.runOnMainSync(() -> {
                ViewGroup content = dialog[0].findViewById(android.R.id.content);
                ViewGroup host = (ViewGroup) content.getChildAt(0);
                require(padVisible(host), "amount pad did not appear");
                if (Build.VERSION.SDK_INT >= 30) {
                    LedgerStyle style = new LedgerStyle(activity);
                    checkBounds(host, style, 360, 640, 0);
                    checkBounds(host, style, 640, 320, 0);
                }
                dialog[0].cancel();
                require(dialog[0].isShowing() && !padVisible(host), "back must close the pad first");
                host.performClick();
                require(!dialog[0].isShowing(), "outside tap must close a keyboard-free sheet");
            });
        } finally {
            instrumentation.runOnMainSync(() -> {
                if (dialog[0] != null) dialog[0].dismiss();
                activity.finish();
            });
            instrumentation.waitForIdleSync();
        }
    }

    private static boolean padVisible(View view) {
        if (view instanceof LedgerKeyboard) return view.isShown();
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++)
                if (padVisible(group.getChildAt(i))) return true;
        }
        return false;
    }

    private static void checkBounds(ViewGroup host, LedgerStyle style, int width, int height, int ime) {
        int w = style.dp(width), h = style.dp(height), keyboard = style.dp(ime);
        int top = style.dp(24), nav = style.dp(24);
        host.dispatchApplyWindowInsets(new WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, top, 0, 0))
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, nav))
                .setVisible(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars(), true)
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, keyboard))
                .setVisible(WindowInsets.Type.ime(), ime > 0).build());
        host.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        host.layout(0, 0, w, h);
        View panel = host.getChildAt(0);
        require(panel.getTop() >= top && panel.getBottom() == h - keyboard, "sheet escaped its viewport");
        for (int id : new int[]{android.R.id.button1, android.R.id.button2}) {
            View button = host.findViewById(id);
            Rect area = new Rect();
            button.getDrawingRect(area);
            host.offsetDescendantRectToMyCoords(button, area);
            require(!area.isEmpty() && area.top >= top && area.bottom <= h - Math.max(nav, keyboard)
                            && area.left >= 0 && area.right <= w,
                    "sheet action outside safe area at " + width + "x" + height + ", IME " + ime + " " + area);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
