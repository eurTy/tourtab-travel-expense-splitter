package com.rideledger;

import java.io.StringWriter;
import java.io.BufferedWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

public class LedgerAudit217 {
    static String publicKey;
    static long sequence;
    static Method encode;
    static Path output;
    static final List<String> people = List.of("A","B","C","D","E");
    static final List<String> passes = new ArrayList<>();
    static final JSONArray failures = new JSONArray();
    static final JSONObject examples = new JSONObject();
    static String id() { return new UUID(0, ++sequence).toString(); }
    static LedgerStore.Trip make(int size) throws Exception {
        String id=id();
        Team team=new Team(id,id(),publicKey,people.subList(0,size));
        return new LedgerStore.Trip(id,"QA-217","","","","m1",team);
    }
    static String member(int i) { return "m"+(i+1); }
    static LedgerStore.Event expense(LedgerStore.Trip t,String[] currencies,String[] inputs,boolean personal,LedgerActions.CustomSplit custom) throws Exception {
        ExpensePayments payments=LedgerActions.payments(t,currencies,inputs);
        JSONObject data;
        try {
            data=(JSONObject)encode.invoke(null,t,null,"m1",currencies[0],inputs[0],personal,custom,
                payments.isMultiple()?payments:null,"QA-217");
        } catch(InvocationTargetException caught) {
            if (caught.getCause() instanceof Exception cause) throw cause;
            throw caught;
        }
        LedgerStore.Event event=new LedgerStore.Event(id(),t.id,"expense",1700000000000L+sequence*1000,data);
        if(!LedgerRules.validEvent(t,event)) throw new IllegalStateException("Production validation rejected ordinary form "+data);
        return event;
    }
    static void check(String label,Object expected,Object actual) throws Exception {
        if(Objects.equals(expected,actual)) { passes.add(label); return; }
        failures.put(new JSONObject().put("check",label).put("expected",expected).put("actual",actual));
    }
    static LedgerReport.Entry entry(LedgerReport r,String section,String key) {
        return r.sections.stream().filter(x->x.title.equals(section)).flatMap(x->x.entries.stream())
            .filter(x->x.label.equals(key)).findFirst().orElseThrow(()->new AssertionError("Missing: "+section+"/"+key));
    }
    static List<String> debts(List<LedgerSettlement.Debt> d) {
        List<String> out = new ArrayList<>();
        for (LedgerSettlement.Debt v:d) for(String a:v.amounts) out.add(v.payer+">"+v.recipient+" "+a);
        Collections.sort(out);
        return out;
    }
    static void worked(boolean personal) throws Exception {
        String scope=personal?"personal":"shared";
        LedgerStore.Trip trip=make(2);
        LedgerStore.Event e=expense(trip,new String[]{"CNY","USD"},new String[]{"60","20"},personal,null);
        LedgerStore.Snapshot snap=new LedgerStore.Snapshot(trip,List.of(e));
        LedgerStore.Summary s=snap.totals();
        LedgerReview review=new LedgerReview(trip,s);
        LedgerReport report=LedgerReport.from(snap);
        StringWriter csv=new StringWriter();
        LedgerCsv.write(csv,snap);
        Files.writeString(output.resolve(scope+".csv"),csv.toString());
        StringWriter text=new StringWriter();
        try(BufferedWriter lines=new BufferedWriter(text)) { report.write(lines); }
        Files.writeString(output.resolve(scope+"-log.txt"),text.toString());
        check(scope+" visible records",1,s.visible.size());
        check(scope+" original spending totals",Map.of("CNY",6000L,"USD",2000L),s.spent);
        check(scope+" cash A m1",Map.of("CNY",-6000L),s.teamCash.get("m1"));
        check(scope+" cash B m2",Map.of("USD",-2000L),s.teamCash.get("m2"));
        check(scope+" cash review",Map.of("CNY",BigInteger.valueOf(-6000),"USD",BigInteger.valueOf(-2000)),review.cashTotal);
        check(scope+" individual cash review A",Map.of("CNY",BigInteger.valueOf(-6000)),review.balances.get(0).amounts);
        check(scope+" individual cash review B",Map.of("USD",BigInteger.valueOf(-2000)),review.balances.get(1).amounts);
        check(scope+" debt in original currencies",personal?List.of():List.of("A>B 10.00 USD","B>A 30.00 CNY"),debts(review.settlement));
        check(scope+" 1 USD=6 CNY",personal?List.of():List.of("A>B 5.00 USD"),debts(report.settlement.convert("USD",Map.of("CNY","6"))));
        check(scope+" report base records",1,report.records.size());
        check(scope+" report expense count","1 笔",entry(report,"支出总计","支出笔数").value);
        check(scope+" text log summary count",true,text.toString().contains("支出笔数：1 笔"));
        check(scope+" text log details count",true,text.toString().contains("逐笔明细（1 笔）"));
        check(scope+" report CNY","60.00",entry(report,"支出总计","CNY").value);
        check(scope+" report USD","20.00",entry(report,"支出总计","USD").value);
        for(int i=0;i<2;i++) {
            LedgerReport.Entry who=entry(report,"成员付款与承担",people.get(i));
            Map<String,BigInteger> paid=i==0?Map.of("CNY",BigInteger.valueOf(6000)):Map.of("USD",BigInteger.valueOf(2000));
            check(scope+" paid "+people.get(i),paid,who.amountColumns.get(0).values);
            check(scope+" owed "+people.get(i),personal?paid:Map.of("CNY",BigInteger.valueOf(3000),"USD",BigInteger.valueOf(1000)),who.amountColumns.get(1).values);
        }
        String[] cells=csv.toString().split("\r\n")[1].split(",",-1);
        check(scope+" CSV original row count",2,csv.toString().split("\r\n").length);
        check(scope+" CSV currencies","CNY+USD",cells[3]);
        check(scope+" CSV amount","60.00 CNY + 20.00 USD",cells[4]);
        check(scope+" CSV paid-A","60.00 CNY",cells[13]);
        check(scope+" CSV paid-B","20.00 USD",cells[15]);
        check(scope+" CSV owed-A",personal?"60.00 CNY":"30.00 CNY + 10.00 USD",cells[14]);
        check(scope+" CSV owed-B",personal?"20.00 USD":"30.00 CNY + 10.00 USD",cells[16]);
        examples.put(scope,new JSONObject().put("report_count",entry(report,"支出总计","支出笔数").value)
            .put("csv",csv.toString().split("\r\n")[1]).put("settlement_USD",new JSONArray(debts(report.settlement.convert("USD",Map.of("CNY","6")))))
            .put("entry",e.data));
    }
    static void rounding() throws Exception {
        LedgerStore.Trip t=make(2);
        LedgerStore.Event base=expense(t,new String[]{"USD","USD"},new String[]{"2.46",""},false,null);
        LedgerSettlement settle=new LedgerSettlement(t,new LedgerStore.Snapshot(t,List.of(base)).totals());
        List<String> debt=debts(settle.convert("EUR",Map.of("USD","1.2")));
        String exact=new BigDecimal("1.23").divide(new BigDecimal("1.2")).setScale(2,RoundingMode.HALF_UP).toPlainString();
        check("FX half-cent at 1 EUR = 1.2 USD",List.of("B>A "+exact+" EUR"),debt);
        examples.put("halfCent",new JSONObject().put("input","2.46 USD paid by A, 2 members equal, 1 EUR=1.2 USD")
            .put("exact",exact).put("observed",new JSONArray(debt)));
    }
    static void guards(String version) throws Exception {
        LedgerStore.Trip t=make(2);
        LedgerActions.CustomSplit custom=LedgerActions.customSplit(t,"CNY",new String[]{"30","29"});
        String result="accepted";
        try { expense(t,new String[]{"CNY","USD"},new String[]{"60","20"},false,custom); }
        catch(IllegalArgumentException ex){result=ex.getMessage();}
        String rejection = version.matches("0\\.2\\.(17|18|19|20|21)")
                ? "多币种多人付款暂不支持自定义分摊，请选择全员平摊或各自承担"
                : "多币种付款仅支持全员平摊或各自承担";
        check("mixed custom guard", rejection, result);
        LedgerStore.Event sameCurrency=expense(t,new String[]{"CNY","CNY"},new String[]{"36","23"},false,custom);
        check("same currency custom still accepted","custom",sameCurrency.data.getString("mode"));
        check("same currency custom 30/29 shares",2900L,sameCurrency.data.getJSONObject("shares").getLong("m2"));
    }
    static JSONObject roundingGrid() throws Exception {
        LedgerStore.Trip t=make(2);
        String[][] cases={{"USD","EUR","1.2"},{"USD","EUR","1.15"},{"USD","EUR","1.25"},
            {"USD","EUR","1.125"},{"USD","EUR","0.8"},{"USD","EUR","1.5"},
            {"JPY","USD","140"},{"JPY","USD","150"},{"JPY","USD","143.5"},
            {"KWD","USD","0.31"},{"KWD","USD","0.3"},{"EUR","KWD","3.96"}};
        JSONArray rows=new JSONArray();
        long total=0,miss=0;
        Map<String,Integer> scales=Map.of("USD",2,"EUR",2,"JPY",0,"KWD",3);
        for(String[] test:cases) {
            String source=test[0],target=test[1],quote=test[2];
            int pass=0,fail=0;
            BigDecimal rate=new BigDecimal(quote);
            JSONObject first=new JSONObject();
            for(int k=1;k<=500;k++) {
                String amount=BigDecimal.valueOf(k*2L,scales.get(source)).toPlainString();
                LedgerStore.Event event=expense(t,new String[]{source,source},new String[]{amount,""},false,null);
                LedgerSettlement s=new LedgerSettlement(t,new LedgerStore.Snapshot(t,List.of(event)).totals());
                List<LedgerSettlement.Debt> value=s.convert(target,Map.of(source,quote));
                BigDecimal expected=BigDecimal.valueOf(k,scales.get(source)).divide(rate,scales.get(target),RoundingMode.HALF_UP);
                BigDecimal actual=value.isEmpty()?BigDecimal.ZERO:new BigDecimal(value.get(0).amounts.get(0).split(" ")[0]);
                if(expected.compareTo(actual)==0) pass++;
                else {
                    fail++;
                    if(first.length()==0) first.put("expense",amount+" "+source).put("expected",expected.toPlainString()).put("actual",actual.toPlainString());
                }
            }
            total+=pass+fail; miss+=fail;
            rows.put(new JSONObject().put("rate","1 "+target+" = "+quote+" "+source).put("pass",pass).put("mismatch",fail).put("first",first));
        }
        return new JSONObject().put("cases",total).put("mismatch",miss).put("bounds","each source debt 1 to 500 minor units").put("casesByRate",rows);
    }
    static void editToSingle(String requestedCurrency) throws Exception {
        LedgerStore.Trip trip=make(2);
        LedgerStore.Event prev=expense(trip,new String[]{"CNY",requestedCurrency},new String[]{"60","20"},false,null);
        String visibleTopCurrency=prev.data.getString("currency");
        ExpensePayments result=LedgerActions.payments(trip,new String[]{requestedCurrency,requestedCurrency},new String[]{"60","20"});
        // The real edit form passes its top currency and the member-row payment fields separately.
        JSONObject data=(JSONObject)encode.invoke(null,trip,prev.data,"",visibleTopCurrency,"",false,null,result,"QA-217");
        LedgerStore.Event e=new LedgerStore.Event(prev.id,prev.tripId,prev.kind,prev.at,data);
        check("edit "+requestedCurrency+" passes production validation",true,LedgerRules.validEvent(trip,e));
        long minor=requestedCurrency.equals("JPY")?80:8000;
        LedgerStore.Summary after=LedgerTotals.calculate(true,List.of(e));
        check("edit both payment rows to "+requestedCurrency,Map.of(requestedCurrency,minor),after.spent);
        examples.put("editTo"+requestedCurrency,new JSONObject().put("original",prev.data).put("requested_member_currency",requestedCurrency)
            .put("requested_total",80).put("top_currency_field_unchanged",visibleTopCurrency).put("saved_payload",data)
            .put("current_review_totals",new JSONObject(after.spent)));
    }
    public static void main(String[] args) throws Exception {
        output=Path.of(args[0]);
        encode=LedgerActions.class.getDeclaredMethod("expenseData",LedgerStore.Trip.class,JSONObject.class,String.class,
            String.class,String.class,boolean.class,LedgerActions.CustomSplit.class,ExpensePayments.class,String.class);
        encode.setAccessible(true);
        publicKey=Team.encode(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded());
        worked(false); worked(true); rounding(); guards(args[1]); editToSingle("USD"); editToSingle("JPY");
        JSONObject result=new JSONObject().put("release",args[1]).put("passed",new JSONArray(passes))
            .put("failures",failures).put("examples",examples);
        Files.writeString(output.resolve("results.json"),result.toString(2));
        System.out.println("ordinary checks passed="+passes.size()+", failed="+failures.length()+" "+failures);
        JSONObject grid=roundingGrid();
        Files.writeString(output.resolve("rounding-grid.json"),grid.toString(2));
        System.out.println("rounding grid cases="+grid.getLong("cases")+" mismatches="+grid.getLong("mismatch"));
        JSONObject random=MixedTrips217.run();
        Files.writeString(output.resolve("random.json"),random.toString(2));
        System.out.println("random checks "+random);
    }
}
