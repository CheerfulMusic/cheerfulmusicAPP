package com.qingfeng.music.server.events;

import com.qingfeng.music.events.DurableEvents;
import com.qingfeng.music.events.TaskEventHandler;
import com.qingfeng.music.events.WorkflowEvents.Stage;
import com.qingfeng.music.generation.application.ExecutionRepository.Phase;
import com.qingfeng.music.generation.application.GenerationDispatcher;
import com.qingfeng.music.server.agent.retrieval.SemanticIndexWorker;
import com.qingfeng.music.server.payment.VerifiedPaymentProcessor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods=false)
@Profile({"mysql","test"})
public class BusinessTaskHandlers {
    @Bean TaskEventHandler musicReadyHandler(ObjectProvider<GenerationDispatcher> runners) {
        return music("music.ready", Phase.SUBMIT, runners);
    }
    @Bean TaskEventHandler musicSubmitHandler(ObjectProvider<GenerationDispatcher> runners) {
        return music(Stage.SUBMIT.topic, Phase.SUBMIT, runners);
    }
    @Bean TaskEventHandler musicQueryHandler(ObjectProvider<GenerationDispatcher> runners) {
        return music(Stage.QUERY.topic, Phase.QUERY, runners);
    }
    @Bean TaskEventHandler audioArchiveHandler(ObjectProvider<GenerationDispatcher> runners) {
        return music(Stage.ARCHIVE.topic, Phase.ARCHIVE, runners);
    }
    private TaskEventHandler music(String topic, Phase phase, ObjectProvider<GenerationDispatcher> runners) {
        var eligible = runners.orderedStream().filter(r -> r.supports(phase)).toList();
        return handler(topic, () -> eligible.forEach(r -> r.drainReady(phase)), !eligible.isEmpty());
    }
    @Bean @ConditionalOnProperty(name="qingfeng.payment.inbox.scheduler-enabled",havingValue="true",matchIfMissing=true)
    TaskEventHandler paymentInboxHandler(ObjectProvider<VerifiedPaymentProcessor> processors) {
        var payments = processors.orderedStream().toList();
        return handler("payment.inbox", () -> payments.forEach(VerifiedPaymentProcessor::processNextEvent), !payments.isEmpty());
    }
    @Bean @ConditionalOnExpression("${qingfeng.agent.retrieval.enabled:false} and ${qingfeng.agent.retrieval.scheduler-enabled:false}")
    TaskEventHandler semanticIndexHandler(SemanticIndexWorker worker) {
        return handler("semantic.index",worker::processOnce);
    }
    public static TaskEventHandler handler(String topic, Runnable work) {
        return handler(topic, work, true);
    }
    private static TaskEventHandler handler(String name, Runnable work, boolean active) {
        return new TaskEventHandler() {
            public String topic() { return name; }
            public boolean enabled() { return active; }
            public void handle(DurableEvents.Event event) { work.run(); }
        };
    }
}
