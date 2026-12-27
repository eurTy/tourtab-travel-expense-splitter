package com.rideledger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A trip keeps its original fingerprint. Its original grants bootstrap the
 * roster. Each later change is signed by a currently bound installation.
 * Replicas union the signed changes and replay in logical order, so two
 * offline edits of different seats survive the next exchange.
 */
final class TeamRoster {
    private static final String DOMAIN = "tourtab-members-2";
    private final Team team;
    private final Map<String, JSONObject> roots = new TreeMap<>();
    private final Map<String, JSONObject> changes = new TreeMap<>();
    private final Map<String, JSONObject> authors = new HashMap<>();
    private final Set<String> retired = new HashSet<>();
    private final JSONObject[] active;
    private JSONObject base;
    private int clock;
    int removed;
    final Map<String, JSONObject> past = new LinkedHashMap<>();

    private TeamRoster(Team team) {
        this.team = team;
        active = new JSONObject[team.size()];
    }

    static boolean managed(JSONObject snapshot) {
        return snapshot != null && DOMAIN.equals(snapshot.optString("domain"));
    }

    static String nameKey(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Z}\\s\\p{P}]+", "");
    }

    static boolean matches(String a, String b) {
        if (a == null || b == null) return false;
        String key = nameKey(a);
        return a.equalsIgnoreCase(b) || (!key.isEmpty() && key.equals(nameKey(b)));
    }

    static TeamRoster load(Team team, JSONObject saved, JSONArray seats, JSONObject incoming) throws Exception {
        TeamRoster state = new TeamRoster(team);
        state.collect(saved);
        state.collect(incoming);
        for (int i = 0; i < seats.length(); i++) {
            JSONObject grant = seats.getJSONObject(i);
            if (!grant.has("by")) state.root(grant);
        }
        state.replay();
        return state;
    }

    private void collect(JSONObject snapshot) throws Exception {
        if (snapshot == null) return;
        JSONObject legacy = snapshot;
        if (managed(snapshot)) {
            check(team.fingerprint.equals(snapshot.getString("team")));
            legacy = snapshot.optJSONObject("base");
            JSONArray initial = snapshot.getJSONArray("roots");
            check(initial.length() <= Team.MAX_DEVICES * 2);
            for (int i = 0; i < initial.length(); i++) root(initial.getJSONObject(i));
            JSONArray log = snapshot.getJSONArray("changes");
            check(log.length() > 0 && log.length() <= 256);
            for (int i = 0; i < log.length(); i++) {
                JSONObject op = log.getJSONObject(i);
                int seq = op.getInt("seq");
                check(seq > 0 && seq <= 256);
                clock = Math.max(clock, seq);
                // When clocks tie, release before enrollment. Use a stable tie-breaker.
                changes.put(String.format(Locale.ROOT, "%03d", seq) +
                        ("bind".equals(op.getString("action")) ? "1" : "0") + PeerWire.hash(op), op);
            }
        }
        if (legacy != null) {
            TeamAllocation.verify(team, legacy);
            if (base == null || base.getLong("revision") < legacy.getLong("revision")) base = legacy;
        }
    }

    private void root(JSONObject grant) throws Exception {
        String hash = PeerWire.hash(grant);
        if (roots.containsKey(hash)) return;
        team.verifyGrant(grant, grant.getString("device"), grant.getString("key"), grant.getString("member"));
        roots.put(hash, grant);
    }

    private void replay() throws Exception {
        for (Map.Entry<String, JSONObject> item : roots.entrySet()) {
            JSONObject grant = item.getValue();
            int slot = grant.getInt("seat");
            authors.put(item.getKey(), grant);
            if (TeamAllocation.permits(base, grant) && active[slot] == null) active[slot] = grant;
        }
        check(active[0] != null);
        for (JSONObject op : changes.values()) {
            int slot = op.getInt("seat");
            check(slot >= 0 && slot < active.length);
            String action = op.getString("action");
            String signer = op.getString("by");
            JSONObject author = authors.get(signer);
            check(author != null && op.getInt("seq") > author.optInt("seq"));
            JSONObject expected = body(action, slot, signer, op.getInt("seq"), op);
            String signature = op.getString("signature");
            check(Team.verify(author.getString("key"), expected, signature) &&
                    PeerWire.canonical(expected.put("signature", signature)).equals(PeerWire.canonical(op)));
            boolean bind = "bind".equals(action);
            if (bind) authors.put(PeerWire.hash(op), op);
            // A superseded branch may be forwarded, but can never issue new grants.
            if (active[author.getInt("seat")] != author || (removed & (1 << slot)) != 0) continue;
            if ("release".equals(action)) {
                JSONObject target = active[slot];
                if (target == null || target == author || !op.getString("target").equals(PeerWire.hash(target))) continue;
                String device = target.getString("device");
                past.put(device, target);
                retired.add(device);
                active[slot] = null;
            } else if ("remove".equals(action)) {
                if (active[slot] == null) removed |= 1 << slot;
            } else if (active[slot] == null && !retired.contains(op.getString("device")) && !duplicate(op)) {
                active[slot] = op;
            }
        }
    }

    private boolean duplicate(JSONObject grant) throws Exception {
        for (JSONObject other : active) {
            if (other == null) continue;
            if (other.getString("device").equals(grant.getString("device")) ||
                    other.getString("key").equals(grant.getString("key")) ||
                    (team.openSeats && other.getString("name").equalsIgnoreCase(grant.getString("name")))) return true;
        }
        return false;
    }

    private JSONObject body(String action, int slot, String by, int seq, JSONObject data) throws Exception {
        JSONObject result = new JSONObject().put("team", team.fingerprint).put("seat", slot);
        if ("bind".equals(action)) {
            result = team.memberBody(data.getString("device"), data.getString("key"),
                    team.member(slot), slot, data.optString("name"));
        } else if ("release".equals(action)) {
            result.put("target", data.getString("target"));
        } else check("remove".equals(action));
        return result.put("domain", DOMAIN).put("action", action).put("by", by).put("seq", seq);
    }

    TeamRoster change(Team.Identity identity, String action, int slot, JSONObject data) throws Exception {
        JSONObject author = null;
        for (JSONObject grant : active) {
            if (grant != null && identity.deviceId.equals(grant.getString("device")) &&
                    identity.key.equals(grant.getString("key"))) author = grant;
        }
        check(author != null && changes.size() < 256 && clock < 256);
        if ("release".equals(action)) {
            check(active[slot] != null && active[slot] != author);
            data = new JSONObject().put("target", PeerWire.hash(active[slot]));
        }
        JSONObject op = body(action, slot, PeerWire.hash(author), clock + 1, data);
        op.put("signature", identity.sign(op));
        JSONObject next = json();
        next.getJSONArray("changes").put(op);
        TeamRoster state = load(team, next, new JSONArray(), null);
        if ("bind".equals(action)) check(state.active[slot] == op);
        else if ("release".equals(action)) check(state.active[slot] == null);
        else check((state.removed & (1 << slot)) != 0);
        return state;
    }

    JSONObject grant(int slot) { return active[slot]; }

    JSONObject json() throws Exception {
        check(changes.size() <= 256);
        JSONArray hashes = new JSONArray();
        for (JSONObject g : active) hashes.put(g == null ? "" : PeerWire.hash(g));
        return new JSONObject().put("domain", DOMAIN).put("team", team.fingerprint)
                .put("base", base).put("roots", new JSONArray(roots.values()))
                .put("changes", new JSONArray(changes.values())).put("removed", removed).put("grants", hashes);
    }

    static void verifyPeer(Team team, JSONObject grant, String device, String key, String member,
                           JSONObject snapshot) throws Exception {
        if (!grant.has("by")) {
            team.verifyGrant(grant, device, key, member);
            return;
        }
        check(managed(snapshot) && device.equals(grant.getString("device")) && key.equals(grant.getString("key"))
                && member.equals(grant.getString("member")));
        TeamRoster state = load(team, null, new JSONArray(), snapshot);
        check(TeamAllocation.permits(state.json(), grant));
    }

    private static void check(boolean ok) {
        if (!ok) throw new IllegalArgumentException("小队席位变更无效，请同步后重试");
    }
}
