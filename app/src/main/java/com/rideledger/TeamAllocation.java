package com.rideledger;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Storage for signed membership. Version one snapshots remain valid as the
 * starting point for existing trips. New changes are signed by active members.
 */
final class TeamAllocation {
    private static final String DOMAIN = "ride-ledger-team-allocation-1";

    private TeamAllocation() { }

    static void createTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS team_allocations (trip_id TEXT PRIMARY KEY, signed_json TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS team_releases (trip_id TEXT NOT NULL, device_id TEXT NOT NULL, " +
                "seat INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY(trip_id, device_id))");
    }

    static JSONObject read(SQLiteDatabase db, String trip) throws JSONException {
        try (Cursor row = db.rawQuery("SELECT signed_json FROM team_allocations WHERE trip_id=?", new String[]{trip})) {
            return row.moveToFirst() ? new JSONObject(row.getString(0)) : null;
        }
    }

    static void write(SQLiteDatabase db, String trip, JSONObject value) {
        ContentValues row = new ContentValues();
        row.put("trip_id", trip);
        row.put("signed_json", value.toString());
        db.replaceOrThrow("team_allocations", null, row);
    }

    static boolean released(SQLiteDatabase db, String trip, String device) {
        try (Cursor row = db.rawQuery("SELECT 1 FROM team_releases WHERE trip_id=? AND device_id=?",
                new String[]{trip, device})) {
            return row.moveToFirst();
        }
    }

    // Only the most recently bound name reserves a seat. Older aliases cannot take it back.
    static String[] reservations(SQLiteDatabase db, String trip, int size) {
        String[] names = new String[size];
        try (Cursor rows = db.rawQuery("SELECT r.seat,r.name FROM team_releases r WHERE r.trip_id=? " +
                "AND NOT EXISTS (SELECT 1 FROM team_seats s WHERE s.trip_id=r.trip_id AND s.seat=r.seat) " +
                "ORDER BY r.rowid DESC",
                new String[]{trip})) {
            while (rows.moveToNext()) {
                int seat = rows.getInt(0);
                if (seat >= 0 && seat < size && names[seat] == null) names[seat] = rows.getString(1);
            }
        }
        return names;
    }

    static void retire(SQLiteDatabase db, String trip, JSONObject grant) throws JSONException {
        String device = grant.getString("device");
        int seat = grant.getInt("seat");
        if (seat < 0) throw new IllegalArgumentException("设备席位无效");
        ContentValues row = new ContentValues();
        row.put("trip_id", trip);
        row.put("device_id", device);
        row.put("seat", seat);
        row.put("name", grant.optString("name"));
        db.replaceOrThrow("team_releases", null, row);
        String[] args = {trip, device};
        db.delete("team_seats", "trip_id=? AND device_id=?", args);
        db.delete("journal_cursors", "trip_id=? AND peer=?", args);
        db.delete("receipt_acks", "trip_id=? AND peer=?", args);
    }

    // Run inside the roster transaction after retiring old grants and before
    // inserting new ones. A concurrent grow can insert a member before an
    // existing x member. Keep their signed grants, receipts and cursors intact.
    static void reindex(SQLiteDatabase db, String trip, TeamRoster roster) throws JSONException {
        Team team = roster.currentTeam();
        if (team.joinedAt.isEmpty()) return;
        int initial = team.original().size();
        // Temporary negative indices avoid the UNIQUE(trip_id,seat) constraint.
        db.execSQL("UPDATE team_seats SET seat=-1-seat WHERE trip_id=? AND seat>=?",
                new Object[]{trip, initial});
        for (int slot = initial; slot < team.size(); slot++) {
            JSONObject grant = roster.grant(slot);
            if (grant != null) db.execSQL("UPDATE team_seats SET seat=? WHERE trip_id=? AND device_id=?",
                    new Object[]{slot, trip, grant.getString("device")});
        }
        for (JSONObject grant : roster.past.values()) {
            int slot = team.index(grant.getString("member"));
            if (slot >= initial) db.execSQL("UPDATE team_releases SET seat=? WHERE trip_id=? AND device_id=?",
                    new Object[]{slot, trip, grant.getString("device")});
        }
    }

    static void verify(Team team, JSONObject snapshot) throws Exception {
        JSONObject expected = body(team, snapshot.getLong("revision"), snapshot.getJSONArray("grants"));
        String signature = snapshot.getString("signature");
        if (!Team.verify(team.issuerKey, expected, signature)
                || !PeerWire.canonical(snapshot).equals(PeerWire.canonical(expected.put("signature", signature))))
            throw new IllegalArgumentException("小队席位名单无效");
    }

    private static JSONObject body(Team team, long revision, JSONArray grants) throws JSONException {
        if (revision <= 0 || grants.length() != team.original().size()) throw new IllegalArgumentException("小队席位版本无效");
        for (int i = 0; i < grants.length(); i++) {
            String hash = grants.getString(i);
            if ((i == 0 || !hash.isEmpty()) && !hash.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("小队席位摘要无效");
        }
        return new JSONObject().put("domain", DOMAIN).put("team", team.fingerprint)
                .put("revision", revision).put("grants", grants);
    }

    static boolean permits(JSONObject snapshot, JSONObject grant) throws Exception {
        if (snapshot == null) return !grant.has("by");
        JSONArray grants = snapshot.getJSONArray("grants");
        String member = grant.optString("member");
        int slot = grant.getInt("seat");
        if (member.startsWith("x")) {
            // A signed extension identifies the person by ID, never by an old index.
            JSONObject joins = snapshot.optJSONObject("joinedAt");
            if (joins == null || !joins.has(member)) return false;
            slot = grants.length() - joins.length();
            java.util.Iterator<String> ids = joins.keys();
            while (ids.hasNext()) if (ids.next().compareTo(member) < 0) slot++;
        }
        return slot >= 0 && slot < grants.length() && grants.getString(slot).equals(PeerWire.hash(grant));
    }
}
