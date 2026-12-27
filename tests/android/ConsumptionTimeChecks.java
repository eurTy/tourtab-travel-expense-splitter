package com.rideledger;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

final class ConsumptionTimeChecks {
    private static final Instant NOW = Instant.parse("2027-01-14T16:30:00Z");

    static void run() {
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
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
