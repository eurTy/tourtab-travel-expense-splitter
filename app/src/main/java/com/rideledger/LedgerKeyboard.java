package com.rideledger;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.PathShape;
import android.text.Editable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

/** Built-in numeric pad with live addition/subtraction and a responsive currency code keyboard. */
final class LedgerKeyboard extends LinearLayout {
    private static final int KEY_HEIGHT = 50;
    private static final int ROW_GAP = 6;
    private enum KeyFace { INPUT, LETTER, UTILITY, OPERATOR, ACTION }

    private final LedgerStyle style;
    private final View focusSink;
    private final Consumer<Boolean> onVisibilityChanged;
    private final LinearLayout numericPad;
    private final LinearLayout englishPad;
    private final TextView numericAction;
    private final TextView englishAction;
    private TextView exprPreview, exprResult;
    private FormInput.AmountField previewField;
    private final ViewTreeObserver.OnGlobalFocusChangeListener focusChanged = (oldView, newView) -> updateVisibility();
    private final ViewTreeObserver.OnGlobalLayoutListener insetsChanged = this::avoidOverlappingKeyboards;
    private boolean imeOverlapping;

    LedgerKeyboard(Context context, LedgerStyle style, View focusSink) {
        this(context, style, focusSink, null);
    }

    LedgerKeyboard(Context context, LedgerStyle style, View focusSink, Consumer<Boolean> onVisibilityChanged) {
        super(context);
        this.style = style;
        this.focusSink = focusSink;
        this.onVisibilityChanged = onVisibilityChanged;
        setOrientation(VERTICAL);
        setBackground(style.glass(17));
        ShapeTouch.clipTopCorners(this, style.dp(17));
        setVisibility(GONE);

        FrameLayout deck = new FrameLayout(context);
        deck.setClipChildren(false);
        deck.setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(10));
        addView(deck, new LayoutParams(-1, -2));

        numericPad = new LinearLayout(context);
        numericPad.setClipChildren(false);
        numericPad.setOrientation(VERTICAL);
        numericAction = buildActionKey();
        buildNumericPad();
        deck.addView(numericPad, new FrameLayout.LayoutParams(-1, -2));

