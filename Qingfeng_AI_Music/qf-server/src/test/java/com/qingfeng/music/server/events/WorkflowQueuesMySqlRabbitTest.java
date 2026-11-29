package com.qingfeng.music.server.events;

import com.qingfeng.music.creation.QuickCreationRepository;
import com.qingfeng.music.events.WorkflowEvents.Stage;
import com.qingfeng.music.generation.application.ExecutionRepository.Phase;
import com.qingfeng.music.infrastructure.persistence.ai.JdbcAiWorkQueue;
import com.qingfeng.music.infrastructure.persistence.events.JdbcDurableEvents;
import com.qingfeng.music.infrastructure.persistence.generation.*;
import com.qingfeng.music.server.MusicApplication;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in only: isolated, empty MySQL schema and RabbitMQ virtual host, both on loopback. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfSystemProperty(named="qf.summit.rabbit-port", matches="57972")
class WorkflowQueuesMySqlRabbitTest {
    @TempDir Path files;
    private HikariDataSource database;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private JdbcDurableEvents outbox;
    private ExecutionMapper mapper;
    private TaskMapper tasks;
    private CachingConnectionFactory connection;
    private RabbitTemplate rabbit;
    private RabbitAdmin admin;
    private final RabbitTaskConfiguration config = new RabbitTaskConfiguration();
    private String url, vhost, password;

