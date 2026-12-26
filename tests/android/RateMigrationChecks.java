package com.rideledger;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.UUID;

/** Production currency conversion, pre-journal preferences and late-arriving ledger events. */
final class RateMigrationChecks {
    static void run(Context context) throws Exception {
        crossBase("VND", "25989.0447561790");
        crossBase("IDR", "15898.4635938544");
        crossBase("JPY", "161.8570474282");
        require(LedgerCurrencyRates.referenceQuote("TJS", "USD") == null, "missing reference invented");

        PeerProtocolChecks.Ctx isolated = new PeerProtocolChecks.Ctx(context);
        SharedPreferences prefs = LedgerCurrencyRates.prefs(isolated);
        try (LedgerStore store = new LedgerStore(isolated)) {
            String a = store.createTrip("A", "Lea", "Max").id;
            String b = store.createTrip("B", "Lea", "Max").id;
            String clean = store.createTrip("Clean", "Lea", "Max").id;
            String other = store.createTrip("Other", "Lea", "Max").id;
            TripRates team = store.saveRates(other, TripRates.EMPTY, "CNY", Collections.singletonMap("USD", "0.14"));
            prefs.edit().putString("base_currency", "USD")
                    .putString("rates:" + a + ":CNY", "{\"USD\":\"0.1200\"}")
                    .putString("rates:" + b + ":CNY", "{\"USD\":\"0.15\"}")
                    .putString("rates:" + b + ":USD", "{\"CNY\":\"7.4\"}")
                    .putString("rates:" + other + ":CNY", "{\"USD\":\"0.22\"}").apply();
            require(store.migrateLocalRates(prefs), "no old quotes imported");
            TripRates migrated = store.summary(a).rates;
            require(migrated.revision == 0 && migrated.base.equals("CNY")
                    && migrated.quotes.equals(Collections.singletonMap("USD", "0.12")), "trip A quote lost");
            TripRates second = store.summary(b).rates;
            require(second.base.equals("USD") && second.quotes.equals(Collections.singletonMap("CNY", "7.4")),
                    "mixed distinct base currencies");
            require(store.summary(clean).rates == TripRates.EMPTY && team.id.equals(store.summary(other).rates.id),
                    "legacy settings leaked into an untouched or already configured trip");
            require(!store.migrateLocalRates(prefs) && store.events(a).size() == 1 && store.events(b).size() == 1,
                    "repeated migration appended duplicates");

            TripStatistics report = TripStatistics.load(isolated, store, a);
            TripRates applied = store.saveRates(a, migrated, "CNY", migrated.quotes);
            require(applied.revision == 1 && !applied.id.equals(migrated.id), "explicit confirmation stayed at rev 0");
            require(!report.sameSnapshot(TripStatistics.load(isolated, store, a)), "rate change did not refresh report");
            report.rates = applied;
            require(store.saveRates(a, applied, "CNY", applied.quotes).id.equals(applied.id)
                    && store.events(a).size() == 2, "a repeated confirmation appended duplicate rates");
            JSONObject old = TripRates.payload("CNY", Collections.singletonMap("USD", "0.11"), 0);
            LedgerStore.Event peer = new LedgerStore.Event("ffffffff-ffff-4fff-8fff-ffffffffffff", a, TripRates.KIND, 1, old);
            require(store.mergeStrict(a, new JSONArray().put(peer.json())) == 1
                    && applied.id.equals(store.summary(a).rates.id), "another device's migration won");
            require(report.sameSnapshot(TripStatistics.load(isolated, store, a)), "inactive quote disrupted report");
            try {
                store.saveRates(a, migrated, "CNY", Collections.singletonMap("USD", "0.13"));
                throw new AssertionError("stale form overwrote a newer quote");
            } catch (IllegalStateException expected) {
                require(applied.id.equals(store.summary(a).rates.id), "stale write persisted");
            }
            LedgerStore.Event late = new LedgerStore.Event(UUID.randomUUID().toString(), a, "topup", 2,
                    new JSONObject().put("currency", "CNY").put("person", "a").put("amount", 100));
            require(store.mergeStrict(a, new JSONArray().put(late.json())) == 1
                    && !report.sameSnapshot(TripStatistics.load(isolated, store, a)), "late cash entry left stale report");
        } finally {
            prefs.edit().clear().commit();
            isolated.cleanup();
        }
    }

    private static void crossBase(String base, String perDollar) {
        String quote = LedgerCurrencyRates.referenceQuote(base, "USD");
        BigDecimal reciprocal = Money.exchangeRate(LedgerCurrencyRates.referenceQuote("USD", base));
        require(Money.exchangeRate(quote).multiply(reciprocal).subtract(BigDecimal.ONE).abs()
                .compareTo(new BigDecimal("0.000000000001")) < 0, "inconsistent cross rate for " + base);
        CurrencyConversion conversion = new CurrencyConversion(base, Collections.singletonMap("USD", quote));
        BigInteger actual = conversion.convertColumn(Collections.singletonMap("USD", BigInteger.valueOf(100))).get(base);
        BigInteger expected = new BigDecimal(perDollar).movePointRight(Money.scale(base))
                .setScale(0, RoundingMode.HALF_UP).toBigIntegerExact();
        require(expected.equals(actual), "one USD converted to " + actual + " minor units of " + base);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
