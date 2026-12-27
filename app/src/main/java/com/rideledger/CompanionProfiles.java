package com.rideledger;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Local address book only. A profile can group installations, but never substitutes a seat,
 * changes a member's ledger name, or grants access to a trip.
 */
final class CompanionProfiles {
    private static final String GROUP = "group/", ALIAS = "alias/", REMOVED = "removed/";
    private static final Object LOCK = new Object();
    private final LedgerStore store;
    private final SharedPreferences prefs;

    CompanionProfiles(Context context, LedgerStore store) {
        this.store = store;
        prefs = context.getSharedPreferences("companion_profiles", Context.MODE_PRIVATE);
    }

    static final class Profile {
        final String id, name, alias, originalName, lastTrip;
        final int tripCount, deviceCount;
        final boolean releasedOnly;
        final long lastCheckedAt;
        final List<String> deviceIds;
        private final Set<String> trips = new HashSet<>();
        private final long lastActive;

        private Profile(String id, String alias, Set<String> devices, List<LedgerStore.CompanionVisit> visits) {
            this.id = id;
            this.alias = alias;
            LedgerStore.CompanionVisit latest = visits.get(0);
            long checked = 0;
            boolean retired = true;
            for (LedgerStore.CompanionVisit visit : visits) {
                trips.add(visit.tripId);
                checked = Math.max(checked, visit.checkedAt);
                retired &= visit.released;
                if (visit.lastActive() > latest.lastActive()) latest = visit;
            }
            releasedOnly = retired;
            lastActive = latest.lastActive();
            lastCheckedAt = checked;
            originalName = latest.name;
            name = alias.isEmpty() ? originalName : alias;
            lastTrip = latest.tripName;
            tripCount = trips.size();
            deviceIds = Collections.unmodifiableList(new ArrayList<>(devices));
            deviceCount = deviceIds.size();
        }
    }

    List<Profile> list(boolean removed) {
        synchronized (LOCK) {
            Map<String, ?> saved = prefs.getAll();
            if (removed && saved.keySet().stream().noneMatch(k -> k.startsWith(REMOVED))) {
                return Collections.emptyList();
            }
            Map<String, String> links = new HashMap<>();
            for (String key : saved.keySet()) {
                if (!key.startsWith(GROUP)) continue;
                String id = key.substring(GROUP.length());
                for (String device : prefs.getStringSet(key, Collections.emptySet())) links.put(device, id);
            }
            Map<String, List<LedgerStore.CompanionVisit>> history = new LinkedHashMap<>();
            for (LedgerStore.CompanionVisit visit : store.companionVisits()) {
                String id = links.computeIfAbsent(visit.device, CompanionProfiles::singleId);
                if (prefs.getBoolean(REMOVED + id, false) != removed) continue;
                history.computeIfAbsent(id, k -> new ArrayList<>()).add(visit);
            }
            List<Profile> result = new ArrayList<>();
            for (Map.Entry<String, List<LedgerStore.CompanionVisit>> item : history.entrySet()) {
                String id = item.getKey();
                List<LedgerStore.CompanionVisit> visits = item.getValue();
                // Retain a known association even if one installation's last trip was removed.
                Set<String> devices = prefs.getStringSet(GROUP + id, Collections.singleton(visits.get(0).device));
                result.add(new Profile(id, prefs.getString(ALIAS + id, ""), devices, visits));
            }
            result.sort((a, b) -> {
                int byTime = Long.compare(b.lastActive, a.lastActive);
                if (byTime != 0) return byTime;
                int byCount = Integer.compare(b.tripCount, a.tripCount);
                return byCount != 0 ? byCount : a.name.compareToIgnoreCase(b.name);
            });
            return result;
        }
    }

    // No write on first use. A split always recovers the original local IDs and aliases.
    private static String singleId(String device) {
        return UUID.nameUUIDFromBytes(("companion/" + device).getBytes(StandardCharsets.UTF_8)).toString();
    }

    void setAlias(String id, String value) {
        String alias = value == null ? "" : value.trim();
        if (alias.codePointCount(0, alias.length()) > 24 || alias.matches("(?s).*[\\p{Cc}\\p{Zl}\\p{Zp}].*"))
            throw new IllegalArgumentException("别名限 24 字，不能换行");
        synchronized (LOCK) {
            selected(Collections.singletonList(id), false);
            SharedPreferences.Editor edit = prefs.edit();
            if (alias.isEmpty()) edit.remove(ALIAS + id);
            else edit.putString(ALIAS + id, alias);
            save(edit);
        }
    }

    void setRemoved(String id, boolean removed) {
        synchronized (LOCK) {
            selected(Collections.singletonList(id), !removed);
            SharedPreferences.Editor edit = prefs.edit();
            if (removed) edit.putBoolean(REMOVED + id, true);
            else edit.remove(REMOVED + id);
            save(edit);
        }
    }

    int combinedTripCount(List<String> ids) {
        Set<String> trips = new HashSet<>();
        for (Profile p : selected(ids, false)) trips.addAll(p.trips);
        return trips.size();
    }

    String merge(List<String> ids) {
        synchronized (LOCK) {
            List<Profile> profiles = selected(ids, false);
            if (profiles.size() < 2) throw new IllegalArgumentException("请选择至少两位旅伴");
            String id = UUID.randomUUID().toString();
            Set<String> devices = new HashSet<>();
            String alias = "";
            SharedPreferences.Editor edit = prefs.edit();
            for (Profile p : profiles) {
                devices.addAll(p.deviceIds);
                if (alias.isEmpty()) alias = p.alias;
                if (p.deviceCount > 1) edit.remove(GROUP + p.id).remove(ALIAS + p.id);
            }
            if (!alias.isEmpty()) edit.putString(ALIAS + id, alias);
            save(edit.putStringSet(GROUP + id, devices));
            return id;
        }
    }

    void split(String id) {
        synchronized (LOCK) {
            Profile profile = selected(Collections.singletonList(id), false).get(0);
            if (profile.deviceCount < 2) throw new IllegalArgumentException("该旅伴无需拆分");
            save(prefs.edit().remove(GROUP + id).remove(ALIAS + id));
        }
    }

    // Resolve current IDs again when confirming an action; never mutate a stale selection.
    private List<Profile> selected(List<String> ids, boolean removed) {
        Map<String, Profile> profiles = new HashMap<>();
        for (Profile p : list(removed)) profiles.put(p.id, p);
        List<Profile> result = new ArrayList<>();
        for (String id : new LinkedHashSet<>(ids)) {
            Profile p = profiles.get(id);
            if (p == null) throw new IllegalArgumentException("旅伴已变更，请重新选择");
            result.add(p);
        }
        return result;
    }

    private void save(SharedPreferences.Editor edit) {
        if (!edit.commit()) throw new IllegalStateException("旅伴资料保存失败");
    }
}
