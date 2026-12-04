package com.qingfeng.music.server.ai;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;

/** Cluster-wide rolling measurements. Scrapers should use max across instances sharing a database. */
public final class SummitModelMetrics {
    private record Series(String provider, String stage, String outcome) {}
    private final JdbcTemplate db;
    private final boolean lyrics, covers;
    private final AtomicReference<Map<Series,Long>> snapshot = new AtomicReference<>(Map.of());

    public SummitModelMetrics(JdbcTemplate db, MeterRegistry registry, boolean lyrics, boolean covers) {
        this.db = db;
        this.lyrics = lyrics;
        this.covers = covers;
        if (lyrics) {
            for (String provider : List.of("openai","gemini","byteplus")) {
                for (String stage : List.of("draft","review","repair")) registerCalls(registry,provider,stage);
                for (String outcome : List.of("SUCCEEDED","FAILED","UNKNOWN"))
                    register(registry,"qingfeng.summit.lyrics.finished.last.minute",new Series(provider,"song",outcome));
            }
        }
        if (covers) {
            registerCalls(registry,"ark","GENERATE");
            registerCalls(registry,"ark","REPAIR");
            register(registry,"qingfeng.summit.covers.finished.last.minute",new Series("ark","cover","COVER_DONE"));
        }
    }

    private void registerCalls(MeterRegistry registry,String provider,String stage) {
        for (String outcome : List.of("SENDING","SAVED","REJECTED","UNKNOWN"))
            register(registry,"qingfeng.summit.provider.calls.last.minute",new Series(provider,stage,outcome));
    }
    private void register(MeterRegistry registry,String name,Series series) {
        Gauge.builder(name,snapshot,values->values.get().getOrDefault(series,0L))
            .tags("provider",series.provider(),"stage",series.stage(),"outcome",series.outcome()).register(registry);
    }
    private void read(Map<Series,Long> next,String sql) {
        db.query(sql,(RowCallbackHandler) row -> next.put(
            new Series(row.getString(1),row.getString(2),row.getString(3)),row.getLong(4)));
    }

    @Scheduled(fixedDelay=15000,initialDelay=15000)
    public void sample() {
        var next = new HashMap<Series,Long>();
        if (lyrics) {
            read(next,"""
                SELECT provider,CASE step_no WHEN 0 THEN 'draft' WHEN 1 THEN 'review' ELSE 'repair' END,state,COUNT(*)
                FROM summit_lyric_call WHERE sent_at>TIMESTAMPADD(SECOND,-60,CURRENT_TIMESTAMP(6))
                GROUP BY provider,step_no,state
                """);
            read(next,"""
                SELECT provider,'song',outcome,COUNT(*) FROM summit_lyric_run
                WHERE finished_at>TIMESTAMPADD(SECOND,-60,CURRENT_TIMESTAMP(6)) GROUP BY provider,outcome
                """);
        }
        if (covers) {
            read(next,"""
                SELECT 'ark',stage,state,COUNT(*) FROM summit_cover_attempt
                WHERE sent_at>TIMESTAMPADD(SECOND,-60,CURRENT_TIMESTAMP(6)) GROUP BY stage,state
                """);
            read(next,"""
                SELECT 'ark','cover','COVER_DONE',COUNT(*) FROM task_event_outbox
                WHERE topic='music.cover' AND state='COVER_DONE' AND next_attempt_at>TIMESTAMPADD(SECOND,-60,CURRENT_TIMESTAMP(6))
                """);
        }
        snapshot.set(Map.copyOf(next));
    }
}
