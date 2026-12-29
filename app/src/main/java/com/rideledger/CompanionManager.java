package com.rideledger;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Local contact preferences only. No seat allocation, ledger edits or sync actions. */
final class CompanionManager {
    private final Activity activity;
    private final LedgerStyle style;
    private final CompanionProfiles profiles;
    private final Runnable onChanged;
    private final Map<String, CompanionProfiles.Profile> chosen = new LinkedHashMap<>();
    private Dialog sheet;
    private AlertDialog prompt;
    private LinearLayout list;
    private TextView title, error;
    private Button switchList, alias, remove, action;
    private boolean removed;

    CompanionManager(Activity activity, LedgerStyle style, CompanionProfiles profiles, Runnable onChanged) {
        this.activity = activity;
        this.style = style;
        this.profiles = profiles;
        this.onChanged = onChanged;
    }

    static Button link(LedgerStyle style, String label, Runnable action) {
        Button button = style.button(label, LedgerStyle.Action.QUIET, action);
        Drawable arrow = button.getContext().getDrawable(R.drawable.ic_ledger_next).mutate();
        arrow.setTint(style.muted);
        arrow.setBounds(0, 0, style.dp(16), style.dp(16));
        button.setCompoundDrawablesRelative(null, null, arrow, null);
        button.setCompoundDrawablePadding(style.dp(5));
        button.setTextSize(LedgerStyle.LABEL);
        button.setPaddingRelative(style.dp(8), style.dp(6), 0, style.dp(6));
        return button;
    }

    /** The entire line is a single accessible check target in lists and split history. */
    static LinearLayout checkRow(Activity activity, LedgerStyle style) {
        LinearLayout row = new LinearLayout(activity) {
            @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(info);
                info.setClassName(android.widget.CheckBox.class.getName());
                info.setCheckable(true);
                info.setChecked(isSelected());
            }
        };
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.setBackground(style.ripple(null, LedgerStyle.CONTROL_RADIUS));
        row.setFocusable(true);
        LedgerStyle.pressFeedback(row);

