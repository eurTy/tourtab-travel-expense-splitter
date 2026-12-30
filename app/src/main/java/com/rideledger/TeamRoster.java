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
    enum Problem {
        LIMIT("合并名单将超过 5 人。本机账目已保留，请与队友核对名单。"),
        DUPLICATE("成员重名或重复登记。本机账目已保留，请与队友核对名单。"),
        SEAT("已删除的空位在另一台设备上有人登记。本机账目已保留，请核对名单。");

        final String message;
        Problem(String message) { this.message = message; }
    }

    static final class Conflict extends IllegalArgumentException {
        final Problem problem;
        Conflict(Problem problem) { super(problem.message); this.problem = problem; }
    }

    private Team team;
    private final Map<String, JSONObject> roots = new TreeMap<>();
    private final Map<String, JSONObject> changes = new TreeMap<>();
    private final Map<String, JSONObject> authors = new HashMap<>();
    private final Set<String> retired = new HashSet<>();
    private final Map<String, String> reservedNames = new HashMap<>();
    private JSONObject[] active;
    private JSONObject base;
    private int clock;
    int removed;
    final Map<String, JSONObject> past = new LinkedHashMap<>();

    private TeamRoster(Team team) {
        // Never inherit new seats from an invitation or a previous replay. Only the
        // operations in the merged log establish those members and their join times.
        this.team = team.original();
    }

    Team currentTeam() { return team; }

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
        state.replay(saved, incoming);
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
                String action = op.getString("action");
                changes.put(String.format(Locale.ROOT, "%03d", seq) +
                        ("bind".equals(action) || "grow".equals(action) ? "1" : "0") + PeerWire.hash(op), op);
                check(changes.size() <= 256);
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

    // Build the deterministic slot order before verifying the log. This view is
    // returned only if every grow operation is authorized and successfully replayed.
    private void prepareTeam() throws Exception {
        Map<String, Long> joins = new TreeMap<>();
        Map<String, String> names = new HashMap<>();
        for (JSONObject op : changes.values()) {
            if (!"grow".equals(op.getString("action"))) continue;
            String member = team.growthMember(op.getString("device"));
            check(member.equals(op.getString("member")));
            if (joins.put(member, op.getLong("joinedAt")) != null)
                throw new Conflict(Problem.DUPLICATE);
            if (joins.size() >= Team.MAX_DEVICES) throw new Conflict(Problem.LIMIT);
            names.put(member, Team.displayName(op.getString("name")));
        }
        team = team.expanded(joins, names);
        active = new JSONObject[team.size()];
    }

    private static boolean claims(JSONObject snapshot, int slot, String hash) {
        JSONArray grants = snapshot == null ? null : snapshot.optJSONArray("grants");
        return grants != null && hash.equals(grants.optString(slot));
    }

    private void replay(JSONObject saved, JSONObject incoming) throws Exception {
        prepareTeam();
        for (Map.Entry<String, JSONObject> item : roots.entrySet()) {
            JSONObject grant = item.getValue();
            int slot = grant.getInt("seat");
            authors.put(item.getKey(), grant);
            if (TeamAllocation.permits(base, grant) && active[slot] == null) active[slot] = grant;
        }
        check(active[0] != null);
        Set<String> admitted = new HashSet<>();
        int initial = team.original().size();
        for (JSONObject op : changes.values()) {
            // Signed seat is the position at issuance. Another offline admission may
            // have changed the sort order of the extra members, never their IDs.
            int signedSeat = op.getInt("seat");
            check(signedSeat >= 0 && signedSeat < active.length);
            boolean extra = signedSeat >= initial;
            int slot = extra ? team.index(op.getString("member")) : signedSeat;
            check(!extra || slot >= initial);
            String action = op.getString("action");
            String signer = op.getString("by");
            JSONObject author = authors.get(signer);
            check(author != null && op.getInt("seq") > author.optInt("seq"));
            JSONObject expected = body(team, action, slot, signedSeat, signer, op.getInt("seq"), op);
            String signature = op.getString("signature");
            check(Team.verify(author.getString("key"), expected, signature) &&
                    PeerWire.canonical(expected.put("signature", signature)).equals(PeerWire.canonical(op)));
            boolean grow = "grow".equals(action);
            if (grow || "bind".equals(action)) authors.put(PeerWire.hash(op), op);
            int authorSlot = team.index(author.getString("member"));
            check(authorSlot >= 0);
            if (grow) {
                // Losing a concurrent registration would orphan the new member's
                // ledger entries. Reject this entire merge instead of picking a winner.
                check(extra && active[authorSlot] == author && active[slot] == null &&
                        !retired.contains(op.getString("device")) && !duplicate(op));
                admitted.add(team.member(slot));
                if (initial + admitted.size() - Integer.bitCount(removed) > Team.MAX_DEVICES)
                    throw new Conflict(Problem.LIMIT);
                active[slot] = op;
                continue;
            }
            if (extra) check(admitted.contains(team.member(slot)));
            // A superseded branch may be forwarded, but can never issue new grants.
            if (active[authorSlot] != author) continue;
            if ((removed & (1 << slot)) != 0) {
                // An offline peer may have filled a vacancy that another device
                // removed before growing the team. Protect a current holder, without
                // reopening conflicts already settled by both prior rosters.
                if (!team.joinedAt.isEmpty() && "bind".equals(action)) {
                    String hash = PeerWire.hash(op);
                    if (claims(saved, slot, hash) || claims(incoming, slot, hash)) throw new Conflict(Problem.SEAT);
                }
                continue;
            }
            if ("release".equals(action)) {
                JSONObject target = active[slot];
                if (target == null || target == author || !op.getString("target").equals(PeerWire.hash(target))) continue;
                String device = target.getString("device");
                past.put(device, target);
                retired.add(device);
                if (team.openSeats) reservedNames.put(team.member(slot), target.getString("name"));
                active[slot] = null;
            } else if ("remove".equals(action)) {
                if (active[slot] == null) {
                    reservedNames.remove(team.member(slot));
                    removed |= 1 << slot;
                }
            } else if (active[slot] == null && !retired.contains(op.getString("device")) && !duplicate(op)) {
                reservedNames.remove(team.member(slot));
                active[slot] = op;
            }
        }
    }

    private boolean duplicate(JSONObject grant) throws Exception {
        boolean added = team.joinedAt.containsKey(grant.getString("member"));
        for (JSONObject other : active) {
            if (other == null) continue;
            if (other.getString("device").equals(grant.getString("device")) ||
                    other.getString("key").equals(grant.getString("key")) ||
                    (team.openSeats && other.getString("name").equalsIgnoreCase(grant.getString("name")))) {
                if (added || team.joinedAt.containsKey(other.getString("member")))
                    throw new Conflict(Problem.DUPLICATE);
                return true;
            }
        }
        for (Map.Entry<String, String> old : reservedNames.entrySet()) {
            if ((added || team.joinedAt.containsKey(old.getKey())) && !old.getKey().equals(grant.getString("member"))
                    && matches(old.getValue(), grant.getString("name")))
                throw new Conflict(Problem.DUPLICATE);
        }
        return false;
    }

    private static JSONObject body(Team team, String action, int slot, int signedSeat, String by, int seq,
                                   JSONObject data) throws Exception {
        boolean extra = slot >= team.original().size();
        JSONObject result = new JSONObject().put("team", team.fingerprint).put("seat", signedSeat);
        if ("bind".equals(action) || "grow".equals(action)) {
            result = team.memberBody(data.getString("device"), data.getString("key"),
                    team.member(slot), slot, data.optString("name")).put("seat", signedSeat);
            if ("grow".equals(action)) {
                check(extra);
                result.put("joinedAt", data.getLong("joinedAt"));
            } else if (extra) check(team.names.get(slot).equals(result.getString("name")));
        } else if ("release".equals(action)) {
            result.put("target", data.getString("target"));
            if (extra) result.put("member", team.member(slot));
        } else check(!extra && "remove".equals(action));
        return result.put("domain", DOMAIN).put("action", action).put("by", by).put("seq", seq);
    }

    TeamRoster grow(Team.Identity identity, JSONObject data, long at) throws Exception {
        check(team.openSeats && at > 0);
        if (team.size() - Integer.bitCount(removed) >= Team.MAX_DEVICES ||
                team.joinedAt.size() >= Team.MAX_DEVICES - 1) throw new Conflict(Problem.LIMIT);
        String member = team.growthMember(data.getString("device"));
        Map<String, Long> joins = new TreeMap<>(team.joinedAt);
        check(joins.put(member, at) == null);
        Team next = team.expanded(joins);
        return issue(identity, next, "grow", next.index(member), new JSONObject(data.toString()).put("joinedAt", at));
    }

    TeamRoster change(Team.Identity identity, String action, int slot, JSONObject data) throws Exception {
        check(slot >= 0 && slot < active.length && !"grow".equals(action));
        return issue(identity, team, action, slot, data);
    }

    private TeamRoster issue(Team.Identity identity, Team view, String action, int slot, JSONObject data) throws Exception {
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
        JSONObject op = body(view, action, slot, slot, PeerWire.hash(author), clock + 1, data);
        op.put("signature", identity.sign(op));
        JSONObject next = json();
        next.getJSONArray("changes").put(op);
        TeamRoster state = load(team, next, new JSONArray(), null);
        if ("grow".equals(action) || "bind".equals(action)) check(state.active[slot] == op);
        else if ("release".equals(action)) check(state.active[slot] == null);
        else check((state.removed & (1 << slot)) != 0);
        return state;
    }

    JSONObject grant(int slot) { return active[slot]; }

    JSONObject json() throws Exception {
        check(changes.size() <= 256);
        JSONArray hashes = new JSONArray();
        for (JSONObject g : active) hashes.put(g == null ? "" : PeerWire.hash(g));
        JSONObject snapshot = new JSONObject().put("domain", DOMAIN).put("team", team.fingerprint)
                .put("base", base).put("roots", new JSONArray(roots.values()))
                .put("changes", new JSONArray(changes.values())).put("removed", removed).put("grants", hashes);
        if (!team.joinedAt.isEmpty()) snapshot.put("joinedAt", new JSONObject(team.joinedAt));
        return snapshot;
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
