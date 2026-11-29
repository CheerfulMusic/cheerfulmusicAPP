package com.qingfeng.music.server.events;

import com.qingfeng.music.events.*;
import com.qingfeng.music.infrastructure.persistence.events.JdbcDurableEvents;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import com.qingfeng.music.server.config.PrimarySchedulingConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"}) @Import(PrimarySchedulingConfiguration.class)
public class DurableTaskConfiguration {
    @Bean JdbcDurableEvents durableEvents(JdbcTemplate db, PlatformTransactionManager manager,
            @Value("${qingfeng.events.workflow-queues-enabled:false}") boolean workflowQueues) {
        return new JdbcDurableEvents(db, new TransactionTemplate(manager), workflowQueues);
    }
    @Bean WorkflowEvents workflowEvents(JdbcDurableEvents events) { return events.workflowEvents(); }
    @Bean @ConditionalOnProperty(name="qingfeng.events.dispatcher-enabled",havingValue="true",matchIfMissing=true)
    DurableTaskDispatcher durableTaskDispatcher(JdbcDurableEvents outbox,ObjectProvider<DurableTaskDispatcher.Transport> broker,ObjectProvider<TaskEventHandler> handlers,@Value("${qingfeng.events.batch-size:32}")int batchSize){
        var remote = broker.getIfAvailable();
        if (remote != null) return new DurableTaskDispatcher(outbox, remote, batchSize);
        var local = handlers.orderedStream().filter(TaskEventHandler::enabled).toList();
        return new DurableTaskDispatcher(outbox, DurableTaskDispatcher.local(local), batchSize,
                local.stream().map(TaskEventHandler::topic).toList());
    }
    @Bean io.micrometer.core.instrument.binder.MeterBinder durableTaskMetrics(JdbcDurableEvents outbox){
        return registry->{for(String state:java.util.List.of("READY","SENDING","SENT","DEAD"))
            io.micrometer.core.instrument.Gauge.builder("qingfeng.task.outbox",outbox,value->value.count(state)).tag("state",state).register(registry);};
    }
}
