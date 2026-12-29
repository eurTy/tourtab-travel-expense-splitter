package com.rideledger;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Local shortcuts for the create form. Only the head count and an editable title leave this view. */
final class CompanionPicker extends LinearLayout {
    private final Activity activity;
    private final LedgerStyle style;
    private final CompanionProfiles profiles;
    private final CompanionManager manager;
    private final EditText title;
    private final SeekBar size;
    private final List<String> chosen = new ArrayList<>();
    private final Map<String, LinearLayout> rows = new LinkedHashMap<>();
    private List<CompanionProfiles.Profile> people;
    private String suggestion = "";

    CompanionPicker(Activity activity, LedgerStyle style, CompanionProfiles profiles,
                    EditText title, SeekBar size) {
        super(activity);
        this.activity = activity;
        this.style = style;
        this.profiles = profiles;
        this.title = title;
        this.size = size;
        manager = new CompanionManager(activity, style, profiles, this::reload);
        setOrientation(VERTICAL);
        style.panel(this, LedgerStyle.CARD_RADIUS);
        setPadding(style.dp(17), style.dp(6), style.dp(17), style.dp(4));
        reload();
    }

    void dismiss() { manager.dismiss(); }

    void saveSelection(Bundle out) {
        out.putStringArrayList("companions", new ArrayList<>(chosen));
        out.putString("suggestion", suggestion);
    }

    void restoreSelection(Bundle state) {
        List<String> selected = state.getStringArrayList("companions");
        if (selected == null) return;
        chosen.addAll(selected);
        suggestion = state.getString("suggestion", "");
        reconcile();
    }

    private void reload() {
        people = profiles.list(false);
        removeAllViews();
        rows.clear();
        setVisibility(VISIBLE);
        if (!people.isEmpty()) {
            TextView label = style.sectionHeading("历史同伴");
            Button manage = CompanionManager.link(style, "管理", manager::show);
            manage.setContentDescription("管理旅伴");
            addView(style.fittingRow(label, manage), new LayoutParams(-1, -2));
            for (CompanionProfiles.Profile person : people) {
                if (!rows.isEmpty()) style.divider(this);
                LinearLayout row = CompanionManager.row(activity, style, person, () -> toggle(person.id));
                rows.put(person.id, row);
                addView(row, new LayoutParams(-1, -2));
            }
        } else if (!profiles.list(true).isEmpty()) {
            LayoutParams params = new LayoutParams(-2, -2);
            params.gravity = Gravity.END;
            addView(CompanionManager.link(style, "管理旅伴", manager::show), params);
        } else setVisibility(GONE);
        reconcile();
    }

    private void reconcile() {
        // Removal and splitting cannot silently select other people for the new team.
        int before = chosen.size();
        chosen.retainAll(rows.keySet());
        if (before != chosen.size()) {
            size.setProgress(Math.max(1 + chosen.size(), size.getProgress() - (before - chosen.size())));
            updateTitle();
        }
        reflectSelection();
    }

    private void toggle(String id) {
        if (!chosen.remove(id)) {
            if (chosen.size() >= Team.MAX_DEVICES - 1) {
                LedgerStyle.notice(activity, "小队最多 " + Team.MAX_DEVICES + " 人（含本人）");
                return;
            }
            chosen.add(id);
        }
        size.setProgress(1 + chosen.size());
        reflectSelection();
        updateTitle();
    }

    void limitSelection(int available) {
        if (chosen.size() <= available) return;
        chosen.subList(available, chosen.size()).clear();
        reflectSelection();
        updateTitle();
    }

    private void reflectSelection() {
        for (Map.Entry<String, LinearLayout> row : rows.entrySet())
            row.getValue().setSelected(chosen.contains(row.getKey()));
    }

    private void updateTitle() {
        String value = title.getText().toString();
        if (!value.isEmpty() && !value.equals(suggestion)) return;
        // A private alias must never appear in a shared invitation or trip name.
        List<String> names = new ArrayList<>();
        for (CompanionProfiles.Profile p : people)
            if (chosen.contains(p.id) && !names.contains(p.originalName)) names.add(p.originalName);
        suggestion = names.isEmpty() ? "" : "与 " + String.join("、", names) + " 的旅行";
        if (names.size() != chosen.size() || suggestion.length() > 80)
            suggestion = (chosen.size() + 1) + " 人同行";
        title.setText(suggestion);
        title.setSelection(title.length());
    }
}
