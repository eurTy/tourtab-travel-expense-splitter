package com.rideledger;

import com.rideledger.LedgerStore.Event;
import com.rideledger.LedgerStore.Summary;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Replays a stable ledger snapshot without accessing SQLite or the UI. */
final class LedgerTotals {
    /** Immutable mid-trip join AA participation rule resolved deterministically from append-only events. */
    static final class MemberPolicy {
        final String eventId;
        final String target;
        final String mode; // "after_join", "from_time", "all_history"
        final long effectiveAt;
        final long at;
        final Set<String> excluded;
        final String memberName, firstId;
        // Each pair is [departure, return). An odd final entry is a departure still in effect.
        final List<Long> pauses;

        MemberPolicy(String eventId, String target, String mode, long effectiveAt, long at,
                     Set<String> excluded, String memberName) {
            this(eventId, target, mode, effectiveAt, at, excluded, memberName, "");
        }

        MemberPolicy(String eventId, String target, String mode, long effectiveAt, long at,
                     Set<String> excluded, String memberName, String firstId) {
            this(eventId, target, mode, effectiveAt, at, excluded, memberName, firstId, Collections.emptyList());
        }

        private MemberPolicy(String eventId, String target, String mode, long effectiveAt, long at,
                             Set<String> excluded, String memberName, String firstId, List<Long> pauses) {
            this.firstId = firstId;
            this.eventId = eventId;
            this.target = target;
            this.mode = mode;
            this.effectiveAt = effectiveAt;
            this.at = at;
            this.excluded = Collections.unmodifiableSet(new HashSet<>(excluded));
            this.memberName = memberName == null ? "" : memberName;
            this.pauses = Collections.unmodifiableList(new ArrayList<>(pauses));
        }

        boolean participates(Event expense) {
            return inRange(expense, mode, effectiveAt, firstId) && !excluded.contains(expense.id)
                    && !pausedAt(ExpenseTime.at(expense));
        }

        // Seat availability has no expense ID. Individual exclusions only affect their own bills.
        boolean activeAt(long time) {
            return ("all_history".equals(mode) || time >= effectiveAt) && !pausedAt(time);
        }

        boolean paused() { return pauses.size() % 2 == 1; }
        int pauseCount() { return (pauses.size() + 1) / 2; }
        long lastPauseAt() { return pauses.isEmpty() ? 0 : pauses.get(2 * (pauseCount() - 1)); }

        boolean pausedAt(long at) {
            int index = Collections.binarySearch(pauses, at);
            int edgesThrough = index >= 0 ? index + 1 : -index - 1;
            return edgesThrough % 2 == 1;
        }

        String pauseSummary() {
            if (pauses.isEmpty()) return "";
            String time = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                    .format(new Date(pauses.get(pauses.size() - 1)));
            return paused() ? "自 " + time + " 起暂停共同分摊"
                    : "于 " + time + " 恢复共同分摊，离队期间不补摊";
        }

        static boolean inRange(Event expense, String mode, long effectiveAt, String firstId) {
            long at = ExpenseTime.at(expense);
            return "all_history".equals(mode) || at > effectiveAt
                    || (at == effectiveAt && expense.id.compareTo(firstId) >= 0);
        }
    }

    static Map<String, MemberPolicy> extractPolicies(List<Event> all) {
        List<Event> policyEvents = new ArrayList<>();
        for (Event event : all) {
            if ("member_policy".equals(event.kind)) policyEvents.add(event);
        }
        policyEvents.sort(Comparator.comparingLong((Event e) -> e.at).thenComparing(e -> e.id));
        Map<String, MemberPolicy> active = new HashMap<>();
        for (Event event : policyEvents) {
            JSONObject d = event.data;
            String target = d.optString("target");
            String mode = d.optString("mode");
            if (target.isEmpty() || mode.isEmpty()) continue;
            long effectiveAt = d.optLong("effectiveAt", 0L);
            Set<String> excluded = new HashSet<>();
            JSONArray excludedArray = d.optJSONArray("excluded");
            if (excludedArray != null) {
                for (int i = 0; i < excludedArray.length(); i++) {
                    String id = excludedArray.optString(i);
                    if (!id.isEmpty()) excluded.add(id);
                }
            }
            List<Long> pauses = new ArrayList<>();
            JSONArray boundaries = d.optJSONArray("pauses");
            if (boundaries != null) {
                for (int i = 0; i < boundaries.length(); i++) pauses.add(boundaries.optLong(i));
            } else if (active.containsKey(target)) {
                // A join-rule edit written by an earlier version cannot clear past absences.
                pauses.addAll(active.get(target).pauses);
            }
            active.put(target, new MemberPolicy(event.id, target, mode, effectiveAt, event.at,
                    excluded, d.optString("memberName", ""), d.optString("firstId", ""), pauses));
        }
        return active;
    }

