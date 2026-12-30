package com.rideledger;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class LedgerStore extends SQLiteOpenHelper {
    // Leaves room for a full 10,000-entry travel to accumulate safely in minor units.
    static final long MAX_TEAM_AMOUNT = Long.MAX_VALUE / 10000;
    static final class Trip {
        final String id, name, personA, personB, secret, localPerson;
        final Team team;
        final String joinName;
        final Map<String, String> seatNames;
        final int removed;
        final String growthTicket;
        boolean growthRequested() { return !growthTicket.isEmpty(); }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson) {
            this(id, name, personA, personB, secret, localPerson, null);
        }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson, Team team) {
            this(id, name, personA, personB, secret, localPerson, team, "", Collections.emptyMap());
        }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson,
             Team team, String joinName, Map<String, String> seatNames) {
            this(id, name, personA, personB, secret, localPerson, team, joinName, seatNames, 0);
        }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson,
             Team team, String joinName, Map<String, String> seatNames, int removed) {
            this(id, name, personA, personB, secret, localPerson, team, joinName, seatNames, removed, "");
        }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson,
             Team team, String joinName, Map<String, String> seatNames, int removed, String growthTicket) {
            this.growthTicket = growthTicket;
            this.removed = removed;
            this.id = id;
            this.name = name;
            this.personA = personA;
            this.personB = personB;
            this.secret = secret;
            this.localPerson = localPerson;
            this.team = team;
            this.joinName = joinName;
            this.seatNames = seatNames;
        }

        int people() { return team == null ? 2 : team.size() - Integer.bitCount(removed); }
        Trip withKey(String key) { return new Trip(id, name, personA, personB, key, localPerson, team, joinName, seatNames, removed, growthTicket); }
        Trip withRemoved(int mask) { return withRoster(team, mask); }
        Trip withRoster(Team members, int mask) {
            return new Trip(id, name, personA, personB, secret, localPerson, members, joinName, seatNames, mask, growthTicket);
        }
        int slot(int visible) {
            if (visible < 0 || visible >= people()) throw new IllegalArgumentException("席位已变更");
            for (int i = 0; i <= visible; i++) if ((removed & (1 << i)) != 0) visible++;
            return visible;
        }
        String member(int index) { return team == null ? (index == 0 ? "a" : "b") : team.member(slot(index)); }
        int indexOf(String person) {
            if (team == null) return "a".equals(person) ? 0 : "b".equals(person) ? 1 : -1;
            int i = team.index(person);
            return i < 0 || (removed & (1 << i)) != 0 ? -1 : i - Integer.bitCount(removed & ((1 << i) - 1));
        }
        JSONObject shares(long amount, String payer, boolean personal) throws JSONException {
            if (removed == 0 || personal) return team.shares(amount, payer, personal);
            List<String> order = new ArrayList<>();
            for (int i = 0; i < people(); i++) order.add(member(i));
            return LedgerTotals.evenShares(amount, order);
        }
        String nameOf(String person) {
            int index = indexOf(person);
            if (index < 0) return "".equals(person) && !joinName.isEmpty() ? joinName : "未知成员";
            return team == null ? (index == 0 ? personA : personB) : seatNames.getOrDefault(person, team.names.get(slot(index)));
        }
    }

    static final class Event {
        final String id, tripId, kind;
        final long at, localRow;
        final JSONObject data;
        final List<JSONObject> financialOptions;
        final List<String> noteOptions;

        Event(String id, String tripId, String kind, long at, JSONObject data) {
            this(id, tripId, kind, at, data, 0);
        }

        Event(String id, String tripId, String kind, long at, JSONObject data, long localRow) {
            this(id, tripId, kind, at, data, localRow, Collections.emptyList(), Collections.emptyList());
        }

        Event(String id, String tripId, String kind, long at, JSONObject data, long localRow,
              List<JSONObject> financialOptions, List<String> noteOptions) {
            this.id = id;
            this.tripId = tripId;
            this.kind = kind;
            this.at = at;
            this.data = data;
            this.localRow = localRow;
            this.financialOptions = financialOptions;
            this.noteOptions = noteOptions;
        }

        boolean conflicted() { return !financialOptions.isEmpty() || !noteOptions.isEmpty(); }

        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("tripId", tripId).put("kind", kind)
                    .put("at", at).put("data", data);
        }

        static Event from(JSONObject json) throws JSONException {
            return new Event(json.getString("id"), json.getString("tripId"),
                    json.getString("kind"), json.getLong("at"), json.getJSONObject("data"));
        }
    }

    static final class Summary {
        TripRates rates = TripRates.EMPTY;
        boolean incomplete;
        final Map<String, Long> cashA = new HashMap<>();
        final Map<String, Long> cashB = new HashMap<>();
        final Map<String, Long> spent = new HashMap<>();
        // Positive means B owes A; negative means A owes B.
        final Map<String, Long> debtBToA = new HashMap<>();
        final Map<String, Map<String, Long>> teamCash = new HashMap<>();
        final Map<String, Map<String, Long>> teamNet = new HashMap<>();
        final Map<String, LedgerTotals.MemberPolicy> memberPolicies = new HashMap<>();
        final Map<String, JSONObject> effectiveShares = new HashMap<>();
        final List<Event> visible = new ArrayList<>();
    }

    private static final String TRIP_COLUMNS = "id,name,person_a,person_b,secret,local_person,team,join_name";
    private static LedgerStore applicationStore;
    private final Context context;
    final LedgerReceipts receipts = new LedgerReceipts(this);

    static synchronized LedgerStore application(Context context) {
        if (applicationStore == null) applicationStore = new LedgerStore(context.getApplicationContext());
        return applicationStore;
    }

    LedgerStore(Context context) {
        super(context, "ride_ledger.db", null, 10);
        this.context = context;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE trips (id TEXT PRIMARY KEY, name TEXT NOT NULL, person_a TEXT NOT NULL, " +
                "person_b TEXT NOT NULL, secret TEXT NOT NULL, local_person TEXT NOT NULL, created_at INTEGER NOT NULL, " +
                "team TEXT NOT NULL DEFAULT '', join_name TEXT NOT NULL DEFAULT '')");
        createEvents(db);
        createEventIndexes(db);
        createJournalMetadata(db);
        createSeats(db);
        TeamAllocation.createTables(db);
        LedgerReceipts.createTables(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE trips ADD COLUMN team TEXT NOT NULL DEFAULT ''");
            createSeats(db);
        }
        if (oldVersion < 4) {
            db.execSQL("DELETE FROM events WHERE trip_id IN (SELECT id FROM trips WHERE team = '')");
            db.execSQL("DELETE FROM trips WHERE team = ''");
        }
        if (oldVersion < 5) {
            boolean present = false;
            try (Cursor columns = db.rawQuery("PRAGMA table_info(trips)", null)) {
                while (columns.moveToNext()) present |= "join_name".equals(columns.getString(1));
            }
            if (!present) db.execSQL("ALTER TABLE trips ADD COLUMN join_name TEXT NOT NULL DEFAULT ''");
        }
        if (oldVersion < 6) {
            try (Cursor pragma = db.rawQuery("PRAGMA secure_delete=ON", null)) { pragma.moveToFirst(); }
            Map<String, String> wrapped = new HashMap<>();
            try (Cursor rows = db.rawQuery("SELECT id,secret FROM trips WHERE team<>''", null)) {
                while (rows.moveToNext()) {
                    String id = rows.getString(0);
                    wrapped.put(id, TripSecrets.wrap(id, rows.getString(1)));
                }
            }
            for (Map.Entry<String, String> entry : wrapped.entrySet()) {
                ContentValues values = new ContentValues();
                values.put("secret", entry.getValue());
                db.update("trips", values, "id=?", new String[]{entry.getKey()});
            }
        }
        if (oldVersion < 7) {
            boolean present = false;
            try (Cursor columns = db.rawQuery("PRAGMA table_info(events)", null)) {
                while (columns.moveToNext()) present |= "target_id".equals(columns.getString(1));
            }
            if (!present) db.execSQL("ALTER TABLE events ADD COLUMN target_id TEXT");
            try (Cursor rows = db.rawQuery("SELECT id,data FROM events WHERE kind IN ('edit','delete')", null)) {
                while (rows.moveToNext()) {
                    ContentValues values = new ContentValues();
                    try { values.put("target_id", new JSONObject(rows.getString(1)).getString("target")); }
                    catch (JSONException error) { throw new IllegalStateException("无法读取旧账目修订", error); }
                    db.update("events", values, "id=?", new String[]{rows.getString(0)});
                }
            }
            indexTargets(db);
        }
        if (oldVersion < 8) {
            boolean hasSequence = false;
            try (Cursor columns = db.rawQuery("PRAGMA table_info(events)", null)) {
                while (columns.moveToNext()) hasSequence |= "seq".equals(columns.getString(1));
            }
            if (!hasSequence) {
                db.execSQL("ALTER TABLE events RENAME TO events_before_journal");
                createEvents(db);
                db.execSQL("INSERT INTO events(seq,id,trip_id,kind,at,data,target_id) " +
                        "SELECT rowid,id,trip_id,kind,at,data,target_id FROM events_before_journal ORDER BY rowid");
                db.execSQL("DROP TABLE events_before_journal");
                createEventIndexes(db);
            }
            createJournalMetadata(db);
        }
        if (oldVersion < 9) LedgerReceipts.createTables(db);
        if (oldVersion < 10) TeamAllocation.createTables(db);
    }

    private void createEvents(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events (seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE NOT NULL, " +
                "trip_id TEXT NOT NULL, kind TEXT NOT NULL, at INTEGER NOT NULL, data TEXT NOT NULL, target_id TEXT, " +
                "source_epoch TEXT, source_seq INTEGER)");
    }

    private void createEventIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX events_trip ON events(trip_id, at, id)");
        db.execSQL("CREATE INDEX events_sequence ON events(trip_id, seq)");
        indexTargets(db);
    }

    private void createJournalMetadata(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS journal_epochs (trip_id TEXT PRIMARY KEY, epoch TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS journal_cursors (trip_id TEXT NOT NULL, peer TEXT NOT NULL, " +
                "epoch TEXT NOT NULL, seq INTEGER NOT NULL, event_id TEXT NOT NULL, digest TEXT NOT NULL, " +
                "PRIMARY KEY(trip_id, peer, epoch))");
    }

    private void indexTargets(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX IF NOT EXISTS events_target ON events(trip_id, target_id) WHERE target_id IS NOT NULL");
    }

    // Keep consumed seats even if this device removes the trip locally.
    private void createSeats(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE team_seats (trip_id TEXT NOT NULL, device_id TEXT NOT NULL, seat INTEGER NOT NULL, " +
                "grant_json TEXT NOT NULL, PRIMARY KEY(trip_id, device_id), UNIQUE(trip_id, seat))");
    }

    synchronized Trip createTeam(String rawName, List<String> members) throws Exception {
        return createTeam(rawName, members, 0);
    }

    synchronized Trip createOpenTeam(String rawName, String organizer, int capacity) throws Exception {
        return createTeam(rawName, Collections.singletonList(organizer), capacity);
    }

    private Trip createTeam(String rawName, List<String> members, int capacity) throws Exception {
        String name = rawName.trim();
        if (name.isEmpty() || name.length() > 80) throw new IllegalArgumentException("请填写旅行名称（最多 80 字）");
        Team.Identity identity = Team.Identity.load(context);
        String id = UUID.randomUUID().toString();
        Team team = capacity == 0 ? new Team(id, identity.deviceId, identity.key, members) :
                Team.open(id, identity.deviceId, identity.key, members.get(0), capacity);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        Trip trip = new Trip(id, name, "", "", Team.encode(key), team.member(0), team);
        JSONObject grant = team.grant(identity, identity.deviceId, identity.key, trip.localPerson, 0, team.names.get(0));
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            saveTrip(trip);
            saveSeat(db, trip, grant);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        rememberSelfName(team.names.get(0));
        return trip;
    }

    synchronized JSONObject seat(String tripId, String device) throws JSONException {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT grant_json FROM team_seats WHERE trip_id=? AND device_id=?",
                new String[]{tripId, device})) {
            return c.moveToFirst() ? new JSONObject(c.getString(0)) : null;
        }
    }

    synchronized boolean teamReady(Trip trip) {
        if (trip.team == null) return true;
        try {
            JSONObject grant = seat(trip.id, PeerIdentity.deviceId(context));
            return grant != null && trip.team.fingerprint.equals(grant.getString("team")) &&
                    (trip.localPerson.equals(grant.getString("member")) || (trip.team.openSeats &&
                            trip.localPerson.isEmpty() && TeamRoster.matches(trip.joinName, grant.getString("name"))));
        } catch (JSONException e) { return false; }
    }

    synchronized int teamSeatCount(String tripId) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM team_seats WHERE trip_id=?", new String[]{tripId})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    synchronized boolean seatReleased(Trip trip) {
        return wasReleased(trip, PeerIdentity.deviceId(context));
    }

    synchronized boolean wasReleased(Trip trip, String device) {
        return trip != null && trip.team != null && TeamAllocation.released(getReadableDatabase(), trip.id, device);
    }

    synchronized String reservedSeatName(Trip trip, int slot) {
        if (trip == null || trip.team == null || slot < 0 || slot >= trip.people()) return "";
        int physical = trip.slot(slot);
        String name = TeamAllocation.reservations(getReadableDatabase(), trip.id, trip.team.size())[physical];
        return name == null ? "" : trip.team.openSeats ? name : trip.team.names.get(physical);
    }

    synchronized JSONObject allocation(Trip trip) throws JSONException {
        return TeamAllocation.read(getReadableDatabase(), trip.id);
    }

    private void persistRoster(SQLiteDatabase db, Trip trip, TeamRoster state) throws Exception {
        JSONObject snapshot = state.json();
        JSONArray seats = teamSeats(trip.id);
        for (int i = 0; i < seats.length(); i++) {
            JSONObject old = seats.getJSONObject(i);
            if (!TeamAllocation.permits(snapshot, old)) TeamAllocation.retire(db, trip.id, old);
        }
        for (JSONObject prior : state.past.values()) {
            if (!TeamAllocation.released(db, trip.id, prior.getString("device")))
                TeamAllocation.retire(db, trip.id, prior);
        }
        // Pending local enrollment must still pass acceptSeat's name and role checks.
        String self = PeerIdentity.deviceId(context);
        TeamAllocation.reindex(db, trip.id, state);
        Trip expanded = trip.withRoster(state.currentTeam(), state.removed);
        for (int slot = 0; slot < expanded.team.size(); slot++) {
            JSONObject grant = state.grant(slot);
            if (grant == null) continue;
            String device = grant.getString("device");
            if (device.equals(self) || seat(trip.id, device) != null) continue;
            if (TeamAllocation.released(db, trip.id, device)) throw new IllegalStateException("席位已释放");
            saveSeat(db, expanded, grant);
        }
        TeamAllocation.write(db, trip.id, snapshot);
    }

    synchronized boolean acceptAllocation(Trip trip, JSONObject snapshot) throws Exception {
        if (snapshot == null) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            JSONObject saved = allocation(trip);
            if (TeamRoster.managed(snapshot) || TeamRoster.managed(saved)) {
                if (!TeamRoster.managed(snapshot)) return false;
                Trip current = getTrip(trip.id);
                if (current == null || current.team == null || !current.team.fingerprint.equals(trip.team.fingerprint))
                    throw new IllegalStateException("小队已从本机移除");
                if (saved != null && PeerWire.hash(saved).equals(PeerWire.hash(snapshot))) return false;
                TeamRoster state = TeamRoster.load(current.team, saved, teamSeats(trip.id), snapshot);
                if (saved != null && PeerWire.hash(saved).equals(PeerWire.hash(state.json()))) return false;
                if (state.removed != current.removed) validateRemoval(current.withRoster(state.currentTeam(), state.removed));
                persistRoster(db, current, state);
                db.setTransactionSuccessful();
                return true;
            }
            if (saved != null && snapshot.getLong("revision") <= saved.getLong("revision")) return false;
            TeamAllocation.verify(trip.team, snapshot);
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !current.team.fingerprint.equals(trip.team.fingerprint))
                throw new IllegalStateException("小队已从本机移除");
            JSONArray grants = teamSeats(trip.id);
            for (int i = 0; i < grants.length(); i++) {
                JSONObject grant = grants.getJSONObject(i);
                if (!TeamAllocation.permits(snapshot, grant)) TeamAllocation.retire(db, trip.id, grant);
            }
            TeamAllocation.write(db, trip.id, snapshot);
            db.setTransactionSuccessful();
            return true;
        } finally { db.endTransaction(); }
    }

    // Check the two active bindings again while a long-running exchange is in flight.
    synchronized void requireTeamSession(Trip trip, String peer) throws TeamProtocol.Admission {
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM team_seats s JOIN trips t ON t.id=s.trip_id " +
                        "WHERE s.trip_id=? AND s.device_id IN (?,?)",
                new String[]{trip.id, PeerIdentity.deviceId(context), peer})) {
            if (!rows.moveToFirst() || rows.getInt(0) != 2)
                throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.RELEASED);
        }
    }

    /** Local acknowledgement point for UI. Journal positions are scoped to a single sender and epoch. */
    static final class SyncPoint {
        final long row;
        final String event;
        SyncPoint(long row, String event) { this.row = row; this.event = event; }
    }

    static final class JournalPosition {
        static final JournalPosition START = new JournalPosition(0, "", "");
        final long seq;
        final String id, digest;

        JournalPosition(long seq, String id, String digest) { this.seq = seq; this.id = id; this.digest = digest; }

        boolean matches(JournalPosition other) {
            return seq == other.seq && id.equals(other.id) && digest.equals(other.digest);
        }
    }

    static final class JournalWindow {
        final String epoch;
        final JournalPosition tip;

        JournalWindow(String epoch, JournalPosition tip) { this.epoch = epoch; this.tip = tip; }
    }

    synchronized JournalWindow journalWindow(Trip trip) throws Exception {
        Trip current = getTrip(trip.id);
        if (current == null || !current.secret.equals(trip.secret) || current.team == null ||
                !current.team.fingerprint.equals(trip.team.fingerprint) || !teamReady(current))
            throw new IllegalStateException("旅行已变更，请重新连接");
        SQLiteDatabase db = getWritableDatabase();
        String epoch = journalEpoch(db, trip.id);
        if (epoch.isEmpty()) {
            ContentValues values = new ContentValues();
            values.put("trip_id", trip.id);
            values.put("epoch", UUID.randomUUID().toString());
            db.insertWithOnConflict("journal_epochs", null, values, SQLiteDatabase.CONFLICT_IGNORE);
            epoch = journalEpoch(db, trip.id);
            if (epoch.isEmpty()) throw new IllegalStateException("无法保存同步日志代次");
        }
        try (Cursor cursor = db.rawQuery("SELECT id,kind,at,data,seq FROM events WHERE trip_id=? ORDER BY seq DESC LIMIT 1",
                new String[]{trip.id})) {
            return new JournalWindow(epoch, cursor.moveToFirst()
                    ? position(trip.id, cursor) : JournalPosition.START);
        }
    }

    private static String journalEpoch(SQLiteDatabase db, String tripId) {
        try (Cursor cursor = db.rawQuery("SELECT epoch FROM journal_epochs WHERE trip_id=?", new String[]{tripId})) {
            return cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    private static void requireEpoch(SQLiteDatabase db, String tripId, String epoch) {
        if (!epoch.equals(journalEpoch(db, tripId))) throw new IllegalStateException("同步日志已重建");
    }

    private static JournalPosition position(String tripId, Cursor cursor) throws Exception {
        Event event = new Event(cursor.getString(0), tripId, cursor.getString(1), cursor.getLong(2),
                new JSONObject(cursor.getString(3)), cursor.getLong(4));
        return new JournalPosition(event.localRow, event.id, PeerWire.hash(journalEvent(event)));
    }

    static JSONObject journalEvent(Event event) throws JSONException {
        normalizeEventData(event.kind, event.data);
        return event.json();
    }

    private static void normalizeEventData(String kind, JSONObject data) throws JSONException {
        LedgerRules.normalizeCurrencies(data);
        if ("edit".equals(kind) && data.optJSONObject("record") != null)
            LedgerRules.normalizeCurrencies(data.getJSONObject("record"));
    }

    synchronized boolean validJournalPosition(String tripId, String epoch, JournalPosition point) throws Exception {
        SQLiteDatabase db = getReadableDatabase();
        requireEpoch(db, tripId, epoch);
        if (point.seq == 0) return point.matches(JournalPosition.START);
        try (Cursor cursor = db.rawQuery("SELECT id,kind,at,data,seq FROM events WHERE trip_id=? AND seq=?",
                new String[]{tripId, Long.toString(point.seq)})) {
            return cursor.moveToFirst() && point.matches(position(tripId, cursor));
        }
    }

    List<Event> journalPage(String tripId, JournalWindow window, long after, JournalWindow remote, int limit) {
        List<StoredEvent> rows = new ArrayList<>();
        synchronized (this) {
            SQLiteDatabase db = getReadableDatabase();
            requireEpoch(db, tripId, window.epoch);
            // A record first received from this peer in this epoch is already on that peer.
            try (Cursor cursor = db.rawQuery("SELECT id,kind,at,data,seq FROM events WHERE trip_id=? AND seq>? AND seq<=? " +
                    "AND (source_epoch IS NULL OR source_epoch<>? OR source_seq>?) ORDER BY seq LIMIT ?",
                    new String[]{tripId, Long.toString(after), Long.toString(window.tip.seq), remote.epoch,
                            Long.toString(remote.tip.seq), Integer.toString(limit)})) {
                while (cursor.moveToNext()) rows.add(new StoredEvent(cursor.getString(0), cursor.getString(1),
                        cursor.getLong(2), cursor.getString(3), cursor.getLong(4)));
            }
        }
        return decodeEvents(tripId, rows);
    }

    synchronized JournalPosition journalCursor(String tripId, String peer, String epoch) {
        return journalCursor(getReadableDatabase(), tripId, peer, epoch);
    }

    private static JournalPosition journalCursor(SQLiteDatabase db, String tripId, String peer, String epoch) {
        try (Cursor cursor = db.rawQuery("SELECT seq,event_id,digest FROM journal_cursors WHERE trip_id=? AND peer=? AND epoch=?",
                new String[]{tripId, peer, epoch})) {
            return cursor.moveToFirst() ? new JournalPosition(cursor.getLong(0), cursor.getString(1), cursor.getString(2))
                    : JournalPosition.START;
        }
    }

    synchronized int commitJournal(Trip trip, String localEpoch, String peer, String remoteEpoch,
                                   JournalPosition expected, JournalPosition next,
                                   JSONArray events, List<Long> sourceSequences) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            requireTeamSession(trip, peer);
            requireEpoch(db, trip.id, localEpoch);
            if (!journalCursor(db, trip.id, peer, remoteEpoch).matches(expected))
                throw new IllegalStateException("同伴同步位点已更新，请重连");
            // An in-flight session can predate a membership change.
            Trip current = getTrip(trip.id);
            if (current == null || !teamReady(current)) throw new IllegalStateException("成员已变更");
            int inserted = mergeRows(db, current, events, true, remoteEpoch, sourceSequences);
            if (next.seq != 0) {
                // A trailing row can have been omitted because it originally came from this device.
                try (Cursor cursor = db.rawQuery("SELECT id,kind,at,data,seq FROM events WHERE trip_id=? AND id=?",
                        new String[]{trip.id, next.id})) {
                    if (!cursor.moveToFirst() || !next.digest.equals(position(trip.id, cursor).digest))
                        throw new IllegalStateException("同步位点与本机流水不一致");
                }
            }
            if (!next.matches(expected)) {
                ContentValues values = new ContentValues();
                values.put("trip_id", trip.id);
                values.put("peer", peer);
                values.put("epoch", remoteEpoch);
                values.put("seq", next.seq);
                values.put("event_id", next.id);
                values.put("digest", next.digest);
                if (db.insertWithOnConflict("journal_cursors", null, values, SQLiteDatabase.CONFLICT_REPLACE) < 0)
                    throw new IllegalStateException("同步位点未保存");
            }
            db.setTransactionSuccessful();
            return inserted;
        } finally { db.endTransaction(); }
    }

    synchronized SyncPoint confirmedJournalPoint(String tripId, JournalWindow local, JournalWindow remote) {
        SQLiteDatabase db = getReadableDatabase();
        requireEpoch(db, tripId, local.epoch);
        long through = local.tip.seq;
        String event = local.tip.id;
        // The peer also has the rows it sent during this exchange, beyond our opening tip.
        // Keep the checkpoint contiguous so a concurrent local write never counts as acknowledged.
        try (Cursor cursor = db.rawQuery("SELECT seq,id,source_epoch,source_seq FROM events " +
                "WHERE trip_id=? AND seq>? ORDER BY seq", new String[]{tripId, Long.toString(through)})) {
            while (cursor.moveToNext()) {
                if (!remote.epoch.equals(cursor.getString(2)) || cursor.isNull(3) || cursor.getLong(3) > remote.tip.seq)
                    break;
                through = cursor.getLong(0);
                event = cursor.getString(1);
            }
        }
        return new SyncPoint(through, event);
    }

    synchronized long confirmedRow(String tripId, long row, String event) {
        if (row == 0 || event == null) return 0;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM events WHERE rowid=? AND id=? AND trip_id=?",
                new String[]{Long.toString(row), event, tripId})) {
            return c.moveToFirst() ? row : 0;
        }
    }

    synchronized int countAfter(String tripId, long row) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM events WHERE trip_id=? AND rowid>?",
                new String[]{tripId, Long.toString(row)})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    synchronized List<String> teammateDevices(Trip trip, String self) {
        List<String> devices = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT device_id,grant_json FROM team_seats WHERE trip_id=? AND device_id<>?",
                new String[]{trip.id, self})) {
            while (c.moveToNext()) {
                try {
                    if (trip.team.fingerprint.equals(new JSONObject(c.getString(1)).getString("team")))
                        devices.add(c.getString(0));
                } catch (JSONException ignored) { }
            }
        }
        return devices;
    }

    synchronized JSONArray teamSeats(String tripId) throws JSONException {
        JSONArray seats = new JSONArray();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT grant_json FROM team_seats WHERE trip_id=? ORDER BY seat",
                new String[]{tripId})) {
            while (rows.moveToNext()) seats.put(new JSONObject(rows.getString(0)));
        }
        return seats;
    }

    synchronized JSONObject enroll(Trip trip, Team.Identity issuer, String device, String key, String member) throws Exception {
        return enroll(trip, issuer, device, key, member, "");
    }

    synchronized JSONObject enroll(Trip trip, Team.Identity issuer, String device, String key, String member, String requestedName) throws Exception {
        return enroll(trip, issuer, device, key, member, requestedName, "");
    }

    synchronized JSONObject enroll(Trip trip, Team.Identity issuer, String device, String key, String member,
                                   String requestedName, String ticket) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !current.team.fingerprint.equals(trip.team.fingerprint) ||
                    !teamReady(current) || !issuer.deviceId.equals(PeerIdentity.deviceId(context)) ||
                    !issuer.key.equals(seat(trip.id, issuer.deviceId).getString("key")))
                throw new IllegalStateException("此设备尚未登记");
            if (TeamAllocation.released(db, trip.id, device))
                throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.RELEASED);
            JSONObject existing = seat(trip.id, device);
            JSONObject grant = existing == null && !ticket.isEmpty()
                    ? grow(current, issuer, device, key, requestedName, ticket)
                    : issueSeat(current, issuer, device, key, member, requestedName, existing);
            db.setTransactionSuccessful();
            return grant;
        } finally { db.endTransaction(); }
    }

    private JSONObject issueSeat(Trip trip, Team.Identity issuer, String device, String key, String member,
                                 String requestedName, JSONObject existing) throws Exception {
        Trip current = getTrip(trip.id);
        if (current == null || current.team == null || !trip.team.fingerprint.equals(current.team.fingerprint))
            throw new IllegalStateException("小队已从本机移除");
        if (trip.team.openSeats) return enrollOpen(trip, issuer, device, key, requestedName, existing);
        if (existing != null) {
            TeamRoster.verifyPeer(trip.team, existing, device, key, member, allocation(trip));
            return existing;
        }
        if (trip.indexOf(member) < 0) throw new TeamProtocol.Admission("该席位已移除");
        int slot = trip.team.index(member);
        if (teamSeatCount(trip.id) >= trip.people()) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.TEAM_FULL);
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM team_seats WHERE trip_id=? AND seat=?",
                new String[]{trip.id, Integer.toString(slot)})) {
            if (c.moveToFirst()) throw new TeamProtocol.Admission("这个名字已登记在另一台设备");
        }
        return bind(trip, issuer, device, key, slot, "");
    }

    private JSONObject bind(Trip trip, Team.Identity local, String device, String key, int slot, String name)
            throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        JSONObject saved = allocation(trip);
        // Preserve the original portable grant format until the first peer change.
        if (saved == null && local.deviceId.equals(trip.team.issuer) && teamSeatCount(trip.id) == 1) {
            JSONObject grant = trip.team.grant(local, device, key, trip.team.member(slot), slot, name);
            saveSeat(db, trip, grant);
            return grant;
        }
        TeamRoster next = TeamRoster.load(trip.team, saved, teamSeats(trip.id), null)
                .change(local, "bind", slot, new JSONObject().put("device", device).put("key", key).put("name", name));
        persistRoster(db, trip, next);
        return next.grant(slot);
    }

    private JSONObject enrollOpen(Trip trip, Team.Identity issuer, String device, String key,
                                  String requestedName, JSONObject existing) throws Exception {
        String name = Team.displayName(requestedName);
        if (existing != null) {
            TeamRoster.verifyPeer(trip.team, existing, device, key, existing.getString("member"), allocation(trip));
            if (!TeamRoster.matches(name, existing.getString("name"))) throw new TeamProtocol.Admission("本机已登记为「" + existing.getString("name") + "」");
            return existing;
        }
        JSONArray seats = teamSeats(trip.id);
        if (seats.length() >= trip.people()) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.TEAM_FULL);
        boolean[] occupied = new boolean[trip.team.size()];
        for (int i = 0; i < seats.length(); i++) {
            JSONObject seat = seats.getJSONObject(i);
            if (name.equalsIgnoreCase(seat.getString("name")))
                throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.NAME_IN_USE);
            occupied[trip.team.index(seat.getString("member"))] = true;
        }
        String[] reserved = TeamAllocation.reservations(getReadableDatabase(), trip.id, occupied.length);
        int slot = -1, match = -1;
        boolean ambiguous = false;
        for (int i = 0; i < occupied.length; i++) {
            if (occupied[i] || (trip.removed & (1 << i)) != 0) continue;
            if (name.equalsIgnoreCase(reserved[i])) {
                match = i;
                ambiguous = false;
                break;
            }
            if (TeamRoster.matches(name, reserved[i])) {
                if (match >= 0) ambiguous = true;
                match = i;
            }
            if (i > 0 && reserved[i] == null && slot < 0) slot = i;
        }
        if (ambiguous) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.ORIGINAL_NAME_REQUIRED);
        if (match >= 0) {
            for (int i = 0; i < seats.length(); i++) {
                if (TeamRoster.matches(name, seats.getJSONObject(i).getString("name")) &&
                        !name.equalsIgnoreCase(reserved[match]))
                    throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.ORIGINAL_NAME_REQUIRED);
            }
            slot = match;
            name = reserved[slot];
        }
        if (slot < 0) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.ORIGINAL_NAME_REQUIRED);
        return bind(trip, issuer, device, key, slot, name);
    }

    synchronized void acceptSeat(Trip trip, JSONObject grant, String device, String key, String member) throws Exception {
        Trip current = getTrip(trip.id);
        if (current == null || current.team == null || !trip.team.fingerprint.equals(current.team.fingerprint))
            throw new IllegalStateException("小队已从本机移除");
        JSONObject snapshot = allocation(trip);
        if (!TeamAllocation.permits(snapshot, grant) ||
                TeamAllocation.released(getReadableDatabase(), trip.id, device))
            throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.RELEASED);
        if (grant.has("by")) {
            if (!TeamRoster.managed(snapshot) || !device.equals(grant.getString("device")) ||
                    !key.equals(grant.getString("key")) || !member.equals(grant.getString("member")))
                throw new IllegalArgumentException("设备登记凭证无效");
        } else trip.team.verifyGrant(grant, device, key, member);
        boolean local = device.equals(PeerIdentity.deviceId(context));
        boolean assigning = local && current.team.openSeats && current.localPerson.isEmpty();
        if (assigning && !TeamRoster.matches(current.joinName, grant.getString("name")))
            throw new TeamProtocol.Admission("登记名称与本机输入不一致");
        if (local && !assigning && !current.localPerson.equals(member))
            throw new IllegalArgumentException("本机登记姓名已更改");
        JSONObject existing = seat(trip.id, device);
        if (existing != null) {
            if (!PeerWire.hash(existing).equals(PeerWire.hash(grant))) throw new IllegalArgumentException("设备席位冲突");
            return;
        }
        SQLiteDatabase db = getWritableDatabase();
        if (!assigning) {
            saveSeat(db, current, grant);
            if (local) rememberSelfName(current.team.openSeats ? grant.optString("name") : current.nameOf(member));
            return;
        }
        db.beginTransaction();
        try {
            saveSeat(db, current, grant);
            ContentValues values = new ContentValues();
            values.put("local_person", member);
            values.put("join_name", grant.getString("name"));
            db.update("trips", values, "id=?", new String[]{trip.id});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        rememberSelfName(grant.getString("name"));
    }

    synchronized boolean acceptRoster(Trip trip, JSONArray roster) throws Exception {
        if (roster == null) return false;
        trip = getTrip(trip.id);
        if (trip == null || trip.team == null || roster.length() > trip.team.size())
            throw new IllegalArgumentException("小队人数超出预期");
        JSONObject snapshot = allocation(trip);
        boolean changed = false;
        for (int i = 0; i < roster.length(); i++) {
            JSONObject grant = roster.getJSONObject(i);
            String device = grant.getString("device");
            if (device.equals(PeerIdentity.deviceId(context))) continue;
            if (!TeamAllocation.permits(snapshot, grant)) continue;
            boolean known = seat(trip.id, device) != null;
            acceptSeat(trip, grant, device, grant.getString("key"), grant.getString("member"));
            changed |= !known;
        }
        return changed;
    }

    private void saveSeat(SQLiteDatabase db, Trip trip, JSONObject grant) throws JSONException {
        ContentValues values = new ContentValues();
        values.put("trip_id", trip.id);
        values.put("device_id", grant.getString("device"));
        int slot = trip.team.index(grant.getString("member"));
        if (slot < 0) throw new JSONException("席位不存在");
        values.put("seat", slot);
        values.put("grant_json", grant.toString());
        db.insertOrThrow("team_seats", null, values);
    }

    synchronized Trip createTrip(String name, String personA, String personB) {
        if (personA.trim().equalsIgnoreCase(personB.trim()))
            throw new IllegalArgumentException("两人的名字请不同，避免记账混淆");
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        Trip trip = new Trip(UUID.randomUUID().toString(), name.trim(), personA.trim(), personB.trim(),
                Base64.encodeToString(key, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), "a");
        saveTrip(trip);
        rememberSelfName(trip.personA);
        return trip;
    }

    synchronized Trip joinTrip(String invite, String localPerson) throws JSONException {
        Trip candidate = previewInvite(invite);
        if (candidate.team != null) {
            String code = invite.trim();
            JSONObject token = new JSONObject(new String(Team.decode(code.substring(Team.invitePrefix(code).length())),
                    StandardCharsets.UTF_8));
            String inviter = token.optString("inviter");
            context.getSharedPreferences("team_routes", Context.MODE_PRIVATE).edit()
                    .putString(candidate.id, PeerIdentity.valid(inviter) ? inviter : candidate.team.issuer).apply();
        }
        if (seatReleased(candidate)) throw new IllegalArgumentException(TeamProtocol.Admission.Reason.RELEASED.message);
        if (candidate.team != null && candidate.team.openSeats) {
            Trip joined = joinOpenTeam(candidate, localPerson);
            if (joined.localPerson.isEmpty()) {
                context.getSharedPreferences("team_routes", Context.MODE_PRIVATE).edit()
                        .putString("growth:" + joined.id, candidate.growthTicket).apply();
                return getTrip(joined.id);
            }
            return joined;
        }
        if (candidate.indexOf(localPerson) < 0)
            throw new IllegalArgumentException("请选择这台设备的使用者");
        Trip trip = new Trip(candidate.id, candidate.name, candidate.personA, candidate.personB,
                candidate.secret, localPerson, candidate.team);
        boolean registered = trip.team == null;
        if (trip.team != null) {
            String localDevice = PeerIdentity.deviceId(context);
            if (trip.team.member(0).equals(localPerson) && !trip.team.issuer.equals(localDevice)
                    && !candidate.seatNames.containsKey(localPerson))
                throw new IllegalArgumentException("该成员已登记");
            JSONObject previous = seat(trip.id, localDevice);
            if (previous != null && !trip.localPerson.equals(previous.getString("member")))
                throw new IllegalArgumentException("这台设备已登记为 " + trip.nameOf(previous.getString("member")));
            if (previous != null && !trip.team.fingerprint.equals(previous.getString("team")))
                throw new IllegalArgumentException("邀请码与本机的登记凭证不一致");
            registered = previous != null;
        }
        if (getTrip(trip.id) != null)
            throw new IllegalArgumentException(trip.team == null ? "这个旅行已加入" : "这个小队已在本机");
        saveTrip(trip);
        if (registered) rememberSelfName(trip.nameOf(localPerson));
        return trip;
    }

    String inviterDevice(Trip trip) {
        return context.getSharedPreferences("team_routes", Context.MODE_PRIVATE).getString(trip.id, trip.team.issuer);
    }

    private Trip joinOpenTeam(Trip candidate, String requestedName) throws JSONException {
        String name = Team.displayName(requestedName);
        String device = PeerIdentity.deviceId(context);
        if (candidate.team.issuer.equals(device)) throw new IllegalArgumentException("本机已登记");
        if (name.equalsIgnoreCase(candidate.team.names.get(0)) && !candidate.seatNames.containsKey(candidate.team.member(0)))
            throw new IllegalArgumentException("该名称已在其他设备登记");
        Trip existing = getTrip(candidate.id);
        if (existing != null) {
            if (existing.team == null || !existing.team.fingerprint.equals(candidate.team.fingerprint) ||
                    !existing.secret.equals(candidate.secret)) throw new IllegalArgumentException("邀请与已有小队不一致");
            if (teamReady(existing)) {
                if (!TeamRoster.matches(existing.joinName, name)) throw new IllegalArgumentException("本机已登记为「" + existing.joinName + "」");
                return existing;
            }
            ContentValues values = new ContentValues();
            values.put("join_name", name);
            getWritableDatabase().update("trips", values, "id=?", new String[]{candidate.id});
            return getTrip(candidate.id);
        }
        JSONObject previous = seat(candidate.id, device);
        String member = "";
        if (previous != null) {
            if (!candidate.team.fingerprint.equals(previous.getString("team")) || !name.equals(previous.getString("name")))
                throw new IllegalArgumentException("本机已有这个小队的登记凭证，请使用原姓名");
            member = previous.getString("member");
        }
        saveTrip(new Trip(candidate.id, candidate.name, "", "", candidate.secret, member,
                candidate.team, name, Collections.emptyMap()));
        if (previous != null) rememberSelfName(name);
        return getTrip(candidate.id);
    }

    synchronized Trip previewInvite(String invite) throws JSONException {
        String clean = invite.trim();
        String prefix = Team.invitePrefix(clean);
        if (!prefix.isEmpty()) {
            if (android.os.Build.VERSION.SDK_INT < 29) throw new IllegalArgumentException("多人小队需要 Android 10 或更高版本");
            if (clean.length() > 4096) throw new IllegalArgumentException("小队邀请码过长");
            JSONObject value = new JSONObject(new String(Team.decode(clean.substring(prefix.length())), StandardCharsets.UTF_8));
            Team team = expandedTeam(Team.parse(value.getJSONObject("team")), value);
            if (team.openSeats != prefix.equals(Team.OPEN_INVITE_PREFIX)) throw new IllegalArgumentException("小队邀请码版本无效");
            String ticket = value.optString("growth");
            boolean growing = !ticket.isEmpty();
            if (growing && (!team.openSeats || !PeerIdentity.valid(ticket) || value.has("reserved")))
                throw new IllegalArgumentException("新增成员邀请无效");
            if (team.size() < 2 && !growing) throw new IllegalArgumentException("单人旅行无需邀请码");
            String name = value.getString("name").trim(), secret = value.getString("secret");
            if (name.isEmpty() || name.length() > 80 || Team.decode(secret).length != 32)
                throw new IllegalArgumentException("小队邀请码无效");
            Map<String, String> vacancies = new LinkedHashMap<>();
            JSONObject reserved = value.optJSONObject("reserved");
            for (int i = 0; i < team.size(); i++) {
                String id = team.member(i);
                if (reserved != null && reserved.has(id)) vacancies.put(id, Team.displayName(reserved.getString(id)));
            }
            int removed = value.optInt("removed");
            int people = team.size() - Integer.bitCount(removed);
            if ((removed >>> team.original().size()) != 0 || people < (growing ? 1 : 2) ||
                    people > Team.MAX_DEVICES || growing && people == Team.MAX_DEVICES)
                throw new IllegalArgumentException("席位资料无效");
            return new Trip(team.tripId, name, "", "", secret, growing ? "" : team.member(1), team,
                    "", vacancies, removed, ticket);
        }
        byte[] bytes = Base64.decode(clean, Base64.URL_SAFE | Base64.NO_WRAP);
        JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        for (String field : new String[]{"id", "name", "personA", "personB", "secret"}) {
            if (!(json.opt(field) instanceof String)) throw new IllegalArgumentException("邀请码字段无效");
        }
        String inviterRole = json.optString("inviterRole", "a");
        if (!"a".equals(inviterRole) && !"b".equals(inviterRole))
            throw new IllegalArgumentException("邀请码身份无效");
        Trip trip = new Trip(json.getString("id"), json.getString("name"), json.getString("personA"),
                json.getString("personB"), json.getString("secret"),
                "a".equals(inviterRole) ? "b" : "a");
        if (!trip.id.matches("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}") ||
                trip.name.trim().isEmpty() ||
                trip.personA.trim().isEmpty() || trip.personB.trim().isEmpty() ||
                trip.personA.trim().equalsIgnoreCase(trip.personB.trim()) ||
                Base64.decode(trip.secret, Base64.URL_SAFE | Base64.NO_WRAP).length != 32)
            throw new IllegalArgumentException("邀请码无效");
        return trip;
    }

    // A displayed growth invitation is a one-use authorization tied to this roster.
    // Never treat a previously shared ordinary QR (including one for a full team) as consent.
    private static final class GrowthPass {
        final String ticket = UUID.randomUUID().toString();
        final long expires = System.currentTimeMillis() + 600_000L;
        final String membership;
        GrowthPass(String membership) { this.membership = membership; }
    }
    private final Map<String, GrowthPass> growthPasses = new HashMap<>();

    synchronized boolean canGrow(Trip trip) throws JSONException {
        if (trip == null || trip.team == null || !trip.team.openSeats || trip.people() >= Team.MAX_DEVICES
                || trip.team.joinedAt.size() >= Team.MAX_DEVICES - 1 || !teamReady(trip)) return false;
        for (int i = 0; i < trip.people(); i++) {
            if (!trip.seatNames.containsKey(trip.member(i)) && reservedSeatName(trip, i).isEmpty()) return false;
        }
        return true;
    }

    private String membershipVersion(Trip trip) throws Exception {
        return PeerWire.hash(new JSONObject().put("team", trip.team.fingerprint)
                .put("grants", teamSeats(trip.id)).put("snapshot", allocation(trip)));
    }

    synchronized String growthInvite(Trip trip) throws Exception {
        Trip current = getTrip(trip.id);
        if (!canGrow(current)) throw new IllegalStateException("请核对小队人数");
        String version = membershipVersion(current);
        GrowthPass pass = growthPasses.get(current.id);
        if (pass == null || pass.expires <= System.currentTimeMillis() || !version.equals(pass.membership)) {
            pass = new GrowthPass(version);
            growthPasses.put(current.id, pass);
        }
        return teamInvite(current, pass.ticket);
    }

    synchronized String pendingGrowthInvite(Trip trip) {
        if (trip == null || growthExpiresAt(trip) == 0) return "";
        try {
            Trip current = getTrip(trip.id);
            GrowthPass pass = growthPasses.get(trip.id);
            if (canGrow(current) && pass.membership.equals(membershipVersion(current)))
                return teamInvite(current, pass.ticket);
        } catch (Exception invalid) { /* An outdated invitation cannot grant a seat. */ }
        cancelGrowthInvite(trip);
        return "";
    }

    synchronized long growthExpiresAt(Trip trip) {
        GrowthPass pass = trip == null ? null : growthPasses.get(trip.id);
        return pass != null && pass.expires > System.currentTimeMillis() ? pass.expires : 0;
    }

    synchronized void cancelGrowthInvite(Trip trip) {
        if (trip != null) growthPasses.remove(trip.id);
    }

    private JSONObject grow(Trip trip, Team.Identity issuer, String device, String key, String rawName,
                            String ticket) throws Exception {
        GrowthPass pass = growthPasses.get(trip.id);
        if (pass == null || !pass.ticket.equals(ticket) || growthExpiresAt(trip) == 0 ||
                !canGrow(trip) || !pass.membership.equals(membershipVersion(trip)))
            throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.GROWTH_EXPIRED);
        String name = Team.displayName(rawName);
        for (int i = 0; i < trip.people(); i++) {
            if (name.equalsIgnoreCase(trip.seatNames.get(trip.member(i))) ||
                    TeamRoster.matches(name, reservedSeatName(trip, i)))
                throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.NAME_IN_USE);
        }
        TeamRoster next = TeamRoster.load(trip.team, allocation(trip), teamSeats(trip.id), null)
                .grow(issuer, new JSONObject().put("device", device).put("key", key).put("name", name),
                        localLedgerTime(true));
        persistRoster(getWritableDatabase(), trip, next);
        cancelGrowthInvite(trip);
        return next.grant(next.currentTeam().index(trip.team.growthMember(device)));
    }

    synchronized String inviteCode(Trip trip) throws JSONException {
        if (trip.team != null) {
            if (trip.people() < 2) throw new IllegalArgumentException("单人旅行无需邀请码");
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !current.team.fingerprint.equals(trip.team.fingerprint)
                    || !teamReady(current) || current.people() < 2) throw new IllegalArgumentException("请先完成登记");
            return teamInvite(current, "");
        }
        JSONObject json = new JSONObject().put("id", trip.id).put("name", trip.name)
                .put("personA", trip.personA).put("personB", trip.personB)
                .put("secret", trip.secret).put("inviterRole", trip.localPerson);
        return Base64.encodeToString(json.toString().getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private void saveTrip(Trip trip) {
        ContentValues values = new ContentValues();
        values.put("id", trip.id);
        values.put("name", trip.name);
        values.put("person_a", trip.personA);
        values.put("person_b", trip.personB);
        values.put("secret", trip.team == null ? trip.secret : TripSecrets.wrap(trip.id, trip.secret));
        values.put("local_person", trip.localPerson);
        values.put("join_name", trip.joinName);
        values.put("created_at", System.currentTimeMillis());
        try { if (trip.team != null) values.put("team", trip.team.json().toString()); }
        catch (JSONException e) { throw new IllegalArgumentException("无法保存小队资料", e); }
        getWritableDatabase().insertOrThrow("trips", null, values);
    }

    synchronized List<Trip> trips() {
        List<Trip> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + TRIP_COLUMNS + " FROM trips ORDER BY created_at DESC", null)) {
            while (c.moveToNext()) result.add(readTrip(c));
        }
        return result;
    }

    synchronized Trip getTrip(String id) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + TRIP_COLUMNS + " FROM trips WHERE id=?", new String[]{id})) {
            return c.moveToFirst() ? readTrip(c) : null;
        }
    }

    synchronized boolean deleteTrip(String id) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            LedgerReceipts.deleteForTrip(db, id);
            db.delete("events", "trip_id=?", new String[]{id});
            db.delete("journal_cursors", "trip_id=?", new String[]{id});
            db.delete("journal_epochs", "trip_id=?", new String[]{id});
            int removed = db.delete("trips", "id=?", new String[]{id});
            db.setTransactionSuccessful();
            return removed > 0;
        } finally { db.endTransaction(); }
    }

    synchronized boolean releaseSeat(Trip trip, int seatIndex) {
        if (trip == null || trip.team == null || seatIndex < 0 || seatIndex >= trip.people() ||
                trip.localPerson.equals(trip.member(seatIndex))) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !teamReady(current) ||
                    !current.team.fingerprint.equals(trip.team.fingerprint) || trip.removed != current.removed
                    || !current.team.joinedAt.equals(trip.team.joinedAt)) return false;
            int slot = current.slot(seatIndex);
            TeamRoster state = TeamRoster.load(current.team, allocation(current), teamSeats(trip.id), null);
            if (state.grant(slot) == null) return false;
            persistRoster(db, current, state.change(Team.Identity.load(context), "release", slot, null));
            db.setTransactionSuccessful();
            return true;
        } catch (Exception error) {
            SyncLog.write(context, SyncLog.Event.SEAT_RELEASE, error);
            return false;
        } finally { db.endTransaction(); }
    }

    synchronized Trip removeEmptySeat(Trip trip, int index) throws Exception {
        if (trip == null || trip.team == null) throw new IllegalArgumentException("当前不是小队旅行");
        if (trip.people() <= 1 || index < 0 || index >= trip.people() ||
                trip.localPerson.equals(trip.member(index)))
            throw new IllegalArgumentException("无法删除该席位");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !current.team.fingerprint.equals(trip.team.fingerprint)
                    || current.removed != trip.removed || !current.team.joinedAt.equals(trip.team.joinedAt) || !teamReady(current))
                throw new IllegalArgumentException("席位已变更");
            int slot = current.slot(index);
            if (current.team.joinedAt.containsKey(current.member(index)) || current.seatNames.containsKey(current.member(index)) ||
                    (!reservedSeatName(current, index).isEmpty() && teamSeatCount(current.id) != 1))
                throw new IllegalArgumentException("该席位已登记或保留");
            Trip next = current.withRemoved(current.removed | (1 << slot));
            validateRemoval(next);
            TeamRoster state = TeamRoster.load(current.team, allocation(current), teamSeats(trip.id), null)
                    .change(Team.Identity.load(context), "remove", slot, null);
            persistRoster(db, current, state);
            db.setTransactionSuccessful();
            return next;
        } finally { db.endTransaction(); }
    }

    private void validateRemoval(Trip next) throws JSONException {
        List<Event> projected = project(next, decodeEvents(next.id, readEvents(next.id, false)));
        requireParticipants(next, LedgerTotals.extractPolicies(projected), System.currentTimeMillis(), projected);
    }

    // Never rewrite a shared journal. Project old shared allocations on read so
    // hashes, receipt references, edit parents and offline cursors remain valid.
    private static List<Event> project(Trip trip, List<Event> history) throws JSONException {
        if (trip != null && trip.team != null && !trip.team.joinedAt.isEmpty()) {
            LedgerTotals.projectGrowth(trip, history);
            addJoinDefaults(trip, history);
        }
        if (trip == null || trip.removed == 0) return history;
        List<String> members = new ArrayList<>();
        for (int i = 0; i < trip.people(); i++) members.add(trip.member(i));
        java.util.Iterator<Event> it = history.iterator();
        while (it.hasNext()) {
            Event event = it.next();
            if ("member_policy".equals(event.kind)) {
                if (!members.contains(event.data.getString("target"))) it.remove();
            } else if ("edit".equals(event.kind)) {
                projectRecord(event.data.getString("kind"), event.data.getJSONObject("record"), members);
            } else projectRecord(event.kind, event.data, members);
        }
        return history;
    }

    private static List<Event> projected(Trip trip, List<Event> events) {
        try { return project(trip, events); }
        catch (JSONException e) { throw new IllegalStateException("无法读取分摊数据", e); }
    }

    private static void projectRecord(String kind, JSONObject data, List<String> members)
            throws JSONException {
        String blocked = "该空席位关联历史流水（含已删除或已修改的记录），无法安全删除";
        switch (kind) {
            case "opening": case "topup": case "exchange":
                if (!members.contains(data.getString("person"))) throw new IllegalArgumentException(blocked);
                break;
            case "transfer":
                if (!members.contains(data.getString("from")) || !members.contains(data.getString("to")))
                    throw new IllegalArgumentException(blocked);
                break;
            case "expense":
                ExpensePayments payments = ExpensePayments.read(data);
                if (!members.containsAll(payments.entries().keySet())) throw new IllegalArgumentException(blocked);
                JSONObject shares = data.getJSONObject("shares");
                String mode = data.optString("mode");
                boolean shared = "shared".equals(mode) || mode.isEmpty();
                // Both pre-removal records and later edits must award rounding remainders in the saved order.
                List<String> order = members;
                JSONArray saved = data.optJSONArray("splitOrder");
                if (saved != null) {
                    JSONArray kept = new JSONArray();
                    for (int i = 0; i < saved.length(); i++)
                        if (members.contains(saved.optString(i))) kept.put(saved.optString(i));
                    order = LedgerTotals.splitOrder(kept, members);
                    data.put("splitOrder", new JSONArray(order));
                } else if (shared && !"m1".equals(members.get(0))) {
                    data.put("splitOrder", new JSONArray(order));
                }
                if (shared) {
                    if (payments.isMultiCurrency()) {
                        for (Map.Entry<String, Long> total : payments.totalsByCurrency().entrySet())
                            shares.put(total.getKey(), LedgerTotals.evenShares(total.getValue(), order));
                    } else {
                        data.put("shares", LedgerTotals.evenShares(data.getLong("amount"), order));
                    }
                } else if (payments.isMultiCurrency()) {
                    for (String currency : payments.totalsByCurrency().keySet())
                        removeZeroShares(shares.getJSONObject(currency), members, blocked);
                } else {
                    removeZeroShares(shares, members, blocked);
                }
                if (members.size() == 1) {
                    data.put("mode", "personal");
                    data.remove("splitOrder");
                }
                break;
            default:
                return;
        }
    }

    private static void removeZeroShares(JSONObject shares, List<String> members, String blocked) throws JSONException {
        java.util.Iterator<String> keys = shares.keys();
        while (keys.hasNext()) {
            String member = keys.next();
            if (members.contains(member)) continue;
            if (LedgerRules.exactLong(shares, member) != 0) throw new IllegalArgumentException(blocked);
            keys.remove();
        }
    }

    // Local form default only. A draft, a remote roster or a repeated handshake must never update it.
    private void rememberSelfName(String value) {
        try {
            String name = Team.displayName(value);
            context.getSharedPreferences("companion_defaults", Context.MODE_PRIVATE)
                    .edit().putString("self_name", name).apply();
        } catch (RuntimeException ignored) {
            // A preference failure cannot undo or report a failed trip/seat after a successful commit.
        }
    }

    synchronized String lastSelfName() {
        try {
            SharedPreferences defaults = context.getSharedPreferences("companion_defaults", Context.MODE_PRIVATE);
            String saved = defaults.getString("self_name", null);
            if (saved != null) return saved;
            String migrated = priorSelfName();
            defaults.edit().putString("self_name", migrated).apply();
            return migrated;
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private String priorSelfName() {
        String self = PeerIdentity.deviceId(context);
        String sql = "SELECT t.local_person,t.team,s.grant_json,t.person_a,t.person_b,t.id FROM trips t " +
                "LEFT JOIN team_seats s ON t.id=s.trip_id AND s.device_id=? " +
                "WHERE t.local_person<>'' AND (t.team='' OR s.device_id IS NOT NULL) " +
                "ORDER BY t.created_at DESC,t.rowid DESC";
        try (Cursor c = getReadableDatabase().rawQuery(sql, new String[]{self})) {
            while (c.moveToNext()) {
                String member = c.getString(0);
                try {
                    if (c.getString(1).isEmpty()) {
                        if ("a".equals(member) || "b".equals(member))
                            return Team.displayName(c.getString("a".equals(member) ? 3 : 4));
                        continue;
                    }
                    Team team = expandedTeam(Team.parse(new JSONObject(c.getString(1))),
                            TeamAllocation.read(getReadableDatabase(), c.getString(5)));
                    JSONObject grant = new JSONObject(c.getString(2));
                    int seat = team.index(member);
                    if (seat < 0 || !team.tripId.equals(c.getString(5)) ||
                            !team.fingerprint.equals(grant.optString("team")) || !self.equals(grant.optString("device"))
                            || !member.equals(grant.optString("member"))
                            || !team.joinedAt.containsKey(member) && seat != grant.optInt("seat", -1)) continue;
                    // Open teams use placeholders until the device has its own named grant.
                    if (team.openSeats) return Team.displayName(grant.optString("name"));
                    String name = Team.displayName(team.names.get(seat));
                    if (!name.equals("我") && !name.equals("未知成员") && !name.matches("(席位|待加入)\\s*\\d+"))
                        return name;
                } catch (JSONException | IllegalArgumentException ignored) {
                    // Try the previous local enrollment if an old row is incomplete.
                }
            }
        }
        return "";
    }

    static final class CompanionVisit {
        final String device, name, tripId, tripName;
        final long checkedAt, createdAt;
        final boolean released;

        CompanionVisit(String device, String name, String tripId, String tripName, long checkedAt, long createdAt,
                       boolean released) {
            this.device = device;
            this.name = name;
            this.tripId = tripId;
            this.tripName = tripName;
            this.checkedAt = checkedAt;
            this.createdAt = createdAt;
            this.released = released;
        }

        long lastActive() { return checkedAt > 0 ? checkedAt : createdAt; }
    }

    // Grants can outlive a deleted trip. Only count trips still here and joined by this installation.
    // Released bindings are historical evidence, never permission to access the team.
    synchronized List<CompanionVisit> companionVisits() {
        String self = PeerIdentity.deviceId(context);
        Map<String, ?> checkpoints = context.getSharedPreferences("peer_checkpoints", Context.MODE_PRIVATE).getAll();
        List<CompanionVisit> visits = new ArrayList<>();
        Set<String> joined = new HashSet<>();
        String sql = "SELECT t.id,t.name,t.created_at,t.team,s.device_id,s.seat,s.grant_json,s.name FROM trips t " +
                "JOIN (SELECT trip_id,device_id,seat,grant_json,'' AS name FROM team_seats " +
                "UNION ALL SELECT trip_id,device_id,seat,NULL,name FROM team_releases WHERE seat>=0) s " +
                "ON t.id=s.trip_id WHERE t.team<>'' ORDER BY t.created_at DESC,t.rowid DESC,s.grant_json IS NULL,s.seat";
        try (Cursor c = getReadableDatabase().rawQuery(sql, null)) {
            Team team = null;
            int removed = 0;
            while (c.moveToNext()) {
                String tripId = c.getString(0), device = c.getString(4);
                int seat = c.getInt(5);
                try {
                    if (team == null || !tripId.equals(team.tripId)) {
                        team = Team.parse(new JSONObject(c.getString(3)));
                        JSONObject roster = TeamAllocation.read(getReadableDatabase(), tripId);
                        team = expandedTeam(team, roster);
                        removed = TeamRoster.managed(roster) ? roster.getInt("removed") : 0;
                    }
                    if (!tripId.equals(team.tripId) || seat < 0 || seat >= team.size() || (removed & (1 << seat)) != 0) continue;
                    String name = c.getString(7);
                    if (!c.isNull(6)) {
                        JSONObject grant = new JSONObject(c.getString(6));
                        if (!team.fingerprint.equals(grant.optString("team")) ||
                                !device.equals(grant.optString("device")) || seat != team.index(grant.optString("member"))) continue;
                        name = grant.optString("name");
                    }
                    if (device.equals(self)) {
                        joined.add(tripId);
                        continue;
                    }
                    if (name.trim().isEmpty() && (!team.openSeats || seat == 0)) name = team.names.get(seat);
                    if (name.trim().isEmpty()) continue;
                    String key = tripId + "/" + team.fingerprint + "/" + self + "/" + device + "/checked_at";
                    Object last = checkpoints.get(key);
                    visits.add(new CompanionVisit(device, name.trim(), tripId, c.getString(1),
                            last instanceof Long ? (Long) last : 0L, c.getLong(2), c.isNull(6)));
                } catch (JSONException | IllegalArgumentException ignored) {
                    // A damaged history row should not prevent listing unrelated companions.
                }
            }
        }
        visits.removeIf(visit -> !joined.contains(visit.tripId));
        return visits;
    }

    synchronized Trip importBackup(LedgerBackup.ParsedBackup backup) throws Exception {
        String name = backup.tripName == null ? "" : backup.tripName.trim();
        if (name.isEmpty()) name = "导入的旅行";
        if (name.length() > 80) name = name.substring(0, 80);

        List<String> memberIds = new ArrayList<>(), members = new ArrayList<>();
        int memberCount = Math.min(backup.memberNames.size(), backup.memberIds.size());
        for (int i = 0; i < memberCount && i < Team.MAX_DEVICES; i++) {
            String candidate = backup.memberNames.get(i).trim();
            if (!candidate.isEmpty()) {
                memberIds.add(backup.memberIds.get(i));
                members.add(candidate.length() > 30 ? candidate.substring(0, 30) : candidate);
            }
        }
        if (members.isEmpty()) {
            memberIds.add(backup.localMember);
            members.add("我");
        }
        // A restored trip is issued by this device. Keep the restoring person's identity
        // while assigning that person the new issuer's required first seat.
        int localIndex = memberIds.indexOf(backup.localMember);
        if (localIndex > 0) {
            memberIds.add(0, memberIds.remove(localIndex));
            members.add(0, members.remove(localIndex));
        }

        Map<String, String> memberMap = new HashMap<>();
        for (int i = 0; i < memberIds.size(); i++) {
            memberMap.put(memberIds.get(i), "m" + (i + 1));
        }

        Team.Identity identity = Team.Identity.load(context);
        String newTripId = UUID.randomUUID().toString();
        Team team = new Team(newTripId, identity.deviceId, identity.key, members);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        String localPerson = team.member(0);
        Trip trip = new Trip(newTripId, name, "", "", Team.encode(key), localPerson, team);

        JSONObject grant = team.grant(identity, identity.deviceId, identity.key, localPerson, 0, members.get(0));

        Map<String, String> eventIdMap = new HashMap<>();
        for (Event old : backup.events) {
            eventIdMap.put(old.id, UUID.nameUUIDFromBytes((newTripId + ":" + old.id)
                    .getBytes(StandardCharsets.UTF_8)).toString());
        }

        // Equal-time policies and concurrent edits use event id as the last tie-breaker.
        // Re-key in lexical order so a restored replica picks the same winners.
        List<String> originalIds = new ArrayList<>(eventIdMap.keySet());
        List<String> newIds = new ArrayList<>(eventIdMap.values());
        Collections.sort(originalIds);
        Collections.sort(newIds);
        for (int i = 0; i < originalIds.size(); i++) eventIdMap.put(originalIds.get(i), newIds.get(i));

        // Migrate before the restored issuer seat exists. A backup does not choose a new default.
        lastSelfName();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            saveTrip(trip);
            saveSeat(db, trip, grant);
            for (Event old : backup.events) {
                String newId = eventIdMap.get(old.id);
                JSONObject data = new JSONObject(old.data.toString());
                if ("member_policy".equals(old.kind)) {
                    String target = data.getString("target");
                    data.put("target", memberMap.getOrDefault(target, target));
                    if (data.has("firstId")) {
                        String first = data.getString("firstId");
                        data.put("firstId", eventIdMap.getOrDefault(first, first));
                    }
                    if (data.has("excluded")) data.put("excluded", remapBackupIds(data.getJSONArray("excluded"), eventIdMap));
                }
                remapBackupMembers("edit".equals(old.kind) ? data.getJSONObject("record") : data, memberMap);
                if (("edit".equals(old.kind) || "delete".equals(old.kind)) && data.has("target")) {
                    String target = data.optString("target");
                    if (eventIdMap.containsKey(target)) data.put("target", eventIdMap.get(target));
                }
                if ("edit".equals(old.kind)) {
                    JSONArray parents = data.optJSONArray("parents");
                    if (parents != null) data.put("parents", remapBackupIds(parents, eventIdMap));
                    JSONObject oldParents = data.optJSONObject("parents");
                    if (oldParents != null) {
                        for (String part : new String[]{"financial", "note"}) {
                            JSONArray arr = oldParents.optJSONArray(part);
                            if (arr != null) oldParents.put(part, remapBackupIds(arr, eventIdMap));
                        }
                    }
                }
                Event remappedEvent = new Event(newId, newTripId, old.kind, old.at, data);
                writeEvent(db, trip, remappedEvent, WriteMode.LOCAL, null, 0);
            }
            for (Map.Entry<String, LedgerBackup.ParsedReceipt> entry : backup.receipts.entrySet()) {
                String newEventId = eventIdMap.get(entry.getKey());
                if (newEventId == null) continue;
                LedgerBackup.ParsedReceipt r = entry.getValue();
                receipts.restoreImported(db, newTripId, newEventId, r.entry, r.photo);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return getTrip(newTripId);
    }

    private static void remapBackupMembers(JSONObject data, Map<String, String> memberMap) throws JSONException {
        for (String field : new String[]{"person", "payer", "from", "to"}) {
            if (data.has(field)) {
                String member = data.getString(field);
                data.put(field, memberMap.getOrDefault(member, member));
            }
        }
        if ("shared".equals(data.optString("mode")) || data.has("splitOrder")) {
            JSONArray order = data.optJSONArray("splitOrder");
            if (order != null) {
                data.put("splitOrder", remapBackupIds(order, memberMap));
            } else {
                JSONArray original = new JSONArray();
                for (int i = 1; i <= Team.MAX_DEVICES; i++) {
                    String key = "m" + i;
                    if (memberMap.containsKey(key)) original.put(memberMap.get(key));
                }
                if (original.length() == memberMap.size() && !original.optString(0).equals("m1"))
                    data.put("splitOrder", original);
            }
        }
        JSONObject payments = data.optJSONObject("payments");
        if (payments != null) data.put("payments", remapBackupMemberKeys(payments, memberMap));
        JSONObject shares = data.optJSONObject("shares");
        if (shares != null) {
            JSONObject remapped = new JSONObject();
            java.util.Iterator<String> keys = shares.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = shares.get(key);
                // Multi-currency shares have currency keys with a member map beneath each.
                if (value instanceof JSONObject) remapped.put(key, remapBackupMemberKeys((JSONObject) value, memberMap));
                else remapped.put(memberMap.getOrDefault(key, key), value);
            }
            data.put("shares", remapped);
        }
    }

    private static JSONObject remapBackupMemberKeys(JSONObject values, Map<String, String> memberMap) throws JSONException {
        JSONObject remapped = new JSONObject();
        java.util.Iterator<String> keys = values.keys();
        while (keys.hasNext()) {
            String member = keys.next();
            remapped.put(memberMap.getOrDefault(member, member), values.get(member));
        }
        return remapped;
    }

    private static JSONArray remapBackupIds(JSONArray ids, Map<String, String> eventIdMap) throws JSONException {
        JSONArray remapped = new JSONArray();
        for (int i = 0; i < ids.length(); i++) {
            String id = ids.getString(i);
            remapped.put(eventIdMap.getOrDefault(id, id));
        }
        return remapped;
    }

    private String teamInvite(Trip current, String ticket) throws JSONException {
        JSONObject value = new JSONObject().put("team", current.team.json()).put("name", current.name)
                .put("secret", current.secret);
        String self = PeerIdentity.deviceId(context);
        if (!self.equals(current.team.issuer)) value.put("inviter", self);
        if (current.removed != 0) value.put("removed", current.removed);
        if (!current.team.joinedAt.isEmpty()) value.put("joinedAt", new JSONObject(current.team.joinedAt));
        if (ticket.isEmpty()) {
            JSONObject reserved = new JSONObject();
            for (int i = 0; i < current.people(); i++) {
                String name = reservedSeatName(current, i);
                if (!name.isEmpty()) reserved.put(current.member(i), name);
            }
            if (reserved.length() != 0) value.put("reserved", reserved);
        } else value.put("growth", ticket);
        String prefix = current.team.openSeats ? Team.OPEN_INVITE_PREFIX : Team.INVITE_PREFIX;
        return prefix + Team.encode(value.toString().getBytes(StandardCharsets.UTF_8));
    }

    // Signed rosters are validated on import. QR metadata is used for preview only.
    private static Team expandedTeam(Team base, JSONObject roster) throws JSONException {
        JSONObject joined = roster == null ? null : roster.optJSONObject("joinedAt");
        if (joined == null) return base;
        Map<String, Long> members = new LinkedHashMap<>();
        for (java.util.Iterator<String> keys = joined.keys(); keys.hasNext();) {
            String id = keys.next();
            members.put(id, LedgerRules.exactLong(joined, id));
        }
        return base.expanded(members);
    }

    private Trip readTrip(Cursor c) {
        try {
            Team team = c.getString(6).isEmpty() ? null : Team.parse(new JSONObject(c.getString(6)));
            String id = c.getString(0);
            JSONObject roster = team == null ? null : TeamAllocation.read(getReadableDatabase(), id);
            team = expandedTeam(team, roster);
            Map<String, String> names = new HashMap<>();
            if (team != null) {
                JSONArray seats = teamSeats(team.tripId);
                for (int i = 0; i < seats.length(); i++) {
                    JSONObject seat = seats.getJSONObject(i);
                    String member = seat.getString("member");
                    int index = team.index(member);
                    if (index >= 0) names.put(member, team.openSeats ? seat.getString("name") : team.names.get(index));
                }
            }
            String secret = team == null ? c.getString(4) : TripSecrets.unwrap(id, c.getString(4));
            String ticket = team != null && team.openSeats && c.getString(5).isEmpty()
                    ? context.getSharedPreferences("team_routes", Context.MODE_PRIVATE).getString("growth:" + id, "") : "";
            return new Trip(id, c.getString(1), c.getString(2), c.getString(3), secret, c.getString(5),
                    team, c.getString(7), names, TeamRoster.managed(roster) ? roster.getInt("removed") : 0, ticket);
        } catch (JSONException e) { throw new IllegalStateException("本机小队资料损坏", e); }
    }

    private TripRates storedRates(String tripId) {
        List<Event> history = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,at,data FROM events WHERE trip_id=? AND kind=?",
                new String[]{tripId, TripRates.KIND})) {
            while (c.moveToNext()) history.add(new Event(c.getString(0), tripId, TripRates.KIND,
                    c.getLong(1), new JSONObject(c.getString(2))));
        } catch (JSONException failure) { throw new IllegalStateException("无法读取旅行汇率", failure); }
        return TripRates.current(history);
    }

    synchronized TripRates saveRates(String tripId, TripRates expected, String base, Map<String, String> quotes) {
        TripRates before = storedRates(tripId);
        try {
            JSONObject payload = TripRates.payload(base, quotes, Math.max(1L, before.revision + 1));
            TripRates next = TripRates.decode("", payload);
            // Applying even an unchanged legacy quote promotes it above all other automatic migrations.
            if (before.revision >= 1 && next.base.equals(before.base) && next.quotes.equals(before.quotes))
                return before;
            if (!expected.id.equals(before.id))
                throw new IllegalStateException("同伴已调整汇率，请重新打开报告核对");
            Event event = add(tripId, TripRates.KIND, payload);
            return TripRates.decode(event.id, payload);
        } catch (JSONException error) { throw new IllegalStateException("无法保存旅行汇率", error); }
    }

    // Pre-journal custom quotes have lower priority than every explicitly applied team rate.
    synchronized boolean migrateLocalRates(android.content.SharedPreferences prefs) {
        // The old base was global, but each trip kept its own quotes. A later save in a different
        // trip must not hide the only set saved for this one. Never mix quotes across bases.
        String preferred = LedgerCurrencyRates.baseCurrency(prefs);
        Map<String, Set<String>> legacy = new HashMap<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith("rates:") || !(entry.getValue() instanceof String)) continue;
            int separator = key.lastIndexOf(':');
            if (separator <= "rates:".length()) continue;
            String code = key.substring(separator + 1);
            if (code.isEmpty() || !code.equals(CurrencyHistory.valid(code))) continue;
            String tripId = key.substring("rates:".length(), separator);
            legacy.computeIfAbsent(tripId, ignored -> new HashSet<>()).add(code);
        }
        boolean changed = false;
        for (Map.Entry<String, Set<String>> entry : legacy.entrySet()) {
            Set<String> bases = entry.getValue();
            // No timestamps were recorded. Preserve ambiguous old preferences rather than guessing.
            if (!bases.contains(preferred) && bases.size() != 1) continue;
            String base = bases.contains(preferred) ? preferred : bases.iterator().next();
            Trip trip = getTrip(entry.getKey());
            if (trip == null || !teamReady(trip) || storedRates(trip.id) != TripRates.EMPTY) continue;
            String key = LedgerCurrencyRates.ratesKey(trip.id, base);
            Map<String, String> quotes = LedgerCurrencyRates.savedQuotes(prefs, trip.id, base);
            add(trip.id, TripRates.KIND, TripRates.payload(base, quotes, 0L));
            changed = true;
            prefs.edit().remove(key).apply();
        }
        return changed;
    }

    // Check the immutable journal, including edits and removed rows, since peers replay all of it.
    synchronized boolean hasConsumptionTime(String tripId) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT 1 FROM events WHERE trip_id=? AND kind IN ('expense','edit') AND instr(data,?)>0 LIMIT 1",
                new String[]{tripId, "\"" + ExpenseTime.TIME + "\":"})) {
            return cursor.moveToFirst();
        }
    }

    // The default start is part of the signed join itself. It must already apply while the
    // journal is in flight. An explicit change in the journal supersedes this projection.
    private static void addJoinDefaults(Trip trip, List<Event> history) throws JSONException {
        if (trip == null || trip.team == null || trip.team.joinedAt.isEmpty()) return;
        Set<String> configured = new HashSet<>();
        for (Event event : history) if ("member_policy".equals(event.kind))
            configured.add(event.data.getString("target"));
        for (Map.Entry<String, Long> join : trip.team.joinedAt.entrySet()) {
            String member = join.getKey();
            if (configured.contains(member)) continue;
            String stable = "tourtab-join:" + trip.id + ":" + member;
            String id = UUID.nameUUIDFromBytes(stable.getBytes(StandardCharsets.UTF_8)).toString();
            history.add(new Event(id, trip.id, "member_policy", join.getValue(), new JSONObject()
                    .put("target", member).put("mode", "after_join").put("effectiveAt", join.getValue())
                    .put("memberName", trip.nameOf(member))));
        }
    }

    private Map<String, LedgerTotals.MemberPolicy> storedPolicies(String tripId) throws JSONException {
        List<Event> history = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,at,data FROM events WHERE trip_id=? AND kind='member_policy'", new String[]{tripId})) {
            while (c.moveToNext()) history.add(new Event(c.getString(0), tripId, "member_policy",
                    c.getLong(1), new JSONObject(c.getString(2))));
        }
        Trip current = getTrip(tripId);
        addJoinDefaults(current, history);
        Map<String, LedgerTotals.MemberPolicy> result = LedgerTotals.extractPolicies(history);
        if (current != null && current.removed != 0) result.keySet().removeIf(id -> current.indexOf(id) < 0);
        return result;
    }

    synchronized boolean hasOwnPolicy(Trip trip) throws JSONException {
        return storedPolicies(trip.id).containsKey(trip.localPerson);
    }

    synchronized LedgerTotals.MemberPolicy memberPolicy(Trip trip, String member) throws JSONException {
        return storedPolicies(trip.id).get(member);
    }

    synchronized void setMemberPaused(Trip trip, String member, LedgerTotals.MemberPolicy expected,
                                      boolean paused) throws JSONException {
        if (trip.team == null || trip.people() < 2 || trip.indexOf(member) < 0)
            throw new IllegalArgumentException("请选择小队成员");
        JSONObject payload = new JSONObject().put("target", member).put("memberName", trip.nameOf(member))
                .put("mode", expected == null ? "all_history" : expected.mode)
                .put("effectiveAt", expected == null ? 0L : expected.effectiveAt);
        if (expected != null) {
            if (!expected.firstId.isEmpty()) payload.put("firstId", expected.firstId);
            payload.put("excluded", new JSONArray(new java.util.TreeSet<>(expected.excluded)));
        }
        saveMemberPolicy(trip, expected, payload, paused);
    }

    synchronized void saveMemberPolicy(Trip trip, LedgerTotals.MemberPolicy expected, JSONObject payload)
            throws JSONException {
        saveMemberPolicy(trip, expected, payload, null);
    }

    private void saveMemberPolicy(Trip trip, LedgerTotals.MemberPolicy expected, JSONObject payload, Boolean paused)
            throws JSONException {
        Trip current = getTrip(trip.id);
        if (current == null || current.team == null || !current.team.fingerprint.equals(trip.team.fingerprint)
                || !teamReady(current)) throw new IllegalStateException("小队已更新，请重新选择成员");
        String target = payload.getString("target");
        Map<String, LedgerTotals.MemberPolicy> policies = storedPolicies(trip.id);
        LedgerTotals.MemberPolicy old = policies.get(target);
        if (old == null ? expected != null : expected == null || !old.eventId.equals(expected.eventId))
            throw new IllegalStateException("分摊规则已更新，请重新打开后核对");
        if (paused != null && paused == (old != null && old.paused())) return;
        // A revision may follow a fast peer's clock. Evaluate participation against the local
        // boundary instead, including bills booked now for consumption on a later day.
        long edge = localLedgerTime(true);
        long at = edge;
        if (old != null) at = Math.max(at, Math.addExact(old.at, 1L));
        List<Long> pauses = old == null ? new ArrayList<>() : new ArrayList<>(old.pauses);
        if (paused != null) {
            while (!pauses.isEmpty() && pauses.get(pauses.size() - 1) >= edge) pauses.remove(pauses.size() - 1);
            if ((pauses.size() % 2 == 1) != paused) pauses.add(edge);
        }
        // Each policy is a complete snapshot. Editing the join point or clearing individual
        // exceptions is independent of leaving and returning, including after backup restore.
        JSONObject saved = new JSONObject(payload.toString());
        if (!pauses.isEmpty() || paused != null) saved.put("pauses", new JSONArray(pauses));
        else saved.remove("pauses");
        Event event = new Event(UUID.randomUUID().toString(), trip.id, "member_policy", at, saved);
        policies.putAll(LedgerTotals.extractPolicies(java.util.Collections.singletonList(event)));
        boolean defersActiveSeat = paused == null && current.seatNames.containsKey(target)
                && (old == null || old.activeAt(edge)) && !policies.get(target).activeAt(edge);
        if (Boolean.TRUE.equals(paused) || defersActiveSeat) {
            boolean remaining = false;
            for (String member : current.seatNames.keySet()) {
                LedgerTotals.MemberPolicy rule = policies.get(member);
                if (rule == null || rule.activeAt(edge)) {
                    remaining = true;
                    break;
                }
            }
            if (!remaining) throw new IllegalArgumentException("请至少保留一名已登记的成员参与共同分摊");
        }
        // A late historical record without a participant is settled at cost. It must
        // not prevent a return today. Join-point edits still validate the full history.
        if (paused == null) requireParticipants(current, policies, edge, null);
        if (!writeEvent(getWritableDatabase(), current, event, WriteMode.LOCAL, null, 0))
            throw new IllegalStateException("未能保存分摊规则，请重试");
    }

    private void requireParticipants(Trip current, Map<String, LedgerTotals.MemberPolicy> policies, long edge,
                                     List<Event> projectedEvents) {
        // A restored participant can be the new organizer and still have an earlier exclusion.
        if (policies.size() == current.people()) {
            boolean active = false;
            for (LedgerTotals.MemberPolicy rule : policies.values()) if (rule.activeAt(edge)) active = true;
            if (!active) throw new IllegalArgumentException("请至少保留一名当前参与平摊的成员");
            int empty = 0;
            List<Event> history = projectedEvents != null ? projectedEvents : projected(current, events(current.id));
            for (Event expense : LedgerRevisions.visibleRecords(history)) {
                if (!"expense".equals(expense.kind) || !"shared".equals(expense.data.optString("mode"))) continue;
                boolean included = false;
                for (LedgerTotals.MemberPolicy rule : policies.values()) {
                    if (rule.participates(expense)) { included = true; break; }
                }
                if (!included) empty++;
            }
            if (empty > 0) throw new IllegalArgumentException("有 " + empty + " 笔共同支出无人承担，请保留一名参与者");
        }
    }

    // Only order same-clock local saves. Never lift a new timestamp to a future
    // expense or policy received from another device, including after a clock reset.
    private long lastWallTime, lastLocalTime;
    private long localLedgerTime(boolean boundary) {
        long now = System.currentTimeMillis();
        if (now < lastWallTime) lastLocalTime = 0;
        lastWallTime = now;
        lastLocalTime = Math.max(now, boundary ? lastLocalTime + 1 : lastLocalTime);
        return lastLocalTime;
    }

    synchronized Event add(String tripId, String kind, JSONObject data) {
        Trip trip = getTrip(tripId);
        if (trip == null) throw new IllegalArgumentException("旅行不存在");
        if ("delete".equals(kind)) {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                Event event = appendLocal(db, trip, kind, data);
                db.setTransactionSuccessful();
                return event;
            } finally { db.endTransaction(); }
        }
        return appendLocal(getWritableDatabase(), trip, kind, data);
    }

    synchronized Event addExpense(String tripId, JSONObject data, ReceiptImage receipt) {
        if (receipt == null) return add(tripId, "expense", data);
        Trip trip = getTrip(tripId);
        if (trip == null) throw new IllegalArgumentException("旅行不存在");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Event event = appendLocal(db, trip, "expense", data);
            receipts.change(db, tripId, event.id, receipt);
            db.setTransactionSuccessful();
            return event;
        } finally { db.endTransaction(); }
    }

    private Event appendLocal(SQLiteDatabase db, Trip trip, String kind, JSONObject data) {
        if (!teamReady(trip)) throw new IllegalArgumentException("请完成首次设备登记");
        long at = trip.team != null && "expense".equals(kind) ? localLedgerTime(false) : System.currentTimeMillis();
        Event event = new Event(UUID.randomUUID().toString(), trip.id, kind, at, data);
        try {
            if (!writeEvent(db, trip, event, WriteMode.LOCAL, null, 0))
                throw new IllegalStateException("流水未保存，请重试");
            return event;
        } catch (JSONException error) { throw new IllegalArgumentException(error.getMessage(), error); }
    }

    synchronized void edit(Event original, JSONObject data) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Trip trip = getTrip(original.tripId);
            if (trip == null || !teamReady(trip)) throw new IllegalStateException("这趟旅行暂时无法编辑");
            List<StoredEvent> rows = new ArrayList<>();
            try (Cursor cursor = db.rawQuery("SELECT id,kind,at,data,rowid FROM events WHERE trip_id=? AND id=? " +
                    "UNION ALL SELECT id,kind,at,data,rowid FROM events WHERE trip_id=? AND target_id=?",
                    new String[]{original.tripId, original.id, original.tripId, original.id})) {
                while (cursor.moveToNext()) rows.add(new StoredEvent(cursor.getString(0), cursor.getString(1),
                        cursor.getLong(2), cursor.getString(3), cursor.getLong(4)));
            }
            List<Event> events = project(trip, decodeEvents(original.tripId, rows));
            LedgerRevisions revisions = new LedgerRevisions(events);
            Event base = null;
            for (Event event : events) if (event.id.equals(original.id)) { base = event; break; }
            LedgerRevisions.Resolution resolution = base == null ? null : revisions.resolve(base);
            if (resolution == null) throw new IllegalStateException("这笔记录已删除");
            Event current = resolution.current();
            if (current.localRow != original.localRow)
                throw new IllegalStateException("这笔记录已更新，请关闭后重新打开");
            int parts = 0;
            if (!current.financialOptions.isEmpty() || !PeerWire.canonical(LedgerRevisions.financial(current.data))
                    .equals(PeerWire.canonical(LedgerRevisions.financial(data)))) parts |= LedgerRevisions.FINANCIAL;
            if ("expense".equals(base.kind) && (!current.noteOptions.isEmpty() ||
                    !current.data.optString("note").equals(data.optString("note")))) parts |= LedgerRevisions.NOTE;
            if (parts != 0) {
                JSONObject payload = new JSONObject().put("target", base.id).put("kind", base.kind)
                        .put("revision", Math.addExact(resolution.revision, 1)).put("record", data)
                        .put("parts", parts).put("parents", resolution.parents(parts));
                appendLocal(db, trip, "edit", payload);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private enum WriteMode { LOCAL, STRICT, IMPORT }

    private boolean writeEvent(SQLiteDatabase db, Trip trip, Event event, WriteMode mode,
                               String sourceEpoch, long sourceSequence) throws JSONException {
        if (!trip.id.equals(event.tripId)) {
            if (mode != WriteMode.IMPORT) throw new JSONException("流水旅行不一致");
            return false;
        }
        normalizeEventData(event.kind, event.data);
        Trip validation = mode == WriteMode.LOCAL || trip.removed == 0 ? trip : trip.withRemoved(0);
        if (((mode != WriteMode.LOCAL || trip.team != null) && !LedgerRules.validEvent(validation, event)) ||
                (mode == WriteMode.STRICT && !PeerIdentity.valid(event.id))) {
            if (mode != WriteMode.IMPORT) throw new JSONException("流水格式无效");
            return false;
        }
        if (mode == WriteMode.STRICT && alreadyStored(db, event)) return false;
        if (trip.removed != 0) {
            Event copy = new Event(event.id, trip.id, event.kind, event.at, new JSONObject(event.data.toString()));
            project(trip, new ArrayList<>(Collections.singletonList(copy)));
        }
        ContentValues values = new ContentValues();
        values.put("id", event.id);
        values.put("trip_id", event.tripId);
        values.put("kind", event.kind);
        values.put("at", event.at);
        values.put("data", event.data.toString());
        if ("edit".equals(event.kind) || "delete".equals(event.kind))
            values.put("target_id", event.data.optString("target"));
        if (sourceEpoch != null) {
            values.put("source_epoch", sourceEpoch);
            values.put("source_seq", sourceSequence);
        }
        boolean inserted = db.insertWithOnConflict("events", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1;
        if (!inserted && mode == WriteMode.STRICT) throw new JSONException("流水批次未完整保存");
        if (inserted && "delete".equals(event.kind))
            LedgerReceipts.deleteForExpense(db, trip.id, event.data.optString("target"));
        return inserted;
    }

    private static boolean alreadyStored(SQLiteDatabase db, Event event) throws JSONException {
        try (Cursor existing = db.rawQuery("SELECT trip_id,kind,at,data FROM events WHERE id=?", new String[]{event.id})) {
            if (!existing.moveToFirst()) return false;
            JSONObject data = new JSONObject(existing.getString(3));
            normalizeEventData(existing.getString(1), data);
            if (!event.tripId.equals(existing.getString(0)) || !event.kind.equals(existing.getString(1)) ||
                    event.at != existing.getLong(2) || !PeerWire.canonical(event.data).equals(PeerWire.canonical(data)))
                throw new JSONException("发现同 ID 的冲突流水，已保留原账目");
            return true;
        } catch (JSONException error) { throw error; }
        catch (Exception error) { throw new JSONException("流水校验失败"); }
    }

    synchronized int merge(String tripId, JSONArray incoming) throws JSONException {
        return mergeInternal(tripId, incoming, false);
    }

    synchronized int mergeStrict(String tripId, JSONArray incoming) throws Exception {
        return mergeInternal(tripId, incoming, true);
    }

    private int mergeInternal(String tripId, JSONArray incoming, boolean strict) throws JSONException {
        Trip trip = getTrip(tripId);
        if (trip == null) return 0;
        if (!teamReady(trip)) throw new JSONException("请先完成小队设备登记");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            int inserted = mergeRows(db, trip, incoming, strict, null, null);
            db.setTransactionSuccessful();
            return inserted;
        } finally { db.endTransaction(); }
    }

    private int mergeRows(SQLiteDatabase db, Trip trip, JSONArray incoming, boolean strict,
                          String sourceEpoch, List<Long> sourceSequences) throws JSONException {
        int inserted = 0;
        WriteMode mode = strict ? WriteMode.STRICT : WriteMode.IMPORT;
        for (int i = 0; i < incoming.length(); i++) {
            Event event = Event.from(incoming.getJSONObject(i));
            if (writeEvent(db, trip, event, mode, sourceEpoch, sourceSequences == null ? 0 : sourceSequences.get(i))) inserted++;
        }
        return inserted;
    }

    JSONArray eventsJson(String tripId) throws JSONException {
        JSONArray result = new JSONArray();
        for (Event event : events(tripId)) result.put(event.json());
        return result;
    }

    List<Event> events(String tripId) {
        return decodeEvents(tripId, readEvents(tripId, false));
    }

    List<Event> visibleExchanges(String tripId) {
        return LedgerRevisions.visibleRecords(exchangesAndDeletes(tripId));
    }

    List<Event> exchangesAndDeletes(String tripId) {
        return decodeEvents(tripId, readEvents(tripId, true));
    }

    /** Copy SQLite rows while holding the store lock; JSON decoding and hashing run outside it. */
    private synchronized List<StoredEvent> readEvents(String tripId, boolean exchangeOnly) {
        List<StoredEvent> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,kind,at,data,rowid FROM events WHERE trip_id=?" +
                        (exchangeOnly ? " AND kind IN ('exchange','delete','edit')" : "") + " ORDER BY at,id",
                new String[]{tripId})) {
            while (c.moveToNext()) result.add(new StoredEvent(c.getString(0), c.getString(1), c.getLong(2),
                    c.getString(3), c.getLong(4)));
        }
        return result;
    }

    private static final class StoredEvent {
        final String id, kind, data;
        final long at, row;
        StoredEvent(String id, String kind, long at, String data, long row) {
            this.id = id; this.kind = kind; this.at = at; this.data = data; this.row = row;
        }
    }

    private static List<Event> decodeEvents(String tripId, List<StoredEvent> rows) {
        List<Event> events = new ArrayList<>(rows.size());
        for (StoredEvent row : rows) {
            try { events.add(new Event(row.id, tripId, row.kind, row.at, new JSONObject(row.data), row.row)); }
            catch (JSONException error) {
                // A damaged row must not silently vanish from totals or be acknowledged to a peer.
                throw new IllegalStateException("本机流水无法读取，请保留账本后重试", error);
            }
        }
        return events;
    }

    Map<String, Long> recentCurrencyCodes(String tripId, Set<String> excluded, int limit) {
        Map<String, Long> codes = new LinkedHashMap<>();
        List<Event> visible = LedgerRevisions.visibleRecords(events(tripId));
        for (int i = visible.size() - 1; i >= 0 && codes.size() < limit; i--) {
            Event event = visible.get(i);
            if ("exchange".equals(event.kind)) {
                addCurrencyCode(codes, excluded, event.data.optString("toCurrency"), event.at);
                if (codes.size() < limit) addCurrencyCode(codes, excluded, event.data.optString("fromCurrency"), event.at);
            } else addCurrencyCode(codes, excluded, event.data.optString("currency"), event.at);
        }
        return codes;
    }

    private static void addCurrencyCode(Map<String, Long> codes, Set<String> excluded, String raw, long at) {
        String code;
        try { code = Money.code(raw); }
        catch (IllegalArgumentException ignored) { return; }
        if (!excluded.contains(code)) codes.putIfAbsent(code, at);
    }

    static final class Snapshot {
        final Trip trip;
        final List<Event> events;
        final List<LedgerReceipts.Entry> receipts;
        final SyncPoint syncPoint;

        Snapshot(Trip trip, List<Event> events) {
            this(trip, events, Collections.emptyList());
        }

        Snapshot(Trip trip, List<Event> events, List<LedgerReceipts.Entry> receipts) {
            this.trip = trip;
            this.events = Collections.unmodifiableList(events);
            this.receipts = Collections.unmodifiableList(receipts);
            long row = 0;
            String id = "";
            for (Event event : events) if (event.localRow > row) { row = event.localRow; id = event.id; }
            syncPoint = new SyncPoint(row, id);
        }

        Summary totals() { return LedgerTotals.calculate(trip != null && trip.team != null, events); }
    }

    Snapshot snapshot(String tripId) {
        return snapshot(tripId, false);
    }

    Snapshot snapshotWithReceipts(String tripId) {
        return snapshot(tripId, true);
    }

    private Snapshot snapshot(String tripId, boolean includeReceipts) {
        Trip trip;
        List<StoredEvent> rows;
        List<LedgerReceipts.Entry> attachments;
        synchronized (this) {
            trip = getTrip(tripId);
            rows = readEvents(tripId, false);
            attachments = includeReceipts ? receipts.list(tripId) : Collections.emptyList();
        }
        return new Snapshot(trip, projected(trip, decodeEvents(tripId, rows)), attachments);
    }

    synchronized Snapshot wireSnapshot(String id) {
        return new Snapshot(getTrip(id), events(id));
    }

    Summary summary(String tripId) {
        return snapshot(tripId).totals();
    }
}
