package com.qingfeng.music.lyrics.application;

import java.time.Duration;

/** Transport and lease control flow handled by the durable worker, outside the credit transaction. */
public final class LyricsDispatchSignal extends RuntimeException {
    public enum Reason { RETRY, REVIEW, UNKNOWN, STALE }
    private final Reason reason;
    private final Duration delay;

    public LyricsDispatchSignal(Reason reason, Duration delay) {
        super(reason.name(), null, false, false);
        this.reason = reason;
        this.delay = delay;
    }
    public Reason reason() { return reason; }
    public Duration delay() { return delay; }
}