    /**
     * Expand only decoded copies, never the journal sent to peers. A shared bill can
     * predate a seat but be consumed after it joined. Keep every seat as a candidate
     * here and let MemberPolicy apply the consumption time to the resolved revision.
     */
    static void projectGrowth(LedgerStore.Trip trip, List<Event> history) throws JSONException {
        if (trip == null || trip.team == null || trip.team.joinedAt.isEmpty()) return;
        List<String> seats = sharedOrder(trip, null);
        for (Event event : history) {
            JSONObject data = event.data;
            if ("edit".equals(event.kind)) {
                if (!"expense".equals(data.optString("kind"))) continue;
                data = data.getJSONObject("record");
            } else if (!"expense".equals(event.kind)) continue;
            if (!"shared".equals(data.optString("mode"))) continue;

            JSONArray saved = data.optJSONArray("splitOrder");
            List<String> order = saved == null ? seats : sharedOrder(trip, saved);
            data.put("splitOrder", new JSONArray(order));
            // Appending a zero share would silently keep a two-way split whenever
            // everyone participates, since the replay can return its input as-is.
            if (data.has("payments")) {
                ExpensePayments payments = ExpensePayments.read(data);
                if (payments.isMultiCurrency()) {
                    JSONObject shares = new JSONObject();
                    for (Map.Entry<String, Long> total : payments.totalsByCurrency().entrySet())
                        shares.put(total.getKey(), evenShares(total.getValue(), order));
                    data.put("shares", shares);
                    continue;
                }
            }
            data.put("shares", evenShares(data.getLong("amount"), order));
        }
    }

    /** Keep the pre-restore remainder order, then append new seats in Team's stable ID order. */
    static List<String> sharedOrder(LedgerStore.Trip trip, JSONArray saved) {
        List<String> seats = new ArrayList<>(trip.people());
        for (int i = 0; i < trip.people(); i++) seats.add(trip.member(i));
        if (saved == null || trip.team.joinedAt.isEmpty()) return splitOrder(saved, seats);
        List<String> original = new ArrayList<>(), added = new ArrayList<>();
        for (String seat : seats) (trip.team.joinedAt.containsKey(seat) ? added : original).add(seat);
        JSONArray kept = new JSONArray();
        for (int i = 0; i < saved.length(); i++) {
            String seat = saved.optString(i);
            if (original.contains(seat)) kept.put(seat);
        }
        List<String> order = splitOrder(kept, original);
        order.addAll(added);
        return order;
    }

    static JSONObject projectSharesObject(Event event, JSONObject originalShares, boolean multiCurrency,
                                          Map<String, MemberPolicy> policies) throws JSONException {
        if (policies == null || policies.isEmpty() || !"expense".equals(event.kind)) return originalShares;
        if (!"shared".equals(event.data.optString("mode"))) return originalShares;
        if (!multiCurrency) {
            return reSplitSingleObject(event, originalShares, policies, null);
        }
        JSONObject result = new JSONObject();
        Iterator<String> curs = originalShares.keys();
        while (curs.hasNext()) {
            String cur = curs.next();
            result.put(cur, reSplitSingleObject(event, originalShares.getJSONObject(cur), policies, cur));
        }
        return result;
    }

