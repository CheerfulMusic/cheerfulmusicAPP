package com.qingfeng.music.events;

import java.time.Instant;

/** Signals already durable work. A lease identifies a stage occurrence across redeliveries. */
@FunctionalInterface
public interface WorkflowEvents {
    enum Stage {
        LYRICS("lyrics.write"), QUICK("quick.advance"), SUBMIT("music.submit"),
        QUERY("music.query.due"), ARCHIVE("audio.archive");

        public final String topic;

        Stage(String topic) { this.topic = topic; }
    }

    WorkflowEvents NONE = (stage, task, occurrence, due) -> {};

    /** A null due time means available immediately using the database clock. */
    void schedule(Stage stage, String task, String occurrence, Instant due);
}
