package com.qingfeng.music.server.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Shared venue invitation budget and SMS delivery reservations for API replicas. */
public final class RedisLoginAdmission {
    private static final String INVITES = "qingfeng:{invite-budget}:failures";
    private static final String SMS = "qingfeng:{sms-bridge}:";
    private static final DefaultRedisScript<Long> INVITE = new DefaultRedisScript<>("""
            if redis.replicate_commands then redis.replicate_commands() end
            local n = redis.call('HGET',KEYS[1],ARGV[1])
            if (n and tonumber(n)>=tonumber(ARGV[2])) or (not n and redis.call('HLEN',KEYS[1])>=32768) then
                return 0
            end
            if ARGV[3]=='1' then
                redis.call('HINCRBY',KEYS[1],ARGV[1],1)
                if redis.call('PTTL',KEYS[1])<0 then
                    local t=redis.call('TIME')
                    redis.call('PEXPIRE',KEYS[1],60000-(tonumber(t[1])%60)*1000-math.floor(tonumber(t[2])/1000))
                end
            end
            return 1
            """,Long.class);
    private static final DefaultRedisScript<Long> RESERVE_SMS = new DefaultRedisScript<>("""
            if redis.replicate_commands then redis.replicate_commands() end
            local receipt=redis.call('GET',KEYS[1])
            if receipt then
                if receipt=='sent' then return 0 else return -1 end
            end
            local t=redis.call('TIME')
            local now=tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)
            redis.call('ZREMRANGEBYSCORE',KEYS[2],'-inf',now)
            redis.call('ZREMRANGEBYSCORE',KEYS[3],'-inf',now)
            local missing=0
            for i=4,#KEYS do
                local count=redis.call('GET',KEYS[i])
                if not count then missing=missing+1
                elseif tonumber(count)>=tonumber(ARGV[2*(i-4)+2]) then return -2 end
            end
            if redis.call('ZCARD',KEYS[2])+missing>10000 or redis.call('ZCARD',KEYS[3])>=10000 then return -2 end
            for i=4,#KEYS do
                if redis.call('INCR',KEYS[i])==1 then
                    local ttl=tonumber(ARGV[2*(i-4)+3])
                    redis.call('PEXPIRE',KEYS[i],ttl)
                    redis.call('ZADD',KEYS[2],now+ttl,KEYS[i])
                end
            end
            redis.call('PSETEX',KEYS[1],600000,ARGV[1])
            redis.call('ZADD',KEYS[3],now+600000,KEYS[1])
            redis.call('PEXPIRE',KEYS[2],3600000)
            redis.call('PEXPIRE',KEYS[3],600000)
            return 1
            """,Long.class);
    private static final DefaultRedisScript<Long> FINISH_SMS = new DefaultRedisScript<>("""
            if redis.call('GET',KEYS[1])~=ARGV[1] then return 0 end
            local ttl=redis.call('PTTL',KEYS[1])
            if ttl<=0 then return 0 end
            redis.call('PSETEX',KEYS[1],ttl,ARGV[2])
            return 1
            """,Long.class);

    private final StringRedisTemplate redis;
    private final SecretKeySpec digestKey;

    public RedisLoginAdmission(StringRedisTemplate redis, String base64Key) {
        this.redis=redis;
        byte[] source=Base64.getDecoder().decode(base64Key.trim());
        if (source.length!=32) throw new IllegalArgumentException("Shared login requires a 256-bit key");
        digestKey=new SecretKeySpec(mac(new SecretKeySpec(source,"HmacSHA256"),"qingfeng-login-admission-v1"),"HmacSHA256");
        java.util.Arrays.fill(source,(byte)0);
    }

    public boolean allowInvite(String ip, int maximum, boolean recordFailure) {
        return execute(INVITE,List.of(INVITES),tag("invite",ip),Integer.toString(maximum),recordFailure?"1":"0")==1;
    }

    SmsBridgeService.Reservation reserveSms(String phone, String receiptHash, String ipHash, int hourly, int perIp) {
        String token=UUID.randomUUID().toString();
        String receipt=SMS+"receipt:"+tag("receipt",receiptHash);
        String recipient=tag("phone",phone);
        var keys=new ArrayList<>(List.of(receipt,SMS+"windows",SMS+"receipts",SMS+"minute:"+recipient,
                SMS+"hour:"+recipient,SMS+"global"));
        var args=new ArrayList<>(List.of(token,"1","60000","5","3600000",Integer.toString(hourly),"3600000"));
        if (ipHash!=null) {
            keys.add(SMS+"ip:"+tag("sms-ip",ipHash));
            args.add(Integer.toString(perIp));
            args.add("3600000");
        }
        long result=execute(RESERVE_SMS,keys,args.toArray(String[]::new));
        if (result==0) return null;
        if (result==-2) throw new SmsBridgeService.Failure(429,"SMS_DELIVERY_RATE_LIMITED");
        if (result!=1) throw new SmsBridgeService.Failure(503,"SMS_DELIVERY_UNAVAILABLE");
        return delivered -> {
            if (execute(FINISH_SMS,List.of(receipt),token,delivered?"sent":"unknown")!=1)
                throw new SmsBridgeService.Failure(503,"SMS_DELIVERY_UNAVAILABLE");
        };
    }

    private long execute(DefaultRedisScript<Long> script, List<String> keys, String... args) {
        try {
            Long result=redis.execute(script,keys,(Object[])args);
            if (result==null) throw new SharedLoginState.Unavailable();
            return result;
        } catch (DataAccessException failure) { throw new SharedLoginState.Unavailable(); }
    }
    private String tag(String purpose, String value) {
        return HexFormat.of().formatHex(mac(digestKey,purpose+"|"+value));
    }
    private static byte[] mac(SecretKeySpec key, String value) {
        try {
            Mac signer=Mac.getInstance("HmacSHA256");
            signer.init(key);
            return signer.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unavailable) { throw new IllegalStateException(unavailable); }
    }
}
