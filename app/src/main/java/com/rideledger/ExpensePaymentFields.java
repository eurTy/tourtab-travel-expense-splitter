package com.rideledger;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Supplier;

/** Compact per-member payment fields sharing the global currency history and built-in keyboard. */
final class ExpensePaymentFields extends LinearLayout {
    private final PaymentRow[] rows;
    private final PaymentTotalsView total;
    private final LedgerStyle style;
    private final Supplier<String> currency;
    private LedgerStore.Trip trip;

    ExpensePaymentFields(Activity activity, LedgerForms forms, LedgerStyle style, LedgerStore.Trip trip,
                         Supplier<String> currency, String initialCurrency, ExpensePayments initial) {
        super(activity);
        this.trip = trip;
        this.currency = currency;
        this.style = style;
        setOrientation(VERTICAL);
        setClipChildren(false);
        String fallbackCode = safeCode(initialCurrency, safeCode(currency.get(), "CNY"));
        rows = new PaymentRow[trip.people()];
        for (int i = 0; i < trip.people(); i++) {
            String member = trip.member(i);
            String rowCode = initial != null && initial.minor(member) > 0
                    ? safeCode(initial.currencyOf(member, fallbackCode), fallbackCode)
                    : fallbackCode;

            PaymentRow row = new PaymentRow(activity, forms, style, trip.id, rowCode, i);
            long value = initial == null ? 0 : initial.minor(member);
            if (value > 0) row.amount.setText(Money.amountText(value, rowCode));
            rows[i] = row;
            if (i > 0) FormInput.next(rows[i - 1].amount, row.amount);
            LayoutParams spacing = new LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            spacing.bottomMargin = style.dp(2);
            addView(row, spacing);
        }
        FormInput.done(rows[rows.length - 1].amount);
        style.divider(this);
        total = new PaymentTotalsView(activity, style, true);
        total.setPadding(0, style.dp(12), 0, style.dp(4));
        addView(total, new LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        updateRoster(trip);
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable value) { refresh(); }
        };
        for (PaymentRow row : rows) {
            row.amount.addTextChangedListener(watcher);
            row.currency.field.addTextChangedListener(watcher);
        }
        showPayments(initial != null);
    }

    private static String safeCode(String raw, String fallback) {
        try { return Money.code(raw); }
        catch (IllegalArgumentException ignored) { return fallback; }
    }

    void showPayments(boolean show) {
        setVisibility(show ? VISIBLE : GONE);
        refresh();
    }

    void updateRoster(LedgerStore.Trip latest) {
        trip = latest;
        for (int i = 0; i < rows.length; i++) {
            String member = trip.member(i);
            String name = trip.nameOf(member) + (member.equals(trip.localPerson) ? "（我）" : "");
            PaymentRow row = rows[i];
            row.person.bind(name);
            row.amount.setContentDescription("实付金额，" + name);
            row.currency.field.setContentDescription("货币，" + name);
        }
    }

    ExpensePayments read(String defaultCode) throws Exception {
        return read(defaultCode, true).requireMultiple();
    }

    private ExpensePayments read(String fallback, boolean validateCode) throws Exception {
        String[] resolved = new String[rows.length];
        String[] values = new String[rows.length];
        for (int i = 0; i < rows.length; i++) {
            PaymentRow row = rows[i];
            String rawCode = row.currency.field.getText().toString().trim();
            resolved[i] = validateCode && !rawCode.isEmpty() ? Money.code(rawCode) : safeCode(rawCode, fallback);
            values[i] = row.amount.getText().toString();
        }
        return LedgerActions.payments(trip, resolved, values);
    }

    void refresh() {
        if (getVisibility() != VISIBLE) return;
        String fallback = safeCode(currency.get(), "CNY");
        try { total.show(read(fallback, false).totalsByCurrency(), fallback); }
        catch (Exception invalid) { total.showError(invalid.getMessage()); }
        requestLayout();
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int available = MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight();
        if (available > 0) {
            int nameWidth = 0;
            int controlWidth = 0;
            int gap = style.dp(LedgerStyle.CONTROL_GAP);
            for (PaymentRow row : rows) {
                nameWidth = Math.max(nameWidth, row.person.desiredWidth());
                int amountWidth = Math.max(style.dp(available < style.dp(330) ? 90 : 111), row.amountWidth());
                controlWidth = Math.max(controlWidth, amountWidth + row.currencyWidth + gap);
            }
            // Share column boundaries even if only one member has a long name or a large amount.
            boolean nameAbove = nameWidth + controlWidth > available;
            for (PaymentRow row : rows)
                row.fit(nameAbove ? MATCH_PARENT : available - controlWidth, controlWidth > available);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    static final class MemberLabel extends LinearLayout {
        final TextView name;
        private final LedgerStyle style;
        private final int seat;

        MemberLabel(Activity activity, LedgerStyle style, int seat) {
            super(activity);
            this.style = style;
            this.seat = seat;
            setGravity(Gravity.CENTER_VERTICAL);
            setBaselineAligned(false);
            name = style.text("", style.windowWidth() < style.dp(370) ? 14 : 15, style.title);
            name.setTypeface(LedgerStyle.MEDIUM);
            name.setPaddingRelative(style.dp(8), 0, style.dp(8), 0);
            addView(name, new LayoutParams(0, WRAP_CONTENT, 1));
        }

        void bind(String display) {
            if (getChildCount() == 2) {
                if (display.contentEquals(name.getText())) return;
                removeViewAt(0);
            }
            addView(style.memberAvatar(display, seat, 30), 0, new LayoutParams(style.dp(30), style.dp(30)));
            name.setText(display);
        }

        int desiredWidth() { return style.dp(30) + LedgerStyle.textWidth(name); }
    }

    private static final class PaymentRow extends LinearLayout {
        final MemberLabel person;
        final EditText amount;
        final LedgerForms.CurrencyInput currency;
        final LinearLayout controls;
        final int currencyWidth, gap;

        PaymentRow(Activity activity, LedgerForms forms, LedgerStyle style, String tripId, String currencyCode, int seat) {
            super(activity);
            gap = style.dp(LedgerStyle.CONTROL_GAP);
            setGravity(Gravity.CENTER_VERTICAL);
            setBaselineAligned(false);
            setClipChildren(false);
            setMinimumHeight(style.dp(68));
            person = new MemberLabel(activity, style, seat);
            addView(person, new LayoutParams(WRAP_CONTENT, WRAP_CONTENT));

            controls = new LinearLayout(activity);
            controls.setGravity(Gravity.CENTER_VERTICAL);
            controls.setBaselineAligned(false);
            controls.setClipChildren(false);
            amount = forms.field(person.name, "0", true);
            forms.sheetAmount(amount);
            controls.addView(amount, new LayoutParams(0, WRAP_CONTENT, 1));
            currency = forms.inlineCurrencyField(controls, tripId, currencyCode);
            currencyWidth = currency.row.getLayoutParams().width;
            addView(controls, new LayoutParams(0, WRAP_CONTENT, 1));
        }

        int amountWidth() { return LedgerStyle.textWidth(amount) + gap / 2; }

        void fit(int nameWidth, boolean currencyBelow) {
            boolean nameAbove = nameWidth == MATCH_PARENT;
            int direction = nameAbove ? VERTICAL : HORIZONTAL;
            if (getOrientation() != direction || person.getLayoutParams().width != nameWidth) {
                setOrientation(direction);
                person.setLayoutParams(new LayoutParams(nameWidth, WRAP_CONTENT));
                person.setPadding(0, nameAbove ? gap : 0, 0, nameAbove ? gap : 0);
                controls.setLayoutParams(new LayoutParams(nameAbove ? MATCH_PARENT : 0, WRAP_CONTENT, nameAbove ? 0 : 1));
            }
            int controlDirection = currencyBelow ? VERTICAL : HORIZONTAL;
            if (controls.getOrientation() != controlDirection) {
                controls.setOrientation(controlDirection);
                controls.setGravity(currencyBelow ? Gravity.END : Gravity.CENTER_VERTICAL);
                amount.setLayoutParams(new LayoutParams(currencyBelow ? MATCH_PARENT : 0, WRAP_CONTENT, currencyBelow ? 0 : 1));
                LayoutParams currencySize = new LayoutParams(currencyWidth, WRAP_CONTENT);
                if (currencyBelow) currencySize.topMargin = gap / 2;
                else currencySize.setMarginStart(gap);
                currency.row.setLayoutParams(currencySize);
            }
        }
    }
}
