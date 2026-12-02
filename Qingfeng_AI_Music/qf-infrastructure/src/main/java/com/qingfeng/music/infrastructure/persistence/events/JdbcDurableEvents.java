package com.qingfeng.music.infrastructure.persistence.events;

import com.qingfeng.music.events.DurableEvents;
import com.qingfeng.music.events.WorkflowEvents;
import com.qingfeng.music.common.exception.DomainException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Same-database outbox. Broker calls never run while a database transaction holds locks. */
public final class JdbcDurableEvents implements DurableEvents {
    public record Claimed(Event event, String token, int attempts) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final boolean workflowQueues;
    private final TransactionTemplate claimTransaction;

    public JdbcDurableEvents(JdbcTemplate db, TransactionTemplate tx) { this(db, tx, false); }
    public JdbcDurableEvents(JdbcTemplate db, TransactionTemplate tx, boolean workflowQueues) {
        this.db = db;
        this.tx = tx;
        claimTransaction = new TransactionTemplate(tx.getTransactionManager());
        claimTransaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        claimTransaction.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.workflowQueues = workflowQueues;
    }

    public WorkflowEvents workflowEvents() {
        if (!workflowQueues) return WorkflowEvents.NONE;
        return (stage, task, occurrence, due) -> publishAt(stage.topic, task + ":" + occurrence, task, due);
    }

    @Override public void musicReady(String task, Instant due) {
        if (workflowQueues) publishAt(WorkflowEvents.Stage.SUBMIT.topic, task, task, due);
        else DurableEvents.super.musicReady(task, due);
    }
    @Override public void publish(String topic,String key,String payload) {
        publishAt(topic, key, payload, null);
    }

    private void publishAt(String topic, String key, String payload, Instant due) {
        if(topic==null||!topic.matches("[a-z][a-z0-9.-]{0,79}")||key==null||key.isBlank()||key.length()>160||payload==null||payload.length()>4096)
            throw new IllegalArgumentException("Invalid durable event");
        tx.executeWithoutResult(status->{
            // INSERT IGNORE is atomic under concurrent duplicate publication; compare identity afterwards.
            db.update("INSERT IGNORE INTO task_event_outbox(id,topic,event_key,payload,state,attempts,next_attempt_at,created_at) VALUES(?,?,?,?,'READY',0,COALESCE(?,CURRENT_TIMESTAMP(6)),CURRENT_TIMESTAMP(6))",UUID.randomUUID().toString(),topic,key,payload,due==null?null:Timestamp.from(due));
            String stored=db.queryForObject("SELECT payload FROM task_event_outbox WHERE topic=? AND event_key=? FOR UPDATE",String.class,topic,key);
            if(!payload.equals(stored))throw new DomainException("EVENT_KEY_CONFLICT","任务事件标识已用于不同内容");
        });
    }
    public Optional<Claimed> claim(Duration lease) {
        return claim(lease, null);
    }

    /** The local transport claims only topics served on this node. A broker relay can publish all topics. */
    public Optional<Claimed> claim(Duration lease, Collection<String> topics) {
        if (topics != null && topics.isEmpty()) return Optional.empty();
        return claimTransaction.execute(status -> {
            Instant now = db.queryForObject("SELECT CURRENT_TIMESTAMP(6)", Timestamp.class).toInstant();
            var rows = eligible(true, now, topics);
            if (rows.isEmpty()) rows = eligible(false, now, topics);
            if (rows.isEmpty()) return Optional.empty();
            var claimed = rows.get(0);
            db.update("UPDATE task_event_outbox SET state='SENDING',lease_token=?,lease_until=?,attempts=attempts+1 WHERE id=?",
                    claimed.token(), Timestamp.from(now.plus(lease)), claimed.event().id());
            return Optional.of(claimed);
        });
    }

    private List<Claimed> eligible(boolean expired, Instant now, Collection<String> topics) {
        // Separate index ranges avoid sorting/locking the entire due backlog across concurrent relays.
        String range = expired ? "state='SENDING' AND lease_until<=?" : "state='READY' AND next_attempt_at<=?";
        String order = expired ? "lease_until" : "next_attempt_at,created_at";
        var args = new ArrayList<Object>();
        args.add(Timestamp.from(now));
        if (topics != null) {
            range += " AND topic IN (" + String.join(",", Collections.nCopies(topics.size(), "?")) + ")";
            args.addAll(topics);
        }
        return db.query("SELECT id,topic,event_key,payload,attempts FROM task_event_outbox WHERE " + range
                + " ORDER BY " + order + " LIMIT 1 FOR UPDATE SKIP LOCKED",
                (r,n) -> new Claimed(new Event(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),
                        UUID.randomUUID().toString(),r.getInt(5)+1), args.toArray());
    }
    public void delivered(Claimed claimed) {
        db.update("UPDATE task_event_outbox SET state='SENT',published_at=CURRENT_TIMESTAMP,lease_token=NULL,lease_until=NULL,last_error=NULL WHERE id=? AND state='SENDING' AND lease_token=?",claimed.event().id(),claimed.token());
    }
    public void failed(Claimed claimed) {
        int delay=Math.min(300,1<<Math.min(8,claimed.attempts()));
        db.update("UPDATE task_event_outbox SET state=?,next_attempt_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP),lease_token=NULL,lease_until=NULL,last_error='DELIVERY_FAILED' WHERE id=? AND state='SENDING' AND lease_token=?",
            claimed.attempts()>=20?"DEAD":"READY",delay,claimed.event().id(),claimed.token());
    }
    public Optional<Event> find(String id) {
        if(id==null||!id.matches("[0-9a-fA-F-]{36}"))return Optional.empty();
        return db.query("SELECT id,topic,event_key,payload FROM task_event_outbox WHERE id=?",(r,n)->new Event(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),id).stream().findFirst();
    }
    public long count(String state) { return db.queryForObject("SELECT COUNT(*) FROM task_event_outbox WHERE state=?",Long.class,state); }
}
