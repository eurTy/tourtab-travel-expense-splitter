package com.rideledger;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.security.KeyPairGenerator;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

public final class LedgerAudit {
    static final long SEED = 20261202L;
    static final String[] codes = {"CNY", "USD", "JPY", "KWD", "EUR", "TJS"};
    static final int[] scales = {2, 2, 0, 3, 2, 2};
    static final Random random = new Random(SEED);
    static final Map<String, Long> counts = new TreeMap<>();
    static final BigInteger ZERO = BigInteger.ZERO;
    static final String[] names = {"A", "B", "C", "D", "E"};
    static final long EPOCH = 1700000000000L;
    static long nextId = 1;
    static String publicKey;
    static Method encodeExpense;
    static String phase = "startup";

    static String id() { return new UUID(0, nextId++).toString(); }
    static void count(String key) { counts.merge(key, 1L, Long::sum); }
    static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(phase + " — " + message);
    }
    static void equal(BigInteger expected, BigInteger actual, String key) {
        expect(expected.equals(actual), key + ": expected " + expected + ", got " + actual);
    }
    static BigInteger bi(long v) { return BigInteger.valueOf(v); }
    static String decimal(long v, int c) { return BigDecimal.valueOf(v, scales[c]).toPlainString(); }
    static String member(int i) { return "m" + (i + 1); }
    static LedgerStore.Trip trip(int people) throws Exception {
        String tripId = id();
        Team team = new Team(tripId, id(), publicKey, Arrays.asList(names).subList(0, people));
        return new LedgerStore.Trip(tripId, "QA", "", "", "", "m1", team);
    }
    static long[] partition(long v, int n) {
        long[] cuts = new long[n + 1];
        cuts[n] = v;
        for (int i = 1; i < n; i++) cuts[i] = random.nextLong(v + 1);
        Arrays.sort(cuts);
        long[] out = new long[n];
        for (int i = 0; i < n; i++) out[i] = cuts[i + 1] - cuts[i];
        return out;
    }

    // Each row is a transaction generated from independent member amounts in native minor units.
    static final class Row {
        String kind, mode, id;
        int c, c2, from, to;
        long value, exchanged, at;
        long[] paid, owed;
    }
    static String nextKind(int n) {
        return switch (random.nextInt(n == 1 ? 8 : 9)) {
            case 0 -> "opening"; case 1 -> "topup"; case 2 -> "exchange";
            case 8 -> "transfer"; default -> "expense";
        };
    }
    static Row row(int n, String kind) {
        Row r = new Row();
        r.at = EPOCH + nextId * 60000;
        r.id = id(); r.kind = kind;
        r.c = random.nextInt(codes.length);
        r.c2 = (r.c + 1 + random.nextInt(codes.length - 1)) % codes.length;
        r.value = random.nextInt(7) == 0 ? 1 + random.nextInt(7) : 1 + random.nextInt(1_000_000);
        r.exchanged = 1 + random.nextInt(500_000);
        r.from = random.nextInt(n);
        r.to = n > 1 ? (r.from + 1 + random.nextInt(n - 1)) % n : r.from;
        if (kind.equals("expense")) {
            r.paid = new long[n];
            if (random.nextBoolean()) r.paid[r.from] = r.value;
            else r.paid = partition(r.value, n);
            r.mode = switch (random.nextInt(3)) { case 0 -> "custom"; case 1 -> "personal"; default -> "shared"; };
            if (r.mode.equals("personal")) r.owed = r.paid.clone();
            else if (r.mode.equals("custom")) r.owed = partition(r.value, n);
            else {
                r.owed = new long[n];
                BigInteger[] qr = bi(r.value).divideAndRemainder(bi(n));
                for (int i = 0; i < n; i++) r.owed[i] = qr[0].longValueExact() + (i < qr[1].intValueExact() ? 1 : 0);
            }
        }
        return r;
    }
    static JSONObject payload(LedgerStore.Trip t, Row r) throws Exception {
        JSONObject d = new JSONObject();
        expect(Money.parse(decimal(r.value, r.c), codes[r.c]) == r.value, "native amount scale");
        if ("exchange".equals(r.kind)) return d.put("person", member(r.from))
            .put("fromCurrency", codes[r.c]).put("fromAmount", r.value)
            .put("toCurrency", codes[r.c2]).put("toAmount", r.exchanged);
        d.put("currency", codes[r.c]).put("amount", r.value);
        if ("transfer".equals(r.kind)) return d.put("from", member(r.from)).put("to", member(r.to));
        if (!"expense".equals(r.kind)) return d.put("person", member(r.from));
        String[] payInputs = new String[t.people()], shareInputs = new String[t.people()];
        for (int i=0;i<t.people();i++) {
            payInputs[i] = r.paid[i] == 0 ? "" : decimal(r.paid[i],r.c);
            shareInputs[i] = r.owed[i] == 0 ? "" : decimal(r.owed[i],r.c);
        }
        ExpensePayments payment = LedgerActions.payments(t, codes[r.c], payInputs);
        expect(payment.total == r.value, "payment total");
        String payer = payment.amounts().keySet().iterator().next();
        if (payment.isMultiple()) count("multiPayerExpensePayloads");
        LedgerActions.CustomSplit custom = r.mode.equals("custom") ? LedgerActions.customSplit(t,codes[r.c],shareInputs) : null;
        d = (JSONObject) encodeExpense.invoke(null,t,null,payer,codes[r.c],decimal(r.value,r.c),r.mode.equals("personal"),
            custom,payment.isMultiple() ? payment : null,"QA");
        JSONObject shares = d.getJSONObject("shares");
        for (int i = 0; i < t.people(); i++) {
            expect(shares.optLong(member(i), 0) == r.owed[i], "team share");
            expect(ExpensePayments.read(d).minor(member(i)) == r.paid[i], "real form payment");
        }
        count(r.mode + "ExpensePayloads");
        return d;
    }
    static LedgerStore.Event base(LedgerStore.Trip t, Row r) throws Exception {
        return checked(t, new LedgerStore.Event(r.id, t.id, r.kind, r.at, payload(t, r)));
    }
    static LedgerStore.Event checked(LedgerStore.Trip t, LedgerStore.Event e) {
        expect(LedgerRules.validEvent(t, e), "valid input rejected for " + e.kind + " " + e.data);
        count("validatedEvents");
        return e;
    }
    static BigInteger[][] matrix(int n) {
        BigInteger[][] m = new BigInteger[n][codes.length];
        for (BigInteger[] a : m) Arrays.fill(a, ZERO);
        return m;
    }
    static class Accounts {
        final int n;
        final BigInteger[][] paid, owed, credit, debit, cashIn, cashOut;
        final BigInteger[] spent = new BigInteger[codes.length];
        Accounts(int n) {
            this.n = n;
            paid = matrix(n); owed = matrix(n); credit = matrix(n); debit = matrix(n); cashIn = matrix(n); cashOut = matrix(n);
            Arrays.fill(spent, ZERO);
        }
        void apply(Row r) {
            int c = r.c, f = r.from;
            BigInteger v = bi(r.value);
            if ("expense".equals(r.kind)) {
                spent[c] = spent[c].add(v);
                for (int i = 0; i < n; i++) {
                    paid[i][c] = paid[i][c].add(bi(r.paid[i]));
                    owed[i][c] = owed[i][c].add(bi(r.owed[i]));
                }
            } else if ("exchange".equals(r.kind)) {
                cashOut[f][c] = cashOut[f][c].add(v);
                cashIn[f][r.c2] = cashIn[f][r.c2].add(bi(r.exchanged));
            } else if ("transfer".equals(r.kind)) {
                credit[f][c] = credit[f][c].add(v);
                debit[r.to][c] = debit[r.to][c].add(v);
                cashOut[f][c] = cashOut[f][c].add(v);
                cashIn[r.to][c] = cashIn[r.to][c].add(v);
            } else cashIn[f][c] = cashIn[f][c].add(v);
        }
        BigInteger cash(int i, int c) { return cashIn[i][c].subtract(cashOut[i][c]).subtract(paid[i][c]); }
        BigInteger net(int i, int c) { return paid[i][c].subtract(owed[i][c]).add(credit[i][c]).subtract(debit[i][c]); }
    }
    static BigInteger[][] fromDebts(int n, List<LedgerSettlement.Debt> debts) {
        BigInteger[][] m = matrix(n);
        for (LedgerSettlement.Debt d : debts) {
            int f = Arrays.asList(names).indexOf(d.payer), t = Arrays.asList(names).indexOf(d.recipient);
            expect(f >= 0 && f < n && t >= 0 && t < n && f != t, "settlement parties");
            for (String label : d.amounts) {
                String[] parts = label.split(" ");
                int c = Arrays.asList(codes).indexOf(parts[1]);
                BigInteger v = new BigDecimal(parts[0]).movePointRight(scales[c]).toBigIntegerExact();
                expect(v.signum() > 0, "nonpositive transfer");
                m[f][c] = m[f][c].subtract(v); m[t][c] = m[t][c].add(v);
            }
        }
        return m;
    }
    // The modern quote says 1 target = input source. Use the product of the six integer quotes as a common denominator.
    static void conversion(LedgerSettlement settlement, Accounts data, int target, long[] rate) {
        Map<String, String> input = new HashMap<>();
        for (int c = 0; c < codes.length; c++) {
            if (c == target) rate[c] = 100000;
            input.put(codes[c], BigDecimal.valueOf(rate[c], 5).toPlainString());
        }
        BigInteger product = BigInteger.ONE;
        for (long quote : rate) product = product.multiply(bi(quote));
        BigInteger denominator = product.multiply(bi(1000));
        BigInteger[][] actual = fromDebts(data.n, settlement.convert(codes[target], input));
        BigInteger[] numerator = new BigInteger[data.n];
        BigInteger total = ZERO, positiveRounded = ZERO, negativeRounded = ZERO;
        for (int i = 0; i < data.n; i++) {
            numerator[i] = ZERO;
            for (int c = 0; c < codes.length; c++) {
                if (c != target) equal(ZERO, actual[i][c], "output contained other currency");
                numerator[i] = numerator[i].add(data.net(i,c).multiply(bi(100000)).multiply(product.divide(bi(rate[c])))
                    .multiply(BigInteger.TEN.pow(3 + scales[target] - scales[c])));
            }
            BigInteger got = actual[i][target], raw = numerator[i];
            expect(got.signum() == 0 || raw.signum() == got.signum(), "conversion changed debtor side");
            expect(got.multiply(denominator).subtract(raw).abs().compareTo(denominator) < 0, "conversion individual rounding");
            if (raw.signum() > 0) total = total.add(raw);
            if (got.signum() > 0) positiveRounded = positiveRounded.add(got);
            else negativeRounded = negativeRounded.subtract(got);
        }
        BigInteger halfUp = total.add(denominator.shiftRight(1)).divide(denominator);
        equal(halfUp, positiveRounded, "converted credit sum");
        equal(halfUp, negativeRounded, "converted debit sum");
        // If one member was rounded upward, nobody on that side with a stronger claim can have been skipped.
        for (int i = 0; i < data.n; i++) for (int j = 0; j < data.n; j++) {
            if (numerator[i].signum() != numerator[j].signum()) continue;
            BigInteger[] a = numerator[i].abs().divideAndRemainder(denominator);
            BigInteger[] b = numerator[j].abs().divideAndRemainder(denominator);
            if (actual[i][target].abs().compareTo(a[0]) > 0 && actual[j][target].abs().equals(b[0])) {
                int rank = a[1].compareTo(b[1]);
                expect(rank > 0 || (rank == 0 && i < j), "remainder assigned out of order");
            }
        }
        count("fxConversions");
    }
    static long value(Map<String, Map<String, Long>> entries, int i, int c) {
        return entries.getOrDefault(member(i), Map.of()).getOrDefault(codes[c], 0L);
    }
    static void csv(LedgerStore.Snapshot snapshot, Map<String, Row> expected) throws Exception {
        StringWriter buffer = new StringWriter();
        LedgerCsv.write(buffer,snapshot);
        TraceCsv checked = new TraceCsv(buffer.toString(), snapshot.trip.people(), expected);
        count("csvExports");
        counts.merge("csvDataRows", (long)checked.rows, Long::sum);
    }
    static class TraceCsv {
        final int rows;
        TraceCsv(String text, int n, Map<String, Row> expected) {
            String[] lines = text.split("\\r\\n",-1);
            List<Row> ordered = new ArrayList<>(expected.values());
            ordered.sort(Comparator.comparingLong((Row r) -> r.at).reversed());
            expect(lines.length == expected.size()+2 && text.startsWith("\ufeff记账时间,"), "CSV row count and BOM");
            rows = ordered.size();
            for (int k=0;k<rows;k++) {
                Row r = ordered.get(k);
                // Fixture fields use neither quotes nor commas. CSV escaping is tested separately in the Android suite.
                String[] v = lines[k+1].split(",",-1);
                expect(v.length == 13+2*n && codes[r.c].equals(v[3]) && decimal(r.value,r.c).equals(v[4]), "CSV currency or amount");
                if (r.kind.equals("exchange")) {
                    expect(v[7].equals(names[r.from]) && v[8].equals(codes[r.c2]) && v[9].equals(decimal(r.exchanged,r.c2)), "CSV exchange");
                } else if (r.kind.equals("transfer")) expect(v[5].equals(names[r.from]) && v[6].equals(names[r.to]), "CSV transfer");
                else if (r.kind.equals("opening") || r.kind.equals("topup")) expect(v[7].equals(names[r.from]), "CSV cash handler");
                if (r.kind.equals("expense")) {
                    for (int i=0;i<n;i++) {
                        expect(v[13+2*i].equals(decimal(r.paid[i],r.c)), "CSV paid");
                        expect(v[14+2*i].equals(decimal(r.owed[i],r.c)), "CSV share");
                    }
                }
            }
        }
    }
    static void projections(LedgerStore.Trip t, List<LedgerStore.Event> stream, Map<String, Row> expected, boolean report) throws Exception {
        int n = t.people();
        LedgerStore.Summary actual = LedgerTotals.calculate(true, stream);
        expect(!actual.incomplete && actual.visible.size() == expected.size(), "visible record count");
        Set<String> seen = new HashSet<>();
        for (LedgerStore.Event e : actual.visible) {
            expect(seen.add(e.id) && expected.containsKey(e.id) && e.at == expected.get(e.id).at, "record identity/original time");
        }
        Accounts data = new Accounts(n);
        for (Row r : expected.values()) data.apply(r);
        LedgerSettlement settle = new LedgerSettlement(t, actual);
        BigInteger[][] positions = fromDebts(n, settle.byCurrency());
        for (int c = 0; c < codes.length; c++) {
            equal(data.spent[c], bi(actual.spent.getOrDefault(codes[c], 0L)), "total spent " + codes[c]);
            BigInteger totalNet = ZERO;
            for (int i = 0; i < n; i++) {
                equal(data.cash(i,c), bi(value(actual.teamCash,i,c)), "cash seat " + i + " " + codes[c]);
                equal(data.net(i,c), bi(value(actual.teamNet,i,c)), "net seat " + i + " " + codes[c]);
                equal(data.net(i,c), positions[i][c], "settlement seat " + i + " " + codes[c]);
                totalNet = totalNet.add(data.net(i,c));
            }
            equal(ZERO, totalNet, "net conservation");
        }
        for (int target = 0; target < codes.length; target++) {
            long[] quote = new long[codes.length];
            for (int c=0;c<codes.length;c++) quote[c] = random.nextInt(3) == 0 ? 1 : 1 + random.nextInt(5_000_000);
            conversion(settle, data, target, quote);
        }
        if (report) {
            LedgerStore.Snapshot snapshot = new LedgerStore.Snapshot(t,stream);
            LedgerReport r = LedgerReport.from(snapshot);
            expect(r.records.size() == expected.size(), "report record count");
            LedgerReport.Section section = r.sections.stream().filter(s -> s.title.equals("成员付款与承担")).findFirst().orElseThrow();
            for (int i = 0; i < n; i++) {
                LedgerReport.Entry seat = null;
                for (LedgerReport.Entry e : section.entries) if (e.label.equals(names[i])) seat = e;
                for (int c=0;c<codes.length;c++) {
                    BigInteger paid = seat == null ? ZERO : seat.amountColumns.get(0).values.getOrDefault(codes[c], ZERO);
                    BigInteger owed = seat == null ? ZERO : seat.amountColumns.get(1).values.getOrDefault(codes[c], ZERO);
                    equal(data.paid[i][c], paid, "report paid");
                    equal(data.owed[i][c], owed, "report share");
                }
            }
            csv(snapshot,expected);
            count("reports");
        }
        count("snapshotProjections");
    }
    static void scenario(int trial, int n, int size) throws Exception {
        phase = "trial " + trial + ", seats " + n + ", base count " + size;
        LedgerStore.Trip t = trip(n);
        List<LedgerStore.Event> stream = new ArrayList<>();
        List<LedgerStore.Event> mutations = new ArrayList<>();
        Map<String, Row> expected = new HashMap<>();
        for (int k=0;k<size;k++) {
            Row r = row(n, nextKind(n));
            stream.add(base(t,r)); count("base_" + r.kind);
            expected.put(r.id, r);
            if (random.nextInt(9) == 0) {
                Row changed = row(n, r.kind); changed.at = r.at; changed.id = r.id;
                JSONObject edit = new JSONObject().put("kind", r.kind).put("target", r.id).put("revision", 1)
                    .put("parts", "expense".equals(r.kind) ? 3 : 1).put("parents", new JSONArray()).put("record", payload(t, changed));
                LedgerStore.Event e = checked(t,new LedgerStore.Event(id(), t.id, "edit", r.at + 1234567, edit));
                mutations.add(e); expected.put(r.id, changed); count("edits");
            }
            if (random.nextInt(11) == 0) {
                LedgerStore.Event e = checked(t,new LedgerStore.Event(id(), t.id, "delete", r.at + 2345678, new JSONObject().put("target",r.id)));
                mutations.add(e); expected.remove(r.id); count("deletions");
            }
        }
        stream.addAll(mutations);
        projections(t, stream, expected, true);
        // A replay at this layer concerns edit and delete operations; base insert de-duplication belongs to SQLite.
        List<LedgerStore.Event> replay = new ArrayList<>(stream);
        replay.addAll(mutations);
        counts.merge("replayedEditDeleteOperations", (long)mutations.size(), Long::sum);
        Collections.shuffle(replay, random);
        projections(t, replay, expected, false);
        count("randomTrips");
    }
    static void boundaries() throws Exception {
        phase = "ordinary input boundaries";
        for (int c=0;c<codes.length;c++) {
            expect(Money.scale(codes[c]) == scales[c], "ISO scales");
            long cap = LedgerStore.MAX_TEAM_AMOUNT;
            for (long amount : new long[]{1,2,10,999,123456,cap}) {
                expect(Money.parse(decimal(amount,c),codes[c]) == amount, "valid input within bounds");
                count("boundaryChecks");
            }
            for (String invalid : new String[]{"", "0", "-1", "1e2", "1.2.3", BigDecimal.ONE.movePointLeft(scales[c]+1).toPlainString()}) {
                try { Money.parse(invalid,codes[c]); throw new AssertionError("accepted " + invalid); }
                catch (ArithmeticException | IllegalArgumentException expected) { count("boundaryChecks"); }
            }
        }
        for (String[] sample : new String[][]{{"CNY","1.234"},{"JPY","0.5"}}) {
            try { Money.parse(sample[1],sample[0]); throw new AssertionError("extra minor digits accepted"); }
            catch (ArithmeticException rejected) {
                System.out.println("INPUT_REJECTED " + sample[0] + " " + sample[1] + " -> " + rejected.getClass().getSimpleName() + " (" + rejected.getMessage() + ")");
            }
        }
        LedgerStore.Trip t = trip(3);
        JSONObject eq = t.team.shares(100,"m2",false);
        expect(eq.getInt("m1")==34 && eq.getInt("m2")==33 && eq.getInt("m3")==33, "remainder seat ordering");
        long[] hundred = new long[3];
        for (int k=0;k<100;k++) {
            eq = t.team.shares(100,member(k%3),false);
            for (int i=0;i<3;i++) hundred[i]+=eq.getLong(member(i));
        }
        expect(Arrays.equals(hundred,new long[]{3400,3300,3300}), "repeated JPY example");
        System.out.println("OBSERVATION 100 x 100 JPY split 3 ways by the app: " + Arrays.toString(hundred));
        phase = "10,001 high value top-ups";
        long cap = LedgerStore.MAX_TEAM_AMOUNT;
        List<LedgerStore.Event> values = new ArrayList<>();
        JSONObject d = new JSONObject().put("person","m1").put("currency","CNY").put("amount",cap);
        for (int k=0;k<10001;k++) values.add(new LedgerStore.Event(id(),t.id,"topup",EPOCH+k,d));
        LedgerStore.Summary summary = LedgerTotals.calculate(true,values);
        expect(summary.incomplete && summary.visible.size()==10001, "overflow surfaced");
        expect(summary.teamCash.get("m1").get("CNY") == Math.multiplyExact(cap,10000L), "overflow atomicity");
        try { new LedgerSettlement(t,summary).convert("CNY",Map.of()); throw new AssertionError("unreliable FX calculation allowed"); }
        catch (IllegalArgumentException expected) { count("overflowGuards"); }
    }
    static void worked() throws Exception {
        phase = "36 + 23 worked example";
        LedgerStore.Trip t = trip(2);
        List<Row> rows = new ArrayList<>();
        Row a = row(2,"topup"); a.c=0; a.from=0; a.value=10000; rows.add(a);
        Row b = row(2,"topup"); b.c=0; b.from=1; b.value=5000; rows.add(b);
        Row lunch = row(2,"expense"); lunch.c=0; lunch.mode="custom"; lunch.value=5900; lunch.paid=new long[]{5900,0}; lunch.owed=new long[]{3600,2300}; rows.add(lunch);
        Row repay = row(2,"transfer"); repay.c=0; repay.from=1; repay.to=0; repay.value=1000; rows.add(repay);
        Row us = row(2,"expense"); us.c=1; us.mode="shared"; us.value=1000; us.paid=new long[]{0,1000}; us.owed=new long[]{500,500}; rows.add(us);
        Row fx = row(2,"exchange"); fx.from=0; fx.c=0; fx.c2=1; fx.value=1000; fx.exchanged=100; rows.add(fx);
        List<LedgerStore.Event> events = new ArrayList<>();
        for (Row row : rows) events.add(base(t,row));
        LedgerStore.Summary s = LedgerTotals.calculate(true,events);
        expect(value(s.teamCash,0,0)==4100 && value(s.teamCash,1,0)==4000 && value(s.teamNet,0,0)==1300 && value(s.teamNet,0,1)==-500, "worked exact balances");
        List<LedgerSettlement.Debt> converted = new LedgerSettlement(t,s).convert("CNY",Map.of("USD","0.142857142857142857"));
        expect(converted.size()==1 && converted.get(0).payer.equals("A") && converted.get(0).recipient.equals("B") && converted.get(0).amounts.equals(List.of("22.00 CNY")), "worked final transfer");
        System.out.println("WORKED_PASS CNY 36+23, B repays 10, B pays USD 10 equally, A exchanges 10 CNY for 1 USD: A pays B 22.00 CNY at USD/CNY 7");
    }
    public static void main(String[] args) throws Exception {
        System.out.println("seed=" + SEED + ", java=" + System.getProperty("java.version"));
        publicKey = Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        encodeExpense = LedgerActions.class.getDeclaredMethod("expenseData",LedgerStore.Trip.class,JSONObject.class,String.class,
            String.class,String.class,boolean.class,LedgerActions.CustomSplit.class,ExpensePayments.class,String.class);
        encodeExpense.setAccessible(true);
        worked(); boundaries();
        for(int i=0;i<100;i++) scenario(i,1+i%5,97+i%26);
        scenario(100,5,12017);
        System.out.println("PASS " + new JSONObject(counts));
    }
}
