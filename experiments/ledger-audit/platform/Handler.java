package android.os;

public final class Handler {
    public Handler(Looper unused) { }
    public boolean post(Runnable unused) {
        throw new UnsupportedOperationException("UI dispatch is outside the host accounting fixture");
    }
}