    @BeforeAll void open() throws Exception {
        String schema = System.getProperty("qf.summit.rabbit-schema", "");
        String port = System.getProperty("qf.summit.mysql-port", "");
        vhost = System.getProperty("qf.summit.rabbit-vhost", "");
        password = Objects.requireNonNull(System.getenv("QF_QUEUE_TEST_PASSWORD"));
        assertTrue(port.matches("57[0-9]{3}") && schema.matches("qf_summit_[0-9]+") && vhost.matches("qf_queue_dev_[0-9]+"));
        url = "jdbc:mysql://127.0.0.1:" + port + "/" + schema + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true";
        database = new HikariDataSource();
        database.setJdbcUrl(url);
        database.setUsername("root");
        db = new JdbcTemplate(database);
        assertEquals(System.getProperty("qf.summit.mysql-uuid"), db.queryForObject("SELECT @@server_uuid", String.class));
        assertEquals(Integer.parseInt(port), db.queryForObject("SELECT @@port", Integer.class));
        assertEquals("127.0.0.1", db.queryForObject("SELECT @@bind_address", String.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()", Integer.class));
        Flyway.configure().dataSource(database).locations("classpath:db/migration").load().migrate();
        // The V45 writer guard requires an active schema. This verified empty, disposable DB has no historical balances.
        com.qingfeng.music.server.config.CreditSchemaReadiness.requireInstalled(db);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM payment_order", Integer.class));
        assertEquals(1, db.update("UPDATE p0_credit_cutover_state SET status='ACTIVE',activated_at=CURRENT_TIMESTAMP(6) WHERE id=1 AND status='PREPARING'"));
        tx = new TransactionTemplate(new DataSourceTransactionManager(database));
        outbox = new JdbcDurableEvents(db, tx, true);
        var builder = new SqlSessionFactoryBean();
        builder.setDataSource(database);
        var factory = Objects.requireNonNull(builder.getObject());
        factory.getConfiguration().setMapUnderscoreToCamelCase(true);
        factory.getConfiguration().addMapper(ExecutionMapper.class);
        factory.getConfiguration().addMapper(TaskMapper.class);
        var session = new SqlSessionTemplate(factory);
        mapper = session.getMapper(ExecutionMapper.class);
        tasks = session.getMapper(TaskMapper.class);

        connection = new CachingConnectionFactory("127.0.0.1", 57972);
        connection.setVirtualHost(vhost);
        connection.setUsername("qf_local_queues");
        connection.setPassword(password);
        rabbit = config.durableRabbitTemplate(connection);
        admin = new RabbitAdmin(connection);
        for (String topic : RabbitTaskConfiguration.TOPICS) assertNull(admin.getQueueInfo(RabbitTaskConfiguration.queue(topic)));
        var topology = config.durableTaskQueues();
        topology.getDeclarablesByType(Exchange.class).forEach(admin::declareExchange);
        topology.getDeclarablesByType(org.springframework.amqp.core.Queue.class).forEach(admin::declareQueue);
        topology.getDeclarablesByType(Binding.class).forEach(admin::declareBinding);
    }

    @AfterAll void close() {
        if (connection != null) connection.destroy();
        if (database != null) database.close();
    }
    private static String id() { return UUID.randomUUID().toString(); }

    private String work() {
        String work = id();
        db.update("INSERT INTO creator(id,created_at) VALUES(?,CURRENT_TIMESTAMP)", work);
        db.update("""
            INSERT INTO music_work(id,owner_id,recipient,occasion,story,message,style,title,version,created_at,updated_at)
            VALUES(?,?,'self','OTHER','story','','pop','title',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """, work, work);
        return work;
    }
    private QuickCreationRepository.Entry quick(String work) {
        return new QuickCreationRepository.Entry(id(),work,work,1,id(),"en","QUEUED",id(),id(),null,null,null,null,Instant.now());
    }
    private int events(Stage stage, String task) {
        return db.queryForObject("SELECT COUNT(*) FROM task_event_outbox WHERE topic=? AND payload=?", Integer.class, stage.topic, task);
    }
    private String eventId(String topic, String key) {
        return db.queryForObject("SELECT id FROM task_event_outbox WHERE topic=? AND event_key=?", String.class, topic, key);
    }
    private static void until(BooleanSupplier check, int seconds) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < end) {
            if (check.getAsBoolean()) return;
            Thread.sleep(40);
        }
        assertTrue(check.getAsBoolean(), "Timed out waiting for the durable state transition");
    }
    private ConfigurableApplicationContext app(String role) {
        return new SpringApplicationBuilder(MusicApplication.class).registerShutdownHook(false).run(
            "--spring.profiles.active=mysql," + role, "--spring.config.location=classpath:/",
            "--server.address=127.0.0.1", "--server.port=0",
            "--spring.datasource.url=" + url, "--spring.datasource.username=root", "--spring.datasource.password=",
            "--qingfeng.credits.writer-fence.enabled=true",
            "--qingfeng.credits.writer-fence.expected-database=" + System.getProperty("qf.summit.rabbit-schema"),
            "--qingfeng.credits.writer-fence.expected-port=" + System.getProperty("qf.summit.mysql-port"),
            "--spring.flyway.enabled=false", "--spring.rabbitmq.host=127.0.0.1", "--spring.rabbitmq.port=57972",
            "--spring.rabbitmq.virtual-host=" + vhost, "--spring.rabbitmq.username=qf_local_queues",
            "--spring.rabbitmq.password=" + password, "--qingfeng.events.dispatcher-enabled=false",
            "--qingfeng.events.rabbit.consumers=1", "--qingfeng.generation.enabled=true",
            "--qingfeng.generation.submit-workers=0", "--qingfeng.generation.query-workers=1", "--qingfeng.generation.archive-workers=0",
            "--qingfeng.generation.vocal-adjustment-worker-enabled=false", "--qingfeng.ai.capacity.worker-lanes=",
            "--qingfeng.quick.workers=1", "--qingfeng.quick.scan-ms=60000", "--qingfeng.payment.inbox.scheduler-enabled=false",
            "--qingfeng.agent.retrieval.enabled=false", "--qingfeng.cover.ai.scheduler-enabled=false",
            "--qingfeng.cover.automatic.scheduler-enabled=false", "--qingfeng.lyrics.preparation.scheduler-enabled=false",
            "--qingfeng.media.directory=" + files.resolve("media"), "--qingfeng.media.staging-directory=" + files.resolve("staging"));
    }

