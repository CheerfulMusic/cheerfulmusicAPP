package com.qingfeng.music.server.security;

import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Reserve every applicable quota, or none. All keys use the same Redis Cluster slot. */
final class RedisNativeLoginBudget {
    private static final String PREFIX="qingfeng:{native-login-budget}:";
    private static final DefaultRedisScript<Long> RESERVE=new DefaultRedisScript<>("""
        if redis.replicate_commands then redis.replicate_commands() end
        local clock=redis.call('TIME')
        local now=tonumber(clock[1])*1000+math.floor(tonumber(clock[2])/1000)
        redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now)
        local delay=0
        local missing=0
        for i=2,#KEYS do
            local count=redis.call('GET',KEYS[i])
            if not count then missing=missing+1
            elseif tonumber(count)>=tonumber(ARGV[2*i-3]) then
                delay=math.max(delay,math.max(1,redis.call('PTTL',KEYS[i])))
            end
        end
        if delay>0 then return math.ceil(delay/1000) end
        if redis.call('ZCARD',KEYS[1])+missing>tonumber(ARGV[#ARGV]) then return 60 end
        for i=2,#KEYS do
            if redis.call('INCR',KEYS[i])==1 then
                local ttl=tonumber(ARGV[2*i-2])
                redis.call('PEXPIRE',KEYS[i],ttl)
                redis.call('ZADD',KEYS[1],now+ttl,KEYS[i])
            end
        end
        redis.call('PEXPIRE',KEYS[1],3600000)
        return 0
        """,Long.class);

    private final StringRedisTemplate redis;
    RedisNativeLoginBudget(StringRedisTemplate redis){this.redis=redis;}
    long reserve(List<NativeLoginRateLimiter.Rule> rules,int maximumKeys) {
        List<String> keys=new ArrayList<>();keys.add(PREFIX+"windows");
        List<String> args=new ArrayList<>();
        for (var rule:rules) {
            keys.add(PREFIX+rule.key());
            args.add(Integer.toString(rule.maximum()));
            args.add(Long.toString(rule.duration()));
        }
        args.add(Integer.toString(maximumKeys));
        try {
            Long delay=redis.execute(RESERVE,keys,args.toArray());
            if(delay==null)throw new SharedLoginState.Unavailable();
            return delay;
        } catch(DataAccessException failure){throw new SharedLoginState.Unavailable();}
    }
}
