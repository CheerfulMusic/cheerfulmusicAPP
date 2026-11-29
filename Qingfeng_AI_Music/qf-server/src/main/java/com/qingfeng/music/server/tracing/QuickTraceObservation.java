package com.qingfeng.music.server.tracing;

import com.qingfeng.music.creation.QuickCreationRepository;
import com.qingfeng.music.creation.QuickCreationService;
import com.qingfeng.music.common.observability.ProviderObservation;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Process-local, exact task linkage; absent or revoked links never capture worker data. */
@Component
public final class QuickTraceObservation implements QuickCreationService.Observation {
    private final TraceStore store;
    private final AsyncTraceLinks links;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.qingfeng.music.server.observability.StandardQuickObservation standard;
    public QuickTraceObservation(TraceStore store) { this.store = store; this.links = store; }
    @Override public void register(QuickCreationRepository.Entry entry) {
        if(standard!=null)return; // Context is persisted atomically by the JDBC repository.
        TraceContext parent = TraceContext.CURRENT.get();
        if (parent != null && parent.userId.equals(entry.owner()))
            links.registerTask(entry.id(), parent.userId, parent.traceId, parent.generation);
    }
    @Override public AutoCloseable begin(QuickCreationRepository.Entry entry) {
        if(standard!=null)return standard.begin(entry);
        var link = links.taskLink(entry.id(), entry.owner());
        if (link == null || TraceContext.CURRENT.get() != null) return () -> {};
        var context = new TraceContext(link.userId(), UUID.randomUUID().toString(), link.generation());
        var started = Instant.now();
        TraceContext.CURRENT.set(context);
        ProviderObservation.install((op, start, success) -> context.external(op.name(), start, success));
        return () -> {
            ProviderObservation.clear(); TraceContext.CURRENT.remove();
            store.add(new TraceRecord(context.traceId, context.userId, "ASYNC", "quick-creation/advance", 0, started,
                Math.max(0, (System.nanoTime() - context.started) / 1_000_000), List.copyOf(context.spans), link.parentTraceId()), link.generation());
        };
    }
}
