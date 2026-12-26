package com.rideledger;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Whole percentages for one complete, ordered group of amounts in one currency. */
final class LedgerPercentages {
    private LedgerPercentages() {}

    // An empty result means the group cannot be shown as shares of a whole. In particular,
    // signed cash and separately rounded FX amounts must not be turned into misleading ratios.
    static <K> Map<K, String> labels(Map<K, BigInteger> parts, BigInteger total) {
        if (total.signum() <= 0) return Collections.emptyMap();
        BigInteger sum = BigInteger.ZERO;
        for (BigInteger amount : parts.values()) {
            if (amount.signum() < 0) return Collections.emptyMap();
            sum = sum.add(amount);
        }
        if (!sum.equals(total)) return Collections.emptyMap();

        Map<K, Integer> points = new LinkedHashMap<>();
        Map<K, BigInteger> remainders = new LinkedHashMap<>();
        int unassigned = 100;
        for (Map.Entry<K, BigInteger> item : parts.entrySet()) {
            BigInteger[] split = item.getValue().multiply(BigInteger.valueOf(100)).divideAndRemainder(total);
            int whole = split[0].intValue();
            points.put(item.getKey(), whole);
            remainders.put(item.getKey(), split[1]);
            unassigned -= whole;
        }
        // Stable sorting awards equal remainders in display order.
        List<K> order = new ArrayList<>(parts.keySet());
        order.sort((a, b) -> remainders.get(b).compareTo(remainders.get(a)));
        for (int i = 0; i < unassigned; i++) {
            K key = order.get(i);
            points.put(key, points.get(key) + 1);
        }

        Map<K, String> labels = new LinkedHashMap<>();
        points.forEach((key, value) -> {
            BigInteger amount = parts.get(key);
            if (value == 0 && amount.signum() > 0) labels.put(key, "<1%");
            else if (value == 100 && amount.compareTo(total) < 0) labels.put(key, ">99%");
            else labels.put(key, value + "%");
        });
        return labels;
    }
}
