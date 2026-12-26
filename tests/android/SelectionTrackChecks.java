package com.rideledger;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Exercise the real segmented controls inside a vertically scrolling form on the UI thread. */
final class SelectionTrackChecks {
    private SelectionTrackChecks() {}

    static void run(Context context) {
        for (int count : new int[]{2, 3}) {
            int last = count - 1;
            for (int start : new int[]{0, last}) {
                int end = last - start;
                Gesture drag = new Gesture(context, count, start);
                if (count == 3) drag.move(1);
                drag.move(end);
                require(drag.preview == end && drag.selected == start && drag.clicks == 0,
                        "drag must preview without committing an intermediate choice");
                drag.finish(false);
                require(drag.selected == end && drag.clicks == 1 && drag.commits == 1,
                        "drag must select the final choice exactly once");

                Gesture edge = new Gesture(context, count, start);
                edge.x += start == 0 ? -edge.track.getWidth() : edge.track.getWidth();
                edge.send(MotionEvent.ACTION_MOVE);
                edge.finish(false);
                require(edge.selected == start && edge.clicks == 0 && edge.commits == 0,
                        "pulling past an edge should not activate any choice");
            }

            Gesture cancel = new Gesture(context, count, 0);
            cancel.move(last);
            cancel.finish(true);
            require(cancel.selected == 0 && cancel.preview == 0 && cancel.clicks == 0 && cancel.commits == 0,
                    "cancelled drag did not restore the original choice");

            // Android can coalesce the last motion into UP. The final pointer position must win.
            Gesture release = new Gesture(context, count, 0);
            release.move(1);
            release.x = release.center(count == 2 ? 0 : last);
            release.finish(false);
            int expected = count == 2 ? 0 : 1;
            require(release.selected == (count == 2 ? 0 : last) && release.clicks == expected
                            && release.commits == expected, "release committed the previous move instead of UP");

            Gesture disabled = new Gesture(context, count, 0);
            disabled.move(last);
            disabled.track.getChildAt(last).setEnabled(false);
            disabled.finish(false);
            require(disabled.selected == 0 && disabled.preview == 0 && disabled.clicks == 0 && disabled.commits == 0,
                    "a choice disabled during drag must restore the thumb without a commit");

            if (count == 2) {
                // This part of the track is outside either child, so interception alone cannot handle it.
                Gesture inset = new Gesture(context, count, 0, true);
                inset.x += inset.center(1) - inset.center(0);
                inset.send(MotionEvent.ACTION_MOVE);
                require(inset.preview == 1 && inset.clicks == 0, "thumb inset did not preserve the grab offset");
                inset.finish(false);
                require(inset.selected == 1 && inset.clicks == 1 && inset.commits == 1,
                        "drag beginning in the thumb inset did not commit once");
            }

            Gesture vertical = new Gesture(context, count, 0);
            vertical.y -= vertical.track.getHeight();
            vertical.send(MotionEvent.ACTION_MOVE);
            vertical.y -= vertical.track.getHeight();
            vertical.send(MotionEvent.ACTION_MOVE);
            require(vertical.host.getScrollY() > 0 && vertical.clicks == 0 && vertical.preview == 0,
                    "a vertical swipe on the thumb must scroll the enclosing form");
            vertical.finish(true);
        }
    }

    private static final class Gesture {
        final ScrollView host;
        final SelectionTrack track;
        final long down = SystemClock.uptimeMillis();
        long time = down;
        float x, y;
        int selected, preview, clicks, commits;

        Gesture(Context context, int count, int start) {
            this(context, count, start, false);
        }

        Gesture(Context context, int count, int start, boolean inPadding) {
            LedgerStyle style = new LedgerStyle(context);
            host = new ScrollView(context);
            LinearLayout form = new LinearLayout(context);
            form.setOrientation(LinearLayout.VERTICAL);
            form.setPadding(0, style.dp(120), 0, style.dp(450));
            host.addView(form, -1, -2);
            track = count == 2 ? style.segments() : style.underlineTrack();
            form.addView(track, -1, -2);
            for (int i = 0; i < count; i++) {
                int index = i;
                TextView tab = style.text(String.valueOf(i + 1), LedgerStyle.LABEL, style.ink);
                tab.setOnClickListener(v -> {
                    clicks++;
                    selected = index;
                    track.select(index);
                });
                track.addView(tab, new LinearLayout.LayoutParams(0, style.dp(48), 1));
            }
            selected = preview = start;
            track.select(start);
            track.setOnDragPreview(index -> preview = index, () -> preview = selected);
            track.setBeforeDragCommit(() -> commits++);
            int width = style.dp(288), height = style.dp(240);
            host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            host.layout(0, 0, width, height);
            x = inPadding ? track.getLeft() + track.getPaddingLeft() / 2f : center(start);
            y = track.getTop() + track.getHeight() / 2f;
            send(MotionEvent.ACTION_DOWN);
        }

        float center(int index) {
            View tab = track.getChildAt(index);
            return track.getLeft() + (tab.getLeft() + tab.getRight()) / 2f;
        }

        void move(int index) {
            x = center(index);
            send(MotionEvent.ACTION_MOVE);
        }

        void finish(boolean cancel) {
            send(cancel ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP);
        }

        void send(int action) {
            MotionEvent event = MotionEvent.obtain(down, time, action, x, y, 0);
            try { host.dispatchTouchEvent(event); }
            finally { event.recycle(); }
            time += 32;
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