    @Test @Order(1) void realApiPublishesAndOnlyEligibleWorkerConsumesAndAdvancesQuick() throws Exception {
        String sentinel = work();
        var repo = new JdbcQuickCreationRepository(db, tx);
        var first = repo.create(quick(sentinel));
        db.update("UPDATE music_work SET version=2 WHERE id=?", sentinel);
        try (var api = app("api"); var worker = app("worker")) {
            assertTrue(api.getBean(RabbitListenerEndpointRegistry.class).getListenerContainers().isEmpty());
            var container = (SimpleMessageListenerContainer) worker.getBean(RabbitListenerEndpointRegistry.class)
                    .getListenerContainer("qingfeng-durable-worker");
            assertNotNull(container);
            assertEquals(Set.of(RabbitTaskConfiguration.queue(Stage.QUERY.topic), RabbitTaskConfiguration.queue(Stage.QUICK.topic)),
                    Set.of(container.getQueueNames()));
            // Wait for the worker's sole startup scan. Its next periodic scan is one minute away.
            until(() -> "FAILED".equals(repo.find(sentinel, first.id()).orElseThrow().status()), 8);
            String owner = work();
            var request = quick(owner);
            var apiRepo = api.getBean(QuickCreationRepository.class);
            apiRepo.create(request);
            db.update("UPDATE music_work SET version=2 WHERE id=?", owner);
            assertEquals(1, events(Stage.QUICK, request.id()));
            var apiEvents = api.getBean(JdbcDurableEvents.class);
            try (var relay = new DurableTaskDispatcher(apiEvents, api.getBean(DurableTaskDispatcher.Transport.class))) {
                relay.poll();
            }
            until(() -> "FAILED".equals(repo.find(owner, request.id()).orElseThrow().status()), 8);
            assertEquals("WORK_VERSION_CONFLICT", repo.find(owner, request.id()).orElseThrow().errorCode());
            // Replaying the very same receipt cannot create a music order or advance the terminal workflow.
            var event = outbox.find(eventId(Stage.QUICK.topic, request.id() + ":created")).orElseThrow();
            config.rabbitTaskTransport(rabbit).send(event);
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM generation_task WHERE work_id=?", Integer.class, owner));
        }
    }

    @Test @Order(2) void outboxCommitsWithLyricsAndQuickAndUsesThePersistedDueTime() {
        var flow = new JdbcQuickCreationRepository(db, tx, ignored -> {}, outbox.workflowEvents());
        var lane = new JdbcAiWorkQueue(db, tx, Duration.ofSeconds(90), outbox.workflowEvents());
        String owner = work();
        var request = quick(owner);
        String key = request.lyricsKey();
        var limits = new JdbcAiWorkQueue.Limits(3, 4, Duration.ofMinutes(1));
        tx.executeWithoutResult(status -> {
            flow.create(request);
            lane.submit(JdbcAiWorkQueue.Lane.LYRICS, owner, owner, key, "lyrics", limits, job -> {});
            status.setRollbackOnly();
        });
        assertTrue(flow.find(owner, request.id()).isEmpty());
        assertTrue(lane.find(JdbcAiWorkQueue.Lane.LYRICS, owner, owner, key).isEmpty());
        assertEquals(0, events(Stage.QUICK, request.id()));
        String lyric = JdbcAiWorkQueue.identity(JdbcAiWorkQueue.Lane.LYRICS, owner, key);
        assertEquals(0, events(Stage.LYRICS, lyric));
        for (int i=0; i<2; i++) {
            flow.create(request);
            lane.submit(JdbcAiWorkQueue.Lane.LYRICS, owner, owner, key, "lyrics", limits, job -> {});
        }
        assertEquals(1, events(Stage.QUICK, request.id()));
        assertEquals(1, events(Stage.LYRICS, lyric));
        String token = id();
        assertTrue(flow.claim(owner, request.id(), token).isPresent());
        assertTrue(flow.checkpoint(request.id(), token, "WRITING", null, null, null, 5));
        flow.release(request.id(), id());
        assertEquals(1, events(Stage.QUICK, request.id()));
        flow.release(request.id(), token);
        assertEquals(2, events(Stage.QUICK, request.id()));
        assertEquals(db.queryForObject("SELECT next_attempt_at FROM quick_creation WHERE id=?", Timestamp.class, request.id()),
                db.queryForObject("SELECT next_attempt_at FROM task_event_outbox WHERE id=?", Timestamp.class,
                        eventId(Stage.QUICK.topic, request.id()+":"+token)));
        assertTrue(db.queryForObject("SELECT next_attempt_at>TIMESTAMPADD(SECOND,25,CURRENT_TIMESTAMP(6)) FROM quick_creation WHERE id=?",Boolean.class,request.id()));
        var job = lane.claim(JdbcAiWorkQueue.Lane.LYRICS, JdbcAiWorkQueue.Stage.START, limits).orElseThrow();
        lane.waitFor(job, JdbcAiWorkQueue.Stage.START, Duration.ZERO);
        lane.waitFor(job, JdbcAiWorkQueue.Stage.START, Duration.ofMinutes(1));
        assertEquals(2, events(Stage.LYRICS, lyric));
        assertEquals(db.queryForObject("SELECT next_attempt_at FROM ai_capacity_job WHERE id=?", Timestamp.class, lyric),
                db.queryForObject("SELECT next_attempt_at FROM task_event_outbox WHERE id=?", Timestamp.class,
                        eventId(Stage.LYRICS.topic, lyric+":"+job.token())));
        var resumed = lane.claim(JdbcAiWorkQueue.Lane.LYRICS, JdbcAiWorkQueue.Stage.START, limits).orElseThrow();
        lane.finish(job, JdbcAiWorkQueue.State.FAILED, "STALE");
        assertEquals(2, events(Stage.QUICK, request.id()));
        lane.finish(resumed, JdbcAiWorkQueue.State.SUCCEEDED, null);
        lane.finish(resumed, JdbcAiWorkQueue.State.SUCCEEDED, null);
        assertEquals(3, events(Stage.QUICK, request.id()));
        assertTrue(flow.claim(owner, request.id(), id()).isPresent());
    }

