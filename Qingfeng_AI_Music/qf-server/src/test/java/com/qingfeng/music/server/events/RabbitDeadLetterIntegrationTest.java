package com.qingfeng.music.server.events;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Exchange;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Dead-letter contract for the durable task queues. Runs only against the isolated
 * local broker, never the application's configured RabbitMQ instance.
 */
@EnabledIfEnvironmentVariable(named = "QF_TEST_RABBIT_PORT", matches = "15673")
class RabbitDeadLetterIntegrationTest {

    static final String TOPIC = "music.ready";
    static final String QUEUE = RabbitTaskConfiguration.queue(TOPIC);
    static final String DEAD = QUEUE + ".dead";

    CachingConnectionFactory connection;
    RabbitTemplate rabbit;
    RabbitAdmin admin;

    @BeforeEach
    void setup() {
        connection = new CachingConnectionFactory("127.0.0.1", 15673);
        connection.setUsername("guest");
        connection.setPassword("guest");
        rabbit = new RabbitTaskConfiguration().durableRabbitTemplate(connection);
        admin = new RabbitAdmin(connection);
        var declarations = new RabbitTaskConfiguration().durableTaskQueues();
        for (var exchange : declarations.getDeclarablesByType(Exchange.class)) admin.declareExchange(exchange);
        for (var queue : declarations.getDeclarablesByType(Queue.class)) admin.declareQueue(queue);
        for (var binding : declarations.getDeclarablesByType(Binding.class)) admin.declareBinding(binding);
        admin.purgeQueue(QUEUE, true);
        admin.purgeQueue(DEAD, true);
    }

    @AfterEach
    void close() {
        if (connection != null) connection.destroy();
    }

    @Test
    void rejectedMessageLandsInTheDeadQueueWithItsOriginalBody() throws Exception {
        rabbit.convertAndSend(RabbitTaskConfiguration.EXCHANGE, TOPIC, "dead-letter-probe",
                message -> {
                    message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                    return message;
                });
        rabbit.execute(channel -> {
            var received = awaitMessage(channel, QUEUE);
            assertNotNull(received, "message should reach the primary queue");
            channel.basicNack(received.getEnvelope().getDeliveryTag(), false, false);
            return null;
        });
        var dead = rabbit.receive(DEAD, 5000);
        assertNotNull(dead, "rejected message should be dead-lettered");
        assertEquals("dead-letter-probe", new String(dead.getBody(), StandardCharsets.UTF_8));
        assertEquals(TOPIC, dead.getMessageProperties().getReceivedRoutingKey());
        assertNull(rabbit.receive(QUEUE, 500), "primary queue must not retain the rejected message");
    }

    private static com.rabbitmq.client.GetResponse awaitMessage(com.rabbitmq.client.Channel channel, String queue)
            throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            var received = channel.basicGet(queue, false);
            if (received != null) return received;
            Thread.sleep(50);
        }
        return null;
    }
}
