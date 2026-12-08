package com.qingfeng.music.server.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Shares the Management API allowance, refresh lease and cooldown across API replicas. */
final class RedisCloudDirectoryBudget {
    private static final DefaultRedisScript<Long> RESERVE=new DefaultRedisScript<>("""
        if redis.call('EXISTS',KEYS[2])==1 then return -1 end
        if redis.replicate_commands then redis.replicate_commands() end
        local clock=redis.call('TIME')
        local now=tonumber(clock[1])*1000+math.floor(tonumber(clock[2])/1000)
        local rate=tonumber(ARGV[1])
        local cap=tonumber(ARGV[2])*1000
        local old=redis.call('HMGET',KEYS[1],'time','tokens')
        local last=tonumber(old[1]) or now
        local tokens=math.min(cap,(tonumber(old[2]) or cap)+rate*math.max(0,now-last))
        local minimum=1000+tonumber(ARGV[3])*1000
        if tokens<minimum then return math.ceil((minimum-tokens)/rate) end
        redis.call('HSET',KEYS[1],'time',math.max(now,last),'tokens',tokens-1000)
        redis.call('PEXPIRE',KEYS[1],math.ceil(cap/rate)+1000)
        return 0
        """,Long.class);
    private static final DefaultRedisScript<Long> PAUSE=new DefaultRedisScript<>("""
        if redis.call('PTTL',KEYS[1])<tonumber(ARGV[1]) then
            redis.call('PSETEX',KEYS[1],ARGV[1],'1')
        end
        return 1
        """,Long.class);
    private static final DefaultRedisScript<Long> FINISH_REFRESH=new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1])~=ARGV[1] then return 0 end
        if tonumber(ARGV[2])>0 then redis.call('PSETEX',KEYS[2],ARGV[2],ARGV[3]) end
        redis.call('DEL',KEYS[1])
        return 1
        """,Long.class);
    private static final DefaultRedisScript<Long> INVALIDATE=new DefaultRedisScript<>("""
        if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end
        return 0
        """,Long.class);
    private static final Duration REFRESH_LEASE=Duration.ofSeconds(6);
    private static final int POLL_MILLIS=25;
    private final StringRedisTemplate redis;
    private final SharedLoginState cipher;
    private final List<String> bucketAndPause, refreshAndToken;
    private final String pauseKey, refreshKey, tokenKey;
    private final String rate, capacity, codeStartReserve;
    private final long maxWaitMillis;
    // Cap request and waiter occupancy even when an upstream dependency is slow.
    private final Semaphore slots=new Semaphore(32);

    RedisCloudDirectoryBudget(String tenant,String credentialId,StringRedisTemplate redis,SharedLoginState cipher,
                              int rate,int burst,int maxWaitMillis) {
        if(rate<1||rate>1000||burst<1||burst>10000||maxWaitMillis<0||maxWaitMillis>1000)
            throw new IllegalArgumentException("Invalid Cloud Management budget");
        this.redis=redis;
        this.cipher=cipher;
        this.rate=Integer.toString(rate);
        this.capacity=Integer.toString(burst);
        this.codeStartReserve=Integer.toString(burst/3);
        this.maxWaitMillis=maxWaitMillis;
        String prefix="qingfeng:{logto-directory:"+SharedLoginState.fingerprint(tenant)+"}:";
        pauseKey=prefix+"pause";
        bucketAndPause=List.of(prefix+"bucket",pauseKey);
        String credentials=prefix+SharedLoginState.fingerprint(credentialId);
        refreshKey=credentials+":refresh";
        tokenKey=credentials+":token";
        refreshAndToken=List.of(refreshKey,tokenKey);
    }

    boolean tryEnter() { return slots.tryAcquire(); }
    void leave() { slots.release(); }
    long deadline() { return System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(maxWaitMillis); }

    void reserve(long deadline) throws IOException,InterruptedException {
        reserve(deadline,false);
    }

    // New codes leave room in the same tenant bucket for users who already have a code.
    void reserve(long deadline,boolean startingCode) throws IOException,InterruptedException {
        while(true) {
            Long wait=redis.execute(RESERVE,bucketAndPause,rate,capacity,startingCode?codeStartReserve:"0");
            if(wait==null||wait<0)throw unavailable();
            if(wait==0)return;
            if(!await(deadline,wait))throw new CapacityExceeded();
        }
    }

    static final class CapacityExceeded extends IOException {}

    record Token(String value,String sealed) {
        @Override public String toString(){return "Cloud Management token";}
    }

    interface FetchToken { LogtoDirectory.AccessToken fetch() throws IOException,InterruptedException; }

    Token token(long deadline,FetchToken fetch) throws IOException,InterruptedException {
        while(true) {
            Token cached=read();
            if(cached!=null)return cached;
            String owner=UUID.randomUUID().toString();
            if(Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(refreshKey,owner,REFRESH_LEASE))){
                boolean published=false;
                try{
                    cached=read();
                    if(cached!=null)return cached;
                    reserve(deadline);
                    var fetched=fetch.fetch();
                    String sealed=cipher.encrypt(tokenKey,fetched.value().getBytes(StandardCharsets.UTF_8));
                    Long stored=redis.execute(FINISH_REFRESH,refreshAndToken,owner,
                        Long.toString(Duration.ofSeconds(fetched.cacheSeconds()).toMillis()),sealed);
                    if(!Long.valueOf(1).equals(stored))throw unavailable();
                    published=true;
                    return new Token(fetched.value(),sealed);
                }finally{
                    // Fencing prevents a late refresh or release from replacing its successor.
                    if(!published)redis.execute(FINISH_REFRESH,refreshAndToken,owner,"0","");
                }
            }
            if(!await(deadline,POLL_MILLIS))throw unavailable();
        }
    }

    private Token read() {
        String sealed=redis.opsForValue().get(tokenKey);
        if(sealed==null)return null;
        return new Token(new String(cipher.decrypt(tokenKey,sealed),StandardCharsets.UTF_8),sealed);
    }

    void invalidate(Token token) { redis.execute(INVALIDATE,List.of(tokenKey),token.sealed()); }

    void pause(Duration delay) {
        redis.execute(PAUSE,List.of(pauseKey),Long.toString(delay.toMillis()));
    }

    private static boolean await(long deadline,long millis) throws InterruptedException {
        long wait=TimeUnit.MILLISECONDS.toNanos(millis);
        if(deadline-System.nanoTime()<wait)return false;
        TimeUnit.NANOSECONDS.sleep(wait);
        return true;
    }

    private static IOException unavailable() { return new IOException("Cloud identity lookup temporarily unavailable"); }
}