    private void insertMusic(String owner, String key, String task, String route) {
        db.update("INSERT INTO lyric_revision(id,work_id,work_version,title,lyrics,source,confirmed,created_at) VALUES(?,?,1,'title','text','MANUAL',TRUE,CURRENT_TIMESTAMP)",owner,owner);
        db.update("""
            INSERT INTO generation_task(id,work_id,revision_id,work_version,request_key,title,lyrics,style,provider,status,created_at,updated_at,next_attempt_at)
            VALUES(?,?,?,1,?,'title','text','pop',?,'QUEUED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """,task,owner,owner,key,route);
    }

    @Test @Order(3) void receiptPollAndArchiveSignalsFollowFencedMusicTransitions() {
        var repo = new MyBatisExecutionRepository(mapper).withCredits(db, tx, null).withWorkflowEvents(outbox.workflowEvents());
        String owner=work(), task=id(), route="kie-suno:queue-dev";
        insertMusic(owner,id(),task,route);
        Instant now=Instant.now().plusSeconds(1), next=now.plusSeconds(60);
        outbox.musicReady(task,next);
        assertTrue(outbox.claim(Duration.ofSeconds(10), List.of(Stage.SUBMIT.topic)).isEmpty());
        String submit=id();
        assertTrue(repo.claim(route,submit,now,now.plusSeconds(60),Phase.SUBMIT,4).isPresent());
        assertTrue(repo.startSubmission(task,submit,now));
        repo.unknown(task,submit,"SUBMISSION_UNKNOWN",now);
        assertFalse(repo.deferUnaccepted(task,submit,"RATE",now,next));
        repo.release(task,submit);
        assertTrue(repo.claim(route,id(),next,next.plusSeconds(60),Phase.SUBMIT,4).isEmpty());
        assertEquals(0, events(Stage.QUERY,task));
        repo.accepted(task,"existing-receipt",now,next);
        repo.accepted(task,"existing-receipt",now,next);
        assertEquals(1, events(Stage.QUERY,task));
        String query=id();
        assertTrue(repo.claim(route,query,next,next.plusSeconds(60),Phase.QUERY,4).isPresent());
        repo.running(task,id(),1,"QUERY_RETRY",next,next);
        assertEquals(1, events(Stage.QUERY,task));
        repo.running(task,query,0,null,next,next);
        repo.release(task,query);
        assertEquals(2, events(Stage.QUERY,task));
        String result=id();
        assertTrue(repo.claim(route,result,next,next.plusSeconds(60),Phase.QUERY,4).isPresent());
        repo.saving(task,result,"https://audio.invalid/ready",next);
        repo.release(task,result);
        assertEquals(1, events(Stage.ARCHIVE,task));
        String archive=id();
        assertTrue(repo.claim(route,archive,next,next.plusSeconds(60),Phase.ARCHIVE,4).isPresent());
        repo.archiveFailed(task,id(),1,false,next,next);
        repo.archiveFailed(task,archive,1,false,next,next);
        repo.release(task,archive);
        assertEquals(2, events(Stage.ARCHIVE,task));
        assertEquals(1, db.queryForObject("SELECT submit_attempts FROM generation_task WHERE id=?", Integer.class, task));
    }

