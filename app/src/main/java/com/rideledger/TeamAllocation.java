package com.rideledger;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * An organizer's signed list of active grants, introduced on the first device release.
 * Only one snapshot (at most five hashes) travels with the existing signed seat grants.
 * Disconnected peers can forward it without being able to change the roster themselves.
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
                if (seat > 0 && seat < size && names[seat] == null) names[seat] = rows.getString(1);
            }
        }
        return names;
    }

    static void retire(SQLiteDatabase db, String trip, JSONObject grant) throws JSONException {
        String device = grant.getString("device");
        int seat = grant.getInt("seat");
        if (seat <= 0) throw new IllegalArgumentException("不能释放建队者席位");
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

    static JSONObject sign(Team team, Team.Identity issuer, JSONObject previous, JSONArray seats) throws Exception {
        if (!team.issuer.equals(issuer.deviceId) || !team.issuerKey.equals(issuer.key))
            throw new IllegalStateException("仅建队设备可更新席位");
        long revision = previous == null ? 1 : Math.addExact(previous.getLong("revision"), 1);
        JSONArray grants = new JSONArray();
        for (int slot = 0; slot < team.size(); slot++) grants.put("");
        for (int i = 0; i < seats.length(); i++) {
            JSONObject grant = seats.getJSONObject(i);
            grants.put(grant.getInt("seat"), PeerWire.hash(grant));
        }
        JSONObject result = body(team, revision, grants);
        return result.put("signature", issuer.sign(result));
    }

    static void verify(Team team, JSONObject snapshot) throws Exception {
        JSONObject expected = body(team, snapshot.getLong("revision"), snapshot.getJSONArray("grants"));
        String signature = snapshot.getString("signature");
        if (!Team.verify(team.issuerKey, expected, signature)
                || !PeerWire.canonical(snapshot).equals(PeerWire.canonical(expected.put("signature", signature))))
            throw new IllegalArgumentException("小队席位名单无效");
    }

    private static JSONObject body(Team team, long revision, JSONArray grants) throws JSONException {
        if (revision <= 0 || grants.length() != team.size()) throw new IllegalArgumentException("小队席位版本无效");
        for (int i = 0; i < grants.length(); i++) {
            String hash = grants.getString(i);
            if ((i == 0 || !hash.isEmpty()) && !hash.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("小队席位摘要无效");
        }
        return new JSONObject().put("domain", DOMAIN).put("team", team.fingerprint)
                .put("revision", revision).put("grants", grants);
    }

    static boolean permits(JSONObject snapshot, JSONObject grant) throws Exception {
        return snapshot == null || snapshot.getJSONArray("grants").getString(grant.getInt("seat"))
                .equals(PeerWire.hash(grant));
    }
}