    private static JSONObject reSplitSingleObject(Event event, JSONObject shares,
                                                  Map<String, MemberPolicy> policies, String currency) throws JSONException {
        List<String> allKeys = new ArrayList<>();
        long total = 0L;
        Iterator<String> keys = shares.keys();
        while (keys.hasNext()) {
            String member = keys.next();
            // A zero initial share is still a seat, e.g. splitting one yen three ways.
            allKeys.add(member);
            total = Math.addExact(total, shares.getLong(member));
        }
        // JSON key order is not a financial rule. Use pinned seats m1..m5, or
        // their original order if a backup was restored by another member.
        Collections.sort(allKeys);
        List<String> order = splitOrder(event.data.optJSONArray("splitOrder"), allKeys);
        List<String> eligible = new ArrayList<>();
        for (String member : order) {
            MemberPolicy policy = policies.get(member);
            if (policy == null || policy.participates(event)) eligible.add(member);
        }
        if (eligible.isEmpty()) {
            // A late expense or an edit to a previously personal record can predate every
            // active member. Keep the payments in their original currencies without a debt.
            JSONObject own = new JSONObject();
            for (Map.Entry<String, ExpensePayments.Entry> payment : ExpensePayments.read(event.data).entries().entrySet()) {
                ExpensePayments.Entry paid = payment.getValue();
                if (currency == null || currency.equals(paid.currency)) own.put(payment.getKey(), paid.amount);
            }
            return own;
        }
        if (eligible.size() == allKeys.size()) return shares;
        return evenShares(total, eligible);
    }

    static List<String> splitOrder(JSONArray saved, List<String> seats) {
        if (saved == null || saved.length() != seats.size()) return seats;
        List<String> order = new ArrayList<>(seats.size());
        for (int i = 0; i < saved.length(); i++) {
            String member = saved.optString(i);
            if (!seats.contains(member) || order.contains(member)) return seats;
            order.add(member);
        }
        return order;
    }

    static JSONObject evenShares(long total, List<String> eligible) throws JSONException {
        JSONObject projected = new JSONObject();
        int n = eligible.size();
        long base = total / n;
        long rem = total % n;
        for (int i = 0; i < n; i++) {
            projected.put(eligible.get(i), base + (i < rem ? 1L : 0L));
        }
        return projected;
    }

    /** Read the same per-member, per-currency allocation used by the settlement replay. */
    static long share(LedgerStore.Trip trip, Summary summary, Event expense, int index, String currency) {
        JSONObject data = expense.data;
        if (trip.team == null) {
            long amount = data.optLong("amount"), first = Money.shareA(amount, data.optInt("shareA"));
            return index == 0 ? first : amount - first;
        }
        JSONObject shares = summary.effectiveShares.getOrDefault(expense.id, data.optJSONObject("shares"));
        JSONObject byCurrency = shares.optJSONObject(currency);
        return (byCurrency == null ? shares : byCurrency).optLong(trip.member(index));
    }

    static Summary calculate(boolean team, List<Event> all) {
        Summary summary = new Summary();
        summary.rates = TripRates.current(all);
        Map<String, MemberPolicy> policies = team ? extractPolicies(all) : Collections.emptyMap();
        summary.memberPolicies.putAll(policies);
        for (Event event : LedgerRevisions.visibleRecords(all)) {
            JSONObject d = event.data;
            Changes changes = new Changes();
            try {
                if (team) {
                    summarizeTeam(summary, event, changes, policies);
                    changes.commit();
                    summary.visible.add(event);
                    continue;
                }
                switch (event.kind) {
                    case "opening": case "topup":
                        cash(changes, summary, d.getString("person"), d.getString("currency"), d.getLong("amount"));
                        break;
                    case "expense": {
                        String payer = d.getString("payer"), currency = d.getString("currency");
                        long amount = d.getLong("amount");
                        long aShare = Money.shareA(amount, d.getInt("shareA"));
                        cash(changes, summary, payer, currency, -amount);
                        changes.add(summary.spent, currency, amount);
                        changes.add(summary.debtBToA, currency, "a".equals(payer) ? amount - aShare : -aShare);
                        break;
                    }
                    case "transfer": {
                        String from = d.getString("from"), currency = d.getString("currency");
                        long amount = d.getLong("amount");
                        cash(changes, summary, from, currency, -amount);
                        cash(changes, summary, "a".equals(from) ? "b" : "a", currency, amount);
                        changes.add(summary.debtBToA, currency, "b".equals(from) ? -amount : amount);
                        break;
                    }
                    case "exchange": {
                        String person = d.getString("person");
                        cash(changes, summary, person, d.getString("fromCurrency"), -d.getLong("fromAmount"));
                        cash(changes, summary, person, d.getString("toCurrency"), d.getLong("toAmount"));
                        break;
                    }
                }
                changes.commit();
                summary.visible.add(event);
            } catch (ArithmeticException overflow) {
                summary.incomplete = true;
                summary.visible.add(event);
            } catch (JSONException invalid) { }
        }
        Collections.reverse(summary.visible);
        return summary;
    }