        englishPad = new LinearLayout(context);
        englishPad.setClipChildren(false);
        englishPad.setOrientation(VERTICAL);
        englishPad.setVisibility(GONE);
        englishAction = buildActionKey();
        buildEnglishPad();
        deck.addView(englishPad, new FrameLayout.LayoutParams(-1, -2));
    }

    private void buildNumericPad() {
        int gap = style.dp(ROW_GAP);
        LinearLayout exprBar = new LinearLayout(getContext());
        exprBar.setOrientation(HORIZONTAL);
        exprBar.setGravity(Gravity.CENTER_VERTICAL);
        exprBar.setBaselineAligned(false);
        exprBar.setClipChildren(false);
        exprPreview = style.text("快捷算式", LedgerStyle.LABEL, style.muted);
        exprPreview.setFontFeatureSettings("tnum");
        exprPreview.setSingleLine(true);
        exprPreview.setEllipsize(TextUtils.TruncateAt.START);
        exprResult = style.text("", LedgerStyle.LABEL, style.muted);
        exprResult.setFontFeatureSettings("tnum");
        exprResult.setSingleLine(true);
        exprResult.setEllipsize(TextUtils.TruncateAt.START);
        LinearLayout expression = new LinearLayout(getContext()) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec) - getPaddingStart() - getPaddingEnd();
                int result = Math.min(Math.max(0, width * 2 / 3), LedgerStyle.textWidth(exprResult));
                int previewWidth = Math.max(0, width - result);
                if (exprPreview.getMaxWidth() != previewWidth) exprPreview.setMaxWidth(previewWidth);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        expression.setPaddingRelative(style.dp(10), 0, style.dp(6), 0);
        expression.addView(exprPreview, new LayoutParams(-2, -2));
        expression.addView(exprResult, new LayoutParams(-2, -2));
        exprBar.addView(expression, new LayoutParams(0, -2, 1f));

        int opW = style.dp(53), opH = style.dp(46);
        for (String op : new String[]{"+", "-"}) {
            TextView key = keyView(op, 21, KeyFace.OPERATOR);
            key.setContentDescription("+".equals(op) ? "加" : "减");
            key.setOnClickListener(v -> insertNumeric(op));
            LayoutParams opParams = new LayoutParams(opW, opH);
            opParams.setMarginStart(gap);
            exprBar.addView(key, opParams);
        }
        LayoutParams barParams = new LayoutParams(-1, opH);
        barParams.bottomMargin = gap;
        numericPad.addView(exprBar, barParams);

        String[][] rows = {
                {"1", "2", "3", "⌫"},
                {"4", "5", "6", "00"},
                {"7", "8", "9", "000"},
                {".", "0", "⌄", "ACTION"}
        };
        int keyHeight = style.dp(getResources().getConfiguration().screenHeightDp < 700 ? 46 : KEY_HEIGHT);
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = new LinearLayout(getContext());
            row.setClipChildren(false);
            row.setOrientation(HORIZONTAL);
            row.setBaselineAligned(false);
            LayoutParams rowParams = new LayoutParams(-1, keyHeight);
            if (r > 0) rowParams.topMargin = gap;
            for (int c = 0; c < rows[r].length; c++) {
                String label = rows[r][c];
                View key;
                if ("ACTION".equals(label)) {
                    key = numericAction;
                } else if ("⌫".equals(label) || "⌄".equals(label) || "00".equals(label) || "000".equals(label)) {
                    TextView button = keyView(label, 17, KeyFace.UTILITY);
                    if ("00".equals(label) || "000".equals(label)) button.setFontFeatureSettings("tnum");
                    if ("⌫".equals(label)) {
                        button.setContentDescription("退格，长按清空");
                        button.setOnClickListener(v -> backspace());
                        button.setOnLongClickListener(v -> clearField());
                    } else if ("⌄".equals(label)) {
                        button.setContentDescription("收起键盘");
                        button.setOnClickListener(v -> {
                            LedgerStyle.hapticTick(v);
                            dismiss();
                        });
                    } else {
                        button.setContentDescription("00".equals(label) ? "输入两个零" : "输入三个零");
                        button.setOnClickListener(v -> insertNumeric(label));
                    }
                    key = button;
                } else {
                    TextView digit = keyView(label, 21, KeyFace.INPUT);
                    digit.setFontFeatureSettings("tnum");
                    digit.setOnClickListener(v -> insertNumeric(label));
                    key = digit;
                }
                LayoutParams params = new LayoutParams(0, -1, 1f);
                if (c > 0) params.setMarginStart(gap);
                row.addView(key, params);
            }
            numericPad.addView(row, rowParams);
        }
    }

    private void buildEnglishPad() {
        int rowGap = style.dp(ROW_GAP);
        int keyGap = style.dp(3);
        int keyHeight = style.dp(48);
        // Each row uses ten equal units and nine gaps at the actual panel width.
        // Half-pitch offsets keep the home and bottom rows centered even inside a sheet.
        String[] qwerty = {"QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM"};
        englishPad.setLayoutDirection(LAYOUT_DIRECTION_LTR);
        for (int r = 0; r < qwerty.length; r++) {
            LinearLayout row = new LinearLayout(getContext());
            row.setClipChildren(false);
            row.setOrientation(HORIZONTAL);
            row.setBaselineAligned(false);
            LayoutParams rowParams = new LayoutParams(-1, keyHeight);
            if (r > 0) rowParams.topMargin = rowGap;
            String line = qwerty[r];
            float indent = (10 - line.length()) / 2f;
            if (indent > 0) {
                LayoutParams start = new LayoutParams(0, -1, indent);
                start.rightMargin = Math.round(indent * keyGap);
                row.addView(new View(getContext()), start);
            }
            for (int i = 0; i < line.length(); i++) {
                String ch = String.valueOf(line.charAt(i));
                TextView key = keyView(ch, 17, KeyFace.LETTER);
                key.setOnClickListener(v -> insertLetter(ch));
                LayoutParams params = new LayoutParams(0, -1, 1f);
                if (i > 0) params.leftMargin = keyGap;
                row.addView(key, params);
            }
            if (indent > 0) {
                LayoutParams end = new LayoutParams(0, -1, indent);
                end.leftMargin = Math.round(indent * keyGap);
                if (r == 2) {
                    TextView back = keyView("⌫", 17, KeyFace.UTILITY);
                    back.setContentDescription("退格，长按清空");
                    back.setOnClickListener(v -> backspace());
                    back.setOnLongClickListener(v -> clearField());
                    row.addView(back, end);
                } else {
                    row.addView(new View(getContext()), end);
                }
            }
            englishPad.addView(row, rowParams);
        }

        LinearLayout bottomRow = new LinearLayout(getContext());
        bottomRow.setOrientation(HORIZONTAL);
        bottomRow.setBaselineAligned(false);
        LayoutParams bottomParams = new LayoutParams(-1, keyHeight);
        bottomParams.topMargin = rowGap;

        TextView collapse = keyView("⌄", 18, KeyFace.UTILITY);
        collapse.setContentDescription("收起键盘");
        collapse.setOnClickListener(v -> {
            LedgerStyle.hapticTick(v);
            dismiss();
        });
        bottomRow.addView(collapse, new LayoutParams(0, -1, 1f));

        TextView clear = keyView("清空", 15, KeyFace.UTILITY);
        clear.setContentDescription("清空货币代码");
        clear.setOnClickListener(v -> clearField());
        LayoutParams clearParams = new LayoutParams(0, -1, 1.2f);
        clearParams.setMarginStart(rowGap);
        bottomRow.addView(clear, clearParams);

        LayoutParams actionParams = new LayoutParams(0, -1, 1.8f);
        actionParams.setMarginStart(rowGap);
        bottomRow.addView(englishAction, actionParams);
        englishPad.addView(bottomRow, bottomParams);
    }

    private TextView buildActionKey() {
        TextView action = keyView("完成", 15, KeyFace.ACTION);
        action.setOnClickListener(v -> performAction());
        return action;
    }

    private TextView keyView(String label, int sp, KeyFace face) {
        boolean icon = "⌫".equals(label) || "⌄".equals(label);
        int color = face == KeyFace.ACTION ? style.onPrimary : style.title;
        TextView view = style.text(icon ? "" : label, sp, color);
        view.setTypeface(LedgerStyle.MEDIUM);
        view.setGravity(Gravity.CENTER);
        // Single-line text scrolls horizontally and can push a centered foreground icon off the key.
        if (!icon) view.setSingleLine(true);
        view.setIncludeFontPadding(false);
        if (face == KeyFace.LETTER || (!icon && getResources().getConfiguration().fontScale > 1.2f)) {
            view.setHorizontallyScrolling(false);
            view.setAutoSizeTextTypeUniformWithConfiguration(10, sp, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        }
        LedgerStyle.pressFeedback(view);
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
        int radius = face == KeyFace.LETTER ? 8 : 13;
        if (face == KeyFace.ACTION) {
            view.setBackground(style.ripple(style.rounded(style.primary, 0, radius), radius));
        } else if (face == KeyFace.UTILITY) {
            view.setBackground(style.ripple(style.rounded(style.soft, style.divider, radius), radius));
        } else {
            style.raisedControl(view, radius);
            view.setElevation(style.dp(2));
        }
        view.setPadding(0, 0, 0, 0);
        if (icon) {
            view.setForeground("⌫".equals(label) ? backspaceIcon() : hideKeyboardIcon());
            view.setForegroundGravity(Gravity.CENTER);
        }
        return view;
    }

    private ShapeDrawable hideKeyboardIcon() {
        Path path = new Path();
        path.addRoundRect(2, 4, 22, 16, 1.5f, 1.5f, Path.Direction.CW);
        for (int y : new int[]{7, 10}) {
            for (int x = 6; x <= 18; x += 3) {
                path.moveTo(x, y);
                path.lineTo(x + .1f, y);
            }
        }
        path.moveTo(8, 13);
        path.lineTo(16, 13);
        path.moveTo(9, 19);
        path.lineTo(12, 21.5f);
        path.lineTo(15, 19);
        return lineIcon(path);
    }

    private ShapeDrawable backspaceIcon() {
        Path path = new Path();
        path.moveTo(2, 12);
        path.lineTo(8, 5);
        path.lineTo(20, 5);
        path.quadTo(22, 5, 22, 7);
        path.lineTo(22, 17);
        path.quadTo(22, 19, 20, 19);
        path.lineTo(8, 19);
        path.close();
        path.moveTo(11, 9);
        path.lineTo(17, 15);
        path.moveTo(17, 9);
        path.lineTo(11, 15);
        return lineIcon(path);
    }

    private ShapeDrawable lineIcon(Path path) {
        ShapeDrawable icon = new ShapeDrawable(new PathShape(path, 24, 24));
        icon.setIntrinsicWidth(style.dp(24));
        icon.setIntrinsicHeight(style.dp(24));
        Paint pen = icon.getPaint();
        pen.setColor(style.primary);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(1.5f);
        pen.setStrokeJoin(Paint.Join.ROUND);
        pen.setStrokeCap(Paint.Cap.ROUND);
        return icon;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnGlobalFocusChangeListener(focusChanged);
        getViewTreeObserver().addOnGlobalLayoutListener(insetsChanged);
        updateVisibility();
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnGlobalFocusChangeListener(focusChanged);
        getViewTreeObserver().removeOnGlobalLayoutListener(insetsChanged);
        bindPreview(null);
        imeOverlapping = false;
        super.onDetachedFromWindow();
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        updateVisibility();
    }

    // A physical key can summon the IME after focus has already moved to a custom field.
    // React once per appearance. The note and other ordinary text fields keep their own IME.
    private void avoidOverlappingKeyboards() {
        boolean overlap = getVisibility() == VISIBLE && hasWindowFocus() && FormInput.keyboardVisible(this);
        if (overlap && !imeOverlapping) {
            EditText field = activeField();
            if (field != null) FormInput.hideSystemKeyboard(field);
        }
        imeOverlapping = overlap;
    }

    private void bindPreview(FormInput.AmountField field) {
        if (previewField == field) return;
        if (previewField != null) previewField.setPreview(null);
        previewField = field;
        if (field != null) field.setPreview(expression -> {
            exprPreview.setText(expression);
            boolean complete = !expression.isEmpty() && Character.isDigit(expression.charAt(expression.length() - 1));
            exprResult.setText(complete ? " = " + field.getText() : "");
        });
    }

    private void updateVisibility() {
        View focused = getRootView().findFocus();
        boolean numeric = focused instanceof FormInput.AmountField && focused.isEnabled() && hasWindowFocus();
        boolean english = focused instanceof FormInput.CurrencyField && focused.isEnabled() && hasWindowFocus();
        boolean show = numeric || english;
        bindPreview(numeric ? (FormInput.AmountField) focused : null);
        if (!show) {
            if (getVisibility() == VISIBLE) {
                setVisibility(GONE);
                if (onVisibilityChanged != null) onVisibilityChanged.accept(false);
            }
            return;
        }
        FormInput.hideSystemKeyboard(focused);
        numericPad.setVisibility(numeric ? VISIBLE : GONE);
        englishPad.setVisibility(english ? VISIBLE : GONE);
        EditText field = (EditText) focused;
        boolean isNext = (field.getImeOptions() & EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_NEXT;
        String actionText = isNext ? "下一项" : "完成";
        numericAction.setText(actionText);
        englishAction.setText(actionText);
        if (getVisibility() != VISIBLE) {
            setVisibility(VISIBLE);
            if (onVisibilityChanged != null) onVisibilityChanged.accept(true);
            if (ValueAnimator.areAnimatorsEnabled()) {
                setAlpha(0f);
                animate().alpha(1f).setDuration(110).start();
            } else {
                setAlpha(1f);
            }
            focused.post(() -> {
                if (!focused.hasFocus()) return;
                Rect bounds = new Rect();
                focused.getDrawingRect(bounds);
                focused.requestRectangleOnScreen(bounds, true);
            });
        }
    }

    private EditText activeField() {
        View focused = getRootView().findFocus();
        if ((focused instanceof FormInput.AmountField || focused instanceof FormInput.CurrencyField) && focused.isEnabled()) {
            return (EditText) focused;
        }
        return null;
    }

    private void insertNumeric(String token) {
        EditText target = activeField();
        if (!(target instanceof FormInput.AmountField)) return;
        if (((FormInput.AmountField) target).editCalculation(token)) return;
        Editable text = target.getText();
        int rawStart = target.getSelectionStart();
        int rawEnd = target.getSelectionEnd();
        int start = rawStart < 0 ? text.length() : Math.min(rawStart, rawEnd);
        int end = rawEnd < 0 ? text.length() : Math.max(rawStart, rawEnd);
        String before = text.subSequence(0, start).toString();
        String after = text.subSequence(end, text.length()).toString();

        String insert = token;
        if (".".equals(token)) {
            if ((before + after).indexOf('.') >= 0) {
                LedgerStyle.hapticReject(this);
                return;
            }
            if (before.isEmpty()) insert = "0.";
        } else {
            boolean zeros = "0".equals(token) || "00".equals(token) || "000".equals(token);
            if (before.isEmpty() && after.isEmpty() && zeros) {
                text.replace(0, text.length(), "0");
                target.setSelection(1);
                LedgerStyle.hapticTick(this);
                return;
            }
            if ("0".equals(before) && after.isEmpty()) {
                if (zeros) {
                    text.replace(0, text.length(), "0");
                    target.setSelection(1);
                } else {
                    text.replace(0, text.length(), token);
                }
                LedgerStyle.hapticTick(this);
                return;
            }
        }

        if (before.length() + insert.length() + after.length() > AmountExpression.MAX_LENGTH) {
            LedgerStyle.hapticReject(this);
            return;
        }
        text.replace(start, end, insert);
        target.setSelection(Math.min(start + insert.length(), target.length()));
        LedgerStyle.hapticTick(this);
    }

    private void insertLetter(String letter) {
        EditText target = activeField();
        if (!(target instanceof FormInput.CurrencyField)) return;
        Editable text = target.getText();
        int rawStart = target.getSelectionStart();
        int rawEnd = target.getSelectionEnd();
        int start = rawStart < 0 ? text.length() : Math.min(rawStart, rawEnd);
        int end = rawEnd < 0 ? text.length() : Math.max(rawStart, rawEnd);
        if (start == end && text.length() >= 3) {
            LedgerStyle.hapticReject(this);
            return;
        }
        // Editable.replace can leave the replacement selected after selectAll().
        text.replace(start, end, letter);
        target.setSelection(Math.min(start + letter.length(), target.length()));
        LedgerStyle.hapticTick(this);
    }

    private void backspace() {
        EditText target = activeField();
        if (target == null) return;
        if (target instanceof FormInput.AmountField && ((FormInput.AmountField) target).editCalculation("⌫")) return;
        Editable text = target.getText();
        int rawStart = target.getSelectionStart();
        int rawEnd = target.getSelectionEnd();
        int start = rawStart < 0 ? text.length() : Math.min(rawStart, rawEnd);
        int end = rawEnd < 0 ? text.length() : Math.max(rawStart, rawEnd);
        if (start != end) text.delete(start, end);
        else if (start > 0) text.delete(start - 1, start);
        LedgerStyle.hapticTick(this);
    }

    private boolean clearField() {
        EditText target = activeField();
        if (target == null) return false;
        target.getText().clear();
        LedgerStyle.hapticTick(this);
        return true;
    }

    private void performAction() {
        EditText target = activeField();
        if (target == null) {
            dismiss();
            return;
        }
        LedgerStyle.hapticConfirm(this);
        int action = target.getImeOptions() & EditorInfo.IME_MASK_ACTION;
        if (action == EditorInfo.IME_ACTION_NEXT) target.onEditorAction(EditorInfo.IME_ACTION_NEXT);
        else dismiss();
    }

    boolean dismiss() {
        if (getVisibility() != VISIBLE) return false;
        bindPreview(null);
        setVisibility(GONE);
        if (onVisibilityChanged != null) onVisibilityChanged.accept(false);
        View focused = getRootView().findFocus();
        if (focusSink != null) focusSink.requestFocus();
        if (focused instanceof EditText) focused.clearFocus();
        return true;
    }
}
