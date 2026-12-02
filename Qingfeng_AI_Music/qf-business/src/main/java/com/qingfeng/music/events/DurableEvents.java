package com.qingfeng.music.events;

/** Publish inside the business transaction. Payloads contain record IDs, never credentials. */
@FunctionalInterface
public interface DurableEvents {
    void publish(String topic, String key, String payload);
    default void musicReady(String task, java.time.Instant due) { publish("music.ready", task, task); }

    record Event(String id, String topic, String key, String payload) {}
}