    private static void summarizeTeam(Summary summary, Event event, Changes changes,
                                      Map<String, MemberPolicy> policies) throws JSONException {
        JSONObject d = event.data;
        if ("exchange".equals(event.kind)) {
            Map<String, Long> cash = summary.teamCash.computeIfAbsent(d.getString("person"), id -> new HashMap<>());
            changes.add(cash, d.getString("fromCurrency"), -d.getLong("fromAmount"));
            changes.add(cash, d.getString("toCurrency"), d.getLong("toAmount"));
            return;
        }
        String currency = d.getString("currency");
        long amount = d.getLong("amount");
        switch (event.kind) {
            case "opening": case "topup":
                changes.add(summary.teamCash.computeIfAbsent(d.getString("person"), id -> new HashMap<>()), currency, amount);
                break;
            case "expense": {
                ExpensePayments payments = ExpensePayments.read(d);
                if (payments.isMultiCurrency()) {
                    for (Map.Entry<String, Long> curTotal : payments.totalsByCurrency().entrySet())
                        changes.add(summary.spent, curTotal.getKey(), curTotal.getValue());
                } else {
                    changes.add(summary.spent, currency, amount);
                }
                for (Map.Entry<String, ExpensePayments.Entry> payment : payments.entries().entrySet()) {
                    String member = payment.getKey();
                    long paid = payment.getValue().amount;
                    String payCur = payment.getValue().currency.isEmpty() ? currency : payment.getValue().currency;
                    changes.add(summary.teamCash.computeIfAbsent(member, id -> new HashMap<>()), payCur, -paid);
                    changes.add(summary.teamNet.computeIfAbsent(member, id -> new HashMap<>()), payCur, paid);
                }
                JSONObject shares = projectSharesObject(event, d.getJSONObject("shares"),
                        payments.isMultiCurrency(), policies);
                // A caller may still hold the pre-growth event, even when replay accepted
                // the projected shares as-is. Use the same snapshot as settlement.
                summary.effectiveShares.put(event.id, shares);
                if (payments.isMultiCurrency()) {
                    Iterator<String> curs = shares.keys();
                    while (curs.hasNext()) {
                        String cur = curs.next();
                        JSONObject curShares = shares.getJSONObject(cur);
                        Iterator<String> keys = curShares.keys();
                        while (keys.hasNext()) {
                            String member = keys.next();
                            changes.add(summary.teamNet.computeIfAbsent(member, id -> new HashMap<>()), cur, -curShares.getLong(member));
                        }
                    }
                } else {
                    Iterator<String> keys = shares.keys();
                    while (keys.hasNext()) {
                        String member = keys.next();
                        changes.add(summary.teamNet.computeIfAbsent(member, id -> new HashMap<>()), currency, -shares.getLong(member));
                    }
                }
                break;
            }
            case "transfer": {
                String from = d.getString("from"), to = d.getString("to");
                changes.add(summary.teamCash.computeIfAbsent(from, id -> new HashMap<>()), currency, -amount);
                changes.add(summary.teamCash.computeIfAbsent(to, id -> new HashMap<>()), currency, amount);
                changes.add(summary.teamNet.computeIfAbsent(from, id -> new HashMap<>()), currency, amount);
                changes.add(summary.teamNet.computeIfAbsent(to, id -> new HashMap<>()), currency, -amount);
                break;
            }
        }
    }

    private static void cash(Changes changes, Summary summary, String person, String currency, long delta) {
        changes.add("a".equals(person) ? summary.cashA : summary.cashB, currency, delta);
    }

    private static final class Changes {
        private final Map<Map<String, Long>, Map<String, Long>> totals = new IdentityHashMap<>();

        void add(Map<String, Long> account, String currency, long delta) {
            Map<String, Long> pending = totals.computeIfAbsent(account, ignored -> new HashMap<>());
            pending.put(currency, Math.addExact(pending.getOrDefault(currency, 0L), delta));
        }

        void commit() {
            // Validate all balances before mutating any of them.
            for (Map.Entry<Map<String, Long>, Map<String, Long>> entry : totals.entrySet()) {
                Map<String, Long> account = entry.getKey();
                entry.getValue().replaceAll((currency, delta) ->
                        Math.addExact(account.getOrDefault(currency, 0L), delta));
            }
            totals.forEach(Map::putAll);
        }
    }
}
