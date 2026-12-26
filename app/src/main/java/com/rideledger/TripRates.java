package com.rideledger;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/** One atomic set of quotes per trip. Replicas resolve concurrent saves by revision, then stable id. */
final class TripRates {
    static final String KIND = "trip_rates";
    static final TripRates EMPTY = new TripRates("", -1L, LedgerCurrencyRates.DEFAULT_BASE, Collections.emptyMap());
    final String id, base;
    final long revision;
    final Map<String, String> quotes;

    private TripRates(String id, long revision, String base, Map<String, String> quotes) {
        this.id = id;
        this.revision = revision;
        this.base = base;
        this.quotes = Collections.unmodifiableMap(quotes);
    }

    static TripRates current(Iterable<LedgerStore.Event> events) {
        TripRates current = EMPTY;
        for (LedgerStore.Event event : events) {
            if (!KIND.equals(event.kind)) continue;
            try {
                TripRates candidate = decode(event.id, event.data);
                if (candidate != null && (candidate.revision > current.revision ||
                        (candidate.revision == current.revision && candidate.id.compareTo(current.id) > 0)))
                    current = candidate;
            } catch (JSONException | IllegalArgumentException invalid) {
                throw new IllegalStateException("旅行汇率格式无效", invalid);
            }
        }
        return current;
    }

    static TripRates decode(String id, JSONObject data) throws JSONException {
        String base = data.getString("base");
        if (!Money.code(base).equals(base)) throw new IllegalArgumentException("结算币种无效");
        long revision = LedgerRules.exactLong(data, "revision");
        if (revision < 0 || revision >= Long.MAX_VALUE - 1) throw new IllegalArgumentException("汇率版本无效");
        JSONObject raw = data.getJSONObject("quotes");
        Map<String, String> quotes = new TreeMap<>();
        for (Iterator<String> it = raw.keys(); it.hasNext();) {
            String source = it.next();
            if (base.equals(source) || !Money.code(source).equals(source) || !(raw.get(source) instanceof String))
                throw new IllegalArgumentException("汇率币种无效");
            quotes.put(source, Money.exchangeRate(raw.getString(source)).stripTrailingZeros().toPlainString());
        }
        return new TripRates(id, revision, base, quotes);
    }

    static JSONObject payload(String base, Map<String, String> quotes, long revision) {
        try {
            JSONObject obj = new JSONObject().put("base", Money.code(base)).put("revision", revision)
                    .put("quotes", new JSONObject(quotes));
            TripRates checked = decode("", obj);
            return obj.put("quotes", new JSONObject(checked.quotes));
        } catch (JSONException e) { throw new IllegalArgumentException("汇率格式无效", e); }
    }
}
