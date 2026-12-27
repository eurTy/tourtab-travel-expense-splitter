package com.rideledger;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A read-only index of one trip's current expenses, independent of category. */
final class ItinerarySuggestions {
    private static final Pattern DATE = Pattern.compile(
            "(?<![\\d/.-])(?:(\\d{4})[年/-])?(\\d{1,2})[月/-](\\d{1,2})日?(?![\\d/.-])");
    private static final Pattern PLACE = Pattern.compile("[\\p{L}][\\p{L} ·.'’]{0,29}");
    private static final Pattern PREFIX = Pattern.compile("^(?:机票|车票|高铁|航班|住宿|酒店|地点|目的地|交通)\\s*[:：]\\s*");
    private static final Pattern ROUTE = Pattern.compile("\\s*(?:[-–—→]|至|到)\\s*");
    private static final int MAX_ITINERARY = 32, MAX_NOTES = 200;
    final List<Stop> stops;
    private final List<String> notes;
    private final Set<String> repeatedLabels = new HashSet<>();

    static final class Stop {
        final String place, zone;
        final LocalDate day;
        final boolean confirmDate;

        Stop(String place, LocalDate day, String zone, boolean confirmDate) {
            this.place = place;
            this.day = day;
            this.zone = zone;
            this.confirmDate = confirmDate;
        }

        String label() {
            return place + " · " + day.getMonthValue() + "/" + day.getDayOfMonth();
        }

        String description() {
            return (confirmDate ? "确认日期 " : "填入 ") + place + " · " + day;
        }
    }

    private ItinerarySuggestions(List<Stop> stops, List<String> notes) {
        this.stops = stops;
        this.notes = notes;
        Set<String> seen = new HashSet<>();
        for (Stop stop : stops) if (!seen.add(stop.label())) repeatedLabels.add(stop.label());
    }

    String visibleLabel(Stop stop) {
        String label = stop.label();
        return repeatedLabels.contains(label)
                ? label + " " + stop.day.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.CHINA) : label;
    }

    static ItinerarySuggestions load(List<LedgerStore.Event> events, List<String> recent, Instant now) {
        Map<String, Stop> distinct = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<LedgerStore.Event> records = LedgerRevisions.visibleRecords(events);
        for (int i = records.size() - 1; i >= 0; i--) {
            LedgerStore.Event record = records.get(i);
            if (!"expense".equals(record.kind) || record.conflicted()) continue;
            String raw = record.data.optString("note").trim();
            String details = ExpenseCategory.details(raw);
            if (details.isEmpty()) continue;
            counts.put(raw, counts.getOrDefault(raw, 0) + 1);
            Stop stop = extract(details, record);
            if (stop == null) continue;
            String key = stop.place.toLowerCase(Locale.ROOT) + "/" + stop.day;
            Stop first = distinct.get(key);
            if (first == null || first.confirmDate && !stop.confirmDate) distinct.put(key, stop);
        }
        List<Stop> stops = new ArrayList<>(distinct.values());
        // The same instant can be a different travel day in another zone.
        stops.sort(Comparator.comparingLong(s -> Math.abs(ChronoUnit.DAYS.between(
                now.atZone(TimeZone.getTimeZone(s.zone).toZoneId()).toLocalDate(), s.day))));
        List<String> notes = new ArrayList<>(counts.keySet());
        // Local shortcuts break frequency ties only when their original records are still visible.
        notes.sort(Comparator.<String>comparingInt(counts::get).reversed().thenComparingInt(s -> {
            int rank = recent.indexOf(s);
            return rank < 0 ? recent.size() : rank;
        }));
        return new ItinerarySuggestions(first(stops, MAX_ITINERARY), first(notes, MAX_NOTES));
    }

    private static <T> List<T> first(List<T> entries, int limit) {
        if (entries.size() <= limit) return entries;
        return new ArrayList<>(entries.subList(0, limit));
    }

    List<String> matches(String input) {
        String query = input.trim().toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String note : notes) {
            String text = ExpenseCategory.details(note).toLowerCase(Locale.ROOT);
            if (text.contains(query) && !text.equals(query)) result.add(note);
            if (result.size() == NoteHistory.LIMIT) break;
        }
        return result;
    }

    private static Stop extract(String text, LedgerStore.Event record) {
        long selected = ExpenseTime.selected(record.data);
        TimeZone zone = selected > 0 ? TimeZone.getTimeZone(ExpenseTime.zone(record.data)) : TimeZone.getDefault();
        LocalDate day = Instant.ofEpochMilli(selected > 0 ? selected : record.at).atZone(zone.toZoneId()).toLocalDate();
        Matcher date = DATE.matcher(text);
        boolean uncertain = false;
        if (date.find()) {
            String prefix = text.substring(0, date.start()).trim();
            String suffix = text.substring(date.end()).trim();
            if (!prefix.isEmpty() && !suffix.isEmpty()) return null;
            text = prefix.isEmpty() ? suffix : prefix;
            if (selected == 0) {
                // A handwritten month/day has no year. Offer an editable starting point only.
                try {
                    MonthDay md = MonthDay.of(Integer.parseInt(date.group(2)), Integer.parseInt(date.group(3)));
                    uncertain = date.group(1) == null;
                    day = uncertain ? nearest(md, day) : LocalDate.of(Integer.parseInt(date.group(1)),
                            md.getMonthValue(), md.getDayOfMonth());
                } catch (DateTimeException invalid) { return null; }
                if (day.getYear() < 1970) return null;
            }
        } else if (selected == 0) return null;
        String place = PREFIX.matcher(text).replaceFirst("");
        String[] route = ROUTE.split(place, -1);
        place = route[route.length - 1].trim();
        if (!PLACE.matcher(place).matches()) return null;
        return new Stop(place, day, zone.getID(), uncertain);
    }

    private static LocalDate nearest(MonthDay md, LocalDate booking) {
        LocalDate best = null;
        for (int year = booking.getYear() - 4; year <= booking.getYear() + 4; year++) {
            if (!md.isValidYear(year)) continue;
            LocalDate candidate = md.atYear(year);
            if (best == null || Math.abs(ChronoUnit.DAYS.between(booking, candidate))
                    < Math.abs(ChronoUnit.DAYS.between(booking, best))) best = candidate;
        }
        return best;
    }
}
