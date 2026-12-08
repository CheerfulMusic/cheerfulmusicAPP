package com.qingfeng.music.server.security;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="qf.summit.redis-port",matches="57[0-9]{3}")
class SharedLoginStateRedisTest {
    private final List<LettuceConnectionFactory> nodes=new ArrayList<>();
    private StringRedisTemplate connect() {
        int port=Integer.getInteger("qf.summit.redis-port");
        var node=new LettuceConnectionFactory("127.0.0.1",port);
        node.setDatabase(14);
        node.afterPropertiesSet();node.start();
        nodes.add(node);
        return new StringRedisTemplate(node);
    }
    @AfterEach void stop(){nodes.forEach(LettuceConnectionFactory::destroy);}
    private static String freshKey(){
        byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
    private static String binding(){return UUID.randomUUID().toString().replace("-","").repeat(2);}

    @Test void anotherNodeRestoresCookieAttributesAndConsumesAnEncryptedFlow() throws Exception {
        var first=connect();var second=connect();String key=freshKey(), binding=binding();
        var a=new SharedLoginState(first,key);
        var b=new SharedLoginState(second,key);
        var origin=URI.create("https://login.example.org/");
        var cookies=new NativeFlowCookies(origin);
        String marker=UUID.randomUUID().toString();
        cookies.put(origin.resolve("api/experience"),Map.of("Set-Cookie",List.of(
                "interaction="+marker+"; Path=/api; Max-Age=120; HttpOnly; Secure",
                "finished=yes; Path=/; Max-Age=0")));
        var snapshot=new LogtoNativeClient.Interaction.Snapshot(origin.toString(),binding(),binding(),binding(),cookies.snapshot());
        var json=new ObjectMapper();byte[] bytes=json.writeValueAsBytes(snapshot);
        var claim=a.take(binding);assertNull(claim.original());
        assertThrows(SharedLoginState.Busy.class,()->b.take(binding));
        long expires=System.currentTimeMillis()+60000;
        claim.finish(bytes,expires);
        String redisKey="qingfeng:{native-login:"+binding+"}:pending";
        String envelope=second.opsForValue().get(redisKey);
        assertNotNull(envelope);
        assertFalse(new String(Base64.getDecoder().decode(envelope),StandardCharsets.ISO_8859_1).contains(marker));
        assertTrue(second.getExpire(redisKey,java.util.concurrent.TimeUnit.MILLISECONDS)<=60000);
        // Recreate the service with a second connection, as after a restart between send and verify.
        var next=b.take(binding);
        var decoded=json.readValue(next.original(),LogtoNativeClient.Interaction.Snapshot.class);
        var restored=LogtoNativeClient.Interaction.restore(decoded,origin.toString()).snapshot();
        assertEquals(snapshot.verifier(),restored.verifier());assertEquals(snapshot.nonce(),restored.nonce());
        assertThrows(IllegalArgumentException.class,()->LogtoNativeClient.Interaction.restore(decoded,"https://different.example.org"));
        assertEquals(1,restored.cookies().size());
        var c=restored.cookies().get(0);
        assertEquals(marker,c.value());assertTrue(c.httpOnly());assertTrue(c.secure());assertEquals("/api",c.path());
        assertEquals(snapshot.cookies().get(0).expiresAt(),c.expiresAt());
        next.finish(null,0);
        var consumed=a.take(binding);assertNull(consumed.original());consumed.finish(null,0);
    }

    @Test void staleLeaseAndMovedCiphertextCannotReviveAConsumedFlow() {
        var redis=connect();var store=new SharedLoginState(redis,freshKey());
        String one=binding(),two=binding();
        var a=store.take(one);
        String prefix="qingfeng:{native-login:"+one+"}";
        redis.expire(prefix+":lock",Duration.ofMillis(1));
        for (int i=0;i<100 && Boolean.TRUE.equals(redis.hasKey(prefix+":lock"));i++)
            java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
        var b=store.take(one);
        assertThrows(SharedLoginState.Unavailable.class,a::ensureOwned);
        b.ensureOwned();b.finish(new byte[]{1,2,3},System.currentTimeMillis()+30000);
        assertThrows(SharedLoginState.Unavailable.class,()->a.finish(new byte[]{4},System.currentTimeMillis()+30000));
        String other="qingfeng:{native-login:"+two+"}:pending";
        redis.opsForValue().set(other,Objects.requireNonNull(redis.opsForValue().get(prefix+":pending")),Duration.ofSeconds(30));
        assertThrows(SharedLoginState.Unavailable.class,()->store.take(two));
        var read=store.take(one);assertArrayEquals(new byte[]{1,2,3},read.original());read.finish(null,0);
    }

    @Test void publicApiSharesMinuteBucketAndRejectsRequestsOverBudget() {
        var first=new RedisApiRateGate(connect());
        var second=new RedisApiRateGate(connect());
        String key="test:"+binding();
        assertTrue(first.allow(key,2));
        assertTrue(second.allow(key,2));
        assertFalse(first.allow(key,2));
    }

    @Test void latestCallbackSurvivesStaleBrowserTabsAndCanOnlyBeConsumedOnce() {
        var first=connect();
        String key=freshKey(),subject=binding(),previous=binding(),current=binding();
        var a=new SharedLoginState(first,key);
        var b=new SharedLoginState(connect(),key);
        var purpose=SharedLoginState.Purpose.OAUTH_CALLBACK;
        long end=System.currentTimeMillis()+60000;
        a.save(purpose,subject,previous,new byte[]{1},end);
        a.save(purpose,subject,current,new byte[]{2},end);
        assertNull(b.find(purpose,subject,previous,true));
        assertNull(b.find(purpose,binding(),current,true));
        assertNull(b.find(SharedLoginState.Purpose.GUEST_ASSOCIATION,subject,current,true));
        assertArrayEquals(new byte[]{2},b.find(purpose,subject,current,false));
        assertArrayEquals(new byte[]{2},b.find(purpose,subject,current,true));
        assertNull(a.find(purpose,subject,current,true));
    }

    @Test void directoryProbesShareAnIpBudgetWithoutSpendingCodeQuotas() {
        var policy=new LoginTrafficPolicy(100,100,100,2,100,10000,10000);
        var a=NativeLoginRateLimiter.shared(policy,connect());
        var b=NativeLoginRateLimiter.shared(policy,connect());
        String ip=UUID.randomUUID().toString(),recipient=UUID.randomUUID()+"@example.org";

        a.acquireRoutedCodeRequest(ip,true);
        b.acquireRoutedCodeRequest(ip,true);
        assertThrows(NativeLoginRateLimiter.Limited.class,()->b.acquireRoutedCodeRequest(ip,true));
        b.acquire(ip,recipient,true);
        assertThrows(NativeLoginRateLimiter.Limited.class,()->a.acquire(ip,recipient,true));
    }

    @Test void recipientCooldownAndVerificationLimitsHoldAcrossIndependentClients() {
        var policy=new LoginTrafficPolicy(100,100,100,1000,1000,10000,10000);
        var a=NativeLoginRateLimiter.shared(policy,connect());var b=NativeLoginRateLimiter.shared(policy,connect());
        String recipient=UUID.randomUUID()+"@example.org",ip=UUID.randomUUID().toString();
        a.acquire(ip,recipient,true);
        assertThrows(NativeLoginRateLimiter.Limited.class,()->b.acquire(ip,recipient.toUpperCase(Locale.ROOT),true));
        for(int i=0;i<15;i++)(i%2==0 ? a : b).acquire(ip,recipient,false);
        assertThrows(NativeLoginRateLimiter.Limited.class,()->b.acquire(ip,recipient,false));
    }
    @Test void inviteFailuresShareOneBudgetAcrossNodes() throws Exception {
        String key=freshKey(), ip=binding();
        var a=new RedisLoginAdmission(connect(),key);
        var b=new RedisLoginAdmission(connect(),key);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            // The actual counter resets at the Redis clock minute boundary.
            long remaining=60000-System.currentTimeMillis()%60000;
            if (remaining<2500) Thread.sleep(remaining+10);
            assertTrue(a.allowInvite(ip,5,false));
            var calls=new ArrayList<java.util.concurrent.Callable<Boolean>>();
            for(int i=0;i<16;i++){
                var node=i%2==0?a:b;
                calls.add(()->node.allowInvite(ip,5,true));
            }
            int accepted=0;
            for(var result:pool.invokeAll(calls)) if(result.get()) accepted++;
            assertEquals(5,accepted);
            assertFalse(b.allowInvite(ip,5,false));
            assertTrue(b.allowInvite(binding(),5,false));
        } finally { pool.shutdownNow(); }
    }

