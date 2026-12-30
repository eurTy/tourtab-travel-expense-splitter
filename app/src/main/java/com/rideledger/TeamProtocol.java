package com.rideledger;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.UUID;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Mutual device authentication and first enrollment, followed by the normal durable delta exchange. */
final class TeamProtocol {
    static final class Admission extends Exception {
        enum Reason {
            NAME_IN_USE("这个名字已登记在另一台设备"),
            TEAM_FULL("小队设备名额已满"),
            GROWTH_EXPIRED("新增邀请已失效，请重新扫码"),
            UPDATE_REQUIRED("新增成员需要新版应用，请全员更新后再同步。"),
            ROSTER_LIMIT(TeamRoster.Problem.LIMIT.message),
            ROSTER_DUPLICATE(TeamRoster.Problem.DUPLICATE.message),
            ROSTER_SEAT(TeamRoster.Problem.SEAT.message),
            RELEASED("本机席位已释放，请使用新设备加入"),
            ORIGINAL_NAME_REQUIRED("已释放的席位仅限原名接管，请核对原登记名称"),
            OTHER("");

            final String message;

            Reason(String message) { this.message = message; }
        }

        final Reason reason;
        private String verifiedPeer;

        Admission(String message) { this(Reason.OTHER, message); }

        Admission(Reason reason) { this(reason, reason.message); }

        private Admission(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        // Only the locally authenticated installation and a known reason code
        // may affect the existing team's sync diagnostics.
        private Admission from(Remote peer) {
            if (peer.grant != null && (reason == Reason.ROSTER_LIMIT || reason == Reason.ROSTER_DUPLICATE ||
                    reason == Reason.ROSTER_SEAT || reason == Reason.UPDATE_REQUIRED)) verifiedPeer = peer.device;
            return this;
        }

        String verifiedPeer() { return verifiedPeer; }

        static Admission reported(String code, String message) {
            for (Reason reason : Reason.values()) {
                if (reason.name().equals(code) || (code.isEmpty() && !reason.message.isEmpty() && reason.message.equals(message)))
                    return new Admission(reason, message);
            }
            return new Admission(message);
        }
    }

    private static final String DOMAIN = "ride-ledger-team-session-1";
    private static final int MAX_HANDSHAKE = 512 * 1024;
    private final LedgerStore store;
    private final LedgerStore.Trip trip;
    private final Team.Identity local;
    private final PeerProtocol.Listener listener;
    private final Runnable enrolled;
    private final int listenerPort;
    private final boolean receiptPhotos;

    TeamProtocol(LedgerStore store, LedgerStore.Trip trip, Team.Identity local, PeerProtocol.Listener listener,
                 Runnable enrolled) {
        this(store, trip, local, listener, enrolled, 0);
    }

    TeamProtocol(LedgerStore store, LedgerStore.Trip trip, Team.Identity local, PeerProtocol.Listener listener,
                 Runnable enrolled, int listenerPort) {
        this(store, trip, local, listener, enrolled, listenerPort, false);
    }

    TeamProtocol(LedgerStore store, LedgerStore.Trip trip, Team.Identity local, PeerProtocol.Listener listener,
                 Runnable enrolled, int listenerPort, boolean receiptPhotos) {
        this.store = store;
        this.trip = trip;
        this.local = local;
        this.listener = listener;
        this.enrolled = enrolled;
        this.listenerPort = listenerPort;
        this.receiptPhotos = receiptPhotos;
    }

    // The discovery hint is scoped to one trip. It is used for routing, never as proof of identity.
    static String routeId(Team team, String device) {
        return fromHint(routeHint(team, device));
    }

    static String routeHint(Team team, String device) {
        return UUID.nameUUIDFromBytes((team.fingerprint + ":" + device).getBytes(StandardCharsets.UTF_8))
                .toString().substring(0, 13).replace("-", "");
    }

    static String fromHint(String hint) {
        return UUID.nameUUIDFromBytes(hint.getBytes(StandardCharsets.US_ASCII)).toString();
    }

    /** The gateway may be any registered peer. Its route is learned before choosing a ledger link. */
    static String probe(PeerWire wire, LedgerStore.Trip trip) throws Exception {
        String nonce = UUID.randomUUID().toString();
        write(wire, trip, new JSONObject().put("kind", "discover").put("nonce", nonce));
        JSONObject reply = read(wire, trip, "discovered");
        String route = reply.getString("route");
        if (!nonce.equals(reply.getString("nonce")) || !PeerIdentity.valid(route))
            throw new IllegalArgumentException("网关发现应答无效");
        return route;
    }

