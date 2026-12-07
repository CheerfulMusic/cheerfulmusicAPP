package com.qingfeng.music.server.security;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="qf.summit.redis-port",matches="57[0-9]{3}")
class CloudDirectoryBudgetRedisTest {
    private static final String MARKER="fixture-management-token";
    private static final LogtoAccountRouter.Locator CONTACT=LogtoAccountRouter.Locator.of("email","someone@example.test");
    private static final LogtoAccountRouter.Lookup EMPTY=LogtoAccountRouter.Lookup.complete(Set.of());
    private final List<LettuceConnectionFactory> nodes=new ArrayList<>();
    private final AtomicInteger tokenPosts=new AtomicInteger();
    private final AtomicInteger directoryReads=new AtomicInteger();
    private final AtomicInteger responseStatus=new AtomicInteger(200);
    private final String secret=java.util.UUID.randomUUID().toString();
    private String encryptionKey;
    private URI endpoint;
    private HttpServer server;
    private ExecutorService providerWorkers;

    @BeforeEach void provider() throws IOException {
        var key=new byte[32];
        new SecureRandom().nextBytes(key);
        encryptionKey=Base64.getEncoder().encodeToString(key);
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),32);
        providerWorkers=Executors.newFixedThreadPool(8);
        server.setExecutor(providerWorkers);
        server.createContext("/oidc/token",exchange->{
            int generation=tokenPosts.incrementAndGet();
            write(exchange,200,"{\"access_token\":\""+MARKER+generation+"\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
        });
        server.createContext("/api/users",exchange->{
            directoryReads.incrementAndGet();
            int status=responseStatus.get();
            String authorization=exchange.getRequestHeaders().getFirst("Authorization");
            if(authorization==null||!authorization.startsWith("Bearer "+MARKER))status=400;
            if(status==200)exchange.getResponseHeaders().add("Total-Number","0");
            if(status==429)exchange.getResponseHeaders().add("Retry-After","5");
            write(exchange,status,status==200?"[]":"{}");
        });
        server.start();
        // Use separate Redis databases on this dedicated fixture for tests that share the same loopback hostname.
        endpoint=URI.create("http://127.0.0.1:"+server.getAddress().getPort());
    }

    @AfterEach void stop() {
        if(server!=null)server.stop(0);
        if(providerWorkers!=null)providerWorkers.shutdownNow();
        nodes.forEach(LettuceConnectionFactory::destroy);
    }

    @Test void concurrentReplicasShareOneEncryptedTokenAndOneTenantBurst() throws Exception {
        var redis=connect(9);
        var a=directory(redis,1,5,500);
        var b=directory(connect(9),1,5,500);
        // Warm both clients so the measured burst does not include client startup jitter.
        assertEquals(EMPTY,a.lookup(CONTACT));
        assertEquals(EMPTY,b.lookup(CONTACT));
        assertEquals(1,tokenPosts.get());
        var start=new CountDownLatch(1);
        try(var workers=new TestExecutor(16)){
            List<Future<LogtoAccountRouter.Lookup>> attempts=new ArrayList<>();
            for(int i=0;i<16;i++){
                var directory=i%2==0?a:b;
                attempts.add(workers.submit(()->{start.await();return directory.lookup(CONTACT);}));
            }
            start.countDown();
            int accepted=0;
            for(var result:attempts)if(EMPTY.equals(result.get(2,TimeUnit.SECONDS)))accepted++;
            assertEquals(2,accepted);
        }
        assertEquals(1,tokenPosts.get());
        assertEquals(4,directoryReads.get());
        String key=redis.keys("qingfeng:{logto-directory:*}*:token").iterator().next();
        String sealed=redis.opsForValue().get(key);
        assertNotNull(sealed);
        assertFalse(new String(Base64.getDecoder().decode(sealed),StandardCharsets.ISO_8859_1).contains(MARKER));
        assertTrue(redis.getExpire(key)>0);
        System.out.println("One shared Management token POST, four GETs, fourteen rejected by a combined burst of five");
    }

    @Test void newCodesCannotConsumeTheSharedVerificationReserve() {
        var a=directory(connect(8),1,6,250);
        var b=directory(connect(8),1,6,250);
        assertEquals(EMPTY,a.lookup(CONTACT,true));
        assertEquals(EMPTY,b.lookup(CONTACT,true));
        assertEquals(EMPTY,a.lookup(CONTACT,true));
        assertEquals(LogtoAccountRouter.Lookup.busy(),b.lookup(CONTACT,true));
        assertEquals(EMPTY,b.lookup(CONTACT));
        assertEquals(EMPTY,a.lookup(CONTACT));
        assertEquals(LogtoAccountRouter.Lookup.busy(),b.lookup(CONTACT));
        assertEquals(1,tokenPosts.get());
        assertEquals(5,directoryReads.get());
    }

    @Test void coldNodesLimitRefreshToOneProviderCall() throws Exception {
        var a=directory(connect(10),20,40,750);
        var b=directory(connect(10),20,40,750);
        var start=new CountDownLatch(1);
        try(var workers=new TestExecutor(12)){
            List<Future<LogtoAccountRouter.Lookup>> attempts=new ArrayList<>();
            for(int i=0;i<12;i++){
                var directory=i%2==0?a:b;
                attempts.add(workers.submit(()->{start.await();return directory.lookup(CONTACT);}));
            }
            start.countDown();
            for(var result:attempts)assertEquals(EMPTY,result.get(3,TimeUnit.SECONDS));
        }
        assertEquals(1,tokenPosts.get());
        assertEquals(12,directoryReads.get());
    }

    @Test void waitsForRefillThenPausesBothNodesAndRecoversWithoutRetryStorm() throws Exception {
        var a=directory(connect(11),5,2,600);
        var b=directory(connect(11),5,2,600);
        assertEquals(EMPTY,a.lookup(CONTACT));
        long started=System.nanoTime();
        assertEquals(EMPTY,b.lookup(CONTACT));
        var elapsed=Duration.ofNanos(System.nanoTime()-started);
        assertTrue(elapsed.toMillis()>=50&&elapsed.toMillis()<1000,"Refill wait was "+elapsed);

        responseStatus.set(429);
        assertEquals(LogtoAccountRouter.Lookup.unknown(),a.lookup(CONTACT));
        int readsBefore=directoryReads.get();
        responseStatus.set(200);
        assertEquals(LogtoAccountRouter.Lookup.unknown(),b.lookup(CONTACT));
        assertEquals(readsBefore,directoryReads.get());
        Thread.sleep(5100);
        assertEquals(EMPTY,b.lookup(CONTACT));
        assertEquals(1,tokenPosts.get());

        responseStatus.set(401);
        assertEquals(LogtoAccountRouter.Lookup.unknown(),a.lookup(CONTACT));
        responseStatus.set(200);
        assertEquals(EMPTY,b.lookup(CONTACT));
        assertEquals(2,tokenPosts.get());
        System.out.println("Cross-node refill waited "+elapsed.toMillis()+" ms; 429 stopped both nodes and expired; 401 refreshed one token");
    }

    @Test void aLostRedisConnectionCannotFallBackToUnboundedCloudTraffic() {
        var a=directory(connect(12),12,80,750);
        var b=directory(connect(12),12,80,750);
        assertEquals(EMPTY,a.lookup(CONTACT));
        nodes.remove(0).destroy();
        assertEquals(LogtoAccountRouter.Lookup.unknown(),a.lookup(CONTACT));
        assertEquals(1,directoryReads.get());
        assertEquals(EMPTY,b.lookup(CONTACT));
        assertEquals(1,tokenPosts.get());
        assertEquals(2,directoryReads.get());
    }

    private StringRedisTemplate connect(int db) {
        var node=new LettuceConnectionFactory("127.0.0.1",Integer.getInteger("qf.summit.redis-port"));
        node.setDatabase(db);
        node.afterPropertiesSet();
        node.start();
        nodes.add(node);
        return new StringRedisTemplate(node);
    }

    private LogtoDirectory directory(StringRedisTemplate redis,int requests,int burst,int wait) {
        return new LogtoDirectory(endpoint,"https://dummy.example/api","fixture",secret,
            new LogtoDirectory.CloudPolicy(redis,new SharedLoginState(redis,encryptionKey),requests,burst,wait));
    }

    private static void write(HttpExchange exchange,int status,String text) throws IOException {
        var body=text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status,body.length);
        try(var output=exchange.getResponseBody()){output.write(body);}
    }

    private static final class TestExecutor implements AutoCloseable {
        private final ExecutorService workers;
        TestExecutor(int threads){workers=Executors.newFixedThreadPool(threads);}
        <T> Future<T> submit(Callable<T> task){return workers.submit(task);}
        @Override public void close(){workers.shutdownNow();}
    }
}
