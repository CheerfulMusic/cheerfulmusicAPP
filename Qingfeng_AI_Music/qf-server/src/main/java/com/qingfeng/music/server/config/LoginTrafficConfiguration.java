package com.qingfeng.music.server.config;

import com.qingfeng.music.server.security.*;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
public class LoginTrafficConfiguration {
    @Bean LoginTrafficPolicy loginTrafficPolicy(Environment env) { return LoginTrafficPolicy.from(env); }
    @Bean @ConditionalOnProperty(name="qingfeng.auth.shared-state-enabled",havingValue="true")
    SharedLoginState sharedNativeLogin(Environment env,StringRedisTemplate redis) {
        if (!env.getProperty("qingfeng.redis.enabled",Boolean.class,false))
            throw new IllegalStateException("Shared login requires the Redis profile");
        return new SharedLoginState(redis,env.getRequiredProperty("qingfeng.auth.state-encryption-key"));
    }
    @Bean @ConditionalOnProperty(name="qingfeng.auth.shared-state-enabled",havingValue="true")
    @DependsOn("sharedNativeLogin")
    RedisLoginAdmission redisLoginAdmission(Environment env, StringRedisTemplate redis) {
        return new RedisLoginAdmission(redis,env.getRequiredProperty("qingfeng.auth.state-encryption-key"));
    }
    @Bean NativeLoginRateLimiter nativeLoginRateLimiter(LoginTrafficPolicy policy,ObjectProvider<SharedLoginState> shared,
                                                       ObjectProvider<StringRedisTemplate> redis) {
        return shared.getIfAvailable()==null ? new NativeLoginRateLimiter(policy,Clock.systemUTC())
                : NativeLoginRateLimiter.shared(policy,redis.getObject());
    }
}