    PeerProtocol.Result exchange(PeerWire wire, String expectedRoute) throws Exception {
        KeyPair keys = ephemeral();
        JSONObject offer = hello("offer", keys);
        write(wire, trip, offer);
        JSONObject reply = read(wire, trip, "challenge");
        JSONObject challenge = reply.getJSONObject("hello");
        Remote remote = inspect(challenge, "responder", expectedRoute);
        if (remote.grant == null) throw new Admission("等待同伴完成首次登记");
        JSONObject proof = transcript(offer, challenge);
        if (!Team.verify(remote.key, signedAs(proof, "responder"), reply.getString("proof")))
            throw new IllegalArgumentException("同伴设备认证失败");
        requireGrowthSupport(remote);
        if (offer.has("growth") && !remote.device.equals(store.inviterDevice(trip)))
            throw new Admission("等待同伴完成首次登记");
        write(wire, trip, new JSONObject().put("kind", "proof").put("proof", local.sign(signedAs(proof, "initiator"))));
        LedgerStore.Trip session = trip.withKey(key(keys, remote, proof));
        JSONObject decision = read(wire, session, "admission");
        applyAllocation(decision, remote);
        if (decision.has("reason"))
            throw Admission.reported(decision.optString("reasonCode"), decision.getString("reason")).from(remote);
        requireDateSupport(store, trip.id, remote.expenseTime);
        if (!store.teamReady(trip)) {
            JSONObject grant = decision.getJSONObject("grant");
            store.acceptSeat(trip, grant, local.deviceId, local.key, grant.getString("member"));
            enrolled.run();
        }
        store.acceptSeat(trip, remote.grant, remote.device, remote.key, remote.member);
        if (store.acceptRoster(trip, decision.optJSONArray("roster"))) enrolled.run();
        guardSession(wire, remote);
        PeerProtocol.Result result = remote.journalCursor
                ? new JournalSync(store, trip, session.secret, remote.device, wire, listener).exchange(true, remote.expenseTime)
                : new PeerProtocol(store, local.deviceId, listener, trip, remote.device, session.secret).exchange(wire, true);
        result.callbackPort = remote.callbackPort;
        exchangeReceipts(wire, session, remote, result, true);
        return result;
    }

    PeerProtocol.Result accept(PeerWire wire) throws Exception {
        JSONObject offer = read(wire, trip);
        if ("discover".equals(offer.optString("kind"))) {
            String nonce = offer.optString("nonce");
            if (!PeerIdentity.valid(nonce) || !store.teamReady(trip))
                throw new IllegalArgumentException("网关发现请求无效");
            write(wire, trip, new JSONObject().put("kind", "discovered").put("nonce", nonce)
                    .put("route", routeId(trip.team, local.deviceId)));
            return null; // A discovery request carries no ledger traffic.
        }
        Remote remote = inspect(offer, "offer", "");
        // A peer may dial us while this installation is still joining.
        // Close this inbound session without aborting the outbound enrollment.
        if (!store.teamReady(trip)) return null;
        KeyPair keys = ephemeral();
        JSONObject challenge = hello("responder", keys);
        JSONObject transcript = transcript(offer, challenge);
        write(wire, trip, new JSONObject().put("kind", "challenge").put("hello", challenge)
                .put("proof", local.sign(signedAs(transcript, "responder"))));
        JSONObject proof = read(wire, trip, "proof");
        if (!Team.verify(remote.key, signedAs(transcript, "initiator"), proof.getString("proof")))
            throw new IllegalArgumentException("同伴设备认证失败");
        LedgerStore.Trip session = trip.withKey(key(keys, remote, transcript));
        JSONObject decision = new JSONObject().put("kind", "admission");
        JSONObject grant = remote.grant;
        try {
            if (store.wasReleased(trip, remote.device)) throw new Admission(Admission.Reason.RELEASED);
            requireGrowthSupport(remote);
            applyAllocation(offer, remote);
            requireDateSupport(store, trip.id, remote.expenseTime);
            if (grant == null) {
                if (offer.has("growth") && !remote.growthCapable)
                    throw new Admission(Admission.Reason.UPDATE_REQUIRED);
                grant = store.enroll(trip, local, remote.device, remote.key, remote.member, remote.name,
                        offer.optString("growth"));
                decision.put("grant", grant);
                if (store.allocation(trip) != null) enrolled.run();
            }
            store.acceptSeat(trip, grant, remote.device, remote.key, grant.getString("member"));
            if (store.acceptRoster(trip, offer.optJSONArray("roster"))) enrolled.run();
        } catch (Admission denied) {
            // Propagate releases even on a rejected session.
            if (denied.reason == Admission.Reason.RELEASED) decision.put("allocation", store.allocation(trip));
            write(wire, session, decision.put("reason", denied.getMessage()).put("reasonCode", denied.reason.name()));
            throw denied;
        }
        attachRoster(decision);
        guardSession(wire, remote);
        write(wire, session, decision);
        PeerProtocol.Result result = remote.journalCursor
                ? new JournalSync(store, trip, session.secret, remote.device, wire, listener).exchange(false, remote.expenseTime)
                : new PeerProtocol(store, local.deviceId, listener, trip, remote.device, session.secret).accept(wire);
        result.callbackPort = remote.callbackPort;
        exchangeReceipts(wire, session, remote, result, false);
        return result;
    }

