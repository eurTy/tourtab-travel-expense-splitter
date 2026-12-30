package com.rideledger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.UUID;

/** Signed membership replay using isolated, in-memory installations. */
final class GrowthRosterChecks {
    private GrowthRosterChecks() { }

    static void run() throws Exception {
        Team.Identity a = installation(), b = installation(), c = installation(), d = installation();
        Team.Identity replacement = installation(), e = installation(), f = installation();
        Team team = Team.open(id(), a.deviceId, a.key, "甲", 2);
        TeamRoster pair = initial(team, a, b);
        // Force the first addition to move when the independent branch is merged.
        boolean firstIsC = team.growthMember(c.deviceId).compareTo(team.growthMember(d.deviceId)) > 0;
        Team.Identity first = firstIsC ? c : d, second = firstIsC ? d : c;
        String member = team.growthMember(first.deviceId);
        TeamRoster left = pair.grow(b, data(first, "丙"), 1000);
        TeamRoster right = pair.grow(a, data(second, "丁"), 1100);
        TeamRoster both = merge(left, right);
        Team all = both.currentTeam();
        require(all.size() == 4 && all.index(member) == 3 && "m2".equals(all.member(1)), "member order");
        require(all.fingerprint.equals(team.fingerprint) && PeerWire.hash(all.json()).equals(PeerWire.hash(team.json())),
                "original team identity changed");
        require(all.joinedAt.get(member) == 1000 && all.names.get(3).equals("丙"), "join details");
        require(same(both, merge(right, left)) && same(both, merge(both, left)), "nonconvergent union");
        require(TeamAllocation.permits(both.json(), left.grant(2)) &&
                TeamAllocation.permits(both.json(), right.grant(2)), "old position lost a valid grant");
        TeamRoster.verifyPeer(team, left.grant(2), first.deviceId, first.key, member, both.json());

        TeamRoster released = left.change(a, "release", 2, null);
        reject(() -> released.change(b, "remove", 2, null), "deleting a reserved newcomer");
        reject(() -> released.grow(a, data(replacement, "丙"), 1200), "taking a reserved name");
        reject(() -> released.change(a, "bind", 2, data(replacement, "不同名字")), "renaming on replacement");
        reject(() -> released.change(b, "bind", 2, data(first, "丙")), "retired device");
        TeamRoster newPhone = released.change(b, "bind", 2, data(replacement, "丙"));
        TeamRoster moved = merge(newPhone, right);
        require(moved.grant(3).getString("device").equals(replacement.deviceId) &&
                moved.currentTeam().joinedAt.get(member) == 1000, "replacement lost the original member");
        require(!TeamAllocation.permits(moved.json(), left.grant(2)) &&
                TeamAllocation.permits(moved.json(), newPhone.grant(2)), "stale grant after replacement");

        // A replacement may also sign a new admission before hearing about the other branch.
        TeamRoster nested = newPhone.grow(replacement, data(e, "戊"), 1300);
        TeamRoster five = merge(nested, right);
        require(five.currentTeam().size() == 5 && same(five, merge(right, nested)), "nested admission");
        reject(() -> five.grow(b, data(f, "己"), 1400), "local sixth member");
        TeamRoster concurrent = moved.grow(a, data(f, "己"), 1400);
        reject(() -> merge(five, concurrent), "concurrent sixth member");
        reject(() -> merge(concurrent, five), "reverse concurrent sixth member");
        reject(() -> merge(left, pair.grow(a, data(second, "丙"), 1100)), "duplicate name");
        reject(() -> pair.grow(e, data(f, "己"), 1500), "unbound signer");
        JSONObject tampered = new JSONObject(left.json().toString());
        tampered.getJSONArray("changes").getJSONObject(0).put("joinedAt", 2000);
        reject(() -> TeamRoster.load(team, tampered, new JSONArray(), null), "tampered join time");

        Team originalFive = Team.open(id(), a.deviceId, a.key, "甲", 5);
        TeamRoster three = initial(originalFive, a, b).change(a, "bind", 2, data(c, "丙"));
        TeamRoster removeFourth = three.change(a, "remove", 3, null);
        TeamRoster removeFifth = three.change(b, "remove", 4, null);
        TeamRoster addD = removeFourth.grow(a, data(d, "丁"), 1600);
        TeamRoster addE = removeFifth.grow(b, data(e, "戊"), 1700);
        TeamRoster restored = merge(addD, addE);
        require(restored.removed == 24 && restored.currentTeam().size() == 7 &&
                restored.currentTeam().index("m3") == 2 && restored.currentTeam().index(
                originalFive.growthMember(d.deviceId)) >= 5, "reused original vacancy");
        require(same(restored, merge(addE, addD)), "independent removals and additions");
        reject(() -> merge(addD, removeFourth.grow(b, data(f, "己"), 1800)), "shared vacancy counted twice");
    }

    private static TeamRoster initial(Team team, Team.Identity a, Team.Identity b) throws Exception {
        JSONArray grants = new JSONArray().put(team.grant(a, a.deviceId, a.key, "m1", 0, "甲"))
                .put(team.grant(a, b.deviceId, b.key, "m2", 1, "乙"));
        return TeamRoster.load(team, null, grants, null);
    }

    private static JSONObject data(Team.Identity identity, String name) throws Exception {
        return new JSONObject().put("device", identity.deviceId).put("key", identity.key).put("name", name);
    }

    private static TeamRoster merge(TeamRoster local, TeamRoster peer) throws Exception {
        return TeamRoster.load(local.currentTeam(), new JSONObject(local.json().toString()),
                new JSONArray(), new JSONObject(peer.json().toString()));
    }

    private static boolean same(TeamRoster a, TeamRoster b) throws Exception {
        return PeerWire.hash(a.json()).equals(PeerWire.hash(b.json()));
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private static Team.Identity installation() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keys = generator.generateKeyPair();
        Constructor<Team.Identity> constructor = Team.Identity.class.getDeclaredConstructor(
                String.class, PublicKey.class, PrivateKey.class);
        constructor.setAccessible(true);
        return constructor.newInstance(id(), keys.getPublic(), keys.getPrivate());
    }

    private interface Attempt { void run() throws Exception; }

    private static void reject(Attempt attempt, String reason) throws Exception {
        try { attempt.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Unexpected success for " + reason);
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
    }
}