    @Test @Order(4) void unroutablePublishRecoversAndIndependentRelaysSkipLockedRows() throws Exception {
        String topic="semantic.index", route=RabbitTaskConfiguration.queue(topic);
        var binding = new Binding(route, Binding.DestinationType.QUEUE, RabbitTaskConfiguration.EXCHANGE, topic, null);
        String first=id(), second=id();
        outbox.publish(topic,first,first);
        admin.removeBinding(binding);
        try (var relay = new DurableTaskDispatcher(outbox, config.rabbitTaskTransport(rabbit), 16, List.of(topic))) {
            try {
                relay.poll();
                assertEquals("READY", db.queryForObject("SELECT state FROM task_event_outbox WHERE id=?",String.class,eventId(topic,first)));
            } finally { admin.declareBinding(binding); }
            db.update("UPDATE task_event_outbox SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE id=?",eventId(topic,first));
            outbox.publish(topic,second,second);
            var executor = Executors.newSingleThreadExecutor();
            JdbcDurableEvents.Claimed stale;
            try {
                stale = tx.execute(status -> {
                    db.queryForObject("SELECT id FROM task_event_outbox WHERE id=? FOR UPDATE",String.class,eventId(topic,first));
                    var future=executor.submit(() -> outbox.claim(Duration.ofSeconds(30),List.of(topic)).orElseThrow());
                    try { return future.get(3,TimeUnit.SECONDS); }
                    catch (Exception failure) { throw new AssertionError(failure); }
                });
            } finally { executor.shutdownNow(); }
            assertEquals(second,stale.event().key());
            String expire = "UPDATE task_event_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE id=?";
            db.update(expire,stale.event().id());
            var recovered=outbox.claim(Duration.ofSeconds(30),List.of(topic)).orElseThrow();
            assertEquals(stale.event().id(),recovered.event().id());
            assertNotEquals(stale.token(),recovered.token());
            outbox.delivered(stale);
            assertEquals("SENDING",db.queryForObject("SELECT state FROM task_event_outbox WHERE id=?",String.class,stale.event().id()));
            db.update(expire,recovered.event().id());
            relay.poll();
            Set<String> received=new HashSet<>();
            for(int i=0;i<2;i++) {
                var msg=rabbit.receive(route,4000);
                assertNotNull(msg);
                assertEquals(MessageDeliveryMode.PERSISTENT,msg.getMessageProperties().getReceivedDeliveryMode());
                received.add(new String(msg.getBody(),StandardCharsets.US_ASCII));
            }
            assertEquals(Set.of(eventId(topic,first),eventId(topic,second)),received);
        }
    }