    @Test void venueAndBrowserBudgetsRemainAtomicAcrossTwoNodes() throws Exception {
        String key = freshKey(), ip = binding(), firstBrowser = binding(), newcomer = binding();
        var a = new RedisLoginAdmission(connect(), key);
        var b = new RedisLoginAdmission(connect(), key);
        long remaining = 60_000 - System.currentTimeMillis() % 60_000;
        if (remaining < 3_000) Thread.sleep(remaining + 10);
        assertTrue(a.allowInvite(ip, 8, firstBrowser, 2, true));
        assertTrue(b.allowInvite(ip, 8, firstBrowser, 2, true));
        assertFalse(a.allowInvite(ip, 8, firstBrowser, 2, false));
        assertTrue(b.allowInvite(ip, 8, newcomer, 2, false));

        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var calls = new ArrayList<java.util.concurrent.Callable<Boolean>>();
            for (int i = 0; i < 20; i++) {
                var node = i % 2 == 0 ? a : b;
                calls.add(() -> node.allowInvite(ip, 8, binding(), 2, true));
            }
            int accepted = 0;
            for (var result : pool.invokeAll(calls)) if (result.get()) accepted++;
            assertEquals(6, accepted);
            assertFalse(b.allowInvite(ip, 8, newcomer, 2, false));
            assertFalse(a.allowInvite(ip, 8, false));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void smsReceiptSuppressesRedeliveryAcrossNodesAndRetainsUncertainResults() {
        String key=freshKey(),phone=binding(),receipt=binding(),ip=binding();
        var a=new RedisLoginAdmission(connect(),key);
        var b=new RedisLoginAdmission(connect(),key);
        var reservation=a.reserveSms(phone,receipt,ip,2000,60);
        assertNotNull(reservation);
        assertEquals(503,assertThrows(SmsBridgeService.Failure.class,()->b.reserveSms(phone,receipt,ip,2000,60)).status());
        reservation.finish(true);
        assertNull(b.reserveSms(phone,receipt,ip,2000,60));
        assertEquals(429,assertThrows(SmsBridgeService.Failure.class,()->b.reserveSms(phone,binding(),ip,2000,60)).status());
        String anotherPhone=binding(),anotherReceipt=binding();
        b.reserveSms(anotherPhone,anotherReceipt,ip,2000,60).finish(false);
        assertEquals(503,assertThrows(SmsBridgeService.Failure.class,()->a.reserveSms(anotherPhone,anotherReceipt,ip,2000,60)).status());
    }

}
