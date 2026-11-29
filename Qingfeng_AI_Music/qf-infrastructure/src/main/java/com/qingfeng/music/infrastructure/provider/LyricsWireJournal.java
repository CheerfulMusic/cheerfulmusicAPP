package com.qingfeng.music.infrastructure.provider;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

/** A durable caller may replay a committed response before the transport opens a connection. */
public interface LyricsWireJournal extends AiModelUsage.Gate {
    record Reply(int statusCode, String body, String receipt, Duration retryAfter) {}
    interface Transmission {
        Reply send() throws IOException, InterruptedException;
    }
    Reply exchange(URI endpoint, String request, Transmission network) throws IOException, InterruptedException;
}
