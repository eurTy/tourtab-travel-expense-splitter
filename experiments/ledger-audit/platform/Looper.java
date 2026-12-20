package android.os;

/** Gates access to pure form-building methods on a desktop JVM. UI dispatch is never executed in this test. */
public final class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
