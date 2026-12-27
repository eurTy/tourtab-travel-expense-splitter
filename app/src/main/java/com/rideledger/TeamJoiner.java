package com.rideledger;

final class TeamJoiner {
    static final long WAIT_MILLIS = 30000;
    static final long RETURN_MILLIS = 2000;
    static final long HISTORY_WAIT_MILLIS = 8000;
    private final LedgerStore store;

    TeamJoiner(LedgerStore store) { this.store = store; }

    LedgerStore.Trip preview(String code) throws Exception {
        return store.previewInvite(compactCode(code));
    }

    LedgerStore.Trip join(String code, String identity) throws Exception {
        return store.joinTrip(compactCode(code), identity);
    }

    private static String compactCode(String code) {
        String compact = code.replaceAll("\\s+", "");
        if (!InviteQr.isTeamCode(compact)) throw new IllegalArgumentException("请检查二维码或令牌");
        return compact;
    }

    String status(LedgerStore.Trip trip, String rejected, long waited) {
        if (store.teamReady(trip)) return "已加入小队";
        if (!rejected.isEmpty()) return rejected;
        if (waited >= WAIT_MILLIS) return "连接超时，请队友打开邀请页后重试";
        return "正在加入…";
    }

    String nameConflict(LedgerStore.Trip invitation, String rawName) {
        String name = rawName.trim();
        if (name.isEmpty()) return "";
        // Invitation seatNames lists released identities, not the roster of active devices.
        String first = invitation.team.member(0);
        if (!invitation.seatNames.containsKey(first) && invitation.indexOf(first) >= 0
                && name.equalsIgnoreCase(invitation.nameOf(first)))
            return "该名称已在其他设备登记";
        if (isReservedName(invitation, name)) return "";
        LedgerStore.Trip local = store.getTrip(invitation.id);
        if (local != null && local.team != null && local.team.fingerprint.equals(invitation.team.fingerprint)) {
            for (java.util.Map.Entry<String, String> seat : local.seatNames.entrySet()) {
                if (!seat.getKey().equals(local.localPerson) && name.equalsIgnoreCase(seat.getValue()))
                    return "该名称已在其他设备登记";
            }
        }
        return "";
    }

    boolean isReservedName(LedgerStore.Trip invitation, String name) {
        for (String reserved : invitation.seatNames.values()) {
            if (TeamRoster.matches(name, reserved)) return true;
        }
        return false;
    }
}
