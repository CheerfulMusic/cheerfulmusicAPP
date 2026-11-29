package com.qingfeng.music.server.events;

import com.qingfeng.music.events.DurableEvents;
import com.qingfeng.music.events.TaskEventHandler;
import com.qingfeng.music.events.WorkflowEvents.Stage;
import com.qingfeng.music.infrastructure.persistence.events.JdbcDurableEvents;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.annotation.RabbitListenerConfigurer;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerEndpoint;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"}) @EnableRabbit
@ConditionalOnProperty(name="qingfeng.events.rabbit.enabled",havingValue="true")
public class RabbitTaskConfiguration {
    public static final String EXCHANGE="qingfeng.tasks.v1", DEAD_EXCHANGE="qingfeng.tasks.dead.v1";
    static final String RETRY_EXCHANGE = "qingfeng.tasks.retry.v1";
    static final String RETRY_COUNT = "qf-retry-count";
    static final int MAX_RETRIES = 3;
    public static final List<String> TOPICS = List.of("music.ready", "payment.inbox", "semantic.index",
            Stage.LYRICS.topic, Stage.QUICK.topic, Stage.SUBMIT.topic, Stage.QUERY.topic, Stage.ARCHIVE.topic);

    static String queue(String topic) { return "qingfeng." + topic + ".v1"; }

    @Bean Declarables durableTaskQueues() {
        List<Declarable> declarations = new ArrayList<>();
        for (String exchange : List.of(EXCHANGE, DEAD_EXCHANGE, RETRY_EXCHANGE))
            declarations.add(new DirectExchange(exchange, true, false));
        for (String topic : TOPICS) {
            String name = queue(topic);
            // Preserve existing primary queue arguments during rolling upgrades.
            declarations.add(QueueBuilder.durable(name).quorum().deadLetterExchange(DEAD_EXCHANGE).deadLetterRoutingKey(topic).build());
            declarations.add(QueueBuilder.durable(name + ".dead").quorum().build());
            declarations.add(QueueBuilder.durable(name + ".retry").quorum().ttl(5000)
                    .deadLetterExchange(EXCHANGE).deadLetterRoutingKey(topic)
                    .withArgument("x-overflow", "reject-publish").withArgument("x-dead-letter-strategy", "at-least-once").build());
            declarations.add(binding(name, EXCHANGE, topic));
            declarations.add(binding(name + ".dead", DEAD_EXCHANGE, topic));
            declarations.add(binding(name + ".retry", RETRY_EXCHANGE, topic));
        }
        return new Declarables(declarations);
    }
    private static Binding binding(String name, String exchange, String topic) {
        return new Binding(name, Binding.DestinationType.QUEUE, exchange, topic, null);
    }

    @Bean("durableRabbitTemplate") RabbitTemplate durableRabbitTemplate(ConnectionFactory connection) {
        if (!(connection instanceof CachingConnectionFactory cached)) throw new IllegalStateException("Durable task publisher requires correlated confirms");
        cached.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        cached.setPublisherReturns(true);
        var template = new RabbitTemplate(connection);
        template.setMandatory(true);
        return template;
    }
    @Bean DurableTaskDispatcher.Transport rabbitTaskTransport(@Qualifier("durableRabbitTemplate") RabbitTemplate rabbit) {
        return event -> send(rabbit, EXCHANGE, event.topic(), event.id(), 0);
    }
    private static void send(RabbitTemplate rabbit, String exchange, String topic, String id, int retries) throws Exception {
        if (!TOPICS.contains(topic)) throw new IllegalArgumentException("Unknown durable task topic");
        var properties = new MessageProperties();
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setContentType(MessageProperties.CONTENT_TYPE_TEXT_PLAIN);
        properties.setMessageId(id);
        if (retries > 0) properties.setHeader(RETRY_COUNT, retries);
        // The event ID stays constant across replays. Each physical send needs a unique publisher correlation.
        var correlation = new CorrelationData();
        rabbit.send(exchange, topic, new Message(id.getBytes(StandardCharsets.US_ASCII), properties), correlation);
        if (!correlation.getFuture().get(5, TimeUnit.SECONDS).isAck() || correlation.getReturned() != null)
            throw new IllegalStateException("Task message not durably routed");
    }

