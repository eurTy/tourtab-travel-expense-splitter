package com.rideledger;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** TourTab glass bottom sheet for configuring mid-trip join AA participation without mutating payments or cash. */
final class MidTripJoinSheet {
    private static final String[] MODES = {"after_join", "from_time", "all_history"};
    private static final String[] MODE_LABELS = {"即刻起算", "指定时间", "全部历史"};
    private MidTripJoinSheet() {}

    /** Newest to oldest, with a distinct "now" stop between future and historical expenses. */
    static final class Timeline {
        final List<LedgerStore.Event> rows;
        final int nowPosition;

        Timeline(List<LedgerStore.Event> expenses, long now) {
            rows = new ArrayList<>(expenses);
            rows.sort(Comparator.comparingLong(ExpenseTime::at).thenComparing(e -> e.id).reversed());
            int future = 0;
            while (future < rows.size() && ExpenseTime.at(rows.get(future)) > now) future++;
            nowPosition = future;
        }

        LedgerStore.Event stop(int position) {
            if (position == nowPosition) return null;
            return rows.get(position < nowPosition ? position : position - 1);
        }

        int positionFor(LedgerTotals.MemberPolicy policy, long now) {
            if (policy == null || "all_history".equals(policy.mode)) return rows.size();
            // A pause or per-row exclusion must not move the saved boundary.
            int eligible = 0;
            for (LedgerStore.Event row : rows) {
                if (!LedgerTotals.MemberPolicy.inRange(row, policy.mode, policy.effectiveAt, policy.firstId)) break;
                eligible++;
            }
            return policy.effectiveAt > now ? Math.max(0, eligible - 1) : eligible;
        }
    }

    private static String timeLabel(LedgerStore.Event row) {
        return row == null ? "现在" : ExpenseTime.format(ExpenseTime.at(row), ExpenseTime.zone(row.data));
    }

    private static String dayLabel(LedgerStore.Event row) {
        return row == null ? "现在" : timeLabel(row).substring(5, 10).replace('-', '/');
    }