        int[] selected = {android.R.attr.state_selected};
        TextView mark = style.text("✓", LedgerStyle.CAPTION, style.onPrimary);
        mark.setDuplicateParentStateEnabled(true);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        mark.setIncludeFontPadding(false);
        mark.setGravity(Gravity.CENTER);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        StateListDrawable ring = new StateListDrawable();
        ring.addState(selected, style.rounded(style.primary, 0, LedgerStyle.PILL_RADIUS));
        ring.addState(new int[0], style.rounded(0, style.hint, LedgerStyle.PILL_RADIUS));
        mark.setBackground(ring);
        mark.setTextColor(new ColorStateList(new int[][]{selected, {}}, new int[]{style.onPrimary, Color.TRANSPARENT}));
        row.addView(mark, new LinearLayout.LayoutParams(style.dp(23), style.dp(23)));
        return row;
    }

    static LinearLayout row(Activity activity, LedgerStyle style, CompanionProfiles.Profile profile,
                            Runnable toggle) {
        LinearLayout row = checkRow(activity, style);
        row.setMinimumHeight(style.dp(73));
        row.setPadding(0, style.dp(9), 0, style.dp(9));
        String subtitle = profile.releasedOnly ? "已释放 · " + profile.lastTrip : profile.lastTrip;
        row.setContentDescription(profile.name + "，" + subtitle + "，" + profile.tripCount + " 次同行");
        row.setOnClickListener(v -> {
            LedgerStyle.hapticTick(v);
            toggle.run();
        });

        LinearLayout names = new LinearLayout(activity);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView name = style.text(profile.name, 16, style.title);
        name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        name.setIncludeFontPadding(false);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(name);
        TextView trip = style.text(subtitle, LedgerStyle.LABEL, style.muted);
        trip.setIncludeFontPadding(false);
        trip.setPadding(0, style.dp(2), 0, 0);
        trip.setMaxLines(2);
        trip.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(trip);
        LinearLayout.LayoutParams middle = new LinearLayout.LayoutParams(0, -2, 1);
        middle.setMarginStart(style.dp(13));
        middle.setMarginEnd(style.dp(8));
        row.addView(names, middle);
        TextView count = style.text(profile.tripCount + " 次", LedgerStyle.LABEL, style.muted);
        count.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(count);
        return row;
    }

    void show() {
        if (sheet != null && sheet.isShowing()) return;
        sheet = new Dialog(activity, R.style.LedgerSheetHost);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int inset = style.dp(19);
        panel.setPadding(inset, style.dp(12), inset, style.dp(10));
        View handle = new View(activity);
        handle.setBackground(style.rounded(style.divider, 0, 3));
        LinearLayout.LayoutParams grip = new LinearLayout.LayoutParams(style.dp(36), style.dp(4));
        grip.gravity = Gravity.CENTER_HORIZONTAL;
        panel.addView(handle, grip);

        TextView heading = style.heading("旅伴管理", 22);
        heading.setIncludeFontPadding(false);
        panel.addView(heading, full(14));
        title = style.text("历史同伴", LedgerStyle.LABEL, style.muted);
        switchList = link(style, "已移除", () -> {
            removed = !removed;
            reload();
        });
        LinearLayout header = style.fittingRow(title, switchList);
        header.setMinimumHeight(style.dp(42));
        panel.addView(header, full(4));

        ScrollView scroll = new ScrollView(activity);
        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        error = style.text("", LedgerStyle.CAPTION, style.warning);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(error, full(6));

        LinearLayout actions = new LinearLayout(activity);
        actions.setBaselineAligned(false);
        alias = style.button("别名", LedgerStyle.Action.TINT, this::editAlias);
        remove = style.button("移除", LedgerStyle.Action.TINT, this::remove);
        action = style.button("合并", LedgerStyle.Action.PRIMARY, this::applySelection);
        for (Button control : new Button[]{alias, remove, action}) {
            control.setMinHeight(style.dp(52));
            control.setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(8));
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, control == action ? 1.65f : 1f);
            if (control != action) size.setMarginEnd(style.dp(9));
            actions.addView(control, size);
        }
        panel.addView(actions, full(12));
        Button close = style.button("完成", LedgerStyle.Action.QUIET, this::dismiss);
        close.setTextSize(16);
        panel.addView(close, full(6));
        removed = false;
        reload();
        SheetViewport.show(sheet, style, panel, close);
    }

    void dismiss() {
        if (prompt != null) prompt.dismiss();
        if (sheet != null) sheet.dismiss();
    }

    private LinearLayout.LayoutParams full(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = style.dp(top);
        return p;
    }

    private void reload() {
        chosen.clear();
        List<CompanionProfiles.Profile> visible = profiles.list(false);
        List<CompanionProfiles.Profile> hidden = profiles.list(true);
        if (visible.isEmpty() || hidden.isEmpty()) removed = visible.isEmpty() && !hidden.isEmpty();
        title.setText(removed ? "已移除" : "历史同伴");
        switchList.setVisibility(visible.isEmpty() || hidden.isEmpty() ? View.GONE : View.VISIBLE);
        switchList.setText(removed ? "返回" : "已移除");
        list.removeAllViews();
        for (CompanionProfiles.Profile p : removed ? hidden : visible) {
            if (list.getChildCount() > 0) style.divider(list);
            int index = list.getChildCount();
            list.addView(row(activity, style, p, () -> {
                if (chosen.remove(p.id) == null) {
                    if (removed) {
                        chosen.clear();
                        for (int i = 0; i < list.getChildCount(); i++) list.getChildAt(i).setSelected(false);
                    }
                    chosen.put(p.id, p);
                }
                list.getChildAt(index).setSelected(chosen.containsKey(p.id));
                updateControls();
            }), full(0));
        }
        updateControls();
    }

    private CompanionProfiles.Profile single() {
        return chosen.size() == 1 ? chosen.values().iterator().next() : null;
    }

    private void updateControls() {
        CompanionProfiles.Profile one = single();
        boolean split = one != null && one.deviceCount > 1;
        error.setVisibility(View.GONE);
        alias.setVisibility(removed ? View.GONE : View.VISIBLE);
        remove.setVisibility(removed ? View.GONE : View.VISIBLE);
        alias.setEnabled(one != null);
        remove.setEnabled(one != null);
        action.setText(removed ? "恢复" : split ? "拆分" : "合并");
        action.setEnabled(removed ? one != null : split || chosen.size() > 1);
    }

    private void editAlias() {
        CompanionProfiles.Profile one = single();
        if (one == null) return;
        EditText field = FormInput.textField(activity);
        style.boxedInput(field);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        field.setHint(one.originalName);
        field.setContentDescription("旅伴别名");
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        field.setText(one.alias);
        field.setSelectAllOnFocus(true);
        FormInput.done(field);
        LinearLayout wrap = new LinearLayout(activity);
        int inset = style.dp(20);
        wrap.setPadding(inset, style.dp(12), inset, style.dp(4));
        wrap.addView(field, full(0));
        confirm("本机别名", one.originalName + " · 留空恢复原名", wrap, "保存",
                () -> profiles.setAlias(one.id, field.getText().toString().trim()));
        field.requestFocus();
        field.post(() -> { if (field.isAttachedToWindow()) FormInput.showSystemKeyboard(field); });
    }

    private void remove() {
        CompanionProfiles.Profile one = single();
        if (one != null) confirm("移除旅伴", one.name + "\n保留原账目，可随时恢复。", null, "移除",
                () -> profiles.setRemoved(one.id, true));
    }

    private void applySelection() {
        CompanionProfiles.Profile one = single();
        if (removed) {
            if (one != null) change(() -> profiles.setRemoved(one.id, false));
        } else if (one != null && one.deviceCount > 1) {
            confirm("拆分旅伴", one.name + " · " + one.deviceCount + " 个身份\n拆分后恢复各自的原名或别名。", null,
                    "拆分", () -> profiles.split(one.id));
        } else if (chosen.size() > 1) {
            List<String> ids = new ArrayList<>(chosen.keySet());
            LinkedHashSet<String> names = new LinkedHashSet<>();
            int devices = 0;
            for (CompanionProfiles.Profile profile : chosen.values()) {
                names.add(profile.name);
                devices += profile.deviceCount;
            }
            int trips;
            try {
                trips = profiles.combinedTripCount(ids);
            } catch (IllegalArgumentException | IllegalStateException failure) {
                showFailure(failure);
                return;
            }
            String preview = TextUtils.join("、", names) + "\n" + devices + " 个身份 · " + trips + " 次同行"
                    + "\n合并与别名仅本机可见，原账目不变。";
            confirm("合并旅伴", preview, null, "合并", () -> profiles.merge(ids));
        }
    }

    private void confirm(String heading, String summary, View field, String label, Runnable save) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(heading).setMessage(summary).setNegativeButton("取消", null)
                .setPositiveButton(label, (d, which) -> change(save));
        if (field != null) builder.setView(field);
        prompt = builder.show();
        style.alertActions(prompt, LedgerStyle.Action.PRIMARY);
    }

    private void change(Runnable save) {
        try {
            save.run();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            showFailure(failure);
            return;
        }
        LedgerStyle.hapticConfirm(action);
        reload();
        onChanged.run();
    }

    private void showFailure(RuntimeException failure) {
        if (failure instanceof IllegalArgumentException) reload();
        error.setText(failure.getMessage() == null ? "操作失败" : failure.getMessage());
        error.setVisibility(View.VISIBLE);
        LedgerStyle.hapticReject(error);
    }
}
