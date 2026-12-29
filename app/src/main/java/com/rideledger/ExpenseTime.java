package com.rideledger;

import com.rideledger.LedgerStore.Event;

import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Locale;
import java.util.TimeZone;

/** The ledger books cash at event.at. Allocation and the record timeline use the consumption time. */
final class ExpenseTime {
    static final String TIME = "consumptionAt";
    static final Comparator<Event> NEWEST_FIRST = Comparator.comparingLong(ExpenseTime::at)
            .thenComparing(event -> event.id).reversed();
    private static final String ZONE = "consumptionZone";
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.CHINA);

    private ExpenseTime() {}

    static long selected(JSONObject data) {
        return data == null ? 0L : data.optLong(TIME, 0L);
    }

    static String zone(JSONObject data) {
        return data == null ? "" : data.optString(ZONE, "");
    }

    static long at(Event event) {
        long selected = "expense".equals(event.kind) ? selected(event.data) : 0L;
        return selected > 0L ? selected : event.at;
    }

    static String format(long time, String zone) {
        ZoneId id = zone == null || zone.isEmpty() ? ZoneId.systemDefault() : TimeZone.getTimeZone(zone).toZoneId();
        return DATE_TIME.format(Instant.ofEpochMilli(time).atZone(id));
    }

    static boolean tagged(Event event) {
        JSONObject record = "edit".equals(event.kind) ? event.data.optJSONObject("record") : event.data;
        return record != null && record.has(TIME);
    }

    static boolean valid(String kind, JSONObject data) throws JSONException {
        if (!data.has(TIME) && !data.has(ZONE)) return true;
        if (!"expense".equals(kind) || !(data.opt(ZONE) instanceof String)) return false;
        long time = LedgerRules.exactLong(data, TIME);
        String zone = zone(data);
        if (time <= 0 || time > 253402300799999L || zone.isEmpty() || zone.length() > 128) return false;
        // An unrecognized ID silently maps to GMT in java.util.TimeZone. Do not shift the reporting day.
        return zone.equals(TimeZone.getTimeZone(zone).getID());
    }

    static JSONObject apply(JSONObject expense, long time, String zone) throws JSONException {
        if (time == 0) {
            expense.remove(TIME);
            expense.remove(ZONE);
        } else {
            expense.put(TIME, time).put(ZONE, zone);
            if (!valid("expense", expense)) throw new IllegalArgumentException("消费时间或时区无效");
        }
        return expense;
    }
}
