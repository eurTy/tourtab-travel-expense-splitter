package com.rideledger;

import android.app.Activity;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Executes the production report's submitted-rate callback and converted-column projection without Android windows. */
public final class ReportViewProbe {
    public static void main(String[] args) throws Exception {
        Constructor<TripReportView> ctor = TripReportView.class.getDeclaredConstructor(Activity.class);
        ctor.setAccessible(true);
        TripReportView report = ctor.newInstance((Activity)null);
        Method submit = Arrays.stream(TripReportView.class.getDeclaredMethods())
                .filter(m -> m.isSynthetic() && Arrays.equals(m.getParameterTypes(),
                        new Class<?>[]{Runnable[].class, String.class, Map.class})).findFirst().orElseThrow();
        submit.setAccessible(true);
        submit.invoke(report, new Runnable[]{()->{}}, "EUR", Collections.singletonMap("USD","1.2"));
        Method project = TripReportView.class.getDeclaredMethod("convertColumns",List.class);
        project.setAccessible(true);
        int cases = 0;
        int differences = 0;
        for (int sign : new int[]{1,-1}) {
            for (int cents=1;cents<=500;cents++) {
                BigInteger source=BigInteger.valueOf(sign*cents);
                BigInteger expected=new BigDecimal(source).divide(new BigDecimal("1.2"),0,RoundingMode.HALF_UP).toBigIntegerExact();
                LedgerReport.AmountColumn column=new LedgerReport.AmountColumn("",Collections.singletonMap("USD", source));
                List<?> projected=(List<?>)project.invoke(report,Collections.singletonList(column));
                BigInteger actual=((LedgerReport.AmountColumn)projected.get(0)).values.get("EUR");
                if (!expected.equals(actual)) differences++;
                cases++;
                if (cents==123) System.out.println(args[0]+" input="+source+" USD cents, expected="+expected+" EUR cents, shown="+actual);
            }
        }
        System.out.println(args[0]+" view column checks="+cases+" differences="+differences);
        if (differences!=Integer.parseInt(args[1])) throw new AssertionError("unexpected differences "+differences);
    }
}
