package com.rideledger;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.security.KeyPairGenerator;

/** JVM check of the same amount-column conversion used by TripReportView. */
public final class FixedFxChecks {
    public static void main(String[] args) throws Exception {
        LedgerReportChecks.run();
        System.out.println("PASS full LedgerReportChecks including mixed payment counts and exact report columns");
        String[] codes = {"JPY", "USD", "EUR", "KWD", "BHD"};
        int[] places = {0,2,2,3,3};
        String[] quotes = {"1","2","1.2","16","200","250","0.006","1.11","0.3333333333333333",
                "359.285","0.00000000000000000000000000000001","987654321098765432109876543210.015"};
        long[] sizes = {0,1,2,3,15,123,499,501,1001,999999,Long.MAX_VALUE-1,Long.MAX_VALUE};
        int columns = 0;
        int settlements = 0;
        LedgerAudit217.publicKey = Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        LedgerStore.Trip trip = LedgerAudit217.make(2);
        for (int target = 0; target < codes.length; target++) {
            for (int source = 0; source < codes.length; source++) {
                for (String quote : quotes) {
                    BigDecimal rate = source == target ? BigDecimal.ONE : new BigDecimal(quote);
                    Map<String,String> q = Collections.singletonMap(codes[source], quote);
                    CurrencyConversion fx = new CurrencyConversion(codes[target],q);
                    for (long magnitude : sizes) {
                        for (int sign : new int[]{-1,1}) {
                            BigInteger minor = BigInteger.valueOf(magnitude).multiply(BigInteger.valueOf(sign));
                            BigDecimal original = new BigDecimal(minor, places[source]);
                            BigInteger expected = original.movePointRight(places[target]).divide(rate, 0, RoundingMode.HALF_UP).toBigIntegerExact();
                            BigInteger actual = fx.convertColumn(Collections.singletonMap(codes[source],minor)).get(codes[target]);
                            if (!actual.equals(expected)) throw new AssertionError(Arrays.asList(codes[source],codes[target],quote,minor,expected,actual));
                            columns++;
                        }
                    }
                    long amount = Long.MAX_VALUE;
                    LedgerStore.Summary summary = new LedgerStore.Summary();
                    summary.teamNet.put("m1", Collections.singletonMap(codes[source],amount));
                    summary.teamNet.put("m2", Collections.singletonMap(codes[source],-amount));
                    LedgerSettlement settlement = new LedgerSettlement(trip,summary);
                    BigDecimal expected = BigDecimal.valueOf(amount,places[source]).divide(rate, places[target], RoundingMode.HALF_UP);
                    java.util.List<LedgerSettlement.Debt> debts = settlement.convert(codes[target],q);
                    if (expected.signum()==0) {
                        if (!debts.isEmpty()) throw new AssertionError("phantom payment for zero");
                    } else {
                        if (debts.size()!=1 || !debts.get(0).payer.equals("B") || !debts.get(0).recipient.equals("A")
                                || !debts.get(0).amounts.equals(Collections.singletonList(expected.toPlainString()+" "+codes[target])))
                            throw new AssertionError("unexpected large settlement "+quote+" / "+codes[target]+" "+expected);
                    }
                    settlements++;
                }
            }
        }
        System.out.println("PASS report column comparisons="+columns+"; Long.MAX_VALUE two-member settlements="+settlements);
    }
}
