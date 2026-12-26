package com.rideledger;

import java.util.Arrays;
import java.util.List;

/** The optional category at the start of an ordinary expense note. */
enum ExpenseCategory {
    TRANSPORT("交通", R.drawable.ic_category_train),
    LODGING("住宿", R.drawable.ic_category_bed),
    MEALS("餐食", R.drawable.ic_category_meal),
    SUPPLIES("补给", R.drawable.ic_category_supplies),
    OTHER("未分类", 0);

    static final List<ExpenseCategory> SHORTCUTS = Arrays.asList(TRANSPORT, LODGING, MEALS, SUPPLIES);
    final String label;
    final int iconRes;

    ExpenseCategory(String label, int iconRes) {
        this.label = label;
        this.iconRes = iconRes;
    }

    private String tag() { return "【" + label + "】"; }

    String applyTo(String note) {
        return tag() + " " + note.trim();
    }

    static String details(String note) {
        String text = note.trim();
        ExpenseCategory category = explicit(text);
        return category == OTHER ? text : text.substring(category.tag().length()).trim();
    }

    static ExpenseCategory explicit(String note) {
        String text = note.trim();
        for (ExpenseCategory category : SHORTCUTS) if (text.startsWith(category.tag())) return category;
        return OTHER;
    }

    static String visibleNote(String note) {
        ExpenseCategory category = explicit(note);
        if (category == OTHER) return note;
        String detail = details(note);
        return detail.isEmpty() ? category.label : category.label + " · " + detail;
    }

    static ExpenseCategory fromNote(String note) {
        return explicit(note);
    }
}
