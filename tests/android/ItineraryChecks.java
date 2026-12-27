package com.rideledger;

import android.content.Context;
import com.rideledger.LedgerStore.Event;
import org.json.JSONObject;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class ItineraryChecks {
    private static final Instant BOOKED = Instant.parse("2026-12-20T12:00:00Z");
    private static final Instant NOW = Instant.parse("2027-01-14T16:30:00Z");

    static void run(Context context) throws Exception {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        long confirmed = NOW.toEpochMilli() + 50273L;
        LocalDate today = LocalDate.of(2027, 1, 15);
        LocalTime minute = LocalTime.of(0, 30);
        require(ConsumptionSheet.resolve(today, minute, false, shanghai, 0, confirmed) == confirmed,
                "today rounded back across the participation boundary");
        require(ConsumptionSheet.resolve(today, minute, false, shanghai, confirmed, confirmed + 8765L) == confirmed,
                "changing a note changed the original instant");
        require(ConsumptionSheet.resolve(today, minute, true, shanghai, 0, confirmed) == NOW.toEpochMilli(),
                "manual clock selection was overwritten");
        LocalDate nextYear = LocalDate.of(2028, 1, 1);
        LocalTime stalePreview = LocalTime.of(0, 25);
        long sameLocalClock = nextYear.atTime(0, 30, 50, 273000000).atZone(shanghai).toInstant().toEpochMilli();
        require(ConsumptionSheet.resolve(nextYear, stalePreview, false, shanghai, 0, confirmed) == sameLocalClock,
                "a new future day lost the actual confirmation time or used the stale preview");
        require(ConsumptionSheet.resolve(nextYear, stalePreview, true, shanghai, 0, confirmed)
                        == nextYear.atTime(stalePreview).atZone(shanghai).toInstant().toEpochMilli(),
                "manual future time was overwritten");
        require(ConsumptionSheet.resolve(nextYear, stalePreview, false, shanghai, confirmed, confirmed + 8765L)
                        == sameLocalClock, "changing an existing date replaced the original local clock");
        ZoneId newYork = ZoneId.of("America/New_York");
        long beforeSpring = Instant.parse("2027-03-13T07:30:10.123Z").toEpochMilli();
        require(ConsumptionSheet.resolve(LocalDate.of(2027, 3, 14), stalePreview, false, newYork, 0, beforeSpring)
                        == Long.MIN_VALUE, "automatic clock silently crossed a daylight saving time gap");
        require(ConsumptionSheet.resolve(LocalDate.of(2027, 3, 14), LocalTime.of(2, 30), true,
                ZoneId.of("America/New_York"), 0L, confirmed) == Long.MIN_VALUE, "daylight saving time gap");
        List<Event> events = new ArrayList<>();
        events.add(expense("1", "【住宿】 汕头1/15"));
        events.add(expense("2", "【交通】 机票:上海-厦门 1/12"));
        events.add(expense("3", "【交通】 深圳 2/30"));
        events.add(expense("4", "【餐食】 午餐"));
        events.add(expense("5", "【餐食】 午餐"));
        events.add(expense("6", "【补给】 水"));
        events.add(expense("7", "【住宿】 广州 1/13"));
        events.add(new Event("8", "trip", "delete", BOOKED.toEpochMilli(),
                new JSONObject().put("target", "7")));
        events.add(expense("9", "【住宿】 福州 1/14"));
        events.add(new Event("10", "trip", "edit", BOOKED.toEpochMilli(),
                new JSONObject().put("target", "9").put("kind", "expense").put("revision", 1)
                        .put("record", new JSONObject().put("note", "【住宿】 潮州 2027-01-16"))));
        events.add(new Event("11", "trip", "transfer", BOOKED.toEpochMilli(),
                new JSONObject().put("note", "苏州1/12")));
        List<String> recent = Arrays.asList("【住宿】 广州 1/13", "【住宿】 福州 1/14", "【补给】 水");
        ItinerarySuggestions data = ItinerarySuggestions.load(events, recent, NOW);
        require(data.stops.size() == 3, "invalid, deleted or superseded itinerary");
        ItinerarySuggestions.Stop legacy = find(data, "汕头");
        require(legacy.confirmDate && LocalDate.of(2027, 1, 15).equals(legacy.day), "ambiguous date was accepted");
        require(legacy.description().equals("确认日期 汕头 · 2027-01-15"), "date confirmation missing from accessibility");
        require(find(data, "厦门").confirmDate && !find(data, "潮州").confirmDate, "route destination or full date");
        require(data.visibleLabel(find(data, "潮州")).equals("潮州 · 1/16"), "visible itinerary year");
        require(data.matches("州").equals(Arrays.asList("【住宿】 潮州 2027-01-16")), "stale shortcut");
        require(data.matches("午").equals(Arrays.asList("【餐食】 午餐")), "category-independent lookup");
        require(data.matches("").get(0).equals("【餐食】 午餐"), "frequency order");
        require(data.matches("未出现").isEmpty(), "unknown keyword");
        require(ExpenseTime.selected(events.get(0).data) == 0, "legacy record was modified");

        Event tagged = expense("12", "【补给】 汕头");
        ExpenseTime.apply(tagged.data, NOW.toEpochMilli(), "Asia/Shanghai");
        events.add(tagged);
        data = ItinerarySuggestions.load(events, recent, NOW);
        ItinerarySuggestions.Stop first = data.stops.get(0);
        require(data.stops.size() == 3 && first.place.equals("汕头") && !first.confirmDate
                        && first.day.equals(LocalDate.of(2027, 1, 15)) && first.zone.equals("Asia/Shanghai"),
                "explicit time must override an inferred date, deduplicate and favor the local travel day");

        data = ItinerarySuggestions.load(Collections.singletonList(expense("13", "南京 2/29")), recent, NOW);
        require(find(data, "南京").day.equals(LocalDate.of(2028, 2, 29)), "leap day clipped");
        data = ItinerarySuggestions.load(Arrays.asList(expense("14", "潮州 2027-01-16"),
                expense("15", "潮州 2028-01-16")), recent, NOW);
        require(data.stops.size() == 2, "different travel years collapsed");
        ItinerarySuggestions.Stop a = data.stops.get(0), b = data.stops.get(1);
        require(!data.visibleLabel(a).equals(data.visibleLabel(b)) && !data.visibleLabel(a).contains("2027")
                        && !data.visibleLabel(b).contains("2028") && a.description().contains("2027-01-16")
                        && b.description().contains("2028-01-16"), "cross-year labels lost their distinct full dates");
        require(data.matches("潮州").contains("潮州 2028-01-16"), "original note was rewritten");
        data = ItinerarySuggestions.load(Collections.emptyList(), recent, NOW);
        require(data.stops.isEmpty() && data.matches("").isEmpty(), "shortcuts resurrected obsolete history");
    }

    private static Event expense(String id, String note) throws Exception {
        return new Event(id, "trip", "expense", BOOKED.toEpochMilli(), new JSONObject().put("note", note));
    }

    private static ItinerarySuggestions.Stop find(ItinerarySuggestions data, String place) {
        for (ItinerarySuggestions.Stop stop : data.stops) if (place.equals(stop.place)) return stop;
        throw new AssertionError("Missing itinerary " + place);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
