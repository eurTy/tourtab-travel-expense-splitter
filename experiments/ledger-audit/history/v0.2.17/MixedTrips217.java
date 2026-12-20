package com.rideledger;

import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

final class MixedTrips217 {
    static final long SEED=20261210L;
    static final String[] ISO={"CNY","USD","JPY","KWD","EUR","TJS"};
    static final int[] SCALE={2,2,0,3,2,2};
    static final Random rng=new Random(SEED);
    static final Map<String,Long> metrics=new TreeMap<>();
    static final JSONObject firstDiscrepancy=new JSONObject();
    static final Map<String,Integer> discrepancies=new TreeMap<>();
    static final BigInteger ZERO=BigInteger.ZERO;

    static void inc(String key){metrics.merge(key,1L,Long::sum);}
    static void check(String key, Object expected, Object actual) throws Exception {
        if(Objects.equals(expected,actual)) { inc("assertionsPassed"); return; }
        discrepancies.merge(key,1,Integer::sum);
        if(!firstDiscrepancy.has(key)) firstDiscrepancy.put(key,new JSONObject().put("expected",expected).put("actual",actual));
    }
    static String money(long v,int c){return BigDecimal.valueOf(v,SCALE[c]).toPlainString();}
    static final class Slip {
        final long[] paid;
        final int[] code;
        final long[][] owed;
        final long[] totals=new long[ISO.length];
        final List<Integer> currencies=new ArrayList<>();
        final boolean personal;
        LedgerStore.Event e;
        Slip(LedgerStore.Trip t, boolean mixed,boolean personal) throws Exception {
            int n=t.people(),fixed=rng.nextInt(ISO.length);
            this.personal=personal;
            paid=new long[n]; code=new int[n]; owed=new long[n][ISO.length];
            String[] raw=new String[n],codes=new String[n];
            for(int i=0;i<n;i++) {
                int c=!mixed||i==0?fixed:i==1?(fixed+1+rng.nextInt(ISO.length-1))%ISO.length:rng.nextInt(ISO.length);
                code[i]=c; codes[i]=ISO[c];
                long v=(i>=2&&rng.nextInt(4)==0)?0L:(rng.nextInt(10)==0?1L+rng.nextInt(9):1L+rng.nextInt(100_000));
                paid[i]=v; raw[i]=v==0?"":money(v,c);
                if(v>0&&!currencies.contains(c)) currencies.add(c);
                totals[c]+=v;
            }
            for(int c:currencies) {
                BigInteger[] qr=BigInteger.valueOf(totals[c]).divideAndRemainder(BigInteger.valueOf(n));
                for(int i=0;i<n;i++) owed[i][c]=personal?(code[i]==c?paid[i]:0):qr[0].longValueExact()+(i<qr[1].longValue()?1:0);
            }
            e=LedgerAudit217.expense(t,codes,raw,personal,null);
        }
    }
    static final class Oracle {
        final int n;
        final long[][] paid, owed, cashDelta, transfers;
        final long[] spent=new long[ISO.length];
        int currencyLegs;
        Oracle(int size) {n=size;paid=new long[n][ISO.length];owed=new long[n][ISO.length];cashDelta=new long[n][ISO.length];transfers=new long[n][ISO.length];}
        void add(Slip s) {
            currencyLegs+=s.currencies.size();
            for(int c:s.currencies) {
                spent[c]+=s.totals[c];
                for(int i=0;i<n;i++) {
                    if(s.code[i]==c) paid[i][c]+=s.paid[i];
                    owed[i][c]+=s.owed[i][c];
                }
            }
        }
        long net(int i,int c){return paid[i][c]-owed[i][c]+transfers[i][c];}
    }
    static LedgerStore.Event operation(LedgerStore.Trip t,String k, JSONObject data) {
        String id=LedgerAudit217.id();
        LedgerStore.Event e=new LedgerStore.Event(id,t.id,k,1700000000000L+LedgerAudit217.sequence*1000,data);
        if(!LedgerRules.validEvent(t,e)) throw new AssertionError("Rejected real form event of type "+k);
        return e;
    }
    static void funds(LedgerStore.Trip t,List<LedgerStore.Event> ops,Oracle o) throws Exception {
        for(int i=0;i<o.n;i++) {
            int a=i,b=(i+1)%o.n,c=(i+1)%ISO.length,d=(i+4)%ISO.length;
            long deposit=700_123, payment=189, from=452, to=7177;
            ops.add(operation(t,"topup",new JSONObject().put("person","m"+(a+1)).put("currency",ISO[c]).put("amount",deposit)));
            o.cashDelta[a][c]+=deposit;
            ops.add(operation(t,"transfer",new JSONObject().put("from","m"+(a+1)).put("to","m"+(b+1)).put("currency",ISO[c]).put("amount",payment)));
            o.cashDelta[a][c]-=payment; o.cashDelta[b][c]+=payment;
            o.transfers[a][c]+=payment; o.transfers[b][c]-=payment;
            ops.add(operation(t,"exchange",new JSONObject().put("person","m"+(a+1)).put("fromCurrency",ISO[c])
                .put("toCurrency",ISO[d]).put("fromAmount",from).put("toAmount",to)));
            o.cashDelta[a][c]-=from; o.cashDelta[a][d]+=to;
            metrics.merge("cash_repay_exchange",3L,Long::sum);
        }
    }
    static long nativeDebt(List<LedgerSettlement.Debt> debts,int i,int c) {
        long val=0; String who=LedgerAudit217.people.get(i);
        for(LedgerSettlement.Debt d:debts) for(String text:d.amounts) {
            String[] parts=text.split(" ");
            if(!parts[1].equals(ISO[c])) continue;
            long v=new BigDecimal(parts[0]).movePointRight(SCALE[c]).longValueExact();
            if(d.payer.equals(who)) val-=v;
            if(d.recipient.equals(who)) val+=v;
        }
        return val;
    }
    // 1 target = p/q source. For every member keep exact net with one common integer denominator.
    static void fx(Oracle o,LedgerSettlement settle,int target,int variant) throws Exception {
        String[] variants={"1.2","7.5","150","0.375","5.23","1.04"};
        Map<String,String> rates=new LinkedHashMap<>();
        BigInteger[] num=new BigInteger[ISO.length],den=new BigInteger[ISO.length];
        BigInteger common=BigInteger.ONE;
        for(int c=0;c<ISO.length;c++) {
            String r=c==target?"1":variants[(c+variant+target)%variants.length];
            rates.put(ISO[c],r);
            BigDecimal rate=new BigDecimal(r);
            num[c]=BigInteger.TEN.pow(rate.scale()+SCALE[target]);
            den[c]=rate.unscaledValue().multiply(BigInteger.TEN.pow(SCALE[c]));
            common=common.divide(common.gcd(den[c])).multiply(den[c]);
        }
        BigInteger[] exact=new BigInteger[o.n];
        for(int i=0;i<o.n;i++) {
            exact[i]=ZERO;
            for(int c=0;c<ISO.length;c++) exact[i]=exact[i].add(BigInteger.valueOf(o.net(i,c)).multiply(num[c]).multiply(common.divide(den[c])));
        }
        long[] expected=new long[o.n];
        for(int sign:new int[]{1,-1}) {
            List<Integer> side=new ArrayList<>();
            BigInteger sum=ZERO;
            long floorSum=0;
            BigInteger[] remainders=new BigInteger[o.n];
            for(int i=0;i<o.n;i++) if(exact[i].signum()==sign) {
                side.add(i); BigInteger[] qr=exact[i].abs().divideAndRemainder(common);
                expected[i]=sign*qr[0].longValueExact(); remainders[i]=qr[1]; floorSum+=qr[0].longValueExact();
                sum=sum.add(exact[i].abs());
            }
            side.sort((a,b)->{int cmp=remainders[b].compareTo(remainders[a]);return cmp!=0?cmp:Integer.compare(a,b);});
            long rounded=sum.shiftLeft(1).add(common).divide(common.shiftLeft(1)).longValueExact();
            for(int k=0;k<rounded-floorSum;k++) expected[side.get(k)]+=sign;
        }
        List<LedgerSettlement.Debt> debts=settle.convert(ISO[target],rates);
        long[] observed=new long[o.n];
        for(int i=0;i<o.n;i++) observed[i]=nativeDebt(debts,i,target);
        check("FX independently rounded member nets",Arrays.toString(expected),Arrays.toString(observed));
        inc("fxConversions");
    }
    static String annotated(long value,int c){return money(value,c)+" "+ISO[c];}
    static void csv(List<Slip> visible,StringWriter writer) throws Exception {
        Map<String,Slip> expected=new HashMap<>();
        for(Slip s:visible) expected.put(s.e.id,s);
        String[] rows=writer.toString().split("\r\n");
        // Ordered fixtures emit the cash, repayment and exchange records *before* all expenses.
        List<Slip> reversed=new ArrayList<>(visible);
        reversed.sort(Comparator.comparingLong((Slip s)->s.e.at).reversed());
        for(int j=0;j<reversed.size();j++) {
            Slip s=reversed.get(j);
            String[] cells=rows[j+1].split(",",-1);
            List<String> legCodes=new ArrayList<>(),legAmounts=new ArrayList<>();
            for(int c:s.currencies) {
                legCodes.add(ISO[c]);legAmounts.add(s.currencies.size()>1?annotated(s.totals[c],c):money(s.totals[c],c));
            }
            check("CSV amount units",String.join(" + ",legAmounts),cells[4]);
            check("CSV currency names",String.join("+",legCodes),cells[3]);
            for(int i=0;i<s.paid.length;i++) {
                boolean multi=s.currencies.size()>1;
                String paid=multi?(s.paid[i]==0?"":annotated(s.paid[i],s.code[i])):money(s.paid[i],s.currencies.get(0));
                List<String> owed=new ArrayList<>();
                for(int c:s.currencies) if(s.owed[i][c]>0||!multi)
                    owed.add(multi?annotated(s.owed[i][c],c):money(s.owed[i][c],c));
                check("CSV per-person paid",paid,cells[13+2*i]);
                check("CSV per-person owed",String.join(" + ",owed),cells[14+2*i]);
            }
            inc("csvExpenses");
        }
    }
    static void simulate(int trial,int n,int size) throws Exception {
        LedgerStore.Trip t=LedgerAudit217.make(n);
        Oracle o=new Oracle(n);
        List<LedgerStore.Event> stream=new ArrayList<>();
        Map<String,Slip> living=new LinkedHashMap<>();
        funds(t,stream,o);
        for(int k=0;k<size;k++) {
            Slip s=new Slip(t,k%6!=0,k%2==0); stream.add(s.e); living.put(s.e.id,s);
            inc("baseExpenses");
            if(s.currencies.size()>1) inc("mixedOriginalExpenses");
            if(k%17==3) {
                Slip revised=new Slip(t,k%6==0,k%2!=0);
                JSONObject change=new JSONObject().put("kind","expense").put("target",s.e.id).put("revision",1)
                    .put("parts",3).put("parents",new JSONArray()).put("record",revised.e.data);
                stream.add(operation(t,"edit",change));
                revised.e=new LedgerStore.Event(s.e.id,t.id,"expense",s.e.at,revised.e.data);living.put(s.e.id,revised);
                inc("edits");
            }
            if(k%23==4) {
                stream.add(operation(t,"delete",new JSONObject().put("target",s.e.id)));
                living.remove(s.e.id);inc("deletes");
            }
        }
        List<Slip> visible=new ArrayList<>(living.values());for(Slip s:visible) o.add(s);
        Collections.shuffle(stream,rng);
        LedgerStore.Snapshot snap=new LedgerStore.Snapshot(t,stream);
        LedgerStore.Summary summary=snap.totals();
        LedgerReview review=new LedgerReview(t,summary);
        LedgerReport report=LedgerReport.from(snap);
        List<LedgerSettlement.Debt> original=report.settlement.byCurrency();
        for(int c=0;c<ISO.length;c++) {
            check("total spending",o.spent[c],summary.spent.getOrDefault(ISO[c],0L));
            long totalCash=0,totalNet=0;
            if(o.spent[c]>0) check("report individual currency total",money(o.spent[c],c),LedgerAudit217.entry(report,"支出总计",ISO[c]).value);
            for(int i=0;i<n;i++) {
                long cash=o.cashDelta[i][c]-o.paid[i][c],net=o.net(i,c);
                check("cash by member",cash,summary.teamCash.getOrDefault("m"+(i+1),Map.of()).getOrDefault(ISO[c],0L));
                check("debt by member",net,summary.teamNet.getOrDefault("m"+(i+1),Map.of()).getOrDefault(ISO[c],0L));
                check("original settlement",net,nativeDebt(original,i,c));
                LedgerReport.Entry member=LedgerAudit217.entry(report,"成员付款与承担",LedgerAudit217.people.get(i));
                check("report actual paid by currency",BigInteger.valueOf(o.paid[i][c]),member.amountColumns.get(0).values.getOrDefault(ISO[c],ZERO));
                check("report owed by currency",BigInteger.valueOf(o.owed[i][c]),member.amountColumns.get(1).values.getOrDefault(ISO[c],ZERO));
                totalCash+=cash;totalNet+=net;
            }
            check("review total cash",BigInteger.valueOf(totalCash),review.cashTotal.getOrDefault(ISO[c],ZERO));
            check("native net conservation",0L,totalNet);
            fx(o,report.settlement,c,trial);
        }
        String count=LedgerAudit217.entry(report,"支出总计","支出笔数").value;
        check("report counts one expense once",visible.size()+" 笔",count);
        check("diagnostic count exactly matches currency-leg count",o.currencyLegs+" 笔",count);
        Map<String,Long> times=new HashMap<>();for(LedgerStore.Event e:summary.visible) times.put(e.id,e.at);
        for(Slip s:visible) check("original time of visible expense",s.e.at,times.get(s.e.id));
        check("number of visible rows after edits/deletes",visible.size()+3*n,summary.visible.size());
        StringWriter writer=new StringWriter(); LedgerCsv.write(writer,snap); csv(visible,writer);
        inc("randomTrips");inc("reports");inc("csvFiles");
        if(size>10000) metrics.put("longestBaseExpenses",(long)size);
    }
    static JSONObject run() throws Exception {
        for(int i=0;i<32;i++) simulate(i,2+i%4,50+i);
        simulate(32,5,10013);
        return new JSONObject().put("seed",SEED).put("metrics",new JSONObject(metrics))
                .put("discrepancyCounts",new JSONObject(discrepancies)).put("firstDiscrepancy",firstDiscrepancy);
    }
}
