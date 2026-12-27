package com.rideledger;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/** Inline completions use only the remaining space between the note and its trailing controls. */
final class ItineraryStrip extends HorizontalScrollView {
    private static final ExecutorService READER = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout items;
    private final EditText field;
    private final NoteInput note;
    private final LedgerStyle style;
    private final LedgerStore store;
    private final String tripId;
    private final Supplier<List<String>> recent;
    private final ViewTreeObserver.OnGlobalLayoutListener onLayout = this::checkKeyboard;
    private ItinerarySuggestions data;
    private Future<?> reader;
    private int request;
    private boolean active;
    private int start, end, space;
    View categories;

    ItineraryStrip(NoteInput note, LedgerStyle style, LedgerStore store, String tripId, Supplier<List<String>> recent) {
        super(note.field.getContext());
        this.note = note;
        this.field = note.field;
        this.style = style;
        this.store = store;
        this.tripId = tripId;
        this.recent = recent;
        setVisibility(GONE);
        setHorizontalScrollBarEnabled(false);
        setHorizontalFadingEdgeEnabled(true);
        setFadingEdgeLength(style.dp(6));
        setOverScrollMode(OVER_SCROLL_NEVER);
        items = new LinearLayout(getContext());
        items.setGravity(Gravity.CENTER_VERTICAL);
        addView(items, new LayoutParams(-2, -2));
        field.setOnFocusChangeListener((v, focused) -> checkKeyboard());
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { render(); }
        });
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnGlobalLayoutListener(onLayout);
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnGlobalLayoutListener(onLayout);
        stop();
        super.onDetachedFromWindow();
    }

    private void stop() {
        active = false;
        request++;
        if (reader != null) reader.cancel(false);
        data = null;
        setVisibility(GONE);
    }

    private void checkKeyboard() {
        boolean show = field.isAttachedToWindow() && field.isEnabled() && field.hasFocus()
                && FormInput.keyboardVisible(field);
        if (active == show) {
            if (active && data != null && dimensionsChanged()) render();
            return;
        }
        if (!show) {
            stop();
            return;
        }
        active = true;
        int token = ++request;
        reader = READER.submit(() -> {
            try {
                ItinerarySuggestions result = ItinerarySuggestions.load(store.events(tripId), recent.get(), Instant.now());
                main.post(() -> {
                    if (token != request || !isAttachedToWindow()) return;
                    data = result;
                    render();
                });
            } catch (RuntimeException unavailable) {
                // Suggestions are optional. Leave the original note and date editable.
                android.util.Log.w("TourTab", "Note suggestions unavailable", unavailable);
            }
        });
    }

    private boolean dimensionsChanged() {
        CharSequence text = field.length() == 0 ? field.getHint() : field.getText();
        int occupied = (int) Math.ceil(field.getPaint().measureText(text, 0, text.length()));
        int left = Math.max(style.dp(56), field.getPaddingStart() + occupied + style.dp(10));
        int right = field.getPaddingEnd() + style.dp(2);
        int available = field.getWidth() - left - right;
        boolean changed = left != start || right != end || available != space;
        start = left;
        end = right;
        space = available;
        return changed;
    }

    private void render() {
        if (!active || data == null) return;
        dimensionsChanged();
        items.removeAllViews();
        if (space < style.dp(68) || field.getText().toString().contains("\n")) {
            setVisibility(GONE);
            return;
        }
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
        params.setMarginStart(start);
        params.setMarginEnd(end);
        setLayoutParams(params);
        String query = field.getText().toString().trim();
        if (query.isEmpty() && !data.stops.isEmpty()) {
            for (ItinerarySuggestions.Stop stop : data.stops)
                add(data.visibleLabel(stop), stop.description(), () -> note.chooseStop(stop));
        } else {
            for (String raw : data.matches(query)) {
                String label = ExpenseCategory.visibleNote(raw);
                add(label, "填入 " + label, () -> note.chooseNote(raw));
            }
        }
        boolean hasChips = items.getChildCount() > 0;
        boolean entering = hasChips && getVisibility() != VISIBLE;
        setVisibility(hasChips ? VISIBLE : GONE);
        scrollTo(0, 0);
        if (entering) {
            LedgerStyle.appear(this);
            post(() -> {
                if (!isShown() || !field.hasFocus()) return;
                // Include quick-entry categories where space permits, keeping the field visible.
                int height = field.getHeight() + style.dp(8);
                if (categories != null && categories.isShown()) {
                    int through = height + categories.getHeight();
                    for (android.view.ViewParent parent = getParent(); parent != null; parent = parent.getParent()) {
                        if (parent instanceof android.widget.ScrollView) {
                            if (((View) parent).getHeight() >= through) height = through;
                            break;
                        }
                    }
                }
                Rect bounds = new Rect(0, 0, field.getWidth(), height);
                field.requestRectangleOnScreen(bounds, true);
            });
        }
    }

    private void add(String label, String description, Runnable select) {
        TextView chip = style.text(label, 12, style.muted);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        chip.setMaxWidth(space);
        chip.setMinHeight(style.dp(44));
        chip.setMinWidth(style.dp(44));
        chip.setGravity(Gravity.CENTER);
        chip.setFontFeatureSettings("tnum");
        chip.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_ledger_reuse, 0, 0, 0);
        chip.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(style.muted));
        chip.setCompoundDrawablePadding(style.dp(3));
        chip.setPaddingRelative(style.dp(3), 0, style.dp(3), 0);
        chip.setBackground(style.ripple(null, LedgerStyle.PILL_RADIUS));
        chip.setContentDescription(description);
        chip.setFocusable(true);
        chip.setOnClickListener(v -> {
            LedgerStyle.hapticTick(v);
            select.run();
        });
        LedgerStyle.pressFeedback(chip);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -1);
        if (items.getChildCount() > 0) size.setMarginStart(style.dp(6));
        items.addView(chip, size);
    }
}