    /** Labels share the thumb's actual range, including the extra stop between future and past. */
    private static FrameLayout scale(Activity host, LedgerStyle style, SeekBar bar, Timeline timeline) {
        FrameLayout labels = new FrameLayout(host);
        int count = timeline.rows.size();
        if (count == 0) return labels;
        for (int i = 0; i <= count; i++) {
            // Keep interior dates even on a long trip. Bound the number of labels,
            // but map each to a real record position, including prepayments.
            if (i != 0 && i != count && i != timeline.nowPosition
                    && i % Math.max(1, (count + 15) / 16) != 0) continue;
            TextView label = style.text(dayLabel(timeline.stop(i)), LedgerStyle.CAPTION, style.muted);
            label.setIncludeFontPadding(false);
            label.setTag(i);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            labels.addView(label, new FrameLayout.LayoutParams(-2, -2));
        }
        labels.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            float range = bar.getWidth() - bar.getPaddingLeft() - bar.getPaddingRight();
            List<RectF> used = new ArrayList<>();
            Set<CharSequence> days = new HashSet<>();
            // Prioritise "now" and the two limits. Omit collisions without dropping any actual stop.
            for (int pass = 0; pass < 3; pass++) {
                for (int i = 0; i < labels.getChildCount(); i++) {
                    TextView label = (TextView) labels.getChildAt(i);
                    int p = (int) label.getTag();
                    if (pass != (p == timeline.nowPosition ? 0 : p == 0 || p == count ? 1 : 2)) continue;
                    float fraction = p / (float) count;
                    if (bar.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) fraction = 1 - fraction;
                    float center = bar.getPaddingLeft() + range * fraction;
                    float start = Math.max(0, Math.min(v.getWidth() - label.getWidth(), center - label.getWidth() / 2f));
                    label.setX(start);
                    RectF bounds = new RectF(start - style.dp(3), 0,
                            start + label.getWidth() + style.dp(3), 1);
                    boolean show = true;
                    for (RectF placed : used)
                        if (RectF.intersects(bounds, placed)) show = false;
                    show = show && days.add(label.getText());
                    label.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
                    if (show) used.add(bounds);
                }
            }
        });
        return labels;
    }

    private static TextView amount(LedgerStyle style, String text, int size) {
        TextView value = style.text(style.styledMoney(text.replace(' ', '\u00a0'), 1f, .72f), size, style.title);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        value.setIncludeFontPadding(false);
        return value;
    }

    private static void estimate(LedgerStyle style, LinearLayout box,
                                 int included, int total, Map<String, BigInteger> amounts) {
        box.removeAllViews();
        if (total == 0) {
            box.addView(style.text("暂无共同支出", LedgerStyle.LABEL, style.muted));
            return;
        }
        TextView count = style.text("已选 " + included + " / " + total + " 笔", LedgerStyle.LABEL, style.muted);
        TextView title = style.text("预计分摊", LedgerStyle.LABEL, style.muted);
        title.setTypeface(LedgerStyle.MEDIUM);
        box.addView(style.fittingRow(count, title));
        List<String> values = new ArrayList<>();
        amounts.forEach((code, n) -> values.add("CNY".equals(code) ? 0 : values.size(), Money.format(n, code)));
        if (values.isEmpty()) values.add("0");
        for (int i = 0; i < values.size(); i += 2) {
            TextView first = amount(style, values.get(i), 18);
            View line = first;
            if (i + 1 < values.size()) {
                TextView second = amount(style, values.get(i + 1), 18);
                second.setGravity(Gravity.END);
                line = style.fittingRow(first, second);
            }
            line.setPadding(0, style.dp(7), 0, 0);
            box.addView(line, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private static LinearLayout historyRow(Activity host, LedgerStyle style, LedgerStore.Event expense,
                                           String dateLabel, String totals) {
        LinearLayout row = CompanionManager.checkRow(host, style);
        row.setMinimumHeight(style.dp(49));
        row.setPadding(0, style.dp(6), 0, style.dp(6));
        String note = expense.data.optString("note", "");
        String category = ExpenseCategory.fromNote(note).label;
        String detail = ExpenseCategory.details(note);
        LinearLayout description = new LinearLayout(host);
        description.setOrientation(LinearLayout.VERTICAL);
        description.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        LinearLayout prefix = new LinearLayout(host);
        prefix.setGravity(Gravity.CENTER_VERTICAL);
        prefix.addView(style.text(category, LedgerStyle.BODY, style.ink));
        TextView date = style.text(dateLabel, LedgerStyle.CAPTION, style.muted);
        date.setPaddingRelative(style.dp(8), 0, 0, 0);
        prefix.addView(date);
        TextView money = amount(style, totals, 16);
        money.setGravity(Gravity.END);
        description.addView(style.fittingRow(prefix, money));
        if (!detail.isEmpty()) description.addView(style.text(detail, LedgerStyle.CAPTION, style.muted));
        LinearLayout.LayoutParams info = new LinearLayout.LayoutParams(0, -2, 1);
        info.setMarginStart(style.dp(9));
        row.addView(description, info);
        row.setContentDescription(category + "，" + timeLabel(expense) + "，" + totals
                + (detail.isEmpty() ? "" : "，" + detail));
        return row;
    }

    static void show(Activity activity, LedgerStore store, LedgerStore.Trip trip, String targetMember,
                     Runnable onSaved, java.util.function.Consumer<Exception> onError) {
        LedgerStyle style = new LedgerStyle(activity);
        List<LedgerStore.Event> all = store.snapshot(trip.id).events;
        Map<String, LedgerTotals.MemberPolicy> existingPolicies = LedgerTotals.extractPolicies(all);
        LedgerTotals.MemberPolicy currentPolicy = existingPolicies.get(targetMember);

        // Keep the list, slider stops and contribution previews in one consumption-time order.
        List<LedgerStore.Event> sharedExpenses = new ArrayList<>();
        for (LedgerStore.Event e : LedgerRevisions.visibleRecords(all)) {
            if ("expense".equals(e.kind) && "shared".equals(e.data.optString("mode"))) {
                sharedExpenses.add(e);
            }
        }
        long openedAt = System.currentTimeMillis();
        Timeline timeline = new Timeline(sharedExpenses, openedAt);
        List<LedgerStore.Event> displayExpenses = timeline.rows;
        boolean spansYears = !displayExpenses.isEmpty() && !timeLabel(displayExpenses.get(0)).substring(0, 4)
                .equals(timeLabel(displayExpenses.get(displayExpenses.size() - 1)).substring(0, 4));

        Dialog dialog = new Dialog(activity, R.style.LedgerSheetHost);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        // Keep the timeline and the drag-selection rail in separate scroll regions.
        ScrollView settings = new ScrollView(activity);
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        settings.addView(sheet, new ScrollView.LayoutParams(-1, -2));
        panel.addView(settings, new LinearLayout.LayoutParams(-1, -2, 1));
        int screenHeight = activity.getResources().getConfiguration().screenHeightDp;
        boolean compact = screenHeight < 720;
        int pad = style.dp(compact ? 16 : 19);
        panel.setPadding(pad, style.dp(compact ? 9 : 12), pad, style.dp(compact ? 12 : 18));

        View handle = new View(activity);
        handle.setBackground(style.rounded(style.divider, Color.TRANSPARENT, 3));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(style.dp(36), style.dp(4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = style.dp(compact ? 9 : 15);
        sheet.addView(handle, handleLp);

        String targetName = trip.nameOf(targetMember);
        TextView title = style.heading(targetName + " · 分摊起点", compact ? 20 : 22);
        title.setIncludeFontPadding(false);
        sheet.addView(title);

        title.setPadding(0, 0, 0, style.dp(compact ? 10 : 14));

        final int totalCount = sharedExpenses.size();
        // Unconfigured members already share the full history. Preview that exact state.
        final int[] modeIndex = {2};
        final long[] effectiveAt = {0L};
        final String[] firstId = {currentPolicy == null ? "" : currentPolicy.firstId};
        final boolean[] useSaveTime = {false};
        final Set<String> excludedIds = new HashSet<>();
        if (currentPolicy != null) {
            for (int i = 0; i < MODES.length; i++) {
                if (MODES[i].equals(currentPolicy.mode)) modeIndex[0] = i;
            }
            effectiveAt[0] = currentPolicy.effectiveAt;
            excludedIds.addAll(currentPolicy.excluded);
        }

        java.util.function.Predicate<LedgerStore.Event> afterStart = e ->
                LedgerTotals.MemberPolicy.inRange(e, MODES[modeIndex[0]], effectiveAt[0], firstId[0]);
        java.util.function.Predicate<LedgerStore.Event> within = e ->
                afterStart.test(e) && (currentPolicy == null || !currentPolicy.pausedAt(ExpenseTime.at(e)));
        // The target's included share depends only on the other seats. Calculate it once
        // with the same per-currency remainder rules as the ledger, even for 1 JPY.
        Map<String, LedgerTotals.MemberPolicy> others = new java.util.HashMap<>(existingPolicies);
        others.remove(targetMember);
        List<Map<String, Long>> contributions = new ArrayList<>();
        List<String> amounts = new ArrayList<>();
        try {
            for (LedgerStore.Event expense : displayExpenses) {
                ExpensePayments payments = ExpensePayments.read(expense.data);
                boolean mixed = payments.isMultiCurrency();
                Map<String, Long> totals = mixed ? payments.totalsByCurrency()
                        : Collections.singletonMap(expense.data.getString("currency"), expense.data.getLong("amount"));
                JSONObject shares = LedgerTotals.projectSharesObject(expense,
                        expense.data.getJSONObject("shares"), mixed, others);
                Map<String, Long> portion = new TreeMap<>();
                List<String> label = new ArrayList<>();
                for (Map.Entry<String, Long> entry : totals.entrySet()) {
                    String code = entry.getKey();
                    portion.put(code, (mixed ? shares.getJSONObject(code) : shares).getLong(targetMember));
                    label.add(Money.format(entry.getValue(), code));
                }
                contributions.add(portion);
                amounts.add(android.text.TextUtils.join("\n", label));
            }
        } catch (Exception failure) {
            if (onError != null) onError.accept(failure);
            return;
        }

        SelectionTrack track = style.segments();
        TextView[] tabs = new TextView[MODES.length];
        LinearLayout timelineBox = new LinearLayout(activity);
        timelineBox.setOrientation(LinearLayout.VERTICAL);
        TextView timeMarker = style.text("", LedgerStyle.LABEL, style.title);
        timeMarker.setTypeface(Typeface.DEFAULT_BOLD);
        timeMarker.setGravity(Gravity.END);
        SeekBar seekBar = new SeekBar(activity);
        seekBar.setMax(Math.max(1, totalCount));
        MemberSheet.styleSlider(seekBar, style, true);
        seekBar.setProgress(timeline.positionFor(currentPolicy, openedAt));
        FrameLayout tickRow = scale(activity, style, seekBar, timeline);

        LinearLayout preview = new LinearLayout(activity);
        preview.setOrientation(LinearLayout.VERTICAL);
        preview.setPadding(style.dp(16), style.dp(13), style.dp(16), style.dp(13));
        preview.setBackground(style.rounded(style.soft, Color.TRANSPARENT, LedgerStyle.CONTROL_RADIUS));

        LinearLayout expandRow = new LinearLayout(activity);
        expandRow.setGravity(Gravity.CENTER_VERTICAL);
        expandRow.setMinimumHeight(style.dp(48));
        expandRow.setFocusable(true);
        expandRow.setBackground(style.ripple(null, LedgerStyle.CONTROL_RADIUS));
        TextView caption = style.text("逐笔选择", LedgerStyle.BODY, style.title);
        caption.setTypeface(Typeface.DEFAULT_BOLD);
        expandRow.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView caret = new ImageView(activity);
        caret.setImageResource(R.drawable.ic_ledger_down);
        caret.setColorFilter(style.title);
        expandRow.addView(caret, style.dp(18), style.dp(18));

        ScrollView listScroll = new ScrollView(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int limit = Math.min(style.dp(200), MeasureSpec.getSize(heightSpec) * 2 / 5);
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        listScroll.setVerticalScrollBarEnabled(false);
        listScroll.setVerticalFadingEdgeEnabled(true);
        listScroll.setFadingEdgeLength(style.dp(22));
        final boolean[] listExpanded = {totalCount > 0 && totalCount <= 3 && screenHeight >= 600};
        final boolean[] builtRows = {false};
        final List<LinearLayout> rowBoxes = new ArrayList<>();
        final Runnable[] updatePreviewAndRows = new Runnable[1];

        java.util.function.IntConsumer boundary = p -> {
            LedgerStore.Event row = timeline.stop(p);
            useSaveTime[0] = row == null;
            effectiveAt[0] = row == null ? System.currentTimeMillis() : ExpenseTime.at(row);
            firstId[0] = row == null ? "" : row.id;
        };

        Runnable syncTabs = () -> {
            for (int i = 0; i < tabs.length; i++) {
                boolean active = i == modeIndex[0];
                tabs[i].setTextColor(active ? style.primary : style.muted);
                tabs[i].setTypeface(active ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
                tabs[i].setSelected(active);
            }
            track.select(modeIndex[0]);
        };

        for (int i = 0; i < MODES.length; i++) {
            int index = i;
            TextView tab = style.text(MODE_LABELS[i], LedgerStyle.LABEL, style.muted);
            tab.setGravity(Gravity.CENTER);
            tab.setSingleLine(true);
            tab.setMinHeight(style.dp(44));
            tab.setPadding(style.dp(8), style.dp(6), style.dp(8), style.dp(6));
            tab.setOnClickListener(v -> {
                LedgerStyle.hapticTick(v);
                if (index == 1 && modeIndex[0] != index) {
                    boundary.accept(seekBar.getProgress());
                } else if (index != 1) {
                    // An explicit preset resets individual exceptions. Merely reopening
                    // a saved rule preserves both the original cutoff and its exceptions.
                    excludedIds.clear();
                    firstId[0] = "";
                    useSaveTime[0] = index == 0;
                    effectiveAt[0] = index == 0 ? System.currentTimeMillis() : 0L;
                    seekBar.setProgress(index == 0 ? timeline.nowPosition : totalCount);
                }
                modeIndex[0] = index;
                syncTabs.run();
                updatePreviewAndRows[0].run();
            });
            track.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
            tabs[i] = tab;
        }
        track.setOnDragPreview(index -> {
            for (int i = 0; i < tabs.length; i++) {
                boolean active = i == index;
                tabs[i].setTextColor(active ? style.primary : style.muted);
                tabs[i].setTypeface(active ? Typeface.DEFAULT_BOLD : LedgerStyle.MEDIUM);
            }
        }, syncTabs);

        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(-1, -2);
        trackLp.bottomMargin = style.dp(compact ? 10 : 16);
        sheet.addView(track, trackLp);

        TextView startAt = style.text("起算时间", LedgerStyle.LABEL, style.muted);
        timelineBox.addView(style.fittingRow(startAt, timeMarker));
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(-1, style.dp(48));
        seekLp.topMargin = style.dp(4);
        timelineBox.addView(seekBar, seekLp);
        timelineBox.addView(tickRow, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams tlLp = new LinearLayout.LayoutParams(-1, -2);
        tlLp.bottomMargin = style.dp(compact ? 10 : 15);
        sheet.addView(timelineBox, tlLp);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser) return;
                LedgerStyle.hapticTick(bar);
                boundary.accept(progress);
                updatePreviewAndRows[0].run();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });

        sheet.addView(preview, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(-1, -2);
        expLp.topMargin = style.dp(8);
        if (totalCount == 0) expandRow.setVisibility(View.GONE);
        sheet.addView(expandRow, expLp);

        // Apple-Photos-style drag-select container for vertical range sweeping.
        DragSelectContainer checkContainer = new DragSelectContainer(
                activity, listScroll, style, displayExpenses, rowBoxes, excludedIds,
                within,
                () -> updatePreviewAndRows[0].run());
        GradientDrawable rule = style.rounded(style.divider, 0, 0);
        rule.setSize(0, style.hairline());
        checkContainer.setDividerDrawable(rule);
        checkContainer.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        listScroll.addView(checkContainer, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, -2);
        scrollLp.bottomMargin = style.dp(8);
        panel.addView(listScroll, scrollLp);

        Runnable ensureRowsBuilt = () -> {
            if (builtRows[0]) return;
            builtRows[0] = true;
            // Multiple charges on the same date need their local time to remain distinguishable.
            Set<String> days = new HashSet<>(), repeated = new HashSet<>();
            for (LedgerStore.Event expense : displayExpenses) {
                String day = dayLabel(expense);
                if (!days.add(day)) repeated.add(day);
            }
            for (int i = 0; i < displayExpenses.size(); i++) {
                LedgerStore.Event expense = displayExpenses.get(i);
                String day = dayLabel(expense);
                String label = spansYears ? timeLabel(expense).replace('-', '/')
                        : repeated.contains(day) ? day + " " + timeLabel(expense).substring(11) : day;
                LinearLayout box = historyRow(activity, style, expense, label, amounts.get(i));
                box.setOnClickListener(v -> {
                    if (!box.isEnabled()) return;
                    if (box.isSelected()) excludedIds.add(expense.id);
                    else excludedIds.remove(expense.id);
                    updatePreviewAndRows[0].run();
                });
                rowBoxes.add(box);
                checkContainer.addView(box, new LinearLayout.LayoutParams(-1, -2));
            }
        };

        updatePreviewAndRows[0] = () -> {
            String mode = MODES[modeIndex[0]];
            boolean showTimeline = "from_time".equals(mode) && totalCount > 0;
            timelineBox.setVisibility(showTimeline ? View.VISIBLE : View.GONE);
            if (showTimeline) {
                LedgerStore.Event row = timeline.stop(seekBar.getProgress());
                String zone = row == null ? "" : ExpenseTime.zone(row.data);
                String selected = useSaveTime[0] ? "现在" : ExpenseTime.format(effectiveAt[0], zone);
                String date = useSaveTime[0] ? selected : selected.substring(spansYears ? 0 : 5).replace('-', '/');
                timeMarker.setText(date);
                timeMarker.setContentDescription(selected);
                seekBar.setContentDescription("起算时间 " + selected);
                for (int i = 0; i < tickRow.getChildCount(); i++) {
                    TextView label = (TextView) tickRow.getChildAt(i);
                    boolean active = (int) label.getTag() == seekBar.getProgress();
                    label.setTextColor(active ? style.title : style.muted);
                    label.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                }
            }
            int includedCount = 0;
            Map<String, BigInteger> estimateByCur = new TreeMap<>();
            for (int i = 0; i < displayExpenses.size(); i++) {
                LedgerStore.Event expense = displayExpenses.get(i);
                if (!within.test(expense) || excludedIds.contains(expense.id)) continue;
                includedCount++;
                contributions.get(i).forEach((code, amount) ->
                        estimateByCur.merge(code, BigInteger.valueOf(amount), BigInteger::add));
            }
            estimate(style, preview, includedCount, totalCount, estimateByCur);

            if (listExpanded[0]) {
                ensureRowsBuilt.run();
                for (int i = 0; i < displayExpenses.size() && i < rowBoxes.size(); i++) {
                    LedgerStore.Event expense = displayExpenses.get(i);
                    LinearLayout box = rowBoxes.get(i);
                    boolean inRange = within.test(expense);
                    box.setEnabled(inRange);
                    box.setAlpha(inRange ? 1f : .62f);
                    box.setSelected(inRange && !excludedIds.contains(expense.id));
                }
            }
        };

        Runnable syncExpansion = () -> {
            listScroll.setVisibility(listExpanded[0] ? View.VISIBLE : View.GONE);
            caret.setRotation(listExpanded[0] ? 180f : 0f);
            expandRow.setContentDescription(listExpanded[0] ? "收起逐笔选择，可滑动连选" : "展开逐笔选择");
        };
        syncExpansion.run();
        expandRow.setOnClickListener(v -> {
            LedgerStyle.hapticTick(v);
            listExpanded[0] = !listExpanded[0];
            syncExpansion.run();
            updatePreviewAndRows[0].run();
        });

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-1, -2);
        actLp.topMargin = style.dp(10);
        Button cancel = style.button("取消", LedgerStyle.Action.OUTLINE, dialog::dismiss);
        Button save = style.button("保存", LedgerStyle.Action.PRIMARY, () -> {
            try {
                String mode = MODES[modeIndex[0]];
                long eff = useSaveTime[0] ? System.currentTimeMillis() : effectiveAt[0];
                JSONArray excludedArr = new JSONArray();
                for (String id : new java.util.TreeSet<>(excludedIds)) excludedArr.put(id);
                JSONObject payload = new JSONObject()
                        .put("target", targetMember)
                        .put("memberName", targetName)
                        .put("mode", mode)
                        .put("effectiveAt", eff)
                        .put("excluded", excludedArr);
                if (!firstId[0].isEmpty()) payload.put("firstId", firstId[0]);
                store.saveMemberPolicy(trip, currentPolicy, payload);
                LedgerStyle.hapticConfirm(sheet);
                dialog.dismiss();
                if (onSaved != null) onSaved.run();
            } catch (Exception failure) {
                if (onError != null) onError.accept(failure);
            }
        });
        for (Button action : new Button[]{cancel, save}) {
            action.setTextSize(compact ? 15 : 16);
            action.setMinHeight(style.dp(compact ? 48 : 51));
            action.setPadding(style.dp(5), style.dp(8), style.dp(5), style.dp(8));
        }
        actions.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0, -2, 2.2f);
        saveLp.setMarginStart(style.dp(11));
        actions.addView(save, saveLp);
        panel.addView(actions, actLp);

        syncTabs.run();
        updatePreviewAndRows[0].run();
        SheetViewport.show(dialog, style, panel, cancel);
    }

    /** Vertical drag-to-range-select container modeled after Apple Photos selection sweeping. */
    private static final class DragSelectContainer extends LinearLayout {
        private final ScrollView scroller;
        private final LedgerStyle style;
        private final List<LedgerStore.Event> expenses;
        private final List<LinearLayout> boxes;
        private final Set<String> excluded;
        private final java.util.function.Predicate<LedgerStore.Event> within;
        private final Runnable onChanged;
        private final int touchSlop;
        private final Handler autoScrollHandler = new Handler(Looper.getMainLooper());

        private boolean dragActive;
        private boolean candidateRail;
        private float downX, downY, lastY;
        private int anchorIndex = -1, lastRowIndex = -1;
        private boolean targetChecked;
        private Set<String> snapshotExcluded = Collections.emptySet();
        private int scrollStep;

        private final Runnable autoScrollTick = new Runnable() {
            @Override public void run() {
                if (!dragActive || scrollStep == 0) return;
                scroller.smoothScrollBy(0, scrollStep);
                int idx = rowIndexAt(lastY + scroller.getScrollY() - getTop());
                if (idx >= 0) applySweepTo(idx);
                autoScrollHandler.postDelayed(this, 36);
            }
        };

        DragSelectContainer(Activity activity, ScrollView scroller, LedgerStyle style,
                            List<LedgerStore.Event> expenses, List<LinearLayout> boxes,
                            Set<String> excluded, java.util.function.Predicate<LedgerStore.Event> within,
                            Runnable onChanged) {
            super(activity);
            setOrientation(VERTICAL);
            this.scroller = scroller;
            this.style = style;
            this.expenses = expenses;
            this.boxes = boxes;
            this.excluded = excluded;
            this.within = within;
            this.onChanged = onChanged;
            this.touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        }

        private boolean isInRange(int index) {
            if (index < 0 || index >= expenses.size()) return false;
            return within.test(expenses.get(index));
        }

        private int rowIndexAt(float localY) {
            for (int i = 0; i < boxes.size(); i++) {
                View child = boxes.get(i);
                if (localY >= child.getTop() && localY <= child.getBottom()) return i;
            }
            if (!boxes.isEmpty()) {
                if (localY < boxes.get(0).getTop()) return 0;
                if (localY > boxes.get(boxes.size() - 1).getBottom()) return boxes.size() - 1;
            }
            return -1;
        }

        private void beginSweep(int startIndex) {
            if (!isInRange(startIndex)) return;
            dragActive = true;
            anchorIndex = startIndex;
            lastRowIndex = -1;
            snapshotExcluded = new HashSet<>(excluded);
            targetChecked = excluded.contains(expenses.get(startIndex).id);
            scroller.requestDisallowInterceptTouchEvent(true);
            applySweepTo(startIndex);
        }

        private void applySweepTo(int currentIndex) {
            if (currentIndex < 0 || anchorIndex < 0 || currentIndex == lastRowIndex) return;
            lastRowIndex = currentIndex;
            LedgerStyle.hapticTick(this);
            int lo = Math.min(anchorIndex, currentIndex);
            int hi = Math.max(anchorIndex, currentIndex);
            excluded.clear();
            excluded.addAll(snapshotExcluded);
            for (int i = lo; i <= hi; i++) {
                if (!isInRange(i)) continue;
                String id = expenses.get(i).id;
                if (targetChecked) excluded.remove(id);
                else excluded.add(id);
            }
            onChanged.run();
        }

        @Override public boolean dispatchTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                dragActive = false;
                scrollStep = 0;
                downX = ev.getX();
                downY = ev.getY();
                lastY = downY;
                // Claim the gesture immediately on the left checkbox rail so ScrollView never steals vertical sweeps.
                candidateRail = downX <= style.dp(60) && rowIndexAt(downY) >= 0;
                if (candidateRail) scroller.requestDisallowInterceptTouchEvent(true);
            } else if (action == MotionEvent.ACTION_MOVE && candidateRail && !dragActive) {
                float dy = Math.abs(ev.getY() - downY);
                float dx = Math.abs(ev.getX() - downX);
                if (dy > touchSlop / 2f || dx > touchSlop / 2f) {
                    int idx = rowIndexAt(downY);
                    if (isInRange(idx)) {
                        beginSweep(idx);
                        MotionEvent cancelChild = MotionEvent.obtain(ev);
                        cancelChild.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancelChild);
                        cancelChild.recycle();
                        applySweepTo(rowIndexAt(ev.getY()));
                        return true;
                    }
                }
            } else if (dragActive && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                return onTouchEvent(ev);
            } else if (!dragActive && candidateRail && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                candidateRail = false;
                scroller.requestDisallowInterceptTouchEvent(false);
            }
            return super.dispatchTouchEvent(ev);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
            return dragActive || super.onInterceptTouchEvent(ev);
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (!dragActive) return super.onTouchEvent(ev);
            if (action == MotionEvent.ACTION_MOVE) {
                lastY = ev.getY() - scroller.getScrollY();
                int idx = rowIndexAt(ev.getY());
                if (idx >= 0) applySweepTo(idx);
                // Smooth edge auto-scroll when dragging near the top or bottom of the scroll viewport.
                float viewportY = lastY;
                int edge = style.dp(28);
                int prevStep = scrollStep;
                if (viewportY < edge) scrollStep = -style.dp(10);
                else if (viewportY > scroller.getHeight() - edge) scrollStep = style.dp(10);
                else scrollStep = 0;
                if (scrollStep != 0 && prevStep == 0) autoScrollHandler.postDelayed(autoScrollTick, 36);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                dragActive = false;
                candidateRail = false;
                scrollStep = 0;
                autoScrollHandler.removeCallbacks(autoScrollTick);
                scroller.requestDisallowInterceptTouchEvent(false);
                return true;
            }
            return true;
        }

        @Override protected void onDetachedFromWindow() {
            autoScrollHandler.removeCallbacks(autoScrollTick);
            super.onDetachedFromWindow();
        }
    }
}
