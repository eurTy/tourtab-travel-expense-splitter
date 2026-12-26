package com.rideledger;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Global display base currency (default CNY) and saved/reference conversion quotes (1 base = rate source). */
final class LedgerCurrencyRates {
    static final String PREFS_NAME = "ui";
    static final String KEY_BASE_CURRENCY = "base_currency";
    static final String DEFAULT_BASE = "CNY";

    private static final Map<String, BigDecimal> PER_CNY = new LinkedHashMap<>();
    static {
        PER_CNY.put("CNY", BigDecimal.ONE);
        // Mid-market international reference rates (1 CNY = X), user-overridable in 汇率设置.
        PER_CNY.put("USD", new BigDecimal("0.1497"));
        PER_CNY.put("EUR", new BigDecimal("0.1397"));
        PER_CNY.put("JPY", new BigDecimal("24.23"));
        PER_CNY.put("THB", new BigDecimal("5.10"));
        PER_CNY.put("GBP", new BigDecimal("0.1169"));
        PER_CNY.put("HKD", new BigDecimal("1.17"));
        PER_CNY.put("TWD", new BigDecimal("4.94"));
        PER_CNY.put("KRW", new BigDecimal("199.68"));
        PER_CNY.put("SGD", new BigDecimal("0.1943"));
        PER_CNY.put("AUD", new BigDecimal("0.2296"));
        PER_CNY.put("CAD", new BigDecimal("0.2138"));
        PER_CNY.put("CHF", new BigDecimal("0.1290"));
        PER_CNY.put("MYR", new BigDecimal("0.6228"));
        PER_CNY.put("VND", new BigDecimal("3890.56"));
        PER_CNY.put("MOP", new BigDecimal("1.20"));
        PER_CNY.put("NZD", new BigDecimal("0.251"));
        PER_CNY.put("PHP", new BigDecimal("8.35"));
        PER_CNY.put("IDR", new BigDecimal("2380"));
        PER_CNY.put("RUB", new BigDecimal("13.2"));
    }

    static final class Config {
        final String baseCurrency;
        final Map<String, String> quotes;
        final CurrencyConversion conversion;
        final boolean usingReference;

        Config(String baseCurrency, Map<String, String> quotes, CurrencyConversion conversion, boolean usingReference) {
            this.baseCurrency = baseCurrency;
            this.quotes = Collections.unmodifiableMap(new LinkedHashMap<>(quotes));
            this.conversion = conversion;
            this.usingReference = usingReference;
        }
    }

    private LedgerCurrencyRates() {}

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static String baseCurrency(SharedPreferences prefs) {
        String raw = prefs == null ? DEFAULT_BASE : prefs.getString(KEY_BASE_CURRENCY, DEFAULT_BASE);
        String valid = CurrencyHistory.valid(raw);
        return valid.isEmpty() ? DEFAULT_BASE : valid;
    }

    static void saveBaseCurrency(SharedPreferences prefs, String code) {
        if (prefs == null) return;
        String valid = CurrencyHistory.valid(code);
        if (!valid.isEmpty()) prefs.edit().putString(KEY_BASE_CURRENCY, valid).apply();
    }

    static String referenceQuote(String base, String source) {
        String b = CurrencyHistory.valid(base);
        String s = CurrencyHistory.valid(source);
        if (b.isEmpty() || s.isEmpty()) return null;
        if (b.equals(s)) return "1";
        BigDecimal basePerCny = PER_CNY.get(b);
        BigDecimal srcPerCny = PER_CNY.get(s);
        if (basePerCny == null || srcPerCny == null || basePerCny.signum() <= 0) return null;
        int scale = srcPerCny.compareTo(BigDecimal.TEN) >= 0 ? 2 : 4;
        return srcPerCny.divide(basePerCny, scale, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    static Map<String, String> savedQuotes(SharedPreferences prefs, String tripId, String base) {
        Map<String, String> map = new LinkedHashMap<>();
        if (prefs == null || tripId == null) return map;
        String raw = prefs.getString(ratesKey(tripId, base), null);
        if (raw == null || raw.isEmpty()) return map;
        try {
            JSONObject obj = new JSONObject(raw);
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = obj.optString(k, "").trim();
                if (!v.isEmpty()) map.put(k, v);
            }
        } catch (Exception ignored) {}
        return map;
    }

    static void saveQuotes(SharedPreferences prefs, String tripId, String base, Map<String, String> quotes) {
        if (prefs == null || tripId == null) return;
        String b = CurrencyHistory.valid(base);
        if (b.isEmpty()) return;
        try {
            JSONObject obj = new JSONObject();
            for (Map.Entry<String, String> e : quotes.entrySet()) {
                String k = CurrencyHistory.valid(e.getKey());
                String v = e.getValue() == null ? "" : e.getValue().trim();
                if (k.isEmpty() || v.isEmpty() || k.equals(b)) continue;
                try {
                    Money.exchangeRate(v);
                    obj.put(k, v);
                } catch (IllegalArgumentException ignored) {}
            }
            prefs.edit()
                    .putString(KEY_BASE_CURRENCY, b)
                    .putString(ratesKey(tripId, b), obj.toString())
                    .apply();
        } catch (Exception ignored) {}
    }

    static Config resolve(SharedPreferences prefs, String tripId, Collection<String> allCurrencies) {
        String base = baseCurrency(prefs);
        return resolve(prefs, tripId, base, allCurrencies);
    }

    static Config resolve(SharedPreferences prefs, String tripId, String baseCurrency, Collection<String> allCurrencies) {
        String base = CurrencyHistory.valid(baseCurrency);
        if (base.isEmpty()) base = DEFAULT_BASE;
        Map<String, String> saved = savedQuotes(prefs, tripId, base);
        Map<String, String> merged = new LinkedHashMap<>();
        boolean usedRef = false;
        if (allCurrencies != null) {
            for (String raw : allCurrencies) {
                String code = CurrencyHistory.valid(raw);
                if (code.isEmpty() || code.equals(base)) continue;
                String custom = saved.get(code);
                if (custom != null && validRate(custom)) {
                    merged.put(code, custom);
                } else {
                    String ref = referenceQuote(base, code);
                    if (ref != null) {
                        merged.put(code, ref);
                        usedRef = true;
                    }
                }
            }
        }
        // Keep any extra saved quotes too.
        for (Map.Entry<String, String> e : saved.entrySet()) {
            if (!e.getKey().equals(base) && !merged.containsKey(e.getKey()) && validRate(e.getValue())) {
                merged.put(e.getKey(), e.getValue());
            }
        }
        CurrencyConversion conv = merged.isEmpty() ? null : new CurrencyConversion(base, merged);
        return new Config(base, merged, conv, usedRef);
    }

    private static boolean validRate(String raw) {
        try {
            Money.exchangeRate(raw);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String ratesKey(String tripId, String base) {
        return "rates:" + tripId + ":" + base;
    }
}