    @Test @Order(6) void taskStatusSurvivesMissingPreviewSchemaAndWithdrawnCandidatesStayHidden() {
        String owner=work(), task=id(), key=id(), asset=id();
        insertMusic(owner,key,task,"kie-suno");
        db.update("UPDATE generation_task SET status='SAVING' WHERE id=?", task);
        db.update("""
            INSERT INTO media_asset(id,work_id,storage_key,origin,content_type,byte_size,sha256,created_at,generation_task_id)
            VALUES(?,?,?,'GENERATED','audio/mpeg',128,?,CURRENT_TIMESTAMP,?)
            """,asset,owner,asset,"0".repeat(64),task);
        var legacy = new MyBatisTaskRepository(tasks);
        assertNull(legacy.findRequest(owner,key).orElseThrow().previewAssetId());
        assertEquals(task,legacy.list(owner).get(0).id());
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/optional/audio_version_annotations.sql")).execute(database);
        var current = new MyBatisTaskRepository(tasks);
        assertEquals(asset,current.findRequest(owner,key).orElseThrow().previewAssetId());
        db.update("INSERT INTO media_asset_annotation(asset_id,deleted_at) VALUES(?,CURRENT_TIMESTAMP(6))",asset);
        assertNull(current.list(owner).get(0).previewAssetId());
    }

    @Test @Order(5) void databaseOutageUsesThreeBrokerRetriesAndMalformedTrafficGoesStraightToDead() throws Exception {
        String topic=Stage.ARCHIVE.topic, queue=RabbitTaskConfiguration.queue(topic), task=id();
        outbox.publish(topic,task,task);
        var event=outbox.find(eventId(topic,task)).orElseThrow();
        var disconnected=new HikariDataSource();
        disconnected.setJdbcUrl(url);
        disconnected.setUsername("root");
        try (var verified=disconnected.getConnection()) { assertTrue(verified.isValid(2)); }
        disconnected.close();
        var unavailable=new JdbcDurableEvents(new JdbcTemplate(disconnected),new TransactionTemplate(new DataSourceTransactionManager(disconnected)));
        var consumer=new RabbitTaskConfiguration.RabbitTaskConsumer(unavailable, List.of());
        var listener=new SimpleMessageListenerContainer(connection);
        listener.setQueueNames(queue);
        listener.setPrefetchCount(1);
        listener.setDefaultRequeueRejected(false);
        listener.setMessageListener((MessageListener) message -> consumer.deliver(message,rabbit));
        listener.start();
        try {
            rabbit.send(RabbitTaskConfiguration.EXCHANGE,topic,new Message(new byte[]{1}));
            var poison=rabbit.receive(queue+".dead",5000);
            assertNotNull(poison);
            assertNull(poison.getMessageProperties().getHeaders().get(RabbitTaskConfiguration.RETRY_COUNT));
            var retryBinding = new Binding(queue+".retry", Binding.DestinationType.QUEUE,
                    RabbitTaskConfiguration.RETRY_EXCHANGE, topic, null);
            var returned = new CountDownLatch(1);
            rabbit.setReturnsCallback(failure -> {
                if (RabbitTaskConfiguration.RETRY_EXCHANGE.equals(failure.getExchange())
                        && event.id().equals(failure.getMessage().getMessageProperties().getMessageId())) returned.countDown();
            });
            admin.removeBinding(retryBinding);
            try {
                config.rabbitTaskTransport(rabbit).send(event);
                assertTrue(returned.await(5,TimeUnit.SECONDS), "Broker must return the unroutable retry");
            } finally { admin.declareBinding(retryBinding); }
            // No new publish from the test: the consumer must retain and redeliver the original.
            until(() -> admin.getQueueInfo(queue+".retry").getMessageCount()>0,5);
            var dead=rabbit.receive(queue+".dead",25000);
            assertNotNull(dead);
            assertEquals(event.id(),new String(dead.getBody(),StandardCharsets.US_ASCII));
            assertEquals(RabbitTaskConfiguration.MAX_RETRIES,dead.getMessageProperties().getHeaders().get(RabbitTaskConfiguration.RETRY_COUNT));
            assertEquals(0,admin.getQueueInfo(queue+".retry").getMessageCount());
        } finally { listener.stop(); listener.destroy(); }
    }
}