    static void requireDateSupport(LedgerStore store, String tripId, boolean supported) throws Admission {
        if (!supported && store.hasConsumptionTime(tripId)) throw new Admission("预付账目需双方更新应用");
    }

    private void requireGrowthSupport(Remote peer) throws Admission {
        if (peer.growthCapable) return;
        LedgerStore.Trip current = store.getTrip(trip.id);
        if (current != null && (current.growthRequested() || !current.team.joinedAt.isEmpty()))
            throw new Admission(Admission.Reason.UPDATE_REQUIRED).from(peer);
    }

    private void applyAllocation(JSONObject message, Remote peer) throws Exception {
        boolean changed;
        try {
            changed = store.acceptAllocation(trip, message.optJSONObject("allocation"));
        } catch (TeamRoster.Conflict conflict) {
            switch (conflict.problem) {
                case LIMIT: throw new Admission(Admission.Reason.ROSTER_LIMIT).from(peer);
                case DUPLICATE: throw new Admission(Admission.Reason.ROSTER_DUPLICATE).from(peer);
                case SEAT: throw new Admission(Admission.Reason.ROSTER_SEAT).from(peer);
                default: throw new AssertionError(conflict.problem);
            }
        }
        boolean released = store.seatReleased(trip);
        if (changed && (released || store.teamReady(trip))) enrolled.run();
        if (released) throw new Admission(Admission.Reason.RELEASED);
    }

    private void attachRoster(JSONObject message) throws Exception {
        synchronized (store) {
            JSONObject allocation = store.allocation(trip);
            message.put("roster", store.teamSeats(trip.id));
            if (allocation != null) message.put("allocation", allocation);
        }
    }

    private void guardSession(PeerWire wire, Remote remote) throws Exception {
        store.requireTeamSession(trip, remote.device);
        wire.guard(() -> store.requireTeamSession(trip, remote.device));
    }

    private void exchangeReceipts(PeerWire wire, LedgerStore.Trip key, Remote remote,
                                  PeerProtocol.Result result, boolean initiator) {
        if (!result.complete || !result.authenticated || remote.receipts == 0) return;
        try {
            new ReceiptSync(store.receipts, key, wire, remote.device, receiptPhotos && remote.receipts == 2, listener)
                    .exchange(initiator);
        } catch (Exception incomplete) {
            // The ledger has already committed and confirmed. Only the attachments need a retry.
            result.receiptError = incomplete;
        }
    }

    private JSONObject hello(String kind, KeyPair keys) throws Exception {
        if (store.seatReleased(trip)) throw new Admission(Admission.Reason.RELEASED);
        JSONObject grant = store.seat(trip.id, local.deviceId);
        String member = grant == null ? trip.localPerson : grant.getString("member");
        JSONObject hello = new JSONObject().put("kind", kind).put("team", trip.team.fingerprint)
                .put("nonce", UUID.randomUUID().toString()).put("device", local.deviceId)
                .put("key", local.key).put("member", member)
                .put("ephemeral", Team.encode(keys.getPublic().getEncoded()))
                .put("grant", grant).put("journalCursor", 1).put("expenseTime", 1).put("receipts", receiptPhotos ? 2 : 1);
        hello.put("dynamicSeats", 1);
        if (listenerPort > 0) hello.put("callbackPort", listenerPort);
        if (grant == null && trip.growthRequested() && "offer".equals(kind))
            hello.put("growth", trip.growthTicket);
        if (trip.team.openSeats && grant == null) hello.put("name", trip.joinName);
        if (grant != null && ("offer".equals(kind) || grant.has("by"))) attachRoster(hello);
        return hello;
    }

