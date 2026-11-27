package com.qingfeng.music.common.observability;

/** Optional per-thread diagnostics. No request contents, endpoints or exception messages enter this API. */
public final class ProviderObservation {
    public enum Operation { LYRICS_HTTP, MUSIC_HTTP }
    @FunctionalInterface public interface Listener { void completed(Operation operation, long startedNanos, boolean success); }
    private static final ThreadLocal<Listener> LISTENER = new ThreadLocal<>();
    private ProviderObservation() {}
    public static void install(Listener listener) { LISTENER.set(listener); }
    public static void clear() { LISTENER.remove(); }
    public static long start() { return LISTENER.get() == null ? 0 : System.nanoTime(); }
    public static void finish(Operation operation, long start, boolean success) {
        if (start == 0) return;
        var listener = LISTENER.get();
        if (listener != null) try { listener.completed(operation, start, success); } catch (RuntimeException ignored) { /* diagnostics cannot affect business */ }
    }
}
