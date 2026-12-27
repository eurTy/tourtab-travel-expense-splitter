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

        Trip(String id, String name, String personA, String personB, String secret, String localPerson) {
            this(id, name, personA, personB, secret, localPerson, null);
        }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson, Team team) {
            this(id, name, personA, personB, secret, localPerson, team, "", Collections.emptyMap());
        }

        Trip(String id, String name, String personA, String personB, String secret, String localPerson,
             Team team, String joinName, Map<String, String> seatNames) {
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

        int people() { return team == null ? 2 : team.size(); }
        Trip withKey(String key) { return new Trip(id, name, personA, personB, key, localPerson, team, joinName, seatNames); }
        String member(int index) { return team == null ? (index == 0 ? "a" : "b") : team.member(index); }
        int indexOf(String person) { return team == null ? ("a".equals(person) ? 0 : "b".equals(person) ? 1 : -1) : team.index(person); }
        String nameOf(String person) {
            int index = indexOf(person);
            if (index < 0) return "".equals(person) && !joinName.isEmpty() ? joinName : "未知成员";
            return team == null ? (index == 0 ? personA : personB) : seatNames.getOrDefault(person, team.names.get(index));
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
                            trip.localPerson.isEmpty() && trip.joinName.equals(grant.getString("name"))));
        } catch (JSONException e) { return false; }
    }

    synchronized int teamSeatCount(String tripId) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM team_seats WHERE trip_id=?", new String[]{tripId})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    synchronized boolean seatReleased(Trip trip) {
        return trip != null && trip.team != null &&
                TeamAllocation.released(getReadableDatabase(), trip.id, PeerIdentity.deviceId(context));
    }

    synchronized String reservedSeatName(Trip trip, int slot) {
        if (trip == null || trip.team == null || !trip.team.openSeats || slot <= 0 || slot >= trip.people()) return "";
        String name = TeamAllocation.reservations(getReadableDatabase(), trip.id, trip.people())[slot];
        return name == null ? "" : name;
    }

    synchronized JSONObject allocation(Trip trip) throws JSONException {
        return TeamAllocation.read(getReadableDatabase(), trip.id);
    }

    /** Apply only issuer-signed changes. An older/offline peer can never undo a release. */
    synchronized boolean acceptAllocation(Trip trip, JSONObject snapshot) throws Exception {
        if (snapshot == null || trip.team.issuer.equals(PeerIdentity.deviceId(context))) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            JSONObject saved = allocation(trip);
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
            int inserted = mergeRows(db, trip, events, true, remoteEpoch, sourceSequences);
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
        if (!trip.team.issuer.equals(issuer.deviceId) || !trip.team.issuerKey.equals(issuer.key))
            throw new IllegalStateException("首次登记需与建队设备连通");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (TeamAllocation.released(db, trip.id, device))
                throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.RELEASED);
            JSONObject existing = seat(trip.id, device);
            JSONObject grant = issueSeat(trip, issuer, device, key, member, requestedName, existing);
            JSONObject previous = allocation(trip);
            if (existing == null && previous != null)
                TeamAllocation.write(db, trip.id, TeamAllocation.sign(trip.team, issuer, previous, teamSeats(trip.id)));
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
            trip.team.verifyGrant(existing, device, key, member);
            return existing;
        }
        int slot = trip.indexOf(member);
        if (teamSeatCount(trip.id) >= trip.people()) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.TEAM_FULL);
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM team_seats WHERE trip_id=? AND seat=?",
                new String[]{trip.id, Integer.toString(slot)})) {
            if (c.moveToFirst()) throw new TeamProtocol.Admission("这个名字已登记在另一台设备");
        }
        JSONObject grant = trip.team.grant(issuer, device, key, member, slot);
        saveSeat(getWritableDatabase(), trip, grant);
        return grant;
    }

    private JSONObject enrollOpen(Trip trip, Team.Identity issuer, String device, String key,
                                  String requestedName, JSONObject existing) throws Exception {
        String name = Team.displayName(requestedName);
        if (existing != null) {
            trip.team.verifyGrant(existing, device, key, existing.getString("member"));
            if (!name.equals(existing.getString("name"))) throw new TeamProtocol.Admission("本机已登记为「" + existing.getString("name") + "」");
            return existing;
        }
        JSONArray seats = teamSeats(trip.id);
        if (seats.length() >= trip.people()) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.TEAM_FULL);
        boolean[] occupied = new boolean[trip.people()];
        for (int i = 0; i < seats.length(); i++) {
            JSONObject seat = seats.getJSONObject(i);
            if (name.equalsIgnoreCase(seat.getString("name")))
                throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.NAME_IN_USE);
            occupied[seat.getInt("seat")] = true;
        }
        String[] reserved = TeamAllocation.reservations(getReadableDatabase(), trip.id, occupied.length);
        int slot = -1;
        for (int i = 1; i < occupied.length; i++) {
            if (occupied[i]) continue;
            if (name.equalsIgnoreCase(reserved[i])) {
                slot = i;
                break;
            }
            if (reserved[i] == null && slot < 0) slot = i;
        }
        if (slot < 0) throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.ORIGINAL_NAME_REQUIRED);
        JSONObject grant = trip.team.grant(issuer, device, key, trip.member(slot), slot, name);
        saveSeat(getWritableDatabase(), trip, grant);
        return grant;
    }

    synchronized void acceptSeat(Trip trip, JSONObject grant, String device, String key, String member) throws Exception {
        Trip current = getTrip(trip.id);
        if (current == null || current.team == null || !trip.team.fingerprint.equals(current.team.fingerprint))
            throw new IllegalStateException("小队已从本机移除");
        trip.team.verifyGrant(grant, device, key, member);
        if (!TeamAllocation.permits(allocation(trip), grant) ||
                TeamAllocation.released(getReadableDatabase(), trip.id, device))
            throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.RELEASED);
        boolean local = device.equals(PeerIdentity.deviceId(context));
        boolean assigning = local && current.team.openSeats && current.localPerson.isEmpty();
        if (assigning && !current.joinName.equals(grant.getString("name")))
            throw new TeamProtocol.Admission("登记名称与本机输入不一致");
        if (local && !assigning && !current.localPerson.equals(member))
            throw new IllegalArgumentException("本机登记姓名已更改");
        JSONObject existing = seat(trip.id, device);
        if (existing != null) {
            trip.team.verifyGrant(existing, device, key, member);
            if (existing.getInt("seat") != grant.getInt("seat")) throw new IllegalArgumentException("设备席位冲突");
            return;
        }
        // Only an explicit first-time enrollment can allocate a seat on the organizer.
        if (trip.team.issuer.equals(PeerIdentity.deviceId(context)))
            throw new TeamProtocol.Admission(TeamProtocol.Admission.Reason.RELEASED);
        SQLiteDatabase db = getWritableDatabase();
        if (!assigning) {
            saveSeat(db, trip, grant);
            if (local) rememberSelfName(current.team.openSeats ? grant.optString("name") : current.nameOf(member));
            return;
        }
        db.beginTransaction();
        try {
            saveSeat(db, trip, grant);
            ContentValues values = new ContentValues();
            values.put("local_person", member);
            db.update("trips", values, "id=?", new String[]{trip.id});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        rememberSelfName(current.joinName);
    }

    synchronized boolean acceptRoster(Trip trip, JSONArray roster) throws Exception {
        if (roster == null || trip.team.issuer.equals(PeerIdentity.deviceId(context))) return false;
        if (roster.length() > trip.people()) throw new IllegalArgumentException("小队人数超出预期");
        JSONObject snapshot = allocation(trip);
        if (!trip.team.openSeats && snapshot == null) return false;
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
        values.put("seat", grant.getInt("seat"));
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
        if (seatReleased(candidate)) throw new IllegalArgumentException(TeamProtocol.Admission.Reason.RELEASED.message);
        if (candidate.team != null && candidate.team.openSeats) return joinOpenTeam(candidate, localPerson);
        if (candidate.indexOf(localPerson) < 0)
            throw new IllegalArgumentException("请选择这台设备的使用者");
        Trip trip = new Trip(candidate.id, candidate.name, candidate.personA, candidate.personB,
                candidate.secret, localPerson, candidate.team);
        boolean registered = trip.team == null;
        if (trip.team != null) {
            String localDevice = PeerIdentity.deviceId(context);
            if (trip.team.member(0).equals(localPerson) && !trip.team.issuer.equals(localDevice))
                throw new IllegalArgumentException("请选择自己的名字，第一位是建队者");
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

    private Trip joinOpenTeam(Trip candidate, String requestedName) throws JSONException {
        String name = Team.displayName(requestedName);
        String device = PeerIdentity.deviceId(context);
        if (candidate.team.issuer.equals(device)) throw new IllegalArgumentException("本机是这趟旅行的组织者");
        if (name.equalsIgnoreCase(candidate.team.names.get(0))) throw new IllegalArgumentException("请使用与组织者不同的名字");
        Trip existing = getTrip(candidate.id);
        if (existing != null) {
            if (existing.team == null || !existing.team.fingerprint.equals(candidate.team.fingerprint) ||
                    !existing.secret.equals(candidate.secret)) throw new IllegalArgumentException("邀请与已有小队不一致");
            if (teamReady(existing)) {
                if (!existing.joinName.equals(name)) throw new IllegalArgumentException("本机已登记为「" + existing.joinName + "」");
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
            Team team = Team.parse(value.getJSONObject("team"));
            if (team.openSeats != prefix.equals(Team.OPEN_INVITE_PREFIX)) throw new IllegalArgumentException("小队邀请码版本无效");
            if (team.size() < 2) throw new IllegalArgumentException("单人旅行无需邀请码");
            String name = value.getString("name").trim(), secret = value.getString("secret");
            if (name.isEmpty() || name.length() > 80 || Team.decode(secret).length != 32)
                throw new IllegalArgumentException("小队邀请码无效");
            return new Trip(team.tripId, name, "", "", secret, team.member(1), team);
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

    synchronized String inviteCode(Trip trip) throws JSONException {
        if (trip.team != null) {
            if (trip.people() < 2) throw new IllegalArgumentException("单人旅行无需邀请码");
            JSONObject value = new JSONObject().put("team", trip.team.json()).put("name", trip.name).put("secret", trip.secret);
            String prefix = trip.team.openSeats ? Team.OPEN_INVITE_PREFIX : Team.INVITE_PREFIX;
            return prefix + Team.encode(value.toString().getBytes(StandardCharsets.UTF_8));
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
        if (trip == null || trip.team == null || seatIndex <= 0 || seatIndex >= trip.people() ||
                !trip.team.issuer.equals(PeerIdentity.deviceId(context))) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !teamReady(current) ||
                    !current.team.fingerprint.equals(trip.team.fingerprint)) return false;
            JSONObject grant;
            try (Cursor row = db.rawQuery("SELECT grant_json FROM team_seats WHERE trip_id=? AND seat=?",
                    new String[]{trip.id, Integer.toString(seatIndex)})) {
                if (!row.moveToFirst()) return false;
                grant = new JSONObject(row.getString(0));
            }
            TeamAllocation.retire(db, trip.id, grant);
            TeamAllocation.write(db, trip.id, TeamAllocation.sign(trip.team, Team.Identity.load(context),
                    allocation(trip), teamSeats(trip.id)));
            db.setTransactionSuccessful();
            return true;
        } catch (Exception error) {
            SyncLog.write(context, SyncLog.Event.SEAT_RELEASE, error);
            return false;
        } finally { db.endTransaction(); }
    }

    /** Removes an unregistered seat when no other teammate device has bound yet, rewriting shared expenses safely. */
    synchronized Trip removeEmptySeat(Trip trip, int seatIndex) throws Exception {
        if (trip == null || trip.team == null) throw new IllegalArgumentException("当前不是小队旅行");
        String self = PeerIdentity.deviceId(context);
        if (!trip.team.issuer.equals(self)) throw new IllegalArgumentException("仅建队设备可删除空席位");
        if (trip.people() <= 1 || seatIndex <= 0 || seatIndex >= trip.people())
            throw new IllegalArgumentException("无法删除该席位");
        Team.Identity identity = Team.Identity.load(context);
        Team newTeam;
        if (trip.team.openSeats) {
            newTeam = Team.open(trip.team.tripId, identity.deviceId, identity.key,
                    trip.team.names.get(0), trip.people() - 1);
        } else {
            List<String> remaining = new ArrayList<>(trip.team.names);
            remaining.remove(seatIndex);
            newTeam = new Team(trip.team.tripId, identity.deviceId, identity.key, remaining);
        }
        String localMember = newTeam.member(0);
        JSONObject newGrant = newTeam.grant(identity, identity.deviceId, identity.key,
                localMember, 0, newTeam.names.get(0));
        Trip updatedTrip = new Trip(trip.id, trip.name, "", "", trip.secret, localMember,
                newTeam, trip.joinName, Collections.singletonMap(localMember, newTeam.names.get(0)));

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Trip current = getTrip(trip.id);
            if (current == null || current.team == null || !current.secret.equals(trip.secret) ||
                    !current.team.fingerprint.equals(trip.team.fingerprint) || !teamReady(current))
                throw new IllegalArgumentException("旅行已变更，请重新选择席位");
            JSONArray seats = teamSeats(trip.id);
            for (int i = 0; i < seats.length(); i++) {
                if (seats.getJSONObject(i).optInt("seat", -1) == seatIndex)
                    throw new IllegalArgumentException("该席位已绑定设备，请先释放席位");
            }
            if (seats.length() > 1) {
                throw new IllegalArgumentException("已有其他队友设备绑定，为避免同步中断暂不支持缩减总人数；如队友换机请释放其席位");
            }

            // Seat keys are positional. Removing m2 from [m1,m2,m3] renames m3 to m2.
            String removed = trip.member(seatIndex);
            Map<String, String> members = new LinkedHashMap<>();
            List<String> originalOrder = new ArrayList<>();
            for (int i = 0; i < trip.people(); i++) {
                originalOrder.add(trip.member(i));
                if (i != seatIndex) members.put(trip.member(i), newTeam.member(members.size()));
            }
            // Sync and backup replay the entire journal, including tombstoned and superseded versions.
            for (Event event : decodeEvents(trip.id, readEvents(trip.id, false))) {
                if ("member_policy".equals(event.kind)) {
                    String target = event.data.getString("target");
                    if (removed.equals(target)) {
                        db.delete("events", "id=?", new String[]{event.id});
                        continue;
                    }
                    String mapped = members.get(target);
                    if (mapped == null) throw new IllegalArgumentException("半途加入席位无效");
                    event.data.put("target", mapped);
                    if (event.data.has("memberName")) event.data.put("memberName", updatedTrip.nameOf(mapped));
                } else if ("edit".equals(event.kind)) {
                    rewriteEventForShrunkTeam(event.data.getString("kind"), event.data.getJSONObject("record"),
                            removed, members, originalOrder);
                } else {
                    rewriteEventForShrunkTeam(event.kind, event.data, removed, members, originalOrder);
                }
                if (!LedgerRules.validEvent(updatedTrip, event))
                    throw new IllegalArgumentException("存在无法安全调整的历史流水，已保留原席位");
                ContentValues cv = new ContentValues();
                cv.put("data", event.data.toString());
                cv.putNull("source_epoch");
                cv.putNull("source_seq");
                db.update("events", cv, "id=?", new String[]{event.id});
            }
            requireParticipants(updatedTrip, storedPolicies(trip.id), System.currentTimeMillis());
            ContentValues tripValues = new ContentValues();
            tripValues.put("team", newTeam.json().toString());
            tripValues.put("local_person", localMember);
            db.update("trips", tripValues, "id=?", new String[]{trip.id});
            db.delete("team_seats", "trip_id=?", new String[]{trip.id});
            // Shrinking creates a different team fingerprint and invalidates all old grants.
            db.delete("team_allocations", "trip_id=?", new String[]{trip.id});
            // Keep old installations retired and move reservations along with their ledger members.
            db.execSQL("UPDATE team_releases SET seat=CASE WHEN seat=? THEN -1 ELSE seat-1 END " +
                    "WHERE trip_id=? AND seat>=?", new Object[]{seatIndex, trip.id, seatIndex});
            saveSeat(db, updatedTrip, newGrant);
            db.delete("journal_cursors", "trip_id=?", new String[]{trip.id});
            db.delete("journal_epochs", "trip_id=?", new String[]{trip.id});
            db.delete("receipt_acks", "trip_id=?", new String[]{trip.id});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return updatedTrip;
    }

    private static void rewriteEventForShrunkTeam(String kind, JSONObject data, String removed,
                                                  Map<String, String> members, List<String> originalOrder)
            throws JSONException {
        String blocked = "该空席位关联历史流水（含已删除或已修改的记录），无法安全删除";
        switch (kind) {
            case "opening": case "topup": case "exchange":
                if (removed.equals(data.getString("person"))) throw new IllegalArgumentException(blocked);
                break;
            case "transfer":
                if (removed.equals(data.getString("from")) || removed.equals(data.getString("to")))
                    throw new IllegalArgumentException(blocked);
                break;
            case "expense":
                ExpensePayments payments = ExpensePayments.read(data);
                if (payments.entries().containsKey(removed)) throw new IllegalArgumentException(blocked);
                JSONObject shares = data.getJSONObject("shares");
                String mode = data.optString("mode");
                boolean shared = "shared".equals(mode) || mode.isEmpty();
                List<String> order = new ArrayList<>();
                if (shared || data.has("splitOrder")) {
                    for (String member : LedgerTotals.splitOrder(data.optJSONArray("splitOrder"), originalOrder))
                        if (!removed.equals(member)) order.add(member);
                    if (data.has("splitOrder")) data.put("splitOrder", new JSONArray(order));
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
                        removeZeroShare(shares.getJSONObject(currency), removed, blocked);
                } else {
                    removeZeroShare(shares, removed, blocked);
                }
                if (members.size() == 1) {
                    data.put("mode", "personal");
                    data.remove("splitOrder");
                }
                break;
            default:
                return;
        }
        remapBackupMembers(data, members);
    }

    private static void removeZeroShare(JSONObject shares, String removed, String blocked) throws JSONException {
        if (!shares.has(removed)) return;
        if (LedgerRules.exactLong(shares, removed) != 0) throw new IllegalArgumentException(blocked);
        shares.remove(removed);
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
                    Team team = Team.parse(new JSONObject(c.getString(1)));
                    JSONObject grant = new JSONObject(c.getString(2));
                    int seat = team.index(member);
                    if (seat < 0 || !team.tripId.equals(c.getString(5)) ||
                            !team.fingerprint.equals(grant.optString("team")) || !self.equals(grant.optString("device"))
                            || !member.equals(grant.optString("member")) || seat != grant.optInt("seat", -1)) continue;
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
                "UNION ALL SELECT trip_id,device_id,seat,NULL,name FROM team_releases WHERE seat>0) s " +
                "ON t.id=s.trip_id WHERE t.team<>'' ORDER BY t.created_at DESC,t.rowid DESC,s.grant_json IS NULL,s.seat";
        try (Cursor c = getReadableDatabase().rawQuery(sql, null)) {
            Team team = null;
            while (c.moveToNext()) {
                String tripId = c.getString(0), device = c.getString(4);
                int seat = c.getInt(5);
                try {
                    if (team == null || !tripId.equals(team.tripId))
                        team = Team.parse(new JSONObject(c.getString(3)));
                    if (!tripId.equals(team.tripId) || seat < 0 || seat >= team.size()) continue;
                    String name = c.getString(7);
                    if (!c.isNull(6)) {
                        JSONObject grant = new JSONObject(c.getString(6));
                        if (!team.fingerprint.equals(grant.optString("team")) ||
                                !device.equals(grant.optString("device")) || seat != grant.optInt("seat", -1)) continue;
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
                for (int i = 1; i <= memberMap.size(); i++) {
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

    private Trip readTrip(Cursor c) {
        try {
            Team team = c.getString(6).isEmpty() ? null : Team.parse(new JSONObject(c.getString(6)));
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
            String id = c.getString(0);
            String secret = team == null ? c.getString(4) : TripSecrets.unwrap(id, c.getString(4));
            return new Trip(id, c.getString(1), c.getString(2), c.getString(3), secret, c.getString(5),
                    team, c.getString(7), names);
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

    private Map<String, LedgerTotals.MemberPolicy> storedPolicies(String tripId) throws JSONException {
        List<Event> history = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,at,data FROM events WHERE trip_id=? AND kind='member_policy'", new String[]{tripId})) {
            while (c.moveToNext()) history.add(new Event(c.getString(0), tripId, "member_policy",
                    c.getLong(1), new JSONObject(c.getString(2))));
        }
        return LedgerTotals.extractPolicies(history);
    }

    synchronized boolean hasOwnPolicy(Trip trip) throws JSONException {
        return storedPolicies(trip.id).containsKey(trip.member(0));
    }

    synchronized LedgerTotals.MemberPolicy memberPolicy(Trip trip, String member) throws JSONException {
        return storedPolicies(trip.id).get(member);
    }

    synchronized void setMemberPaused(Trip trip, String member, LedgerTotals.MemberPolicy expected,
                                      boolean paused) throws JSONException {
        if (trip.team == null || trip.people() < 2 || trip.indexOf(member) < 0)
            throw new IllegalArgumentException("请选择小队成员");
        if (!trip.team.issuer.equals(PeerIdentity.deviceId(context)))
            throw new IllegalArgumentException("仅建队设备可调整成员参与状态");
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
        if (paused == null) requireParticipants(current, policies, edge);
        if (!writeEvent(getWritableDatabase(), current, event, WriteMode.LOCAL, null, 0))
            throw new IllegalStateException("未能保存分摊规则，请重试");
    }

    private void requireParticipants(Trip current, Map<String, LedgerTotals.MemberPolicy> policies, long edge) {
        // A restored participant can be the new organizer and still have an earlier exclusion.
        if (policies.size() == current.people()) {
            boolean active = false;
            for (LedgerTotals.MemberPolicy rule : policies.values()) if (rule.activeAt(edge)) active = true;
            if (!active) throw new IllegalArgumentException("请至少保留一名当前参与平摊的成员");
            int empty = 0;
            for (Event expense : LedgerRevisions.visibleRecords(events(current.id))) {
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
            List<Event> events = decodeEvents(original.tripId, rows);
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
        if (((mode != WriteMode.LOCAL || trip.team != null) && !LedgerRules.validEvent(trip, event)) ||
                (mode == WriteMode.STRICT && !PeerIdentity.valid(event.id))) {
            if (mode != WriteMode.IMPORT) throw new JSONException("流水格式无效");
            return false;
        }
        if (mode == WriteMode.STRICT && alreadyStored(db, event)) return false;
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
        return new Snapshot(trip, decodeEvents(tripId, rows), attachments);
    }

    Summary summary(String tripId) {
        return snapshot(tripId).totals();
    }
}