    private Remote inspect(JSONObject message, String kind, String expectedRoute) throws Exception {
        Remote peer = new Remote(message);
        boolean pending = trip.team.openSeats && peer.grant == null && peer.member.isEmpty() && "offer".equals(kind);
        if (!kind.equals(message.getString("kind")) || !trip.team.fingerprint.equals(message.getString("team")) ||
                !PeerIdentity.valid(message.getString("nonce")) || !PeerIdentity.valid(peer.device) ||
                local.deviceId.equals(peer.device) ||
                (!pending && trip.indexOf(peer.member) < 0 && (peer.grant == null || !peer.grant.has("by"))) ||
                (!expectedRoute.isEmpty() && !routeId(trip.team, peer.device).equals(expectedRoute)))
            throw new IllegalArgumentException("小队设备资料无效");
        Team.publicKey(peer.key);
        Team.publicKey(peer.ephemeral);
        if (pending) Team.displayName(peer.name);
        if (peer.grant != null) {
            JSONObject known = store.seat(trip.id, peer.device);
            if (known == null || !peer.key.equals(known.optString("key")) ||
                    !peer.member.equals(known.optString("member")) ||
                    !PeerWire.hash(known).equals(PeerWire.hash(peer.grant)))
                TeamRoster.verifyPeer(trip.team, peer.grant, peer.device, peer.key, peer.member,
                        message.optJSONObject("allocation"));
        }
        return peer;
    }

    private static final class Remote {
        final String device, key, member, ephemeral, name;
        final JSONObject grant;
        final int callbackPort, receipts;
        final boolean journalCursor, expenseTime, growthCapable;
        Remote(JSONObject message) throws Exception {
            device = message.getString("device");
            key = message.getString("key");
            member = message.getString("member");
            name = message.optString("name");
            ephemeral = message.getString("ephemeral");
            grant = message.optJSONObject("grant");
            callbackPort = message.optInt("callbackPort");
            journalCursor = message.optInt("journalCursor") == 1;
            expenseTime = message.optInt("expenseTime") == 1;
            growthCapable = message.optInt("dynamicSeats") == 1;
            int receiptCapability = message.optInt("receipts");
            receipts = receiptCapability == 1 || receiptCapability == 2 ? receiptCapability : 0;
        }
    }

    private static JSONObject transcript(JSONObject offer, JSONObject challenge) throws Exception {
        return new JSONObject().put("domain", DOMAIN).put("offer", PeerWire.hash(offer))
                .put("challenge", PeerWire.hash(challenge));
    }

    private static JSONObject signedAs(JSONObject transcript, String role) throws Exception {
        return new JSONObject(transcript.toString()).put("role", role);
    }

    private static KeyPair ephemeral() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private String key(KeyPair keys, Remote peer, JSONObject transcript) throws Exception {
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(keys.getPrivate());
        agreement.doPhase(Team.publicKey(peer.ephemeral), true);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Team.decode(trip.secret), "HmacSHA256"));
        byte[] extracted = mac.doFinal(agreement.generateSecret());
        mac.init(new SecretKeySpec(extracted, "HmacSHA256"));
        mac.update(PeerWire.canonical(transcript).getBytes(StandardCharsets.UTF_8));
        return Team.encode(mac.doFinal(new byte[]{1}));
    }

    private static void write(PeerWire wire, LedgerStore.Trip key, JSONObject payload) throws Exception {
        wire.write(SyncCodec.sealPeer(key, payload.put("domain", DOMAIN)));
    }

    private static JSONObject read(PeerWire wire, LedgerStore.Trip key, String kind) throws Exception {
        JSONObject payload = read(wire, key);
        if (!kind.equals(payload.getString("kind"))) throw new IllegalArgumentException("小队协议顺序无效");
        return payload;
    }

    private static JSONObject read(PeerWire wire, LedgerStore.Trip key) throws Exception {
        JSONObject payload = SyncCodec.openPeer(key, wire.read(MAX_HANDSHAKE));
        if (!DOMAIN.equals(payload.getString("domain")))
            throw new IllegalArgumentException("小队协议顺序无效");
        return payload;
    }
}