    @Bean("durableTaskListener") SimpleRabbitListenerContainerFactory durableTaskListener(ConnectionFactory connection, Environment env) {
        var factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connection);
        int workers = env.getProperty("qingfeng.events.rabbit.consumers", Integer.class, 2);
        if (workers < 1 || workers > 16) throw new IllegalArgumentException("Task consumers must be between 1 and 16");
        factory.setConcurrentConsumers(workers);
        factory.setMaxConcurrentConsumers(workers);
        factory.setPrefetchCount(1);
        factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }
    @Bean @ConditionalOnProperty(name="qingfeng.events.rabbit.consumer-enabled",havingValue="true",matchIfMissing=true)
    RabbitTaskConsumer rabbitTaskConsumer(JdbcDurableEvents outbox, ObjectProvider<TaskEventHandler> handlers) {
        return new RabbitTaskConsumer(outbox, handlers.orderedStream().toList());
    }
    @Bean @ConditionalOnProperty(name="qingfeng.events.rabbit.consumer-enabled",havingValue="true",matchIfMissing=true)
    RabbitListenerConfigurer taskEndpoints(RabbitTaskConsumer consumer,
            @Qualifier("durableRabbitTemplate") RabbitTemplate rabbit,
            @Qualifier("durableTaskListener") SimpleRabbitListenerContainerFactory factory) {
        return registrar -> {
            if (consumer.queues.isEmpty()) return;
            var endpoint = new SimpleRabbitListenerEndpoint();
            endpoint.setId("qingfeng-durable-worker");
            endpoint.setQueueNames(consumer.queues.toArray(String[]::new));
            endpoint.setMessageListener(message -> consumer.deliver(message, rabbit));
            registrar.registerEndpoint(endpoint, factory);
        };
    }

    public static final class RabbitTaskConsumer {
        private final JdbcDurableEvents outbox;
        private final DurableTaskDispatcher.Transport local;
        final List<String> queues;

        RabbitTaskConsumer(JdbcDurableEvents outbox, List<TaskEventHandler> handlers) {
            this.outbox = outbox;
            local = DurableTaskDispatcher.local(handlers);
            queues = handlers.stream().filter(TaskEventHandler::enabled).map(TaskEventHandler::topic)
                    .filter(TOPICS::contains).map(RabbitTaskConfiguration::queue).sorted().toList();
        }
        void deliver(Message message, RabbitTemplate rabbit) {
            var props = message.getMessageProperties();
            Object count = props.getHeaders().getOrDefault(RETRY_COUNT, 0);
            if (!(count instanceof Integer retries) || retries < 0 || retries > MAX_RETRIES)
                throw new AmqpRejectAndDontRequeueException("Invalid task retry count");
            try {
                receive(message);
            } catch (IllegalArgumentException invalid) {
                throw new AmqpRejectAndDontRequeueException("Invalid task notification", invalid);
            } catch (Exception failed) {
                if (retries == MAX_RETRIES) throw new AmqpRejectAndDontRequeueException("Task notification retries exhausted", failed);
                try {
                    send(rabbit, RETRY_EXCHANGE, props.getReceivedRoutingKey(), id(message), retries + 1);
                } catch (Exception unconfirmed) {
                    // Never ACK the original while transfer to the retry queue is unconfirmed.
                    if (unconfirmed instanceof InterruptedException) Thread.currentThread().interrupt();
                    else {
                        // A missing retry binding can otherwise spin on the same delivery while the broker is healthy.
                        try { TimeUnit.MILLISECONDS.sleep(250); }
                        catch (InterruptedException stopping) { Thread.currentThread().interrupt(); }
                    }
                    throw new ImmediateRequeueAmqpException("Cannot durably transfer task for retry", unconfirmed);
                }
            }
        }
        private static String id(Message message) {
            if (message.getBody().length != 36) throw new IllegalArgumentException("Invalid task event ID");
            String id = new String(message.getBody(), StandardCharsets.US_ASCII);
            if (!UUID.fromString(id).toString().equalsIgnoreCase(id)) throw new IllegalArgumentException("Invalid task event ID");
            return id;
        }
        public void receive(Message message) throws Exception {
            DurableEvents.Event event = outbox.find(id(message)).orElseThrow(() -> new IllegalArgumentException("Unknown task event"));
            if (!event.topic().equals(message.getMessageProperties().getReceivedRoutingKey())) throw new IllegalArgumentException("Task topic mismatch");
            local.send(event);
        }
    }
}
